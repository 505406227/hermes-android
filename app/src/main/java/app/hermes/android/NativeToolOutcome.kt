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

internal enum class NativeToolOutcome(
    val wireStatus: String,
    val countsAsFailed: Boolean,
) {
    Completed("completed", countsAsFailed = false),
    Failed("failed", countsAsFailed = true),
    Declined("declined", countsAsFailed = false),
    Paused("paused", countsAsFailed = true),
}

internal fun nativeToolOutcomeFromPreviewStatus(status: String?): NativeToolOutcome? =
    when (status?.lowercase()) {
        "completed" -> NativeToolOutcome.Completed
        "failed" -> NativeToolOutcome.Failed
        "declined" -> NativeToolOutcome.Declined
        "paused" -> NativeToolOutcome.Paused
        else -> null
    }

/**
 * Live tool.complete includes an authoritative verdict. Flat history may only
 * retain the result. Follow Hermes agent.display's structured checks without
 * treating words in a file, nested error fields or progress text as failures.
 */
private fun isComputerUseFailurePayload(data: JSONObject): Boolean =
    data.opt("ok") == false && (data.hasValue("code") || data.hasValue("message"))

private fun computerUseOutcome(data: JSONObject): NativeToolOutcome =
    if (data.nativeText("code") == "paused_by_user") NativeToolOutcome.Paused else NativeToolOutcome.Failed

internal fun classifyNativeToolOutcome(
    name: String,
    result: Any?,
    verdict: Boolean? = null,
): NativeToolOutcome {
    if (verdict == true) return NativeToolOutcome.Failed
    val data = nativeToolObject(result)
    if (verdict == false) {
        if (data != null && (data.opt("declined") == true || data.opt("guardrail_refusal") == true)) {
            return NativeToolOutcome.Declined
        }
        return if (name == "computer_use" && data != null && isComputerUseFailurePayload(data)) {
            computerUseOutcome(data)
        } else {
            NativeToolOutcome.Completed
        }
    }
    if (data == null) return NativeToolOutcome.Completed
    if (data.opt("guardrail_refusal") == true || data.opt("declined") == true) {
        return NativeToolOutcome.Declined
    }
    val error = data.hasValue("error")
    if (!error && (name == "write_file" && data.has("bytes_written") || name == "patch" && data.opt("success") == true)) {
        return NativeToolOutcome.Completed
    }
    if (data.opt("is_error") == true) return NativeToolOutcome.Failed
    if (data.hasValue("user_summary")) return NativeToolOutcome.Failed
    if (name == "terminal") {
        val exit = data.opt("exit_code") as? Number ?: return NativeToolOutcome.Completed
        return if (exit.toLong() != 0L) NativeToolOutcome.Failed else NativeToolOutcome.Completed
    }
    if (name == "computer_use" && isComputerUseFailurePayload(data)) return computerUseOutcome(data)
    if (error || data.opt("success") == false && data.hasValue("message")) return NativeToolOutcome.Failed
    when (data.nativeText("status").lowercase()) {
        "error", "failed" -> return NativeToolOutcome.Failed
    }
    val batch = data.optJSONArray("results") ?: return NativeToolOutcome.Completed
    val allFailed = batch.length() > 0 && (0 until batch.length()).all { batch.optJSONObject(it)?.hasValue("error") == true }
    return if (allFailed) NativeToolOutcome.Failed else NativeToolOutcome.Completed
}

internal fun nativeToolFailed(
    name: String,
    result: Any?,
    verdict: Boolean? = null,
): Boolean = classifyNativeToolOutcome(name, result, verdict).countsAsFailed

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
