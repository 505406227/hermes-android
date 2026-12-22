package app.hermes.android

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
internal data class ExternalPreviewBundle(
    val previews: Map<String, ExternalIssuePreviewData>,
    val onRequest: ((ExternalPreviewRef) -> Unit)?,
    val allowedKeys: Set<String>?,
)

@Composable
internal fun AssistantProseBlock(
    p: Palette,
    block: AssistantRichBlock,
    partialSource: String?,
    visible: Int,
    linksReady: Boolean,
    allowTableExport: Boolean,
    sourceOffset: Int = 0,
    previewBundle: ExternalPreviewBundle? = null,
) {
    block.table?.let {
        Column {
            AssistantTableView(p, it, block, visible)
            if (allowTableExport && visible >= block.end) {
                ExportDocument("", it)
            }
        }
        return
    }
    if (block.divider) {
        if (visible >= block.end) HorizontalDivider(Modifier.padding(vertical = 4.dp), color = p.line)
        return
    }
    if (block.mathBlock != null) {
        val visibleExpr =
            remember(block, partialSource, visible) {
                if (partialSource == null) {
                    block.mathBlock
                } else {
                    val raw = partialSource.substring(block.start, visible)
                    parseStandaloneLatexBlock(raw)
                        ?: LatexBlockExpression(
                            rawLatex = raw,
                            closed = false,
                            result = LatexParseResult.Fallback(raw, LatexFallbackReason.Unclosed),
                        )
                }
            }
        LatexBlockCard(p = p, expression = visibleExpr)
        return
    }

    var page by remember { mutableStateOf<String?>(null) }
    // A single unstyled paragraph needs the same selectable Text and reading anchor,
    // but no span builder, list layout, image column or link handler.
    if (page == null && block.plainSource && !block.hasLinks && block.heading == 0 && !block.quoted && block.listDepth == 0) {
        val plain = block.runs.single().text
        val readingText = rememberReadingText(sourceOffset + block.start)
        Text(
            text = if (partialSource == null) plain else partialSource.substring(block.start, visible),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(top = if (block.start == 0) 0.dp else 3.dp)
                    .then(readingText?.modifier ?: Modifier),
            onTextLayout = readingText?.onLayout ?: {},
            color = p.ink,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.Normal,
            lineHeight = 24.sp,
        )
        return
    }
    val context = LocalContext.current
    val openExternalUrl: (String) -> Unit =
        remember(context) {
            { url ->
                val address = browserUrl(url)
                if (address == null) {
                    Toast.makeText(context, "无法打开此链接", Toast.LENGTH_SHORT).show()
                } else {
                    page = address
                }
            }
        }

    val imagesReady = visible >= block.end && block.images.isNotEmpty()
    if (block.standaloneImageOnly && imagesReady) {
        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            block.images.forEach { image ->
                AssistantSafeImageCard(p = p, image = image, onOpenBrowser = openExternalUrl)
            }
            page?.let { WebsitePreview(p, it) { page = null } }
        }
        return
    }

    val incrementalRuns = remember(block.start) { IncrementalProseRuns() }
    val runs =
        if (partialSource == null) {
            block.runs
        } else if (!block.plainSource) {
            // A receipt can extend the unread suffix without changing the text on screen.
            val fragment = partialSource.substring(block.lineStart, visible)
            remember(fragment) { incrementalRuns.runsFor(fragment) }
        } else {
            remember(block, partialSource, visible) { block.visibleRuns(partialSource, visible) }
        }
    if (runs.isEmpty() && !imagesReady) return
    val fontSize =
        when (block.heading) {
            0 -> 15.5.sp
            1 -> 21.sp
            2 -> 18.sp
            else -> 16.5.sp
        }
    val incrementalText = remember(block.start) { IncrementalAnnotatedText() }
    val text =
        remember(runs, p, linksReady, fontSize, openExternalUrl) {
            incrementalText.build(runs, p, linksReady, fontSize, openExternalUrl)
        }
    val quoted =
        if (block.quoted) {
            Modifier
                .drawBehind {
                    val stroke = 2.dp.toPx()
                    val x = if (layoutDirection == LayoutDirection.Ltr) stroke / 2 else size.width - stroke / 2
                    drawLine(p.line, Offset(x, 0f), Offset(x, size.height), stroke)
                }.padding(start = 10.dp)
        } else {
            Modifier
        }
    val indent = (block.listDepth - 1).coerceIn(0, 4) * 14
    val top =
        when {
            block.start == 0 -> 0
            block.heading > 0 -> 6
            block.listDepth > 0 || block.quoted -> 0
            else -> 3
        }
    val taskChecked = block.taskChecked
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (runs.isNotEmpty()) {
            val rowSemantics =
                if (taskChecked != null) {
                    Modifier.semantics { stateDescription = if (taskChecked) "已完成" else "未完成" }
                } else {
                    Modifier
                }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = indent.dp, top = top.dp)
                    .then(quoted)
                    .then(rowSemantics),
                verticalAlignment = Alignment.Top,
            ) {
                if (block.listDepth > 0) {
                    if (taskChecked != null) {
                        ReadOnlyTaskCheckbox(checked = taskChecked, modifier = Modifier.padding(top = 3.dp, end = 8.dp))
                    } else {
                        Text(
                            block.marker ?: " ",
                            color = p.ink2,
                            modifier = Modifier.padding(end = 6.dp),
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                        )
                    }
                }
                val readingText = rememberReadingText(sourceOffset + block.start)
                Text(
                    text = text,
                    modifier =
                        Modifier
                            .weight(1f)
                            .then(if (block.heading > 0) Modifier.semantics { heading() } else Modifier)
                            .then(readingText?.modifier ?: Modifier),
                    onTextLayout = readingText?.onLayout ?: {},
                    color =
                        when {
                            taskChecked == true -> p.ink2
                            block.quoted -> p.ink2
                            else -> p.ink
                        },
                    fontSize = fontSize,
                    fontWeight = if (block.heading > 0) FontWeight.SemiBold else FontWeight.Normal,
                    lineHeight =
                        when (block.heading) {
                            0 -> 24.sp
                            1 -> 28.sp
                            else -> 25.sp
                        },
                )
            }
        }
        if (imagesReady) {
            block.images.forEach { image ->
                AssistantSafeImageCard(p = p, image = image, onOpenBrowser = openExternalUrl)
            }
        }
        page?.let { WebsitePreview(p, it) { page = null } }
        val refsReady = visible >= block.end && block.externalRefs.isNotEmpty()
        if (refsReady) {
            val allowedExternalRefKeys = previewBundle?.allowedKeys
            val externalPreviews = previewBundle?.previews.orEmpty()
            val onRequestExternalPreview = previewBundle?.onRequest
            val activeRefs =
                remember(block.externalRefs, allowedExternalRefKeys) {
                    if (allowedExternalRefKeys == null) {
                        block.externalRefs.take(EXTERNAL_PREVIEW_MAX_PER_MESSAGE)
                    } else {
                        block.externalRefs.filter { it.cacheKey in allowedExternalRefKeys }
                    }
                }
            if (activeRefs.isNotEmpty() && onRequestExternalPreview != null) {
                LaunchedEffect(activeRefs, onRequestExternalPreview) {
                    activeRefs.forEach { ref ->
                        if (lookupExternalPreview(ref, externalPreviews) == null) {
                            onRequestExternalPreview(ref)
                        }
                    }
                }
            }
            activeRefs.forEach { ref ->
                val resolved = lookupExternalPreview(ref, externalPreviews)
                if (resolved != null) {
                    ExternalIssuePreviewPill(
                        data = resolved,
                        onOpenBrowser = openExternalUrl,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReadOnlyTaskCheckbox(
    checked: Boolean,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val shape = RoundedCornerShape(5.dp)
    Box(
        modifier =
            modifier
                .size(18.dp)
                .clip(shape)
                .then(
                    if (checked) {
                        Modifier.background(semantic.success, shape)
                    } else {
                        Modifier.border(1.5.dp, scheme.outline, shape)
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) {
            Text(
                text = "✓",
                color = semantic.onSuccess,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 12.sp,
            )
        }
    }
}

/**
 * Zero-network Markdown image card: never fetches third-party URLs.
 * Valid HTTPS URLs open in the feed on tap.
 * non-HTTPS and host-file schemes render a neutral non-clickable blocked chip.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AssistantSafeImageCard(
    p: Palette,
    image: AssistantMarkdownImage,
    onOpenBrowser: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    image.inlineFormat?.let { format ->
        DocumentPreview(p, format, image.rawUrl, title = image.alt.ifBlank { format.label })
        return
    }
    val safeUrl = image.safeHttpsUrl
    if (safeUrl == null || image.blocked) {
        val chipShape = RoundedCornerShape(12.dp)
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(chipShape)
                    .background(scheme.surfaceContainerHighest, chipShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_attach_photo),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = p.ink2,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                if (image.alt.isNotBlank()) {
                    Text(
                        text = image.alt,
                        color = p.ink,
                        style = typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "已拦截非安全图片链接",
                    color = p.ink2,
                    style = typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        return
    }

    val cardShape = RoundedCornerShape(16.dp)
    val title = image.alt.ifBlank { image.displayDomain ?: "图片链接" }
    val subtitle = image.displayDomain?.takeIf { image.alt.isNotBlank() }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(cardShape)
                .background(scheme.surfaceContainerLow, cardShape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(scheme.secondaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_attach_photo),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = scheme.onSecondaryContainer,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                color = p.ink,
                style = typography.titleSmallEmphasized,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    color = p.ink2,
                    style = typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        FilledTonalButton(
            onClick = { onOpenBrowser(safeUrl) },
            modifier =
                Modifier
                    .heightIn(min = 48.dp)
                    .semantics {
                        role = Role.Button
                        contentDescription = "在浏览器中打开图片链接 $title"
                    },
        ) {
            Text("打开", style = typography.labelLarge)
        }
    }
}

/**
 * Incrementally caches the built [AnnotatedString] prefix for unchanged leading runs of a single
 * streaming paragraph so earlier inline LaTeX formulas, URLs, and spans are formatted once instead
 * of on every 16ms reveal frame.
 */
internal class IncrementalAnnotatedText {
    private var lastRuns: List<AssistantRun> = emptyList()
    private var lastPalette: Palette? = null
    private var lastLinksReady: Boolean = false
    private var lastFontSize: TextUnit = TextUnit.Unspecified
    private var lastOpen: ((String) -> Unit)? = null
    private var prefixCount: Int = 0
    private var prefixAnnotated: AnnotatedString = AnnotatedString("")
    private var lastAnnotated: AnnotatedString = AnnotatedString("")

    internal var exactHits: Int = 0
        private set
    internal var prefixReuseHits: Int = 0
        private set
    internal var fullBuilds: Int = 0
        private set

    fun build(
        runs: List<AssistantRun>,
        p: Palette,
        linksReady: Boolean,
        baseFontSize: TextUnit,
        open: (String) -> Unit,
    ): AnnotatedString {
        val sameConfig =
            lastPalette == p &&
                lastLinksReady == linksReady &&
                lastFontSize == baseFontSize &&
                lastOpen === open
        if (sameConfig && runs == lastRuns) {
            exactHits++
            return lastAnnotated
        }
        if (sameConfig && lastRuns.isNotEmpty() && runs.size > lastRuns.size && sharesRunPrefix(runs, lastRuns, lastRuns.size)) {
            val built =
                buildAnnotatedString {
                    append(lastAnnotated)
                    appendAssistantRuns(runs, lastRuns.size, runs.size, p, linksReady, baseFontSize, open)
                }
            prefixReuseHits++
            updateCache(runs, p, linksReady, baseFontSize, open, built, sameConfig = true)
            return built
        }
        if (sameConfig && prefixCount > 0 && runs.size >= prefixCount && sharesRunPrefix(runs, lastRuns, prefixCount)) {
            val built =
                buildAnnotatedString {
                    append(prefixAnnotated)
                    appendAssistantRuns(runs, prefixCount, runs.size, p, linksReady, baseFontSize, open)
                }
            prefixReuseHits++
            updateCache(runs, p, linksReady, baseFontSize, open, built, sameConfig = true)
            return built
        }
        fullBuilds++
        val built = assistantAnnotatedText(runs, p, linksReady, baseFontSize, open)
        updateCache(runs, p, linksReady, baseFontSize, open, built, sameConfig = sameConfig)
        return built
    }

    private fun updateCache(
        runs: List<AssistantRun>,
        p: Palette,
        linksReady: Boolean,
        baseFontSize: TextUnit,
        open: (String) -> Unit,
        built: AnnotatedString,
        sameConfig: Boolean,
    ) {
        val nextPrefixCount = (runs.size - 1).coerceAtLeast(0)
        if (nextPrefixCount == 0) {
            prefixCount = 0
            prefixAnnotated = AnnotatedString("")
        } else if (sameConfig && prefixCount > 0 && nextPrefixCount >= prefixCount && sharesRunPrefix(runs, lastRuns, prefixCount)) {
            if (nextPrefixCount > prefixCount) {
                prefixAnnotated =
                    buildAnnotatedString {
                        append(prefixAnnotated)
                        appendAssistantRuns(runs, prefixCount, nextPrefixCount, p, linksReady, baseFontSize, open)
                    }
                prefixCount = nextPrefixCount
            }
        } else {
            prefixAnnotated =
                buildAnnotatedString {
                    appendAssistantRuns(runs, 0, nextPrefixCount, p, linksReady, baseFontSize, open)
                }
            prefixCount = nextPrefixCount
        }
        lastRuns = runs
        lastPalette = p
        lastLinksReady = linksReady
        lastFontSize = baseFontSize
        lastOpen = open
        lastAnnotated = built
    }
}

private fun sharesRunPrefix(
    current: List<AssistantRun>,
    previous: List<AssistantRun>,
    count: Int,
): Boolean {
    if (current.size < count || previous.size < count) return false
    for (i in 0 until count) {
        if (current[i] != previous[i]) return false
    }
    return true
}

internal fun assistantAnnotatedText(
    runs: List<AssistantRun>,
    p: Palette,
    linksReady: Boolean,
    open: (String) -> Unit,
) = assistantAnnotatedText(runs, p, linksReady, 15.5.sp, open)

internal fun assistantAnnotatedText(
    runs: List<AssistantRun>,
    p: Palette,
    linksReady: Boolean,
    baseFontSize: TextUnit,
    open: (String) -> Unit,
) = buildAnnotatedString {
    appendAssistantRuns(runs, 0, runs.size, p, linksReady, baseFontSize, open)
}

private fun AnnotatedString.Builder.appendAssistantRuns(
    runs: List<AssistantRun>,
    fromIndex: Int,
    toIndex: Int,
    p: Palette,
    linksReady: Boolean,
    baseFontSize: TextUnit,
    open: (String) -> Unit,
) {
    val plain = AssistantInlineStyle()
    for (index in fromIndex until toIndex) {
        val (text, style) = runs[index]
        // Unstyled runs inherit Text's appearance. Avoid a redundant Android span for each one.
        if (style == plain && (!linksReady || "://" !in text) && '$' !in text && "\\(" !in text) {
            append(text)
            continue
        }
        val decoration =
            when {
                style.strikethrough -> TextDecoration.LineThrough
                else -> null
            }
        val font =
            SpanStyle(
                color = if (style.strikethrough && style.url == null) p.ink2 else Color.Unspecified,
                fontWeight = FontWeight.Bold.takeIf { style.strong },
                fontStyle = FontStyle.Italic.takeIf { style.emphasis },
                fontFamily = FontFamily.Monospace.takeIf { style.code },
                background = if (style.code) p.field else Color.Unspecified,
                textDecoration = decoration,
            )
        val url = style.url
        withStyle(font) {
            if (url != null && linksReady) {
                val combinedDecoration =
                    if (style.strikethrough) {
                        TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
                    } else {
                        TextDecoration.Underline
                    }
                val linkStyle = TextLinkStyles(SpanStyle(color = p.accent, textDecoration = combinedDecoration))
                withLink(LinkAnnotation.Url(url, linkStyle) { open(url) }) { append(text) }
            } else if (linksReady && !style.code && url == null && text.contains("://")) {
                var start = 0
                for (match in plainHttpsUrlRegex.findAll(text)) {
                    val label = match.value.trimEnd('.', ',', ';', '!', '?')
                    val safe = browserUrl(label) ?: continue
                    append(text.substring(start, match.range.first))
                    val linkStyle = TextLinkStyles(SpanStyle(color = p.accent, textDecoration = TextDecoration.Underline))
                    withLink(LinkAnnotation.Url(safe, linkStyle) { open(safe) }) { append(label) }
                    start = match.range.first + label.length
                }
                append(text.substring(start))
            } else if (!style.code && url == null && ('$' in text || "\\(" in text)) {
                val segments = splitInlineLatexSegments(text)
                for (segment in segments) {
                    when (segment) {
                        is InlineMathSegment.Plain -> append(segment.text)
                        is InlineMathSegment.Math -> appendInlineLatex(segment, p, baseFontSize)
                    }
                }
            } else {
                append(text)
            }
        }
    }
}
