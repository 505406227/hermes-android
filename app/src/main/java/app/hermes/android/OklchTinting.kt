package app.hermes.android

import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Perceptual OKLCH color coordinates (Björn Ottosson's Oklab/OKLCH space).
 *
 * - [l]: perceptual lightness in `[0.0, 1.0]`
 * - [c]: chroma (`>= 0.0`)
 * - [h]: hue angle in degrees `[0.0, 360.0)`
 */
internal data class OklchColor(
    val l: Double,
    val c: Double,
    val h: Double,
)

private val HEX_6 = Regex("^#([0-9a-fA-F]{6})$")
private val HEX_8 = Regex("^#([0-9a-fA-F]{8})$")
private val HEX_3 = Regex("^#([0-9a-fA-F]{3})$")

/**
 * Parses `#RRGGBB`, `#AARRGGBB`, `#RRGGBBAA` (VS Code convention when [rgbaOrder] is true), or `#RGB`
 * into an opaque or alpha-bearing Android ARGB int without calling Android framework stubs.
 */
internal fun parseHexArgb(
    raw: String,
    rgbaOrder: Boolean = false,
): Int? {
    val trimmed = raw.trim()
    HEX_6.matchEntire(trimmed)?.let { match ->
        val rgb = match.groupValues[1].toInt(16)
        return (0xFF shl 24) or rgb
    }
    HEX_3.matchEntire(trimmed)?.let { match ->
        val digits = match.groupValues[1]
        val r = digits[0].digitToInt(16) * 17
        val g = digits[1].digitToInt(16) * 17
        val b = digits[2].digitToInt(16) * 17
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    HEX_8.matchEntire(trimmed)?.let { match ->
        val hex = match.groupValues[1]
        val v = hex.toLong(16)
        return if (rgbaOrder) {
            val r = ((v shr 24) and 0xFF).toInt()
            val g = ((v shr 16) and 0xFF).toInt()
            val b = ((v shr 8) and 0xFF).toInt()
            val a = (v and 0xFF).toInt()
            (a shl 24) or (r shl 16) or (g shl 8) or b
        } else {
            v.toInt()
        }
    }
    return null
}

/** Formats an ARGB integer as `#RRGGBB` uppercase. */
internal fun formatHexRgb(argb: Int): String =
    "#%06X".format(argb and 0x00FFFFFF)

/** Returns true if [raw] is a strict 6-digit `#RRGGBB` accent hex. */
internal fun isValidHexRgb(raw: String): Boolean = HEX_6.matches(raw.trim())

internal fun Int.toComposeColor(): Color = Color(this)

private fun srgbChannelToLinear(c: Double): Double =
    if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)

private fun linearChannelToSrgb(c: Double): Double {
    val clamped = c.coerceIn(0.0, 1.0)
    return if (clamped <= 0.0031308) {
        12.92 * clamped
    } else {
        1.055 * clamped.pow(1.0 / 2.4) - 0.055
    }
}

internal fun argbToOklch(argb: Int): OklchColor {
    val r = srgbChannelToLinear(((argb ushr 16) and 0xFF) / 255.0)
    val g = srgbChannelToLinear(((argb ushr 8) and 0xFF) / 255.0)
    val b = srgbChannelToLinear((argb and 0xFF) / 255.0)

    val l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b
    val m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b
    val s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b

    val lCube = cbrt(l)
    val mCube = cbrt(m)
    val sCube = cbrt(s)

    val okL = 0.2104542553 * lCube + 0.7936177850 * mCube - 0.0040720468 * sCube
    val okA = 1.9779984951 * lCube - 2.4285922050 * mCube + 0.4505937099 * sCube
    val okB = 0.0259040371 * lCube + 0.7827717662 * mCube - 0.8086757660 * sCube

    val chroma = sqrt(okA * okA + okB * okB)
    val hue =
        if (chroma < 1e-6) {
            0.0
        } else {
            ((atan2(okB, okA) * 180.0 / PI) + 360.0) % 360.0
        }
    return OklchColor(okL.coerceIn(0.0, 1.0), chroma, hue)
}

private fun oklchToLinearRgb(
    l: Double,
    c: Double,
    hDeg: Double,
): Triple<Double, Double, Double> {
    val rad = hDeg * PI / 180.0
    val a = c * cos(rad)
    val b = c * sin(rad)

    val lCube = l + 0.3963377774 * a + 0.2158037573 * b
    val mCube = l - 0.1055613458 * a - 0.0638541728 * b
    val sCube = l - 0.0894841775 * a - 1.2914855480 * b

    val lLin = lCube * lCube * lCube
    val mLin = mCube * mCube * mCube
    val sLin = sCube * sCube * sCube

    val r = +4.0767416621 * lLin - 3.3077115913 * mLin + 0.2309699292 * sLin
    val g = -1.2684380046 * lLin + 2.6097574011 * mLin - 0.3413193965 * sLin
    val bl = -0.0041960863 * lLin - 0.7034186147 * mLin + 1.7076147010 * sLin
    return Triple(r, g, bl)
}

private fun isInSrgbGamut(rgb: Triple<Double, Double, Double>): Boolean =
    rgb.first in -1e-5..1.00001 &&
        rgb.second in -1e-5..1.00001 &&
        rgb.third in -1e-5..1.00001

/**
 * Converts an [OklchColor] into an opaque sRGB ARGB int using binary-search chroma gamut mapping
 * so perceptual lightness [OklchColor.l] and hue [OklchColor.h] stay stable.
 */
internal fun oklchToArgb(
    oklch: OklchColor,
    alpha: Int = 0xFF,
): Int {
    val l = oklch.l.coerceIn(0.0, 1.0)
    val targetC = max(0.0, oklch.c)
    val h = ((oklch.h % 360.0) + 360.0) % 360.0

    var rgb = oklchToLinearRgb(l, targetC, h)
    if (!isInSrgbGamut(rgb)) {
        var lo = 0.0
        var hi = targetC
        repeat(16) {
            val mid = (lo + hi) * 0.5
            if (isInSrgbGamut(oklchToLinearRgb(l, mid, h))) {
                lo = mid
            } else {
                hi = mid
            }
        }
        rgb = oklchToLinearRgb(l, lo, h)
    }
    val r = (linearChannelToSrgb(rgb.first) * 255.0).roundToInt().coerceIn(0, 255)
    val g = (linearChannelToSrgb(rgb.second) * 255.0).roundToInt().coerceIn(0, 255)
    val b = (linearChannelToSrgb(rgb.third) * 255.0).roundToInt().coerceIn(0, 255)
    return ((alpha and 0xFF) shl 24) or (r shl 16) or (g shl 8) or b
}

/** WCAG 2.1 relative luminance in `[0.0, 1.0]`. */
internal fun relativeLuminance(argb: Int): Double {
    val r = srgbChannelToLinear(((argb ushr 16) and 0xFF) / 255.0)
    val g = srgbChannelToLinear(((argb ushr 8) and 0xFF) / 255.0)
    val b = srgbChannelToLinear((argb and 0xFF) / 255.0)
    return 0.2126 * r + 0.7152 * g + 0.0722 * b
}

/** WCAG 2.1 contrast ratio in `[1.0, 21.0]`. */
internal fun contrastRatio(
    foregroundArgb: Int,
    backgroundArgb: Int,
): Double {
    val l1 = relativeLuminance(foregroundArgb)
    val l2 = relativeLuminance(backgroundArgb)
    val lighter = max(l1, l2)
    val darker = min(l1, l2)
    return (lighter + 0.05) / (darker + 0.05)
}

/** Preserve soft dark ink when it is legible. Mid-gray surfaces sometimes need pure black. */
internal fun bestOnColor(backgroundArgb: Int): Int {
    val white = 0xFFFFFFFF.toInt()
    val dark = 0xFF111318.toInt()
    val preferred = if (contrastRatio(white, backgroundArgb) >= contrastRatio(dark, backgroundArgb)) white else dark
    if (contrastRatio(preferred, backgroundArgb) >= 4.5) return preferred
    val black = 0xFF000000.toInt()
    return if (contrastRatio(black, backgroundArgb) >= contrastRatio(white, backgroundArgb)) black else white
}

/** Ensures [foregroundArgb] meets [minContrast] against [backgroundArgb] by shifting OKLCH lightness. */
internal fun ensureContrast(
    foregroundArgb: Int,
    backgroundArgb: Int,
    minContrast: Double = 4.5,
): Int {
    if (contrastRatio(foregroundArgb, backgroundArgb) >= minContrast) return foregroundArgb
    val fg = argbToOklch(foregroundArgb)
    val moveLighter = contrastRatio(0xFFFFFFFF.toInt(), backgroundArgb) > contrastRatio(0xFF000000.toInt(), backgroundArgb)
    var lo = if (moveLighter) fg.l else 0.0
    var hi = if (moveLighter) 1.0 else fg.l
    var best = bestOnColor(backgroundArgb)
    repeat(16) {
        val mid = (lo + hi) * 0.5
        val candidate = oklchToArgb(fg.copy(l = mid))
        if (contrastRatio(candidate, backgroundArgb) >= minContrast) {
            best = candidate
            if (moveLighter) hi = mid else lo = mid
        } else {
            if (moveLighter) lo = mid else hi = mid
        }
    }
    return best
}

/** Alpha-blends [foregroundArgb] with opacity [alpha] over opaque [backgroundArgb]. */
internal fun compositeOverOpaque(
    foregroundArgb: Int,
    backgroundArgb: Int,
    alpha: Double,
): Int {
    val a = alpha.coerceIn(0.0, 1.0)
    val r = (((foregroundArgb ushr 16) and 0xFF) * a + ((backgroundArgb ushr 16) and 0xFF) * (1.0 - a)).roundToInt()
    val g = (((foregroundArgb ushr 8) and 0xFF) * a + ((backgroundArgb ushr 8) and 0xFF) * (1.0 - a)).roundToInt()
    val b = ((foregroundArgb and 0xFF) * a + (backgroundArgb and 0xFF) * (1.0 - a)).roundToInt()
    return (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
}

/**
 * Upstream v1.0.8 OKLCH background & surface retinting (`retintTheme`).
 *
 * Preserves each surface's perceptual lightness while steering its hue toward [accentSelection]
 * with subtle chroma so both dark and light themes stay coherent, legible, and WCAG-accessible.
 */
internal fun retintTheme(
    base: ThemeColorTokens,
    accentSelection: AccentSelection,
    isDark: Boolean,
    tintBackground: Boolean = true,
): ThemeColorTokens {
    val resolvedAccentHex =
        when (accentSelection) {
            AccentSelection.ThemeDefault -> return base
            is AccentSelection.Preset -> accentSelection.swatch.hex(isDark)
            is AccentSelection.Custom -> accentSelection.hex
        }
    val rawAccentArgb = parseHexArgb(resolvedAccentHex) ?: return base
    val accentOklch = argbToOklch(rawAccentArgb)
    val isMono =
        (accentSelection is AccentSelection.Preset && accentSelection.swatch == AccentSwatch.MONO) ||
            accentOklch.c < 0.015

    fun tintSurface(
        originalArgb: Int,
        chromaCap: Double,
    ): Int {
        if (!tintBackground) return originalArgb
        val orig = argbToOklch(originalArgb)
        if (isMono) {
            return oklchToArgb(orig.copy(c = min(orig.c, 0.004)))
        }
        val blendedChroma = min(chromaCap, max(orig.c * 0.45, chromaCap * 0.85))
        return oklchToArgb(OklchColor(orig.l, blendedChroma, accentOklch.h))
    }

    val bgPrimary = tintSurface(base.bgPrimary, if (isDark) 0.018 else 0.012)
    val bgSecondary = tintSurface(base.bgSecondary, if (isDark) 0.022 else 0.016)
    val bgTertiary = tintSurface(base.bgTertiary, if (isDark) 0.026 else 0.020)
    val bgElevated = tintSurface(base.bgElevated, if (isDark) 0.024 else 0.014)
    val bgInput = tintSurface(base.bgInput, if (isDark) 0.020 else 0.014)
    val bgCode = tintSurface(base.bgCode, if (isDark) 0.016 else 0.012)
    val bgAssistantBubble = tintSurface(base.bgAssistantBubble, if (isDark) 0.022 else 0.015)
    val bgHover = tintSurface(base.bgHover, if (isDark) 0.028 else 0.022)
    val bgSelected = tintSurface(base.bgSelected, if (isDark) 0.045 else 0.036)

    val borderSubtle = tintSurface(base.borderSubtle, if (isDark) 0.024 else 0.018)
    val borderDefault = tintSurface(base.borderDefault, if (isDark) 0.030 else 0.024)
    val borderStrong = tintSurface(base.borderStrong, if (isDark) 0.042 else 0.034)

    val tunedAccent =
        if (isMono) {
            oklchToArgb(OklchColor(if (isDark) 0.86 else 0.24, 0.0, 0.0))
        } else {
            val targetL =
                if (isDark) {
                    accentOklch.l.coerceIn(0.64, 0.82)
                } else {
                    accentOklch.l.coerceIn(0.38, 0.56)
                }
            ensureContrast(
                oklchToArgb(OklchColor(targetL, accentOklch.c.coerceIn(0.08, 0.24), accentOklch.h)),
                bgPrimary,
                minContrast = 3.5,
            )
        }
    val accentSecondary =
        if (isMono) {
            oklchToArgb(OklchColor(if (isDark) 0.72 else 0.40, 0.0, 0.0))
        } else {
            oklchToArgb(
                OklchColor(
                    l = if (isDark) 0.74 else 0.48,
                    c = (accentOklch.c * 0.55).coerceIn(0.04, 0.14),
                    h = (accentOklch.h + 24.0) % 360.0,
                ),
            )
        }
    val accentSoft =
        if (isMono) {
            oklchToArgb(OklchColor(if (isDark) 0.28 else 0.90, 0.0, 0.0))
        } else {
            oklchToArgb(
                OklchColor(
                    l = if (isDark) 0.29 else 0.92,
                    c = min(accentOklch.c * 0.45, if (isDark) 0.075 else 0.055),
                    h = accentOklch.h,
                ),
            )
        }
    val userBubble =
        if (isMono) {
            oklchToArgb(OklchColor(if (isDark) 0.30 else 0.91, 0.0, 0.0))
        } else {
            oklchToArgb(
                OklchColor(
                    l = if (isDark) 0.31 else 0.91,
                    c = min(accentOklch.c * 0.50, if (isDark) 0.085 else 0.060),
                    h = accentOklch.h,
                ),
            )
        }

    val onAccent = bestOnColor(tunedAccent)
    val textPrimary = ensureContrast(base.textPrimary, bgPrimary, minContrast = 7.0)
    val textSecondary = ensureContrast(base.textSecondary, bgPrimary, minContrast = 4.5)
    val textLink = ensureContrast(tunedAccent, bgPrimary, minContrast = 4.5)
    val accentRing =
        if (isMono) {
            tunedAccent
        } else {
            oklchToArgb(OklchColor(if (isDark) 0.78 else 0.55, min(accentOklch.c, 0.18), accentOklch.h))
        }

    // Preserve light/dark polarity sanity check.
    val bgL = argbToOklch(bgPrimary).l
    val origL = argbToOklch(base.bgPrimary).l
    val safeBgPrimary = if (abs(bgL - origL) > 0.08) base.bgPrimary else bgPrimary

    return base.copy(
        bgPrimary = safeBgPrimary,
        bgSecondary = bgSecondary,
        bgTertiary = bgTertiary,
        bgElevated = bgElevated,
        bgInput = bgInput,
        bgCode = bgCode,
        bgUserBubble = userBubble,
        bgAssistantBubble = bgAssistantBubble,
        bgHover = bgHover,
        bgSelected = bgSelected,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        textLink = textLink,
        borderSubtle = borderSubtle,
        borderDefault = borderDefault,
        borderStrong = borderStrong,
        borderFocus = tunedAccent,
        accentPrimary = tunedAccent,
        accentSecondary = accentSecondary,
        accentSoft = accentSoft,
        accentOnPrimary = onAccent,
        accentRing = accentRing,
        statusBarBg = safeBgPrimary,
        navBarBg = bgSecondary,
    )
}
