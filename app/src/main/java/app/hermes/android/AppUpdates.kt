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

internal enum class UpdateStage { Available, Downloading, Ready, Retry }

internal data class AppUpdateState(
    val release: ClientRelease? = null,
    val stage: UpdateStage = UpdateStage.Available,
    val progress: Int = 0,
    val checking: Boolean = false,
)

/** One instance per app process. Changing servers or signing out never starts another transfer. */
internal class AppUpdates(
    private val scope: CoroutineScope,
    private val installed: Long,
    private val feed: ReleaseLookup,
    private val store: AppUpdateStore,
    val unmetered: () -> Boolean,
    private val schedule: (ClientRelease?) -> Unit,
) {
    private val mutable = MutableStateFlow(AppUpdateState())
    val state = mutable.asStateFlow()
    private val transfers = Mutex()
    private var pending: Deferred<Boolean>? = null
    private val restored = scope.async {
        val cached = store.cached(installed)
        store.prune(cached)
        if (cached == null) {
            store.save(null)
        } else {
            val ready = store.ready(cached) && runCatching { store.checked(cached) != null }.getOrDefault(false)
            mutable.value = AppUpdateState(cached, if (ready) UpdateStage.Ready else UpdateStage.Available)
        }
    }

    // Only coalesce calls that are in flight. A completed check never suppresses the next resume.
    @Synchronized
    fun check(): Deferred<Boolean> {
        pending?.takeIf { it.isActive }?.let { return it }
        return scope.async {
            restored.await()
            mutable.update { it.copy(checking = true) }
            try {
                val previous = state.value.release
                val next = feed.latest(installed, previous)?.takeIf { it.code > installed }
                if (previous != next) runCatching { store.save(next) }
                mutable.update { old ->
                    when {
                        next == null -> AppUpdateState()
                        old.release?.fileId != next.fileId -> AppUpdateState(next)
                        old.stage == UpdateStage.Ready && !store.ready(next) -> AppUpdateState(next)
                        else -> old.copy(release = next, checking = false)
                    }
                }
                if (previous?.fileId != next?.fileId) {
                    scope.launch { transfers.withLock { store.prune(state.value.release) } }
                }
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            } finally {
                mutable.update { it.copy(checking = false) }
                val current = state.value
                runCatching { schedule(current.release?.takeUnless { current.stage == UpdateStage.Ready }) }
            }
        }.also { pending = it }
    }

    fun foreground(reconnected: Boolean = false) {
        val inFlight = if (reconnected) synchronized(this) { pending?.takeIf { it.isActive } } else null
        val lookup = inFlight ?: check()
        scope.launch {
            // A request still bound to the old network may fail just after the new one comes up.
            if (!lookup.await() && inFlight != null) check().await()
            val current = state.value
            if (current.release != null && current.stage != UpdateStage.Ready &&
                current.stage != UpdateStage.Downloading && unmetered()
            ) {
                prepare(current.release)
            }
        }
    }

    suspend fun backgroundDownload(): Boolean {
        restored.await()
        val current = state.value
        return current.release == null || current.stage == UpdateStage.Ready || prepare(current.release)
    }

    /** A visible sheet can opt into a metered download. Auto jobs always keep the network guard. */
    fun request(target: ClientRelease, allowMetered: Boolean) =
        scope.async { prepare(target, allowMetered) }

    private suspend fun prepare(target: ClientRelease, allowMetered: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            restored.await()
            transfers.withLock {
                if (!current(target)) return@withLock false
                if (state.value.stage == UpdateStage.Ready && store.ready(target)) return@withLock true
                if (!allowMetered && !unmetered()) return@withLock false
                change(target, UpdateStage.Downloading)
                try {
                    store.fetch(target, { current(target) && (allowMetered || unmetered()) }) {
                        change(target, UpdateStage.Downloading, it)
                    }
                    if (!current(target)) {
                        store.prune(state.value.release)
                        return@withLock false
                    }
                    change(target, UpdateStage.Ready, 100)
                    true
                } catch (cancelled: CancellationException) {
                    change(target, UpdateStage.Available)
                    throw cancelled
                } catch (_: Exception) {
                    change(target, if (!allowMetered && !unmetered()) UpdateStage.Available else UpdateStage.Retry)
                    false
                }
            }
        }

    suspend fun forInstaller(target: ClientRelease): File? = withContext(Dispatchers.IO) {
        transfers.withLock {
            if (!current(target) || state.value.stage != UpdateStage.Ready) return@withLock null
            val verified = runCatching { store.checked(target) }.getOrNull()
            if (verified == null) change(target, UpdateStage.Retry)
            verified?.takeIf { current(target) }
        }
    }

    private fun current(target: ClientRelease) = state.value.release?.fileId == target.fileId

    private fun change(target: ClientRelease, stage: UpdateStage, progress: Int = 0) {
        mutable.update { if (it.release?.fileId == target.fileId) it.copy(stage = stage, progress = progress) else it }
    }
}
