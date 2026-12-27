package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import org.json.JSONObject

/** Recheck saved private sources after a fresh login before displaying their locally saved text. */
internal class PersonalSessionAccess(
    private val prefs: SharedPreferences,
) {
    var pending by mutableStateOf(prefs.getStringSet("pending", emptySet()).orEmpty().toSet())
        private set

    fun requireConfirmation(
        organization: SessionOrganization,
        templates: TaskTemplateStore,
    ) {
        val ids = organization.entries.mapNotNull { it.entry?.storedSessionId } + templates.entries.mapNotNull { it.session }
        persistPending(ids.toSet())
    }

    fun resolved(id: String) {
        if (id in pending) persistPending(pending - id)
    }

    private fun persistPending(ids: Set<String>) {
        prefs.edit { putStringSet("pending", ids) }
        pending = ids
    }
}

internal enum class SessionShelf { Pinned, Archived }

internal data class ShelvedSession(
    val id: String,
    val title: String,
    val shelf: SessionShelf,
    val entry: DirectorySession?,
    val isFork: Boolean = entry?.isRealFork() == true,
) {
    fun matches(
        row: SessionSidebarItem,
        forkChildKeys: Set<String> = emptySet(),
    ): Boolean =
        if (row.isQuarantined) {
            false
        } else if (entry == null) {
            row.key == id
        } else if (isFork || row.isConfirmedFork(forkChildKeys) || entry.isRealFork(forkChildKeys)) {
            if (row.key.startsWith("local:") && !row.isFork) return false
            // An old alias may still point at a parent. Only a confirmed physical match owns the shelf.
            val target = row.directoryEntry?.storedSessionId ?: row.localHistoryKey ?: row.sessionIds.singleOrNull()
            entry.storedSessionId == target && (row.localHistoryKey == null || row.localHistoryKey == target)
        } else {
            val ids = row.directoryEntry?.routingKeys(forkChildKeys).orEmpty() + (row.sessionIds - forkChildKeys)
            entry.routingKeys(forkChildKeys).any { it in ids }
        }

    fun encode(): String =
        JSONObject()
            .apply {
                put("name", title)
                put("shelf", shelf.name)
                entry?.let {
                    put("session", it.sessionId)
                    put("stored", it.storedSessionId)
                    put("source", it.source)
                    put("root", it.lineageRootId)
                    put("aliases", org.json.JSONArray(it.aliases))
                    put("active", it.lastActiveAt)
                    if (isFork) put("fork", true)
                    it.branchedFrom?.takeIf(String::isNotBlank)?.let { parent -> put("branchedFrom", parent) }
                    it.forkAfterRowId?.let { rowId -> put("forkAfterRowId", rowId) }
                    if (it.deletionLineage.isNotEmpty()) put("deletionLineage", org.json.JSONArray(it.deletionLineage))
                }
            }.toString()

    companion object {
        fun decode(
            id: String,
            raw: String,
        ): ShelvedSession? =
            runCatching {
                val data = JSONObject(raw)
                val title = data.getString("name")
                val entry =
                    if (data.has("session")) {
                        val aliases = data.getJSONArray("aliases")
                        val lineage =
                            data.optJSONArray("deletionLineage")?.let { arr ->
                                List(arr.length(), arr::getString).filter(String::isNotBlank).toSet()
                            } ?: emptySet()
                        DirectorySession(
                            data.getString("session"),
                            List(aliases.length(), aliases::getString).toSet(),
                            title,
                            data.optLong("active"),
                            false,
                            storedSessionId = data.getString("stored"),
                            lineageRootId = data.getString("root"),
                            // Older records have no proof that this was a direct conversation.
                            source = data.opt("source") as? String ?: "",
                            branchedFrom = data.opt("branchedFrom") as? String,
                            forkAfterRowId = data.nativeInteger("forkAfterRowId")?.takeIf { it > 0L },
                            deletionLineage = lineage,
                        )
                    } else {
                        null
                    }
                ShelvedSession(id, title, SessionShelf.valueOf(data.getString("shelf")), entry, data.optBoolean("fork"))
            }.getOrNull()
    }
}

private fun SessionSidebarItem.isConfirmedFork(forkChildKeys: Set<String> = emptySet()): Boolean {
    if (isFork || directoryEntry?.isRealFork(forkChildKeys) == true) return true
    if (directoryEntry?.storedSessionId in forkChildKeys || localHistoryKey in forkChildKeys) return true
    if (directoryEntry == null && localHistoryKey == null && !key.startsWith("local:") && !key.startsWith("group:")) {
        val single = sessionIds.singleOrNull()
        if (single != null && single in forkChildKeys) return true
    }
    return false
}

