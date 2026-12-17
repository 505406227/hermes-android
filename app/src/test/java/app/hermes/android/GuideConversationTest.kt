package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GuideConversationTest {
    private val grant = GuideGrant(readAll = true, controls = setOf("store"), commentary = true)
    private fun page(owner: String, title: String, access: GuideGrant = grant) = GuidePage.from(
        PhoneScreenSnapshot("trace", listOf(
            PhoneScreenSnapshot.Node("n1", PhoneRole.Button, title, false, setOf(PhoneStep.Open)),
            PhoneScreenSnapshot.Node("n2", PhoneRole.Editor, "private draft", true, emptySet()),
        ), false, owner), access,
    )

    @Test fun appScopesAndSensitiveScreensAreEnforcedBeforeDataLeaves() {
        assertTrue(grant.canRead("news"))
        assertFalse(grant.canControl("news"))
        assertTrue(grant.canControl("store"))
        assertFalse(GuideGrant(apps = setOf("a"), controls = setOf("b")).valid)
        assertFalse(GuideGrant(apps = setOf("a"), controlAll = true).valid)
        assertNull(page("app", "短信验证码"))
        assertNull(page("app", "确认支付"))
        assertNull(page("denied", "hello", GuideGrant(apps = setOf("allowed"))))
    }

    @Test fun aPinnedPageOnlyGoesWithAManualQuestionAndIsNeverAnActionTarget() {
        val dialog = GuideConversation()
        val a = page("firstApp", "两年保修")!!
        val b = page("secondApp", "一年保修")!!
        dialog.pin(a)
        val talk = dialog.prompt(b, "哪个更好？")!!
        assertTrue("两年保修" in talk && "一年保修" in talk)
        assertEquals("chat", JSONObject(talk).getString("mode"))
        dialog.receive(b, "哪个更好？", "第一家多一年保修")
        val passive = dialog.prompt(b, null)!!
        for (secret in listOf("两年保修", "第一家", "firstApp", "secondApp", "trace", "n1", "private draft", "click")) {
            assertFalse(secret, secret in passive)
        }
        assertFalse("两年保修" in dialog.prompt(null, "在吗？")!!)
        dialog.forgetClip()
        assertFalse("两年保修" in dialog.prompt(b, "再看")!!)
        assertNull(dialog.answer)
    }

    @Test fun repeatedLayoutsDoNotFloodAndRepliesNeverBecomeActions() {
        val timing = GuideCadence()
        val page = page("one", "A")!!
        assertEquals(0L, timing.waitFor(page.key, 0L))
        timing.attempted(page.key, 1000L)
        assertNull(timing.waitFor(page.key, 9999999L))
        assertEquals(8000L, timing.waitFor("new", 2000L))
        timing.spoke("new", 6000L, asked = true)
        assertEquals(29000L, timing.waitFor("next", 7000L))
        assertNull(guideReply("""{"action":"click","ref":"n1"}"""))
        assertNull(guideReply("SILENT"))
        assertEquals("先看看保修期", guideReply("""{"reply":"先看看保修期"}"""))
    }

    @Test fun modelAndEffortBelongToTheSelectedBot() {
        val model = FirstTurnModel("helper", "example", "sample", "high")
        assertEquals(model, readGuideModel("helper", encodeGuideModel(model)))
        assertFalse(readGuideModel("another", encodeGuideModel(model))!!.valid)
        assertFalse(readGuideModel("helper", "{")!!.valid)
        assertNull(readGuideModel("helper", null))
    }
}
