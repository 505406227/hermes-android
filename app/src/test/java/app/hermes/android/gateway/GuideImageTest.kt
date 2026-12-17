package app.hermes.android.gateway

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class GuideImageTest {
    private val provider = Provider(PhoneProtocol.OLLAMA.toHttpUrl(), "sample", "")
    private val prompt = """{"mode":"chat","question":"https://example.invalid/a.jpg"}"""
    private val input = JSONObject().put("model", "sample").put("effort", "low").put("prompt", prompt)

    // JVM tests substitute Android's dimension decoder. The device test checks a real encoded bitmap.
    private fun marked(size: Int = 64) = ByteArray(size).apply {
        this[0] = 0xff.toByte()
        this[1] = 0xd8.toByte()
        this[2] = 0xff.toByte()
        this[size - 2] = 0xff.toByte()
        this[size - 1] = 0xd9.toByte()
    }

    @Test fun textNeverBecomesAnImageAndOnlyTheSuppliedBytesCanBecomeAnImagePart() {
        val normal = checkNotNull(guidePayload(provider, input))
        assertEquals(prompt, normal.getJSONArray("messages").getJSONObject(1).getString("content"))
        val bytes = marked()
        val crop = checkNotNull(GuideImage.read(bytes) { 32 to 64 })
        val image = checkNotNull(guidePayload(provider, input, crop))
        val content = image.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(2, content.length())
        assertEquals(prompt, content.getJSONObject(0).getString("text"))
        val inline = content.getJSONObject(1)
        assertEquals("image_url", inline.getString("type"))
        val encoded = inline.getJSONObject("image_url").getString("url")
        assertEquals("data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes), encoded)
        assertFalse(image.has("tools"))
        assertEquals("low", image.getString("reasoning_effort"))
    }

    @Test fun byteAndDimensionLimitsApplyBeforeConstructingARequest() {
        val side = PhoneProtocol.GUIDE_IMAGE_SIDE
        val size = PhoneProtocol.GUIDE_IMAGE_BYTES
        assertNotNull(GuideImage.read(marked(size)) { side to side })
        assertNull(GuideImage.read(marked(size + 1)) { error("Oversize reached decoder") })
        assertNull(GuideImage.read(prompt.toByteArray()) { error("Text reached decoder") })
        assertNull(GuideImage.read(marked().dropLast(1).toByteArray()) { error("Incomplete image") })
        assertNull(GuideImage.read(marked()) { null })
        assertNull(GuideImage.read(marked()) { side + 1 to 64 })
        assertNull(GuideImage.read(marked()) { 64 to side + 1 })
        assertNull(GuideImage.read(marked()) { 0 to 64 })
    }

    @Test fun visionDeclarationsAreModelAndRouteSpecificAndDoNotUseModelNames() {
        val first = "custom:one"
        val second = "custom:two"
        fun row(provider: String, port: Int, supported: Boolean) = JSONObject()
            .put("slug", provider).put("source", "user-config").put("is_user_defined", true)
            .put("api_url", "http://127.0.0.1:$port/v1")
            .put("models", JSONArray().put("multi").put("vision").put("unknown")
                .put(JSONObject().put("id", "inline").put("supports_vision", true)))
            .put("capabilities", JSONObject()
                .put("multi", JSONObject().put("supports_vision", supported))
                .put("unknown", JSONObject().put("supports_vision", "yes"))
                .put("vision", JSONObject().put("reasoning", true)))
        val raw = JSONObject().put("providers", JSONArray().put(row(first, 31001, true)).put(row(second, 31002, false)))
        val catalog = GuideCatalog.read("default", raw)
        assertEquals(true, catalog.vision(first, "multi"))
        assertEquals(false, catalog.vision(second, "multi"))
        assertEquals(true, catalog.vision(second, "inline"))
        assertNull(catalog.vision(first, "vision"))
        assertNull(catalog.vision(first, "unknown"))
        assertNull(catalog.vision("custom:other", "multi"))
        assertNull(GuideCatalog.read("other", raw).vision(first, "multi"))
    }
}
