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
                key == KEY_SESSIONS -> mergeSavedSessions(old as String, current as String)
                key.startsWith(KEY_SESSIONS_CORRUPT_BACKUP_PREFIX) -> throw conflictingLegacyData()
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
            when {
                key.endsWith("dismissed_v1") ->
                    JSONArray((strings(JSONArray(current as String)) + strings(JSONArray(old as String))).distinct()).toString()
                key.endsWith("items_v1") ->
                    mergeRows(JSONArray(old as String), JSONArray(current as String), "timestamp_ms") {
                        it.getString("profile") + "\u0000" + it.getString("session_id") + "\u0000" + it.getString("id")
                    }.toString()
                else -> throw conflictingLegacyData()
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

private fun JSONObject.isMalformedHeldEdit(): Boolean {
    val marker = opt("heldEdit") ?: return false
    if (marker !is Boolean) return true
    if (!marker) return false
    if (has("ws") || has("observeWs") || has("firstPhone")) return true
    val flags =
        listOf(
            "running",
            "localArchive",
            "archivedRun",
            "desktopUnconfirmed",
            "legacyDirectory",
            "legacyUnattachable",
            "archived",
            "sourceUnverified",
            "forkQuarantined",
            "viewOnly",
        )
    return (has("updatedAt") && opt("updatedAt") !is Number) ||
        flags.any { has(it) && opt(it) !is Boolean } ||
        listOf("botProfile", "ck", "pt", "unmovedDraftSlot", "unmovedDraftSource", "rid").any { has(it) && opt(it) !is String }
}

private fun canonicalJsonKey(value: Any?): String =
    when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject ->
            value
                .keys()
                .asSequence()
                .toList()
                .sorted()
                .joinToString(prefix = "{", postfix = "}") { key ->
                    JSONObject.quote(key) + ":" + canonicalJsonKey(value.opt(key))
                }
        is JSONArray ->
            (0 until value.length()).joinToString(prefix = "[", postfix = "]") { idx ->
                canonicalJsonKey(value.opt(idx))
            }
        is String -> "s:" + JSONObject.quote(value)
        is Boolean -> "b:$value"
        is Number -> "n:$value"
        else -> "o:${value::class.java.name}:$value"
    }

