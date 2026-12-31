package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class FocusAppLaunchTest {
    private val chat = ListedAppEntry("test.chat", "轻聊")
    private val notes = ListedAppEntry("test.notes", "Notes")

    private fun request(app: String) =
        JSONObject()
            .put("action", "focus_app")
            .put("app", app)
            .put("raise_window", true)

    private fun List<ListedAppEntry>.select(request: JSONObject) =
        singleLaunchTarget(request, ListedAppEntry::label) { it.pkg != "test.readonly" }

    @Test fun explicitRaiseMatchesWholeNamesAfterStrippingBothSides() {
        val padded = notes.copy(label = "\u00a0Notes\u0085")
        val apps = listOf(chat, padded)
        assertSame(chat, apps.select(request(" 轻聊 ")))
        assertSame(chat, apps.select(request("\u3000轻聊\t")))
        assertSame(padded, apps.select(request("nOtEs\n")))
        assertNull(apps.select(request("轻")))
        assertNull(apps.select(request("轻 聊")))
        assertNull(apps.select(request(" test.chat ")))
        assertNull(listOf(notes.copy(label = " ")).select(request(" ")))
    }

    @Test fun collisionsAndLossOfControlBetweenListingAndLaunchNeverSelectAReplacement() {
        val req = request(" 轻聊 ")
        val readOnly = ListedAppEntry("test.readonly", "轻聊")
        assertSame(chat, listOf(chat).select(req))
        assertNull(listOf(chat, notes.copy(label = "轻聊")).select(req))
        assertNull(listOf(notes.copy(label = " 轻聊 "), chat).select(req))
        assertNull(listOf(chat, readOnly).select(req))
        assertNull(listOf(readOnly).select(req))
    }

    @Test fun trimmingDoesNotExtendOtherActionsOrSubstituteForExplicitRaise() {
        val apps = listOf(chat)
        assertNull(apps.select(request(" 轻聊 ").put("raise_window", false)))
        assertNull(apps.select(request(" 轻聊 ").apply { remove("raise_window") }))
        for (action in listOf("focus_app", "click")) {
            val req =
                request(" 轻聊 ")
                    .put("action", action)
                    .put("delivery_mode", "foreground")
                    .put("bring_to_front", true)
                    .apply { remove("raise_window") }
            assertNull(apps.select(req))
            assertSame(chat, apps.select(req.put("app", "轻聊")))
        }
    }
}
