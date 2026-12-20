package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

internal data class NativeReplayCursor(
    val account: String,
    val profile: String,
    val session: String,
    val epoch: String,
    val sequence: Long,
)

internal fun SessionState.reconnectCursor(
    account: String,
    checkpoint: NativeCheckpoint?,
    turn: NativeTurnStream?,
): NativeReplayCursor? {
    val profile = botProfile ?: return null
    val sid = sessionId?.takeIf(String::isNotBlank) ?: return null
    if (checkpoint == null ||
        checkpoint.plainDesktop ||
        !checkpoint.maybeAccepted ||
        placeholderSid ||
        previewUnavailable ||
        hostedRoomKey != null ||
        directoryLegacy
    ) {
        return null
    }
    val known = turn?.takeIf { it.admissionId.isNotBlank() && it.epoch.isNotBlank() }
    val epoch = known?.epoch ?: checkpoint.epoch
    val sequence = known?.sequence ?: checkpoint.firstSequence
    if (epoch.isBlank() || sequence < 0) return null
    return NativeReplayCursor(account, profile, sid, epoch, sequence)
}

internal fun mobileIdentity(): JSONObject =
    JSONObject().put("name", "hermes-android").put("kind", "mobile").apply {
        BuildConfig.VERSION_NAME
            .takeIf {
                it.length in 1..64 && it.all { char -> char in '!'..'~' }
            }?.let { put("version", it) }
    }

/** One physical connection and one authenticated Bot. No cursor survives the socket. */
internal class NativeHello(
    private val account: String?,
    private val profile: String,
) {
    private class Request(
        val cursor: NativeReplayCursor,
        val active: () -> Boolean,
    )

    private val waiting = mutableListOf<Request>()
    private var sent: Map<String, NativeReplayCursor>? = null
    private val windows = mutableMapOf<NativeReplayCursor, JSONObject>()

    @Synchronized
    fun offer(
        cursor: NativeReplayCursor,
        active: () -> Boolean,
    ) {
        if (sent != null ||
            waiting.size >= 256 ||
            cursor.account != account ||
            cursor.profile != profile ||
            cursor.session.isBlank() ||
            cursor.epoch.isBlank() ||
            cursor.sequence < 0L
        ) {
            return
        }
        waiting.add(Request(cursor, active))
    }

    @Synchronized
    fun begin(ready: JSONObject): JSONObject? {
        if (sent != null) return null
        val supported =
            ready.opt("session_authority") == true && ready.opt("resumed_handshake") == true
        val selected =
            if (!supported) {
                emptyMap()
            } else {
                waiting
                    .filter { it.active() }
                    .map { it.cursor }
                    .distinct()
                    .groupBy { it.session }
                    .mapNotNull { (id, cursors) -> cursors.singleOrNull()?.let { id to it } }
                    .toMap()
            }
        sent = selected
        waiting.clear()
        if (!supported) return null
        return JSONObject()
            .put(
                "capabilities",
                JSONObject().put("server_requests", true).put("client", mobileIdentity()),
            ).put("watermarks", JSONObject(selected.mapValues { it.value.sequence }))
            .put("session_epochs", JSONObject(selected.mapValues { it.value.epoch }))
            .put("session_profiles", JSONObject(selected.mapValues { profile }))
    }

    @Synchronized
    fun accept(reply: JSONObject) {
        val cursors = sent ?: return
        val rows = reply.optJSONArray("per_session_replay") ?: return
        val open = reply.optJSONArray("open_requests") ?: return
        if (rows.length() > 256) return
        val requests = mutableMapOf<String, JSONArray>()
        val seen = mutableSetOf<String>()
        for (index in 0 until open.length()) {
            val item = open.optJSONObject(index) ?: continue
            val params = item.optJSONObject("params") ?: continue
            val sid = params.opt("session_id") as? String ?: continue
            val id = item.opt("id") as? String ?: continue
            if (sid !in cursors || id.isBlank() || !seen.add(id)) continue
            if (listOf(item, params).any {
                    it.has("profile") && it.opt("profile") != profile
                }
            ) {
                continue
            }
            requests.getOrPut(sid) { JSONArray() }.put(item)
        }
        val answered = mutableSetOf<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val sid = row.opt("session_id") as? String ?: continue
            val cursor = cursors[sid] ?: continue
            if (!answered.add(sid)) {
                windows.remove(cursor)
                continue
            }
            // A missing or refused row is not a failure of its siblings. The regular attach
            // independently checks access and obtains a new snapshot even for a truncated window.
            if (!row.isNull("error") ||
                row.opt("replay_epoch") != cursor.epoch ||
                row.has("profile") &&
                row.opt("profile") != profile ||
                row.opt("truncated") !is Boolean ||
                row.opt("snapshot_required") !is Boolean ||
                row.optJSONArray("events") == null ||
                (row.nativeInteger("last_sequence") ?: -1) < cursor.sequence
            ) {
                continue
            }
            windows[cursor] = row.put("open_requests", requests[sid] ?: JSONArray())
        }
    }

    /** Consume only after a regular, authorized resume. If events arrived between hello and
     * resume, an older window cannot cover that gap, so use the ordinary per-session RPC. */
    @Synchronized
    fun take(
        params: JSONObject,
        attachedEpoch: String,
        attachedSequence: Long,
    ): JSONObject? {
        val sid = params.opt("session_id") as? String ?: return null
        val cursor = sent?.get(sid) ?: return null
        if (params.opt("replay_epoch") != cursor.epoch ||
            params.nativeInteger("last_sequence") != cursor.sequence
        ) {
            return null
        }
        val window = windows.remove(cursor) ?: return null
        if (cursor.epoch != attachedEpoch ||
            window.nativeInteger("last_sequence") != attachedSequence
        ) {
            return null
        }
        return window
    }
}
