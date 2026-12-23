package app.hermes.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class RouteKind { UNKNOWN, NONE, WIFI, MOBILE, VPN, OTHER }

/** Device facts only. A route (even a validated one) says nothing about a particular server. */
internal data class NetworkEnvironment(
    val kind: RouteKind = RouteKind.UNKNOWN,
    val internet: Boolean? = null,
    val validated: Boolean? = null,
    val metered: Boolean? = null,
    val captive: Boolean = false,
    val blocked: Boolean = false,
    val epoch: Long = 0,
    val revision: Int = 0,
) {
    val accessIssue: ServiceIssue?
        get() =
            when {
                kind == RouteKind.NONE -> ServiceIssue.OFFLINE
                blocked -> ServiceIssue.APP_RESTRICTED
                else -> null
            }

    // This app cannot use the route. Other apps may have access when Android restricts only us.
    val disconnected get() = accessIssue != null
    val mayHaveInternet get() = !disconnected && internet != false && !captive

    /** Loss invalidates old samples immediately. Only restoration or a replacement route wakes readers. */
    fun transition(
        next: NetworkEnvironment,
        changedRoute: Boolean,
    ): NetworkEnvironment {
        val known = kind != RouteKind.UNKNOWN
        val changed =
            changedRoute ||
                accessIssue != next.accessIssue ||
                captive != next.captive ||
                (validated != null && validated != next.validated) ||
                (internet != null && internet != next.internet)
        val restored =
            next.kind != RouteKind.UNKNOWN &&
                !next.disconnected &&
                !next.captive &&
                (
                    changedRoute ||
                        disconnected ||
                        captive ||
                        (validated == false && next.validated == true) ||
                        (internet == false && next.internet == true)
                )
        return next.copy(
            epoch = if (known && changed) epoch + 1 else epoch,
            revision = if (known && restored) revision + 1 else revision,
        )
    }
}

/**
 * One callback for the visible activities and panels. No Activity, address, SSID or history survives
 * the last collector. All binder work, including the initial offline snapshot, is off the UI thread.
 */
internal object DeviceNetwork {
    private val lock = Any()
    private val mutable = MutableStateFlow(NetworkEnvironment())
    val state: StateFlow<NetworkEnvironment> = mutable.asStateFlow()
    private var listener: Listener? = null
    private var subscribers = 0
    private var deliveredRevision = 0

    fun watch(context: Context): Flow<NetworkEnvironment> {
        val app = context.applicationContext
        return flow {
            subscribe(app)
            try {
                emitAll(state)
            } finally {
                unsubscribe()
            }
        }.flowOn(Dispatchers.IO)
    }

    /** Only the duration of already scheduled work. A reconnect never schedules another job. */
    suspend fun <T> duringWork(
        context: Context,
        block: suspend () -> T,
    ): T =
        coroutineScope {
            val watcher = launch { watch(context).collect {} }
            try {
                // A callback can be unavailable even though a local gateway still works.
                withTimeoutOrNull(750) { state.first { it.kind != RouteKind.UNKNOWN } }
                block()
            } finally {
                watcher.cancel()
            }
        }

    /** Do not duplicate reconnect signals on overlapping windows or initial callback replay. */
    suspend fun foreground(context: Context) {
        val before = state.value.revision
        watch(context).collect { route ->
            if (route.revision == before || route.disconnected) return@collect
            synchronized(lock) {
                if (route.revision == deliveredRevision || route != state.value) return@collect
                deliveredRevision = route.revision
            }
            NativeReconnectWake.fire()
            AndroidUpdates.get(context)?.foreground(reconnected = true)
        }
    }

    private fun subscribe(context: Context) {
        synchronized(lock) {
            if (++subscribers != 1) return
            try {
                val manager = context.getSystemService(ConnectivityManager::class.java)
                if (manager == null) {
                    mutable.value = state.value.copy(kind = RouteKind.OTHER)
                    return
                }
                val callback = Listener(manager)
                manager.registerDefaultNetworkCallback(callback)
                listener = callback
                // A device starting with no route receives no initial onLost callback. Read once,
                // outside the callback, while callback delivery is serialized against this snapshot.
                callback.initial(manager.activeNetwork)
            } catch (_: RuntimeException) {
                // With no system evidence leave internet/validation unknown. Authorized LAN
                // or local readers can still work, while optional public probes stay suppressed.
                if (listener == null) mutable.value = state.value.copy(kind = RouteKind.OTHER)
            }
        }
    }

    private fun unsubscribe() {
        synchronized(lock) {
            if (--subscribers != 0) return
            val old = listener
            listener = null
            val route = state.value
            mutable.value = NetworkEnvironment(epoch = route.epoch + 1, revision = route.revision)
            if (old != null) {
                try {
                    old.manager.unregisterNetworkCallback(old)
                } catch (_: RuntimeException) {
                    // Detached callbacks are ignored even if the system already dropped this registration.
                }
            }
        }
    }

    private class Listener(
        val manager: ConnectivityManager,
    ) : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var pending: NetworkEnvironment? = null
        private var wake = false

        fun initial(network: Network?) {
            // Android 14+ delivers capabilities and then per-app blocking after onAvailable.
            // Publishing a usable route between these events would wake readers while restricted.
            if (network == null) mutable.value = state.value.transition(NetworkEnvironment(RouteKind.NONE), false)
        }

        override fun onAvailable(network: Network) {
            synchronized(lock) {
                if (listener !== this || network == current) return
                current = network
                pending = NetworkEnvironment(RouteKind.OTHER)
                val previous = state.value
                wake = wake || previous.kind != RouteKind.UNKNOWN
                mutable.value = previous.transition(NetworkEnvironment(), changedRoute = true)
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            caps: NetworkCapabilities,
        ) {
            synchronized(lock) {
                if (listener !== this || network != current) return
                if (pending != null) {
                    pending = environment(caps)
                } else {
                    mutable.value = state.value.transition(environment(caps).copy(blocked = state.value.blocked), false)
                }
            }
        }

        override fun onBlockedStatusChanged(
            network: Network,
            blocked: Boolean,
        ) {
            synchronized(lock) {
                if (listener !== this || network != current) return
                val route = pending
                if (route != null) {
                    val previous = state.value
                    mutable.value =
                        route.copy(
                            blocked = blocked,
                            epoch = previous.epoch,
                            revision = if (wake && !blocked && !route.captive) previous.revision + 1 else previous.revision,
                        )
                    pending = null
                    wake = false
                } else {
                    mutable.value = state.value.transition(state.value.copy(blocked = blocked), false)
                }
            }
        }

        override fun onLost(network: Network) {
            synchronized(lock) {
                if (listener !== this || network != current) return
                current = null
                pending = null
                wake = false
                mutable.value = state.value.transition(NetworkEnvironment(RouteKind.NONE), true)
            }
        }

        private fun environment(caps: NetworkCapabilities): NetworkEnvironment {
            val kind =
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> RouteKind.VPN
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> RouteKind.WIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> RouteKind.MOBILE
                    else -> RouteKind.OTHER
                }
            return NetworkEnvironment(
                kind = kind,
                internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
            )
        }
    }
}

@Composable
internal fun rememberDeviceNetwork(
    context: Context = LocalContext.current,
    lifecycle: Lifecycle = LocalLifecycleOwner.current.lifecycle,
): NetworkEnvironment {
    val route by DeviceNetwork.state.collectAsStateWithLifecycle(lifecycle = lifecycle)
    LaunchedEffect(context, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            DeviceNetwork.watch(context).collect {}
        }
    }
    return route
}
