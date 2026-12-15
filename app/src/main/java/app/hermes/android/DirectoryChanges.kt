package app.hermes.android

import org.json.JSONObject

/** A notice describes the profile of the receiving gateway. Never use it to select another Bot. */
internal data class DirectoryHint(
    val profile: String,
    val connection: Long,
    val epoch: String? = null,
    val sequence: Long? = null,
    val full: Boolean = true,
    val changed: Set<String> = emptySet(),
    val deleted: Set<String> = emptySet(),
)

private const val MAX_NOTICE_IDS = 64
private const val MAX_DETAIL_READS = 8

private fun JSONObject.noticeIds(field: String): Set<String>? {
    if (!has(field)) return emptySet()
    val ids = optJSONArray(field) ?: return null
    if (ids.length() > MAX_NOTICE_IDS) return null
    val result = linkedSetOf<String>()
    for (i in 0 until ids.length()) {
        val id = ids.opt(i) as? String ?: return null
        if (id.isBlank() || id.length > 256 || id != id.trim() || id.any(Char::isISOControl)) return null
        if (id == "." || id == ".." || '/' in id || '\\' in id || !result.add(id)) return null
    }
    return result
}

internal fun JSONObject.directoryHint(
    profile: String,
    connection: Long,
): DirectoryHint? {
    val epoch = (opt("broadcast_id") as? String)?.substringBeforeLast(':', "")?.takeIf { it.length in 1..128 }
    val fallback = DirectoryHint(profile, connection, epoch)
    val entries = optJSONArray("changes")
    if (entries == null || entries.length() == 0) {
        val list = optJSONArray("profiles")
        if (list != null && list.length() > 0 && (0 until list.length()).all { list.opt(it) is String && list.opt(it) != profile }) {
            return null
        }
        return fallback
    }
    var matching: JSONObject? = null
    for (index in 0 until entries.length()) {
        val row = entries.optJSONObject(index) ?: return fallback
        val owner = row.opt("profile") as? String ?: return fallback
        if (owner != profile) continue
        if (matching != null) return fallback
        matching = row
    }
    val row = matching ?: return null
    val sequence =
        when (val seq = row.opt("seq")) {
            is Int -> seq.toLong()
            is Long -> seq
            else -> return fallback
        }
    if (sequence <= 0) return fallback
    val base = fallback.copy(sequence = sequence)
    if (opt("full_refresh") == true || row.opt("full_refresh") != false) return base
    val changed = row.noticeIds("session_ids") ?: return base
    val deleted = row.noticeIds("deleted_ids") ?: return base
    if (changed.size + deleted.size !in 1..MAX_NOTICE_IDS || changed.any { it in deleted }) return base
    return base.copy(full = changed.size > MAX_DETAIL_READS, changed = changed, deleted = deleted)
}

internal data class ProfileDirectoryRead(
    val full: Boolean = true,
    val changed: Set<String> = emptySet(),
    val deleted: Set<String> = emptySet(),
) {
    fun merge(
        hint: DirectoryHint,
        reconcile: Boolean,
    ): ProfileDirectoryRead {
        val ids = (changed - hint.deleted) + hint.changed
        val removals = (deleted - hint.changed) + hint.deleted
        val all = full || reconcile || hint.full || ids.size > MAX_DETAIL_READS || removals.isNotEmpty()
        return ProfileDirectoryRead(all, if (all) emptySet() else ids, removals.take(MAX_NOTICE_IDS).toSet())
    }
}

/** Full reads also include archives. A superseding event invalidates only its own profile. */
internal class DirectoryRead(
    val all: Boolean,
    private val profiles: Map<String, ProfileDirectoryRead>,
    val current: (String) -> Boolean,
) {
    fun forProfile(profile: String): ProfileDirectoryRead? {
        val read = profiles[profile]
        return if (all) read?.copy(full = true) ?: ProfileDirectoryRead() else read
    }
}

/** Collected and drained on the UI dispatcher by DirectoryPolling. */
internal class DirectoryChanges {
    private data class Cursor(
        val connection: Long,
        val epoch: String?,
        val seq: Long?,
    )

    private val cursors = mutableMapOf<String, Cursor>()
    private val pending = mutableMapOf<String, ProfileDirectoryRead>()
    private var refreshAll = false

    fun reset() {
        cursors.clear()
        pending.clear()
        refreshAll = true
    }

    fun reconcile(profile: String?) {
        if (profile == null) {
            refreshAll = true
        } else {
            pending[profile] = ProfileDirectoryRead(deleted = pending[profile]?.deleted.orEmpty())
        }
    }

    fun offer(
        hint: DirectoryHint,
        inFlight: DirectoryRead? = null,
    ): Boolean {
        val profile = hint.profile
        val previous = cursors[profile]
        if (previous != null && hint.connection < previous.connection) return false
        val same = previous != null && previous.connection == hint.connection && previous.epoch == hint.epoch
        val last = previous?.seq
        val next = hint.sequence
        if (same && last != null && next != null && next <= last) return false
        val contiguous = same && last != null && next != null && next == last + 1L
        val overlap = inFlight?.forProfile(profile) != null
        val current = pending[profile] ?: ProfileDirectoryRead(full = false)
        pending[profile] = current.merge(hint, !contiguous || overlap)
        cursors[profile] = Cursor(hint.connection, hint.epoch, next)
        return true
    }

    fun take(): DirectoryRead {
        val all = refreshAll || pending.isEmpty()
        val items = pending.toMap()
        pending.clear()
        refreshAll = false
        return DirectoryRead(all, items) { !refreshAll && it !in pending }
    }
}
