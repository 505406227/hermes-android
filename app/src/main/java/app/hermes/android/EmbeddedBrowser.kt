package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.NavigationDelegate.LoadRequest
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import java.util.UUID

internal const val BROWSER_NOTICES = "about:license"

/** One process-wide runtime. Sessions are owned by visible documents, never by the activity. */
private object BrowserRuntime {
    private var runtime: GeckoRuntime? = null

    fun get(context: Context): GeckoRuntime =
        runtime ?: GeckoRuntime
            .create(
                context.applicationContext,
                GeckoRuntimeSettings
                    .Builder()
                    .forceUserScalableEnabled(true)
                    .remoteDebuggingEnabled(false)
                    .debugLogging(false)
                    .consoleOutput(false)
                    .loginAutofillEnabled(false)
                    .aboutConfigEnabled(false)
                    .build(),
            ).also { runtime = it }
}

/** An offline document and an ordinary web page never share a session, history or cookies. */
internal class BrowserTab(
    private val document: String?,
    scripts: Boolean,
    initialAddress: String,
    private val openLink: (String) -> Unit,
) : GeckoSession.NavigationDelegate,
    GeckoSession.ProgressDelegate,
    GeckoSession.ContentDelegate {
    private val offline = document != null
    private val session =
        GeckoSession(
            GeckoSessionSettings
                .Builder()
                .usePrivateMode(!offline || !scripts)
                .contextId(if (offline && scripts) document else UUID.randomUUID().toString())
                .useTrackingProtection(true)
                .suspendMediaWhenInactive(true)
                // A static page's nonce permits only the bundled layout observer.
                .allowJavascript(true)
                .build(),
        )
    private var view: GeckoView? = null
    private var disposed = false
    private val opened = CompletableDeferred<Context>()
    private var page: String? = null
    var dimensions by mutableStateOf<PreviewDimensions?>(null)
        private set
    var address by mutableStateOf(initialAddress)
        private set
    var progress by mutableIntStateOf(0)
        private set
    var painted by mutableStateOf(false)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var canGoForward by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    fun attach(target: GeckoView) {
        if (disposed || view === target) return
        view?.releaseSession()
        view = target
        val opening = !session.isOpen
        if (opening) {
            session.navigationDelegate = this
            session.progressDelegate = this
            session.contentDelegate = this
            session.open(BrowserRuntime.get(target.context))
        }
        target.setSession(session)
        if (opening) {
            // A Dialog creates its AndroidView after its parent composition has already run.
            if (!offline && address.isNotEmpty()) go(address)
            opened.complete(target.context.applicationContext)
        }
    }

    fun detach(target: GeckoView) {
        if (view !== target) return
        target.releaseSession()
        view = null
    }

    fun close() {
        disposed = true
        opened.cancel()
        page = null
        view?.let(::detach)
        if (session.isOpen) session.close()
    }

    fun go(url: String) {
        if (offline || disposed || !session.isOpen) return
        val safe = if (address == BROWSER_NOTICES && url == BROWSER_NOTICES) url else browserUrl(url) ?: return
        address = safe
        failed = false
        session.loadUri(safe)
    }

    fun reload() {
        if (!offline && session.isOpen) {
            if (failed) go(address) else session.reload()
        }
    }

    fun back() {
        if (canGoBack && session.isOpen) session.goBack()
    }

    fun forward() {
        if (canGoForward && session.isOpen) session.goForward()
    }

    suspend fun render(
        format: WebFormat,
        code: String,
        scripts: Boolean,
    ) {
        check(offline)
        try {
            val context = opened.await()
            val bytes =
                withContext(Dispatchers.Default) {
                    offlinePreviewHtml(format, code, scripts, UUID.randomUUID().toString()).toByteArray()
                }
            PreviewOrigin.deliver(context, bytes) { address ->
                if (disposed || !session.isOpen) throw CancellationException("Closed")
                page = address
                session.load(GeckoSession.Loader().uri(address).flags(GeckoSession.LOAD_FLAGS_REPLACE_HISTORY))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!disposed) failed = true
        }
    }

    suspend fun frame(): Bitmap? {
        val target = view ?: return null
        if (!offline || disposed || !painted || !target.isAttachedToWindow) return null
        val frame = CompletableDeferred<Bitmap?>()
        return try {
            target.capturePixels().accept({ frame.complete(it) }, { frame.complete(null) })
            withTimeoutOrNull(900) { frame.await() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    override fun onTitleChange(session: GeckoSession, title: String?) {
        if (!offline || disposed) return
        PreviewDimensions.parse(title)?.let { dimensions = it }
    }

    override fun onLoadRequest(
        session: GeckoSession,
        request: LoadRequest,
    ) = when {
        disposed -> GeckoResult.deny()
        offline && request.isDirectNavigation && request.uri == page -> GeckoResult.allow()
        offline -> {
            if (request.hasUserGesture) browserUrl(request.uri)?.let(openLink)
            GeckoResult.deny()
        }
        request.isDirectNavigation && address == BROWSER_NOTICES && request.uri == BROWSER_NOTICES -> GeckoResult.allow()
        browserUrl(request.uri) == null -> GeckoResult.deny()
        request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW -> {
            if (request.hasUserGesture) view?.post { go(request.uri) }
            GeckoResult.deny()
        }
        else -> GeckoResult.allow()
    }

    override fun onSubframeLoadRequest(
        session: GeckoSession,
        request: LoadRequest,
    ) = if (!offline && !disposed && (request.uri == "about:blank" || browserUrl(request.uri) != null)) {
        GeckoResult.allow()
    } else {
        GeckoResult.deny()
    }

    override fun onLocationChange(
        session: GeckoSession,
        url: String?,
        perms: List<GeckoSession.PermissionDelegate.ContentPermission>,
        hasUserGesture: Boolean,
    ) {
        if (!offline && url != null) browserUrl(url)?.let { address = it }
    }

    override fun onCanGoBack(
        session: GeckoSession,
        canGoBack: Boolean,
    ) {
        this.canGoBack = canGoBack
    }

    override fun onCanGoForward(
        session: GeckoSession,
        canGoForward: Boolean,
    ) {
        this.canGoForward = canGoForward
    }

    override fun onPageStart(
        session: GeckoSession,
        url: String,
    ) {
        if (!offline) {
            progress = 1
            failed = false
        }
    }

    override fun onProgressChange(
        session: GeckoSession,
        progress: Int,
    ) {
        if (!offline) this.progress = progress
    }

    override fun onPageStop(
        session: GeckoSession,
        success: Boolean,
    ) {
        if (!success && offline && !painted) failed = true
        if (success && !painted) {
            // A canvas or a CSS background can be the whole page. Gecko does not always
            // send a contentful-paint event for these, even after layout and load finish.
            if (offline) {
                // Size reports exist only for HTML. For SVG and embedded images wait for
                // the real content paint, so a cold GPU cannot become a white cover.
                view?.postDelayed({
                    if (!disposed && session.isOpen && !failed && dimensions != null) painted = true
                }, 650L)
            } else {
                painted = true
            }
        }
        progress = 100
    }

    override fun onFirstContentfulPaint(session: GeckoSession) {
        painted = true
    }

    override fun onLoadError(
        session: GeckoSession,
        uri: String?,
        error: WebRequestError,
    ): GeckoResult<String>? {
        if (!disposed) failed = true
        return null
    }

    fun captureFailed() {
        if (!disposed) {
            failed = true
            close()
        }
    }

    override fun onCrash(session: GeckoSession) {
        failed = true
    }

    override fun onKill(session: GeckoSession) {
        failed = true
    }
}

@Composable
internal fun rememberBrowserTab(
    address: String = "",
    document: String? = null,
    scripts: Boolean = false,
    openLink: (String) -> Unit = {},
): BrowserTab {
    val open by rememberUpdatedState(openLink)
    val tab = remember(document, scripts, address) { BrowserTab(document, scripts, address) { open(it) } }
    DisposableEffect(tab) { onDispose { tab.close() } }
    return tab
}

@Composable
internal fun BrowserSurface(
    tab: BrowserTab,
    modifier: Modifier = Modifier,
) {
    androidx.compose.runtime.key(tab) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                GeckoView(context).apply {
                    isSaveEnabled = false
                    isSaveFromParentEnabled = false
                    setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                    coverUntilFirstPaint(Color.WHITE)
                    tab.attach(this)
                }
            },
            onRelease = tab::detach,
        )
    }
}
