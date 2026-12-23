package app.hermes.android

import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperKind
import java.security.MessageDigest
import kotlin.math.roundToInt

internal val wallKey = Regex("[0-9a-f]{64}")

internal fun imageDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun HermesThemePackSpec.shows(area: HermesWallpaperArea): Boolean =
    wallpaperKind != HermesWallpaperKind.Plain && wallpaperAreas.isEnabled(area)

internal fun HermesThemePackSpec.readingSummary(): String = "字号${readingSize.label} · ${wallpaperKind.label}"

internal data class WallCrop(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

/** Center-crop in source pixels. The chosen X and Y are fractions of the movable margins. */
internal fun wallCrop(
    width: Int,
    height: Int,
    targetWidth: Int,
    targetHeight: Int,
    style: HermesThemePackSpec,
): WallCrop {
    require(minOf(width, height, targetWidth, targetHeight) > 0)
    val scale = minOf(width.toDouble() / targetWidth, height.toDouble() / targetHeight) * 100 / style.wallpaperZoomPercent
    val w = (scale * targetWidth).roundToInt().coerceIn(1, width)
    val h = (scale * targetHeight).roundToInt().coerceIn(1, height)
    return WallCrop(
        ((width - w) * style.wallpaperFocusLeftPercent / 100.0).roundToInt(),
        (
            (height - h) * style.wallpaperFocusTopPercent /
                100.0
        ).roundToInt(),
        w,
        h,
    )
}
