package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import com.caverock.androidsvg.RenderOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Only the local, sanitized payload is available here. Never open a URL or a file for a cover. */
private sealed interface ArtifactCover {
    class Table(
        val cells: List<List<String>>,
    ) : ArtifactCover

    class Chart(
        val image: ImageBitmap,
    ) : ArtifactCover

    class Flow(
        val diagram: MermaidDiagram.Flowchart,
        val layout: MermaidFlowLayout,
    ) : ArtifactCover

    class Sequence(
        val diagram: MermaidDiagram.Sequence,
        val layout: MermaidSequenceLayout,
    ) : ArtifactCover

    data object Unavailable : ArtifactCover
}

internal fun libraryTableSample(item: SafeLibraryArtifact): List<List<String>>? {
    val table = libraryTable(item) ?: return null
    if (table.header.isEmpty()) return null
    return (listOf(table.header) + table.rows.take(3)).map { row ->
        row.take(4).map { cell ->
            cell
                .joinToString("") { it.text }
                .replace('\n', ' ')
                .replace('\r', ' ')
                .trim()
                .take(100)
        }
    }
}

private fun renderCover(
    item: SafeLibraryArtifact,
    ink: String?,
): ArtifactCover {
    if (item.previewOnly || item.payloadText.isBlank()) return ArtifactCover.Unavailable
    if (item.kind == LibraryArtifactKind.TABLE) {
        return libraryTableSample(item)?.let { ArtifactCover.Table(it) } ?: ArtifactCover.Unavailable
    }
    if (item.kind != LibraryArtifactKind.DIAGRAM) return ArtifactCover.Unavailable
    if (isSvgLibraryArtifact(item)) {
        val svg = parseAssistantSvg(sanitizeLibrarySvgPayload(item.payloadText), ink) ?: return ArtifactCover.Unavailable
        val bitmap = Bitmap.createBitmap(600, 360, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        svg.renderToCanvas(canvas, RenderOptions.create().viewPort(0f, 0f, 600f, 360f))
        return ArtifactCover.Chart(bitmap.asImageBitmap())
    }
    return when (val diagram = (parseMermaidDiagram(item.payloadText) as? MermaidParseResult.Parsed)?.diagram) {
        is MermaidDiagram.Flowchart -> ArtifactCover.Flow(diagram, layoutMermaidFlowchart(diagram))
        is MermaidDiagram.Sequence -> ArtifactCover.Sequence(diagram, layoutMermaidSequence(diagram))
        null -> ArtifactCover.Unavailable
    }
}

@Composable
internal fun LibraryCover(item: SafeLibraryArtifact) {
    val colors = MaterialTheme.colorScheme
    val night = colors.surface.luminance() < .5f
    val ink = if (night) "#%06X".format(colors.onSurface.toArgb() and 0xffffff) else null
    val visual = item.kind == LibraryArtifactKind.TABLE || item.kind == LibraryArtifactKind.DIAGRAM
    val cover =
        key(item, ink) {
            if (visual) {
                val state by produceState<ArtifactCover?>(null) {
                    value =
                        withContext(Dispatchers.Default) {
                            try {
                                renderCover(item, ink)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                ArtifactCover.Unavailable
                            }
                        }
                }
                state
            } else {
                ArtifactCover.Unavailable
            }
        }
    val shape = RoundedCornerShape(15.dp)
    Column(Modifier.fillMaxWidth().padding(start = 9.dp, top = 9.dp, end = 9.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val frame = Modifier.fillMaxWidth().clip(shape).background(colors.surfaceContainerLow)
        when (cover) {
            is ArtifactCover.Table -> TableCover(cover.cells, frame.testTag("cover-table-${item.id}"))
            is ArtifactCover.Chart ->
                Image(
                    cover.image,
                    "图表预览",
                    frame.height(116.dp).padding(5.dp).testTag("cover-svg-${item.id}"),
                )
            is ArtifactCover.Flow, is ArtifactCover.Sequence ->
                DiagramCover(cover, frame.height(116.dp).padding(3.dp).testTag("cover-graph-${item.id}"))
            null ->
                HermesShimmerBox(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(116.dp)
                            .semantics { contentDescription = "正在生成预览" },
                    shape = shape,
                )
            ArtifactCover.Unavailable -> {
                val excerpt =
                    when (item.kind) {
                        LibraryArtifactKind.TEXT -> item.payloadText.trim().take(300)
                        LibraryArtifactKind.LINK -> item.subtitle.ifBlank { item.safeHttpsUrl.orEmpty() }
                        else -> item.subtitle
                    }
                if (excerpt.isNotBlank() && excerpt != item.title) {
                    Text(
                        excerpt,
                        frame.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val isFilename =
                item.title.isNotBlank() &&
                    item.title.none(Char::isWhitespace) &&
                    item.title.substringAfterLast('.', "").length in 1..10 &&
                    item.title.indexOf('.') > 0
            Text(
                item.title,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = if (isFilename) 1 else 2,
                overflow = if (isFilename) TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
            )
            if (item.kept) AppIcon(AppIconName.Star, size = 16.dp, tint = colors.primary)
        }
    }
}

@Composable
private fun TableCover(
    cells: List<List<String>>,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(modifier) {
        // Allow all four short fields on compact phones. Reserve space for padding and scale with the text.
        val cellWidth = with(LocalDensity.current) { 48.sp.toDp() } + 10.dp
        val columns = minOf(cells.first().size, ((maxWidth - 20.dp) / cellWidth).toInt().coerceAtLeast(2))
        val numeric =
            (0 until columns).map { column ->
                cells.size > 1 &&
                    cells.drop(1).all { row ->
                        row
                            .getOrNull(column)
                            ?.trimStart { it.isWhitespace() || it in "+-−¥￥$€£" }
                            ?.firstOrNull()
                            ?.isDigit() == true
                    }
            }
        val isDark = colors.surface.luminance() < 0.5f
        Column {
            cells.forEachIndexed { row, data ->
                val bg =
                    when {
                        row == 0 -> colors.primaryContainer
                        row % 2 == 0 -> colors.surfaceContainerLow
                        isDark -> colors.surfaceContainer
                        else -> colors.surfaceContainerLowest
                    }
                Row(Modifier.fillMaxWidth().background(bg).padding(horizontal = 10.dp, vertical = 5.dp)) {
                    repeat(columns) { column ->
                        Text(
                            data.getOrNull(column).orEmpty(),
                            Modifier.weight(1f).padding(horizontal = 5.dp),
                            style = MaterialTheme.typography.bodySmall.tabular(),
                            color = if (row == 0) colors.onPrimaryContainer else colors.onSurface,
                            fontWeight = if (row == 0) FontWeight.SemiBold else FontWeight.Normal,
                            textAlign = if (numeric[column]) TextAlign.End else TextAlign.Start,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

private inline fun DrawScope.fitDiagram(
    w: Float,
    h: Float,
    draw: DrawScope.() -> Unit,
) {
    val factor = minOf(size.width / (w * density), size.height / (h * density))
    if (!factor.isFinite() || factor <= 0f) return
    val x = (size.width - w * density * factor) / 2
    val y = (size.height - h * density * factor) / 2
    withTransform({
        translate(x, y)
        scale(factor, factor, Offset.Zero)
    }) { draw() }
}

@Composable
private fun DiagramCover(
    cover: ArtifactCover,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val accent = LocalActionAccent.current
    val palette =
        remember(colors, semantic, accent) {
            resolveMermaidPalette(colors, semantic, accent, colors.surface.luminance() < .5f)
        }
    val measurer = rememberTextMeasurer()
    Canvas(modifier) {
        when (cover) {
            is ArtifactCover.Flow ->
                fitDiagram(cover.layout.widthDp, cover.layout.heightDp) {
                    drawMermaidFlowchart(cover.diagram, cover.layout, palette, measurer, compact = true)
                }
            is ArtifactCover.Sequence ->
                fitDiagram(cover.layout.widthDp, cover.layout.heightDp) {
                    drawMermaidSequence(cover.diagram, cover.layout, palette, measurer)
                }
            else -> Unit
        }
    }
}
