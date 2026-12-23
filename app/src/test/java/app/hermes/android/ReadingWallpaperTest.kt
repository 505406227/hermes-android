package app.hermes.android

import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingWallpaperTest {
    @Test
    fun blurStrengthMapsMonotonicallyToGpuRenderEffectRadii() {
        val zero = resolveWallpaperBlur(strength = 0)
        assertEquals(WallpaperBlurMode.NONE, zero.mode)
        assertEquals(0.dp, zero.radiusDp)
        assertTrue(zero.animateTransitions)

        val radii =
            (1..4).map { strength ->
                val spec = resolveWallpaperBlur(strength = strength)
                assertEquals(WallpaperBlurMode.GPU_RENDER_EFFECT, spec.mode)
                assertTrue(spec.animateTransitions)
                spec.radiusDp.value
            }
        assertEquals(listOf(4f, 9f, 15f, 22f), radii)

        // Out-of-range inputs clamp cleanly without throwing.
        assertEquals(zero, resolveWallpaperBlur(strength = -3))
        assertEquals(resolveWallpaperBlur(strength = 4), resolveWallpaperBlur(strength = 99))
    }

    @Test
    fun reducedMotionAndPowerSavePoliciesPreserveReadabilityAndConserveGpu() {
        // Reduced motion keeps full static GPU blur readability while disabling motion transitions.
        val reduced = resolveWallpaperBlur(strength = 3, reducedMotion = true, powerSaveMode = false, preview = false)
        assertEquals(WallpaperBlurMode.GPU_RENDER_EFFECT, reduced.mode)
        assertEquals(15.dp, reduced.radiusDp)
        assertFalse(reduced.animateTransitions)

        // Low-power Battery Saver skips GPU blur on live surfaces to conserve GPU fill-rate.
        val lowPowerLive = resolveWallpaperBlur(strength = 4, reducedMotion = false, powerSaveMode = true, preview = false)
        assertEquals(WallpaperBlurMode.NONE, lowPowerLive.mode)
        assertEquals(0.dp, lowPowerLive.radiusDp)
        assertFalse(lowPowerLive.animateTransitions)

        // Editor preview stays WYSIWYG even under Battery Saver, without animated transitions.
        val lowPowerPreview = resolveWallpaperBlur(strength = 4, reducedMotion = false, powerSaveMode = true, preview = true)
        assertEquals(WallpaperBlurMode.GPU_RENDER_EFFECT, lowPowerPreview.mode)
        assertEquals(22.dp, lowPowerPreview.radiusDp)
        assertFalse(lowPowerPreview.animateTransitions)
    }

    @Test
    fun blurRadiusPxClampsSafelyForTinyPreviewsAndRejectsInvalidInputs() {
        // Standard 1080x2400 @ 3x density: 15.dp -> 45px (well within 25% of 1080 = 270px).
        assertEquals(45f, wallpaperBlurRadiusPx(15.dp, density = 3f, targetWidth = 1080, targetHeight = 2400), 0.001f)

        // Compact 120x80 preview card: 22.dp @ 3x = 66px, clamped to 25% of 80px = 20px.
        assertEquals(20f, wallpaperBlurRadiusPx(22.dp, density = 3f, targetWidth = 120, targetHeight = 80), 0.001f)

        // Sub-pixel / tiny 1x1 layouts return 0f so RenderEffect.createBlurEffect is never called with invalid radii.
        assertEquals(0f, wallpaperBlurRadiusPx(4.dp, density = 3f, targetWidth = 1, targetHeight = 1), 0.001f)
        assertEquals(0f, wallpaperBlurRadiusPx(0.dp, density = 3f, targetWidth = 1080, targetHeight = 2400), 0.001f)
        assertEquals(0f, wallpaperBlurRadiusPx(15.dp, density = 0f, targetWidth = 1080, targetHeight = 2400), 0.001f)
        assertEquals(0f, wallpaperBlurRadiusPx(15.dp, density = Float.NaN, targetWidth = 1080, targetHeight = 2400), 0.001f)
        assertEquals(0f, wallpaperBlurRadiusPx(15.dp, density = Float.POSITIVE_INFINITY, targetWidth = 1080, targetHeight = 2400), 0.001f)
        assertEquals(0f, wallpaperBlurRadiusPx(15.dp, density = 3f, targetWidth = 0, targetHeight = 400), 0.001f)
    }

    @Test
    fun effectiveOpacityAppliesDarkDimmingAndBounds() {
        val style = HermesThemePackSpec(wallpaperKind = HermesWallpaperKind.Mist, wallpaperOpacityPercent = 20, wallpaperDimPercent = 40)
        assertEquals(0.20f, wallpaperEffectiveOpacity(style, dark = false), 0.0001f)
        assertEquals(0.12f, wallpaperEffectiveOpacity(style, dark = true), 0.0001f)

        val fullyDimmed =
            HermesThemePackSpec(wallpaperKind = HermesWallpaperKind.Mist, wallpaperOpacityPercent = 15, wallpaperDimPercent = 100)
        assertEquals(0.15f, wallpaperEffectiveOpacity(fullyDimmed, dark = false), 0.0001f)
        assertEquals(0f, wallpaperEffectiveOpacity(fullyDimmed, dark = true), 0.0001f)
    }

    @Test
    fun photoCacheReusesByContentDigestAndEvictsLeastRecentlyUsed() {
        val cache = WallpaperPhotoCache<String>(maxEntries = 2)
        val first = "img-first"
        val second = "img-second"
        val third = "img-third"

        cache.put("a".repeat(64), first)
        cache.put("b".repeat(64), second)
        assertEquals(2, cache.size())
        // Touching "a" makes "b" the least recently used entry.
        assertSame(first, cache.get("a".repeat(64)))

        cache.put("c".repeat(64), third)
        assertEquals(2, cache.size())
        assertSame(first, cache.get("a".repeat(64)))
        assertNull(cache.get("b".repeat(64)))
        assertSame(third, cache.get("c".repeat(64)))

        cache.clear()
        assertEquals(0, cache.size())
    }
}
