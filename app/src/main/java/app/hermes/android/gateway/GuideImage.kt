package app.hermes.android.gateway

import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Only an in-memory, explicitly cropped JPEG can become an image part. */
internal class GuideImage private constructor(private val bytes: ByteArray) {
    fun content(prompt: String): JSONArray {
        val encoded = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes)
        return JSONArray()
            .put(JSONObject().put("type", "text").put("text", prompt))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", encoded)))
    }

    companion object {
        fun read(
            bytes: ByteArray,
            inspect: (ByteArray) -> Pair<Int, Int>? = ::jpegBounds,
        ): GuideImage? {
            if (bytes.size !in 16..PhoneProtocol.GUIDE_IMAGE_BYTES ||
                bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() || bytes[2] != 0xff.toByte() ||
                bytes[bytes.size - 2] != 0xff.toByte() || bytes.last() != 0xd9.toByte()
            ) return null
            val (width, height) = inspect(bytes) ?: return null
            val range = 1..PhoneProtocol.GUIDE_IMAGE_SIDE
            return if (width in range && height in range) GuideImage(bytes) else null
        }

        private fun jpegBounds(bytes: ByteArray): Pair<Int, Int>? {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            return if (options.outMimeType == "image/jpeg") options.outWidth to options.outHeight else null
        }
    }
}

/** No model-name heuristics. An absent declaration remains unknown, including on Hermes 1.0.4. */
internal class GuideCatalog(
    val ports: Map<String, Int> = emptyMap(),
    private val vision: Map<Pair<String, String>, Boolean> = emptyMap(),
) {
    fun vision(provider: String, model: String): Boolean? = vision[provider to model]

    companion object {
        fun read(profile: String, raw: JSONObject): GuideCatalog {
            val ports = guidePorts(profile, raw)
            if (ports.isEmpty()) return GuideCatalog()
            val rows = raw.optJSONArray("providers") ?: return GuideCatalog()
            val capabilities = mutableMapOf<Pair<String, String>, Boolean>()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val provider = row.opt("slug") as? String ?: continue
                if (provider !in ports) continue
                val models = row.optJSONArray("models") ?: continue
                val declared = row.optJSONObject("capabilities")
                for (i in 0 until models.length()) {
                    val model = models.opt(i)
                    val card = model as? JSONObject
                    val id = (model as? String) ?: (card?.opt("id") as? String) ?:
                        (card?.opt("name") as? String) ?: (card?.opt("model") as? String) ?: continue
                    val detail = declared?.optJSONObject(id)
                    val flag = detail?.opt("supports_vision") as? Boolean
                    val inline = card?.opt("supports_vision") as? Boolean
                    if (flag == null && inline == null) continue
                    val key = provider to id
                    capabilities[key] = flag != false && inline != false && capabilities[key] != false
                }
            }
            return GuideCatalog(ports, capabilities)
        }
    }
}
