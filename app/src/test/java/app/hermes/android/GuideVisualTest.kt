package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideVisualTest {
    private val display = GuideVisualBox(0, 0, 1080, 2200)
    private val content = GuideVisualBox(0, 88, 1080, 2100)
    private val panel = GuideVisualBox(20, 130, 1060, 2070)
    private val localPanel = GuideVisualBox(0, 0, 1040, 1940)
    private val selection = GuideVisualBox(50, 180, 240, 320)
    private val geometry = GuideVisualGeometry(display, content, panel, panel, localPanel, 0)
    private val page = GuideWindow("store", 7)
    private val grant = GuideGrant(apps = setOf("store"), controls = setOf("store"))

    @Test
    fun onlyProvenWindowCoordinatesCanProduceAnImage() {
        assertEquals(GuideVisualBox(30, 50, 220, 190), geometry.crop(selection, 1040, 1940))
        assertNull(geometry.crop(selection, 1039, 1940))
        assertNull(geometry.crop(selection, 1080, 2200))
        val edgeToEdge = geometry.copy(window = display, root = display, localRoot = display)
        assertEquals(selection, edgeToEdge.crop(selection, 1080, 2200))
        val behindBars = geometry.copy(window = content, root = content, localRoot = content)
        assertEquals(selection, behindBars.crop(selection, 1080, 2200))
        assertNull(behindBars.crop(selection, 1080, 2012))
        assertNull(geometry.copy(localRoot = localPanel.copy(left = 1)).crop(selection, 1040, 1940))
    }

    @Test
    fun neverClipAFullScreenSystemBarOrOffWindowRequestIntoSomethingElse() {
        val full = geometry.copy(window = display, root = display, localRoot = display)
        assertFalse(full.allows(display))
        assertFalse(full.allows(content))
        assertFalse(full.allows(selection.copy(top = 87)))
        assertFalse(full.allows(selection.copy(bottom = 2101)))
        assertFalse(geometry.allows(panel))
        assertFalse(geometry.allows(selection.copy(left = 19)))
        assertFalse(geometry.allows(selection.copy(right = Int.MAX_VALUE)))
        assertFalse(geometry.allows(selection.copy(top = Int.MIN_VALUE)))
        assertFalse(geometry.allows(selection.copy(right = 50)))
        assertTrue(geometry.allows(selection.copy(top = 130)))
    }

    @Test
    fun canvasMayHaveNoLabelsButSensitiveOrSplitLabelsFailClosed() {
        assertFalse(unsafeVisualText(emptyList()))
        assertFalse(unsafeVisualText(listOf("What is the size of the device in the picture?", "规格", "下一页")))
        for (words in listOf(
            listOf("验", "证", "码"), listOf("支\u200B", " 付"), listOf("信用卡"),
            listOf("验证码", "下一页"), listOf("1", "2", "3", "4"), listOf("one time password"),
            listOf("１", "２", "３", "４"), listOf("private", "security", "code"), listOf("指", "纹"),
            listOf("Authenticate"), listOf("a".repeat(32)), listOf("登录", "更多"),
        )) {
            assertTrue(unsafeVisualText(words))
        }
    }

    @Test
    fun allowOnlyANamedNavigationLineUnderTheChosenPoint() {
        val text = GuideVisualBox(22, 12, 110, 38)
        val button = GuideVisualHit("规格", text)
        assertSame(button, visualTapTarget(selection, 22, 12, listOf(button)))
        assertSame(button, visualTapTarget(selection, 109, 37, listOf(button)))
        assertNull(visualTapTarget(selection, 110, 12, listOf(button)))
        assertNull(visualTapTarget(selection, -1, 12, listOf(button)))
        assertNull(visualTapTarget(selection, 26, 13, emptyList()))
        assertNull(visualTapTarget(selection, 24, 13, listOf(button, GuideVisualHit("下一页", text))))
        assertNull(visualTapTarget(selection, 24, 13, listOf(GuideVisualHit("规格", text.copy(right = 191)))))
        for (label in listOf("规格", "下一页", "下一 页", "Next Page", "ＳＰＥＣＳ")) {
            assertTrue(safeVisualNavigation(label))
        }
        for (label in listOf("确认", "下一步", "继续支付", "规格 · 购买", "下一页并提交", "删除", "发送", "Allow", "x", "")) {
            assertNull(visualTapTarget(selection, 24, 13, listOf(GuideVisualHit(label, text))))
        }
    }

    @Test
    fun tapRequiresExplicitIntentCurrentPageAndControlOfThatExactApp() {
        val tickets = GuideVisualTickets()
        assertFalse(tickets.take(tickets.start(), false, grant, page, page))
        assertFalse(tickets.take(tickets.start(), true, grant, page, page.copy(pkg = "other")))
        assertFalse(tickets.take(tickets.start(), true, grant, page, page.copy(id = 9)))
        assertFalse(tickets.take(tickets.start(), true, grant, page, null))
        assertFalse(tickets.take(tickets.start(), true, null, page, page))
        assertFalse(tickets.take(tickets.start(), true, grant.copy(controls = emptySet()), page, page))
        assertFalse(tickets.take(tickets.start(), true, GuideGrant(readAll = true, controls = setOf("other")), page, page))
        assertTrue(tickets.take(tickets.start(), true, grant, page, page))
    }

    @Test
    fun aLateCallbackCannotCancelANewerSelectionAndUnknownResultsNeverRetry() {
        val tickets = GuideVisualTickets()
        val earlier = tickets.start()
        val current = tickets.start()
        tickets.invalidate(earlier)
        assertFalse(tickets.take(earlier, true, grant, page, page))
        assertTrue(tickets.take(current, true, grant, page, page))
        assertFalse(tickets.take(current, true, grant, page, page))
        val interrupted = tickets.start()
        assertFalse(tickets.take(interrupted, true, grant, page, null))
        assertFalse(tickets.take(interrupted, true, grant, page, page))
        val lost = tickets.start()
        tickets.invalidate(lost)
        assertFalse(tickets.take(lost, true, grant, page, page))
    }

    @Test
    fun aPageReturnOrASettledRedrawCannotReviveAnOldSelection() {
        val pages = GuidePageEvents()
        pages.settle(page)
        val initial = pages.visualEpoch
        pages.settle(page)
        assertSame(initial, pages.visualEpoch)
        pages.invalidate()
        assertNotSame(initial, pages.visualEpoch)
        pages.settle(page)
        assertNotSame(initial, pages.visualEpoch)
        val second = pages.visualEpoch
        pages.clear()
        pages.settle(page)
        assertNotSame(second, pages.visualEpoch)
        val third = pages.visualEpoch
        pages.reset()
        pages.settle(page)
        assertNotSame(third, pages.visualEpoch)
    }

    @Test
    fun gestureCompletionAloneCannotConfirmNavigationOrExposeScreenData() {
        val first = GuideVisualEvidence(GuideVisualOwner(page, Any()), geometry, "first")
        val next = GuideVisualEvidence(GuideVisualOwner(page, Any()), geometry, "next")
        fun confirmed(read: GuideVisualEvidence) = read.confirmsNavigationFrom(first, read)
        assertFalse(next.confirmsNavigationFrom(first, null))
        assertFalse(next.confirmsNavigationFrom(first, first))
        assertTrue(confirmed(next))
        assertFalse(confirmed(next.copy(owner = first.owner)))
        assertFalse(confirmed(next.copy(tree = first.tree)))
        assertFalse(confirmed(next.copy(owner = GuideVisualOwner(page.copy(pkg = "other"), Any()))))
        val replacement = next.copy(owner = GuideVisualOwner(page.copy(id = 8), Any()))
        assertFalse(replacement.confirmsNavigationFrom(first, next))
        assertTrue(confirmed(replacement))
        assertFalse(confirmed(replacement.copy(tree = first.tree)))
        assertFalse(confirmed(next.copy(geometry = geometry.copy(rotation = 1))))
        assertFalse(first.toString().contains("first"))
        assertFalse(first.owner.toString().contains("store"))
    }
}
