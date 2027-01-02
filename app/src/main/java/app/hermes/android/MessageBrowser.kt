package app.hermes.android

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.util.UUID

private val webShape = RoundedCornerShape(20.dp)
private val svgViewport = Regex("""(?i)\bviewBox\s*=\s*['"]\s*[-+.\deE]+[\s,]+[-+.\deE]+[\s,]+([-+.\deE]+)[\s,]+([-+.\deE]+)""")

/**
 * Activity/workspace-scoped host controller for Section L Multi-Tab Web Preview & Live Comment Mode.
 * Provide via [LocalWebPreviewHost] from `MainActivity.kt` / `ChatScreen.kt` for full multi-tab,
 * local multi-file project serving, hide-vs-close persistence, and safe draft composer handoff.
 */
internal class WebPreviewHostController(
    val tabManager: WebPreviewTabManager = WebPreviewTabManager(),
    val localOrigin: LocalProjectOrigin = LocalProjectOrigin(),
    var composerPorts: WebCommentComposerPorts? = null,
) {
    private val liveTabs = mutableStateMapOf<String, BrowserTab>()
    private val localMounts = LinkedHashMap<String, LocalProjectMount>()

    val commentStore: WebCommentSessionStore get() = tabManager.commentStore
    val sitePermissions: SitePermissionPolicy get() = tabManager.sitePermissions

    fun openRemoteUrl(
        url: String,
        provenance: WebPreviewProvenance,
        label: String = "",
        pinned: Boolean = false,
    ): WebPreviewTabState {
        val state =
            tabManager.openTab(
                target = WebPreviewTarget.RemoteUrl(url = url, label = label),
                provenance = provenance,
                pinned = pinned,
                show = true,
            )
        ensureLiveTab(state)
        return state
    }

    fun openLocalProject(
        rootDir: File,
        entryRelativePath: String = "index.html",
        provenance: WebPreviewProvenance,
        label: String = rootDir.name,
        pinned: Boolean = false,
        preMounted: LocalProjectMount? = null,
    ): WebPreviewTabState {
        // Mount before mutating tabManager so TOCTOU failures never leave an orphan tab or open panel.
        val mount = preMounted ?: localOrigin.mount(rootDir, entryRelativePath)
        val target =
            WebPreviewTarget.LocalProject(
                rootDirPath = mount.rootDir.path,
                entryRelativePath = mount.entryRelativePath,
                label = label,
            )
        val existingTabId =
            tabManager
                .visibleTabsFor(provenance)
                .firstOrNull {
                    it.provenance.sessionScopeKey == provenance.sessionScopeKey && it.target.sourceKey == target.sourceKey
                }?.tabId
        var createdTabId: String? = null
        var previousMount: LocalProjectMount? = null
        var swappedMount = false
        try {
            val state =
                tabManager.openTab(
                    target = target,
                    provenance = provenance,
                    pinned = pinned,
                    show = true,
                )
            if (existingTabId == null) {
                createdTabId = state.tabId
            }
            previousMount = localMounts.put(state.tabId, mount)
            swappedMount = true
            val live = ensureLiveTab(state)
            live.loadLocalProject(mount)
            tabManager.updateNavigation(state.tabId, currentUrl = mount.entryUrl, title = label)
            if (previousMount != null && previousMount.mountId != mount.mountId) {
                localOrigin.unmount(previousMount.mountId)
            }
            return tabManager.tabById(state.tabId) ?: state
        } catch (error: Exception) {
            if (createdTabId != null) {
                closeTab(createdTabId)
            } else {
                if (swappedMount) {
                    existingTabId?.let { id ->
                        if (previousMount != null) {
                            localMounts[id] = previousMount
                        } else {
                            localMounts.remove(id)
                        }
                    }
                }
                localOrigin.unmount(mount.mountId)
            }
            throw error
        }
    }

    fun openInlineHtml(
        documentId: String,
        source: String,
        provenance: WebPreviewProvenance,
        label: String = WebFormat.HTML.label,
        scripts: Boolean = true,
    ): WebPreviewTabState {
        val state =
            tabManager.openTab(
                target =
                    WebPreviewTarget.InlineDocument(
                        documentId = documentId,
                        format = WebFormat.HTML,
                        source = source,
                        scripts = scripts,
                        label = label,
                    ),
                provenance = provenance,
                pinned = false,
                show = true,
            )
        ensureLiveTab(state)
        return state
    }

    fun ensureLiveTab(state: WebPreviewTabState): BrowserTab {
        liveTabs[state.tabId]?.let { return it }
        val target = state.target
        val tab =
            BrowserTab(
                document = (target as? WebPreviewTarget.InlineDocument)?.documentId,
                scripts = (target as? WebPreviewTarget.InlineDocument)?.scripts ?: true,
                initialAddress = if (target is WebPreviewTarget.RemoteUrl) target.url else "",
                openLink = { url -> openRemoteUrl(url, state.provenance) },
                provenance = state.provenance,
                sitePermissions = sitePermissions,
                privateMode = shouldUsePrivateMode(target),
                onScrollChangedCallback = { sx, sy -> tabManager.updateScrollPosition(state.tabId, sx, sy) },
                onNavigationStateChanged = { url, title, canBack, canForward, prog, failed ->
                    tabManager.updateNavigation(
                        tabId = state.tabId,
                        currentUrl = url.takeIf { it.isNotBlank() },
                        title = title.takeIf { it.isNotBlank() },
                        canGoBack = canBack,
                        canGoForward = canForward,
                        progress = prog,
                        loading = prog in 1..99,
                        failed = failed,
                    )
                },
            )
        if (target is WebPreviewTarget.LocalProject) {
            val rootDir = File(target.rootDirPath)
            if (rootDir.isDirectory) {
                val mount =
                    localMounts[state.tabId]
                        ?: try {
                            localOrigin.mount(rootDir, target.entryRelativePath).also { localMounts[state.tabId] = it }
                        } catch (_: IllegalArgumentException) {
                            null
                        } catch (_: IOException) {
                            null
                        }
                if (mount != null) {
                    tab.loadLocalProject(mount)
                } else {
                    tabManager.updateNavigation(state.tabId, failed = true)
                }
            } else {
                tabManager.updateNavigation(state.tabId, failed = true)
            }
        }
        liveTabs[state.tabId] = tab
        return tab
    }

    /** Temporary hide: keeps live [BrowserTab] instances, scroll offsets, and comments alive. */
    fun hidePanel() {
        tabManager.hidePanel()
    }

    fun showPanel(provenance: WebPreviewProvenance? = null): WebPreviewTabState? = tabManager.showPanel(provenance)

    /** True close: permanently closes the live [BrowserTab], unmounts local files, and clears comments. */
    fun closeTab(tabId: String) {
        liveTabs.remove(tabId)?.close()
        localMounts.remove(tabId)?.let { localOrigin.unmount(it.mountId) }
        tabManager.closeTab(tabId)
    }

    /** Reloads an open tab cleanly after Agent edits while preserving its scroll position. */
    fun reloadTabPreservingScroll(
        tabId: String,
        updatedInlineSource: String? = null,
    ) {
        val updated = tabManager.reloadTabPreservingScroll(tabId, updatedInlineSource) ?: return
        val live = liveTabs[tabId] ?: return
        val restore = tabManager.consumePendingScrollRestore(tabId) ?: (updated.scrollX to updated.scrollY)
        if (updated.target !is WebPreviewTarget.InlineDocument) {
            live.reloadPreservingScroll(restore.first, restore.second)
        }
    }

    fun notifyAgentUpdatedArtifact(
        provenance: WebPreviewProvenance,
        updatedPathOrUrl: String,
    ) {
        val reloaded = tabManager.notifyAgentUpdatedArtifact(provenance, updatedPathOrUrl)
        for (tab in reloaded) {
            val restore = tabManager.consumePendingScrollRestore(tab.tabId) ?: (tab.scrollX to tab.scrollY)
            liveTabs[tab.tabId]?.reloadPreservingScroll(restore.first, restore.second)
        }
    }

    fun handoffCommentsToComposer(
        scope: WebCommentScopeKey,
        pageContext: WebPageContext?,
    ): WebCommentHandoffPayload? {
        val ports = composerPorts ?: return null
        return commentStore.handoffToComposer(scope, ports, pageContext)
    }

    fun dispose() {
        val tabsCopy = liveTabs.values.toList()
        liveTabs.clear()
        for (tab in tabsCopy) tab.close()
        localMounts.clear()
        localOrigin.stop()
    }
}

