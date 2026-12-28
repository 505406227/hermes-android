package app.hermes.android

import org.json.JSONObject

private val vaultMethods = setOf("vault.unlock_prompt", "vault.code", "vault.save_login")
private val reverseId = Regex("srq-[a-f0-9]{12}")

/** Only retain request identifiers. The reply can also include questions,
 * commands or a vault site. None of those are persisted or sent to the relay. */
private fun JSONObject.openSections(
    profile: String,
    session: String,
): List<String> {
    require(matchesActionOwner(profile, session))
    val rows = getJSONArray("open_requests")
    require(rows.length() <= 48)
    val ids = mutableSetOf<String>()
    return buildList {
        for (index in rows.length() - 1 downTo 0) {
            val row = rows.getJSONObject(index)
            val id = row.nativeText("id")
            val params = row.getJSONObject("params")
            require(reverseId.matches(id) && ids.add(id) && row.matchesActionOwner(profile, session))
            require(params.opt("session_id") == session && params.matchesActionOwner(profile, session))
            when (row.nativeText("method")) {
                "clarify" -> add("clarify:$id")
                in vaultMethods -> add("input:$id")
                else -> add("other:$id")
            }
        }
    }
}

/** Shared one-question controls are not reverse requests. Accept only a
 * gap-free suffix with a unique, generation-bound, unsettled request. */
internal fun JSONObject.replayedQuestion(
    profile: String,
    event: RelayEvent,
    epoch: String,
    from: Long,
    now: Double,
): String? {
    if (!matchesActionOwner(profile, event.session) || opt("replay_epoch") != epoch || opt("epoch") != epoch) return null
    if (opt("truncated") != false || opt("snapshot_required") != false) return null
    val frames = optJSONArray("events") ?: return null
    val size = frames.length()
    val latest = nativeInteger("latest_seq") ?: return null
    if (size !in 1..512 || nativeInteger("count") != size.toLong() || latest <= from) return null
    if (openSections(profile, event.session).isNotEmpty()) return null
    val outstanding = linkedMapOf<String, Long>()
    var owner: Triple<Long, String, Long>? = null
    var prevSeq = from
    for (i in 0 until size) {
        val row = frames.getJSONObject(i)
        val rowSeq = row.nativeInteger("seq") ?: return null
        val type = row.nativeText("type")
        val coalescable = isReplayCoalescableDelta(type, row.optJSONObject("payload"))
        if (rowSeq <= prevSeq || rowSeq > latest) return null
        if (!coalescable && rowSeq != prevSeq + 1L) return null
        if (row.opt("replay_epoch") != epoch) return null
        prevSeq = rowSeq
        if (row.opt("session_id") != event.session || !row.matchesActionOwner(profile, event.session)) return null
        if (type in setOf("message.complete", "message.error", "message.start")) {
            outstanding.clear()
            owner = null
        }
        val admission = row.nativeText("admission_id")
        val authority = row.nativeInteger("authority_epoch")
        val generation = row.nativeInteger("execution_generation")
        if (owner != null && admission.isNotBlank() && owner != Triple(authority, admission, generation)) return null
        if (type != "clarify.request" && type != "clarify.settled") continue
        val payload = row.optJSONObject("payload") ?: return null
        val id = payload.nativeText("prompt_id")
        if (id.isBlank() || id.length > 512 || !payload.matchesActionOwner(profile, event.session)) return null
        if (type == "clarify.settled") {
            outstanding.remove(id)
            continue
        }
        if (authority == null || authority < 0L || admission.isBlank() || generation == null || generation < 0L) return null
        if (payload.nativeInteger("execution_generation") != generation || payload.opt("kind") != "clarify") return null
        if (payload.has("deadline_at")) {
            val deadline = (payload.opt("deadline_at") as? Number)?.toDouble() ?: return null
            if (!deadline.isFinite() || deadline <= now) continue
        }
        owner = Triple(authority, admission, generation)
        if (outstanding.put(id, generation) != null) return null
    }
    if (prevSeq != latest) return null
    return outstanding.keys.singleOrNull()?.let { "clarify:$it" }
}

internal suspend fun lookupRequestSections(
    profile: String,
    event: RelayEvent,
    viewer: List<String>?,
    call: suspend (String, JSONObject) -> JSONObject,
): List<String>? {
    require(event.kind == "clarify" || event.kind == "input")
    val session = event.session

    fun target() = JSONObject().put("session_id", session)
    val status = call("session.active_list", JSONObject())
    require(status.matchesActionOwner(profile, session) && status.optJSONArray("sessions") != null)
    if (!relayWaiting(status, session)) return emptyList()
    val head = call("session.events.since", target().put("last_sequence", 0))
    val open = head.openSections(profile, session)
    val exact = open.filter { it.startsWith("${event.kind}:") }
    if (event.kind == "input" || exact.isNotEmpty()) return exact
    if (viewer != null) return viewer.filterNot { it.startsWith("clarify:srq-") }
    if (open.isNotEmpty()) return null
    // Waiting could instead describe an approval. Never infer an ID from status.
    if (call("approval.pending", target()).verifiedApprovalIds(profile, session).isNotEmpty()) return null
    val epoch = head.nativeText("replay_epoch")
    require(epoch.matches(Regex("[a-f0-9]{32}")) && head.opt("epoch") == epoch)
    val latest = requireNotNull(head.nativeInteger("latest_seq"))
    if (latest <= 0L) return null
    val from = (latest - 256L).coerceAtLeast(0L)
    val replay = call("session.events.since", target().put("last_sequence", from).put("replay_epoch", epoch))
    val section = replay.replayedQuestion(profile, event, epoch, from, System.currentTimeMillis() / 1000.0) ?: return null
    return listOf(section)
}
