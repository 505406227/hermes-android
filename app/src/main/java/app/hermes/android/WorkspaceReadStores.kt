package app.hermes.android

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.UUID

@Composable
internal fun rememberNetworkRevision(
    context: Context,
    lifecycle: Lifecycle,
): Int = rememberDeviceNetwork(context, lifecycle).revision

@Composable
internal fun rememberNetworkOnline(
    context: Context,
    lifecycle: Lifecycle,
): Boolean = rememberDeviceNetwork(context, lifecycle).mayHaveInternet

/** The default route and named Bot routes can have different access to the same session ID. */
internal class WorkspaceReadStores(
    private val context: Context,
    accountKey: String,
) {
    private val prefix = "mo.workspaces." + UUID.nameUUIDFromBytes(accountKey.toByteArray())
    private val index = context.getSharedPreferences(prefix, Context.MODE_PRIVATE)
    private val stores = mutableMapOf<String, WorkspaceReadCache>()

    fun forProfile(profile: String?): WorkspaceReadCache {
        val key = profile.orEmpty()
        return stores.getOrPut(key) {
            val known = index.getStringSet("routes", emptySet()).orEmpty()
            if (key !in known) index.edit().putStringSet("routes", known + key).apply()
            WorkspaceReadCache(context.getSharedPreferences("$prefix.$key", Context.MODE_PRIVATE))
        }
    }

    internal fun savedPreviews(): List<WorkspaceReadCache> =
        index.getStringSet("routes", emptySet()).orEmpty().map { route ->
            WorkspaceReadCache(context.getSharedPreferences("$prefix.$route", Context.MODE_PRIVATE))
        }

    fun retain(routes: Set<String?>) {
        val keep = routes.mapTo(mutableSetOf()) { it.orEmpty() }
        val known = index.getStringSet("routes", emptySet()).orEmpty().toSet()
        for (removed in known - keep) {
            forProfile(removed).clear()
            stores.remove(removed)
        }
        if ((known - keep).isNotEmpty()) index.edit().putStringSet("routes", known.intersect(keep)).apply()
    }
}

/** One read pass for a nested list/detail or transcript request, never a mutable write intent. */
internal class WorkspaceReadAccess(
    api: Api,
    private val profile: String,
) {
    private val services = api.services
    private val access = api.nativeGateway.phoneProfileAccess(profile)
    private val route = services.rest("/api/profiles", profile = profile)
    private val epoch = services.epochFor(route)

    fun verify() {
        if (!access.current || !services.isCurrent(route)) throw CancellationException("读取范围已变化")
        if (services.epochFor(route) != epoch) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
    }

    fun admit(
        path: String,
        manual: Boolean = false,
    ) {
        verify()
        services.requireRead(services.rest(path, profile = profile), manual)
    }
}

/** Each independent source has one foreground reader. Re-entering STARTED starts a fresh pass. */
internal suspend fun pollWorkspaceReads(
    startAfterMs: Long,
    intervalMs: Long,
    onUnauthorized: () -> Unit,
    services: ServiceAvailability,
    targets: () -> List<ServiceTarget>,
    read: suspend () -> Unit,
) {
    delay(startAfterMs)
    var retryMs = 3_000L
    while (currentCoroutineContext().isActive) {
        // Resuming a screen or switching routes must not reset an outstanding server deadline.
        // Wait for one dependency at a time, then recheck all of them before starting the pass.
        while (true) {
            val blocked = targets().firstOrNull { !services.mayRead(it) } ?: break
            services.awaitRead(blocked)
        }
        val next =
            try {
                read()
                retryMs = 3_000L
                intervalMs
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is ApiException && failure.httpCode == 401) {
                    onUnauthorized()
                    return
                }
                if (failure is ApiException && failure.httpCode in setOf(403, 404, 405)) {
                    retryMs = intervalMs
                    intervalMs
                } else {
                    retryMs.also { retryMs = (retryMs * 2).coerceAtMost(intervalMs) }
                }
            }
        delay(next)
    }
}