internal val LocalWebPreviewHost = staticCompositionLocalOf<WebPreviewHostController?> { null }

internal data class PreviewCommentScope(
    val store: WebCommentSessionStore,
    val provenance: WebPreviewProvenance,
    val scope: WebCommentScopeKey,
    val verified: Boolean,
)

internal fun hasCompletePreviewScope(provenance: WebPreviewProvenance): Boolean =
    provenance.serverId.trimEnd('/').isNotBlank() &&
        provenance.accountKey.isNotBlank() &&
        provenance.botProfile.isNotBlank() &&
        provenance.sessionId.isNotBlank()

internal fun resolvePreviewCommentScope(
    verifiedProvenance: WebPreviewProvenance?,
    hostStore: WebCommentSessionStore?,
    fallbackStore: WebCommentSessionStore,
    instanceNonce: String,
    tabPrefix: String,
    targetDigest: String,
    sourceLabel: String = "",
    recipient: WebDraftDelivery? = null,
    fallbackAccountKey: String = "unverified",
    fallbackSessionId: String = "unverified",
): PreviewCommentScope {
    val usableVerified = verifiedProvenance?.takeIf(::hasCompletePreviewScope)
    if (usableVerified != null) {
        val scopedProvenance =
            if (sourceLabel.isNotEmpty()) {
                usableVerified.copy(sourceLabel = sourceLabel)
            } else {
                usableVerified
            }
        val tabId = "$tabPrefix:$targetDigest"
        val tabScope =
            if (recipient != null && recipient.provenance.sessionScopeKey == scopedProvenance.sessionScopeKey) {
                recipient.scopeFor(scopedProvenance, tabId)
            } else {
                scopedProvenance.scopeForTab(tabId)
            }
        return PreviewCommentScope(
            store = hostStore ?: fallbackStore,
            provenance = scopedProvenance,
            scope = tabScope,
            verified = true,
        )
    }
    val nonce = instanceNonce.ifBlank { UUID.randomUUID().toString() }
    val isolatedProvenance =
        WebPreviewProvenance(
            serverId = "unverified:$nonce",
            accountKey = "$fallbackAccountKey:$nonce",
            botProfile = "unverified:$nonce",
            sessionId = "$fallbackSessionId:$nonce",
            sourceLabel = sourceLabel,
        )
    val isolatedTabId = "$tabPrefix:$nonce:$targetDigest"
    return PreviewCommentScope(
        store = fallbackStore,
        provenance = isolatedProvenance,
        scope = isolatedProvenance.scopeForTab(isolatedTabId),
        verified = false,
    )
}

private fun svgAspect(source: String): Float {
    val match = svgViewport.find(scalableSvg(source.take(2048))) ?: return 1.5f
    val width = match.groupValues[1].toFloatOrNull() ?: return 1.5f
    val height = match.groupValues[2].toFloatOrNull() ?: return 1.5f
    return (width / height).takeIf { it.isFinite() && it > 0 }?.coerceIn(0.8f, 3f) ?: 1.5f
}

@Composable
private fun PreviewFrame(
    p: Palette,
    expanded: Boolean,
    onDismiss: () -> Unit,
    bodySize: Modifier,
    keepPlace: Boolean = true,
    tools: @Composable () -> Unit,
    rail: (@Composable () -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    if (expanded) {
        if (keepPlace) {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.fillMaxWidth().height(48.dp))
                Box(bodySize)
            }
        }
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            DialogSystemBars(p.bg)
            val size = LocalWindowInfo.current.containerSize
            val surface =
                Modifier
                    .fillMaxSize()
                    .background(p.bg)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding()
            if (rail != null && size.width > size.height) {
                Row(surface) {
                    Box(Modifier.fillMaxHeight().weight(1f), content = content)
                    Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.Center) { rail() }
                }
            } else {
                Column(surface) {
                    tools()
                    Box(Modifier.fillMaxWidth().weight(1f), content = content)
                }
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(webShape)
                .background(p.surface)
                .border(1.dp, p.line, webShape),
        ) {
            tools()
            Box(bodySize, content = content)
        }
    }
}

