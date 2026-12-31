package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

// gateway.session_tool_events bounds the viewer copy by Python Unicode characters.
private const val MAX_TOOL_RESULT_CHARS = 64 * 1024

internal fun nativeToolObject(result: Any?): JSONObject? {
    if (result is JSONObject) return result
    if (result !is String ||
        result.length > 2 * MAX_TOOL_RESULT_CHARS ||
        result.firstOrNull { !it.isWhitespace() } != '{' ||
        result.codePointCount(0, result.length) > MAX_TOOL_RESULT_CHARS
    ) {
        return null
    }
    return try {
        StrictJsonReader(result).read() as? JSONObject
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: org.json.JSONException) {
        null
    }
}

/**
 * Live tool.complete includes an authoritative verdict. Flat history may only
 * retain the result. Follow Hermes agent.display's structured checks without
 * treating words in a file, nested error fields or progress text as failures.
 */
private fun isComputerUseFailurePayload(data: JSONObject): Boolean =
    data.opt("ok") == false && (data.hasValue("code") || data.hasValue("message"))

internal fun nativeToolFailed(
    name: String,
    result: Any?,
    verdict: Boolean? = null,
): Boolean {
    if (verdict == true) return true
    if (verdict == false && name != "computer_use") return false
    val data = nativeToolObject(result)
    if (verdict == false) {
        return data != null &&
            data.opt("guardrail_refusal") != true &&
            data.opt("declined") != true &&
            isComputerUseFailurePayload(data)
    }
    if (data == null) return false
    if (data.opt("guardrail_refusal") == true || data.opt("declined") == true) return false
    val error = data.hasValue("error")
    if (!error && (name == "write_file" && data.has("bytes_written") || name == "patch" && data.opt("success") == true)) {
        return false
    }
    if (data.opt("is_error") == true) return true
    if (data.hasValue("user_summary")) return true
    if (name == "terminal") {
        val exit = data.opt("exit_code") as? Number ?: return false
        return exit.toLong() != 0L
    }
    if (name == "computer_use" && isComputerUseFailurePayload(data)) return true
    if (error || data.opt("success") == false && data.hasValue("message")) return true
    when (data.nativeText("status").lowercase()) {
        "error", "failed" -> return true
    }
    val batch = data.optJSONArray("results") ?: return false
    return batch.length() > 0 && (0 until batch.length()).all { batch.optJSONObject(it)?.hasValue("error") == true }
}

private fun JSONObject.hasValue(key: String): Boolean =
    when (val value = opt(key)) {
        null, JSONObject.NULL -> false
        is String -> value.isNotBlank()
        is Boolean -> value
        is Number -> value.toDouble() != 0.0
        is JSONObject -> value.length() > 0
        is JSONArray -> value.length() > 0
        else -> false
    }
