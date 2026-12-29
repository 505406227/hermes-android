package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class ApprovalBatchResult(
    val confirmed: Set<String>,
    val failed: Map<String, Long>,
)

/** A preview captures specific profile grants. A new name or a revoked and restored grant cannot join it. */
internal class BotApprovalBatch(
    private val store: BotProfileStore,
    private val prefs: BotProfilePreferences,
) {
    private val lock = Mutex()

    fun targets(includeIndependent: Boolean): Map<String, Long> {
        if (!store.directoryVerified) return emptyMap()
        return store.directory
            ?.profiles
            .orEmpty()
            .filter { includeIndependent || prefs.followsApproval(it) }
            .mapNotNull { id -> store.avatarGrant(id)?.let { id to it } }
            .toMap()
    }

    suspend fun apply(
        targets: Map<String, Long>,
        mode: BotApprovalMode,
        expectedDefaultMode: BotApprovalMode = mode,
    ): ApprovalBatchResult =
        lock.withLock {
            val confirmed = mutableSetOf<String>()
            val failed = mutableMapOf<String, Long>()
            if (targets.isNotEmpty()) store.freshDirectory()
            for ((name, grant) in targets) {
                try {
                    if (prefs.approvalDefaults().mode != expectedDefaultMode || store.profileGrant(name) != grant) {
                        failed[name] = grant
                        continue
                    }
                    val previous = store.approvalMode(name)
                    if (store.profileGrant(name) != grant) throw BotProfileProblem("目标已变更")
                    val actual = if (previous == mode) previous else store.approvalMode(name, mode, follow = true, expectedGrant = grant)
                    if (actual != mode || store.profileGrant(name) != grant) throw BotProfileProblem("回读与选择不一致")
                    prefs.setApprovalFollow(name, true, actual)
                    confirmed.add(name)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is ApiException && failure.httpCode == 401) throw failure
                    failed[name] = grant
                }
            }
            ApprovalBatchResult(confirmed, failed)
        }
}
