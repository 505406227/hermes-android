package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

internal data class ComposerViewport(
    val height: Dp,
    val inline: Boolean,
    val lines: Int,
    val dockLimit: Dp,
)

/** The available height already excludes the keyboard, system insets and any toolbar. */
internal fun composerViewport(
    available: Dp,
    lineHeight: Dp,
    dock: Dp,
    needsAnswer: Boolean,
    compact: Boolean,
    recording: Boolean,
    modelPickerOpen: Boolean = false,
): ComposerViewport {
    val height = if (available == Dp.Infinity) 800.dp else available.coerceAtLeast(0.dp)
    val inline =
        // Compact mode removes the model anchor. During a search the popup owns
        // the IME, so removing the anchor would destroy the focused window and
        // silently clear the query. Resume compact layout after it is dismissed.
        !recording && !modelPickerOpen && (compact || height < 290.dp || lineHeight >= 32.dp && height < 420.dp)
    val bar = if (inline) 10.dp else 66.dp
    val line = lineHeight.coerceAtLeast(22.dp)
    val field = if (inline) maxOf(56.dp, line + bar) else maxOf(110.dp, line + bar)
    val reserved = if (needsAnswer) maxOf(104.dp, height * .47f) else maxOf(60.dp, height * .40f)
    val pickerFloor = minOf(84.dp, (height - field).coerceAtLeast(0.dp))
    val dockLimit = maxOf(pickerFloor, height - field - 48.dp - if (needsAnswer) 96.dp else 60.dp)
    val picker = minOf(dockLimit, dock)
    val minimum = field + 48.dp + picker
    val limit = maxOf(minimum, height - reserved).coerceAtMost(height)
    val maxLines =
        when {
            height < 220.dp -> 1
            inline -> 2
            isShortLandscapeWindow(height.value) -> 3
            else -> 6
        }
    val lines = ((limit - picker - 48.dp - bar) / line).toInt().coerceIn(1, maxLines)
    return ComposerViewport(limit, inline, lines, dockLimit)
}

/** Measure the editor and picker first. Only the optional controls scroll in the remaining space. */
@Composable
internal fun ComposerViewportLayout(
    viewport: ComposerViewport,
    priority: Any?,
    lastFile: String?,
    overlay: @Composable BoxScope.() -> Unit = {},
    details: @Composable (Dp) -> Unit,
    editor: @Composable () -> Unit,
) {
    Box(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().heightIn(max = viewport.height)) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                val scroll = rememberScrollState()
                val ink = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .62f)
                val limit = maxHeight
                LaunchedEffect(priority, lastFile) {
                    if (priority == null && lastFile == null) return@LaunchedEffect
                    withFrameNanos { }
                    if (!scroll.isScrollInProgress && scroll.maxValue != Int.MAX_VALUE) {
                        scroll.scrollTo(if (priority != null) 0 else scroll.maxValue)
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .testTag("composer-details")
                        .drawWithContent {
                            drawContent()
                            val extent = scroll.maxValue
                            if (extent in 1 until Int.MAX_VALUE && size.height > 0f) {
                                val width = 2.dp.toPx()
                                val x =
                                    if (layoutDirection ==
                                        LayoutDirection.Ltr
                                    ) {
                                        size.width - width
                                    } else {
                                        0f
                                    }
                                val bar =
                                    (size.height * size.height / (size.height + extent))
                                        .coerceAtLeast(14.dp.toPx())
                                        .coerceAtMost(size.height)
                                val y = (size.height - bar) * scroll.value / extent
                                drawRoundRect(
                                    ink,
                                    Offset(x, y),
                                    Size(width, bar),
                                    CornerRadius(width),
                                )
                            }
                        }.verticalScroll(scroll),
                ) { details(limit) }
            }
            editor()
        }
        overlay()
    }
}
