package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuideRegionQuestionTest {
    private val hit = GuideVisualHit("规格", GuideVisualBox(20, 30, 50, 48))
    private fun question(image: Boolean = false, intent: GuideIntent = GuideIntent.Do,
                         words: List<GuideVisualHit> = listOf(hit), request: String = "请点击规格") =
        GuideRegionQuestion(GuideRequest(intent, request, image), 128, 64, words)

    @Test
    fun onlyOneUnambiguousUserNavigationCommandCanUseNodeBounds() {
        fun requested(text: String) = GuideRequest(GuideIntent.Do, text).navigationTarget()
        assertEquals("规格", requested("请点击「规格」。"))
        assertEquals("详情", requested("打开详情"))
        assertNull(requested("看到规格就点击"))
        assertNull(requested("点击确认"))
        assertNull(requested("点击规格然后下单"))
        assertNull(GuideRequest(GuideIntent.Talk, "点击规格").navigationTarget())
        assertNull(GuideRequest(GuideIntent.Show, "点击规格").navigationTarget())
    }

    @Test
    fun inconsistentRecognitionCannotGrantATap() {
        val clean = hit to 0.6f
        val different = GuideVisualHit("机格", hit.bounds) to 0.53f
        val risky = GuideVisualHit("确认", hit.bounds) to 0.28f
        val selection = GuideVisualBox(0, 0, 128, 64)
        fun allowed(vararg votes: Pair<GuideVisualHit, Float>) =
            visualTapTarget(selection, 36, 39, listOf(compareVisualReadings(votes.toList()))) != null
        assertTrue(allowed(clean, clean, clean, different))
        val traditional = GuideVisualHit("規格", hit.bounds) to 0.39f
        assertTrue(allowed(clean, clean, different, traditional))
        assertFalse(allowed(clean, traditional, different, different))
        assertFalse(allowed(clean, clean, traditional, GuideVisualHit("確認", hit.bounds) to .10f))
        assertFalse(allowed(clean, clean, different, different))
        assertFalse(allowed(clean, clean, clean, risky))
        assertFalse(allowed(clean))
    }

    @Test
    fun exactLabelCanBeLocatedOfflineButDuplicatesAndHomophonesCannot() {
        assertEquals(GuideRegionAnswer("这里是「规格」", 35, 39), question().local())
        assertNull(question(words = listOf(hit, hit)).local())
        val equivalent = GuideVisualHit("規格", GuideVisualBox(72, 30, 110, 48))
        assertEquals(91, question(words = listOf(equivalent)).local()?.x)
        assertNull(question(words = listOf(hit, equivalent)).local())
        assertNull(visualTapTarget(GuideVisualBox(0, 0, 128, 64), 35, 39, listOf(hit, equivalent)))
        assertFalse("規格".sameGuideLabel("视格"))
        assertFalse(mayClickGuideLabel("確認購買"))
        assertFalse(privateGuideLabel("頁面"))
        assertTrue(unsafeVisualText(listOf("驗", "證", "碼")))
        assertNull(question(request = "点机格").local())
        assertNull(question(request = "如果不对请点击规格").local())
        assertNull(question(intent = GuideIntent.Talk).local())
        assertNull(question(image = true).local())
        assertNull(question(words = emptyList()).prompt)
    }

    @Test
    fun purePicturesNeedExplicitConsentAndReturnOnlyLocalPixels() {
        val q = question(image = true, words = emptyList())
        assertNotNull(q.prompt)
        val p = """{"x":1000,"y":0,"reply":"右上角"}"""
        assertEquals(GuideRegionAnswer("右上角", 127, 0), q.answer(p))
        assertNull(question().answer(p))
        assertNull(q.answer(p.replace("1000", "1001")))
        assertNull(q.answer(p.replace("1000", "-1")))
        assertNull(q.answer(p.replace("1000", "2.6")))
        assertNull(q.answer(p.replace("1000", "\"9\"")))
        assertNull(q.answer(p + "!!"))
        assertNull(q.answer("""{"x":20,"y":3,"reply":"你好","action":"click"}"""))
    }

    @Test
    fun referenceMustActuallyBeOfferedAndStayInTheSelectedRegion() {
        val q = question(words = listOf(hit, GuideVisualHit("超出范围", GuideVisualBox(0, 12, 150, 60))))
        assertEquals(1, JSONObject(q.prompt!!).getJSONArray("text").length())
        assertEquals(GuideRegionAnswer("这里", 35, 39), q.answer("""{"reply":"这里","ref":"r0"}"""))
        assertNull(q.answer("""{"reply":"这里","ref":"r1"}"""))
        assertNull(q.answer("""{"reply":"这里","ref":"r0","x":0,"y":8}"""))
        assertNull(q.answer("""{"reply":"这里","ref":"r0","command":"click"}"""))
        assertNull(question(intent = GuideIntent.Talk).answer("""{"reply":"这里","ref":"r0"}"""))
        assertEquals(GuideRegionAnswer("你好"), question(intent = GuideIntent.Talk).answer("你好"))
    }

    @Test
    fun onlyStableChangesCountAndIntermediateProgressIsQuiet() {
        val watch = GuideRegionWatch("进度 1%")
        listOf("进度 11%", "进度 11%", "进度   80.2%", "", "进度 100%", "进度 68%", "进度 100%")
            .forEach { assertFalse(watch.changed(it)) }
        assertTrue(watch.changed("进度 100%"))
        val status = GuideRegionWatch("正在下载")
        assertFalse(status.changed("打开"))
        assertFalse(status.changed("正在下载"))
        assertFalse(status.changed("打开"))
        assertTrue(status.changed("打开"))
    }
}
