package app.hermes.android

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class TimelineSource(
    val client: ScheduledTaskClient,
    val cache: WorkspaceReadCache?,
)

private class TimelinePlan(
    val source: TimelineSource,
    val task: ScheduledTask,
    val bot: String?,
) {
    val key = "${source.client.profile}:${task.id}"
}

private val eventTime = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val eventDay = DateTimeFormatter.ofPattern("MM月dd日 E", Locale.CHINA)

@Composable
internal fun ScheduledTimeline(
    rows: List<ScheduledTaskRowItem>,
    sources: Map<String, TimelineSource>,
    revision: Int,
    loaded: Boolean,
    onOpen: (ScheduledTask, String?) -> Unit,
    onInquiry: (ScheduledInquiry) -> Boolean,
    onUnauthorized: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val owner = LocalActivity.current as? LifecycleOwner
    var day by rememberSaveable { mutableLongStateOf(LocalDate.now().toEpochDay()) }
    val selected = LocalDate.ofEpochDay(day)
    val zone = ZoneId.systemDefault()
    val currentInquiry by rememberUpdatedState(onInquiry)
    val currentUnauthorized by rememberUpdatedState(onUnauthorized)
    var count by rememberSaveable { mutableIntStateOf(8) }
    var limit by rememberSaveable { mutableIntStateOf(20) }
    val plans =
        remember(rows, sources) {
            rows
                .mapNotNull { row ->
                    val profile = row.ownerProfile ?: row.task.profile ?: return@mapNotNull null
                    val source = sources[profile] ?: return@mapNotNull null
                    if (row.task.profile != profile || source.client.profile != profile) return@mapNotNull null
                    TimelinePlan(source, row.task, row.ownerLabel)
                }.distinctBy { it.key }
                .sortedByDescending { taskInstant(it.task.last) }
        }
    val visible = remember(plans, count) { plans.take(count) }
    val byKey = remember(visible) { visible.associateBy { it.key } }
    val history =
        remember(visible) {
            mutableStateMapOf<String, ScheduledHistoryRead>().apply {
                for (plan in visible) {
                    val cache = plan.source.cache ?: continue
                    if (!cache.cannotReadRuns(plan.task.id)) {
                        (cache.cachedRuns(plan.task.id, limit) ?: cache.cachedRuns(plan.task.id, 20))?.let { put(plan.key, it) }
                    }
                }
            }
        }
    val failures = remember(visible) { mutableStateMapOf<String, Boolean>() }
    var loading by remember(visible) { mutableStateOf(visible.isNotEmpty()) }
    var now by remember { mutableStateOf(Instant.now()) }
    for ((name, source) in sources) {
        key(name, source) {
            LaunchedEffect(visible) {
                val cache = source.cache ?: return@LaunchedEffect
                cache.accessRevision.collect {
                    for (plan in visible) {
                        if (plan.source === source && cache.cannotReadRuns(plan.task.id)) {
                            history.remove(plan.key)
                            failures[plan.key] = true
                        }
                    }
                }
            }
        }
    }
    LaunchedEffect(visible, limit, revision, owner) {
        suspend fun read() {
            var force = revision > 0
            do {
                loading = true
                for (plan in visible) {
                    val client = plan.source.client
                    val cache = plan.source.cache
                    try {
                        val result = client.jobRuns(plan.task.id, limit, cache, force, fromTimeline = true)
                        currentCoroutineContext().ensureActive()
                        if (cache?.cannotReadRuns(plan.task.id) != true) {
                            history[plan.key] = result
                            failures.remove(plan.key)
                        }
                    } catch (error: ApiException) {
                        currentCoroutineContext().ensureActive()
                        failures[plan.key] = true
                        if (error.httpCode in setOf(401, 403, 404)) history.remove(plan.key)
                        if (error.httpCode == 401) {
                            currentUnauthorized()
                            return
                        }
                    }
                }
                now = Instant.now()
                loading = false
                if (owner == null || visible.isEmpty()) break
                delay(60_000L)
                force = true
            } while (true)
        }
        if (owner == null) read() else owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { read() }
    }
    val events =
        visible
            .flatMap { plan ->
                val runs = history[plan.key]?.rows.orEmpty()
                scheduledEvents(plan.task, plan.source.client.profile, runs, now, zone)
            }.filter { it.time.atZone(zone).toLocalDate() == selected }
            .sortedBy { it.time }
    val partial = failures.isNotEmpty() || history.values.any { it.withheld || it.rows == null }
    val older = history.values.any { (it.rows?.size ?: 0) >= limit }
    val scheme = MaterialTheme.colorScheme
    var checking by remember(visible, day, revision, limit) { mutableStateOf<String?>(null) }
    var problem by remember(visible, day, revision) { mutableStateOf("") }
    val scope = key(visible, day, revision, limit) { rememberCoroutineScope() }

    fun open(event: ScheduledEvent) {
        if (checking != null) return
        val plan = byKey["${event.profile}:${event.job}"] ?: return
        val client = plan.source.client
        val cache = plan.source.cache
        val expected = event.inquiry
        if (expected == null) {
            onOpen(plan.task, event.profile)
            return
        }
        checking = event.key
        problem = ""
        scope.launch {
            try {
                val verified = client.verifyInquiry(expected, limit, zone)
                currentCoroutineContext().ensureActive()
                if (verified == null ||
                    history[plan.key]?.rows.orEmpty().none { it.id == expected.session } ||
                    cache?.cannotReadRun(event.job, expected.session) == true
                ) {
                    problem = "本次执行无法核实，请刷新后再试"
                    return@launch
                }
                val ambiguous =
                    events.count {
                        it.profile == event.profile && it.name == event.name && it.time.epochSecond == event.time.epochSecond
                    } > 1
                val question =
                    if (ambiguous) {
                        verified.copy(message = verified.message + "\n同名同刻有多条记录，计划 ${event.job}。请先核实能否唯一定位。")
                    } else {
                        verified
                    }
                if (!currentInquiry(question)) problem = "无法打开该 Bot 的私聊草稿，请确认权限后再试"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) currentUnauthorized()
                if (error.httpCode in setOf(401, 403, 404)) history.remove(plan.key)
                problem = "本次执行无法核实，请刷新后再试"
            } finally {
                checking = null
            }
        }
    }

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TextButton(onClick = { day-- }) { Text("前一天") }
            TextButton(onClick = { day = LocalDate.now().toEpochDay() }) {
                val prefix = if (selected == LocalDate.now()) "今天 · " else ""
                Text(prefix + eventDay.format(selected), Modifier.semantics { contentDescription = "回到今天" })
            }
            TextButton(onClick = { day++ }) { Text("后一天") }
        }
        val notice =
            when {
                problem.isNotEmpty() -> problem
                checking != null -> "正在核对执行记录…"
                partial -> "部分历史暂时无法核实，显示可用的记录"
                plans.size > visible.size -> "已载入 ${visible.size} 项计划，可在下方继续读取"
                older -> "每项计划最多显示最近 $limit 条记录"
                else -> ""
            }
        if (notice.isNotEmpty()) {
            Text(
                notice,
                color = if (problem.isNotEmpty()) scheme.error else scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        key(day) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                if (events.isEmpty()) {
                    item("empty") {
                        val label =
                            when {
                                loading || !loaded -> "正在读取安排…"
                                plans.isEmpty() && !partial -> "暂无可见计划"
                                else -> "已载入的记录中没有这一天的安排"
                            }
                        Text(label, modifier = Modifier.padding(20.dp), color = scheme.onSurfaceVariant)
                    }
                }
                itemsIndexed(events, key = { _, event -> event.key }) { index, event ->
                    val plan = byKey.getValue("${event.profile}:${event.job}")
                    val action = if (event.inquiry != null) "到会话问询" else "管理计划"
                    val time = eventTime.withZone(zone).format(event.time)
                    val converted =
                        event.planZone?.takeIf { raw ->
                            runCatching { ZoneId.of(raw).rules.getOffset(event.time) != zone.rules.getOffset(event.time) }
                                .getOrDefault(false)
                        }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index, events.size)
                                .combinedClickable(
                                    enabled = checking == null,
                                    onClickLabel = action,
                                    onLongClickLabel = "管理计划",
                                    onLongClick = { onOpen(plan.task, event.profile) },
                                    onClick = { open(event) },
                                ).padding(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(time, style = MaterialTheme.typography.bodyMedium.tabular(), color = scheme.onSurfaceVariant)
                        Column(Modifier.weight(1f)) {
                            Text(event.name, style = MaterialTheme.typography.titleSmall)
                            plan.bot?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant) }
                            if (converted != null) {
                                Text("已从 $converted 换算", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                            }
                        }
                        Text(
                            text = event.status,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (event.inquiry != null) scheme.primary else scheme.onSurfaceVariant,
                        )
                    }
                }
                if (plans.size > visible.size || older && limit < 100) {
                    item("more") {
                        TextButton(
                            onClick = { if (plans.size > visible.size) count += 8 else limit += 20 },
                            enabled = !loading && checking == null,
                        ) { Text(if (plans.size > visible.size) "载入更多计划" else "查看更早记录") }
                    }
                }
            }
        }
    }
}
