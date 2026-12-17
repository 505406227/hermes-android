package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideImageSessionTest {
    private val selected = FirstTurnModel("helper", "custom", "vision-v2")
    private val authority = NativeChatContract.SessionAuthority
    private fun capabilities() = JSONObject(
        """{"session_create":{"sources":["cli","oneshot"],"parameters":["source","request_id","toolsets","ignore_rules","max_turns"]}}""",
    )

    private fun fresh() = JSONObject(
        """{"session_id":"s1","stored_session_id":"s1","subscription_id":"sub","replay_epoch":"epoch",
            "last_sequence":0,"running":false,"message_count":0,"pending":[],"queue_held":false,
            "info":{"profile_name":"helper","profile_id":"p1","source":"oneshot","model":"vision-v2","provider":"custom",
            "tool_count":0,"enabled_toolsets":[],"launch_request":{"source":"oneshot","toolsets":[],"max_turns":1,"ignore_rules":true}}}""",
    )

    private fun receipt() = JSONObject(
        """{"admission_id":"a1","ref":{"profile_id":"p1","session_id":"s1"},"status":"terminal","outcome":"completed",
            "result":{"completed":true,"failed":false,"partial":false,"interrupted":false,
            "model":"vision-v2","provider":"custom","session_id":"s1","final_response":"圆形"}}""",
    )

    @Test fun checkTheCapabilityAndNeverRerouteADirectOptOut() {
        val caps = capabilities()
        assertEquals(GuideImageRoute.Session, guideImageRoute(false, null, caps))
        assertEquals(GuideImageRoute.Direct, guideImageRoute(true, null, caps))
        assertEquals(GuideImageRoute.None, guideImageRoute(true, false, caps))
        assertEquals(GuideImageRoute.None, guideImageRoute(false, null, JSONObject()))
        for (key in listOf("source", "request_id", "toolsets", "ignore_rules", "max_turns", "oneshot")) {
            assertFalse(JSONObject(caps.toString().replace(key, "unavailable")).supportsGuideImageSession())
        }
    }

    @Test fun onlyTheGuideConnectionCanStartAFreshSingleTurnWithNoTools() {
        fun allowed(params: JSONObject) = guideImageCallAllowed(authority, "session.create", params)
        val follow = guideImageParams(null)
        val fixed = guideImageParams(selected)
        assertTrue(allowed(follow))
        assertTrue(allowed(fixed))
        assertFalse(follow.has("model"))
        assertFalse(follow.has("provider"))
        assertEquals(selected.model, fixed.getString("model"))
        assertEquals(selected.provider, fixed.getString("provider"))
        assertNotEquals(follow.getString("request_id"), fixed.getString("request_id"))
        assertFalse(chatCallAllowed(authority, "session.create", fixed))
        assertFalse(guideImageCallAllowed(NativeChatContract.PlainDesktop, "session.create", fixed))
        for ((key, value) in listOf(
            "source" to "cli", "request_id" to "", "hidden" to false, "ignore_rules" to false,
            "max_turns" to 2, "max_turns" to "1", "toolsets" to JSONArray().put("terminal"),
            "toolsets" to "[]", "provider" to "", "profile" to "other", "model" to "https://untrusted.invalid",
            "api_key" to "input", "safe_mode" to true, "yolo" to true, "cwd" to ".",
        )) assertFalse(key, allowed(guideImageParams(selected).put(key, value)))
    }

    @Test fun noResumeChatToolsExtraFilesOrArbitraryControls() {
        fun allowed(method: String, params: JSONObject) = guideImageCallAllowed(authority, method, params)
        val sid = JSONObject().put("session_id", "s1")
        assertFalse(allowed("session.resume", sid))
        assertFalse(allowed("session.mutate", sid))
        assertFalse(allowed("prompt.cancel", sid))
        assertTrue(allowed("prompt.cancel", JSONObject(sid.toString()).put("admission_id", "a1")))
        val file = JSONObject(sid.toString()).put("filename", GUIDE_IMAGE_FILENAME).put("content_base64", "/9j/2Q==")
        assertTrue(allowed("image.attach_bytes", file))
        assertFalse(allowed("image.attach_bytes", file.put("filename", "different.jpg")))
        val send = JSONObject(sid.toString()).put("text", "看图").put("submission_id", "q1")
        assertFalse(allowed("prompt.submit", send))
        val image = JSONObject().put("path", "/images/selection.jpg").put("mime", "image/jpeg")
        val files = JSONArray().put(image)
        assertTrue(allowed("prompt.submit", send.put("attachments", files)))
        assertFalse(allowed("prompt.submit", send.put("attachments", files.put(image))))
    }

    @Test fun rejectWrongBotReusedSessionsToolsOrIgnoredChoicesBeforeUpload() {
        fun reject(edit: (JSONObject) -> Unit) {
            assertTrue(runCatching { GuideImageSession("helper", selected, fresh().also(edit)) }.isFailure)
        }
        GuideImageSession("helper", null, fresh())
        reject { it.put("running", true) }
        reject { it.put("message_count", 1) }
        reject { it.put("stored_session_id", "existing") }
        reject { it.put("pending", JSONArray().put("queued")) }
        reject { it.getJSONObject("info").put("profile_name", "default") }
        reject { it.getJSONObject("info").put("provider", "other") }
        reject { it.getJSONObject("info").put("model", "other") }
        reject { it.getJSONObject("info").put("tool_count", 1) }
        reject { it.getJSONObject("info").put("enabled_toolsets", JSONArray().put("files")) }
        reject { it.getJSONObject("info").getJSONObject("launch_request").remove("toolsets") }
        reject { it.getJSONObject("info").getJSONObject("launch_request").put("max_turns", 2) }
    }

    @Test fun acceptOnlyCompleteAnswersFromTheSelectedBotAndModel() {
        val session = GuideImageSession("helper", selected, fresh())
        assertEquals("a1", session.admission(receipt()))
        assertEquals("圆形", session.answer(receipt()))
        for ((field, value) in listOf("session_id" to "s2", "profile_id" to "p2")) {
            val foreign = receipt().apply { getJSONObject("ref").put(field, value) }
            assertTrue(runCatching { session.admission(foreign) }.isFailure)
        }
        assertTrue(runCatching { session.admission(receipt().put("status", "unknown")) }.isFailure)
        assertNull(session.answer(receipt().put("outcome", "failed")))
        for ((field, value) in listOf(
            "provider" to "wrong", "model" to "different", "session_id" to "another",
            "failed" to true, "interrupted" to true, "partial" to true, "completed" to false, "error" to "retry",
        )) assertNull(field, session.answer(receipt().apply { getJSONObject("result").put(field, value) }))
    }
}
