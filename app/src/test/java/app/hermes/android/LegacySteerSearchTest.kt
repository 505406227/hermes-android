package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LegacySteerSearchTest {
    private val path = "/offline/native-inputs/${"c".repeat(64)}/upload_sample.png"
    private val marker =
        STEER_IMAGE_PREFIX + path + ". Its content is not inlined here: look at it yourself " +
            "with vision_analyze using image_url: $path instead of asking the user to describe it.]"
    private val raw = "先确认\n$marker\n\n图片说明\n$marker\n末句"
    private val preview =
        SessionMessage("user", "先确认\n图片说明\n末句", displayKind = "steer", serverId = 27L)

    @Test fun cameraPathsAreAbsentEvenWhenTheOldSnippetWouldStartInsideTheInstruction() {
        for (message in listOf(preview, null)) {
            val displayed = visibleSteerSearchText(raw, message)
            assertEquals(preview.content, displayed)
            assertFalse("vision_analyze" in displayed)
            assertFalse("native-inputs" in displayed)
            assertFalse("upload_" in displayed)
            assertEquals("先确认 图片说明 末句", sessionSearchSnippet(displayed, "图片说明"))
        }
        assertEquals("", visibleSteerSearchText(marker, preview))
        val partial = "先确认\n" + marker.substringBefore(". Its content")
        assertEquals("先确认", visibleSteerSearchText(partial, preview.copy(truncated = true)))
    }

    @Test fun typedExamplesAndUnverifiedMarkersAreNotReclassifiedAsConfirmedAttachments() {
        assertEquals(raw, visibleSteerSearchText(raw, preview.copy(displayKind = null)))
        assertEquals(raw, visibleSteerSearchText(raw, preview.copy(role = "assistant")))
        assertEquals("示例 $marker", visibleSteerSearchText("示例 $marker", null))
        val literal = marker.replace(path, "本机路径")
        assertEquals(literal, visibleSteerSearchText(literal, null))
        assertEquals(literal, visibleSteerSearchText(literal, preview))
    }
}
