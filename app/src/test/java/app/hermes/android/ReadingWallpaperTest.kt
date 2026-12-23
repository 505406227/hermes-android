package app.hermes.android

import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperAreasState
import app.hermes.android.designsystem.HermesWallpaperKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun switchingWallpaperKindsPreservesPhotoDigestAndAllTuningParameters() {
        val digest = "a".repeat(64)
        val photoSpec =
            HermesThemePackSpec(
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = digest,
                wallpaperAreas = HermesWallpaperAreasState(chat = true, messages = false, workbench = true, settings = true),
                wallpaperBlur = 3,
                wallpaperOpacityPercent = 17,
                wallpaperDimPercent = 58,
                wallpaperZoomPercent = 185,
                wallpaperFocusLeftPercent = 22,
                wallpaperFocusTopPercent = 79,
            )

        val mist = requireNotNull(switchWallpaperKind(photoSpec, HermesWallpaperKind.Mist, digest))
        assertEquals(HermesWallpaperKind.Mist, mist.wallpaperKind)
        assertNull(mist.wallpaperSha256)
        assertEquals(photoSpec.wallpaperAreas, mist.wallpaperAreas)
        assertEquals(3, mist.wallpaperBlur)
        assertEquals(17, mist.wallpaperOpacityPercent)
        assertEquals(58, mist.wallpaperDimPercent)
        assertEquals(185, mist.wallpaperZoomPercent)
        assertEquals(22, mist.wallpaperFocusLeftPercent)
        assertEquals(79, mist.wallpaperFocusTopPercent)
        assertTrue(mist.shows(HermesWallpaperArea.Chat))
        assertFalse(mist.shows(HermesWallpaperArea.Messages))
        assertTrue(mist.shows(HermesWallpaperArea.Workbench))
        assertTrue(mist.shows(HermesWallpaperArea.Settings))

        val plain = requireNotNull(switchWallpaperKind(mist, HermesWallpaperKind.Plain, digest))
        assertEquals(HermesWallpaperKind.Plain, plain.wallpaperKind)
        assertNull(plain.wallpaperSha256)
        for (area in HermesWallpaperArea.entries) {
            assertFalse(plain.shows(area))
        }

        val restored = requireNotNull(switchWallpaperKind(plain, HermesWallpaperKind.Photo, digest))
        assertEquals(photoSpec, restored)

        // With no prior valid photo digest, switching to Photo signals the editor to open the picker.
        assertNull(switchWallpaperKind(HermesThemePackSpec(), HermesWallpaperKind.Photo, rememberedPhotoSha256 = null))
        assertNull(switchWallpaperKind(HermesThemePackSpec(), HermesWallpaperKind.Photo, rememberedPhotoSha256 = "not-a-sha256"))
    }

    @Test
    fun wallCropStaysWithinSourceBoundsAcrossExtremeZoomsFocusAndAspectRatios() {
        val sizes =
            listOf(
                1920 to 1080,
                720 to 1600,
                96 to 60,
                3 to 2,
                1 to 1,
            )
        for ((srcW, srcH) in sizes) {
            for ((dstW, dstH) in sizes) {
                for (zoom in listOf(100, 145, 250)) {
                    for (left in listOf(0, 50, 100)) {
                        for (top in listOf(0, 50, 100)) {
                            val style =
                                HermesThemePackSpec(
                                    wallpaperKind = HermesWallpaperKind.Mist,
                                    wallpaperZoomPercent = zoom,
                                    wallpaperFocusLeftPercent = left,
                                    wallpaperFocusTopPercent = top,
                                )
                            val crop = wallCrop(srcW, srcH, dstW, dstH, style)
                            assertTrue(crop.width in 1..srcW)
                            assertTrue(crop.height in 1..srcH)
                            assertTrue(crop.x in 0..(srcW - crop.width))
                            assertTrue(crop.y in 0..(srcH - crop.height))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun wallpaperStorageSaveVerifyAndPruneCleanTempPartialsAndEvictRemovedEntries() {
        val cache = WallpaperPhotoCache<String>(maxEntries = 2)
        val keyA = "1".repeat(64)
        val keyB = "2".repeat(64)
        cache.put(keyA, "cached-a")
        cache.put(keyB, "cached-b")
        assertEquals("cached-b", cache.remove(keyB))
        assertNull(cache.get(keyB))
        assertEquals("cached-a", cache.get(keyA))

        val dir = Files.createTempDirectory("hermes-wall-test-").toFile()
        try {
            val store = WallpaperImages(dir)
            val pendingA = PendingWallpaper(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte()))
            val pendingB = PendingWallpaper(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 3, 4, 0xFF.toByte(), 0xD9.toByte()))
            assertEquals(pendingA.id, store.save(pendingA))
            assertEquals(pendingB.id, store.save(pendingB))
            assertTrue(store.contains(pendingA.id))
            assertTrue(store.contains(pendingB.id))
            assertArrayEquals(pendingA.bytes, store.verified(pendingA.id))

            val stalePartial = File(dir, "wall-orphan.partial").apply { writeBytes(byteArrayOf(9, 9)) }
            val corruptId = "f".repeat(64)
            File(dir, "$corruptId.jpg").writeBytes(byteArrayOf(1, 2, 3, 4))
            assertNull(store.verified(corruptId))

            store.prune(keep = setOf(pendingA.id))
            assertNotNull(store.verified(pendingA.id))
            assertFalse(store.contains(pendingB.id))
            assertNull(store.verified(pendingB.id))
            assertFalse(stalePartial.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
