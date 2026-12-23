package app.hermes.android.gateway

import android.util.JsonReader
import android.util.JsonToken
import app.hermes.android.StrictJsonReader
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject

/** A streaming read of the top-level selector only. Never duplicate a 32 MiB
 * multimodal request as a String, parse the user text, or rewrite the request. */
internal fun relayRequestModel(body: ByteArray): String? {
    // Never let the observer scan an image, audio file or very large prompt
    // synchronously on the relay thread. Unknown inputs still pass through.
    if (body.size > 512 * 1024) return null
    return try {
        JsonReader(body.inputStream().reader(Charsets.UTF_8)).use { json ->
            var result: String? = null
            json.beginObject()
            while (json.hasNext()) {
                if (json.nextName() == "model") {
                    if (result != null || json.peek() != JsonToken.STRING) return null
                    val model = json.nextString()
                    if (!PhoneProtocol.modelId.matches(model)) return null
                    result = model
                } else {
                    json.skipValue()
                }
            }
            json.endObject()
            if (json.peek() == JsonToken.END_DOCUMENT) result else null
        }
    } catch (_: Exception) {
        null
    }
}

/** Observe only a bounded frame at a time. Forwarding is independent of parsing.
 * A successful HTTP status, a directory, a heartbeat, a bare [DONE] marker and
 * truncated assistant output are all insufficient to confirm an inference. */
internal class RelayReply(
    private val mode: String,
    private val streaming: Boolean,
) {
    private val pending = Buffer()
    private var invalid = false
    private var output = false
    private var complete = false
    private var messageStarted = false

    fun read(source: Buffer) {
        if (invalid) return
        try {
            source.copyTo(pending, 0, source.size)
            if (streaming) {
                while (pending.indexOf('\n'.code.toByte()) >= 0) {
                    val line = pending.readUtf8LineStrict(LIMIT)
                    if (line.startsWith("data:")) {
                        val data = line.removePrefix("data:").trim()
                        if (data.isNotEmpty() && data != "[DONE]") consume(data)
                    }
                }
            }
            if (pending.size > LIMIT) discard()
        } catch (_: Exception) {
            discard()
        }
    }

    fun confirmed(): Boolean {
        if (invalid) return false
        try {
            if (!streaming) {
                consume(pending.readUtf8())
            } else if (!pending.exhausted()) {
                return false
            }
            return !invalid && output && complete
        } catch (_: Exception) {
            return false
        } finally {
            pending.clear()
        }
    }

    private fun discard() {
        invalid = true
        pending.clear()
    }

    private fun consume(raw: String) {
        val data =
            StrictJsonReader(raw, maxDepth = 32, maxKeys = 512, maxItems = 1024).read() as? JSONObject
                ?: return discard()
        val type = data.opt("type")
        if (!data.isNull("error") || type == "error" || type == "response.failed" || type == "response.incomplete") {
            return discard()
        }
        when (mode) {
            Provider.API_MODE_CHAT_COMPLETIONS -> {
                val choice = data.optJSONArray("choices")?.optJSONObject(0) ?: return
                if (choice.has("index") && choice.optInt("index", -1) != 0) return
                val message = choice.optJSONObject(if (streaming) "delta" else "message")
                if (message != null) {
                    if ((!streaming || message.has("role")) && message.opt("role") != "assistant") return discard()
                    if (message.hasText("content") ||
                        message.hasText("reasoning_content") ||
                        message.some("tool_calls") { it.optJSONObject("function")?.hasText("name") == true } ||
                        message.hasContent()
                    ) {
                        output = true
                    }
                }
                if ((choice.opt("finish_reason") as? String) in setOf("stop", "length", "tool_calls", "function_call")) complete = true
            }
            Provider.API_MODE_ANTHROPIC_MESSAGES -> {
                if (!streaming) {
                    if (data.opt("role") == "assistant" && data.hasContent() && data.hasText("stop_reason")) {
                        output = true
                        complete = true
                    }
                } else {
                    when (type) {
                        "message_start" -> messageStarted = data.optJSONObject("message")?.opt("role") == "assistant"
                        "content_block_start" -> if (data.optJSONObject("content_block")?.hasText("name") == true) output = true
                        "content_block_delta" ->
                            data.optJSONObject("delta")?.let {
                                if (it.hasText("text") || it.hasText("thinking") || it.hasText("partial_json")) output = true
                            }
                        "message_stop" -> complete = messageStarted
                    }
                }
            }
            Provider.API_MODE_CODEX_RESPONSES -> {
                val result =
                    if (!streaming) {
                        data
                    } else if (type == "response.completed") {
                        data.optJSONObject("response")
                    } else {
                        null
                    }
                if (streaming && type == "response.output_text.delta" && data.hasText("delta")) output = true
                if (result != null && result.opt("status") == "completed" && result.isNull("error")) {
                    if (result.some("output") {
                            when (it.opt("type")) {
                                "message" -> it.opt("role") == "assistant" && it.hasContent()
                                "function_call" -> it.hasText("name")
                                else -> false
                            }
                        }
                    ) {
                        output = true
                    }
                    complete = true
                }
            }
        }
    }

    private fun JSONObject.hasText(key: String): Boolean = (opt(key) as? String)?.isNotBlank() == true

    private fun JSONObject.hasContent(): Boolean =
        some("content") {
            it.hasText("text") || it.hasText("thinking") || it.opt("type") == "tool_use" && it.hasText("name")
        }

    private inline fun JSONObject.some(
        key: String,
        matches: (JSONObject) -> Boolean,
    ): Boolean {
        val items = opt(key) as? JSONArray ?: return false
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index) ?: continue
            if (matches(item)) return true
        }
        return false
    }

    private companion object {
        const val LIMIT = 128L * 1024
    }
}
