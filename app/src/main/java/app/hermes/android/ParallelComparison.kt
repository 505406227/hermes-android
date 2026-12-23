package app.hermes.android

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ParallelLibrary(
    plans: List<ParallelPlan>,
    open: (ParallelPlan) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    if (plans.isEmpty()) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(horizontal = 22.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(scheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_branch),
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                    tint = scheme.onSecondaryContainer,
                )
            }
            Text(
                text = "还没有分支",
                color = scheme.onSurface,
                style = MaterialTheme.typography.titleLargeEmphasized,
            )
            Text(
                text = "点助手回答下的 Fork，可以从这条回答接着提问。已保存的分支方案会集中在这里，方便随时对照并带回原对话。",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        return
    }
    Text(
        text = "共 ${plans.size} 组已保存分支",
        modifier = Modifier.padding(start = 6.dp),
        color = scheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelLarge.tabular(),
    )
    SettingsSegmentedGroup {
        plans.forEachIndexed { index, plan ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = index, count = plans.size)
                    .clickable { open(plan) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(scheme.secondaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_branch),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = scheme.onSecondaryContainer,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = plan.anchor.title.ifBlank { "原对话" },
                            modifier = Modifier.weight(1f),
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        HermesTonalBadge(
                            text = if (plan.lanes.size == 2) "方案 A 与 B" else "方案 A",
                            tone = HermesBadgeTone.Secondary,
                            tabular = false,
                        )
                    }
                    val firstLane = plan.lanes.first()
                    Text(
                        text = firstLane.question.ifBlank { plan.anchor.excerpt },
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.titleMediumEmphasized,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SourceQuote(anchor: ParallelAnchor) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(index = 0, count = 1)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_branch),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = scheme.primary,
            )
            Text(
                text = "分叉位置 · ${anchor.title.ifBlank { "原对话" }}",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = anchor.excerpt.ifBlank { if (anchor.role == "user") "用户消息" else "助手消息" },
            color = scheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal data class ParallelAnswerView(
    val text: String? = null,
    val status: String = "正在读取…",
    val question: String? = null,
    val rowId: Long? = null,
)

@Composable
internal fun readParallelAnswer(
    backend: ParallelBackend,
    id: String?,
    anchor: ParallelAnchor,
    lane: ParallelLane?,
    refresh: Int,
    onUnauthorized: () -> Unit,
    cache: WorkspaceReadCache?,
    localHistory: (suspend (String) -> HistoryPage?)?,
    onUnavailable: ((String) -> Unit)? = null,
): ParallelAnswerView {
    val saved = remember(cache, id, anchor, lane?.id) { id?.let { cache?.cachedComparison(it, anchor, lane) } }
    var answer by remember(cache, id, anchor, lane?.id) { mutableStateOf(saved?.view(lane) ?: ParallelAnswerView()) }
    val owner = LocalActivity.current as? LifecycleOwner
    val unauthorized by rememberUpdatedState(onUnauthorized)
    val unavailable by rememberUpdatedState(onUnavailable)
    LaunchedEffect(cache, id) {
        if (cache == null || id == null) return@LaunchedEffect
        cache.accessRevision.collect {
            if (!cache.canUseLocalComparison(id)) {
                answer = ParallelAnswerView(status = "当前无法访问这条方案回复。")
                unavailable?.invoke(id)
            }
        }
    }
    var observedRefresh by remember(id, anchor, backend) { mutableStateOf(refresh) }
    LaunchedEffect(id, anchor, lane?.submitted, lane?.watermark, refresh, backend, cache, owner) {
        if (id == null || (lane != null && !lane.direct && !lane.submitted)) return@LaunchedEffect

        if (lane != null && lane.watermark == null) {
            answer = ParallelAnswerView(status = "进入方案确认分支起点后，即可查看回复。")
            return@LaunchedEffect
        }

        suspend fun update() {
            var idleReads = 0
            var again = false
            if (saved == null && cache?.canUseLocalComparison(id) != false) {
                localHistory?.invoke(id)?.localComparison(anchor, lane)?.let {
                    if (cache?.canUseLocalComparison(id) != false) answer = it.view(lane)
                }
            }
            while (true) {
                val running =
                    try {
                        val manual = refresh != observedRefresh
                        observedRefresh = refresh
                        val result = readParallelComparison(backend, id, anchor, lane, cache, manual || again, manual)
                        answer = result.view(lane, idleReads)
                        result.running
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (error is ApiException && error.httpCode == 401) unauthorized()
                        answer = (if (comparisonDenied(error)) ParallelAnswerView() else answer).copy(status = parallelError(error))
                        if (comparisonDenied(error) || cache == null) return
                        delay(30_000)
                        again = true
                        continue
                    }
                val settled = lane == null || (!running && (answer.text != null || ++idleReads >= 10))
                if (settled && cache == null) return
                delay(if (settled) 30_000L else 4_000L)
                again = true
            }
        }
        if (owner == null) update() else owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { update() }
    }
    return answer
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ParallelComparison(
    plan: ParallelPlan,
    backend: ParallelBackend,
    refresh: Int,
    failures: Map<String, String>,
    preparing: Map<String, Boolean>,
    onRetry: (ParallelLane) -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenSource: (String, Long) -> Unit,
    onUnauthorized: () -> Unit,
    cache: WorkspaceReadCache? = null,
    localHistory: (suspend (String) -> HistoryPage?)? = null,
    onReturnToSource: ((String, String) -> Boolean)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val anchor = plan.anchor
    var showOriginal by rememberSaveable(plan.id) { mutableStateOf(false) }
    var selecting by rememberSaveable(plan.id) { mutableStateOf(false) }
    var picked by remember(plan.id) { mutableStateOf(emptyList<BranchExcerpt>()) }
    var failed by remember(plan.id) { mutableStateOf(false) }
    val replies =
        plan.lanes.map { entry ->
            key(entry.id) {
                readParallelAnswer(backend, entry.child, anchor, entry, refresh, onUnauthorized, cache, localHistory)
            }
        }
    val answers =
        plan.lanes.mapIndexed { index, lane ->
            val reply = replies[index]
            val body = reply.text
            if (lane.child != null && !body.isNullOrBlank()) {
                BranchExcerpt("方案 ${if (index == 0) "A" else "B"}", lane.child, reply.rowId, body)
            } else {
                null
            }
        }
    val selected = picked.forCurrentAnswers(answers.filterNotNull())
    LaunchedEffect(selected) { if (picked != selected) picked = selected }
    SourceQuote(anchor)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { onOpenSource(anchor.sessionId, anchor.rowId) }) { Text("回到分叉位置") }
        OutlinedButton(onClick = { showOriginal = !showOriginal }) { Text(if (showOriginal) "收起原回复" else "查看原回复") }
    }
    if (showOriginal) {
        val original =
            readParallelAnswer(backend, anchor.sessionId, anchor, null, refresh, onUnauthorized, cache, localHistory)
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesTonalBadge(text = "原回复", tone = HermesBadgeTone.Neutral, tabular = false)
            ParallelAnswerBody("原回复", original.text, original.status)
        }
    }
    if (onReturnToSource != null && answers.any { it != null }) {
        FilledTonalButton(
            onClick = {
                selecting = !selecting
                if (!selecting) picked = emptyList()
                failed = false
            },
        ) { Text(if (selecting) "取消摘录" else "带回原对话") }
        if (selecting) {
            Text(
                text = "长按选取需要的片段，也可以选用整条回复。",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    @Composable
    fun LaneCard(
        entry: ParallelLane,
        index: Int,
        modifier: Modifier,
    ) {
        val name = "方案 ${if (index == 0) "A" else "B"}"
        val reply = replies[index]
        val answer = answers[index]
        Column(
            modifier
                .hermesTonalSurface(level = HermesSurfaceLevel.Low, shape = MaterialTheme.shapes.large)
                .padding(16.dp)
                .testTag("parallel-lane-${index + 1}"),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesTonalBadge(text = name, tone = HermesBadgeTone.Primary, tabular = false)
            (if (entry.direct) reply.question else entry.question)?.let {
                Text(it, color = scheme.onSurface, style = MaterialTheme.typography.titleMediumEmphasized)
            }
            val pending = preparing[entry.id] == true
            val canResume = anchor.role == "assistant" || entry.fence != null
            val status =
                when {
                    pending -> "正在准备分支…"
                    !canResume -> "这个旧方案尚未启动。请在助手回答下点 Fork 创建分支。"
                    entry.direct && entry.child != null -> reply.status
                    !entry.submitted -> failures[entry.id] ?: "方案已保存在手机，等待启动。"
                    else -> reply.status
                }
            ParallelAnswerBody(
                name,
                reply.text,
                status,
                onSelected =
                    if (selecting && answer != null) {
                        { exact ->
                            picked = selected.pick(answer, exact)
                            failed = false
                            true
                        }
                    } else {
                        null
                    },
            )
            if (selecting && answer != null) {
                val choices = selected.filter { it.sessionId == answer.sessionId }
                if (answer !in choices) {
                    TextButton(onClick = { picked = selected.pick(answer, answer.text) }) { Text("选用$name 整条回复") }
                }
                for (choice in choices) {
                    TextButton(onClick = { picked = selected - choice }) {
                        Text("移除摘录 · ${choice.text}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            if (!entry.submitted && !pending && canResume && (!entry.direct || entry.child == null)) {
                TextButton(onClick = { onRetry(entry) }) { Text("继续启动$name") }
            }
            entry.child?.let { id ->
                FilledTonalButton(onClick = { onOpenSession(id) }, enabled = !pending) { Text("进入$name") }
            }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (maxWidth >= 620.dp && plan.lanes.size > 1) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                plan.lanes.forEachIndexed { index, lane -> key(lane.id) { LaneCard(lane, index, Modifier.weight(1f)) } }
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                plan.lanes.forEachIndexed { index, lane -> key(lane.id) { LaneCard(lane, index, Modifier.fillMaxWidth()) } }
            }
        }
    }
    if (selecting && onReturnToSource != null) {
        FilledTonalButton(
            onClick = {
                val allowed = (selected.map { it.sessionId } + anchor.sessionId).all { cache?.canUseLocalComparison(it) != false }
                failed = !allowed || !onReturnToSource(anchor.sessionId, selected.toComparisonDraft())
                if (!failed) {
                    selecting = false
                    picked = emptyList()
                }
            },
            enabled = selected.isNotEmpty(),
        ) { Text("加入原对话草稿（${selected.size}）") }
        if (failed) {
            SettingsNoticeCard(text = "未能加入原对话草稿，请检查会话是否可编辑后重试。", tone = HermesBadgeTone.Warning)
        }
    }
}

@Composable
internal fun ParallelAnswerBody(
    label: String,
    text: String?,
    status: String,
    onSelected: ((String) -> Boolean)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    if (text == null) {
        Text(status, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        return
    }
    var expanded by rememberSaveable(label) { mutableStateOf(false) }
    var overflow by remember(text) { mutableStateOf(false) }
    TranscriptSelection("选用这段", onSelected) {
        Text(
            text = text,
            color = scheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = if (expanded) Int.MAX_VALUE else 8,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow },
        )
    }
    if (overflow || expanded) {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起全文" else "展开全文") }
    }
}
