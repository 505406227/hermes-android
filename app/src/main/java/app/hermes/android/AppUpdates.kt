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

internal enum class UpdateStage { Available, Downloading, Paused, Ready, Retry, Recheck, LowSpace, Blocked }

internal data class ActiveInstallSession(
    val sessionId: Int,
    val fileId: String,
)

internal class InstallSessionCopyHandle(
    val sessionId: Int,
    val fileId: String,
) {
    @Volatile
    var cancelled: Boolean = false
        private set

    fun cancel() {
        cancelled = true
    }
}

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
    initialActiveInstallSession: ActiveInstallSession? = null,
    private val persistActiveInstallSession: (ActiveInstallSession?) -> Unit = {},
    private val abandonInstallSession: (Int, String) -> Unit = { _, _ -> },
) {
    private val enabled = MutableStateFlow(initialAutomatic)
    val automatic = enabled.asStateFlow()
    val installedVersionCode: Long get() = installed
    private val mutable = MutableStateFlow(AppUpdateState())
    val state = mutable.asStateFlow()
    private val transfers = Mutex()
    private val lookups = Mutex()
    private var requested: Pair<String, Deferred<Boolean>>? = null
    private var pending: Deferred<Boolean>? = null
    private var pendingManual: Deferred<Boolean>? = null
    private var transfer: UpdateRequest? = null
    private var transferFileId: String? = null
    private var activeInstallCopy: InstallSessionCopyHandle? = null
    private val withdrawnFileIds = mutableSetOf<String>()
    private var withdrawalEpoch: Long = 0L

    init {
        // Older builds could leave a persisted APK job behind. Preserve the hourly check.
        if (!initialAutomatic) clearDownloadJob()
    }

    @Volatile private var pendingInstallFileId: String? = initialPendingInstallFileId

    @Volatile private var activeInstallSession: ActiveInstallSession? = initialActiveInstallSession

    fun pendingInstallFileId(): String? = pendingInstallFileId

    fun isWithdrawn(fileId: String): Boolean = synchronized(this) { fileId in withdrawnFileIds }

    fun activeInstallSession(): ActiveInstallSession? = activeInstallSession

    fun beginInstallSessionCopy(
        sessionId: Int,
        fileId: String,
    ): InstallSessionCopyHandle? {
        if (sessionId == -1 || fileId.isBlank()) return null
        val oldSameFile: ActiveInstallSession?
        val handle: InstallSessionCopyHandle
        synchronized(this) {
            val currentRelease = state.value.release
            if (fileId in withdrawnFileIds ||
                (currentRelease != null && (currentRelease.fileId != fileId || state.value.stage != UpdateStage.Ready))
            ) {
                return null
            }
            activeInstallCopy?.takeIf { it.fileId == fileId && it.sessionId != sessionId }?.cancel()
            oldSameFile = activeInstallSession?.takeIf { it.fileId == fileId && it.sessionId != sessionId }
            val session = ActiveInstallSession(sessionId = sessionId, fileId = fileId)
            handle = InstallSessionCopyHandle(sessionId = sessionId, fileId = fileId)
            activeInstallSession = session
            activeInstallCopy = handle
            persistActiveInstallSession(session)
        }
        if (oldSameFile != null) {
            runCatching { abandonInstallSession(oldSameFile.sessionId, oldSameFile.fileId) }
        }
        return handle
    }

    @Synchronized
    fun canCommitInstallSession(
        sessionId: Int,
        fileId: String,
    ): Boolean {
        val handle = activeInstallCopy
        val expected = activeInstallSession
        val currentRelease = state.value.release
        return expected != null &&
            expected.sessionId == sessionId &&
            expected.fileId == fileId &&
            fileId !in withdrawnFileIds &&
            (handle == null || (handle.sessionId == sessionId && handle.fileId == fileId && !handle.cancelled)) &&
            (currentRelease == null || (currentRelease.fileId == fileId && state.value.stage == UpdateStage.Ready))
    }

    fun recordActiveInstallSession(
        sessionId: Int,
        fileId: String,
    ) {
        if (sessionId == -1 || fileId.isBlank()) return
        synchronized(this) {
            if (fileId in withdrawnFileIds) return
            val session = ActiveInstallSession(sessionId = sessionId, fileId = fileId)
            activeInstallSession = session
            persistActiveInstallSession(session)
        }
    }

    fun matchesActiveInstallSession(
        sessionId: Int,
        fileId: String?,
    ): Boolean {
        if (sessionId == -1 || fileId.isNullOrBlank()) return false
        synchronized(this) {
            if (fileId in withdrawnFileIds) return false
            val expected = activeInstallSession ?: return false
            if (expected.sessionId != sessionId || expected.fileId != fileId) return false
            val currentRelease = state.value.release
            return currentRelease == null || currentRelease.fileId == fileId
        }
    }

    fun clearActiveInstallSession(
        sessionId: Int? = null,
        fileId: String? = null,
    ) {
        synchronized(this) {
            val copy = activeInstallCopy
            if (copy != null &&
                (sessionId == null || copy.sessionId == sessionId) &&
                (fileId == null || copy.fileId == fileId)
            ) {
                copy.cancel()
                activeInstallCopy = null
            }
            val current = activeInstallSession ?: return
            if ((sessionId == null || current.sessionId == sessionId) &&
                (fileId == null || current.fileId == fileId)
            ) {
                activeInstallSession = null
                persistActiveInstallSession(null)
            }
        }
    }

    private fun withdrawPackage(target: ClientRelease) {
        val activeTransferToStop: UpdateRequest?
        val copyToCancel: InstallSessionCopyHandle?
        val staleSession: ActiveInstallSession?
        synchronized(this) {
            withdrawnFileIds.add(target.fileId)
            withdrawalEpoch++
            activeTransferToStop = transfer?.takeIf { transferFileId == target.fileId }
            copyToCancel = activeInstallCopy?.takeIf { it.fileId == target.fileId }
            if (copyToCancel != null) activeInstallCopy = null
            staleSession = activeInstallSession?.takeIf { it.fileId == target.fileId }
            if (staleSession != null) {
                activeInstallSession = null
                persistActiveInstallSession(null)
            }
        }
        activeTransferToStop?.stop()
        copyToCancel?.cancel()
        consumePendingInstallIfMatches(target.fileId)
        if (staleSession != null) {
            runCatching { abandonInstallSession(staleSession.sessionId, staleSession.fileId) }
        }
        store.recordWithdrawn(target.fileId)
        store.pause(target, UpdateIssue.Withdrawn)
        mutable.update { old ->
            if (old.release?.fileId == target.fileId) {
                old.copy(
                    stage = UpdateStage.Blocked,
                    issue = UpdateIssue.Withdrawn,
                    preparingInstall = false,
                    checking = false,
                )
            } else {
                old
            }
        }
    }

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
                if (preparing && isWithdrawn(target.fileId)) {
                    return@update it
                }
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
        fileId: String? = target?.fileId,
        sessionId: Int? = null,
    ) {
        if (sessionId != null && !matchesActiveInstallSession(sessionId, fileId)) return
        val expectedFileId = fileId?.takeIf(String::isNotBlank) ?: return
        clearActiveInstallSession(sessionId = sessionId, fileId = expectedFileId)
        if (target != null && (error != null || failure != null)) {
            installEvent(UpdateStep.Installer, target, failure)
        } else if (target != null) {
            installEvent(UpdateStep.Installer, target)
        }
        mutable.update {
            if (it.release?.fileId == expectedFileId) {
                it.copy(preparingInstall = false, installError = error)
            } else {
                it
            }
        }
    }

    fun pauseManualDownload(fileId: String? = null): Boolean {
        val targetToPersist: ClientRelease
        synchronized(this) {
            val currentRelease = state.value.release
            if (fileId != null && currentRelease != null && currentRelease.fileId != fileId) return false
            val active = transfer
            if (active != null) {
                if (fileId != null && transferFileId != null && transferFileId != fileId) return false
                active.pauseByUser()
                return true
            }
            val candidate =
                currentRelease?.takeIf {
                    (fileId == null || it.fileId == fileId) &&
                        state.value.stage in setOf(UpdateStage.Available, UpdateStage.Downloading)
                } ?: return false
            targetToPersist = candidate
        }
        val target = targetToPersist
        scope.launch(Dispatchers.IO) {
            transfers.withLock {
                if (!current(target) ||
                    state.value.stage !in setOf(UpdateStage.Available, UpdateStage.Downloading)
                ) {
                    return@withLock
                }
                store.markUserPaused(target)
                change(
                    target,
                    UpdateStage.Paused,
                    store.progress(target),
                    downloadedBytes = store.received(target),
                    totalBytes = target.bytes,
                    bytesPerSecond = 0L,
                )
                clearDownloadJob()
            }
        }
        return true
    }

    private val restored =
        scope.async(Dispatchers.IO) {
            val persistedWithdrawn = store.loadWithdrawnIds()
            if (persistedWithdrawn.isNotEmpty()) {
                synchronized(this@AppUpdates) { withdrawnFileIds.addAll(persistedWithdrawn) }
            }
            val cached = store.cached(installed)
            store.prune(cached)
            if (cached == null) {
                val stale = activeInstallSession
                store.save(null)
                markPendingInstallAfterPermission(null)
                clearActiveInstallSession()
                if (stale != null) runCatching { abandonInstallSession(stale.sessionId, stale.fileId) }
            } else {
                val stale = activeInstallSession?.takeIf { it.fileId != cached.fileId }
                if (stale != null) {
                    clearActiveInstallSession(stale.sessionId, stale.fileId)
                    runCatching { abandonInstallSession(stale.sessionId, stale.fileId) }
                }
                var issue = store.pauseReason(cached)
                if (cached.fileId in persistedWithdrawn || issue == UpdateIssue.Withdrawn) {
                    issue = UpdateIssue.Withdrawn
                    synchronized(this@AppUpdates) { withdrawnFileIds.add(cached.fileId) }
                    store.recordWithdrawn(cached.fileId)
                    val matchingSession = activeInstallSession?.takeIf { it.fileId == cached.fileId }
                    if (matchingSession != null) {
                        clearActiveInstallSession(matchingSession.sessionId, matchingSession.fileId)
                        runCatching { abandonInstallSession(matchingSession.sessionId, matchingSession.fileId) }
                    }
                    consumePendingInstallIfMatches(cached.fileId)
                    store.prune(null)
                }
                val ready =
                    if (issue == UpdateIssue.Withdrawn) {
                        false
                    } else {
                        try {
                            store.checked(cached) != null
                        } catch (failure: Exception) {
                            journal?.record(UpdateStep.Restore, cached, failure)
                            issue = failure.updateFailure().issue
                            store.pause(cached, issue)
                            false
                        }
                    }
                val bytes = store.received(cached)
                mutable.value =
                    AppUpdateState(
                        cached,
                        when {
                            ready -> UpdateStage.Ready
                            issue?.incompatible == true -> UpdateStage.Blocked
                            store.staged(cached) -> UpdateStage.Recheck
                            store.isUserPaused(cached) -> UpdateStage.Paused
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
        if (automatic) {
            pendingManual?.takeIf { it.isActive }?.let { return it }
            pending?.takeIf { it.isActive }?.let { return it }
        } else {
            pendingManual?.takeIf { it.isActive }?.let { return it }
        }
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
                            val epochAtStart = synchronized(this@AppUpdates) { withdrawalEpoch }
                            val next = feed.latest(installed, known, operation)?.takeIf { it.code > installed }
                            if (automatic &&
                                next != null &&
                                isWithdrawn(next.fileId) &&
                                previous != null &&
                                previous.fileId != next.fileId &&
                                !isWithdrawn(previous.fileId)
                            ) {
                                journal?.record(step, previous, UpdateFailure(UpdateIssue.Withdrawn, tag = next.build.tag))
                                false
                            } else {
                                if (previous != next) {
                                    try {
                                        store.save(next)
                                    } catch (failure: Exception) {
                                        journal?.record(UpdateStep.Save, next, failure)
                                    }
                                }
                                val clearedWithdrawal =
                                    !automatic &&
                                        next != null &&
                                        isWithdrawn(next.fileId) &&
                                        synchronized(this@AppUpdates) { withdrawalEpoch == epochAtStart }
                                if (clearedWithdrawal) {
                                    synchronized(this@AppUpdates) { withdrawnFileIds.remove(next.fileId) }
                                    store.clearWithdrawn(next.fileId)
                                    store.clearPausedIfMatches(requireNotNull(next))
                                }
                                val nextStillWithdrawn = next != null && isWithdrawn(next.fileId)
                                mutable.update { old ->
                                    when {
                                        next == null -> AppUpdateState()
                                        nextStillWithdrawn -> AppUpdateState(next, UpdateStage.Blocked, issue = UpdateIssue.Withdrawn)
                                        old.release?.fileId != next.fileId -> AppUpdateState(next)
                                        clearedWithdrawal -> AppUpdateState(next)
                                        old.stage == UpdateStage.Ready &&
                                            !store.ready(
                                                next,
                                            ) -> AppUpdateState(next, UpdateStage.Retry, issue = UpdateIssue.Missing)
                                        else -> old.copy(release = next, checking = false)
                                    }
                                }
                                if (previous?.fileId != next?.fileId) {
                                    val supersededSession = activeInstallSession
                                    clearActiveInstallSession()
                                    markPendingInstallAfterPermission(null)
                                    if (supersededSession != null && supersededSession.fileId != next?.fileId) {
                                        runCatching { abandonInstallSession(supersededSession.sessionId, supersededSession.fileId) }
                                    }
                                    scope.launch(Dispatchers.IO) { transfers.withLock { store.prune(state.value.release) } }
                                }
                                journal?.record(step, next)
                                true
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: UpdateFailure) {
                            val matchesPrevious =
                                previous != null &&
                                    (
                                        (failure.fileId != null && failure.fileId == previous.fileId) ||
                                            (failure.tag != null && failure.tag == previous.build.tag)
                                    )
                            if (failure.issue == UpdateIssue.Withdrawn && matchesPrevious) {
                                withdrawPackage(requireNotNull(previous))
                            }
                            journal?.record(step, previous, failure)
                            false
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
        if (!automatic) pendingManual = task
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
                if (!current(target) || isWithdrawn(target.fileId) || state.value.stage == UpdateStage.Blocked) return@withLock false
                if (state.value.stage == UpdateStage.Ready && store.ready(target)) return@withLock true
                val auto = observed == null
                if (auto && (state.value.stage != UpdateStage.Available || store.isUserPaused(target))) return@withLock true
                if (!auto && observed != state.value.stage) return@withLock false
                val local = observed == UpdateStage.Recheck || store.staged(target)
                if (!local && !allowMetered && !unmetered()) return@withLock false
                if (!auto) store.clearUserPaused(target)
                val operation = UpdateRequest(auto)
                synchronized(this@AppUpdates) {
                    if (isWithdrawn(target.fileId) || !current(target)) return@withLock false
                    if (auto && !enabled.value) return@withLock true
                    transfer = operation
                    transferFileId = target.fileId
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
                    if (isWithdrawn(target.fileId)) {
                        store.deletePackageFiles(target)
                        return@withLock false
                    }
                    if (!current(target) || state.value.stage == UpdateStage.Blocked) {
                        store.prune(state.value.release, preservePaused = state.value.issue == UpdateIssue.Withdrawn)
                        return@withLock false
                    }
                    journal?.record(step, target, offset = offset, completed = target.bytes)
                    change(target, UpdateStage.Ready, 100, downloadedBytes = target.bytes, totalBytes = target.bytes, bytesPerSecond = 0L)
                    true
                } catch (cancelled: CancellationException) {
                    val saved = store.received(target)
                    when {
                        isWithdrawn(target.fileId) -> store.deletePackageFiles(target)
                        operation.userPaused -> {
                            store.markUserPaused(target)
                            change(
                                target,
                                UpdateStage.Paused,
                                store.progress(target),
                                downloadedBytes = saved,
                                totalBytes = target.bytes,
                                bytesPerSecond = 0L,
                            )
                            clearDownloadJob()
                        }
                        else ->
                            change(
                                target,
                                UpdateStage.Available,
                                store.progress(target),
                                downloadedBytes = saved,
                                totalBytes = target.bytes,
                                bytesPerSecond = 0L,
                            )
                    }
                    throw cancelled
                } catch (failure: Exception) {
                    val saved = store.received(target)
                    when {
                        isWithdrawn(target.fileId) -> store.deletePackageFiles(target)
                        operation.userPaused -> {
                            store.markUserPaused(target)
                            change(
                                target,
                                UpdateStage.Paused,
                                store.progress(target),
                                downloadedBytes = saved,
                                totalBytes = target.bytes,
                                bytesPerSecond = 0L,
                            )
                            clearDownloadJob()
                        }
                        operation.stopped || (failure !is UpdateFailure && !local && !allowMetered && !unmetered()) ->
                            change(
                                target,
                                UpdateStage.Available,
                                store.progress(target),
                                downloadedBytes = saved,
                                totalBytes = target.bytes,
                                bytesPerSecond = 0L,
                            )
                        current(target) -> failed(target, failure, step, offset)
                    }
                    false
                } finally {
                    if (trackForeground) {
                        onDownloadProgress(false, target, store.received(target), target.bytes, 0L)
                    }
                    synchronized(this@AppUpdates) {
                        if (transfer === operation) {
                            transfer = null
                            transferFileId = null
                        }
                    }
                }
            }
        }

    suspend fun forInstaller(target: ClientRelease): File? =
        withContext(Dispatchers.IO) {
            transfers.withLock {
                if (!current(target) || isWithdrawn(target.fileId) || state.value.stage != UpdateStage.Ready) return@withLock null
                try {
                    val file = store.checked(target) ?: throw UpdateFailure(UpdateIssue.Missing)
                    journal?.record(UpdateStep.VerifyForInstall, target)
                    file.takeIf { current(target) && !isWithdrawn(target.fileId) }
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
        if (issue == UpdateIssue.Withdrawn) {
            withdrawPackage(target)
            journal?.record(step, target, failure, offset, store.received(target))
            return
        }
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
                if (isWithdrawn(target.fileId) && (stage != UpdateStage.Blocked || issue != UpdateIssue.Withdrawn)) {
                    return@update it
                }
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
