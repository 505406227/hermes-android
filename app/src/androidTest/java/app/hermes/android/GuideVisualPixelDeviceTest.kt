package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideVisualPixelDeviceTest {
    private val viewport = GuideVisualBox(13, 29, 414, 832)
    private val local = GuideVisualBox(20, 60, 380, 120)

    private fun withImage(block: suspend (Bitmap) -> Unit) {
        val image = Bitmap.createBitmap(viewport.width, viewport.height, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(Color.WHITE)
            runBlocking { block(image) }
        } finally {
            image.recycle()
        }
    }

    private suspend fun snapshot(
        image: Bitmap,
        boxes: List<GuideVisualBox>,
    ): PhonePixels {
        val full = checkNotNull(image.visualFingerprint())
        return PhonePixels(
            area = viewport,
            width = image.width,
            height = image.height,
            digest = full.digest,
            lines = emptyList(),
            tileDigests = full.tileDigests,
            tileCols = full.cols,
            tileRows = full.rows,
            elementDigests = image.boxDigests(boxes),
        )
    }

    @Test
    fun anAdjacentPixelInTheSameTileOnlyInvalidatesTheFallback() {
        withImage { image ->
            val original = snapshot(image, listOf(local))
            assertEquals(setOf(local), original.elementDigests.keys)
            image.setPixel(local.left - 1, local.top, Color.BLUE)
            val neighbor = snapshot(image, listOf(local))
            val fallback = snapshot(image, emptyList())
            assertNotEquals(original.digest, neighbor.digest)
            assertNotEquals(original.tileDigests, neighbor.tileDigests)
            assertTrue(original.regionMatches(neighbor, local))
            assertFalse(original.regionMatches(fallback, local))
            assertFalse(fallback.regionMatches(original, local))

            image.eraseColor(Color.WHITE)
            image.setPixel(0, image.height - 1, Color.BLUE)
            val distant = snapshot(image, emptyList())
            assertNotEquals(original.digest, distant.digest)
            assertTrue(original.regionMatches(distant, local))
            image.eraseColor(Color.WHITE)
            for ((x, y) in listOf(local.left to local.top, local.right - 1 to local.bottom - 1)) {
                image.setPixel(x, y, Color.BLUE)
                val changed = snapshot(image, listOf(local))
                assertFalse(original.regionMatches(changed, local))
                assertFalse(changed.regionMatches(original, local))
                image.setPixel(x, y, Color.WHITE)
            }
        }
    }

    @Test
    fun distinctRegionsUseTheirOwnPixelsAndNeverClaimAClippedMatch() {
        withImage { image ->
            val edge = GuideVisualBox(image.width - 1, image.height - 1, image.width, image.height)
            image.setPixel(edge.left, edge.top, Color.BLUE)
            image.setPixel(local.left, local.top, Color.RED)
            val clipped = GuideVisualBox(4, 8, image.width + 1, image.height)
            val empty = GuideVisualBox(1, 1, 1, 4)
            val exact = image.boxDigests(listOf(local, clipped, edge, empty, local))
            assertEquals(setOf(local, edge), exact.keys)
            for (box in listOf(local, edge)) {
                val crop = Bitmap.createBitmap(image, box.left, box.top, box.width, box.height)
                try {
                    assertEquals(checkNotNull(crop.visualDigest()), exact.getValue(box))
                } finally {
                    crop.recycle()
                }
            }
        }
    }

    @Test
    fun theNumberedViewAndVerificationOnlyReadUseTheSameLocalCoordinates() {
        withImage { image ->
            val button = PhoneElement("0.1", PhoneRole.Button, "Details", "33 89 393 149", setOf(PhoneStep.Open))
            val caption = PhoneElement("0.2", PhoneRole.Text, "Caption", "13 29 33 89")
            val frame = PhoneFrame(42, 0, 0, listOf(button, caption), packageName = "demo")
            val seen = checkNotNull(image.encodePhoneView(frame, viewport, 2, mark = true))
            assertTrue(seen.second.isNotEmpty())
            assertEquals(setOf(local), seen.first.elementDigests.keys)
            image.setPixel(local.left - 1, local.top, Color.BLUE)
            val check =
                checkNotNull(
                    image.encodePhoneView(frame, viewport, 0, mark = false, encodePng = false, verifyBoxes = listOf(local)),
                )
            assertTrue(check.second.isEmpty())
            assertNotEquals(seen.first.digest, check.first.digest)
            assertEquals(seen.first.elementDigests, check.first.elementDigests)
            assertTrue(seen.first.regionMatches(check.first, local))
        }
    }
}
