package app.hermes.android

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalView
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
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val webShape = RoundedCornerShape(20.dp)
private val svgViewport = Regex("""(?i)\bviewBox\s*=\s*['"]\s*[-+.\deE]+[\s,]+[-+.\deE]+[\s,]+([-+.\deE]+)[\s,]+([-+.\deE]+)""")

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
            val root = LocalView.current
            SideEffect {
                (root.parent as? DialogWindowProvider)?.window?.let { window ->
                    val controller = WindowCompat.getInsetsController(window, root)
                    controller.isAppearanceLightStatusBars = p.bg.luminance() > 0.5f
                    controller.isAppearanceLightNavigationBars = p.bg.luminance() > 0.5f
                }
            }
            val size = LocalWindowInfo.current.containerSize
            val surface =
                Modifier.fillMaxSize().background(p.bg)
                    .windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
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
        Modifier.fillMaxWidth().height(148.dp).clip(webShape).background(p.surface)
            .border(1.dp, p.line, webShape).testTag("document-pending"),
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
    val runnable = remember(format, code) {
        format == WebFormat.HTML || format == WebFormat.GIF || format == WebFormat.WEBP ||
            (format == WebFormat.SVG && Regex("(?i)<(?:animate|set)\\b|<animate(?:Motion|Transform)|@keyframes").containsMatchIn(code))
    }
    val save = currentDeliverySaver()
    val actionsScope = rememberCoroutineScope()
    val density = LocalDensity.current
    val window = LocalWindowInfo.current.containerSize
    val widthDp = width / density.density
    val screenHeight = window.height / density.density
    val layout = when {
        format == WebFormat.HTML -> {
            val height = measured?.inlineHeight(widthDp, screenHeight) ?: (screenHeight * .55f).coerceIn(188f, 480f)
            Modifier.height(height.dp)
        }
        format == WebFormat.SVG -> Modifier.heightIn(min = 124.dp, max = (screenHeight * 1.2f).dp).aspectRatio(svgAspect(code))
        else -> Modifier.heightIn(min = 124.dp, max = 540.dp).aspectRatio(1.2f)
    }
    val body = Modifier.fillMaxWidth().then(layout).onGloballyPositioned {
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
                val session = rememberBrowserTab(document = id, scripts = scripts) { link = it }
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
    fun closePlayer() {
        actionsScope.launch {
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
        if (!expanded && !format.bitmap) {
            HermesIconButton(
                if (showSource) AppIconName.Browser else AppIconName.Source,
                if (showSource) "显示预览" else "查看源码",
                { closePlayer(); showSource = !showSource },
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
                title, color = p.ink, fontWeight = FontWeight.Medium, fontSize = 14.sp,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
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
                    still.bitmap.asImageBitmap(), contentDescription = "打开$title",
                    modifier = Modifier.fillMaxSize().clickable { expanded = true }.testTag("document-still"),
                    contentScale = ContentScale.FillWidth, alignment = Alignment.TopCenter,
                )
            } else {
                Box(Modifier.fillMaxSize().background(p.surface), contentAlignment = Alignment.Center) {
                    if (shown) ResponseWaitingDots(p, "正在打开预览")
                }
            }
        }
    }
    link?.let { BrowserDialog(it) { link = null } }
}

@Composable
internal fun WebsitePreview(
    p: Palette,
    url: String,
    onClose: () -> Unit,
) {
    var enlarged by remember(url) { mutableStateOf(false) }
    val tab = rememberBrowserTab(address = url)
    BrowserFrame(
        p,
        tab,
        enlarged,
        onExpand = { enlarged = true },
        onClose = { if (enlarged) enlarged = false else onClose() },
    )
}

@Composable
internal fun BrowserDialog(
    address: String = "",
    onClose: () -> Unit,
) {
    BrowserFrame(LocalPalette.current, rememberBrowserTab(address), true, onExpand = {}, onClose = onClose, standalone = true)
}

@Composable
private fun BrowserFrame(
    p: Palette,
    tab: BrowserTab,
    expanded: Boolean,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    standalone: Boolean = false,
) {
    PreviewFrame(
        p,
        expanded,
        onDismiss = { if (tab.canGoBack) tab.back() else onClose() },
        bodySize = Modifier.fillMaxWidth()
            .height((LocalWindowInfo.current.containerSize.height / LocalDensity.current.density * .72f).coerceIn(248f, 844f).dp)
            .testTag("web-preview"),
        keepPlace = !standalone,
        tools = {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (tab.canGoBack) HermesIconButton(AppIconName.Back, "上一页", tab::back, compact = true)
                if (tab.canGoForward) HermesIconButton(AppIconName.Back, "下一页", tab::forward, Modifier.rotate(180f), compact = true)
                if (expanded) {
                    BrowserAddress(p, tab, Modifier.weight(1f))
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
                if (expanded && tab.address.isNotEmpty()) {
                    HermesIconButton(AppIconName.Refresh, "重新加载", tab::reload, compact = true)
                }
                if (!expanded) HermesIconButton(AppIconName.Fullscreen, "放大网页", onExpand, compact = true)
                HermesIconButton(AppIconName.Close, if (expanded) "关闭浏览器" else "关闭网页", onClose, compact = true)
            }
        },
    ) {
        BrowserSurface(tab, Modifier.fillMaxSize())
        if (tab.progress in 1..99) {
            LinearProgressIndicator(
                progress = { tab.progress / 100f },
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = p.accent,
                trackColor = p.line,
            )
        }
        if (tab.address.isEmpty() || tab.failed) {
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
