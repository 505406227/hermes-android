package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun IndependentReviewDialog(
    sourceKey: String,
    initialMaterial: String,
    profiles: BotProfileStore,
    store: WorkgroupDraftStore,
    api: Api,
    caches: WorkspaceReadStores,
    onSubmit: suspend (lane: ReviewLane, sessionId: String, question: String, files: List<ComposerAttachment>) -> Boolean,
    onReturn: (String) -> Boolean,
    onUnauthorized: () -> Unit,
    onDismiss: () -> Unit,
    onOpenReviewer: ((String, String) -> Unit)? = null,
) {
    val gateway = api.nativeGateway
    val scheme = MaterialTheme.colorScheme
    if (!remember(store, sourceKey, store.reviewRevision) { store.canReviewSource(sourceKey) }) {
        AlertDialog(
            onDismissRequest = onDismiss,
            containerColor = scheme.surfaceContainerHigh,
            text = { Text("原讨论已不可访问") },
            confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        )
        return
    }
    val reviews = remember(store, sourceKey, store.reviewRevision) { store.reviews(sourceKey) }
    var selected by rememberSaveable(sourceKey) { mutableStateOf(reviews.firstOrNull()?.id) }
    val review = reviews.find { it.id == selected }
    val available =
        profiles.directory
            ?.profiles
            .orEmpty()
            .takeUnless { profiles.directoryDenied }
            .orEmpty()
    val options =
        available.map {
            it to
                (
                    profiles.summaries[it]
                        ?.label
                        ?.takeUnless { label -> label == it }
                        ?.let { label -> "$label ($it)" } ?: it
                )
        }
    var draft by remember(sourceKey, store) {
        mutableStateOf(store.reviewDraft(sourceKey) ?: ReviewDraft(initialMaterial.workgroupInputLimit(MAX_REVIEW_MATERIAL)))
    }
    val auth = remember(sourceKey, profiles, gateway) { gateway.authenticationGeneration }
    var error by remember(sourceKey) { mutableStateOf<String?>(null) }
    var importing by remember(sourceKey) { mutableStateOf(false) }
    val failures = remember(sourceKey) { mutableStateMapOf<String, String>() }
    val busy = remember(sourceKey) { mutableStateMapOf<String, Boolean>() }
    val submit by rememberUpdatedState(onSubmit)
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }

    fun update(value: ReviewDraft) {
        if (!store.canReviewSource(sourceKey)) return
        draft = value
        store.saveReviewDraft(sourceKey, value)
    }

    fun dispatch(
        plan: IndependentReview,
        entry: ReviewLane,
    ) {
        if (busy[entry.request] == true || entry.submitted || entry.unavailable) return
        busy[entry.request] = true
        failures.remove(entry.request)
        scope.launch {
            try {
                profiles.requireAuthorized(entry.profile)
                val route = gateway.withProfile(entry.profile)
                val id = entry.session ?: prepareReviewSession(route, entry, auth)
                val ready = entry.copy(session = id)
                if (entry.session == null) store.saveReviewLane(sourceKey, plan.id, ready)
                profiles.requireAuthorized(entry.profile)
                check(gateway.authenticationGeneration == auth) { "登录状态已变化" }
                if (submit(entry, id, plan.question, plan.attachments)) {
                    store.saveReviewLane(sourceKey, plan.id, ready.copy(submitted = true))
                } else {
                    failures[entry.request] = "问题尚未交给评审会话，可继续启动。"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401) onUnauthorized()
                failures[entry.request] =
                    when (failure) {
                        is BotProfileProblem -> failure.message
                        is IllegalStateException -> failure.message
                        else -> parallelError(failure)
                    } ?: "评审未能启动"
            } finally {
                busy.remove(entry.request)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        properties = DialogProperties(usePlatformDefaultWidth = false),
        title = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_review),
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                    tint = scheme.primary,
                )
                Text("双 Bot 独立评审", color = scheme.onSurface)
            }
        },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (review == null) {
                    WorkgroupTextInput(draft.material, "一起交给两位 Bot 的材料", MAX_REVIEW_MATERIAL, true, minLines = 3) {
                        update(draft.copy(material = it))
                    }
                    ReviewMaterialPicker(
                        draft.attachments,
                        importing,
                        onBusy = { importing = it },
                        onFiles = { update(draft.copy(attachments = it)) },
                        onError = { error = it },
                    )
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        ProjectChoice(
                            "第一位 Bot",
                            options.find { it.first == draft.first }?.second ?: "请选择",
                            options.filter { it.first != draft.second },
                        ) {
                            update(draft.copy(first = it))
                        }
                        ProjectChoice(
                            "第二位 Bot",
                            options.find { it.first == draft.second }?.second ?: "请选择",
                            options.filter { it.first != draft.first },
                        ) {
                            update(draft.copy(second = it))
                        }
                    }
                    if (available.size < 2) {
                        SettingsNoticeCard(text = "此服务器下需要两位可私聊的 Bot。", tone = HermesBadgeTone.Warning)
                    }
                    FilledTonalButton(
                        enabled =
                            !importing &&
                                available.size >= 2 &&
                                (draft.material.isNotBlank() || draft.attachments.isNotEmpty()) &&
                                draft.first != draft.second &&
                                draft.first in available &&
                                draft.second in available,
                        onClick = {
                            try {
                                val created = newIndependentReview(draft, available)
                                store.addReview(sourceKey, created)
                                selected = created.id
                                error = null
                                created.lanes.forEach { dispatch(created, it) }
                            } catch (failure: Exception) {
                                error = failure.message ?: "无法保存评审"
                            }
                        },
                    ) { Text("分别发送相同材料") }
                    for (previous in reviews) {
                        TextButton(onClick = { selected = previous.id }) {
                            Text("查看评审 · " + previous.question.substringAfter("\n\n"), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                } else {
                    key(review.id) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = 0, count = 1)
                                    .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = review.question.substringAfter("\n\n"),
                                color = scheme.onSurface,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (review.attachments.isNotEmpty()) {
                                Text(
                                    text = "共用评审附件 · " + review.attachments.joinToString("、") { it.name },
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                        IndependentReviewAnswers(
                            review,
                            profiles,
                            api,
                            caches,
                            refresh,
                            busy,
                            failures,
                            onRetry = { dispatch(review, it) },
                            onOpenReviewer,
                            onUnauthorized,
                            onSessionUnavailable = { profile, id ->
                                store.forgetReviewSession(profileSessionKey(profile, id), caches)
                            },
                            onReturn = { text ->
                                if (onReturn(text)) onDismiss() else error = "未能加入原讨论草稿，请检查原讨论是否仍可编辑。"
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { refresh++ }) { Text("刷新意见") }
                        TextButton(
                            onClick = {
                                selected = null
                                error = null
                            },
                        ) { Text("新建或选择评审") }
                    }
                }
                error?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        containerColor = scheme.surfaceContainerHigh,
    )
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
    onRetry: (ReviewLane) -> Unit,
    onOpen: ((String, String) -> Unit)?,
    onUnauthorized: () -> Unit,
    onSessionUnavailable: (String, String) -> Unit,
    onReturn: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val anchor = remember(review.id) { ParallelAnchor(review.id, 0L, "user", "", "") }
    val views =
        review.lanes.map { lane ->
            key(lane.request) {
                val allowed = !lane.unavailable && !profiles.directoryDenied && lane.profile in profiles.directory?.profiles.orEmpty()
                if (allowed) {
                    val backend = remember(api, lane.profile) { api.parallelBackend(api.nativeGateway.withProfile(lane.profile)) }
                    val cache = caches.forProfile(lane.profile)
                    readParallelAnswer(
                        backend,
                        lane.session,
                        anchor,
                        lane.comparison(review),
                        refresh,
                        { _, _ -> null },
                        onUnauthorized,
                        cache,
                        null,
                        onUnavailable = { id -> onSessionUnavailable(lane.profile, id) },
                    )
                } else {
                    ParallelAnswerView(status = if (lane.unavailable) "评审会话已不可访问" else "当前无法访问这个 Bot")
                }
            }
        }
    var picked by remember(review.id) { mutableStateOf(emptyList<BranchExcerpt>()) }
    val answers =
        review.lanes.mapIndexed { index, lane ->
            val text = views[index].text
            val session = lane.session
            if (session == null || text.isNullOrBlank()) {
                null
            } else {
                BranchExcerpt(lane.profile, profileSessionKey(lane.profile, session), views[index].rowId, text)
            }
        }
    val selected = picked.forCurrentAnswers(answers.filterNotNull())
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        review.lanes.forEachIndexed { index, lane ->
            val view = views[index]
            val answer = answers[index]
            val allowed = !lane.unavailable && !profiles.directoryDenied && lane.profile in profiles.directory?.profiles.orEmpty()
            val label = profiles.summaries[lane.profile]?.label ?: lane.profile
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .hermesSegmentedCard(index = 0, count = 1)
                        .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesTonalBadge(text = label, tone = HermesBadgeTone.Primary, tabular = false)
                val status =
                    when {
                        !allowed -> view.status
                        busy[lane.request] == true -> "正在启动…"
                        !lane.submitted -> failures[lane.request] ?: "等待启动"
                        else -> view.status
                    }
                ParallelAnswerBody(
                    label,
                    view.text,
                    status,
                    onSelected =
                        answer?.let {
                            { exact ->
                                picked = selected.pick(it, exact)
                                true
                            }
                        },
                )
                if (answer != null) TextButton(onClick = { picked = selected.pick(answer, answer.text) }) { Text("选用整条") }
                if (allowed && !lane.submitted && busy[lane.request] != true) {
                    TextButton(onClick = { onRetry(lane) }) { Text("继续启动") }
                }
                if (allowed && onOpen != null && lane.session != null) {
                    TextButton(onClick = { onOpen(lane.profile, lane.session) }) { Text("进入评审会话") }
                }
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
            Text(
                text = "长按正文可只选取有分歧的段落。",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        FilledTonalButton(
            enabled = selected.isNotEmpty(),
            onClick = {
                val stillAllowed =
                    selected.all { part ->
                        val lane = review.lanes.single { it.profile == part.label }
                        val route = lane.profile
                        lane.profile in profiles.directory?.profiles.orEmpty() &&
                            !profiles.directoryDenied &&
                            lane.session?.let { caches.forProfile(route).canUseLocalComparison(it) } == true
                    }
                if (stillAllowed) {
                    onReturn(
                        selected.joinToString("\n\n") { part ->
                            val row = part.rowId?.let { " · 消息 #$it" }.orEmpty()
                            "${part.label} · 评审会话 ${part.sessionId.rawSessionId()}$row\n${part.text.lineSequence().joinToString(
                                "\n",
                            ) { "> $it" }}"
                        },
                    )
                }
            },
        ) { Text("加入原讨论草稿（${selected.size}）") }
    }
}
