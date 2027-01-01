package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun DelegationDraft(
    owner: TaskOwner,
    allowed: () -> Boolean,
    onAppend: (String) -> Boolean,
    onDismiss: () -> Unit,
) {
    val prefix = "请把以下任务交给子 Agent："
    var instruction by remember(owner) { mutableStateOf("$prefix\n") }
    var problem by remember(owner) { mutableStateOf<String?>(null) }
    WorkspaceDialog(onClose = onDismiss) {
        ProfileSettingsLayout("请求委派", onDismiss) {
            if (!allowed()) {
                SettingsNoticeCard(CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Warning)
                return@ProfileSettingsLayout
            }
            Text("交给 @${owner.profile}", style = MaterialTheme.typography.titleMedium)
            Text("发送后，由 Bot 决定是否调用委派工具。子 Agent 可能消耗额外的模型额度。")
            WorkgroupTextInput(instruction, "委派请求", MAX_REVIEW_MATERIAL, enabled = true, minLines = 5) {
                instruction = it
                problem = null
            }
            HermesButton(
                "加入当前草稿",
                enabled = instruction.isNotBlank() && instruction.trim() != prefix,
                leadingIcon = AppIconName.Edit,
                onClick = {
                    if (allowed() && onAppend(instruction.trim())) {
                        onDismiss()
                    } else {
                        problem = "无法加入。请检查原对话是否还能编辑。"
                    }
                },
            )
            Text("可以继续修改。点发送后才会交给 Bot。", style = MaterialTheme.typography.bodySmall)
            problem?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun IndependentReviewDialog(
    sourceKey: String,
    initialMaterial: String,
    profiles: BotProfileStore,
    store: WorkgroupDraftStore,
    api: Api,
    caches: WorkspaceReadStores,
    access: TaskAccess,
    sourceAllowed: () -> Boolean,
    sourceRetained: () -> Boolean,
    supportsFiles: (String) -> Boolean,
    onSubmit: suspend (ReviewDelivery, String, List<ComposerAttachment>) -> Boolean,
    onReturn: (String) -> Boolean,
    onUnauthorized: () -> Unit,
    onDismiss: () -> Unit,
    onOpenReviewer: (ReviewLane) -> Boolean,
) {
    val sourceCurrent by rememberUpdatedState(sourceAllowed)
    val retained by rememberUpdatedState(sourceRetained)

    fun current() = sourceCurrent() && retained()
    if (!current()) {
        WorkspaceDialog(onClose = onDismiss) {
            ProfileSettingsLayout("独立评审", onDismiss) {
                SettingsNoticeCard("原对话已变化。请回到原对话后重试。", tone = HermesBadgeTone.Warning)
            }
        }
        return
    }
    val reviews = remember(store, sourceKey, store.reviewRevision) { store.reviews(sourceKey) }
    var selected by rememberSaveable(sourceKey) { mutableStateOf(reviews.firstOrNull()?.id) }
    val review = reviews.find { it.id == selected }
    val available =
        profiles.directory
            ?.profiles
            .orEmpty()
            .filter { access.owner(it) != null }
    val options =
        available.map { profile ->
            val name = profiles.summaries[profile]?.label?.takeUnless { it == profile }
            profile to (name?.let { "$it · @$profile" } ?: "@$profile")
        }
    var draft by remember(sourceKey, store) { mutableStateOf(store.reviewDraft(sourceKey) ?: ReviewDraft("")) }
    var first by remember(sourceKey, store) { mutableStateOf(access.owner(draft.first)) }
    var second by remember(sourceKey, store) { mutableStateOf(access.owner(draft.second)) }
    var error by remember(sourceKey) { mutableStateOf<String?>(null) }
    var importing by remember(sourceKey) { mutableStateOf(false) }
    var refreshing by remember(sourceKey) { mutableStateOf(false) }
    val failures = remember(sourceKey) { mutableStateMapOf<String, String>() }
    val busy = remember(sourceKey) { mutableStateMapOf<String, Boolean>() }
    val submit by rememberUpdatedState(onSubmit)
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var refresh by remember { mutableIntStateOf(0) }
    val networkIssue = if (api.services.instancePath == ServicePath.LOOPBACK) null else api.services.network.accessIssue
    val online = networkIssue == null

    fun update(value: ReviewDraft): Boolean {
        if (!current()) return false
        return try {
            store.saveReviewDraft(sourceKey, value)
            draft = value
            error = null
            true
        } catch (_: Exception) {
            error = "草稿未保存。请检查存储空间。"
            false
        }
    }

    fun reload() {
        if (refreshing || !current()) return
        refreshing = true
        scope.launch {
            try {
                profiles.freshDirectory()
                if (current()) {
                    refresh++
                    error = null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401 && access.active) {
                    onUnauthorized()
                } else {
                    error = "名单未更新。请检查连接。"
                }
            } finally {
                refreshing = false
            }
        }
    }

    fun dispatch(
        plan: IndependentReview,
        entry: ReviewLane,
        owner: TaskOwner?,
    ) {
        if (busy[entry.request] == true || entry.submitted || entry.awaitingReceipt || entry.unavailable || !current()) return
        if (owner == null || owner.profile != entry.profile || !access.retains(owner)) {
            failures[entry.request] = CHANGED_ROUTE_OWNER
            return
        }
        if (plan.attachments.isNotEmpty() && !supportsFiles(owner.profile)) {
            failures[entry.request] = "这条连接不支持附件。请改用文字或选择其他 Bot。"
            return
        }
        val route = access.routeEpoch
        val retainSource = sourceRetained
        busy[entry.request] = true
        failures.remove(entry.request)
        scope.launch {
            val delivery =
                ReviewDelivery(
                    entry,
                    permitted = { id ->
                        retainSource() &&
                            access.retains(owner, id) &&
                            (id == null || "private:" + profileSessionKey(owner.profile, id) != sourceKey)
                    },
                    sameRoute = { route == access.routeEpoch && profiles.canStartChat(owner.profile) },
                    persist = { before, after -> store.saveReviewLane(sourceKey, plan.id, after, expected = before) },
                )
            try {
                if (!online) {
                    failures[entry.request] = "离线。连接后再启动此评审。"
                    return@launch
                }
                profiles.requireAuthorized(owner.profile)
                if (!current() || !delivery.arm()) {
                    failures[entry.request] = "连接或名单已变化。请刷新后核对。"
                } else if (!submit(delivery, plan.question, plan.attachments)) {
                    delivery.notStarted()
                    failures[entry.request] = "未启动。请检查连接、附件和模型配置。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401 && access.active) onUnauthorized()
                failures[entry.request] = capabilityActionNotice(resources, failure, "未能确认。请刷新后查看。")
            } finally {
                busy.remove(entry.request)
            }
        }
    }

    WorkspaceDialog(onClose = onDismiss) {
        ProfileSettingsLayout(
            title = "独立评审",
            onBack = onDismiss,
            refreshing = refreshing,
            onRefresh = ::reload,
            action = { HermesIconButton(AppIconName.Refresh, "刷新名单与意见", enabled = !refreshing, onClick = ::reload) },
        ) {
            Text(
                if (api.phone != null) "本机 Hermes" else api.origin.host,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            if (!online) SettingsNoticeCard(connectionProblem(resources, networkIssue), tone = HermesBadgeTone.Warning)
            if (review == null) {
                Text("两位 Bot 各开一段私聊。只共享下方材料和附件，互不转发意见。")
                Text("各自使用已配置的模型、记忆与工具，可能产生两份费用。", style = MaterialTheme.typography.bodyMedium)
                Column(
                    modifier = Modifier.fillMaxWidth().hermesSegmentedCard(index = 0, count = 1).padding(10.dp),
                ) {
                    ProjectChoice(
                        "第一位 Bot",
                        options.find { it.first == draft.first }?.second ?: "请选择",
                        options.filter { it.first != draft.second },
                    ) {
                        if (update(draft.copy(first = it))) first = access.owner(it)
                    }
                    ProjectChoice(
                        "第二位 Bot",
                        options.find { it.first == draft.second }?.second ?: "请选择",
                        options.filter { it.first != draft.first },
                    ) {
                        if (update(draft.copy(second = it))) second = access.owner(it)
                    }
                }
                if (available.size < 2) {
                    SettingsNoticeCard("需要同一服务器上的两位 Bot。可在管理中创建或刷新名单。")
                }
                WorkgroupTextInput(draft.material, "共同评审的材料", MAX_REVIEW_MATERIAL, true, minLines = 4) {
                    update(draft.copy(material = it))
                }
                if (initialMaterial.isNotBlank() && draft.material.isBlank()) {
                    TextButton(onClick = { update(draft.copy(material = initialMaterial.workgroupInputLimit(MAX_REVIEW_MATERIAL))) }) {
                        Text("带入原对话的草稿文字")
                    }
                }
                ReviewMaterialPicker(
                    draft.attachments,
                    importing,
                    onBusy = { importing = it },
                    allowed = ::current,
                    onFiles = { update(draft.copy(attachments = it)) },
                    onError = { error = it },
                )
                val ready = draft.first != draft.second && draft.first in available && draft.second in available
                val pair = listOfNotNull(first, second)
                val changed = ready && (pair.size != 2 || pair.any { !access.retains(it) })
                val unsupported = pair.filter { draft.attachments.isNotEmpty() && !supportsFiles(it.profile) }
                if (changed) SettingsNoticeCard("名单已变化。请重新选择 Bot。", tone = HermesBadgeTone.Warning)
                if (unsupported.isNotEmpty()) {
                    SettingsNoticeCard(
                        unsupported.joinToString("、") { "@${it.profile}" } + " 不支持附件。请改用文字或更换 Bot。",
                        tone = HermesBadgeTone.Warning,
                    )
                }
                HermesButton(
                    text = if (online) "分别发送相同材料" else "保存待评审",
                    leadingIcon = if (online) AppIconName.Send else AppIconName.Doc,
                    maxLines = 2,
                    enabled =
                        !importing &&
                            !refreshing &&
                            ready &&
                            !changed &&
                            unsupported.isEmpty() &&
                            (draft.material.isNotBlank() || draft.attachments.isNotEmpty()),
                    onClick = {
                        if (current() && pair.size == 2 && pair.all { access.retains(it) }) {
                            try {
                                val created = newIndependentReview(draft, available)
                                store.addReview(sourceKey, created)
                                selected = created.id
                                error = null
                                if (online) created.lanes.forEachIndexed { i, lane -> dispatch(created, lane, pair[i]) }
                                update(ReviewDraft(""))
                                first = null
                                second = null
                            } catch (_: Exception) {
                                error = "评审未保存。请检查材料和存储空间。"
                            }
                        } else {
                            error = CHANGED_ROUTE_OWNER
                        }
                    },
                )
                if (reviews.isNotEmpty()) SettingsSectionHeader("以前的评审")
                for (previous in reviews) {
                    HermesListRow(
                        title = previous.question.substringAfter("\n\n"),
                        subtitle = previous.lanes.joinToString(" · ") { "@${it.profile}" },
                        icon = AppIconName.Doc,
                        onClick = { selected = previous.id },
                    )
                }
            } else {
                key(review.id) {
                    var expanded by remember { mutableStateOf(false) }
                    Text(
                        text = review.question,
                        maxLines = if (expanded) Int.MAX_VALUE else 6,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (review.question.length > 120 || review.question.lines().size > 6) {
                        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起材料" else "展开材料") }
                    }
                    if (review.attachments.isNotEmpty()) Text("附件 · " + review.attachments.joinToString("、") { it.name })
                    IndependentReviewAnswers(
                        review,
                        profiles,
                        api,
                        caches,
                        refresh,
                        busy,
                        failures,
                        access = access,
                        current = ::current,
                        onRetry = { lane, owner -> dispatch(review, lane, owner) },
                        onOpen = { lane ->
                            if (!onOpenReviewer(lane)) error = "未找到这段评审对话。请刷新后核对。"
                        },
                        onUnauthorized = onUnauthorized,
                        onSessionUnavailable = { profile, id ->
                            if (retained()) store.forgetReviewSession(profileSessionKey(profile, id), caches)
                        },
                        onReturn = { text ->
                            if (onReturn(text)) onDismiss() else error = "未能加入。请检查原对话是否还能编辑。"
                        },
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HermesButton("刷新意见", { refresh++ }, style = HermesButtonStyle.Tonal)
                    HermesButton("其他评审", {
                        selected = null
                        error = null
                    }, style = HermesButtonStyle.Text)
                }
            }
            error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        }
    }
}

@Composable
private fun IndependentReviewAnswers(
    review: IndependentReview,
    profiles: BotProfileStore,
    api: Api,
    caches: WorkspaceReadStores,
    refresh: Int,
    busy: Map<String, Boolean>,
    failures: Map<String, String>,
    access: TaskAccess,
    current: () -> Boolean,
    onRetry: (ReviewLane, TaskOwner) -> Unit,
    onOpen: (ReviewLane) -> Unit,
    onUnauthorized: () -> Unit,
    onSessionUnavailable: (String, String) -> Unit,
    onReturn: (String) -> Unit,
) {
    val anchor = remember(review.id) { ParallelAnchor(review.id, 0L, "user", "", "") }
    val actors = remember(access, review.id) { review.lanes.associate { it.request to access.owner(it.profile) } }

    fun actor(lane: ReviewLane): TaskOwner? =
        actors[lane.request]?.takeIf {
            !lane.unavailable && current() && it.profile == lane.profile && access.retains(it, lane.session)
        }

    val views =
        review.lanes.map { lane ->
            key(lane.request) {
                val owner = actor(lane)
                if (owner != null) {
                    val backend =
                        remember(api, owner, lane.session) {
                            val reader = api.parallelBackend(api.nativeGateway.withProfile(owner.profile))
                            object : ParallelBackend by reader {
                                override suspend fun comparisonRows(
                                    sessionId: String,
                                    throughRow: Long,
                                    manual: Boolean,
                                ): ComparisonHistory {
                                    if (lane.session != sessionId || actor(lane) != owner) throw CancellationException()
                                    val rows = reader.comparisonRows(sessionId, throughRow, manual)
                                    if (actor(lane) != owner) throw CancellationException()
                                    return rows
                                }
                            }
                        }
                    readParallelAnswer(
                        backend,
                        lane.session,
                        anchor,
                        lane.comparison(review),
                        refresh,
                        onUnauthorized = { if (actor(lane) == owner) onUnauthorized() },
                        cache = caches.forProfile(owner.profile),
                        localHistory = null,
                        onUnavailable = { id -> if (actor(lane) == owner) onSessionUnavailable(owner.profile, id) },
                    )
                } else {
                    ParallelAnswerView(status = if (lane.unavailable) "评审会话已不可访问" else "当前无法访问这位 Bot")
                }
            }
        }
    var picked by remember(review.id) { mutableStateOf(emptyList<BranchExcerpt>()) }
    val answers =
        review.lanes.mapIndexed { index, lane ->
            val text = views[index].text
            val session = lane.session
            if (session == null || text.isNullOrBlank() || actor(lane) == null) {
                null
            } else {
                BranchExcerpt(lane.profile, profileSessionKey(lane.profile, session), views[index].rowId, text)
            }
        }
    val selected = picked.forCurrentAnswers(answers.filterNotNull())
    val content: @Composable (Int, Modifier) -> Unit = { index, modifier ->
        val lane = review.lanes[index]
        val view = views[index]
        val answer = answers[index]
        val owner = actor(lane)
        val label = owner?.let { profiles.summaries[it.profile]?.label?.takeIf { name -> name != it.profile } }
        Column(
            modifier = modifier.hermesSegmentedCard(index = 0, count = 1).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label?.let { "$it · @${lane.profile}" } ?: "@${lane.profile}",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.titleMedium,
            )
            val status =
                when {
                    owner == null -> view.status
                    busy[lane.request] == true -> "正在启动…"
                    answer != null -> view.status
                    lane.awaitingReceipt -> "送达待核对。请先查看原会话。"
                    !lane.submitted -> failures[lane.request] ?: "尚未发送"
                    else -> view.status
                }
            ParallelAnswerBody(
                label ?: lane.profile,
                answer?.text,
                status,
                onSelected =
                    answer?.let { excerpt ->
                        { exact ->
                            if (actor(lane) != null) {
                                picked = selected.pick(excerpt, exact)
                                true
                            } else {
                                false
                            }
                        }
                    },
            )
            if (answer != null) {
                TextButton(onClick = { if (actor(lane) != null) picked = selected.pick(answer, answer.text) }) { Text("选用整条") }
            }
            if (owner != null && !lane.submitted && !lane.awaitingReceipt && lane.session == null && busy[lane.request] != true) {
                Text("只向此 Bot 发送上述材料，可能产生费用。", style = MaterialTheme.typography.bodySmall)
                HermesButton(
                    "发送给此 Bot",
                    { if (actor(lane) == owner) onRetry(lane, owner) },
                    style = HermesButtonStyle.Tonal,
                    maxLines = 2,
                )
            }
            if (owner != null && (lane.session != null || lane.awaitingReceipt)) {
                TextButton(onClick = { if (actor(lane) == owner) onOpen(lane) }) { Text("进入评审会话") }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= (620 * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp && review.lanes.size == 2) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                review.lanes.indices.forEach { content(it, Modifier.weight(1f)) }
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                review.lanes.indices.forEach { content(it, Modifier.fillMaxWidth()) }
            }
        }
    }
    for (part in selected) {
        TextButton(onClick = { picked = selected - part }) {
            Text("移除摘录 · ${part.label} · ${part.text}", maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (answers.any { it != null }) {
        if (selected.isEmpty()) {
            Text("长按正文可选取段落。", style = MaterialTheme.typography.bodySmall)
        }
        HermesButton(
            text = "加入原对话草稿（${selected.size}）",
            enabled = selected.isNotEmpty(),
            maxLines = 2,
            onClick = {
                val stillAllowed =
                    selected.all { part ->
                        val lane = review.lanes.singleOrNull { it.profile == part.label }
                        lane != null &&
                            actor(lane) != null &&
                            lane.session?.let {
                                part.sessionId == profileSessionKey(lane.profile, it) &&
                                    caches.forProfile(lane.profile).canUseLocalComparison(it)
                            } == true
                    }
                if (stillAllowed && current()) {
                    onReturn(
                        selected.joinToString("\n\n") { part ->
                            val row = part.rowId?.let { " · 消息 #$it" }.orEmpty()
                            val quote = part.text.lineSequence().joinToString("\n") { "> $it" }
                            "${part.label} · 评审会话 ${part.sessionId.rawSessionId()}$row\n$quote"
                        },
                    )
                }
            },
        )
    }
}
