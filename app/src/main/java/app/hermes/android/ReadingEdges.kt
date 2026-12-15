package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp

// The viewport ends on the midlines of the two floating controls. The resting rows
// are padded by the same distance, so both the first and last row are fully tappable.
internal val FeedTopOverlap = 34.dp
internal val FeedBottomOverlap = 37.dp

internal class ReadingLayer(val layer: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Zero)
}

internal val LocalReadingLayer = staticCompositionLocalOf<ReadingLayer?> { null }

@Composable
internal fun rememberReadingLayer(): ReadingLayer {
    val layer = rememberGraphicsLayer()
    return remember(layer) { ReadingLayer(layer) }
}

internal fun Modifier.underNavigation() = layout { measurable, constraints ->
    val top = FeedTopOverlap.roundToPx()
    val extra = top + FeedBottomOverlap.roundToPx()
    val child = measurable.measure(constraints.copy(
        minHeight = constraints.minHeight + extra,
        maxHeight = constraints.maxHeight + extra,
    ))
    layout(child.width, child.height - extra) { child.place(0, -top) }
}

/** Record only the scrolling surface, never the controls that will sample it. No bitmap copies. */
internal fun Modifier.recordReadingLayer(source: ReadingLayer?): Modifier {
    if (source == null) return this
    return onGloballyPositioned { source.origin = it.positionInRoot() }.drawWithContent {
        source.layer.record { this@drawWithContent.drawContent() }
        drawLayer(source.layer)
    }
}

internal fun Modifier.fadeReadingEdges(): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithCache {
        val h = size.height.coerceAtLeast(1f)
        val t = (FeedTopOverlap.toPx() / h).coerceAtMost(.45f)
        val b = (FeedBottomOverlap.toPx() / h).coerceAtMost(.45f)
        val mask = Brush.verticalGradient(
            0f to Color.Transparent, t * .37f to Color.Black.copy(.18f),
            t * .78f to Color.Black.copy(.85f), t to Color.Black,
            1f - b to Color.Black, 1f - b * .78f to Color.Black.copy(.85f),
            1f - b * .37f to Color.Black.copy(.18f), 1f to Color.Transparent,
        )
        onDrawWithContent {
            drawContent()
            drawRect(mask, blendMode = BlendMode.DstIn)
        }
    }
