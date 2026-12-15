package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
internal fun AssistantMessageBody(
    p: Palette,
    source: String,
    visibleCharacters: Int = source.length,
    animateReveal: Boolean = false,
    allowTableExport: Boolean = !animateReveal,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    // Parse incoming text, not the substring shown on each frame of the typing animation.
    val (blocks, fences) =
        remember(source) {
            val document = assistantMarkdownParser.parse(source)
            assistantRichBlocks(source, document) to assistantCodeFences(source, document)
        }
    // Enforce single-message cap of 6 unique external preview refs across all prose blocks.
    val allowedExternalRefKeys =
        remember(blocks) {
            val keys = LinkedHashSet<String>()
            for (block in blocks) {
                for (ref in block.externalRefs) {
                    if (keys.size >= EXTERNAL_PREVIEW_MAX_PER_MESSAGE) break
                    keys += ref.cacheKey
                }
                if (keys.size >= EXTERNAL_PREVIEW_MAX_PER_MESSAGE) break
            }
            keys.toSet()
        }
    val visibleEnd = visibleCharacters.coerceIn(0, source.length)
    if (visibleEnd == 0) return
    // 打开时已显示的段落不动；之后流出的新段落淡入。
    val initialEnd = remember { visibleEnd }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var blockIndex = 0
        var fenceIndex = 0
        while (blockIndex < blocks.size || fenceIndex < fences.size) {
            val block = blocks.getOrNull(blockIndex)
            val fence = fences.getOrNull(fenceIndex)
            if (fence != null && (block == null || fence.start < block.start)) {
                if (fence.bodyStart > visibleEnd) break
                key(fence.start) {
                    if (animateReveal && fence.start >= initialEnd) {
                        Box(Modifier.fillMaxWidth().hermesEnter(true, HermesMotion.REVEAL_MS, HermesMotion.revealRise)) {
                            FenceOrCard(p, fence, source, visibleEnd)
                        }
                    } else {
                        FenceOrCard(p, fence, source, visibleEnd)
                    }
                }
                fenceIndex++
            } else if (block != null) {
                if (block.start >= visibleEnd) break
                key(block.start) {
                    if (animateReveal && block.start >= initialEnd) {
                        Box(Modifier.fillMaxWidth().hermesEnter(true, HermesMotion.REVEAL_MS, HermesMotion.revealRise)) {
                            AssistantProseBlock(
                                p = p,
                                block = block,
                                source = source,
                                visible = visibleEnd,
                                allowTableExport = allowTableExport,
                                externalPreviews = externalPreviews,
                                onRequestExternalPreview = onRequestExternalPreview,
                                allowedExternalRefKeys = allowedExternalRefKeys,
                            )
                        }
                    } else {
                        AssistantProseBlock(
                            p = p,
                            block = block,
                            source = source,
                            visible = visibleEnd,
                            allowTableExport = allowTableExport,
                            externalPreviews = externalPreviews,
                            onRequestExternalPreview = onRequestExternalPreview,
                            allowedExternalRefKeys = allowedExternalRefKeys,
                        )
                    }
                }
                blockIndex++
            }
        }
    }
}

/** 带卡片标签、结束围栏已到齐的代码块显示成卡片；其余仍是代码块，包括流式中还没写完的。 */
@Composable
private fun FenceOrCard(
    p: Palette,
    fence: AssistantCodeFence,
    source: String,
    visibleEnd: Int,
) {
    val complete = fence.closed && fence.endExclusive <= visibleEnd
    val card = if (complete) parseAssistantCard(fence.language, fence.visibleCode(source, source.length)) else null
    val darkInk = if (p.bg.luminance() < 0.5f) "#%06X".format(p.ink.toArgb() and 0xFFFFFF) else null
    val svg =
        if (complete && card == null && fence.language.equals("svg", true)) {
            val code = fence.visibleCode(source, source.length)
            remember(code, darkInk) { parseAssistantSvg(code, darkInk) }?.let { code to it }
        } else {
            null
        }
    val mermaid =
        if (complete && card == null && fence.isMermaid) {
            val code = fence.visibleCode(source, source.length)
            val parsed = remember(code) { parseMermaidDiagram(code) }
            (parsed as? MermaidParseResult.Parsed)?.let { code to it.diagram }
        } else {
            null
        }
    when {
        card != null -> AssistantCardView(p, card)
        svg != null -> AssistantSvgCard(p, svg.second, svg.first)
        mermaid != null -> MermaidDiagramCard(p = p, diagram = mermaid.second, rawCode = mermaid.first)
        else -> {
            val code = fence.visibleCode(source, visibleEnd)
            Column {
                AssistantFencedCode(p, fence.language, code, streaming = !complete)
                if (complete && fence.language.equals("svg", true)) SvgSaveAction(code)
            }
        }
    }
}

@Composable
internal fun AssistantFencedCode(
    p: Palette,
    language: String,
    code: String,
    streaming: Boolean = false,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val actionAccent = LocalActionAccent.current
    val appearance = LocalHermesAppearance.current
    val isDark = p.bg.luminance() < 0.5f
    val syntaxColors =
        remember(scheme, semantic, isDark, appearance.colorSource) {
            resolveCodeSyntaxColors(
                scheme = scheme,
                semantic = semantic,
                isDark = isDark,
                dynamicColor = appearance.colorSource == HermesColorSource.DYNAMIC,
            )
        }
    val highlighted =
        remember(code, language, syntaxColors, streaming) {
            highlightCode(code, language, syntaxColors, streaming = streaming)
        }
    var copiedTick by remember(code) { mutableIntStateOf(0) }
    LaunchedEffect(copiedTick) {
        if (copiedTick > 0) {
            delay(700L)
            copiedTick = 0
        }
    }
    val copied = copiedTick > 0
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.surfaceContainerLow, shape)
            .semantics { contentDescription = "代码块" },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = language.ifEmpty { "代码" },
                color = p.ink2,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            HermesIconButton(
                icon = AppIconName.Copy,
                contentDescription = "复制代码",
                compact = true,
                tint = if (copied) actionAccent else p.ink2,
                modifier =
                    Modifier.semantics {
                        if (copied) stateDescription = "已复制"
                    },
                onClick = {
                    if (copyCode(context, code)) copiedTick++
                },
            )
        }
        Text(
            text = highlighted,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 14.dp),
            color = syntaxColors.plain,
            style = HermesCodeTextStyle,
            softWrap = false,
        )
    }
}

private fun copyCode(
    context: Context,
    code: String,
): Boolean =
    try {
        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("代码", code))
        true
    } catch (_: RuntimeException) {
        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
        false
    }
