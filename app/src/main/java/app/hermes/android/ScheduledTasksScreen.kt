package app.hermes.android

import android.content.res.Resources
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesWallpaperArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.ZoneId

private data class ScheduledWriteCheck(
    val accepted: ScheduledTask,
    val expectedEnabled: Boolean?,
    val run: Boolean,
    val ownerProfile: String? = null,
) {
    fun feedback(current: ScheduledTask?): String =
        when {
            current == null -> "暂未找到任务，请刷新后查看"
            expectedEnabled != null && current.scheduleEnabled != expectedEnabled -> "更改未生效，当前为「${current.stateLabel}」"
            !run &&
                expectedEnabled == null &&
                (
                    accepted.name != current.name ||
                        accepted.prompt != current.prompt ||
                        accepted.schedule.kind != current.schedule.kind ||
                        accepted.schedule.value != current.schedule.value ||
                        accepted.timezone != current.timezone ||
                        accepted.deliver != current.deliver
                ) ->
                "任务已在别处修改，请检查内容。"
            else -> ""
        }
}

internal fun findConfirmedCronTaskForWriteCheck(
    taskId: String,
    ownerProfile: String?,
    allBotsOverview: Boolean,
    jobs: List<ScheduledTask>,
    multiBotJobs: List<MultiBotCronJobItem>,
): ScheduledTask? {
    val cleanOwner = ownerProfile?.trim()?.takeIf(String::isNotEmpty)
    if (allBotsOverview) {
        val exactMulti =
            multiBotJobs
                .firstOrNull { item ->
                    item.task.id == taskId && (cleanOwner == null || item.ownerProfile == cleanOwner)
                }?.task
        if (exactMulti != null) return exactMulti
    }
    return jobs.firstOrNull { it.id == taskId && (cleanOwner == null || it.profile == cleanOwner) }
        ?: multiBotJobs
            .firstOrNull { item ->
                item.task.id == taskId && (cleanOwner == null || item.ownerProfile == cleanOwner)
            }?.task
}

internal fun canCancelScheduledRun(
    job: ScheduledTask,
    allowItemWrites: Boolean,
    supportsCancelRun: Boolean,
    hasCancelHandler: Boolean,
): Boolean = allowItemWrites && supportsCancelRun && hasCancelHandler && job.canCancelLiveExecution

internal fun mergeScheduledTaskDetail(
    existing: ScheduledTask?,
    incoming: ScheduledTask,
): ScheduledTask =
    if (incoming.liveRunning == null && existing?.liveRunning != null) {
        incoming.copy(liveRunning = existing.liveRunning, liveExecutionId = existing.liveExecutionId)
    } else {
        incoming
    }

internal fun removeScheduledTaskRows(
    taskId: String,
    ownerProfile: String,
    currentProfile: String,
    jobs: List<ScheduledTask>,
    multiBotJobs: List<MultiBotCronJobItem>,
): Pair<List<ScheduledTask>, List<MultiBotCronJobItem>> {
    val cleanOwner = ownerProfile.trim()
    val updatedJobs =
        if (cleanOwner == currentProfile) {
            jobs.filterNot { it.id == taskId && (it.profile == null || it.profile == cleanOwner) }
        } else {
            jobs
        }
    val updatedMulti =
        multiBotJobs.filterNot { item ->
            item.ownerProfile == cleanOwner && item.task.id == taskId
        }
    return updatedJobs to updatedMulti
}

internal fun shouldShowMultiBotCronToggle(authorizedBotCount: Int): Boolean = authorizedBotCount >= 2

internal fun resolveOwnerClientForCronTask(
    ownerProfile: String?,
    defaultClient: ScheduledTaskClient,
    clientForProfile: ((String) -> ScheduledTaskClient)?,
): ScheduledTaskClient? {
    val cleanOwner = ownerProfile?.trim()?.takeIf(String::isNotEmpty) ?: return defaultClient
    if (cleanOwner == defaultClient.profile) return defaultClient
    return clientForProfile?.invoke(cleanOwner)?.takeIf { it.profile == cleanOwner }
}

internal fun resolveCronRoomDeliveryTargets(
    targetProfile: String?,
    authorizedOwners: Set<String>,
    hostedGroupTargets: List<CronRoomDeliveryOption>,
    clientAuthorizedRooms: Set<String>,
): List<CronRoomDeliveryOption> {
    val cleanTarget = targetProfile?.trim()?.takeIf(String::isNotEmpty) ?: return emptyList()
    if (cleanTarget !in authorizedOwners || clientAuthorizedRooms.isEmpty()) return emptyList()
    return hostedGroupTargets.filter { room ->
        room.hostProfile in authorizedOwners && room.wireTarget in clientAuthorizedRooms
    }
}

internal fun sortMultiBotCronJobs(items: List<MultiBotCronJobItem>): List<MultiBotCronJobItem> =
    items.sortedWith(
        compareByDescending<MultiBotCronJobItem> { it.task.isRunning }
            .thenByDescending { it.task.scheduleEnabled }
            .thenBy { it.ownerLabel.lowercase() }
            .thenBy { it.task.name.lowercase() },
    )

internal enum class ScheduledOperation(
    val action: String,
    val review: String,
) {
    CREATE("创建任务", "请先查看任务列表，避免重复创建"),
    EDIT("保存更改", "请先核对任务内容，避免重复保存"),
    RUN("运行任务", "请先查看最近一次执行，避免重复运行"),
    PAUSE("暂停任务", "请先查看任务是否已暂停"),
    RESUME("恢复任务", "请先查看任务是否已恢复"),
    CANCEL("取消运行", "请先查看本次运行是否已取消"),
    DELETE("删除任务", "请先查看任务是否已删除"),
}

internal fun isBlueprintInstantiateUnresolved(
    postAttempted: Boolean,
    error: ApiException,
): Boolean {
    if (!postAttempted) return false
    if (error is AuthRefreshBackoffApiException ||
        error is ServiceReadDeferred ||
        error is ScheduledTargetChanged ||
        error is ScheduledDraftConflict ||
        error is ScheduledTaskPausedException
    ) {
        return false
    }
    if (!error.maybeAccepted && error.httpCode in setOf(400, 401, 403, 404, 405, 422, 429)) return false
    return error.maybeAccepted ||
        error.httpCode == 409 ||
        error.httpCode == 424 ||
        error.httpCode in 500..599 ||
        error.httpCode in setOf(0, 408)
}

internal fun scheduledFailure(
    error: ApiException,
    operation: ScheduledOperation? = null,
    resources: Resources? = null,
): String =
    when {
        error is CronActivationProblem -> error.message.orEmpty()
        error is ScheduledTargetChanged || error is ScheduledDraftConflict || error is ScheduledTaskPausedException ->
            error.message.orEmpty()
        error is ServiceReadDeferred ->
            resources?.let { error.localizedMessage(it) }
                ?: error.message.orEmpty().ifBlank { "服务暂时冷却中，请稍后重试" }
        error is AuthRefreshBackoffApiException ->
            error.message.orEmpty().ifBlank { "服务暂时冷却中，请稍后重试" }
        error is ScheduledCreateRetryForbidden && error.followUpFailed && error.savedId != null ->
            "计划已创建并启用，但部分高级选项未能保存，请进入详情核对"
        error is ScheduledCreateRetryForbidden && error.savedId != null -> "任务已保存，请检查定时设置"
        error is ScheduledCreateRetryForbidden -> ScheduledOperation.CREATE.review
        operation != null && error.maybeAccepted -> operation.review
        error.httpCode == 401 -> "请重新登录"
        error.httpCode == 403 -> "无法访问此任务，请检查所选 Bot"
        error.httpCode == 404 && operation != ScheduledOperation.CREATE -> "找不到此任务，请刷新列表"
        error.httpCode == 405 -> "此服务器不支持这项操作"
        error.httpCode == 409 && operation == ScheduledOperation.RUN -> "任务正在运行"
        error.httpCode == 409 -> "任务有变化，请刷新后查看"
        operation == null -> "无法读取任务，请稍后刷新"
        error.httpCode in listOf(400, 422) && operation in listOf(ScheduledOperation.CREATE, ScheduledOperation.EDIT) ->
            "请检查任务设置后再保存"
        else -> "未能${operation.action}，请稍后再试"
    }

internal data class CronCancelFeedback(
    val message: String = "",
    val markUnsupported: Boolean = false,
    val markUncertain: Boolean = false,
    val shouldRefresh: Boolean = false,
)

internal fun cronCancelFeedback(outcome: CronCancelOutcome): CronCancelFeedback =
    when (outcome) {
        CronCancelOutcome.Cancelled ->
            CronCancelFeedback(
                shouldRefresh = true,
            )
        CronCancelOutcome.NotRunning ->
            CronCancelFeedback(
                shouldRefresh = true,
            )
        CronCancelOutcome.Unsupported ->
            CronCancelFeedback(
                message = "此服务器不支持取消运行",
                markUnsupported = true,
            )
        is CronCancelOutcome.Uncertain ->
            CronCancelFeedback(
                message = "无法确认是否取消，请刷新后查看",
                markUncertain = true,
                shouldRefresh = true,
            )
        is CronCancelOutcome.Rejected ->
            CronCancelFeedback(
                message = "暂时无法取消，请稍后重试",
            )
    }

