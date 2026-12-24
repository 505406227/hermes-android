package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

internal enum class UpdateStage { Available, Downloading, Ready, Retry, Recheck, LowSpace, Blocked }

internal data class AppUpdateState(
    val release: ClientRelease? = null,
    val stage: UpdateStage = UpdateStage.Available,
    val progress: Int = 0,
    val checking: Boolean = false,
    val issue: UpdateIssue? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val bytesPerSecond: Long = 0L,
    val preparingInstall: Boolean = false,
    val installError: String? = null,
)

internal typealias DownloadProgressListener = (
    active: Boolean,
    target: ClientRelease?,
    downloadedBytes: Long,
    totalBytes: Long,
    bytesPerSecond: Long,
) -> Unit

/** Everyone gets release notices. Only downloading an APK without a tap requires opt-in. */
internal class AppUpdates(
    private val scope: CoroutineScope,
    private val installed: Long,
    private val feed: ReleaseLookup,
    private val store: AppUpdateStore,
    val unmetered: () -> Boolean,
    private val schedule: (ClientRelease?) -> Unit,
    initialAutomatic: Boolean = false,
    private val persistAutomatic: (Boolean) -> Unit = {},
    private val cancelDownloadJob: () -> Unit = {},
    private val journal: UpdateJournal? = null,
    val services: ServiceAvailability = ServiceAvailability(),
    private val onDownloadProgress: DownloadProgressListener = { _, _, _, _, _ -> },
    initialPendingInstallFileId: String? = null,
    private val persistPendingInstallFileId: (String?) -> Unit = {},
) {
    private val enabled = MutableStateFlow(initialAutomatic)
    val automatic = enabled.asStateFlow()
    private val mutable = MutableStateFlow(AppUpdateState())
    val state = mutable.asStateFlow()
    private val transfers = Mutex()
    private val lookups = Mutex()
    private var requested: Pair<String, Deferred<Boolean>>? = null
    private var pending: Deferred<Boolean>? = null
    private var transfer: UpdateRequest? = null

    init {
        // Older builds could leave a persisted APK job behind. Preserve the hourly check.
        if (!initialAutomatic) clearDownloadJob()
    }

    @Volatile private var pendingInstallFileId: String? = initialPendingInstallFileId

    fun pendingInstallFileId(): String? = pendingInstallFileId

    fun markPendingInstallAfterPermission(fileId: String?) {
        pendingInstallFileId = fileId
        persistPendingInstallFileId(fileId)
    }

    fun consumePendingInstallIfMatches(fileId: String): Boolean {
        if (pendingInstallFileId != fileId) return false
        pendingInstallFileId = null
        persistPendingInstallFileId(null)
        return true
    }

    fun setPreparingInstall(
        target: ClientRelease,
        preparing: Boolean,
    ) {
        mutable.update {
            if (it.release?.fileId == target.fileId) {
                it.copy(
                    preparingInstall = preparing,
                    installError = if (preparing) null else it.installError,
                )
            } else {
                it
            }
        }
    }

    fun reportInstallOutcome(
        target: ClientRelease?,
        error: String?,
        failure: Exception? = null,
    ) {
        if (target != null && (error != null || failure != null)) {
            installEvent(UpdateStep.Installer, target, failure)
        } else if (target != null) {
            installEvent(UpdateStep.Installer, target)
        }
        mutable.update {
            if (target == null || it.release?.fileId == target.fileId) {
                it.copy(preparingInstall = false, installError = error)
            } else {
                it
            }
        }
    }

    fun pauseManualDownload() {
        val active = synchronized(this) { transfer } ?: return
        active.stop()
    }

    private val restored =
        scope.async(Dispatchers.IO) {
            val cached = store.cached(installed)
            store.prune(cached)
            if (cached == null) {
                store.save(null)
                markPendingInstallAfterPermission(null)
            } else {
                var issue = store.pauseReason(cached)
                val ready =
                    try {
                        store.checked(cached) != null
                    } catch (failure: Exception) {
                        journal?.record(UpdateStep.Restore, cached, failure)
                        issue = failure.updateFailure().issue
                        store.pause(cached, issue)
                        false
                    }
                val bytes = store.received(cached)
                mutable.value =
                    AppUpdateState(
                        cached,
                        when {
                            ready -> UpdateStage.Ready
                            issue?.incompatible == true -> UpdateStage.Blocked
                            store.staged(cached) -> UpdateStage.Recheck
                            issue != null && store.spaceLow(cached) -> UpdateStage.LowSpace
                            issue != null -> UpdateStage.Retry
                            else -> UpdateStage.Available
                        },
                        store.progress(cached),
                        issue = issue.takeUnless { ready },
                        downloadedBytes = bytes,
                        totalBytes = cached.bytes,
                    )
            }
        }

    @Synchronized
    fun setAutomatic(value: Boolean) {
        if (value == enabled.value) return
        persistAutomatic(value)
        enabled.value = value
        if (value) {
            foreground()
        } else {
            transfer?.takeIf { it.automatic }?.stop()
            clearDownloadJob()
        }
    }

    private fun clearDownloadJob() {
        runCatching { cancelDownloadJob() }.onFailure {
            scope.launch(Dispatchers.IO) { journal?.record(UpdateStep.Schedule, failure = UpdateFailure(UpdateIssue.Unavailable)) }
        }
    }

    @Synchronized
    private fun scheduleJobs(confirmed: Boolean) {
        val current = state.value
        if (enabled.value && current.stage == UpdateStage.Downloading) return
        try {
            // A null offer still schedules discovery. A failed check keeps the cached notice
            // visible but must not queue a possibly superseded APK.
            schedule(current.release?.takeIf { confirmed && enabled.value && current.stage == UpdateStage.Available })
        } catch (failure: Exception) {
            journal?.record(UpdateStep.Schedule, current.release, failure)
        }
    }

    @Synchronized
    fun check(automatic: Boolean = false): Deferred<Boolean> {
        pending?.takeIf { it.isActive }?.let { return it }
        val operation = UpdateRequest(automatic)
        val step = if (automatic) UpdateStep.AutomaticCheck else UpdateStep.ManualCheck
        val task =
            scope.async(Dispatchers.IO) {
                restored.await()
                lookups.withLock {
                    mutable.update { it.copy(checking = true) }
                    val previous = state.value.release
                    val confirmed =
                        try {
                            // A manual retry also refreshes the checksum of a replaced same-tag file.
                            val known =
                                previous.takeIf {
                                    automatic &&
                                        state.value.stage != UpdateStage.Blocked &&
                                        state.value.issue != UpdateIssue.Digest
                                }
                            val next = feed.latest(installed, known, operation)?.takeIf { it.code > installed }
                            if (previous != next) {
                                try {
                                    store.save(next)
                                } catch (failure: Exception) {
                                    journal?.record(UpdateStep.Save, next, failure)
                                }
                            }
                            mutable.update { old ->
                                when {
                                    next == null -> AppUpdateState()
                                    old.release?.fileId != next.fileId -> AppUpdateState(next)
                                    old.stage == UpdateStage.Ready &&
                                        !store.ready(
                                            next,
                                        ) -> AppUpdateState(next, UpdateStage.Retry, issue = UpdateIssue.Missing)
                                    else -> old.copy(release = next, checking = false)
                                }
                            }
                            if (previous?.fileId != next?.fileId) {
                                scope.launch(Dispatchers.IO) { transfers.withLock { store.prune(state.value.release) } }
                            }
                            journal?.record(step, next)
                            true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            journal?.record(step, previous, failure)
                            false
                        } finally {
                            mutable.update { it.copy(checking = false) }
                        }
                    scheduleJobs(confirmed)
                    confirmed
                }
            }
        pending = task
        return task
    }

    fun foreground(reconnected: Boolean = false) {
        val inFlight = reconnected && synchronized(this) { pending?.isActive == true }
        val lookup = check(automatic = true)
        scope.launch {
            if (!lookup.await() && (!inFlight || !check(automatic = true).await())) return@launch
            val current = state.value
            if (enabled.value && current.release != null && current.stage == UpdateStage.Available && unmetered()) {
                prepare(current.release)
            }
        }
    }

    suspend fun backgroundDownload(): Boolean {
        if (!enabled.value) return true
        restored.await()
        if (state.value.release == null || state.value.stage != UpdateStage.Available) return true
        // Wi-Fi can arrive hours later. Share a live request, never an old completed lookup.
        if (!check(automatic = true).await() || !enabled.value) return true
        val current = state.value
        if (current.release == null || current.stage != UpdateStage.Available) return true
        return prepare(current.release) || !enabled.value || state.value.stage != UpdateStage.Available
    }

    @Synchronized
    fun request(
        target: ClientRelease,
        allowMetered: Boolean,
    ): Deferred<Boolean> {
        requested?.let { (id, task) -> if (id == target.fileId && task.isActive) return task }
        val observed = state.value.stage
        return scope
            .async {
                prepare(target, allowMetered, observed)
            }.also { requested = target.fileId to it }
    }

    private suspend fun prepare(
        target: ClientRelease,
        allowMetered: Boolean = false,
        observed: UpdateStage? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            restored.await()
            transfers.withLock {
                if (!current(target) || state.value.stage == UpdateStage.Blocked) return@withLock false
                if (state.value.stage == UpdateStage.Ready && store.ready(target)) return@withLock true
                val auto = observed == null
                if (auto && state.value.stage != UpdateStage.Available) return@withLock true
                if (!auto && observed != state.value.stage) return@withLock false
                val local = observed == UpdateStage.Recheck || store.staged(target)
                if (!local && !allowMetered && !unmetered()) return@withLock false
                val operation = UpdateRequest(auto)
                synchronized(this@AppUpdates) {
                    if (auto && !enabled.value) return@withLock true
                    transfer = operation
                }
                val step =
                    when {
                        local -> UpdateStep.Recheck
                        auto -> UpdateStep.AutomaticDownload
                        else -> UpdateStep.ManualDownload
                    }
                val offset = store.received(target)
                change(
                    target,
                    UpdateStage.Downloading,
                    if (local) 100 else store.progress(target),
                    downloadedBytes = offset,
                    totalBytes = target.bytes,
                    bytesPerSecond = 0L,
                )
                val trackForeground = !local && !auto
                if (trackForeground) {
                    onDownloadProgress(true, target, offset, target.bytes, 0L)
                }
                try {
                    store.fetch(
                        target,
                        { current(target) && !operation.stopped && (allowMetered || unmetered()) },
                        operation,
                        local,
                        onTransfer = { done, total, bps ->
                            mutable.update {
                                if (it.release?.fileId == target.fileId) {
                                    it.copy(downloadedBytes = done, totalBytes = total, bytesPerSecond = bps)
                                } else {
                                    it
                                }
                            }
                            if (trackForeground) onDownloadProgress(true, target, done, total, bps)
                        },
                    ) {
                        change(target, UpdateStage.Downloading, it)
                    }
                    if (!current(target)) {
                        store.prune(state.value.release)
                        return@withLock false
                    }
                    journal?.record(step, target, offset = offset, completed = target.bytes)
                    change(target, UpdateStage.Ready, 100, downloadedBytes = target.bytes, totalBytes = target.bytes, bytesPerSecond = 0L)
                    true
                } catch (cancelled: CancellationException) {
                    val saved = store.received(target)
                    change(
                        target,
                        UpdateStage.Available,
                        store.progress(target),
                        downloadedBytes = saved,
                        totalBytes = target.bytes,
                        bytesPerSecond = 0L,
                    )
                    throw cancelled
                } catch (failure: Exception) {
                    val saved = store.received(target)
                    if (operation.stopped || (failure !is UpdateFailure && !local && !allowMetered && !unmetered())) {
                        change(
                            target,
                            UpdateStage.Available,
                            store.progress(target),
                            downloadedBytes = saved,
                            totalBytes = target.bytes,
                            bytesPerSecond = 0L,
                        )
                    } else if (current(target)) {
                        failed(target, failure, step, offset)
                    }
                    false
                } finally {
                    if (trackForeground) {
                        onDownloadProgress(false, target, store.received(target), target.bytes, 0L)
                    }
                    synchronized(this@AppUpdates) { transfer = null }
                }
            }
        }

    suspend fun forInstaller(target: ClientRelease): File? =
        withContext(Dispatchers.IO) {
            transfers.withLock {
                if (!current(target) || state.value.stage != UpdateStage.Ready) return@withLock null
                try {
                    val file = store.checked(target) ?: throw UpdateFailure(UpdateIssue.Missing)
                    journal?.record(UpdateStep.VerifyForInstall, target)
                    file.takeIf { current(target) }
                } catch (failure: Exception) {
                    failed(target, failure, UpdateStep.VerifyForInstall)
                    null
                }
            }
        }

    fun installEvent(
        step: UpdateStep,
        target: ClientRelease,
        failure: Exception? = null,
    ) {
        scope.launch(Dispatchers.IO) { journal?.record(step, target, failure) }
    }

    private fun failed(
        target: ClientRelease,
        failure: Exception,
        step: UpdateStep,
        offset: Long? = null,
    ) {
        if (!current(target)) return
        val issue = failure.updateFailure().issue
        store.pause(target, issue)
        journal?.record(step, target, failure, offset, store.received(target))
        val stage =
            when {
                issue.incompatible -> UpdateStage.Blocked
                store.staged(target) -> UpdateStage.Recheck
                store.spaceLow(target) -> UpdateStage.LowSpace
                else -> UpdateStage.Retry
            }
        change(target, stage, store.progress(target), issue)
    }

    private fun current(target: ClientRelease) = state.value.release?.fileId == target.fileId

    private fun change(
        target: ClientRelease,
        stage: UpdateStage,
        progress: Int = 0,
        issue: UpdateIssue? = null,
        downloadedBytes: Long? = null,
        totalBytes: Long? = null,
        bytesPerSecond: Long? = null,
    ) {
        mutable.update {
            if (it.release?.fileId == target.fileId) {
                it.copy(
                    stage = stage,
                    progress = progress,
                    issue = issue,
                    downloadedBytes = downloadedBytes ?: it.downloadedBytes,
                    totalBytes = totalBytes ?: target.bytes,
                    bytesPerSecond = bytesPerSecond ?: it.bytesPerSecond,
                    preparingInstall = if (stage != UpdateStage.Ready) false else it.preparingInstall,
                    installError = if (stage == UpdateStage.Downloading) null else it.installError,
                )
            } else {
                it
            }
        }
    }
}
