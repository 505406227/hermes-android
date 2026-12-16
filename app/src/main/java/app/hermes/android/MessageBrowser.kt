package app.hermes.android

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
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val webShape = RoundedCornerShape(20.dp)
private val scripted = Regex("""(?i)<script\b|\bon[a-z]+\s*=""")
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
            Column(
                Modifier
                    .fillMaxSize()
                    .background(p.bg)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding(),
            ) {
                tools()
                Box(Modifier.fillMaxWidth().weight(1f), content = content)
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
internal fun DocumentPreview(
    p: Palette,
    format: WebFormat,
    code: String,
    complete: Boolean,
    title: String = format.label,
) {
    var showSource by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var runningCode by remember { mutableStateOf<String?>(null) }
    var link by remember { mutableStateOf<String?>(null) }
    val scripts = runningCode == code && complete
    val runnable = complete && format == WebFormat.HTML && remember(code) { scripted.containsMatchIn(code) }
    val save = currentDeliverySaver()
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
            if (runnable && !showSource) {
                HermesIconButton(
                    if (scripts) AppIconName.Stop else AppIconName.Play,
                    if (scripts) "停止网页脚本" else "运行网页脚本",
                    { runningCode = if (scripts) null else code },
                    compact = true,
                )
            }
            if (!expanded && !format.bitmap) {
                HermesIconButton(
                    if (showSource) AppIconName.Browser else AppIconName.Source,
                    if (showSource) "显示预览" else "查看源码",
                    { showSource = !showSource },
                    compact = true,
                )
            }
            if (complete && save != null) {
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
                    { expanded = !expanded },
                    compact = true,
                )
            }
        }
    }
    if (showSource) {
        Column(Modifier.fillMaxWidth()) {
            tools()
            AssistantFencedCode(p, format.name.lowercase(), code, streaming = !complete)
        }
        return
    }
    // A long single assistant message may contain many documents in the same LazyColumn item.
    // Keep only on-screen content processes alive and retain each item's measured place.
    var visible by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val size = if (format == WebFormat.SVG) Modifier.aspectRatio(svgAspect(code)) else Modifier.height(310.dp)
    val body =
        Modifier
            .fillMaxWidth()
            .heightIn(min = 124.dp, max = 420.dp)
            .then(size)
            .onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }
            .testTag("document-preview")
    val tab =
        if (visible || expanded) {
            key(retry) {
                val tab = rememberBrowserTab(offline = true, scripts = scripts) { link = it }
                LiveDocument(tab, format, code, scripts, complete)
                tab
            }
        } else {
            null
        }
    PreviewFrame(p, expanded, { expanded = false }, body, tools = tools) {
        if (tab != null) {
            BrowserSurface(tab, Modifier.fillMaxSize())
            if (!tab.painted && !tab.failed && !tab.oversized) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).size(24.dp),
                    color = p.accent,
                    strokeWidth = 2.dp,
                )
            }
            if (tab.oversized || tab.failed) {
                Box(Modifier.fillMaxSize().background(p.surface), contentAlignment = Alignment.Center) {
                    if (tab.oversized && format.bitmap) {
                        Text("图片太大，可保存后查看", color = p.ink2)
                    } else if (tab.oversized) {
                        Text(
                            "内容太大，查看源码",
                            Modifier
                                .clickable {
                                    expanded = false
                                    showSource = true
                                }.padding(16.dp),
                            color = p.accent,
                        )
                    } else {
                        HermesIconButton(AppIconName.Refresh, "重新预览", { retry++ })
                    }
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
        bodySize = Modifier.fillMaxWidth().height(330.dp).testTag("web-preview"),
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