@Composable
internal fun PendingDocument(p: Palette) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(148.dp)
            .clip(webShape)
            .background(p.surface)
            .border(1.dp, p.line, webShape)
            .testTag("document-pending"),
        contentAlignment = Alignment.Center,
    ) {
        ResponseWaitingDots(p, "正在生成预览")
    }
}

@Composable
internal fun DocumentPreview(
    p: Palette,
    format: WebFormat,
    code: String,
    title: String = format.label,
    partIndex: Int = 0,
    offset: Int = 0,
) {
    val message = LocalPreviewMessage.current
    val book = LocalPreviewBook.current ?: remember { PreviewBook(UUID.randomUUID().toString()) }
    val scope = message?.id ?: remember { UUID.randomUUID().toString() }
    val id = remember(book, scope, partIndex, offset, code) { previewId(book.owner, scope, partIndex, offset, code) }
    key(id) {
        ReadingSection("page:$id") {
            DocumentCard(p, format, code, title, message, book, id)
        }
    }
}

@Composable
private fun DocumentCard(
    p: Palette,
    format: WebFormat,
    code: String,
    title: String,
    message: PreviewMessage?,
    book: PreviewBook,
    id: String,
) {
    var showSource by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var link by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var visible by remember { mutableStateOf<Boolean?>(null) }
    var width by remember { mutableIntStateOf(0) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val foreground = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val reduced = rememberReducedMotion()
    var cover by remember { mutableStateOf(book.cover(id)) }
    var measured by remember { mutableStateOf(cover?.size) }
    val latest = message?.latest == true
    var wasLatest by remember { mutableStateOf(latest) }
    var play by remember {
        mutableStateOf(if (message?.fresh == true && !book.wasPresented(id)) InlinePlayback.Auto else InlinePlayback.Still)
    }
    SideEffect {
        if (message?.fresh == true) book.markPresented(id)
        if (wasLatest && !latest) play = InlinePlayback.Still
        wasLatest = latest
    }
    // Old pages can be playing manually. Only a mounted player needs to observe the draft.
    val typing = message?.typing?.value == true
    val inline = play.update(visible, foreground, latest, typing || (wasLatest && !latest), reduced)
    val shown = foreground && !showSource && (visible == true || expanded)
    val playing = expanded || inline != InlinePlayback.Still
    val runnable =
        remember(format, code) {
            format == WebFormat.HTML ||
                format == WebFormat.GIF ||
                format == WebFormat.WEBP ||
                (format == WebFormat.SVG && Regex("(?i)<(?:animate|set)\\b|<animate(?:Motion|Transform)|@keyframes").containsMatchIn(code))
        }
    val save = currentDeliverySaver()
    val host = LocalWebPreviewHost.current
    val fallbackStore = remember { WebCommentSessionStore() }
    val instanceNonce = remember { UUID.randomUUID().toString() }
    val recipient = LocalWebDraft.current
    val verifiedProvenance =
        remember(recipient, title) {
            recipient?.provenance?.copy(sourceLabel = title)?.takeIf(::hasCompletePreviewScope)
        }
    val commentBinding =
        remember(verifiedProvenance, host?.commentStore, fallbackStore, instanceNonce, id, title, recipient, book.owner, message?.id) {
            resolvePreviewCommentScope(
                verifiedProvenance = verifiedProvenance,
                hostStore = host?.commentStore,
                fallbackStore = fallbackStore,
                instanceNonce = instanceNonce,
                tabPrefix = "doc",
                targetDigest = id,
                sourceLabel = title,
                recipient = recipient,
                fallbackAccountKey = book.owner,
                fallbackSessionId = message?.id ?: "inline",
            )
        }
    val commentStore = commentBinding.store
    val provenance = commentBinding.provenance
    val commentScope = commentBinding.scope
    val submitRecipient =
        recipient?.takeIf { commentBinding.verified && it.provenance.sessionScopeKey == provenance.sessionScopeKey }
    val submitPorts = if (commentBinding.verified) host?.composerPorts else null
    val submit = rememberCommentSubmit(commentStore, commentScope, submitRecipient, submitPorts)
    val commentState = commentStore.stateFor(commentScope)
    var showCommentReview by remember { mutableStateOf(false) }
    val actionsScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val widthDp = width / density.density
    val screenHeight = window.height / density.density
    val reducedMotion = rememberReducedMotion()
    val layout =
        when {
            format == WebFormat.HTML -> {
                val targetHeight = (measured?.inlineHeight(widthDp, screenHeight) ?: (screenHeight * .55f).coerceIn(188f, 480f)).dp
                val animatedHeight by animateDpAsState(
                    targetValue = targetHeight,
                    animationSpec = if (reducedMotion) snap() else HermesMotionTokens.spatialDefaultSpec(),
                    label = "documentCardHeight",
                )
                Modifier.height(animatedHeight)
            }
            format == WebFormat.SVG -> Modifier.heightIn(min = 124.dp, max = (screenHeight * 1.2f).dp).aspectRatio(svgAspect(code))
            else -> Modifier.heightIn(min = 124.dp, max = 540.dp).aspectRatio(1.2f)
        }
    val body =
        Modifier
            .fillMaxWidth()
            .then(layout)
            .onGloballyPositioned {
                visible = !it.boundsInWindow().isEmpty
                width = it.size.width
            }.testTag("document-preview")

    // An auto start is consumed by the first pause, including typing, scrolling off screen or backgrounding.
    // A foreground change must not silently re-enter the expanded player.
    LaunchedEffect(inline, foreground, expanded) {
        if (!foreground) expanded = false
        if (!expanded && inline == InlinePlayback.Still) play = InlinePlayback.Still
    }
    LaunchedEffect(shown) {
        if (!shown) cover = null
    }
    val still = if (shown) cover ?: book.cover(id) else null
    // Static history gets a single script-free photograph. After that it owns no running web content.
    val tab =
        if (shown && (playing || still == null)) {
            key(retry) {
                val scripts = playing && format == WebFormat.HTML
                val session =
                    rememberBrowserTab(
                        document = id,
                        scripts = scripts,
                        provenance = verifiedProvenance,
                        sitePermissions = host?.sitePermissions,
                    ) { link = it }
                LaunchedEffect(session) { session.render(format, code, scripts) }
                LaunchedEffect(session, session.painted, session.failed) {
                    if (!session.painted && !session.failed) {
                        delay(30_000)
                        if (!session.painted) session.captureFailed()
                    }
                }
                LaunchedEffect(session, expanded, session.dimensions) {
                    if (!expanded) session.dimensions?.let { measured = it }
                }
                LaunchedEffect(session, expanded, session.painted, session.failed, playing, measured) {
                    if (session.painted && !session.failed && !expanded) {
                        delay(220)
                        repeat(5) { attempt ->
                            val image = session.frame()
                            if (image != null && (attempt == 4 || !image.awaitingPixels())) {
                                cover = book.remember(id, image, measured)
                                return@LaunchedEffect
                            }
                            delay(230)
                        }
                        if (!playing) session.captureFailed()
                    }
                }
                session
            }
        } else {
            null
        }
    if (tab != null && expanded && format == WebFormat.HTML) {
        BindCommentModeBridge(
            tab = tab,
            scope = commentScope,
            commentStore = commentStore,
            commentState = commentState,
        )
    }

    fun closePlayer() {
        actionsScope.launch {
            if (commentState.mode) {
                commentStore.endCommentMode(commentScope)
                tab?.setCommentModeEnabled(false)
            }
            showCommentReview = false
            if (tab != null && playing && !expanded) {
                withTimeoutOrNull(180) { tab.frame() }?.let { cover = book.remember(id, it, measured) }
            }
            play = InlinePlayback.Still
            expanded = false
        }
    }
    val actions: @Composable () -> Unit = {
        if (!expanded && runnable && !showSource) {
            HermesIconButton(
                if (playing) AppIconName.Stop else AppIconName.Play,
                if (playing) "暂停预览" else "播放预览",
                { if (playing) closePlayer() else play = InlinePlayback.Manual },
                compact = true,
            )
        }
        if (expanded && format == WebFormat.HTML && !showSource) {
            HermesIconButton(
                AppIconName.Comment,
                if (commentState.mode) "关闭元素批注" else "元素批注",
                {
                    if (commentState.mode) {
                        commentStore.endCommentMode(commentScope)
                        tab?.setCommentModeEnabled(false)
                    } else {
                        commentStore.beginCommentMode(commentScope)
                        tab?.setCommentModeEnabled(true, commentState.tool)
                    }
                },
                compact = true,
                selected = commentState.mode,
                badgeDot = commentState.pinCount > 0,
            )
        }
        if (host != null && commentBinding.verified && format == WebFormat.HTML && !showSource) {
            HermesIconButton(
                icon = AppIconName.Kanban,
                contentDescription = "在多标签预览中打开",
                onClick = {
                    val wasPlaying = playing
                    if (commentState.mode) {
                        commentStore.endCommentMode(commentScope)
                        tab?.setCommentModeEnabled(false)
                    }
                    showCommentReview = false
                    play = InlinePlayback.Still
                    expanded = false
                    host.openInlineHtml(
                        documentId = id,
                        source = code,
                        provenance = provenance,
                        label = title,
                        scripts = wasPlaying,
                    )
                },
                modifier = Modifier.testTag("open-in-preview-workspace"),
                compact = true,
            )
        }
        if (!expanded && !format.bitmap) {
            HermesIconButton(
                if (showSource) AppIconName.Browser else AppIconName.Source,
                if (showSource) "显示预览" else "查看源码",
                {
                    closePlayer()
                    showSource = !showSource
                },
                compact = true,
            )
        }
        if (save != null) {
            HermesIconButton(
                AppIconName.Download,
                "保存" + format.label,
                { save(format.file, format.mime) { withContext(Dispatchers.Default) { format.fileBytes(code) } } },
                compact = true,
            )
        }
        if (!showSource) {
            HermesIconButton(
                if (expanded) AppIconName.Close else AppIconName.Fullscreen,
                if (expanded) "收起预览" else "放大预览",
                { if (expanded) closePlayer() else expanded = true },
                compact = true,
            )
        }
    }
    val tools: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                color = p.ink,
                fontWeight = FontWeight.Medium,
                fontSize = 14.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            actions()
        }
    }
    if (showSource) {
        Column(Modifier.fillMaxWidth()) {
            tools()
            AssistantFencedCode(p, format.name.lowercase(), code, streaming = false)
        }
        return
    }
    PreviewFrame(p, expanded, ::closePlayer, body, tools = tools, rail = actions) {
        if (tab != null && !tab.failed) {
            BrowserSurface(tab, Modifier.fillMaxSize().testTag(if (playing) "document-running" else "document-capture"))
        }
        if (tab?.failed == true) {
            Box(Modifier.fillMaxSize().background(p.surface), contentAlignment = Alignment.Center) {
                HermesIconButton(AppIconName.Refresh, "重新预览", { retry++ })
            }
        } else if (tab?.painted != true || !playing) {
            if (still != null) {
                Image(
                    still.bitmap.asImageBitmap(),
                    contentDescription = "打开$title",
                    modifier = Modifier.fillMaxSize().clickable { expanded = true }.testTag("document-still"),
                    contentScale = ContentScale.FillWidth,
                    alignment = Alignment.TopCenter,
                )
            } else if (shown) {
                HermesShimmerBox(
                    modifier = Modifier.fillMaxSize(),
                    shape = RoundedCornerShape(0.dp),
                )
            } else {
                Box(Modifier.fillMaxSize().background(p.surface))
            }
        }
        if (expanded && format == WebFormat.HTML && tab != null && !tab.failed) {
            CommentModeOverlayHost(
                p = p,
                tab = tab,
                scope = commentScope,
                commentStore = commentStore,
                commentState = commentState,
                provenance = provenance,
                showReview = showCommentReview,
                onShowReviewChange = { showCommentReview = it },
                onHandoff = {
                    submit(tab.currentPageContext()) {
                        showCommentReview = false
                        closePlayer()
                    }
                },
            )
        }
    }
    link?.let { BrowserDialog(it, provenance = verifiedProvenance) { link = null } }
}

