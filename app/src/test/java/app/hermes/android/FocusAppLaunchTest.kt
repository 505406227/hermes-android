package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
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

    private fun List<ListedAppEntry>.resolve(
        request: JSONObject,
        foreground: String = "Notes Plus",
        after: Boolean = false,
    ): NamedWindow<ListedAppEntry> {
        val name =
            when {
                after -> "get_window_state"
                request.opt("action") == "scroll" -> "scroll"
                else -> "list_windows"
            }
        val ids = JSONObject().put("pid", 1).put("window_id", 6)
        val call = PhoneComputerCall(name, ids, "ax", after, request)
        return resolveNamedWindow(call, foreground, 1, 6L, { if (it.pkg == "test.hidden") null else it.label }) { it.pkg == notes.pkg }
    }

    @Test fun focusCannotSubstituteAnotherWindowForAReadableName() {
        val readOnly = notes.copy(pkg = "test.readonly")
        val apps = listOf(notes, readOnly)
        val plain = request("Notes").apply { remove("raise_window") }
        val legacy = JSONObject(plain.toString()).put("bring_to_front", true).put("delivery_mode", "foreground")
        for (req in listOf(plain, request("Notes").put("raise_window", false), legacy, request("Notes"))) {
            val ambiguous = apps.resolve(req)
            assertNull(ambiguous.launch)
            assertEquals("no_window", ambiguous.failure?.getString("code"))
            assertEquals(true, ambiguous.failure?.getBoolean("isError"))
            assertEquals("no_window", apps.resolve(req, "Books").failure?.getString("code"))
            assertEquals("no_window", listOf(readOnly).resolve(req).failure?.getString("code"))
            val active = apps.resolve(req, "Notes")
            assertNull(active.failure)
            assertNull(active.launch)
            assertNull(listOf(chat).resolve(req).failure)
        }
        assertEquals("no_window", listOf(notes).resolve(plain).failure?.getString("code"))
        assertSame(notes, listOf(notes, notes.copy(pkg = "test.hidden")).resolve(legacy).launch)
        assertSame(notes, listOf(notes).resolve(request(" Notes ")).launch)
        assertNull(listOf(notes).resolve(legacy.put("app", " Notes ")).launch)
    }

    @Test fun namedCaptureAndInputUseCallerIdsAndLeaveFollowUpObservationsAlone() {
        val apps = listOf(notes)
        for (action in listOf("capture", "scroll")) {
            val req = JSONObject().put("action", action)
            assertNull(apps.resolve(req).failure)
            req.put("app", "Notes")
            assertEquals("no_window", apps.resolve(req).failure?.getString("code"))
            assertNull(apps.resolve(req, "Notes").failure)
            if (action == "scroll") assertNull(apps.resolve(req, after = true).failure)
            assertNull(apps.resolve(req.put("pid", 1).put("window_id", 6)).failure)
            assertEquals("no_window", apps.resolve(req.put("window_id", 7)).failure?.getString("code"))
        }
        val scroll = JSONObject().put("action", "scroll").put("app", "Notes")
        assertNull(apps.resolve(scroll.put("pid", 1)).failure)
        assertEquals("no_window", apps.resolve(scroll.put("pid", 2)).failure?.getString("code"))
        val desktop = notes.copy(label = "Desktop")
        assertNull(listOf(desktop).resolve(JSONObject().put("action", "capture").put("app", "desktop")).failure)
        assertNull(apps.resolve(JSONObject().put("action", "list_windows").put("app", "Notes")).failure)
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
