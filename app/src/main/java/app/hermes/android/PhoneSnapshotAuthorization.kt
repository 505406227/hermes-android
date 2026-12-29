package app.hermes.android

import org.json.JSONArray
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

internal fun PhonePrompts.snapshotFingerprint(first: Boolean): String =
    phoneTextDigest(
        JSONArray()
            .put(first)
            .put(firstEnabled)
            .put(firstTurn)
            .put(mobileReading)
            .put(language)
            .put(everyEnabled)
            .put(everyTurn)
            .put(time)
            .put(timeZone)
            .put(deviceState)
            .put(location)
            .put(reuseMinutes)
            .put(precision.name)
            .put(
                JSONArray().apply {
                    blocks.forEach { block ->
                        put(
                            JSONObject()
                                .put("title", block.title)
                                .put("body", block.body)
                                .put("phase", block.phase.name)
                                .put("enabled", block.enabled)
                                .put("group", block.group)
                                .put("any", block.any)
                                .put(
                                    "conditions",
                                    JSONArray().apply {
                                        block.conditions.forEach { put(it.toString()) }
                                    },
                                ),
                        )
                    }
                },
            ).put(
                JSONObject().apply {
                    readingOverrides.toSortedMap(compareBy { it.name }).forEach { (part, text) ->
                        put(part.name, text)
                    }
                },
            ).put(JSONArray(readingDisabled.map { it.name }.sorted()))
            .toString(),
    )

internal fun PhonePrompts.matchesPromptSnapshot(
    prompt: String,
    fingerprint: String?,
    first: Boolean,
): Boolean {
    if (prompt.isBlank()) return true
    if (fingerprint.isNullOrBlank()) return false
    return snapshotFingerprint(first) == fingerprint
}

internal fun JSONObject.writePhoneSnapshot(
    prompt: String,
    precision: PhoneLocationPrecision?,
    fingerprint: String? = null,
    first: Boolean = false,
) {
    if (prompt.isEmpty()) return
    put("phonePrompt", prompt)
    put("locationUse", precision?.name ?: "none")
    if (!fingerprint.isNullOrBlank()) {
        put("phonePromptFingerprint", fingerprint)
        put("phonePromptFirst", first)
    }
}

internal fun JSONObject.readPhonePromptFingerprint(): String? = optString("phonePromptFingerprint", "").takeIf(String::isNotBlank)

internal fun JSONObject.readPhonePromptFirst(): Boolean = optBoolean("phonePromptFirst", false)

internal fun JSONObject.readPhoneLocationUse(): PhoneLocationPrecision? {
    if (has("locationUse")) {
        val saved = optString("locationUse")
        if (saved == "none") return null
        return PhoneLocationPrecision.entries.firstOrNull { it.name == saved } ?: PhoneLocationPrecision.PRECISE
    }
    // Old drafts used separate, fixed-prefix lines for these fields.
    val lines = optString("phonePrompt", "").lineSequence()
    if (lines.any {
            it.contains("<location precision=\"precise\"") ||
                (it.startsWith("手机位置 ") && "定位时间" in it)
        }
    ) {
        return PhoneLocationPrecision.PRECISE
    }
    return PhoneLocationPrecision.APPROXIMATE.takeIf {
        lines.any { it.startsWith("手机近似位置 ") || it.contains("<location precision=\"city\"") }
    }
}
