package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** This is the upstream publisher's listing. An intent dispatch never counts as a network result. */
internal object OfficialHermesPlay {
    const val PACKAGE_ID = "ai.nousresearch.hermes.mobile"
    const val URL = "https://play.google.com/store/apps/details?id=$PACKAGE_ID"
    const val TITLE = "Hermes Agent"
    const val DEVELOPER = "Nous Research Inc."
    val target = ServiceTarget.phone(ServiceId.LINK_PLAY_GOOGLE_COM, ServiceAction.OPEN)

    private val client by lazy {
        OkHttpClient
            .Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    internal fun request(): Request =
        Request
            .Builder()
            .url(URL)
            .head()
            .header("User-Agent", "Mozilla/5.0")
            .header("Accept", "text/html")
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
            .build()

    internal fun allowed(
        route: NetworkEnvironment,
        manual: Boolean,
    ): Boolean = !route.disconnected && (manual || (route.mayHaveInternet && route.validated == true))

    suspend fun check(
        services: ServiceAvailability,
        manual: Boolean = false,
    ): ServiceState {
        if (allowed(services.network, manual) && services.shouldCheck(target, manual)) {
            services.checks.officialPlay(manual)
        }
        return services.state(target)
    }

    internal suspend fun head(observation: ServiceObservation) =
        suspendCancellableCoroutine<Unit> { continuation ->
            val call = client.newCall(request())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (!continuation.isActive) return
                        val issue = transportIssue(e)
                        if (issue != null) observation.failure(issue) else observation.unknown()
                        continuation.resume(Unit)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        response.use {
                            if (!continuation.isActive) return
                            record(it, observation)
                        }
                        continuation.resume(Unit)
                    }
                },
            )
        }

    internal fun record(
        response: Response,
        observation: ServiceObservation,
    ) {
        when {
            confirmed(response) -> observation.success()
            // The web server may support ordinary browser navigation but not HEAD.
            response.code == 405 || response.code == 501 -> observation.unknown()
            response.code in 400..599 -> observation.httpFailure(response)
            else -> observation.unknown()
        }
    }

    /** HEAD proves only that the official web endpoint responded, not installation or store eligibility. */
    internal fun confirmed(response: Response): Boolean {
        if (response.code != 200 ||
            response.request.url.toString() != URL ||
            response.handshake == null ||
            response.priorResponse != null ||
            response.header("Location") != null ||
            response.header("Content-Type")?.substringBefore(';')?.trim() != "text/html" ||
            response.header("X-Content-Type-Options") != "nosniff"
        ) {
            return false
        }
        return response.headers("Content-Security-Policy").any { header ->
            header.split(';').any { it.trim() == "report-uri /_/PlayStoreUi/cspreport" }
        }
    }
}

/** Both checks belong to the visible reader. Taps are never replayed when a page returns. */
internal class OfficialPlayReads(
    private val check: suspend (manual: Boolean) -> Unit,
) {
    private val retries = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    var checking by mutableStateOf(false)
        private set

    fun retry() {
        if (checking || retries.subscriptionCount.value == 0) return
        checking = true
        if (!retries.tryEmit(Unit)) checking = false
    }

    suspend fun observe(): Unit =
        coroutineScope {
            launch { check(false) }
            try {
                retries.collect {
                    try {
                        check(true)
                    } finally {
                        checking = false
                    }
                }
            } finally {
                checking = false
            }
        }
}

@Composable
internal fun rememberOfficialPlayState(
    services: ServiceAvailability,
    visible: Boolean,
    reads: OfficialPlayReads,
): ServiceState {
    if (!visible) return services.state(OfficialHermesPlay.target)
    rememberDeviceNetwork()
    val route = services.network
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(reads, lifecycle, route.epoch, route.validated, route.blocked) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { reads.observe() }
    }
    return rememberServiceState(services, OfficialHermesPlay.target)
}