@Composable
internal fun WebsitePreview(
    p: Palette,
    url: String,
    onClose: () -> Unit,
) {
    val host = LocalWebPreviewHost.current
    val verifiedProvenance = LocalWebDraft.current?.provenance?.takeIf(::hasCompletePreviewScope)
    var enlarged by remember(url) { mutableStateOf(false) }
    val tab =
        rememberBrowserTab(
            address = url,
            provenance = verifiedProvenance,
            sitePermissions = host?.sitePermissions,
        )
    BrowserFrame(
        p = p,
        tab = tab,
        expanded = enlarged,
        onExpand = { enlarged = true },
        onClose = { if (enlarged) enlarged = false else onClose() },
        tabPrefix = "web",
        targetDigest = phoneTextDigest(url),
        provenance = verifiedProvenance,
        host = host,
        onPromoteToWorkspace =
            if (host != null && verifiedProvenance != null) {
                {
                    val safeUrl = browserUrl(tab.address) ?: browserUrl(url)
                    if (safeUrl != null) {
                        host.openRemoteUrl(
                            url = safeUrl,
                            provenance = verifiedProvenance,
                            label = tab.pageTitle.ifBlank { safeUrl.toHttpUrlOrNull()?.host.orEmpty() },
                        )
                        enlarged = false
                        onClose()
                    }
                }
            } else {
                null
            },
    )
}