private fun SessionSidebarItem.shelfEntry(
    forkChildKeys: Set<String> = emptySet(),
    confirmedFork: Boolean = isConfirmedFork(forkChildKeys),
): DirectorySession? {
    if (isQuarantined) return null
    val (profile, id) = resolveSidebarPhysicalSessionId(this) ?: return null
    val stored = profileSessionKey(profile, id)
    directoryEntry?.let {
        val base =
            if (confirmedFork) {
                it.copy(
                    sessionId = stored,
                    deletionLineage = it.deletionLineage + (it.allKnownKeys() - setOf(stored)),
                )
            } else {
                it
            }
        return base.normalizedForForks(if (confirmedFork) forkChildKeys + stored else forkChildKeys)
    }
    if (confirmedFork) {
        return DirectorySession(stored, setOf(stored), title, lastActiveAt, false, source = sourceChannel.orEmpty())
    }
    val cleanAliases = sessionIds - forkChildKeys
    val root = key.removePrefix("session:").takeIf { it in cleanAliases } ?: stored
    return DirectorySession(
        sessionId = root,
        aliases = cleanAliases + stored,
        title = title,
        startedAt = lastActiveAt,
        running = false,
        storedSessionId = stored,
        source = sourceChannel.orEmpty(),
    )
}

internal class SessionOrganization(
    private val prefs: SharedPreferences,
) {
    var entries by mutableStateOf(
        prefs.all.mapNotNull { (id, value) -> (value as? String)?.let { ShelvedSession.decode(id, it) } },
    )
        private set

    fun change(
        row: SessionSidebarItem,
        shelf: SessionShelf?,
        forkChildKeys: Set<String> = emptySet(),
    ): Boolean {
        if (row.isQuarantined) return false
        val allForks = forkChildKeys + entries.mapNotNull { it.entry?.storedSessionId?.takeIf { _ -> it.isFork } }
        val fork = row.isConfirmedFork(allForks)
        val previous = entries.filter { it.matches(row, allForks) }
        // Removing an old local record only needs a matching row, never a guessed write target.
        val entry = shelf?.let { row.shelfEntry(allForks, confirmedFork = fork) }
        if (shelf != null && entry == null && !row.key.startsWith("group:")) return false
        val id = entry?.let { "session:${it.lineageRootId}" } ?: row.key
        val next = shelf?.let { ShelvedSession(id, row.title, it, entry, fork) }
        val fields =
            buildMap<String, Any?> {
                previous.forEach { put(it.id, null) }
                if (next != null) put(id, next.encode())
            }
        if (fields.isNotEmpty() && !prefs.commitOrRestore(fields)) return false
        entries = entries - previous.toSet() + listOfNotNull(next)
        return true
    }

    fun retainProfiles(allowed: Set<String>) {
        val removed =
            entries.filter {
                it.entry
                    ?.sessionId
                    ?.sessionProfile()
                    ?.let { name -> name !in allowed } == true
            }
        if (removed.isEmpty()) return
        prefs.edit { removed.forEach { remove(it.id) } }
        entries = entries - removed.toSet()
    }

    fun forget(
        storedId: String,
        forkChildKeys: Set<String> = emptySet(),
    ) {
        val knownForks = forkChildKeys + entries.mapNotNull { it.entry?.storedSessionId?.takeIf { _ -> it.isFork } }
        val removed =
            entries.filter { shelved ->
                val entry = shelved.entry ?: return@filter false
                if (shelved.isFork || entry.isRealFork(knownForks)) {
                    entry.storedSessionId == storedId
                } else {
                    storedId in entry.routingKeys(knownForks)
                }
            }
        if (removed.isEmpty()) return
        val fields = removed.associate { it.id to null as Any? }
        if (!prefs.commitOrRestore(fields)) return
        entries = entries - removed.toSet()
    }
}

internal fun List<ShelvedSession>.missingRows(
    current: List<SessionSidebarItem>,
    canDisplay: (String?) -> Boolean,
    forkChildKeys: Set<String> = emptySet(),
    onOpen: (DirectorySession) -> Unit,
): List<SessionSidebarItem> {
    val allForkKeys = forkChildKeys + mapNotNull { it.entry?.storedSessionId?.takeIf { _ -> it.isFork } }
    return mapNotNull { saved ->
        val entry = saved.entry ?: return@mapNotNull null
        if (!canDisplay(entry.sessionId.sessionProfile()) || current.any { saved.matches(it, allForkKeys) }) return@mapNotNull null
        val isFork = saved.isFork || entry.isRealFork(allForkKeys)
        val forkKeys = if (isFork) allForkKeys + entry.storedSessionId else allForkKeys
        val base =
            if (isFork) {
                entry.copy(
                    sessionId = entry.storedSessionId,
                    deletionLineage = entry.deletionLineage + (entry.allKnownKeys() - setOf(entry.storedSessionId)),
                )
            } else {
                entry
            }
        val normalized = base.normalizedForForks(forkKeys)
        SessionSidebarItem(
            saved.id,
            normalized.title,
            null,
            false,
            normalized.lastActiveAt,
            { onOpen(normalized) },
            directoryEntry = normalized,
            sessionIds = normalized.sidebarIds(forkKeys),
            isFork = isFork,
        )
    }
}
