package app.hermes.android

import org.json.JSONObject

internal fun PhonePrompts.permitsSnapshot(
    required: PhoneLocationPrecision?,
    coarse: Boolean,
    fine: Boolean,
): Boolean =
    when (required) {
        null -> true
        PhoneLocationPrecision.APPROXIMATE -> everyEnabled && location && (coarse || fine)
        PhoneLocationPrecision.PRECISE -> everyEnabled && location && precision == PhoneLocationPrecision.PRECISE && fine
    }

internal fun JSONObject.writePhoneSnapshot(
    prompt: String,
    precision: PhoneLocationPrecision?,
) {
    if (prompt.isEmpty()) return
    put("phonePrompt", prompt)
    put("locationUse", precision?.name ?: "none")
}

internal fun JSONObject.readPhoneLocationUse(): PhoneLocationPrecision? {
    if (has("locationUse")) {
        val saved = optString("locationUse")
        if (saved == "none") return null
        return PhoneLocationPrecision.entries.firstOrNull { it.name == saved } ?: PhoneLocationPrecision.PRECISE
    }
    // Old drafts used separate, fixed-prefix lines for these fields.
    val lines = optString("phonePrompt", "").lineSequence()
    if (lines.any { it.contains("<location precision=\"precise\"") || (it.startsWith("手机位置 ") && "定位时间" in it) }) return PhoneLocationPrecision.PRECISE
    return PhoneLocationPrecision.APPROXIMATE.takeIf { lines.any { it.startsWith("手机近似位置 ") || it.contains("<location precision=\"city\"") } }
}