@Composable
internal fun BrowserDialog(
    address: String = "",
    provenance: WebPreviewProvenance? = null,
    composerPorts: WebCommentComposerPorts? = null,
    onClose: () -> Unit,
) {
    val host = LocalWebPreviewHost.current
    val verifiedProvenance = (provenance ?: LocalWebDraft.current?.provenance)?.takeIf(::hasCompletePreviewScope)
    val tab =
        rememberBrowserTab(
            address = address,
            provenance = verifiedProvenance,
            sitePermissions = host?.sitePermissions,
        )
    BrowserFrame(
        p = LocalPalette.current,
        tab = tab,
        expanded = true,
        onExpand = {},
        onClose = onClose,
        standalone = true,
        tabPrefix = "dialog",
        targetDigest = phoneTextDigest(address),
        provenance = verifiedProvenance,
        host = host,
        composerPorts = composerPorts,
        onPromoteToWorkspace =
            if (host != null && verifiedProvenance != null) {
                {
                    val safeUrl = browserUrl(tab.address) ?: browserUrl(address)
                    if (safeUrl != null) {
                        host.openRemoteUrl(
                            url = safeUrl,
                            provenance = verifiedProvenance,
                            label = tab.pageTitle.ifBlank { safeUrl.toHttpUrlOrNull()?.host.orEmpty() },
                        )
                        onClose()
                    }
                }
            } else {
                null
            },
    )
}

/**
 * Multi-tab Web Preview Workspace Dialog with:
 * - Horizontal tab switcher (pinned tabs, per-tab Comment badge, true Close `×`, `+` New Tab)
 * - Temporary **Hide** (keeps live GeckoSessions, scroll, history, and Comment pins alive!)
 * - Provenance header (Agent / Session / Source)
 * - Full Comment Mode & one-tap safe composer handoff
 */
