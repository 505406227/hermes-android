package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

internal data class PickerQuotaPage(
    val generation: Long,
    val providers: Map<String, ProviderQuota> = emptyMap(),
    val issue: String? = null,
)

/** One collector per exact provider set and authorization scope, owned only by the open model menu. */
internal suspend fun collectPickerQuota(
    requested: Set<String>,
    generations: StateFlow<Long>,
    permitted: () -> Boolean,
    read: suspend (Set<String>) -> PickerQuotaPage,
    publish: (PickerQuotaPage?) -> Unit,
) {
    if (requested.isEmpty()) return
    var readGeneration: Long? = null
    generations.collect { active ->
        if (!permitted()) {
            publish(PickerQuotaPage(active, issue = "登录或 Bot 权限已变化"))
            return@collect
        }
        if (readGeneration == active) return@collect
        if (active == 0L && readGeneration != null) {
            readGeneration = 0L
            publish(PickerQuotaPage(0L, issue = "连接已断开，暂时无法核对额度"))
            return@collect
        }
        publish(null)
        val result =
            try {
                read(requested)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                // A connection change during the RPC is not a picker dismissal. Read the new generation once.
                if (generations.value == active &&
                    permitted()
                ) {
                    publish(PickerQuotaPage(active, issue = "当前连接已变化"))
                }
                return@collect
            }
        currentCoroutineContext().ensureActive()
        if (!permitted()) {
            publish(PickerQuotaPage(active, issue = "登录或 Bot 权限已变化"))
            return@collect
        }
        if (result.generation != generations.value) {
            if (generations.value == 0L) publish(PickerQuotaPage(0L, issue = "连接已断开，暂时无法核对额度"))
            return@collect
        }
        // Opening a picker on a cached catalog can create its first socket during this read.
        readGeneration = result.generation
        publish(result.copy(providers = result.providers.filterKeys { it in requested }))
    }
}