private class ScheduledEditorOptions {
    var targets by mutableStateOf<List<CronDeliveryTargetOption>>(emptyList())
    var blueprints by mutableStateOf<List<SafeCronBlueprintPrefill>>(emptyList())
    var fullBlueprints by mutableStateOf<List<CronBlueprintItem>>(emptyList())
    var loadedBlueprints by mutableStateOf(false)
    var requestedRefresh by mutableIntStateOf(0)
}

/** Only the mounted editor needs these suggestions. Changing owner cancels both reads. */
@Composable
private fun rememberScheduledEditorOptions(
    client: ScheduledTaskClient?,
    creating: Boolean,
    onLoadCatalog: (String) -> Unit,
    onUnauthorized: () -> Unit,
): ScheduledEditorOptions {
    val choices = remember(client, creating) { ScheduledEditorOptions() }
    LaunchedEffect(choices) {
        if (client == null) return@LaunchedEffect
        onLoadCatalog(client.profile)

        suspend fun read(block: suspend () -> Unit) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized()
            } catch (_: Exception) {
                // A missing or malformed suggestion must not block a local-only job.
            }
        }
        launch { read { choices.targets = client.deliveryTargets() } }
    }
    LaunchedEffect(choices, choices.requestedRefresh) {
        if (client != null && creating) {
            choices.loadedBlueprints = false
            try {
                val catalog = client.blueprints()
                choices.fullBlueprints = catalog
                choices.blueprints = catalog.mapNotNull { it.prefill }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if ((error as? ApiException)?.httpCode == 401) onUnauthorized()
            } finally {
                choices.loadedBlueprints = true
            }
        }
    }
    return choices
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTasksScreen(
    client: ScheduledTaskClient,
    onBack: () -> Unit,
    onUnauthorized: () -> Unit,
    modifier: Modifier = Modifier,
    cache: WorkspaceReadCache? = null,
    drafts: ScheduledDraftStore? = null,
    initialPrompt: String? = null,
    executionBot: String? = null,
    allowItemWrites: Boolean = true,
    onInquiry: (ScheduledInquiry) -> Boolean = { false },
    cacheForProfile: ((String) -> WorkspaceReadCache)? = null,
    onDeleteTask: ((ScheduledTask) -> Unit)? = null,
    deletedTaskIds: Set<String> = emptySet(),
    avatars: Map<String, Bitmap> = emptyMap(),
    supportsCancelRun: Boolean = true,
    onCancelRun: (suspend (ScheduledTask) -> CronCancelOutcome)? = null,
    authorizedBots: List<Pair<String, String>> = emptyList(),
    multiBotJobs: List<MultiBotCronJobItem> = emptyList(),
    onLoadMultiBotJobs: (suspend (Boolean, (String, List<MultiBotCronJobItem>) -> Unit) -> Result<MultiBotCronOverviewResult>)? = null,
    clientForProfile: ((String) -> ScheduledTaskClient)? = null,
    hostedGroupTargets: List<CronRoomDeliveryOption> = emptyList(),
    onLoadCatalog: (String) -> Unit = {},
    catalogForProfile: (String) -> ModelCatalogSnapshot? = { null },
    isSplitSecondary: Boolean = false,
    initialTaskId: String? = null,
    initialBlueprint: String? = null,
    blueprintAllowed: () -> Boolean = { true },
    inWorkbench: Boolean = false,
    scheduleNavigation: ScheduleNavigation = remember { ScheduleNavigation() },
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val owner = LocalActivity.current as? LifecycleOwner
    val reducedMotion = rememberReducedMotion()
    var selected by rememberSaveable(initialTaskId, client.profile) { mutableStateOf(initialTaskId) }
    var selectedOwnerProfile by rememberSaveable(initialTaskId, client.profile) {
        mutableStateOf(client.profile.takeIf { initialTaskId != null })
    }
    var managing by rememberSaveable(client.profile) { mutableStateOf(false) }
    val savedPanels = rememberSaveableStateHolder()
    val owners =
        if (clientForProfile == null && authorizedBots.isEmpty()) {
            setOf(client.profile)
        } else {
            authorizedBots.mapTo(mutableSetOf()) { it.first }
        }
    var allBotsOverview by rememberSaveable(client.profile) { mutableStateOf(false) }
    var editorPrompt by rememberSaveable(client.profile, initialPrompt) { mutableStateOf(initialPrompt) }
    val store = remember(drafts) { drafts ?: ScheduledDraftStore() }
    var draftRevision by remember(client) { mutableIntStateOf(0) }
    val slot =
        remember(store, client.profile, allBotsOverview, editorPrompt, draftRevision) {
            store.open(client.profile, allBotsOverview, editorPrompt)
        }
    var editing by rememberSaveable(client.profile, initialPrompt, initialBlueprint) {
        mutableStateOf((initialPrompt != null || initialBlueprint != null) && !slot.submitted)
    }
    var createTargetProfile by remember(slot, editing) { mutableStateOf(slot.draft?.target) }
    var duplicate by remember(slot, createTargetProfile) { mutableStateOf<ScheduledDraftStore.Slot?>(null) }
    val lostDraftOwner = slot.draft?.target?.let { it !in owners } == true
    LaunchedEffect(slot) {
        if (slot.submitted && selected == null) editing = false
    }
    val saved = remember(client, cache) { cache?.cachedJobs() }
    var jobs by remember(client, cache) { mutableStateOf(saved.orEmpty()) }
    var fetchedMultiBotJobs by remember(client, cache, authorizedBots) {
        val snapshots =
            authorizedBots.flatMap { (profile, name) ->
                val source = if (profile == client.profile) cache else cacheForProfile?.invoke(profile)
                if (source == null || source.cannotReadJob(null)) return@flatMap emptyList()
                source
                    .cachedJobs()
                    .orEmpty()
                    .filter { it.profile == profile && !source.cannotReadJob(it.id) }
                    .map { MultiBotCronJobItem(profile, name, it) }
            }
        mutableStateOf((multiBotJobs + snapshots).distinctBy { it.ownerProfile to it.task.id })
    }
    var failedProfiles by remember(client, authorizedBots) { mutableStateOf(emptySet<String>()) }
    var loaded by remember(client, cache) { mutableStateOf(saved != null) }
    var detail by remember(client, cache, selected, selectedOwnerProfile) {
        mutableStateOf(
            if (selected != null && (selectedOwnerProfile == null || selectedOwnerProfile == client.profile)) {
                cache?.cachedJob(selected!!)
            } else {
                null
            },
        )
    }
    var verified by remember(client, selected, selectedOwnerProfile, authorizedBots) { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var writing by remember { mutableStateOf(false) }
    var confirmingWrite by rememberSaveable(client.profile) { mutableStateOf(false) }
    var pendingOperation by rememberSaveable(client.profile, selectedOwnerProfile, selected) { mutableStateOf<ScheduledOperation?>(null) }
    val uncertain = pendingOperation != null
    var missing by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var recheckList by rememberSaveable(client.profile) { mutableStateOf(false) }
    var writeCheck by remember(client.profile) { mutableStateOf<ScheduledWriteCheck?>(null) }
    var notice by remember(client, cache) { mutableStateOf("") }
    var readError by remember(client, cache, selected) { mutableStateOf("") }
    val waitingForRun = remember { mutableStateMapOf<String, String>() }
    var pendingActionRevision by remember(store) { mutableIntStateOf(0) }
    var blueprintRevision by remember(store) { mutableIntStateOf(0) }
    var cancelUnsupported by remember(client, selectedOwnerProfile) { mutableStateOf(false) }

    val scopedClient =
        remember(selectedOwnerProfile, client, authorizedBots) {
            resolveOwnerClientForCronTask(selectedOwnerProfile, client, clientForProfile)
        }
    val ownerAvailable = scopedClient != null && scopedClient.profile in owners
    val activeClient = scopedClient ?: client
    val activeCache = if (activeClient.profile == client.profile) cache else cacheForProfile?.invoke(activeClient.profile)
    val activePendingAction =
        remember(store, selected, activeClient.profile, pendingActionRevision) {
            selected?.let { store.pendingAction(activeClient.profile, it) }
        }
    val visiblePendingBlueprints =
        remember(store, owners, allBotsOverview, client.profile, blueprintRevision) {
            val scopeProfiles = if (allBotsOverview) owners else setOf(client.profile)
            store.pendingBlueprints(scopeProfiles)
        }
    var detailHistory by remember(activeClient, activeCache, selected, selectedOwnerProfile) {
        mutableStateOf(
            selected?.takeIf { activeCache?.cannotReadRuns(it) != true }?.let { activeCache?.cachedRuns(it, 20, activeClient.profile) },
        )
    }
    var detailHistoryLoading by remember(activeClient, selected, selectedOwnerProfile) { mutableStateOf(false) }
    var detailHistoryError by remember(activeClient, selected, selectedOwnerProfile) { mutableStateOf("") }
    var detailHistoryRevision by remember(activeClient, selected, selectedOwnerProfile) { mutableIntStateOf(0) }
    val authorizedRoomsForDisplay =
        remember(hostedGroupTargets, owners) {
            hostedGroupTargets.filter { it.hostProfile in owners }
        }
    // #153 double-lock: BOTH UI gate AND owner-bound client gate must be true.
    val itemWritesAllowed = ownerAvailable && allowItemWrites && activeClient.allowItemWrites
    LaunchedEffect(scheduleNavigation, owners) { scheduleNavigation.retainOwners(owners) }
    val effectiveBotCount =
        maxOf(
            authorizedBots.size,
            multiBotJobs.map { it.ownerProfile }.distinct().size,
        )
    val showMultiBotToggle =
        shouldShowMultiBotCronToggle(
            authorizedBotCount = effectiveBotCount,
        )
    LaunchedEffect(multiBotJobs) {
        if (multiBotJobs.isNotEmpty()) fetchedMultiBotJobs = multiBotJobs
    }
    LaunchedEffect(showMultiBotToggle, ownerAvailable, authorizedBots, editing, slot) {
        if (!showMultiBotToggle && !editing && !slot.submitted) allBotsOverview = false
        if (!ownerAvailable && selected != null) {
            editing = false
            selected = null
            selectedOwnerProfile = null
            notice = "目标 Bot 已不可用，请重新选择。"
        }
    }
    LaunchedEffect(itemWritesAllowed, selected, activePendingAction, writing) {
        if ((!itemWritesAllowed || (!writing && activePendingAction != null)) && selected != null) {
            editing = false
        }
    }

    val botLabels = remember(authorizedBots) { authorizedBots.toMap() }
    val sortedMultiBot =
        remember(fetchedMultiBotJobs, jobs, botLabels, owners) {
            val other =
                fetchedMultiBotJobs.filter {
                    it.ownerProfile != client.profile && it.ownerProfile in owners && it.task.profile == it.ownerProfile
                }
            val own =
                jobs.filter { it.profile == client.profile && client.profile in owners }.map {
                    MultiBotCronJobItem(client.profile, botLabels[client.profile] ?: client.profile, it)
                }
            sortMultiBotCronJobs(other + own)
        }
    val listRow =
        if (selectedOwnerProfile != null && selectedOwnerProfile != client.profile) {
            sortedMultiBot.firstOrNull { it.task.id == selected && it.ownerProfile == selectedOwnerProfile }?.task
        } else {
            jobs.firstOrNull { it.id == selected }
        }
    val active =
        if (!ownerAvailable || missing) {
            null
        } else {
            detail?.let { mergeScheduledTaskDetail(listRow, it) } ?: listRow
        }

    fun merge(
        row: ScheduledTask,
        targetOwner: String? = null,
    ) {
        val ownerProf = targetOwner ?: selectedOwnerProfile ?: activeClient.profile
        val existing =
            fetchedMultiBotJobs.firstOrNull { it.task.id == row.id && it.ownerProfile == ownerProf }?.task
                ?: jobs.takeIf { ownerProf == client.profile }?.firstOrNull { it.id == row.id }
                ?: detail?.takeIf { it.id == row.id && it.profile == ownerProf }
        val merged = mergeScheduledTaskDetail(existing, row)
        if (merged.id == selected && merged.profile == selectedOwnerProfile) detail = merged
        if (ownerProf == client.profile) {
            jobs = if (jobs.any { it.id == merged.id }) jobs.map { if (it.id == merged.id) merged else it } else listOf(merged) + jobs
        }
        val ownerLabel = botLabels[ownerProf] ?: ownerProf
        fetchedMultiBotJobs =
            if (fetchedMultiBotJobs.any { it.task.id == merged.id && it.ownerProfile == ownerProf }) {
                fetchedMultiBotJobs.map { item ->
                    if (item.task.id == merged.id && item.ownerProfile == ownerProf) item.copy(task = merged) else item
                }
            } else if (allBotsOverview) {
                listOf(MultiBotCronJobItem(ownerProf, ownerLabel, merged)) + fetchedMultiBotJobs
            } else {
                fetchedMultiBotJobs
            }
        val runKey = "$ownerProf:${merged.id}"
        if (waitingForRun[runKey] != merged.last) waitingForRun.remove(runKey)
    }

    // The drawer and split layout observe this callback. Keep its identity stable while reading
    // the write flags synchronously, including the frame before the next recomposition.
    val currentOwnerAvailable by rememberUpdatedState(ownerAvailable)
    val canLeave: () -> Boolean =
        remember(client.profile) {
            { !writing && (!confirmingWrite || !currentOwnerAvailable) }
        }

    fun back() {
        if (!canLeave()) return
        notice = ""
        when {
            (initialPrompt != null || initialBlueprint != null) && (!editing || selected == null) -> onBack()
            editing -> editing = false
            initialTaskId != null && selected == initialTaskId -> onBack()
            selected != null -> {
                selected = null
                selectedOwnerProfile = null
                recheckList = false
                writeCheck = null
            }
            managing -> managing = false
            else -> onBack()
        }
    }
    val foreground = !isSplitSecondary || LocalPaneBackEnabled.current

    fun nested() = selected != null || editing || managing
    if (foreground) {
        scheduleNavigation.Bind(isSplitSecondary, canLeave) {
            if (!nested()) {
                false
            } else {
                back()
                true
            }
        }
    }
    BackHandler(enabled = foreground && (!isSplitSecondary || nested() || !canLeave()), onBack = ::back)

    LaunchedEffect(deletedTaskIds) {
        if (deletedTaskIds.isEmpty()) return@LaunchedEffect
        var updatedJobs = jobs
        var updatedMulti = fetchedMultiBotJobs
        deletedTaskIds.forEach { deletedId ->
            val (nextJobs, nextMulti) =
                removeScheduledTaskRows(
                    taskId = deletedId,
                    ownerProfile = client.profile,
                    currentProfile = client.profile,
                    jobs = updatedJobs,
                    multiBotJobs = updatedMulti,
                )
            updatedJobs = nextJobs
            updatedMulti = nextMulti
            waitingForRun.remove("${client.profile}:$deletedId")
            store.clearPendingAction(client.profile, deletedId)
        }
        jobs = updatedJobs
        fetchedMultiBotJobs = updatedMulti
        pendingActionRevision++
        if (writeCheck?.let { (it.ownerProfile ?: it.accepted.profile) == client.profile && it.accepted.id in deletedTaskIds } == true) {
            writeCheck = null
        }
        if (selectedOwnerProfile != null && selectedOwnerProfile != client.profile) return@LaunchedEffect
        val currentSelected = selected
        if (currentSelected != null && currentSelected in deletedTaskIds) {
            editing = false
            selected = null
            selectedOwnerProfile = null
            detail = null
            missing = false
            notice = ""
        }
    }

    LaunchedEffect(cache, selected, selectedOwnerProfile) {
        if (cache == null || activeClient.profile != client.profile) return@LaunchedEffect
        cache.accessRevision.collect {
            if (cache.cannotReadJob(selected)) {
                if (cache.cannotReadJob(null)) {
                    jobs = emptyList()
                    loaded = false
                    fetchedMultiBotJobs = fetchedMultiBotJobs.filterNot { it.ownerProfile == client.profile }
                } else {
                    jobs = jobs.filterNot { it.id == selected }
                }
                detail = null
                verified = false
                readError = "当前无法访问这些定时任务。"
            }
        }
    }
    // The scope button is a local projection. Changing scope must not restart in-flight reads.
    for (profile in owners) {
        if (profile == client.profile) continue
        val storage = cacheForProfile?.invoke(profile) ?: continue
        LaunchedEffect(storage, profile) {
            storage.accessRevision.collect {
                fetchedMultiBotJobs =
                    fetchedMultiBotJobs.filterNot {
                        it.ownerProfile == profile && storage.cannotReadJob(it.task.id)
                    }
            }
        }
    }
    LaunchedEffect(
        activeClient,
        activeCache,
        selected,
        ownerAvailable,
        authorizedBots,
        revision,
        owner,
        slot.takeIf { it.submitted },
        writing,
    ) {
        if (!ownerAvailable || writing) return@LaunchedEffect
        missing = false
        val id = selected

        suspend fun check(force: Boolean) {
            try {
                if (id == null) {
                    coroutineScope {
                        if (showMultiBotToggle && onLoadMultiBotJobs != null) {
                            launch {
                                val readContext = currentCoroutineContext()

                                fun publish(
                                    profile: String,
                                    items: List<MultiBotCronJobItem>,
                                ) {
                                    readContext.ensureActive()
                                    if (profile !in owners || profile == client.profile) return
                                    val storage = cacheForProfile?.invoke(profile)
                                    val owned =
                                        items.filter {
                                            it.ownerProfile == profile &&
                                                it.task.profile == profile &&
                                                storage?.cannotReadJob(it.task.id) != true
                                        }
                                    fetchedMultiBotJobs = fetchedMultiBotJobs.filterNot { it.ownerProfile == profile } + owned
                                }
                                val result = onLoadMultiBotJobs(force, ::publish)
                                readContext.ensureActive()
                                val report =
                                    result.getOrElse { error ->
                                        if (error is CancellationException || error is ApiException && error.httpCode == 401) throw error
                                        failedProfiles = owners - client.profile
                                        if (error is ApiException && error.httpCode == 403) fetchedMultiBotJobs = emptyList()
                                        return@launch
                                    }
                                failedProfiles = report.failedProfiles.keys
                                val byProfile = report.items.groupBy { it.ownerProfile }
                                for (profile in owners - client.profile - failedProfiles) publish(profile, byProfile[profile].orEmpty())
                            }
                        }
                        val fresh = client.jobs(cache, force)
                        currentCoroutineContext().ensureActive()
                        jobs = fresh
                        val own = fresh.map { MultiBotCronJobItem(client.profile, botLabels[client.profile] ?: client.profile, it) }
                        fetchedMultiBotJobs = fetchedMultiBotJobs.filterNot { it.ownerProfile == client.profile } + own
                        loaded = true
                        store
                            .pendingBlueprints(owners)
                            .filter { bp ->
                                bp.savedId != null &&
                                    !bp.partialSave &&
                                    (
                                        (bp.profile == client.profile && fresh.any { it.id == bp.savedId }) ||
                                            fetchedMultiBotJobs.any { it.ownerProfile == bp.profile && it.task.id == bp.savedId }
                                    )
                            }.forEach { confirmedBp ->
                                if (store.releaseBlueprint(confirmedBp)) blueprintRevision++
                            }
                    }
                } else {
                    if (recheckList) {
                        val refreshed = activeClient.jobs(activeCache, true)
                        currentCoroutineContext().ensureActive()
                        if (activeClient.profile == client.profile) jobs = refreshed
                        val refreshedOwnerLabel = botLabels[activeClient.profile] ?: activeClient.profile
                        val refreshedMulti = refreshed.map { MultiBotCronJobItem(activeClient.profile, refreshedOwnerLabel, it) }
                        fetchedMultiBotJobs =
                            fetchedMultiBotJobs.filterNot { it.ownerProfile == activeClient.profile } + refreshedMulti
                        loaded = true
                        recheckList = false
                        if (refreshed.none { it.id == id }) {
                            val pending = store.pendingAction(activeClient.profile, id)
                            if (pending == null || pending.operation == ScheduledOperation.DELETE) {
                                waitingForRun.remove("${activeClient.profile}:$id")
                                store.clearPendingAction(activeClient.profile, id)
                                pendingActionRevision++
                                writeCheck = null
                                pendingOperation = null
                                missing = true
                                verified = false
                                detail = null
                                notice = "此任务已不在列表中。"
                                readError = ""
                            } else {
                                verified = false
                                detail = null
                                notice = "任务暂未出现在列表中，但仍有未核对的「${pending.operation.action}」操作，已保留锁定，请稍后刷新核对。"
                                readError = ""
                            }
                            return
                        }
                    }
                    val fresh = activeClient.jobDetail(id, activeCache, force)
                    currentCoroutineContext().ensureActive()
                    if (fresh.id != id || fresh.profile != activeClient.profile) throw ApiException("目标任务已变化", 403)
                    merge(fresh)
                    store.pendingAction(activeClient.profile, id)?.let { pending ->
                        if (pending.isConfirmedBy(fresh)) {
                            store.clearPendingAction(activeClient.profile, id)
                            waitingForRun.remove("${activeClient.profile}:$id")
                            pendingActionRevision++
                            if (pending.uncertain) notice = "已核对服务端状态：${fresh.stateLabel}"
                        }
                    }
                    store
                        .pendingBlueprints(setOf(activeClient.profile))
                        .filter { it.savedId == id && !it.partialSave }
                        .forEach { confirmedBp ->
                            if (store.releaseBlueprint(confirmedBp)) blueprintRevision++
                        }
                }
                currentCoroutineContext().ensureActive()
                verified = true
                if (id != null) {
                    scheduleNavigation.verified(activeClient.profile, id)
                    val accepted = writeCheck?.accepted
                    if (accepted != null &&
                        accepted.id == id &&
                        accepted.profile == activeClient.profile &&
                        slot.savedId == id &&
                        !slot.partialSave &&
                        slot.draft?.target == activeClient.profile &&
                        slot.closeReview(activeClient.profile)
                    ) {
                        draftRevision++
                    }
                }
                readError = ""
                writeCheck
                    ?.takeIf {
                        id == null || (it.accepted.id == id && (it.ownerProfile ?: it.accepted.profile) == activeClient.profile)
                    }?.let { receipt ->
                        val confirmed =
                            if (id == null) {
                                findConfirmedCronTaskForWriteCheck(
                                    taskId = receipt.accepted.id,
                                    ownerProfile = receipt.ownerProfile,
                                    allBotsOverview = allBotsOverview,
                                    jobs = jobs,
                                    multiBotJobs = fetchedMultiBotJobs,
                                )
                            } else {
                                detail
                            }
                        notice = receipt.feedback(confirmed)
                        writeCheck = null
                    }
                pendingOperation?.let { operation ->
                    if (id == null) editing = false
                    notice = if (id == null) "" else operation.review
                    pendingOperation = null
                }
            } catch (error: ApiException) {
                verified = false
                if (error.httpCode == 401) onUnauthorized()
                if (error.httpCode == 401 || error.httpCode == 403 && id == null) {
                    fetchedMultiBotJobs = emptyList()
                    jobs = emptyList()
                    loaded = false
                    detail = null
                }
                missing = id != null && error.httpCode in listOf(403, 404)
                if (missing) {
                    if (activeClient.profile == client.profile) jobs = jobs.filterNot { it.id == id }
                    fetchedMultiBotJobs = fetchedMultiBotJobs.filterNot { it.ownerProfile == activeClient.profile && it.task.id == id }
                    detail = null
                }
                readError =
                    when {
                        error is AuthRefreshBackoffApiException || error is ServiceReadDeferred ->
                            scheduledFailure(error, resources = resources)
                        id != null && error.httpCode == 404 -> "服务器上已找不到此任务"
                        cache != null && id == null && !loaded && error.httpCode in listOf(0, 408, 429, 502, 503, 504) ->
                            "连接后下拉刷新"
                        id == null && error.httpCode == 403 -> "无法查看此 Bot 的定时任务"
                        id == null && error.httpCode == 404 -> "无法读取任务列表，请稍后刷新"
                        else -> scheduledFailure(error, resources = resources)
                    }
            }
        }

        suspend fun visibleReads() {
            reading = true
            try {
                check(
                    revision > 0 ||
                        slot.submitted ||
                        editing ||
                        pendingOperation != null ||
                        confirmingWrite ||
                        scheduleNavigation.needsVerification(activeClient.profile, id),
                )
                // If offline, the owner-bound receipt still blocks resubmission on the next visit.
                currentCoroutineContext().ensureActive()
                confirmingWrite = false
            } catch (cancelled: CancellationException) {
                // A cache invalidation can cancel just the in-flight read while the screen stays visible.
                // A lifecycle cancellation, in contrast, must preserve the lock for the resumed read.
                currentCoroutineContext().ensureActive()
                verified = false
                confirmingWrite = false
            } finally {
                reading = false
            }
            if (cache == null) return
            while (true) {
                val activeRunWait =
                    id != null &&
                        (
                            waitingForRun.containsKey("${activeClient.profile}:$id") ||
                                store.pendingAction(activeClient.profile, id)?.operation == ScheduledOperation.RUN
                        )
                delay(if (activeRunWait) 4_000L else 30_000L)
                if (!writing && !editing && !missing) check(true)
            }
        }
        if (owner == null) visibleReads() else owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { visibleReads() }
    }

    LaunchedEffect(
        activeClient,
        activeCache,
        selected,
        ownerAvailable,
        verified,
        active?.last,
        revision,
        detailHistoryRevision,
        missing,
    ) {
        val id = selected ?: return@LaunchedEffect
        if (!ownerAvailable || !verified || missing || active == null) return@LaunchedEffect
        if (activeCache?.cannotReadRuns(id) == true) {
            detailHistory = null
            detailHistoryError = "当前无法查看此任务的运行历史。"
            return@LaunchedEffect
        }
        detailHistoryLoading = true
        detailHistoryError = ""
        try {
            val loadedHistory =
                activeClient.jobRuns(
                    id = id,
                    limit = 20,
                    cache = activeCache,
                    force = revision > 0 || detailHistoryRevision > 0,
                )
            currentCoroutineContext().ensureActive()
            detailHistory = loadedHistory
            store.pendingAction(activeClient.profile, id)?.takeIf { it.operation == ScheduledOperation.RUN }?.let { pending ->
                val baselineInstant = taskInstant(pending.baselineLastRun)?.toEpochMilli()
                val runAppeared =
                    loadedHistory.displayRuns(activeClient.profile).any { run ->
                        if (run.active) return@any active.isRunning
                        val ts = taskInstant(run.started)?.toEpochMilli() ?: return@any false
                        if (baselineInstant != null) {
                            ts > baselineInstant
                        } else {
                            ts >= pending.startedAtMs - 5_000L
                        }
                    }
                if (runAppeared) {
                    store.clearPendingAction(activeClient.profile, id)
                    waitingForRun.remove("${activeClient.profile}:$id")
                    pendingActionRevision++
                    if (pending.uncertain) notice = "已核对到新的运行记录"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401) onUnauthorized()
            if (error.httpCode in setOf(401, 403, 404)) detailHistory = null
            detailHistoryError =
                when {
                    error is AuthRefreshBackoffApiException || error is ServiceReadDeferred ->
                        scheduledFailure(error, resources = resources)
                    error.httpCode == 401 -> "请重新登录"
                    error.httpCode == 403 -> "当前无法查看此任务的运行历史"
                    else -> "暂时无法读取运行历史，请刷新重试"
                }
        } finally {
            detailHistoryLoading = false
        }
    }

    fun change(
        run: Boolean = false,
        expectedEnabled: Boolean? = null,
        targetOwnerProfile: String? = null,
        pausedTarget: PausedCronTarget? = null,
        creationPayload: JSONObject? = null,
        install: String? = pausedTarget?.installId,
        activation: CronActivationReview? = null,
        bypassDraftReservation: Boolean = false,
        action: suspend () -> ScheduledTask,
    ) {
        if (!ownerAvailable || !verified || !canLeave() || reading || pendingOperation != null || missing) return
        if (activation != null) {
            if (active == null ||
                selected != active.id ||
                expectedEnabled != true ||
                run ||
                !activation.forDisplay(activeClient, active)
            ) {
                return
            }
        } else if (selected != null && !itemWritesAllowed) {
            return
        }
        val effectiveOwner = targetOwnerProfile?.trim()?.takeIf(String::isNotEmpty) ?: selectedOwnerProfile ?: activeClient.profile
        val runKey = active?.let { "$effectiveOwner:${it.id}" }
        if (run && runKey != null && waitingForRun.containsKey(runKey)) return
        val existingPendingAction = active?.takeIf { selected == it.id }?.let { store.pendingAction(effectiveOwner, it.id) }
        if (existingPendingAction != null) {
            notice = "上次「${existingPendingAction.operation.action}」尚未核对完成，请先刷新核对。"
            return
        }
        val effectiveCache = if (effectiveOwner == client.profile) cache else cacheForProfile?.invoke(effectiveOwner)
        val creation = slot.takeIf { !bypassDraftReservation && targetOwnerProfile != null && selected == null }
        val operation =
            when {
                creation != null || bypassDraftReservation -> ScheduledOperation.CREATE
                run -> ScheduledOperation.RUN
                expectedEnabled == false -> ScheduledOperation.PAUSE
                expectedEnabled == true -> ScheduledOperation.RESUME
                else -> ScheduledOperation.EDIT
            }
        if (creation != null && !creation.reserve(effectiveOwner, pausedTarget, creationPayload, install)) {
            duplicate = creation.pendingMatch(install = install)
            notice = if (duplicate != null) "已有相同计划等待核对，本次未提交。" else "草稿未保存，请返回后重新打开。"
            return
        }
        val actionTarget = active?.takeIf { selected == it.id && activation == null }
        val actionReceipt =
            if (actionTarget != null) {
                store.reserveAction(effectiveOwner, actionTarget, operation) ?: run {
                    notice = "未能保存本机防重记录，本次未提交。"
                    return
                }
            } else {
                null
            }
        if (actionReceipt != null) pendingActionRevision++
        duplicate = null
        writing = true
        notice = ""
        selected?.let { scheduleNavigation.markPending(effectiveOwner, it) }
        scope.launch {
            try {
                val row = action()
                currentCoroutineContext().ensureActive()
                creation?.recordId(row.id, partial = false)
                if (operation == ScheduledOperation.EDIT) scheduleNavigation.clearEdit(effectiveOwner, row.id)
                if (actionReceipt != null) {
                    if (run && row.last == actionTarget?.last && !row.terminal) {
                        store.updatePendingAction(actionReceipt.copy(uncertain = false))
                        waitingForRun["$effectiveOwner:${row.id}"] = row.last
                    } else {
                        store.clearPendingAction(effectiveOwner, row.id)
                        waitingForRun.remove("$effectiveOwner:${row.id}")
                    }
                    pendingActionRevision++
                } else if (run && row.last == active?.last && !row.terminal) {
                    waitingForRun["$effectiveOwner:${row.id}"] = row.last
                }
                confirmingWrite = true
                effectiveCache?.expireJob(row.id)
                recheckList = true
                verified = false
                if (targetOwnerProfile != null) {
                    selectedOwnerProfile = effectiveOwner
                }
                merge(row, targetOwner = effectiveOwner)
                selected = row.id
                editing = false
                writeCheck = ScheduledWriteCheck(row, expectedEnabled, run, ownerProfile = effectiveOwner)
                revision++
            } catch (error: ScheduledCreateRetryForbidden) {
                currentCoroutineContext().ensureActive()
                if (error.httpCode == 401) onUnauthorized()
                error.savedId?.let { creation?.recordId(it, partial = true, followUpFailed = error.followUpFailed) }
                if (actionReceipt != null) {
                    store.clearPendingAction(effectiveOwner, actionReceipt.jobId)
                    pendingActionRevision++
                }
                editing = false
                verified = false
                confirmingWrite = true
                notice = scheduledFailure(error, operation, resources)
                effectiveCache?.expireJob(null)
                revision++
            } catch (error: ApiException) {
                currentCoroutineContext().ensureActive()
                if (error.httpCode == 401) onUnauthorized()
                effectiveCache?.handleJobError(error, selected)
                if (error.httpCode in listOf(401, 403, 404)) {
                    verified = false
                    selected?.let { currentId ->
                        val (nextJobs, nextMulti) =
                            removeScheduledTaskRows(
                                taskId = currentId,
                                ownerProfile = effectiveOwner,
                                currentProfile = client.profile,
                                jobs = jobs,
                                multiBotJobs = fetchedMultiBotJobs,
                            )
                        jobs = nextJobs
                        fetchedMultiBotJobs = nextMulti
                    }
                    detail = null
                }
                val unresolved =
                    error.maybeAccepted ||
                        (error.httpCode == 409 && error !is ScheduledTargetChanged && error !is ScheduledTaskPausedException)
                if (creation != null) {
                    if (unresolved || !creation.reject()) {
                        editing = false
                        verified = false
                    } else if (error is ScheduledTargetChanged) {
                        // Drop the stale preflight and retain the full form, including its old target.
                        draftRevision++
                        revision++
                    }
                }
                if (actionReceipt != null) {
                    when {
                        error is ScheduledTaskPausedException -> {
                            store.clearPendingAction(effectiveOwner, actionReceipt.jobId)
                            waitingForRun.remove("$effectiveOwner:${actionReceipt.jobId}")
                        }
                        error.httpCode == 409 && run -> {
                            store.updatePendingAction(actionReceipt.copy(uncertain = false))
                            waitingForRun["$effectiveOwner:${actionReceipt.jobId}"] = actionReceipt.baselineLastRun
                        }
                        unresolved -> {
                            store.updatePendingAction(actionReceipt.copy(uncertain = true))
                            if (operation == ScheduledOperation.EDIT) editing = false
                            if (run) waitingForRun["$effectiveOwner:${actionReceipt.jobId}"] = actionReceipt.baselineLastRun
                        }
                        else -> {
                            store.clearPendingAction(effectiveOwner, actionReceipt.jobId)
                            waitingForRun.remove("$effectiveOwner:${actionReceipt.jobId}")
                        }
                    }
                    pendingActionRevision++
                } else if (unresolved && run && active != null) {
                    waitingForRun["$effectiveOwner:${active.id}"] = active.last
                }
                pendingOperation = operation.takeIf { creation == null && error.maybeAccepted }
                if (unresolved || creation?.submitted == true) {
                    effectiveCache?.expireJob(selected)
                    recheckList = selected != null
                    confirmingWrite = true
                    revision++
                } else if (error is ScheduledTaskPausedException) {
                    effectiveCache?.expireJob(selected)
                    recheckList = selected != null
                    revision++
                } else {
                    selected?.let { scheduleNavigation.verified(effectiveOwner, it) }
                }
                missing = !error.maybeAccepted && error.httpCode == 404 && selected != null
                notice =
                    when {
                        missing -> "服务器上已找不到此任务"
                        else -> scheduledFailure(error, operation, resources)
                    }
            } finally {
                writing = false
            }
        }
    }

    fun cancelActiveRun(job: ScheduledTask) {
        if (!itemWritesAllowed ||
            !supportsCancelRun ||
            cancelUnsupported ||
            !verified ||
            !canLeave() ||
            reading ||
            pendingOperation != null ||
            missing
        ) {
            return
        }
        val cancelOwner = activeClient.profile
        if (store.pendingAction(cancelOwner, job.id) != null) {
            notice = "有未核对的操作，请先刷新核对。"
            return
        }
        val cancelReceipt =
            store.reserveAction(cancelOwner, job, ScheduledOperation.CANCEL) ?: run {
                notice = "未能保存本机防重记录，本次未提交。"
                return
            }
        pendingActionRevision++
        writing = true
        scheduleNavigation.markPending(cancelOwner, job.id)
        notice = ""
        val expectedExecutionId = job.liveExecutionId?.trim()?.takeIf(String::isNotEmpty)
        scope.launch {
            try {
                val outcome =
                    if (cancelOwner == client.profile && onCancelRun != null) {
                        onCancelRun(job.copy(liveExecutionId = expectedExecutionId))
                    } else {
                        activeClient.cancelRun(job.id, expectedExecutionId = expectedExecutionId)
                    }
                val feedback = cronCancelFeedback(outcome)
                if (feedback.markUnsupported) cancelUnsupported = true
                if (feedback.markUncertain) {
                    pendingOperation = ScheduledOperation.CANCEL
                    store.updatePendingAction(cancelReceipt.copy(uncertain = true))
                } else {
                    store.clearPendingAction(cancelOwner, job.id)
                }
                pendingActionRevision++
                notice =
                    if (outcome == CronCancelOutcome.Cancelled && feedback.message.isBlank()) {
                        "已发送停止请求，正在刷新确认本次运行状态。若期间已切换为新运行，请核对当前记录。"
                    } else {
                        feedback.message
                    }
                if (feedback.shouldRefresh) {
                    activeCache?.expireJob(job.id)
                    recheckList = true
                    verified = false
                    confirmingWrite = true
                    revision++
                } else {
                    scheduleNavigation.verified(cancelOwner, job.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized()
                if (error.maybeAccepted) {
                    pendingOperation = ScheduledOperation.CANCEL
                    store.updatePendingAction(cancelReceipt.copy(uncertain = true))
                    activeCache?.expireJob(job.id)
                    recheckList = true
                    verified = false
                    confirmingWrite = true
                    revision++
                } else {
                    store.clearPendingAction(cancelOwner, job.id)
                    scheduleNavigation.verified(cancelOwner, job.id)
                }
                pendingActionRevision++
                notice = scheduledFailure(error, ScheduledOperation.CANCEL, resources)
            } finally {
                writing = false
            }
        }
    }

    fun deleteActiveJob(job: ScheduledTask) {
        if (!itemWritesAllowed || !verified || !canLeave() || reading || pendingOperation != null || missing) return
        val deleteOwner = activeClient.profile
        if (store.pendingAction(deleteOwner, job.id) != null) {
            notice = "有未核对的操作，请先刷新核对。"
            return
        }
        val deleteReceipt =
            store.reserveAction(deleteOwner, job, ScheduledOperation.DELETE) ?: run {
                notice = "未能保存本机防重记录，本次未提交。"
                return
            }
        pendingActionRevision++
        writing = true
        scheduleNavigation.markPending(deleteOwner, job.id)
        notice = ""
        scope.launch {
            try {
                activeClient.deleteJob(job.id)
                store.clearPendingAction(deleteOwner, job.id)
                pendingActionRevision++
                scheduleNavigation.verified(deleteOwner, job.id)
                scheduleNavigation.clearEdit(deleteOwner, job.id)
                activeCache?.removeCachedJob(job.id, ownerProfile = deleteOwner)
                activeCache?.expireJob(null)
                val (nextJobs, nextMulti) =
                    removeScheduledTaskRows(
                        taskId = job.id,
                        ownerProfile = deleteOwner,
                        currentProfile = client.profile,
                        jobs = jobs,
                        multiBotJobs = fetchedMultiBotJobs,
                    )
                jobs = nextJobs
                fetchedMultiBotJobs = nextMulti
                waitingForRun.remove("$deleteOwner:${job.id}")
                if (writeCheck?.let { it.accepted.id == job.id && (it.ownerProfile ?: it.accepted.profile) == deleteOwner } == true) {
                    writeCheck = null
                }
                selected = null
                selectedOwnerProfile = null
                detail = null
                editing = false
                missing = false
                onDeleteTask?.invoke(job)
                revision++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiException) {
                if (error.httpCode == 401) onUnauthorized()
                activeCache?.handleJobError(error, job.id)
                if (error.httpCode in listOf(401, 403, 404)) {
                    verified = false
                    val (nextJobs, nextMulti) =
                        removeScheduledTaskRows(
                            taskId = job.id,
                            ownerProfile = deleteOwner,
                            currentProfile = client.profile,
                            jobs = jobs,
                            multiBotJobs = fetchedMultiBotJobs,
                        )
                    jobs = nextJobs
                    fetchedMultiBotJobs = nextMulti
                    detail = null
                }
                pendingOperation = ScheduledOperation.DELETE.takeIf { error.maybeAccepted }
                if (error.maybeAccepted) {
                    store.updatePendingAction(deleteReceipt.copy(uncertain = true))
                } else {
                    store.clearPendingAction(deleteOwner, job.id)
                }
                pendingActionRevision++
                if (error.maybeAccepted || error.httpCode == 404) {
                    activeCache?.expireJob(job.id)
                    recheckList = error.maybeAccepted
                    confirmingWrite = error.maybeAccepted
                    revision++
                }
                if (!error.maybeAccepted) scheduleNavigation.verified(deleteOwner, job.id)
                missing = !error.maybeAccepted && error.httpCode == 404
                notice = scheduledFailure(error, ScheduledOperation.DELETE, resources)
            } finally {
                writing = false
            }
        }
    }

    val enabled = ownerAvailable && verified && !reading && canLeave() && !uncertain && !missing
    val title =
        when {
            editing && selected == null -> "新建定时任务"
            editing -> "编辑定时任务"
            selected != null -> "任务详情"
            else -> "定时任务"
        }
    RefreshableContent(
        refreshing = reading,
        onRefresh = if (!editing && canLeave() && ownerAvailable) ({ revision++ }) else null,
        modifier =
            modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .then(
                    if (isSplitSecondary || inWorkbench) {
                        Modifier
                    } else {
                        Modifier.readingWallpaper(HermesWallpaperArea.Workbench)
                    },
                ).imePadding(),
    ) {
        Column(Modifier.fillMaxSize()) {
            if (!isSplitSecondary && (!inWorkbench || selected != null || editing)) {
                HermesPageTopBar(title, ::back, backEnabled = canLeave()) {
                    if (editing && selected == null && !slot.submitted) {
                        DiscardScheduledDraft(enabled = !writing) {
                            if (slot.discard()) {
                                draftRevision++
                                editing = false
                                notice = ""
                                if (initialPrompt != null) onBack()
                            } else {
                                notice = "草稿已变化或清除失败，请返回后重新打开。"
                            }
                        }
                    }
                    if (editing && !reading && !writing && (uncertain || !verified)) {
                        TextButton(onClick = { revision++ }, enabled = !reading && !writing) { Text("刷新") }
                    }
                }
            }
            Box(Modifier.fillMaxWidth().height(6.dp), contentAlignment = Alignment.Center) {
                if ((reading && !loaded && active == null) || !canLeave()) {
                    if (reducedMotion) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                    } else {
                        LinearWavyProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        )
                    }
                }
            }
            val feedback =
                notice.ifBlank {
                    readError.takeUnless { !uncertain && !missing && (selected == null && loaded || active != null) }.orEmpty()
                }
            if (feedback.isNotBlank()) {
                SettingsNoticeCard(
                    text = feedback,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    tone = if (readError.isNotBlank()) HermesBadgeTone.Danger else HermesBadgeTone.Secondary,
                )
            }
            val review = duplicate ?: slot.takeIf { it.submitted && !editing }
            if (selected == null && review != null && !writing) {
                val pendingOwner = review.draft?.target
                val mayRead = pendingOwner != null && pendingOwner in owners && pendingOwner !in failedProfiles
                val reviewClient =
                    remember(client, pendingOwner, mayRead, authorizedBots) {
                        if (!mayRead) null else resolveOwnerClientForCronTask(pendingOwner, client, clientForProfile)
                    }
                ScheduledDraftReview(
                    slot = review,
                    client = reviewClient.takeIf { enabled },
                    revision = revision,
                    canReview = mayRead && canLeave(),
                    onUnauthorized = onUnauthorized,
                    onOpen = { id ->
                        if (enabled && mayRead && review.stillPending(review.draftId)) {
                            editing = false
                            selectedOwnerProfile = pendingOwner
                            selected = id
                            duplicate = null
                        }
                    },
                    onFinish = { keep ->
                        if (mayRead &&
                            canLeave() &&
                            (if (keep) review.keepAsDraft(pendingOwner) else review.closeReview(pendingOwner))
                        ) {
                            duplicate = null
                            if (review === slot) {
                                draftRevision++
                                editing = keep
                            }
                            notice = if (keep) "已保留为手机草稿，没有提交新任务。" else "已清除本机记录，服务端任务未更改。"
                        } else {
                            notice = "记录已变化，请重新打开核对。"
                        }
                    },
                )
            }
            if (selected == null && !writing && visiblePendingBlueprints.isNotEmpty()) {
                val pendingBp = visiblePendingBlueprints.first()
                val mayReviewBp = pendingBp.profile in owners && pendingBp.profile !in failedProfiles && canLeave()
                ScheduledBlueprintReview(
                    submission = pendingBp,
                    ownerLabel = botLabels[pendingBp.profile] ?: pendingBp.profile,
                    canReview = mayReviewBp,
                    onRefresh = { if (canLeave()) revision++ },
                    onOpen =
                        pendingBp.savedId?.let { savedId ->
                            {
                                if (enabled && mayReviewBp) {
                                    editing = false
                                    selectedOwnerProfile = pendingBp.profile
                                    selected = savedId
                                }
                            }
                        },
                    onDismissRecord = {
                        if (mayReviewBp && store.releaseBlueprint(pendingBp)) {
                            blueprintRevision++
                            notice = "已清除模板提交记录，服务端任务未更改。"
                        }
                    },
                )
            }
            when {
                editing && selected == null && (slot.invalid || lostDraftOwner || slot.submitted && !writing) -> {
                    val message =
                        when {
                            slot.invalid -> "无法恢复这份草稿，原记录已保留。"
                            lostDraftOwner -> "草稿所属 Bot 暂不可用，已保留原稿。"
                            else -> "请先确认上次是否创建成功"
                        }
                    SettingsNoticeCard(message, tone = HermesBadgeTone.Warning)
                }
                editing && selected == null -> {
                    val showTargetBotPicker = initialPrompt == null && initialBlueprint == null && allBotsOverview
                    val chosenCreateProfile =
                        createTargetProfile ?: if (showTargetBotPicker) owners.singleOrNull() else client.profile
                    val target = scheduledCreateTarget(client.profile, chosenCreateProfile, owners, failedProfiles, allBotsOverview)
                    val createClient =
                        remember(target, client, authorizedBots) {
                            target?.let { resolveOwnerClientForCronTask(it, client, clientForProfile) }
                        }
                    val canCreate =
                        createClient != null && (initialBlueprint == null || createClient.profile == client.profile && blueprintAllowed())
                    val options = rememberScheduledEditorOptions(createClient, true, onLoadCatalog, onUnauthorized)
                    val pausedOption = rememberPausedCronOption(createClient, slot, onUnauthorized)
                    val createRoomTargets =
                        createClient
                            ?.let {
                                resolveCronRoomDeliveryTargets(
                                    targetProfile = it.profile,
                                    authorizedOwners = owners,
                                    hostedGroupTargets = hostedGroupTargets,
                                    clientAuthorizedRooms = it.authorizedRoomTargets(),
                                )
                            }.orEmpty()
                    val createRoomNotice =
                        if (createClient != null &&
                            createClient.profile != client.profile &&
                            authorizedRoomsForDisplay.isNotEmpty() &&
                            createRoomTargets.isEmpty()
                        ) {
                            "当前跨 Bot 入口未授予托管群投递权限；如需投递到托管群，请先切换至「${botLabels[createClient.profile] ?: createClient.profile}」的定时任务页。"
                        } else {
                            null
                        }
                    if (!canCreate && chosenCreateProfile != null) {
                        SettingsNoticeCard("目标 Bot 暂不可用，请确认权限或重新选择。", tone = HermesBadgeTone.Warning)
                    }
                    ScheduledTaskEditor(
                        original = null,
                        enabled = enabled && canCreate,
                        initialPrompt = editorPrompt,
                        executionBot = if (showTargetBotPicker) chosenCreateProfile.orEmpty() else (executionBot ?: client.profile),
                        editable = !writing && !uncertain,
                        avatars = avatars,
                        deliveryTargets = options.targets,
                        safeBlueprints = options.blueprints,
                        blueprints = options.fullBlueprints,
                        requestedBlueprint = initialBlueprint,
                        blueprintLoaded = options.loadedBlueprints,
                        onRefreshBlueprints = if (canCreate) ({ options.requestedRefresh++ }) else null,
                        onInstantiateBlueprint = instantiate@{ blueprintKey, values ->
                            val requested = options.fullBlueprints.exactBlueprint(blueprintKey)
                            if (!enabled || !canCreate || createClient == null || requested == null || !blueprintAllowed()) {
                                notice = "未创建任务。请检查权限并刷新模板。"
                                return@instantiate
                            }
                            val ownerProf = createClient.profile
                            if (store.pendingBlueprintMatch(ownerProf, blueprintKey, values) != null) {
                                notice = "已有相同模板创建等待核对，本次未提交。"
                                blueprintRevision++
                                return@instantiate
                            }
                            writing = true
                            notice = ""
                            val effectiveCache = if (ownerProf == client.profile) cache else cacheForProfile?.invoke(ownerProf)
                            scope.launch {
                                var reserved: PendingBlueprintSubmission? = null
                                var postAttempted = false
                                try {
                                    val refreshed = createClient.blueprints().exactBlueprint(blueprintKey)
                                    currentCoroutineContext().ensureActive()
                                    if (refreshed != requested || !blueprintAllowed()) {
                                        throw ApiException("模板或权限已变化。请刷新后重新选择。", 409)
                                    }
                                    if (store.pendingBlueprintMatch(ownerProf, blueprintKey, values) != null) {
                                        notice = "已有相同模板创建等待核对，本次未提交。"
                                        blueprintRevision++
                                        return@launch
                                    }
                                    val currentReserved = store.reserveBlueprint(ownerProf, blueprintKey, requested.title, values)
                                    if (currentReserved == null) {
                                        notice = "未能保存本机防重记录，本次未提交。"
                                        return@launch
                                    }
                                    reserved = currentReserved
                                    blueprintRevision++
                                    currentCoroutineContext().ensureActive()
                                    postAttempted = true
                                    val row = createClient.instantiateBlueprint(blueprintKey, values)
                                    currentCoroutineContext().ensureActive()
                                    store.recordBlueprintCreated(currentReserved, row.id, partial = false)
                                    blueprintRevision++
                                    confirmingWrite = true
                                    effectiveCache?.expireJob(row.id)
                                    recheckList = true
                                    verified = false
                                    selectedOwnerProfile = ownerProf
                                    merge(row, targetOwner = ownerProf)
                                    selected = row.id
                                    editing = false
                                    writeCheck = ScheduledWriteCheck(row, expectedEnabled = true, run = false, ownerProfile = ownerProf)
                                    revision++
                                } catch (cancelled: CancellationException) {
                                    if (reserved != null && !postAttempted) {
                                        store.releaseBlueprint(reserved)
                                        blueprintRevision++
                                    }
                                    throw cancelled
                                } catch (error: ScheduledCreateRetryForbidden) {
                                    currentCoroutineContext().ensureActive()
                                    if (error.httpCode == 401) onUnauthorized()
                                    val currentReserved = reserved
                                    if (currentReserved != null) {
                                        error.savedId?.let { store.recordBlueprintCreated(currentReserved, it, partial = true) }
                                    }
                                    blueprintRevision++
                                    editing = false
                                    verified = false
                                    confirmingWrite = true
                                    notice = scheduledFailure(error, ScheduledOperation.CREATE, resources)
                                    effectiveCache?.expireJob(null)
                                    revision++
                                } catch (error: ApiException) {
                                    currentCoroutineContext().ensureActive()
                                    if (error.httpCode == 401) onUnauthorized()
                                    val unresolved = isBlueprintInstantiateUnresolved(postAttempted, error)
                                    if (!unresolved) {
                                        reserved?.let {
                                            store.releaseBlueprint(it)
                                            blueprintRevision++
                                        }
                                    } else {
                                        editing = false
                                        verified = false
                                        confirmingWrite = true
                                        effectiveCache?.expireJob(null)
                                        revision++
                                    }
                                    notice =
                                        if (!postAttempted && error.httpCode == 409) {
                                            error.message.orEmpty().ifBlank { "模板或权限已变化。请刷新后重新选择。" }
                                        } else {
                                            scheduledFailure(error, ScheduledOperation.CREATE, resources)
                                        }
                                } finally {
                                    writing = false
                                }
                            }
                        },
                        hostedGroupTargets = createRoomTargets,
                        modelCatalog = createClient?.profile?.let(catalogForProfile),
                        targetBotOptions = if (showTargetBotPicker) authorizedBots else emptyList(),
                        selectedTargetBot = chosenCreateProfile,
                        draftSlot = slot,
                        pausedOption = pausedOption,
                        onSavePaused = { payload, route ->
                            if (enabled && createClient != null && route === pausedOption.target && route.issuedBy === createClient) {
                                change(
                                    expectedEnabled = false,
                                    targetOwnerProfile = createClient.profile,
                                    pausedTarget = route,
                                    creationPayload = payload,
                                ) {
                                    createClient.createPaused(payload, route)
                                }
                            }
                        },
                        onSelectTargetBot =
                            if (showTargetBotPicker) {
                                { picked -> if (picked in owners) createTargetProfile = picked }
                            } else {
                                null
                            },
                        allRoomOptions = authorizedRoomsForDisplay,
                        roomDeliveryNotice = createRoomNotice,
                    ) { payload ->
                        if (payload.length() == 0) {
                            editing = false
                        } else if (enabled && createClient != null) {
                            change(
                                targetOwnerProfile = createClient.profile,
                                creationPayload = payload,
                                install = pausedOption.target?.installId,
                            ) {
                                createClient.create(payload)
                            }
                        }
                    }
                }
                editing && selected != null && active != null && itemWritesAllowed -> {
                    val options = rememberScheduledEditorOptions(activeClient, false, onLoadCatalog, onUnauthorized)
                    val editSlot =
                        remember(scheduleNavigation, activeClient.profile, active.id) {
                            scheduleNavigation.editSlot(activeClient.profile, active)
                        }
                    val editRoomTargets =
                        resolveCronRoomDeliveryTargets(
                            targetProfile = activeClient.profile,
                            authorizedOwners = owners,
                            hostedGroupTargets = hostedGroupTargets,
                            clientAuthorizedRooms = activeClient.authorizedRoomTargets(),
                        )
                    val editRoomNotice =
                        if (activeClient.profile != client.profile &&
                            authorizedRoomsForDisplay.isNotEmpty() &&
                            editRoomTargets.isEmpty()
                        ) {
                            "当前跨 Bot 入口未授予托管群投递权限，已有群投递将保持不变；如需更改群投递，请先切换至「${botLabels[activeClient.profile] ?: activeClient.profile}」的定时任务页。"
                        } else {
                            null
                        }
                    ScheduledTaskEditor(
                        original = active,
                        enabled = enabled,
                        executionBot = selectedOwnerProfile ?: executionBot ?: activeClient.profile,
                        selectedTargetBot = activeClient.profile,
                        draftSlot = editSlot,
                        allowEdit = true,
                        avatars = avatars,
                        deliveryTargets = options.targets,
                        hostedGroupTargets = editRoomTargets,
                        modelCatalog = catalogForProfile(activeClient.profile),
                        allRoomOptions = authorizedRoomsForDisplay,
                        roomDeliveryNotice = editRoomNotice,
                    ) { payload ->
                        if (payload.length() == 0) {
                            editing = false
                        } else {
                            change {
                                activeClient.edit(active.id, payload)
                            }
                        }
                    }
                }
                selected == null -> {
                    val allRows =
                        remember(sortedMultiBot) {
                            buildScheduledTaskRowItems(true, emptyList(), sortedMultiBot)
                        }
                    val visibleRows =
                        if (allBotsOverview) {
                            allRows
                        } else {
                            remember(jobs) {
                                buildScheduledTaskRowItems(false, jobs, emptyList())
                            }
                        }
                    val create: () -> Unit = {
                        editorPrompt = null
                        selectedOwnerProfile = null
                        duplicate = null
                        editing = true
                        notice = ""
                    }
                    val open: (ScheduledTask, String?) -> Unit = open@{ opened, ownerProfile ->
                        if (!canLeave()) return@open
                        selected = opened.id
                        selectedOwnerProfile =
                            ownerProfile?.takeIf(String::isNotBlank)
                                ?: opened.profile?.takeIf(String::isNotBlank)
                                ?: client.profile
                        notice = ""
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        val current = if (allBotsOverview) "全部 Bot" else botLabels[client.profile] ?: client.profile
                        if (showMultiBotToggle) {
                            val other = if (allBotsOverview) botLabels[client.profile] ?: client.profile else "全部 Bot"
                            TextButton(
                                onClick = { if (canLeave()) allBotsOverview = !allBotsOverview },
                                modifier =
                                    Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("schedule-scope")
                                        .semantics { stateDescription = "切换到$other" },
                            ) {
                                AppIcon(AppIconName.Robot, size = 18.dp)
                                Text(
                                    current,
                                    Modifier.padding(start = 4.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Row(
                                Modifier.heightIn(min = 48.dp).padding(start = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIcon(AppIconName.Robot, size = 18.dp)
                                Text(
                                    current,
                                    Modifier.padding(start = 4.dp),
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            TextButton(
                                onClick = { if (canLeave()) managing = !managing },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                AppIcon(if (managing) AppIconName.Cron else AppIconName.Kanban, size = 18.dp)
                                Text(if (managing) "回到时间线" else "全部计划", Modifier.padding(start = 4.dp))
                            }
                            if (!isSplitSecondary) {
                                TextButton(
                                    onClick = create,
                                    enabled = !slot.submitted && loaded && enabled,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    AppIcon(AppIconName.Add, size = 18.dp)
                                    Text("新建", Modifier.padding(start = 4.dp))
                                }
                            }
                        }
                    }
                    if (!managing) {
                        val sources =
                            remember(client, cache, owners) {
                                buildMap {
                                    for (profile in owners) {
                                        val bot = resolveOwnerClientForCronTask(profile, client, clientForProfile) ?: continue
                                        val storage = if (profile == client.profile) cache else cacheForProfile?.invoke(profile)
                                        put(profile, TimelineSource(bot, storage))
                                    }
                                }
                            }
                        savedPanels.SaveableStateProvider("timeline") {
                            ScheduledTimeline(
                                rows = allRows,
                                onlyProfile = client.profile.takeUnless { allBotsOverview },
                                sources = sources,
                                revision = revision,
                                loaded = loaded,
                                onOpen = open,
                                onInquiry = { canLeave() && onInquiry(it) },
                                onUnauthorized = onUnauthorized,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                onManageAll = { if (canLeave()) managing = true },
                            )
                        }
                    } else {
                        savedPanels.SaveableStateProvider("plans:$allBotsOverview") {
                            ScheduledTaskList(
                                rows = visibleRows.filter { (it.ownerProfile ?: client.profile) in owners },
                                loaded = loaded,
                                onOpen = open,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                hostedGroupTargets = authorizedRoomsForDisplay,
                            )
                        }
                    }
                }
                active != null -> {
                    val canCancel =
                        canCancelScheduledRun(
                            job = active,
                            allowItemWrites = itemWritesAllowed,
                            supportsCancelRun = supportsCancelRun && !cancelUnsupported,
                            hasCancelHandler = true,
                        )
                    val ownerProfile = selectedOwnerProfile ?: active.profile ?: activeClient.profile
                    val ownerLabel =
                        botLabels[ownerProfile]
                            ?: sortedMultiBot.firstOrNull { it.ownerProfile == ownerProfile }?.ownerLabel
                            ?: ownerProfile
                    val waitingKey = "$ownerProfile:${active.id}"
                    val isWaitingForRun =
                        waitingForRun.containsKey(waitingKey) ||
                            activePendingAction?.operation == ScheduledOperation.RUN
                    ScheduledTaskDetail(
                        avatars = avatars,
                        job = active,
                        enabled = enabled,
                        waiting = isWaitingForRun,
                        onEdit = {
                            if (itemWritesAllowed && activePendingAction == null) {
                                editing = true
                                notice = ""
                            }
                        },
                        onAction = { action ->
                            if (itemWritesAllowed && activePendingAction == null) {
                                val expectedEnabled =
                                    when (action) {
                                        TaskAction.PAUSE -> false
                                        TaskAction.RESUME -> true
                                        TaskAction.TRIGGER -> null
                                    }
                                change(
                                    run = action == TaskAction.TRIGGER,
                                    expectedEnabled = expectedEnabled,
                                ) {
                                    activeClient.act(active.id, action)
                                }
                            }
                        },
                        onTriggerConfirmed = { allowPaused ->
                            if (itemWritesAllowed && activePendingAction == null) {
                                change(run = true) {
                                    activeClient.act(active.id, TaskAction.TRIGGER, allowPausedTrigger = allowPaused)
                                }
                            }
                        },
                        onDelete = if (itemWritesAllowed) ::deleteActiveJob else null,
                        canCancelRun = canCancel,
                        onCancelRun = if (canCancel) ::cancelActiveRun else null,
                        allowItemWrites = itemWritesAllowed,
                        ownerBotProfile = ownerProfile,
                        ownerBotLabel = ownerLabel,
                        pausedClient = activeClient.takeIf { ownerAvailable && verified },
                        onEnablePaused = { review ->
                            change(expectedEnabled = true, activation = review) { activeClient.enablePausedTask(review) }
                        },
                        onUnauthorized = onUnauthorized,
                        isSplitSecondary = isSplitSecondary,
                        onBackToList = ::back,
                        hostedGroupTargets = authorizedRoomsForDisplay,
                        pendingAction = activePendingAction,
                        onRefreshPendingAction = {
                            if (canLeave()) {
                                recheckList = true
                                revision++
                                detailHistoryRevision++
                            }
                        },
                        onAcknowledgePendingAction = {
                            if (store.clearPendingAction(ownerProfile, active.id)) {
                                waitingForRun.remove(waitingKey)
                                pendingActionRevision++
                                notice = "已解除本机操作锁定，服务端任务未更改。"
                            }
                        },
                        history = detailHistory,
                        historyLoading = detailHistoryLoading,
                        historyError = detailHistoryError,
                        onRefreshHistory = { detailHistoryRevision++ },
                        onLoadRunReply = { run ->
                            try {
                                Result.success(activeClient.jobReply(active.id, run, activeCache, force = false))
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: ApiException) {
                                if (error.httpCode == 401) onUnauthorized()
                                Result.failure(error)
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        },
                        onInquireRun = { run ->
                            val expected = run.inquiry(ownerProfile, active.id, active.name, ZoneId.systemDefault())
                            if (expected != null && canLeave()) {
                                scope.launch {
                                    try {
                                        val verifiedInquiry = activeClient.verifyInquiry(expected, 20, ZoneId.systemDefault())
                                        currentCoroutineContext().ensureActive()
                                        if (verifiedInquiry == null ||
                                            detailHistory?.rows.orEmpty().none { it.id == expected.session } ||
                                            activeCache?.cannotReadRun(active.id, expected.session) == true
                                        ) {
                                            notice = "本次执行无法核实，请刷新后再试"
                                        } else if (!onInquiry(verifiedInquiry)) {
                                            notice = "无法打开该 Bot 的私聊草稿，请确认权限后再试"
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: ApiException) {
                                        if (error.httpCode == 401) onUnauthorized()
                                        notice = "本次执行无法核实，请刷新后再试"
                                    }
                                }
                            }
                        },
                    )
                }
                isSplitSecondary && selected != null -> {
                    Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                        HermesButton(
                            text = "返回列表",
                            onClick = ::back,
                            style = HermesButtonStyle.Text,
                            leadingIcon = AppIconName.Back,
                        )
                    }
                }
                else -> Unit
            }
        }
    }
}