@Composable
internal fun WebPreviewWorkspaceDialog(
    controller: WebPreviewHostController,
    p: Palette,
    provenance: WebPreviewProvenance,
    onHandoffAccepted: ((WebCommentHandoffPayload) -> Unit)? = null,
) {
    if (!controller.tabManager.panelVisible) return
    val visibleTabs = controller.tabManager.visibleTabsFor(provenance)
    val activeState = controller.tabManager.activeTabFor(provenance) ?: return
    val activeBrowserTab = controller.ensureLiveTab(activeState)

    Dialog(
        onDismissRequest = { controller.hidePanel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        DialogSystemBars(p.bg)
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(p.bg)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding()
                    .testTag("web-preview-workspace"),
        ) {
            // Multi-tab strip with temporary Hide vs per-tab true Close
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .background(p.surface)
                        .border(0.5.dp, p.line)
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (tabItem in visibleTabs) {
                        val selected = tabItem.tabId == activeState.tabId
                        val pinCount = controller.commentStore.pinCount(tabItem.commentScope)
                        Row(
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) p.accentSoft else p.chip)
                                    .border(1.dp, if (selected) p.accent else p.line, RoundedCornerShape(14.dp))
                                    .clickable { controller.tabManager.selectTab(tabItem.tabId, provenance) }
                                    .padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                                    .testTag("preview-tab-${tabItem.tabId}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (tabItem.pinned) {
                                AppIcon(AppIconName.Pin, size = 12.dp, tint = p.accent)
                            }
                            Text(
                                text = tabItem.title.ifBlank { "网页" },
                                color = if (selected) p.accent else p.ink,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (pinCount > 0) {
                                CommentPinBadge(number = pinCount)
                            }
                            Box(
                                modifier =
                                    Modifier
                                        .size(22.dp)
                                        .clip(RoundedCornerShape(11.dp))
                                        .clickable { controller.closeTab(tabItem.tabId) },
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(AppIconName.Close, size = 12.dp, tint = p.ink2, contentDescription = "关闭标签")
                            }
                        }
                    }
                    HermesIconButton(
                        icon = AppIconName.Add,
                        contentDescription = "新建网页标签",
                        onClick = { controller.openRemoteUrl("", provenance, label = "新标签") },
                        compact = true,
                    )
                }
                Box(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(p.chip)
                            .clickable { controller.hidePanel() }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("web-preview-hide-btn"),
                ) {
                    Text("隐藏", color = p.ink, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                }
            }

            // Active tab surface with Comment Mode, navigation, permissions, and scroll-preserving reload
            key(activeState.tabId) {
                val inlineTarget = activeState.target as? WebPreviewTarget.InlineDocument
                if (inlineTarget != null) {
                    LaunchedEffect(activeState.tabId, activeState.reloadGeneration, inlineTarget.source) {
                        val restore = controller.tabManager.consumePendingScrollRestore(activeState.tabId)
                        activeBrowserTab.render(
                            format = inlineTarget.format,
                            code = inlineTarget.source,
                            scripts = inlineTarget.scripts,
                            preserveScroll = restore,
                        )
                    }
                }
                BrowserSurfaceWithChrome(
                    p = p,
                    tab = activeBrowserTab,
                    expanded = true,
                    onExpand = {},
                    onClose = { controller.closeTab(activeState.tabId) },
                    onReload = { controller.reloadTabPreservingScroll(activeState.tabId) },
                    tabId = activeState.tabId,
                    provenance = activeState.provenance,
                    host = controller,
                    onHandoffAccepted = { payload ->
                        onHandoffAccepted?.invoke(payload)
                        controller.hidePanel()
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}

@Composable
private fun BrowserFrame(
    p: Palette,
    tab: BrowserTab,
    expanded: Boolean,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    standalone: Boolean = false,
    tabPrefix: String = "standalone",
    targetDigest: String = "",
    provenance: WebPreviewProvenance? = null,
    host: WebPreviewHostController? = null,
    composerPorts: WebCommentComposerPorts? = null,
    onPromoteToWorkspace: (() -> Unit)? = null,
) {
    val fallbackStore = remember { WebCommentSessionStore() }
    val instanceNonce = remember { UUID.randomUUID().toString() }
    val recipient = LocalWebDraft.current
    val commentBinding =
        remember(provenance, host?.commentStore, fallbackStore, instanceNonce, tabPrefix, targetDigest, recipient) {
            resolvePreviewCommentScope(
                verifiedProvenance = provenance,
                hostStore = host?.commentStore,
                fallbackStore = fallbackStore,
                instanceNonce = instanceNonce,
                tabPrefix = tabPrefix,
                targetDigest = targetDigest,
                recipient = recipient,
                fallbackAccountKey = "unverified",
                fallbackSessionId = tabPrefix,
            )
        }
    val commentStore = commentBinding.store
    val resolvedProvenance = commentBinding.provenance
    val commentScope = commentBinding.scope
    val submitRecipient =
        recipient?.takeIf { commentBinding.verified && it.provenance.sessionScopeKey == resolvedProvenance.sessionScopeKey }
    val submitPorts = composerPorts ?: host?.composerPorts?.takeIf { commentBinding.verified && submitRecipient != null }
    val submit = rememberCommentSubmit(commentStore, commentScope, submitRecipient, submitPorts)
    val commentState = commentStore.stateFor(commentScope)
    var showReview by remember { mutableStateOf(false) }

    if (expanded) {
        BindCommentModeBridge(
            tab = tab,
            scope = commentScope,
            commentStore = commentStore,
            commentState = commentState,
        )
    }

    PreviewFrame(
        p = p,
        expanded = expanded,
        onDismiss = { if (tab.canGoBack) tab.back() else onClose() },
        bodySize =
            Modifier
                .fillMaxWidth()
                .height((LocalWindowInfo.current.containerSize.height / LocalDensity.current.density * .72f).coerceIn(248f, 844f).dp)
                .testTag("web-preview"),
        keepPlace = !standalone,
        tools = {
            BrowserToolbarRow(
                p = p,
                tab = tab,
                expanded = expanded,
                commentMode = commentState.mode,
                pinCount = commentState.pinCount,
                onToggleCommentMode = {
                    if (commentState.mode) {
                        commentStore.endCommentMode(commentScope)
                        tab.setCommentModeEnabled(false)
                    } else {
                        commentStore.beginCommentMode(commentScope)
                        tab.setCommentModeEnabled(true, commentState.tool)
                    }
                },
                onReload = { tab.reloadPreservingScroll() },
                onPromoteToWorkspace = onPromoteToWorkspace,
                onExpand = onExpand,
                onClose = onClose,
            )
        },
    ) {
        BrowserBodyContent(
            p = p,
            tab = tab,
            expanded = expanded,
            commentScope = commentScope,
            commentStore = commentStore,
            commentState = commentState,
            provenance = resolvedProvenance,
            showReview = showReview,
            onShowReviewChange = { showReview = it },
            onHandoff = {
                submit(tab.currentPageContext()) {
                    showReview = false
                    onClose()
                }
            },
        )
    }
}

@Composable
private fun BrowserSurfaceWithChrome(
    p: Palette,
    tab: BrowserTab,
    expanded: Boolean,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    onReload: () -> Unit,
    tabId: String,
    provenance: WebPreviewProvenance,
    host: WebPreviewHostController,
    onHandoffAccepted: (WebCommentHandoffPayload) -> Unit,
    modifier: Modifier = Modifier,
) {
    val commentStore = host.commentStore
    val recipient = LocalWebDraft.current
    val commentScope =
        remember(provenance, tabId, recipient) {
            recipient?.scopeFor(provenance, tabId) ?: provenance.scopeForTab(tabId)
        }
    val submit = rememberCommentSubmit(commentStore, commentScope, recipient, host.composerPorts)
    val commentState = commentStore.stateFor(commentScope)
    var showReview by remember { mutableStateOf(false) }

    BindCommentModeBridge(
        tab = tab,
        scope = commentScope,
        commentStore = commentStore,
        commentState = commentState,
    )

    Column(modifier) {
        BrowserToolbarRow(
            p = p,
            tab = tab,
            expanded = expanded,
            commentMode = commentState.mode,
            pinCount = commentState.pinCount,
            onToggleCommentMode = {
                if (commentState.mode) {
                    commentStore.endCommentMode(commentScope)
                    tab.setCommentModeEnabled(false)
                } else {
                    commentStore.beginCommentMode(commentScope)
                    tab.setCommentModeEnabled(true, commentState.tool)
                }
            },
            onReload = onReload,
            onExpand = onExpand,
            onClose = onClose,
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            BrowserBodyContent(
                p = p,
                tab = tab,
                expanded = expanded,
                commentScope = commentScope,
                commentStore = commentStore,
                commentState = commentState,
                provenance = provenance,
                showReview = showReview,
                onShowReviewChange = { showReview = it },
                onHandoff = {
                    submit(tab.currentPageContext()) { payload ->
                        commentStore.endCommentMode(commentScope)
                        tab.setCommentModeEnabled(false)
                        showReview = false
                        onHandoffAccepted(payload)
                    }
                },
            )
        }
    }
}

@Composable
private fun BrowserToolbarRow(
    p: Palette,
    tab: BrowserTab,
    expanded: Boolean,
    commentMode: Boolean,
    pinCount: Int,
    onToggleCommentMode: () -> Unit,
    onReload: () -> Unit,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    onPromoteToWorkspace: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tab.canGoBack) HermesIconButton(AppIconName.Back, "上一页", tab::back, compact = true)
        if (tab.canGoForward) HermesIconButton(AppIconName.Back, "下一页", tab::forward, Modifier.rotate(180f), compact = true)
        if (expanded) {
            if (tab.isOfflineDocument) {
                Text(
                    text = tab.pageTitle.ifBlank { "本地网页预览" },
                    color = p.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
            } else {
                BrowserAddress(p, tab, Modifier.weight(1f))
            }
        } else {
            AppIcon(AppIconName.Browser, Modifier.padding(start = 8.dp), 18.dp, p.ink2)
            Text(
                tab.address
                    .toHttpUrlOrNull()
                    ?.host
                    .orEmpty(),
                Modifier.weight(1f).clickable(onClick = onExpand).padding(horizontal = 8.dp, vertical = 12.dp),
                color = p.ink,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (expanded && tab.hasContent) {
            HermesIconButton(
                icon = AppIconName.Comment,
                contentDescription = if (commentMode) "关闭元素批注" else "元素批注",
                onClick = onToggleCommentMode,
                compact = true,
                selected = commentMode,
                badgeDot = pinCount > 0,
            )
            HermesIconButton(AppIconName.Refresh, "重新加载", onReload, compact = true)
        }
        if (onPromoteToWorkspace != null && !tab.isOfflineDocument && browserUrl(tab.address) != null) {
            HermesIconButton(
                icon = AppIconName.Kanban,
                contentDescription = "在多标签预览中打开",
                onClick = onPromoteToWorkspace,
                modifier = Modifier.testTag("open-in-preview-workspace"),
                compact = true,
            )
        }
        if (!expanded) HermesIconButton(AppIconName.Fullscreen, "放大网页", onExpand, compact = true)
        HermesIconButton(AppIconName.Close, if (expanded) "关闭浏览器" else "关闭网页", onClose, compact = true)
    }
}

@Composable
private fun BoxScope.BrowserBodyContent(
    p: Palette,
    tab: BrowserTab,
    expanded: Boolean,
    commentScope: WebCommentScopeKey,
    commentStore: WebCommentSessionStore,
    commentState: WebCommentSessionState,
    provenance: WebPreviewProvenance,
    showReview: Boolean,
    onShowReviewChange: (Boolean) -> Unit,
    onHandoff: () -> Unit,
) {
    BrowserSurface(tab, Modifier.fillMaxSize())
    if (tab.hasContent && !tab.painted && !tab.failed) {
        HermesShimmerBox(
            modifier = Modifier.fillMaxSize(),
            shape = RoundedCornerShape(0.dp),
        )
    }
    if (tab.progress in 1..99) {
        LinearProgressIndicator(
            progress = { tab.progress / 100f },
            modifier = Modifier.fillMaxWidth().height(2.dp).align(Alignment.TopCenter),
            color = p.accent,
            trackColor = p.line,
        )
    }
    if (!tab.hasContent || tab.failed) {
        Row(
            Modifier.fillMaxSize().background(p.bg),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (tab.failed) {
                Text("无法打开网页", color = p.ink2)
                HermesIconButton(AppIconName.Refresh, "再试一次", tab::reload)
            } else {
                AppIcon(AppIconName.Browser, Modifier.size(64.dp), 64.dp, p.line)
            }
        }
    }
    tab.pendingPermissionPrompt?.let { prompt ->
        WebSitePermissionBanner(
            p = p,
            prompt = prompt,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }
    if (expanded && tab.hasContent && !tab.failed) {
        CommentModeOverlayHost(
            p = p,
            tab = tab,
            scope = commentScope,
            commentStore = commentStore,
            commentState = commentState,
            provenance = provenance,
            showReview = showReview,
            onShowReviewChange = onShowReviewChange,
            onHandoff = onHandoff,
        )
    }
}

@Composable
private fun BindCommentModeBridge(
    tab: BrowserTab,
    scope: WebCommentScopeKey,
    commentStore: WebCommentSessionStore,
    commentState: WebCommentSessionState,
) {
    val coroutineScope = rememberCoroutineScope()
    DisposableEffect(tab, scope) {
        tab.setCommentEventListener { event ->
            when (event) {
                is WebCommentBridgeEvent.Ready -> {
                    commentStore.setOverlayReady(scope, true)
                    val cur = commentStore.stateFor(scope)
                    if (cur.mode) {
                        tab.setCommentModeEnabled(true, cur.tool)
                        tab.syncCommentPins(cur.stack.pins)
                    }
                }
                is WebCommentBridgeEvent.ModeAck -> commentStore.setOverlayReady(scope, event.enabled)
                is WebCommentBridgeEvent.PickElement -> {
                    val pageContext =
                        tab.currentPageContext().copy(
                            url = event.pageUrl.ifBlank { tab.currentPageContext().url },
                            title = event.pageTitle.ifBlank { tab.pageTitle },
                            viewport = event.viewport,
                        )
                    val updatedState =
                        if (event.fromParent && commentStore.stateFor(scope).draft != null) {
                            commentStore.replaceDraftTarget(
                                scope = scope,
                                kind = WebCommentPinKind.ELEMENT,
                                rect = event.rect,
                                pageRect = event.pageRect,
                                identity = event.identity,
                                pageContext = pageContext,
                            )
                        } else {
                            commentStore.startDraft(
                                scope,
                                WebCommentDraft(
                                    kind = WebCommentPinKind.ELEMENT,
                                    rect = event.rect,
                                    pageRect = event.pageRect,
                                    identity = event.identity,
                                    pageContext = pageContext,
                                ),
                            )
                        }
                    val activeDraft = updatedState.draft ?: return@setCommentEventListener
                    val pinNumber =
                        activeDraft.editingPinId?.let { editId ->
                            updatedState.stack.pins
                                .firstOrNull { it.id == editId }
                                ?.number
                        } ?: updatedState.stack.nextNumber
                    val expectedDraftId = activeDraft.draftId
                    tab.showCommentDraft(event.rect, pinNumber)
                    coroutineScope.launch {
                        val crop = tab.captureElementCrop(event.rect, pinNumber)
                        commentStore.attachDraftCropIfMatching(scope, expectedDraftId, event.rect, crop)
                    }
                }
                is WebCommentBridgeEvent.PickArea -> {
                    val pageContext =
                        tab.currentPageContext().copy(
                            url = event.pageUrl.ifBlank { tab.currentPageContext().url },
                            title = event.pageTitle.ifBlank { tab.pageTitle },
                            viewport = event.viewport,
                        )
                    val updatedState =
                        commentStore.startDraft(
                            scope,
                            WebCommentDraft(
                                kind = WebCommentPinKind.AREA,
                                rect = event.rect,
                                pageRect = event.pageRect,
                                identity = event.identity,
                                pageContext = pageContext,
                            ),
                        )
                    val activeDraft = updatedState.draft ?: return@setCommentEventListener
                    val pinNumber = updatedState.stack.nextNumber
                    val expectedDraftId = activeDraft.draftId
                    tab.showCommentDraft(event.rect, pinNumber)
                    coroutineScope.launch {
                        val crop = tab.captureElementCrop(event.rect, pinNumber)
                        commentStore.attachDraftCropIfMatching(scope, expectedDraftId, event.rect, crop)
                    }
                }
                is WebCommentBridgeEvent.Reposition -> {
                    commentStore.updatePinPositions(scope, event.pinPositions)
                }
                is WebCommentBridgeEvent.PickMiss,
                is WebCommentBridgeEvent.ScrollChanged,
                is WebCommentBridgeEvent.CaptureReady,
                -> Unit
            }
        }
        onDispose { tab.setCommentEventListener(null) }
    }
    LaunchedEffect(tab, commentState.stack.pins) {
        if (commentState.mode) {
            tab.syncCommentPins(commentState.stack.pins)
        }
    }
}

@Composable
private fun BoxScope.CommentModeOverlayHost(
    p: Palette,
    tab: BrowserTab,
    scope: WebCommentScopeKey,
    commentStore: WebCommentSessionStore,
    commentState: WebCommentSessionState,
    provenance: WebPreviewProvenance,
    showReview: Boolean,
    onShowReviewChange: (Boolean) -> Unit,
    onHandoff: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    if (commentState.mode) {
        WebCommentTouchOverlay(
            state = commentState,
            viewport = tab.viewport,
            onInspectPoint = { cssX, cssY -> tab.inspectPoint(cssX, cssY) },
            onInspectRect = { rect -> tab.inspectRect(rect) },
            onAdjustDraftRect = { adjusted ->
                val vp = tab.viewport
                val pageRect = vp.toPageRect(adjusted)
                commentStore.adjustDraftRect(scope, adjusted, pageRect)
                val draftNum =
                    commentState.draft?.editingPinId?.let { editId ->
                        commentState.stack.pins
                            .firstOrNull { it.id == editId }
                            ?.number
                    } ?: commentState.stack.nextNumber
                tab.showCommentDraft(adjusted, draftNum)
            },
            onSelectPin = { pin ->
                commentStore.beginEditPin(scope, pin.id)
                tab.showCommentDraft(pin.rect, pin.number)
            },
            modifier = Modifier.fillMaxSize(),
        )
        WebCommentToolbarStrip(
            p = p,
            state = commentState,
            canExpandParent = commentState.draft?.kind == WebCommentPinKind.ELEMENT,
            onSelectTool = { tool ->
                commentStore.setSelectionTool(scope, tool)
                tab.setCommentTool(tool)
            },
            onSelectParent = { tab.selectParentElement() },
            onOpenReview = { onShowReviewChange(true) },
            onHandoffToComposer = onHandoff,
            onExitCommentMode = {
                commentStore.endCommentMode(scope)
                tab.setCommentModeEnabled(false)
            },
            modifier = Modifier.align(Alignment.TopCenter),
        )
        commentState.draft?.let { draft ->
            val pinNumber =
                draft.editingPinId?.let { editId ->
                    commentState.stack.pins
                        .firstOrNull { it.id == editId }
                        ?.number
                } ?: commentState.stack.nextNumber
            WebCommentDraftBar(
                draft = draft,
                pinNumber = pinNumber,
                onNoteChange = { commentStore.updateDraftNote(scope, it) },
                onExpandParent =
                    if (draft.kind == WebCommentPinKind.ELEMENT) {
                        { tab.selectParentElement() }
                    } else {
                        null
                    },
                onCancel = {
                    commentStore.cancelDraft(scope)
                    tab.hideCommentDraft()
                },
                onSave = {
                    coroutineScope.launch {
                        val crop =
                            draft.crop?.takeIf { it.hasImage && it.rect == draft.rect }
                                ?: tab.captureElementCrop(draft.rect, pinNumber)
                        // Saving appends to the pin stack ONLY — NEVER auto-sends!
                        commentStore.saveDraft(scope, cropOverride = crop)
                        tab.hideCommentDraft()
                        tab.syncCommentPins(commentStore.stateFor(scope).stack.pins)
                    }
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
    if (showReview) {
        WebCommentReviewSheet(
            p = p,
            pins = commentState.stack.pins,
            provenance = provenance,
            onEditPin = { pin ->
                onShowReviewChange(false)
                commentStore.beginEditPin(scope, pin.id)
                tab.setCommentModeEnabled(true, commentState.tool)
                tab.showCommentDraft(pin.rect, pin.number)
            },
            onDeletePin = { pin ->
                commentStore.deletePin(scope, pin.id)
                tab.syncCommentPins(commentStore.stateFor(scope).stack.pins)
            },
            onHandoffToComposer = onHandoff,
            onDismiss = { onShowReviewChange(false) },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun BrowserAddress(
    p: Palette,
    tab: BrowserTab,
    modifier: Modifier,
) {
    val focus = LocalFocusManager.current
    val requester = remember { FocusRequester() }
    val field = remember(tab.address) { TextFieldState(tab.address, TextRange(tab.address.length)) }
    var invalid by remember(field.text) { mutableStateOf(false) }
    val shape = RoundedCornerShape(24.dp)
    BasicTextField(
        state = field,
        lineLimits = TextFieldLineLimits.SingleLine,
        textStyle = TextStyle(color = p.ink, fontSize = 15.sp),
        cursorBrush = SolidColor(p.accent),
        modifier =
            modifier
                .padding(6.dp)
                .clip(shape)
                .background(p.field)
                .then(if (invalid) Modifier.border(1.dp, androidx.compose.material3.MaterialTheme.colorScheme.error, shape) else Modifier)
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .focusRequester(requester)
                .testTag("browser-address"),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        onKeyboardAction = {
            val url = browserUrl(field.text.toString(), typed = true)
            invalid = url == null
            if (url != null) {
                focus.clearFocus()
                tab.go(url)
            }
        },
        decorator = { input ->
            Box {
                if (field.text.isEmpty()) Text("输入网址", color = p.ink2, fontSize = 15.sp)
                input()
            }
        },
    )
    LaunchedEffect(tab) { if (tab.address.isEmpty()) requester.requestFocus() }
}
