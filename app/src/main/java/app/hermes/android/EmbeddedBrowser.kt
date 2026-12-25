package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.NavigationDelegate.LoadRequest
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.PermissionDelegate.ContentPermission
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import java.util.UUID

internal const val BROWSER_NOTICES = "about:license"

/** One process-wide runtime. Sessions are owned by visible documents or preview tabs, never by the activity. */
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

internal data class PendingSitePermissionPrompt(
    val request: SitePermissionRequest,
    val resolve: (SitePermissionDecision) -> Unit,
)

/**
 * Native GeckoView tab session supporting:
 * - Isolated offline HTML/SVG/image message documents
 * - Local multi-file HTML/CSS/JS/asset projects via [LocalProjectMount]
 * - Ordinary remote HTTPS/HTTP browsing with back/forward/reload
 * - Per-site permission delegation ([SitePermissionPolicy])
 * - Live scroll tracking and scroll-preserving reload after Agent updates
 * - Bidirectional Comment Mode JS/WebExtension bridge ([WebCommentSessionBridge])
 * - Temporary hide ([detach] without closing session) vs true close ([close])
 */
internal class BrowserTab(
    private val document: String?,
    scripts: Boolean,
    initialAddress: String,
    private val openLink: (String) -> Unit,
    val provenance: WebPreviewProvenance? = null,
    private val sitePermissions: SitePermissionPolicy? = null,
    val privateMode: Boolean = (document != null && !scripts),
    private val onScrollChangedCallback: ((Int, Int) -> Unit)? = null,
    private val onNavigationStateChanged: (
        (
            address: String,
            title: String,
            canGoBack: Boolean,
            canGoForward: Boolean,
            progress: Int,
            failed: Boolean,
        ) -> Unit
    )? = null,
    private val onCommentEventCallback: ((WebCommentBridgeEvent) -> Unit)? = null,
) : GeckoSession.NavigationDelegate,
    GeckoSession.ProgressDelegate,
    GeckoSession.ContentDelegate,
    GeckoSession.ScrollDelegate,
    GeckoSession.PermissionDelegate {
    private val offline = document != null
    val isOfflineDocument: Boolean get() = offline
    private val session =
        GeckoSession(
            GeckoSessionSettings
                .Builder()
                .usePrivateMode(privateMode)
                .contextId(
                    when {
                        offline && scripts -> document
                        provenance != null -> phoneTextDigest("tab:${provenance.profileScopeKey}")
                        else -> UUID.randomUUID().toString()
                    },
                ).useTrackingProtection(true)
                .suspendMediaWhenInactive(true)
                // A static page's nonce permits only the bundled layout observer.
                .allowJavascript(true)
                .build(),
        )
    private var view: GeckoView? = null
    private var runtimeRef: GeckoRuntime? = null
    private var disposed = false
    private val opened = CompletableDeferred<Context>()
    private var page by mutableStateOf<String?>(null)
    private var localProjectMount: LocalProjectMount? = null
    private var pendingScrollRestore: Pair<Int, Int>? = null
    private var commentBridge: WebCommentSessionBridge? = null
    private var commentEventListener: ((WebCommentBridgeEvent) -> Unit)? = onCommentEventCallback

    var dimensions by mutableStateOf<PreviewDimensions?>(null)
        private set
    var address by mutableStateOf(initialAddress)
        private set
    var pageTitle by mutableStateOf("")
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
    var scrollX by mutableIntStateOf(0)
        private set
    var scrollY by mutableIntStateOf(0)
        private set
    var viewport by mutableStateOf(WebCommentViewport(0f, 0f))
        private set
    var pendingPermissionPrompt by mutableStateOf<PendingSitePermissionPrompt?>(null)
        private set

    val hasContent: Boolean
        get() = address.isNotEmpty() || (offline && page != null)

    private fun notifyNavigationChanged() {
        onNavigationStateChanged?.invoke(address, pageTitle, canGoBack, canGoForward, progress, failed)
    }

    fun setCommentEventListener(listener: ((WebCommentBridgeEvent) -> Unit)?) {
        commentEventListener = listener
    }

    fun attach(target: GeckoView) {
        if (disposed || view === target) return
        view?.releaseSession()
        view = target
        val opening = !session.isOpen
        if (opening) {
            session.navigationDelegate = this
            session.progressDelegate = this
            session.contentDelegate = this
            session.scrollDelegate = this
            session.permissionDelegate = this
            val runtime = BrowserRuntime.get(target.context)
            runtimeRef = runtime
            session.open(runtime)
            if (commentBridge != null) {
                commentBridge?.attachToSession(runtime, session)
            }
        } else {
            session.setActive(true)
        }
        target.setSession(session)
        if (opening) {
            // A Dialog creates its AndroidView after its parent composition has already run.
            val mount = localProjectMount
            if (mount != null) {
                loadLocalProjectUrl(mount)
            } else if (!offline && address.isNotEmpty()) {
                go(address)
            }
            opened.complete(target.context.applicationContext)
        }
    }

    /**
     * Temporary hide: detaches the view surface and suspends active rendering while
     * preserving the live [GeckoSession], history, scroll offset, and Comment Mode bridge.
     */
    fun detach(target: GeckoView) {
        if (view !== target) return
        if (session.isOpen) {
            session.setActive(false)
        }
        target.releaseSession()
        view = null
    }

    /**
     * True close: tears down the Comment Mode bridge, denies any pending site permission
     * prompt, and permanently closes the underlying [GeckoSession].
     */
    fun close() {
        disposed = true
        opened.cancel()
        page = null
        localProjectMount = null
        pendingScrollRestore = null
        pendingPermissionPrompt?.resolve?.invoke(SitePermissionDecision.DENY_SITE)
        pendingPermissionPrompt = null
        commentBridge?.detach()
        commentBridge = null
        view?.let { target ->
            target.releaseSession()
            view = null
        }
        if (session.isOpen) session.close()
    }

    fun go(url: String) {
        if (offline || disposed || !session.isOpen) return
        val mount = localProjectMount
        if (mount != null && mount.ownsUrl(url)) {
            address = url
            failed = false
            notifyNavigationChanged()
            session.loadUri(url)
            return
        }
        val safe = if (address == BROWSER_NOTICES && url == BROWSER_NOTICES) url else browserUrl(url) ?: return
        localProjectMount = null
        address = safe
        failed = false
        notifyNavigationChanged()
        session.loadUri(safe)
    }

    fun loadLocalProject(mount: LocalProjectMount) {
        if (disposed) return
        localProjectMount = mount
        page = mount.entryUrl
        address = mount.entryUrl
        failed = false
        notifyNavigationChanged()
        if (session.isOpen) {
            loadLocalProjectUrl(mount)
        }
    }

    private fun loadLocalProjectUrl(mount: LocalProjectMount) {
        session.load(
            GeckoSession
                .Loader()
                .uri(mount.entryUrl)
                .flags(GeckoSession.LOAD_FLAGS_BYPASS_CACHE),
        )
    }

    fun reload() {
        if (disposed || !session.isOpen) return
        val mount = localProjectMount
        if (mount != null) {
            failed = false
            session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
        } else if (!offline) {
            if (failed) go(address) else session.reload()
        }
    }

    /**
     * Reloads the current page (bypassing cache so Agent edits take effect immediately)
     * and restores the previous `(scrollX, scrollY)` once the updated document paints.
     */
    fun reloadPreservingScroll(
        targetScrollX: Int = scrollX,
        targetScrollY: Int = scrollY,
    ) {
        if (disposed || !session.isOpen) return
        pendingScrollRestore = targetScrollX.coerceAtLeast(0) to targetScrollY.coerceAtLeast(0)
        failed = false
        ensureCommentBridge()
        if (localProjectMount != null) {
            session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
        } else if (!offline) {
            if (failed) go(address) else session.reload(GeckoSession.LOAD_FLAGS_BYPASS_CACHE)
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
        preserveScroll: Pair<Int, Int>? = null,
    ) {
        check(offline)
        try {
            failed = false
            if (preserveScroll != null) {
                pendingScrollRestore = preserveScroll
            }
            val context = opened.await()
            val bytes =
                withContext(Dispatchers.Default) {
                    offlinePreviewHtml(format, code, scripts, UUID.randomUUID().toString()).toByteArray()
                }
            PreviewOrigin.deliver(context, bytes) { url ->
                if (disposed || !session.isOpen) throw CancellationException("Closed")
                page = url
                session.load(GeckoSession.Loader().uri(url).flags(GeckoSession.LOAD_FLAGS_REPLACE_HISTORY))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!disposed) failed = true
        }
    }

    /** Used by [DocumentPreview] to capture static covers for offline message documents. */
    suspend fun frame(): Bitmap? {
        if (!offline) return null
        return captureViewportFrame()
    }

    /** Captures the current GeckoView compositor surface for Comment Mode element crops. */
    suspend fun captureViewportFrame(): Bitmap? {
        val target = view ?: return null
        if (disposed || !painted || !target.isAttachedToWindow) return null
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

    // ---- Comment Mode Bridge Controls ----

    fun ensureCommentBridge(): WebCommentSessionBridge {
        commentBridge?.let { existing ->
            val rt = runtimeRef
            if (rt != null && session.isOpen) {
                existing.attachToSession(rt, session)
            }
            return existing
        }
        val bridge =
            WebCommentSessionBridge { event ->
                when (event) {
                    is WebCommentBridgeEvent.Ready -> {
                        viewport = event.viewport
                        if (event.pageTitle.isNotBlank() && !event.pageTitle.startsWith("hermes-size:")) {
                            pageTitle = event.pageTitle
                        }
                        applyPendingScrollRestore()
                    }
                    is WebCommentBridgeEvent.ModeAck -> viewport = event.viewport
                    is WebCommentBridgeEvent.PickElement -> viewport = event.viewport
                    is WebCommentBridgeEvent.PickArea -> viewport = event.viewport
                    is WebCommentBridgeEvent.PickMiss -> viewport = event.viewport
                    is WebCommentBridgeEvent.Reposition -> viewport = event.viewport
                    is WebCommentBridgeEvent.ScrollChanged -> {
                        viewport = event.viewport
                        scrollX =
                            event.viewport.scrollX
                                .toInt()
                                .coerceAtLeast(0)
                        scrollY =
                            event.viewport.scrollY
                                .toInt()
                                .coerceAtLeast(0)
                        onScrollChangedCallback?.invoke(scrollX, scrollY)
                    }
                    is WebCommentBridgeEvent.CaptureReady -> viewport = event.viewport
                }
                commentEventListener?.invoke(event)
            }
        commentBridge = bridge
        val rt = runtimeRef
        if (rt != null && session.isOpen) {
            bridge.attachToSession(rt, session)
        }
        return bridge
    }

    fun setCommentModeEnabled(
        enabled: Boolean,
        tool: WebCommentSelectionTool = WebCommentSelectionTool.ELEMENT_TAP,
    ) {
        val bridge = ensureCommentBridge()
        bridge.setCommentMode(enabled)
        if (enabled) {
            bridge.setTool(tool)
            bridge.queryScroll()
        }
    }

    fun setCommentTool(tool: WebCommentSelectionTool) {
        commentBridge?.setTool(tool)
    }

    fun inspectPoint(
        cssX: Float,
        cssY: Float,
    ) {
        ensureCommentBridge().inspectPoint(cssX, cssY)
    }

    fun inspectRect(rect: WebCommentRect) {
        ensureCommentBridge().inspectRect(rect)
    }

    fun selectParentElement() {
        ensureCommentBridge().selectParent()
    }

    fun syncCommentPins(pins: List<WebCommentPin>) {
        commentBridge?.syncPins(pins)
    }

    fun showCommentDraft(
        rect: WebCommentRect,
        number: Int,
    ) {
        commentBridge?.showDraft(rect, number)
    }

    fun hideCommentDraft() {
        commentBridge?.hideDraft()
    }

    suspend fun captureElementCrop(
        rect: WebCommentRect,
        pinNumber: Int,
    ): WebCommentCropMetadata {
        val bridge = ensureCommentBridge()
        val effectiveVp =
            if (viewport.width > 1f && viewport.height > 1f) {
                viewport
            } else {
                val target = view
                WebCommentViewport(
                    width = (target?.width ?: 0).toFloat(),
                    height = (target?.height ?: 0).toFloat(),
                    scrollX = scrollX.toFloat(),
                    scrollY = scrollY.toFloat(),
                )
            }
        return bridge.captureElementCrop(
            geckoView = view,
            rect = rect,
            pinNumber = pinNumber,
            fallbackViewport = effectiveVp,
        )
    }

    fun currentPageContext(): WebPageContext {
        val target = view
        val effectiveVp =
            if (viewport.width > 1f && viewport.height > 1f) {
                viewport.copy(scrollX = scrollX.toFloat(), scrollY = scrollY.toFloat())
            } else {
                WebCommentViewport(
                    width = (target?.width ?: 0).toFloat(),
                    height = (target?.height ?: 0).toFloat(),
                    scrollX = scrollX.toFloat(),
                    scrollY = scrollY.toFloat(),
                )
            }
        val cleanUrl = WebCommentRedactor.redactUrl(if (localProjectMount != null) address else address)
        return WebPageContext(
            url = cleanUrl,
            title = pageTitle,
            viewport = effectiveVp,
            origin = sitePermissions?.normalizeOrigin(address).orEmpty(),
            isLocalProject = localProjectMount != null || offline,
            provenance = provenance,
        )
    }

    private fun applyPendingScrollRestore() {
        val target = pendingScrollRestore ?: return
        pendingScrollRestore = null
        commentBridge?.restoreScroll(target.first, target.second)
    }

    // ---- GeckoSession Delegates ----

    override fun onTitleChange(
        session: GeckoSession,
        title: String?,
    ) {
        if (disposed) return
        if (offline) {
            val parsed = PreviewDimensions.parse(title)
            if (parsed != null) {
                dimensions = parsed
                return
            }
        }
        val clean = title?.trim().orEmpty()
        if (clean.isNotEmpty() && !clean.startsWith("hermes-size:")) {
            pageTitle = clean
            notifyNavigationChanged()
        }
    }

    override fun onScrollChanged(
        session: GeckoSession,
        scrollX: Int,
        scrollY: Int,
    ) {
        if (disposed) return
        this.scrollX = scrollX.coerceAtLeast(0)
        this.scrollY = scrollY.coerceAtLeast(0)
        onScrollChangedCallback?.invoke(this.scrollX, this.scrollY)
    }

    override fun onContentPermissionRequest(
        session: GeckoSession,
        perm: ContentPermission,
    ): GeckoResult<Int> {
        if (disposed) return GeckoResult.fromValue(ContentPermission.VALUE_DENY)
        val kind =
            mapGeckoContentPermission(perm.permission)
                ?: return GeckoResult.fromValue(ContentPermission.VALUE_DENY)
        val policy = sitePermissions
        val accountKey = provenance?.accountKey ?: "default"
        val rawUri = perm.uri ?: address
        val origin =
            policy?.normalizeOrigin(rawUri)
                ?: return GeckoResult.fromValue(ContentPermission.VALUE_DENY)
        val stored = policy.decisionFor(accountKey, rawUri, kind, isPrivateTab = privateMode)
        return when (stored) {
            SitePermissionDecision.ALLOW_SITE -> GeckoResult.fromValue(ContentPermission.VALUE_ALLOW)
            SitePermissionDecision.DENY_SITE -> GeckoResult.fromValue(ContentPermission.VALUE_DENY)
            SitePermissionDecision.ALLOW_ONCE -> GeckoResult.fromValue(ContentPermission.VALUE_ALLOW)
            SitePermissionDecision.PROMPT -> {
                val result = GeckoResult<Int>()
                val request =
                    SitePermissionRequest(
                        requestId = UUID.randomUUID().toString(),
                        origin = origin,
                        accountKey = accountKey,
                        kind = kind,
                        isPrivateTab = privateMode,
                    )
                pendingPermissionPrompt?.resolve?.invoke(SitePermissionDecision.DENY_SITE)
                pendingPermissionPrompt =
                    PendingSitePermissionPrompt(request = request) { choice ->
                        if (pendingPermissionPrompt?.request?.requestId == request.requestId) {
                            pendingPermissionPrompt = null
                        }
                        policy.recordDecision(accountKey, rawUri, kind, choice, isPrivateTab = privateMode)
                        val geckoVal =
                            when (choice) {
                                SitePermissionDecision.ALLOW_ONCE,
                                SitePermissionDecision.ALLOW_SITE,
                                -> ContentPermission.VALUE_ALLOW
                                SitePermissionDecision.DENY_SITE,
                                SitePermissionDecision.PROMPT,
                                -> ContentPermission.VALUE_DENY
                            }
                        result.complete(geckoVal)
                    }
                result
            }
        }
    }

    override fun onMediaPermissionRequest(
        session: GeckoSession,
        uri: String,
        video: Array<PermissionDelegate.MediaSource>?,
        audio: Array<PermissionDelegate.MediaSource>?,
        callback: PermissionDelegate.MediaCallback,
    ) {
        if (disposed) {
            callback.reject()
            return
        }
        val policy = sitePermissions
        val accountKey = provenance?.accountKey ?: "default"
        val origin = policy?.normalizeOrigin(uri)
        if (policy == null || origin == null) {
            callback.reject()
            return
        }
        val kind = if (!video.isNullOrEmpty()) SitePermissionKind.CAMERA else SitePermissionKind.MICROPHONE
        val chosenVideo = video?.firstOrNull()
        val chosenAudio = audio?.firstOrNull()
        val existing = policy.decisionFor(accountKey, uri, kind, isPrivateTab = privateMode)
        when (existing) {
            SitePermissionDecision.ALLOW_SITE -> callback.grant(chosenVideo, chosenAudio)
            SitePermissionDecision.DENY_SITE -> callback.reject()
            else -> {
                val request =
                    SitePermissionRequest(
                        requestId = UUID.randomUUID().toString(),
                        origin = origin,
                        accountKey = accountKey,
                        kind = kind,
                        isPrivateTab = privateMode,
                    )
                pendingPermissionPrompt?.resolve?.invoke(SitePermissionDecision.DENY_SITE)
                pendingPermissionPrompt =
                    PendingSitePermissionPrompt(request = request) { choice ->
                        if (pendingPermissionPrompt?.request?.requestId == request.requestId) {
                            pendingPermissionPrompt = null
                        }
                        policy.recordDecision(accountKey, uri, kind, choice, isPrivateTab = privateMode)
                        if (choice == SitePermissionDecision.ALLOW_ONCE || choice == SitePermissionDecision.ALLOW_SITE) {
                            callback.grant(chosenVideo, chosenAudio)
                        } else {
                            callback.reject()
                        }
                    }
            }
        }
    }

    override fun onAndroidPermissionsRequest(
        session: GeckoSession,
        permissions: Array<out String>?,
        callback: PermissionDelegate.Callback,
    ) {
        // Never silently grant or bypass OS runtime permissions.
        callback.reject()
    }

    override fun onLoadRequest(
        session: GeckoSession,
        request: LoadRequest,
    ): GeckoResult<AllowOrDeny> {
        val mount = localProjectMount
        return when {
            disposed -> GeckoResult.deny()
            mount != null && mount.ownsUrl(request.uri) -> GeckoResult.allow()
            mount != null -> {
                if (request.hasUserGesture) browserUrl(request.uri)?.let(openLink)
                GeckoResult.deny()
            }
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
    }

    override fun onSubframeLoadRequest(
        session: GeckoSession,
        request: LoadRequest,
    ): GeckoResult<AllowOrDeny> {
        val mount = localProjectMount
        return if (mount != null && !disposed && (request.uri == "about:blank" || mount.ownsUrl(request.uri))) {
            GeckoResult.allow()
        } else if (!offline && !disposed && (request.uri == "about:blank" || browserUrl(request.uri) != null)) {
            GeckoResult.allow()
        } else {
            GeckoResult.deny()
        }
    }

    override fun onLocationChange(
        session: GeckoSession,
        url: String?,
        perms: List<ContentPermission>,
        hasUserGesture: Boolean,
    ) {
        if (url == null) return
        val mount = localProjectMount
        if (mount != null && mount.ownsUrl(url)) {
            address = url
            notifyNavigationChanged()
        } else if (!offline) {
            browserUrl(url)?.let {
                address = it
                notifyNavigationChanged()
            }
        }
    }

    override fun onCanGoBack(
        session: GeckoSession,
        canGoBack: Boolean,
    ) {
        this.canGoBack = canGoBack
        notifyNavigationChanged()
    }

    override fun onCanGoForward(
        session: GeckoSession,
        canGoForward: Boolean,
    ) {
        this.canGoForward = canGoForward
        notifyNavigationChanged()
    }

    override fun onPageStart(
        session: GeckoSession,
        url: String,
    ) {
        if (!offline) {
            progress = 1
            failed = false
            notifyNavigationChanged()
        }
    }

    override fun onProgressChange(
        session: GeckoSession,
        progress: Int,
    ) {
        if (!offline) {
            this.progress = progress
            notifyNavigationChanged()
        }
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
        if (success) {
            applyPendingScrollRestore()
        }
        progress = 100
        notifyNavigationChanged()
    }

    override fun onFirstContentfulPaint(session: GeckoSession) {
        painted = true
        applyPendingScrollRestore()
    }

    override fun onLoadError(
        session: GeckoSession,
        uri: String?,
        error: WebRequestError,
    ): GeckoResult<String>? {
        if (!disposed) {
            failed = true
            notifyNavigationChanged()
        }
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

    private fun mapGeckoContentPermission(permission: Int): SitePermissionKind? =
        when (permission) {
            PermissionDelegate.PERMISSION_GEOLOCATION -> SitePermissionKind.GEOLOCATION
            PermissionDelegate.PERMISSION_DESKTOP_NOTIFICATION -> SitePermissionKind.NOTIFICATIONS
            PermissionDelegate.PERMISSION_PERSISTENT_STORAGE -> SitePermissionKind.PERSISTENT_STORAGE
            PermissionDelegate.PERMISSION_AUTOPLAY_AUDIBLE -> SitePermissionKind.AUTOPLAY_AUDIBLE
            PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> SitePermissionKind.AUTOPLAY_INAUDIBLE
            PermissionDelegate.PERMISSION_MEDIA_KEY_SYSTEM_ACCESS -> SitePermissionKind.MEDIA_KEY_SYSTEM
            PermissionDelegate.PERMISSION_STORAGE_ACCESS -> SitePermissionKind.STORAGE_ACCESS
            PermissionDelegate.PERMISSION_LOCAL_NETWORK_ACCESS -> SitePermissionKind.LOCAL_NETWORK
            else -> null
        }
}

@Composable
internal fun rememberBrowserTab(
    address: String = "",
    document: String? = null,
    scripts: Boolean = false,
    provenance: WebPreviewProvenance? = null,
    sitePermissions: SitePermissionPolicy? = null,
    privateMode: Boolean = (document != null && !scripts),
    openLink: (String) -> Unit = {},
): BrowserTab {
    val open by rememberUpdatedState(openLink)
    val tab =
        remember(document, scripts, address, provenance, privateMode) {
            BrowserTab(
                document = document,
                scripts = scripts,
                initialAddress = address,
                openLink = { open(it) },
                provenance = provenance,
                sitePermissions = sitePermissions,
                privateMode = privateMode,
            )
        }
    DisposableEffect(tab) { onDispose { tab.close() } }
    return tab
}

@Composable
internal fun BrowserSurface(
    tab: BrowserTab,
    modifier: Modifier = Modifier,
) {
    val surfaceArgb = MaterialTheme.colorScheme.surface.toArgb()
    androidx.compose.runtime.key(tab) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                GeckoView(context).apply {
                    isSaveEnabled = false
                    isSaveFromParentEnabled = false
                    setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW)
                    coverUntilFirstPaint(surfaceArgb)
                    tab.attach(this)
                }
            },
            onRelease = tab::detach,
        )
    }
}
