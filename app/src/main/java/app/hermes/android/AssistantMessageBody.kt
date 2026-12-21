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
import java.time.ZoneId

private class MessagePart(
    val start: Int,
    val text: String,
    val blocks: List<AssistantRichBlock>,
    val fences: List<AssistantCodeFence>,
    val document: MessageDocument?,
)

private fun messageParts(
    source: String,
    stream: StreamingMarkdown?,
): List<MessagePart> {
    stream?.append(source)?.let { return listOf(MessagePart(0, source, it, emptyList(), null)) }
    val parsed = assistantMarkdownParser.parse(source)
    val docs = messageDocuments(source, parsed)
    val parts = mutableListOf<MessagePart>()
    var start = 0
    fun addMarkdown(end: Int) {
        val text = source.substring(start, end)
        if (text.isBlank()) return
        val tree = if (docs.isEmpty()) parsed else assistantMarkdownParser.parse(text)
        val blocks = assistantRichBlocks(text, tree)
        if (docs.isEmpty()) stream?.record(source, tree, blocks)
        parts += MessagePart(start, text, blocks, assistantCodeFences(text, tree), null)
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
    calendarActions: Boolean = false,
    externalPreviews: Map<String, ExternalIssuePreviewData> = emptyMap(),
    onRequestExternalPreview: ((ExternalPreviewRef) -> Unit)? = null,
) {
    if (visibleCharacters >= source.length && remember(source) { source.startsWithCalendar() }) {
        val localZone = ZoneId.systemDefault()
        val bareCalendar = remember(source, localZone) { parseReplyCalendar(source, localZone) }
        if (bareCalendar != null) {
            ReplyCalendarCard(p, bareCalendar, source, localZone, calendarActions)
            return
        }
    }
    val stream = if (generating) remember { StreamingMarkdown() } else null
    val parts = remember(source, stream) { messageParts(source, stream) }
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
                        p,
                        part,
                        visibleCharacters - part.start,
                        animateReveal,
                        allowTableExport,
                        externalPreviews,
                        onRequestExternalPreview,
                        allowedExternalRefKeys,
                        calendarActions,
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
    calendarActions: Boolean,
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
                    RevealedBlock(animateReveal && fence.start >= initialEnd) {
                        FenceOrCard(p, fence, source, visibleEnd, calendarActions, part.start)
                    }
                }
                fenceIndex++
            } else if (block != null) {
                if (block.start >= visibleEnd) break
                key(block.start) {
                    // A later definition can change even the first paragraph. Compare the freshly
                    // parsed block, then keep the original runs if all their content still agrees.
                    val parsed = remember(block) { block }
                    val sourceOffset = part.start
                    val cutoff = minOf(visibleEnd, parsed.end)
                    val partialSource = source.takeIf { cutoff < parsed.end }
                    val linksReady =
                        visibleEnd == source.length &&
                            parsed.runs.any { it.style.url != null || "://" in it.text }
                    val hasRefs = parsed.externalRefs.isNotEmpty()
                    val previews = if (hasRefs) externalPreviews else emptyMap()
                    val request = onRequestExternalPreview.takeIf { hasRefs }
                    val allowed = allowedExternalRefKeys.takeIf { hasRefs }
                    RevealedBlock(animateReveal && block.start >= initialEnd) {
                        AssistantProseBlock(
                            p = p,
                            block = parsed,
                            sourceOffset = sourceOffset,
                            partialSource = partialSource,
                            visible = cutoff,
                            linksReady = linksReady,
                            allowTableExport = allowTableExport,
                            externalPreviews = previews,
                            onRequestExternalPreview = request,
                            allowedExternalRefKeys = allowed,
                        )
                    }
                }
                blockIndex++
            }
        }
    }
}

/** Keep each unchanged block's entrance modifier out of subsequent reveal frames. */
@Composable
private fun RevealedBlock(
    enter: Boolean,
    content: @Composable () -> Unit,
) {
    if (enter) {
        Box(Modifier.fillMaxWidth().hermesEnter(true, HermesMotion.REVEAL_MS, HermesMotion.revealRise)) { content() }
    } else {
        content()
    }
}

/** 带卡片标签、结束围栏已到齐的代码块显示成卡片；其余仍是代码块，包括流式中还没写完的。 */
@Composable
private fun FenceOrCard(
    p: Palette,
    fence: AssistantCodeFence,
    source: String,
    visibleEnd: Int,
    calendarActions: Boolean,
    sourceOffset: Int,
) {
    val complete = fence.closed && fence.endExclusive <= visibleEnd
    val raw = remember(source, fence, minOf(visibleEnd, fence.endExclusive)) {
        fence.visibleCode(source, visibleEnd)
    }
    if (complete) {
        val localZone = ZoneId.systemDefault()
        val calendar = remember(fence.language, raw, localZone) { calendarFence(fence.language, raw, localZone) }
        if (calendar != null) {
            ReplyCalendarCard(p, calendar, raw, localZone, calendarActions)
            return
        }
    }
    val card = remember(complete, fence.language, raw) {
        if (complete) parseAssistantCard(fence.language, raw) else null
    }
    val mermaid =
        if (complete && card == null && fence.isMermaid) {
            val parsed = remember(raw) { parseMermaidDiagram(raw) }
            (parsed as? MermaidParseResult.Parsed)?.let { raw to it.diagram }
        } else {
            null
        }
    when {
        // Render validated files once below the turn, including those recovered
        // from successful tool results when a fence is broken or missing.
        fence.language == "hermes-file" && LocalPhoneApi.current != null -> Unit
        card != null -> AssistantCardView(p, card)
        mermaid != null -> MermaidDiagramCard(p = p, diagram = mermaid.second, rawCode = mermaid.first)
        else -> {
            AssistantFencedCode(p, fence.language, raw, streaming = !complete, readingStart = sourceOffset + fence.start)
        }
    }
}

@Composable
internal fun AssistantFencedCode(
    p: Palette,
    language: String,
    code: String,
    streaming: Boolean = false,
    readingStart: Int? = null,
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
        val readingText = rememberReadingText(readingStart)
        Text(
            text = highlighted,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 14.dp)
                    .then(readingText?.modifier ?: Modifier),
            onTextLayout = readingText?.onLayout ?: {},
            color = syntaxColors.plain,
            style = HermesCodeTextStyle,
            softWrap = false,
        )
    }
}

internal fun copyCode(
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
