package app.hermes.android

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoReadingTest {
    private val screenshot = IntSize(1080, 18_000)
    private val phone = IntSize(1080, 1890)
    private val start = PhotoPosition(y = 0f)

    @Test fun widthFitsAtTheBeginningAndTheBottomCanBeReachedWithoutDecodingEveryStrip() {
        val top = PhotoFrame(screenshot, phone, start)
        assertEquals(1080f, top.width, .01f)
        assertEquals(0f, top.top, .01f)
        assertEquals(0..3, top.visibleStrips(768))
        val last =
            PhotoFrame(
                screenshot,
                phone,
                top.transform(Offset.Unspecified, 1f, Offset(0f, -50_000f)),
            )
        assertEquals(1890f, last.y(18_000), .01f)
        assertEquals(23, last.visibleStrips(768).last)
        assertTrue(last.visibleStrips(768).count() <= 5)
    }

    @Test fun swipeAwayRemoveAnotherPhotoAndRestoreThisParagraphAfterRotation() {
        val positions = PhotoPositions()
        val page = PhotoFrame(screenshot, phone, positions.get("middle", true))
        positions.save("middle", page.transform(Offset.Unspecified, 1f, Offset(0f, -8_060f)))
        positions.save("last", start)
        assertEquals(0f, positions.get("first", true).y, .01f)
        val rotated = PhotoFrame(screenshot, IntSize(1890, 1080), positions.get("middle", true))
        assertEquals(540f, rotated.y(9005), .05f)
        val returned = PhotoFrame(screenshot, phone, positions.get("middle", true))
        assertEquals(-8_060f, returned.top, .05f)
        assertEquals(start, positions.get("last", true))
    }

    @Test fun zoomAroundTheCurrentWordAndReturnToReadingWithoutRewinding() {
        val page = PhotoFrame(screenshot, phone, PhotoPosition())
        val focus = Offset(328f, 450f)
        val p = page.transform(focus, 2.5f)
        val zoomed = PhotoFrame(screenshot, phone, p)
        val row = (focus.y - page.top).toInt()
        assertEquals(focus.y, zoomed.y(row), .01f)
        val restored = PhotoFrame(screenshot, phone, zoomed.transform(focus, .25f))
        assertEquals(page.top, restored.top, .01f)
        assertEquals(page.width, restored.width, .01f)
    }

    @Test fun regularLandscapePhotosRemainCentredAndCannotDriftPastAnEdge() {
        val page = PhotoFrame(IntSize(1600, 800), phone, PhotoPosition())
        assertFalse(page.tall)
        assertEquals(0f, page.scrollRange, .01f)
        assertEquals(675f, page.top, .01f)
        val pan = page.transform(Offset.Unspecified, 2f, Offset(1_000_000f, 1_000_000f))
        val result = PhotoFrame(page.source, phone, pan)
        assertEquals(0f, result.left, .01f)
        assertEquals(405f, result.top, .01f)
    }

    @Test fun onlyTheMostRecentAddressesAreKeptAndAccountsDoNotSharePositions() {
        val positions = PhotoPositions()
        repeat(80) { positions.save("p$it", PhotoPosition(y = .8f)) }
        positions.get("p0", true)
        positions.save("last", start)
        assertEquals(start, positions.get("p1", true))
        assertEquals(.8f, positions.get("p0", true).y, .01f)
        assertEquals(start, PhotoPositions().get("p0", true))
    }
}
