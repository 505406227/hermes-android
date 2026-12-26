package app.hermes.android

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

internal fun timelineDocumentRunLabel(run: ScheduledRun): Pair<String, HermesBadgeTone> {
    val upper = run.title.trim().uppercase(Locale.ROOT)
    return when {
        run.active -> "执行中" to HermesBadgeTone.Waiting
        upper.startsWith("FAILED") -> "失败" to HermesBadgeTone.Danger
        upper.startsWith("CANCELLED") || upper.startsWith("CANCELED") -> "已取消" to HermesBadgeTone.Warning
        upper.startsWith("MISSED") -> "已错过" to HermesBadgeTone.Warning
        upper.startsWith("COMPLETED") -> "已完成" to HermesBadgeTone.Success
        run.document -> "脚本/账本" to HermesBadgeTone.Secondary
        run.confirmedSession -> "已结束" to HermesBadgeTone.Success
        else -> "状态待确认" to HermesBadgeTone.Neutral
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScheduledTimeline(
    rows: List<ScheduledTaskRowItem>,
    onlyProfile: String?,
    sources: Map<String, TimelineSource>,
    revision: Int,
    loaded: Boolean,
    onOpen: (ScheduledTask, String?) -> Unit,
    onInquiry: (ScheduledInquiry) -> Boolean,
    onUnauthorized: () -> Unit,
    modifier: Modifier = Modifier,
    onManageAll: (() -> Unit)? = null,
) {
    val owner = LocalActivity.current as? LifecycleOwner
    var day by rememberSaveable { mutableLongStateOf(LocalDate.now().toEpochDay()) }
    val selected = LocalDate.ofEpochDay(day)
    val zone = ZoneId.systemDefault()
    val currentInquiry by rememberUpdatedState(onInquiry)
    val currentUnauthorized by rememberUpdatedState(onUnauthorized)
    val limit = if (selected.isBefore(LocalDate.now(zone))) 100 else 20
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
    // Keep per-job reads alive when the user switches between one Bot and all Bots.
    val history = remember(sources) { mutableStateMapOf<String, ScheduledHistoryRead>() }
    val pending = remember(sources) { mutableStateMapOf<String, Boolean>() }
    val permits = remember { Semaphore(4) }
    var now by remember { mutableStateOf(Instant.now()) }
    for (plan in plans) {
        key(plan.key, plan.source) {
            val cache = plan.source.cache
            val id = plan.task.id
            DisposableEffect(plan.key, cache) {
                if (cache != null && !cache.cannotReadRuns(id)) {
                    (cache.cachedRuns(id, limit, plan.source.client.profile) ?: cache.cachedRuns(id, 20, plan.source.client.profile))?.let {
                        history[plan.key] =
                            it
                    }
                }
                onDispose {
                    history.remove(plan.key)
                    pending.remove(plan.key)
                }
            }
            LaunchedEffect(cache) {
                cache?.accessRevision?.collect {
                    if (cache.cannotReadRuns(id)) history.remove(plan.key)
                }
            }
            LaunchedEffect(limit, revision, owner, plan.task.last) {
                suspend fun read() {
                    var force = revision > 0
                    do {
                        pending[plan.key] = true
                        try {
                            val result =
                                permits.withPermit {
                                    plan.source.client.jobRuns(id, limit, cache, force, fromTimeline = true)
                                }
                            currentCoroutineContext().ensureActive()
                            if (cache?.cannotReadRuns(id) != true) history[plan.key] = result
                        } catch (error: ApiException) {
                            currentCoroutineContext().ensureActive()
                            if (error.httpCode in setOf(401, 403, 404)) history.remove(plan.key)
                            if (error.httpCode == 401) {
                                currentUnauthorized()
                                return
                            }
                        } finally {
                            pending.remove(plan.key)
                        }
                        now = Instant.now()
                        if (owner == null) break
                        delay(60_000L)
                        force = true
                    } while (true)
                }
                if (owner == null) read() else owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { read() }
            }
        }
    }
    val visible =
        remember(plans, onlyProfile) {
            plans.filter { onlyProfile == null || it.source.client.profile == onlyProfile }
        }
    val byKey = remember(visible) { visible.associateBy { it.key } }
    val runsByEventKey = remember { mutableMapOf<String, ScheduledRun>() }
    runsByEventKey.clear()
    val events =
        visible
            .flatMap { plan ->
                val read = history[plan.key]
                val ownerProfile = plan.source.client.profile
                val combined = read?.rows.orEmpty().filter { it.profile == ownerProfile }
                for (run in combined) {
                    runsByEventKey["$ownerProfile:${plan.task.id}:run:${run.id}"] = run
                }
                scheduledEvents(plan.task, ownerProfile, combined, now, zone)
            }.filter { it.time.atZone(zone).toLocalDate() == selected }
            .sortedBy { it.time }
    val today = LocalDate.now(zone)
    val isToday = selected == today
    val shownPlanKeys = events.mapTo(mutableSetOf()) { "${it.profile}:${it.job}" }
    val runningPlans =
        if (isToday) {
            visible.filter { it.task.isRunning && it.key !in shownPlanKeys }
        } else {
            emptyList()
        }
    val pausedPlans =
        visible.filter { it.task.paused || (!it.task.enabled && !it.task.terminal) }
    val pausedKeys = pausedPlans.mapTo(mutableSetOf()) { it.key }
    val runningKeys = runningPlans.mapTo(mutableSetOf()) { it.key }
    val otherDayPlans =
        visible
            .filter { it.key !in shownPlanKeys && it.key !in pausedKeys && it.key !in runningKeys }
            .sortedWith(
                compareBy<TimelinePlan>(
                    { !it.task.scheduleEnabled },
                    { taskInstant(it.task.next)?.toEpochMilli() ?: Long.MAX_VALUE },
                    { it.task.name.lowercase(Locale.ROOT) },
                ),
            )
    val loading = visible.any { pending[it.key] == true }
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
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            TextButton(onClick = { day-- }, modifier = Modifier.heightIn(min = 48.dp)) { Text("前一天") }
            TextButton(onClick = { day = LocalDate.now().toEpochDay() }, modifier = Modifier.heightIn(min = 48.dp)) {
                val prefix = if (selected == LocalDate.now()) "今天 · " else ""
                Text(prefix + eventDay.format(selected), Modifier.semantics { contentDescription = "回到今天" })
            }
            TextButton(onClick = { day++ }, modifier = Modifier.heightIn(min = 48.dp)) { Text("后一天") }
        }
        if (problem.isNotEmpty()) {
            Text(
                problem,
                color = scheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        if (visible.any { history[it.key]?.withheld == true }) {
            Text(
                "部分记录无法核实所属 Bot，已隐藏。",
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }
        key(day, onlyProfile) {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("scheduled-timeline-list"),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                if (visible.isEmpty() && (!loaded || loading)) {
                    item(key = "shimmer") {
                        HermesShimmerList(count = 4, lines = 2)
                    }
                } else if (visible.isEmpty() && loaded && !loading) {
                    item("empty") {
                        WorkbenchEmpty("还没有定时任务", schedule = true, modifier = Modifier.fillParentMaxSize())
                    }
                } else {
                    if (runningPlans.isNotEmpty()) {
                        item(key = "section:running") {
                            SettingsSectionHeader("正在执行（${runningPlans.size}）")
                        }
                        itemsIndexed(runningPlans, key = { _, plan -> "running:${plan.key}" }) { index, plan ->
                            TimelineSupplementalPlanRow(
                                plan = plan,
                                showBot = onlyProfile == null,
                                index = index,
                                count = runningPlans.size,
                                subtitle = plan.task.schedule.label(timezone = plan.task.timezone),
                                onClick = { onOpen(plan.task, plan.source.client.profile) },
                            )
                        }
                    }
                    if (events.isEmpty() && loaded && !loading && runningPlans.isEmpty()) {
                        item(key = "empty-day") {
                            SettingsNoticeCard(
                                text =
                                    if (pausedPlans.isNotEmpty() || otherDayPlans.isNotEmpty()) {
                                        "这一天没有安排，下方可查看已暂停或其他日期的计划。"
                                    } else {
                                        "这一天没有安排"
                                    },
                                tone = HermesBadgeTone.Neutral,
                                modifier = Modifier.testTag("timeline-empty-day"),
                            )
                        }
                    }
                    for ((profile, group) in events.groupBy { it.profile }) {
                        if (onlyProfile == null) {
                            item(key = "bot:$profile") {
                                val first = group.first()
                                ScheduledBotHeading(byKey.getValue("$profile:${first.job}").bot ?: profile)
                            }
                        }
                        itemsIndexed(group, key = { _, event -> event.key }) { index, event ->
                            val plan = byKey.getValue("${event.profile}:${event.job}")
                            val matchedRun = runsByEventKey[event.key]
                            val action = if (event.inquiry != null) "到会话问询" else "管理计划"
                            val time = eventTime.withZone(zone).format(event.time)
                            val converted =
                                event.planZone?.takeIf { raw ->
                                    runCatching { ZoneId.of(raw).rules.getOffset(event.time) != zone.rules.getOffset(event.time) }
                                        .getOrDefault(false)
                                }
                            val (statusText, statusTone) =
                                if (matchedRun != null && matchedRun.document) {
                                    timelineDocumentRunLabel(matchedRun)
                                } else {
                                    event.status to if (event.inquiry != null) HermesBadgeTone.Secondary else HermesBadgeTone.Neutral
                                }
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .hermesSegmentedCard(index, group.size)
                                        .combinedClickable(
                                            enabled = checking == null,
                                            onClickLabel = action,
                                            onLongClickLabel = "管理计划",
                                            onLongClick = { onOpen(plan.task, event.profile) },
                                            onClick = { open(event) },
                                        ).padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = time,
                                        style = MaterialTheme.typography.bodyMedium.tabular(),
                                        color = scheme.onSurfaceVariant,
                                    )
                                    HermesTonalBadge(
                                        text = statusText,
                                        tone = statusTone,
                                        tabular = false,
                                    )
                                }
                                Text(
                                    text = event.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = scheme.onSurface,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (converted != null) {
                                    Text(
                                        text = "已从 $converted 换算",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                    )
                                }
                                if (matchedRun != null && matchedRun.document && matchedRun.preview.isNotBlank()) {
                                    Text(
                                        text = matchedRun.preview,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    if (pausedPlans.isNotEmpty()) {
                        item(key = "section:paused") {
                            SettingsSectionHeader("已暂停 / 未启用（${pausedPlans.size}）")
                        }
                        itemsIndexed(pausedPlans, key = { _, plan -> "paused:${plan.key}" }) { index, plan ->
                            val scheduleText = plan.task.schedule.label(timezone = plan.task.timezone)
                            TimelineSupplementalPlanRow(
                                plan = plan,
                                showBot = onlyProfile == null,
                                index = index,
                                count = pausedPlans.size,
                                subtitle = "$scheduleText · 点击查看或启用",
                                onClick = { onOpen(plan.task, plan.source.client.profile) },
                                tag = "timeline-paused:${plan.task.id}",
                            )
                        }
                    }
                    if (otherDayPlans.isNotEmpty()) {
                        item(key = "section:other-days") {
                            SettingsSectionHeader("其他日期的计划（${otherDayPlans.size}）")
                        }
                        itemsIndexed(otherDayPlans, key = { _, plan -> "other:${plan.key}" }) { index, plan ->
                            val scheduleText = plan.task.schedule.label(timezone = plan.task.timezone)
                            val nextText =
                                if (plan.task.scheduleEnabled && plan.task.next.isNotBlank()) {
                                    "下次 ${taskDeviceTime(plan.task.next, plan.task.timezone, zone)}"
                                } else {
                                    listOf(taskDeviceTime(plan.task.last, plan.task.timezone, zone), taskResultStatus(plan.task.lastStatus))
                                        .filter(String::isNotBlank)
                                        .joinToString(" · ")
                                }
                            TimelineSupplementalPlanRow(
                                plan = plan,
                                showBot = onlyProfile == null,
                                index = index,
                                count = otherDayPlans.size,
                                subtitle = listOf(scheduleText, nextText).filter(String::isNotBlank).joinToString("\n"),
                                onClick = { onOpen(plan.task, plan.source.client.profile) },
                                tag = "timeline-other:${plan.task.id}",
                            )
                        }
                    }
                    if (onManageAll != null && visible.isNotEmpty()) {
                        item(key = "manage-all") {
                            HermesButton(
                                text = "查看全部计划（${visible.size}）",
                                onClick = onManageAll,
                                style = HermesButtonStyle.Tonal,
                                maxLines = 3,
                                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("timeline-manage-all"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimelineSupplementalPlanRow(
    plan: TimelinePlan,
    showBot: Boolean,
    index: Int,
    count: Int,
    subtitle: String,
    onClick: () -> Unit,
    tag: String? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val job = plan.task
    val tone =
        when {
            job.isRunning -> HermesBadgeTone.Waiting
            job.paused -> HermesBadgeTone.Warning
            job.state == "completed" -> HermesBadgeTone.Success
            job.state == "failed" || job.state == "error" -> HermesBadgeTone.Danger
            !job.enabled -> HermesBadgeTone.Neutral
            else -> HermesBadgeTone.Success
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index, count)
                .let { if (tag != null) it.testTag(tag) else it }
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showBot) {
                Text(
                    text = plan.bot?.takeIf(String::isNotBlank) ?: plan.source.client.profile,
                    color = scheme.primary,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            HermesTonalBadge(text = job.stateLabel, tone = tone, tabular = false)
        }
        Text(
            text = job.name,
            color = scheme.onSurface,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall.tabular(),
            )
        }
    }
}
