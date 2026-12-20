package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SavedFirstPhoneInputTest {
    private val marker = FirstPhoneInput.created("synthetic", "default", "a", "one")

    @Test fun unsubmittedReentryKeepsOnlyTheFirstMarkerWithTheRestoredEditor() {
        val stored =
            SavedSession(
                "a",
                botProfile = "default",
                firstPhoneInput = marker,
                createKey = "one",
                pendingText = "说明",
                nativePending = NativeCheckpoint(phonePrompt = "先前手机快照"),
            )
        val cold = decodeSavedSession(JSONObject(encodeSavedSession(stored).toString()))!!
        val original = cold.nativePending!!
        val restored =
            recoverUnsubmittedNativeTurn(
                original,
                cold.createKey!!,
                cold.pendingText!!,
                ComposerQueue(),
                "",
                emptyList(),
            )
        assertEquals("说明", restored.draft)
        val ready =
            encodeSavedSession(
                cold.copy(nativePending = null, createKey = null, pendingText = null),
            )
        assertFalse(ready.toString().contains("先前手机快照"))
        assertEquals(marker, decodeSavedSession(ready)!!.firstPhoneInput)
    }

    @Test fun oldRowsAndReadOnlyArchivesDoNotAcquireFirstMessageState() {
        assertNull(decodeSavedSession(JSONObject().put("sid", "a"))!!.firstPhoneInput)
        val archived = SavedSession("a", localArchive = true, firstPhoneInput = marker)
        assertNull(decodeSavedSession(encodeSavedSession(archived))!!.firstPhoneInput)
        val mixed = encodeSavedSession(archived).put("firstPhone", marker.encode())
        assertNull(decodeSavedSession(mixed)!!.firstPhoneInput)
    }
}
