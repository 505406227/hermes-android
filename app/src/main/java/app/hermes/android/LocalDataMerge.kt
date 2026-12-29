package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

/** The second source is the account's active space while recovery was deferred. */
internal fun mergeAccountPreference(
    kind: String,
    key: String,
    old: Any?,
    current: Any?,
): Any? {
    if (old == null || old == current) return current
    if (old is Set<*> && current is Set<*>) return old + current
    return when (kind) {
        "chat" ->
            when {
                key == KEY_SESSIONS ->
                    mergeRows(JSONArray(old as String), JSONArray(current as String), "updatedAt") {
                        requireNotNull(decodeSavedSession(it)).localSlot
                    }.toString()
                key.startsWith(KEY_SESSIONS_CORRUPT_BACKUP_PREFIX) -> current
                key == KEY_PENDING_CAMERA_CAPTURES -> mergePendingCameraCaptures(old as String, current as String)
                key == KEY_DRAFT -> mergeDraftTables(JSONObject(old as String), JSONObject(current as String)).toString()
                key.startsWith("mo_composer_queue:") -> mergeQueues(JSONObject(old as String), JSONObject(current as String))
                key.startsWith("mo_composer_attachments:") -> mergeRows(JSONArray(old as String), JSONArray(current as String)).toString()
                key == SHARED_INBOX -> mergeShares(old as String, current as String)
                key.startsWith("mo_current_") || key.startsWith("bot.") -> current
                else -> throw conflictingLegacyData()
            }
        "workrooms" ->
            when {
                key.startsWith("decisions:") ->
                    mergeRows(JSONArray(old as String), JSONArray(current as String)) { it.getString("event") }.toString()
                key.startsWith("reviews:") || key.startsWith("originals:") || key.startsWith("files:") ->
                    mergeRows(JSONArray(old as String), JSONArray(current as String)).toString()
                else -> throw conflictingLegacyData()
            }
        "listening" -> {
            if (key != "order") return current
            val ordered = strings(JSONArray(current as String)) + strings(JSONArray(old as String))
            JSONArray(ordered.distinct()).toString()
        }
        "results" -> if (key == "since" && old is Long && current is Long) minOf(old, current) else current
        "library_artifacts" ->
            if (key.endsWith("dismissed_v1")) {
                JSONArray((strings(JSONArray(current as String)) + strings(JSONArray(old as String))).distinct()).toString()
            } else {
                mergeRows(JSONArray(old as String), JSONArray(current as String), "timestamp_ms") {
                    it.getString("profile") + "\u0000" + it.getString("session_id") + "\u0000" + it.getString("id")
                }.toString()
            }
        // Templates and shelves already have a preference per id. Cached directories are complete permission snapshots.
        "templates", "shelves", "readingPositions", "bot-profiles", "groups.index", "groups.history", "subagentScrollAnchors" -> current
        else ->
            when {
                kind.startsWith("branch:") && key == "parallel_plans_v1" ->
                    mergeRows(JSONArray(old as String), JSONArray(current as String)).toString()
                kind.startsWith("workspace:") || kind.startsWith("log:") -> current
                else -> throw conflictingLegacyData()
            }
    }
}

private fun strings(array: JSONArray): List<String> = List(array.length()) { array.get(it) as String }

private fun mergeRows(
    old: JSONArray,
    current: JSONArray,
    timestamp: String? = null,
    id: (JSONObject) -> String = { it.getString("id") },
): JSONArray {
    val rows = linkedMapOf<String, JSONObject>()
    for (source in listOf(current, old)) {
        for (row in groupObjects(source)) {
            val key = id(row)
            require(key.isNotBlank())
            val previous = rows[key]
            if (previous == null || timestamp != null && row.optLong(timestamp) > previous.optLong(timestamp)) rows[key] = row
        }
    }
    return JSONArray(rows.values.toList())
}

private fun draftSlots(table: JSONObject): JSONObject {
    if (table.has("slots")) return table.getJSONObject("slots")
    val entry = requireNotNull(decodeDraft(table))
    val key = entry.createKey.ifBlank { "text:${entry.text.hashCode()}" }
    return JSONObject().put(key, table)
}

private fun mergeDraftTables(
    old: JSONObject,
    current: JSONObject,
): JSONObject {
    val slots = draftSlots(current)
    val older = draftSlots(old)
    for (key in older.keys()) {
        val row = older.getJSONObject(key)
        if (!slots.has(key) || row.optLong("updatedAt") > slots.getJSONObject(key).optLong("updatedAt")) slots.put(key, row)
    }
    return JSONObject().put("v", 2).put("slots", slots)
}

private fun mergeQueues(
    old: JSONObject,
    current: JSONObject,
): String {
    val merged = mergeRows(old.getJSONArray("entries"), current.getJSONArray("entries"))
    val earlierSteer = old.optJSONObject("steer")
    val activeSteer = current.optJSONObject("steer")
    if (earlierSteer != null && activeSteer != null && earlierSteer.toString() != activeSteer.toString()) throw conflictingLegacyData()
    val steer = activeSteer ?: earlierSteer
    if (steer != null && groupObjects(merged).any { it.getString("id") == steer.getString("id") }) throw conflictingLegacyData()
    // A merged queue must be reviewed before auto-drain. A pending steer retains its delivery uncertainty.
    return JSONObject()
        .put("entries", merged)
        .put("paused", true)
        .put("steer", steer)
        .toString()
}

private fun mergeShares(
    old: String,
    current: String,
): String {
    val earlier = SharedContentLedger.decode(old)
    val active = SharedContentLedger.decode(current)
    val handled = (earlier.handled + active.handled).distinct()
    val consumed = (earlier.handled - earlier.batches.map { it.id }.toSet()) + (active.handled - active.batches.map { it.id }.toSet())
    val pending = (active.batches + earlier.batches).distinctBy { it.id }.filterNot { it.id in consumed }
    return SharedContentLedger(pending, handled, maxOf(earlier.generation, active.generation)).encode()
}

private fun pendingCaptureStatusRank(row: JSONObject): Int =
    when (row.optString("status")) {
        PendingCaptureStatus.FAILED_RETRYABLE.name,
        PendingCaptureStatus.CAPTURED_PENDING.name,
        -> 1
        PendingCaptureStatus.LAUNCHED.name -> 0
        else -> 0
    }

private fun mergePendingCameraCaptures(
    old: String,
    current: String,
): String {
    val rows = linkedMapOf<String, JSONObject>()
    for (source in listOf(JSONArray(current), JSONArray(old))) {
        for (row in groupObjects(source)) {
            val requestId = row.optString("requestId")
            require(requestId.isNotBlank())
            val previous = rows[requestId]
            val replace =
                previous == null ||
                    (row.has("stagedAttachment") && !previous.has("stagedAttachment")) ||
                    (
                        row.has("stagedAttachment") == previous.has("stagedAttachment") &&
                            (
                                row.optLong("createdAtMs") > previous.optLong("createdAtMs") ||
                                    (
                                        row.optLong("createdAtMs") == previous.optLong("createdAtMs") &&
                                            pendingCaptureStatusRank(row) > pendingCaptureStatusRank(previous)
                                    )
                            )
                    )
            if (replace) rows[requestId] = row
        }
    }
    return JSONArray(rows.values.toList()).toString()
}
