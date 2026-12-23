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
        ((width - w) * style.wallpaperFocusLeftPercent / 100.0).roundToInt().coerceIn(0, width - w),
        ((height - h) * style.wallpaperFocusTopPercent / 100.0).roundToInt().coerceIn(0, height - h),
        w,
        h,
    )
}

/**
 * Switches wallpaper mode without discarding photo tuning parameters or a remembered photo digest.
 * Returns `null` only when [target] is [HermesWallpaperKind.Photo] and no valid photo digest exists yet.
 */
internal fun switchWallpaperKind(
    current: HermesThemePackSpec,
    target: HermesWallpaperKind,
    rememberedPhotoSha256: String?,
): HermesThemePackSpec? =
    when (target) {
        HermesWallpaperKind.Photo -> {
            val digest = rememberedPhotoSha256?.takeIf(wallKey::matches) ?: current.wallpaperSha256?.takeIf(wallKey::matches)
            digest?.let { current.copy(wallpaperKind = HermesWallpaperKind.Photo, wallpaperSha256 = it) }
        }
        HermesWallpaperKind.Plain,
        HermesWallpaperKind.Mist,
        -> current.copy(wallpaperKind = target, wallpaperSha256 = null)
    }