private fun mergeSavedSessions(
    old: String,
    current: String,
): String {
    val unparsed = linkedMapOf<String, Any>()
    val heldEdits = linkedMapOf<ReturnedCheckpoint, Pair<SavedSession, JSONObject>>()
    val currentNormals = mutableListOf<Pair<SavedSession, JSONObject>>()
    val oldNormals = mutableListOf<Pair<SavedSession, JSONObject>>()

    fun addUnparsed(raw: Any) {
        val key = canonicalJsonKey(raw)
        if (key !in unparsed) unparsed[key] = raw
    }

    fun collect(
        array: JSONArray,
        normals: MutableList<Pair<SavedSession, JSONObject>>,
    ) {
        for (i in 0 until array.length()) {
            val raw = array.opt(i) ?: JSONObject.NULL
            val obj = raw as? JSONObject
            val item = obj?.takeUnless { it.isMalformedHeldEdit() }?.let(::decodeSavedSession)
            if (obj == null || item == null) {
                addUnparsed(raw)
                continue
            }
            if (obj.opt("heldEdit") == true) {
                val checkpoint = item.displacedCheckpoint()
                when {
                    item.hasLiveCheckpoint() ||
                        (obj.has("unmovedDraftSlot") && obj.opt("unmovedDraftSlot") != item.unmovedDraftSlot) ||
                        (obj.has("unmovedDraftSource") && obj.opt("unmovedDraftSource") != item.unmovedDraftSource) ->
                        addUnparsed(obj)
                    checkpoint != null -> {
                        val previous = heldEdits[checkpoint]
                        if (previous == null || item.updatedAt > previous.first.updatedAt) {
                            heldEdits[checkpoint] = item to obj
                        }
                    }
                    else -> addUnparsed(obj)
                }
                continue
            }
            normals += item to obj
        }
    }

    collect(JSONArray(current), currentNormals)
    collect(JSONArray(old), oldNormals)

    val conflicts = conflictingDraftSlots(oldNormals.map { it.first }, currentNormals.map { it.first })
    val grouped = linkedMapOf<String, MutableList<Triple<Boolean, SavedSession, JSONObject>>>()

    fun addNormal(
        fromCurrent: Boolean,
        entry: Pair<SavedSession, JSONObject>,
    ) {
        val resolved =
            if (entry.first.unmovedDraftSlot != null && entry.first.unmovedDraftSlot in conflicts) {
                entry.first.copy(unmovedDraftSlot = null, unmovedDraftSource = null)
            } else {
                entry.first
            }
        grouped.getOrPut(resolved.localSlot) { mutableListOf() }.add(Triple(fromCurrent, resolved, entry.second))
    }

    currentNormals.forEach { addNormal(fromCurrent = true, it) }
    oldNormals.forEach { addNormal(fromCurrent = false, it) }

    val activeRows = mutableListOf<JSONObject>()
    val activeCheckpoints = mutableSetOf<ReturnedCheckpoint>()

    fun retainDisplaced(row: SavedSession) {
        val checkpoint = row.displacedCheckpoint() ?: return
        if (checkpoint in activeCheckpoints) return
        val previous = heldEdits[checkpoint]
        if (previous == null || row.updatedAt > previous.first.updatedAt) {
            heldEdits[checkpoint] = row to encodeSavedSession(row).put("heldEdit", true)
        }
    }

    for (entries in grouped.values) {
        if (entries.any { it.second.hasLiveCheckpoint() }) {
            val curItems = entries.filter { it.first }.map { it.second }
            val oldItems = entries.filterNot { it.first }.map { it.second }
            val merged = mergeSlotLiveReceipts(oldItems, curItems)
            for (row in merged) {
                row.displacedCheckpoint()?.let(activeCheckpoints::add)
                activeRows += encodeSavedSession(row)
            }
            for ((_, row, _) in entries) {
                if (!row.hasLiveCheckpoint()) retainDisplaced(row)
            }
        } else if (entries.size == 1) {
            val single = entries.single()
            single.second.displacedCheckpoint()?.let(activeCheckpoints::add)
            val original = single.third
            activeRows +=
                if (single.second.unmovedDraftSlot == null && original.has("unmovedDraftSlot")) {
                    JSONObject(original.toString()).apply {
                        remove("unmovedDraftSlot")
                        remove("unmovedDraftSource")
                    }
                } else {
                    original
                }
        } else {
            val sorted = entries.sortedByDescending { it.second.updatedAt }
            var merged = sorted.first().second
            for (i in 1 until sorted.size) {
                merged = mergeColdStartupSavedSession(disk = sorted[i].second, memory = merged, sameSide = false)
            }
            merged.displacedCheckpoint()?.let(activeCheckpoints::add)
            activeRows += encodeSavedSession(merged)
            for (i in 1 until sorted.size) {
                val displaced = sorted[i].second
                if (!displaced.localArchive &&
                    displaced.botProfile == merged.botProfile &&
                    displaced.sid == merged.sid
                ) {
                    retainDisplaced(displaced)
                }
            }
        }
    }

    val out = JSONArray()
    activeRows.forEach(out::put)
    for ((checkpoint, pair) in heldEdits) {
        if (checkpoint !in activeCheckpoints) out.put(pair.second)
    }
    unparsed.values.forEach(out::put)
    return out.toString()
}

private fun draftSlots(table: JSONObject): JSONObject {
    if (table.has("slots")) return table.getJSONObject("slots")
    val entry = requireNotNull(decodeDraft(table))
    val key =
        entry.createKey.ifBlank {
            if (entry.text.isEmpty()) {
                "files:" + phoneTextDigest("pending-draft\u0000" + encodeDraft(entry.copy(updatedAt = 0L)).toString()).take(32)
            } else {
                "text:${entry.text.hashCode()}"
            }
        }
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
