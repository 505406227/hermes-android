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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private class MessagePart(
    val start: Int,
    val text: String,
    val blocks: List<AssistantRichBlock>,
    val fences: List<AssistantCodeFence>,
    val document: MessageDocument?,
)

private fun messageParts(source: String): List<MessagePart> {
    val parsed = assistantMarkdownParser.parse(source)
    val docs = messageDocuments(source, parsed)
    val parts = mutableListOf<MessagePart>()
    var start = 0
    fun addMarkdown(end: Int) {
        val text = source.substring(start, end)
        if (text.isBlank()) return
        val tree = if (docs.isEmpty()) parsed else assistantMarkdownParser.parse(text)
        parts += MessagePart(start, text, assistantRichBlocks(text, tree), assistantCodeFences(text, tree), null)
    }
    for (doc in docs) {
        addMarkdown(doc.start)
        parts += MessagePart(doc.start, "", emptyList(), emptyList(), doc)
        start = doc.end
    }
    addMarkdown(source.length)
    return parts
}

@Composable
internal fun AssistantMessageBody(
    p: Palette,
    source: String,
    visibleCharacters: Int = source.length,
    animateReveal: Boolean = false,
    allowTableExport: Boolean = !animateReveal,
    documentPart: Int = 0,
    generating: Boolean = animateReveal,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    // Parse incoming text, not the substring shown on each frame of the typing animation.
    val parts = remember(source) { messageParts(source) }
    // Enforce single-message cap of 6 unique external preview refs across all prose blocks.
    val allowedExternalRefKeys =
        remember(parts) {
            val keys = LinkedHashSet<String>()
            for (block in parts.asSequence().flatMap { it.blocks }) {
                for (ref in block.externalRefs) {
                    if (keys.size >= EXTERNAL_PREVIEW_MAX_PER_MESSAGE) break
                    keys += ref.cacheKey
                }
                if (keys.size >= EXTERNAL_PREVIEW_MAX_PER_MESSAGE) break
            }
            keys.toSet()
        }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (part in parts) {
            if (visibleCharacters <= part.start) break
            key(part.start) {
                val doc = part.document
                if (doc == null) {
                    AssistantMarkdownBody(
                        p, part, visibleCharacters - part.start, animateReveal, allowTableExport,
                        externalPreviews, onRequestExternalPreview, allowedExternalRefKeys,
                    )
                } else {
                    if (generating || doc.end > visibleCharacters) {
                        PendingDocument(p)
                    } else {
                        val code = remember(source, doc) { doc.revealed(source, doc.end) }
                        if (code.isNotBlank()) {
                            DocumentPreview(p, doc.format, code, partIndex = documentPart, offset = doc.start)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AssistantMarkdownBody(
    p: Palette,
    part: MessagePart,
    visibleCharacters: Int,
    animateReveal: Boolean,
    allowTableExport: Boolean,
    externalPreviews: Map<String, ExternalIssuePreviewData>,
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)?,
    allowedExternalRefKeys: Set<String>,
) {
    val source = part.text
    val blocks = part.blocks
    val fences = part.fences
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
    val mermaid =
        if (complete && card == null && fence.isMermaid) {
            val code = fence.visibleCode(source, source.length)
            val parsed = remember(code) { parseMermaidDiagram(code) }
            (parsed as? MermaidParseResult.Parsed)?.let { code to it.diagram }
        } else {
            null
        }
    when {
        fence.language == "hermes-file" && LocalPhoneApi.current != null -> {
            if (complete) OfficeAttachment(fence.visibleCode(source, source.length).trim())
        }
        card != null -> AssistantCardView(p, card)
        mermaid != null -> MermaidDiagramCard(p = p, diagram = mermaid.second, rawCode = mermaid.first)
        else -> {
            val code = fence.visibleCode(source, visibleEnd)
            AssistantFencedCode(p, fence.language, code, streaming = !complete)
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
