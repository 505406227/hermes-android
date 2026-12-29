package app.hermes.android

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.Display

internal fun guideTapGesture(
    x: Int,
    y: Int,
): GestureDescription {
    // Android rounds each coordinate. Adding a half pixel could move the hit beyond the selection.
    val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
    return GestureDescription
        .Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
        .build()
}

internal fun guideDoubleTapGesture(
    x: Int,
    y: Int,
): GestureDescription {
    val first = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
    val second = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
    return GestureDescription
        .Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(GestureDescription.StrokeDescription(first, 0L, 50L))
        .addStroke(GestureDescription.StrokeDescription(second, 110L, 50L))
        .build()
}

internal fun guideLongPressGesture(
    x: Int,
    y: Int,
    durationMs: Long = 650L,
): GestureDescription {
    val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
    return GestureDescription
        .Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(500L, 2000L)))
        .build()
}

internal fun guideSwipeGesture(
    fromX: Int,
    fromY: Int,
    toX: Int,
    toY: Int,
    durationMs: Long = 320L,
): GestureDescription {
    val path =
        Path().apply {
            moveTo(fromX.toFloat(), fromY.toFloat())
            lineTo(toX.toFloat(), toY.toFloat())
        }
    return GestureDescription
        .Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(120L, 1200L)))
        .build()
}

internal fun guideDragStartGesture(
    fromX: Int,
    fromY: Int,
    holdMs: Long = 200L,
): Pair<GestureDescription, GestureDescription.StrokeDescription> {
    val startPath = Path().apply { moveTo(fromX.toFloat(), fromY.toFloat()) }
    val holdStroke = GestureDescription.StrokeDescription(startPath, 0L, holdMs.coerceIn(1L, 1000L), true)
    val gesture =
        GestureDescription
            .Builder()
            .setDisplayId(Display.DEFAULT_DISPLAY)
            .addStroke(holdStroke)
            .build()
    return gesture to holdStroke
}

internal fun guideDragContinueGesture(
    holdStroke: GestureDescription.StrokeDescription,
    fromX: Int,
    fromY: Int,
    toX: Int,
    toY: Int,
    durationMs: Long = 520L,
): GestureDescription {
    val moveMs = durationMs.coerceIn(220L, 2000L)
    val movePath =
        Path().apply {
            moveTo(fromX.toFloat(), fromY.toFloat())
            lineTo(toX.toFloat(), toY.toFloat())
        }
    val moveStroke = holdStroke.continueStroke(movePath, 0L, moveMs, false)
    return GestureDescription
        .Builder()
        .setDisplayId(Display.DEFAULT_DISPLAY)
        .addStroke(moveStroke)
        .build()
}
