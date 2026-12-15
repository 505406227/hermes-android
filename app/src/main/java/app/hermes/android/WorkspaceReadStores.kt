package app.hermes.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import java.util.UUID

@Composable
internal fun rememberNetworkRevision(
    context: Context,
    lifecycle: Lifecycle,
): Int {
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(context, lifecycle) {
        val network = context.getSystemService(ConnectivityManager::class.java) ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            callbackFlow {
                var previous = network.activeNetwork
                val listener =
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(current: Network) {
                            if (previous != current) trySend(Unit)
                            previous = current
                        }

                        override fun onLost(current: Network) {
                            if (previous == current) previous = null
                        }
                    }
                try {
                    network.registerDefaultNetworkCallback(listener)
                } catch (_: RuntimeException) {
                    close()
                    return@callbackFlow
                }
                awaitClose { network.unregisterNetworkCallback(listener) }
            }.collect { revision++ }
        }
    }
    return revision
}

@Composable
internal fun rememberNetworkOnline(
    context: Context,
    lifecycle: Lifecycle,
): Boolean {
    fun currentOnline(manager: ConnectivityManager?): Boolean {
        val active = manager?.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(active) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
    var online by remember(context) {
        mutableStateOf(
            runCatching { currentOnline(context.getSystemService(ConnectivityManager::class.java)) }.getOrDefault(true),
        )
    }
    LaunchedEffect(context, lifecycle) {
        val network = context.getSystemService(ConnectivityManager::class.java) ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            online = currentOnline(network)
            callbackFlow {
                val listener =
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(current: Network) {
                            trySend(currentOnline(network))
                        }

                        override fun onLost(current: Network) {
                            trySend(currentOnline(network))
                        }

                        override fun onCapabilitiesChanged(
                            current: Network,
                            capabilities: NetworkCapabilities,
                        ) {
                            trySend(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                        }
                    }
                try {
                    network.registerDefaultNetworkCallback(listener)
                } catch (_: RuntimeException) {
                    close()
                    return@callbackFlow
                }
                awaitClose { network.unregisterNetworkCallback(listener) }
            }.collect { online = it }
        }
    }
    return online
}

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

/** Each independent source has one foreground reader. Re-entering STARTED starts a fresh pass. */
internal suspend fun pollWorkspaceReads(
    startAfterMs: Long,
    intervalMs: Long,
    onUnauthorized: () -> Unit,
    read: suspend () -> Unit,
) {
    delay(startAfterMs)
    var retryMs = 3_000L
    while (currentCoroutineContext().isActive) {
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
                retryMs.also { retryMs = (retryMs * 2).coerceAtMost(intervalMs) }
            }
        delay(next)
    }
}
