package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(full.allows(content, viewport = true))
        assertFalse(full.allows(display, viewport = true))
        assertFalse(full.allows(selection, viewport = true))
        assertEquals(content, full.crop(content, display.width, display.height, viewport = true))
        assertNull(full.crop(content, 100, 100, viewport = true))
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

    @Test fun aNewReadOfTheSamePageHasDistinctVisualAuthority() {
        val page = GuideWindow("shop", 12)
        assertFalse(GuideVisualOwner(page, Any()) == GuideVisualOwner(page, Any()))
    }
}
