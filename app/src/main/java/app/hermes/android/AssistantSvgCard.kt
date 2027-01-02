package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.caverock.androidsvg.RenderOptions
import com.caverock.androidsvg.SVG

/** 超过这个长度的 SVG 不渲染，按代码块显示，避免一张图拖慢整个聊天页。 */
internal const val SVG_MAX_CHARS = 100_000
private const val SVG_MAX_HEIGHT_DP = 420

/** 解析 SVG 文本。AndroidSVG 只读内嵌数据，不会去加载外部地址；解析失败或超限返回 null。 */
internal fun parseAssistantSvg(
    code: String,
    darkInk: String? = null,
): SVG? {
    if (code.length > SVG_MAX_CHARS || "<svg" !in code.lowercase()) return null
    val svg = runCatching { SVG.getFromString(if (darkInk == null) code else lightenBlack(code, darkInk)) }.getOrNull() ?: return null
    // 只写了 width/height 没写 viewBox 的图，补上 viewBox，才能按画布大小等比拉伸；否则只会按原始像素画在左上角。
    val existingBox = svg.documentViewBox
    if (existingBox != null) {
        val bw = existingBox.width()
        val bh = existingBox.height()
        if (!bw.isFinite() || !bh.isFinite() || bw <= 0f || bh <= 0f) return null
    } else if (
        svg.documentWidth.isFinite() &&
        svg.documentHeight.isFinite() &&
        svg.documentWidth > 0f &&
        svg.documentHeight > 0f
    ) {
        svg.setDocumentViewBox(0f, 0f, svg.documentWidth, svg.documentHeight)
    }
    svg.setDocumentWidth("100%")
    svg.setDocumentHeight("100%")
    return svg
}

internal fun SVG.aspectRatio(): Float {
    val box = documentViewBox
    val width = box?.width() ?: 0f
    val height = box?.height() ?: 0f
    if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return 1f
    val ratio = width / height
    return if (ratio.isFinite() && ratio > 0f) ratio.coerceIn(0.2f, 5f) else 1f
}

/** SVG 图卡：默认显示图，可切到源码或复制。使用低层画布表面；深色主题下没写颜色的默认黑色改成浅色。 */
@Composable
internal fun AssistantSvgCard(
    p: Palette,
    svg: SVG,
    code: String,
    showSaveAction: Boolean = true,
) {
    val typography = MaterialTheme.typography
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val localizedResources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val svgLabel = localizedResources.getString(R.string.transcript_doc_svg_label)
    var showSource by remember(code) { mutableStateOf(false) }
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(shape)
            .background(p.chip, shape),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(p.raised)
                .padding(start = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(svgLabel, Modifier.weight(1f), color = p.ink2, style = typography.labelMedium)
            if (showSaveAction) SvgSaveAction(code)
            Box(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(
                        role = Role.Button,
                        onClickLabel =
                            localizedResources.getString(
                                if (showSource) R.string.chat_misc_svg_view_graphic else R.string.chat_misc_svg_view_source,
                            ),
                    ) { showSource = !showSource }
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    localizedResources.getString(
                        if (showSource) R.string.chat_misc_svg_graphic_short else R.string.chat_misc_svg_source_short,
                    ),
                    color = p.accent,
                    style = typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (showSource) {
            AssistantFencedCode(p, "svg", code)
        } else {
            val ratio = remember(svg) { svg.aspectRatio() }
            val svgFallbackLabel = TranscriptInk.documentFallbackLabel(localizedResources, WebFormat.SVG)
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = SVG_MAX_HEIGHT_DP.dp)
                    .aspectRatio(ratio)
                    .padding(8.dp)
                    .clipToBounds()
                    .semantics { contentDescription = svgLabel },
            ) {
                drawIntoCanvas { canvas ->
                    val native = canvas.nativeCanvas
                    val saveCount = native.save()
                    try {
                        svg.renderToCanvas(
                            native,
                            RenderOptions.create().viewPort(0f, 0f, size.width, size.height),
                        )
                    } catch (_: Exception) {
                        native.restoreToCount(saveCount)
                        val label = svgFallbackLabel
                        val fallbackSp = 13.sp
                        val rawPx = fallbackSp.toPx()
                        val fontSizePx = maxOf(rawPx.toInt(), 16)
                        val paint = TranscriptInk.font(fontSizePx, p.ink2.toArgb(), weight = true)
                        val tx =
                            if (locale == HermesLocale.AR) {
                                (size.width - 12f - paint.measureText(label)).coerceAtLeast(12f)
                            } else {
                                12f
                            }
                        native.drawText(label, tx, size.height / 2f + paint.textSize * 0.35f, paint)
                    } finally {
                        native.restoreToCount(saveCount)
                    }
                }
            }
        }
    }
}

@Composable
internal fun SvgSaveAction(code: String) {
    val locale = LocalHermesLocale.current
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val localizedResources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    DeliveryTextAction(localizedResources.getString(R.string.chat_misc_svg_save), "图.svg", "image/svg+xml") { code }
}

private val svgRoot = Regex("""<svg\b""", RegexOption.IGNORE_CASE)
private val blackAttribute = Regex("""(fill|stroke)(\s*=\s*)(["'])(?:black|#000|#000000)\3""", RegexOption.IGNORE_CASE)
private val blackStyle = Regex("""(fill|stroke)(\s*:\s*)(?:black|#000000|#000)(?![0-9a-zA-Z])""", RegexOption.IGNORE_CASE)

/** 深色主题下，把显式写成黑色的填充和描边换成浅色，其余颜色不动；没写颜色的默认黑色由根元素的 fill 处理。 */
private fun lightenBlack(
    code: String,
    ink: String,
): String {
    val root = svgRoot.find(code) ?: return code
    val withRoot = code.replaceRange(root.range, "<svg fill=\"$ink\" color=\"$ink\"")
    return withRoot
        .replace(blackAttribute) { "${it.groupValues[1]}${it.groupValues[2]}${it.groupValues[3]}$ink${it.groupValues[3]}" }
        .replace(blackStyle) { "${it.groupValues[1]}${it.groupValues[2]}$ink" }
}
