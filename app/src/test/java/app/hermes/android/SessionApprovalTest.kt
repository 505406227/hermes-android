package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionApprovalTest {
    private val contract = NativeChatContract.SessionAuthority
    private fun request(vararg choices: String) =
        JSONObject().put("prompt_id", "request-1")
            .put("command", "computer_use: tap")
            .put("description", "Allow session")
            .put("choices", JSONArray(choices.toList()))

    @Test fun onlyExactServerChoicesCanBeSubmitted() {
        val prompt = nativeApproval(request("once", "deny", "always", "SESSION"))!!.toPart()
        assertTrue(prompt.canRespond("once", contract))
        assertTrue(prompt.canRespond("deny", contract))
        assertFalse(prompt.canRespond("session", contract))
        assertFalse(prompt.canRespond("always", contract))
        assertFalse(prompt.canRespond("SESSION", contract))
    }

    @Test fun sessionRequiresAnOpenNativeRequestAndNeverExtendsToGroupsOrDesktop() {
        val info = nativeApproval(request("once", "deny", "session", "always"))!!
        val prompt = info.toPart()
        assertTrue(prompt.canRespond("session", contract))
        assertFalse(prompt.canRespond("session", null))
        assertFalse(prompt.canRespond("session", NativeChatContract.PlainDesktop))
        assertFalse(sanitizeGroupApproval(info).part.canRespond("session", contract))
        assertFalse(info.toPart("invalid").canRespond("session", contract))
        assertFalse(info.toPart("once").canRespond("once", contract))
    }

    @Test fun editsRemainSingleUseAndMalformedEditsAllowOnlyDenial() {
        val payload = request("once", "deny", "session")
        val edit = ApprovalEditPreview("notes", emptyList(), "before", "after", false)
        val prompt = nativeApproval(payload)!!.toPart().copy(edit = edit)
        assertFalse(prompt.canRespond("session", contract))
        assertTrue(prompt.canRespond("once", contract))
        val blocked = nativeApproval(payload.put("edit", JSONObject.NULL))!!.toPart()
        assertEquals(listOf("deny"), blocked.choices)
        assertTrue(blocked.canRespond("deny", contract))
        assertFalse(blocked.canRespond("session", contract))
        assertFalse(blocked.canRespond("once", contract))
    }
}
