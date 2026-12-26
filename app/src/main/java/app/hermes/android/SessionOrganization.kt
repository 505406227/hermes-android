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
) {
    fun matches(row: SessionSidebarItem): Boolean =
        if (entry == null) {
            row.key == id
        } else {
            val ids = row.directoryEntry?.sidebarIds().orEmpty() + row.sessionIds
            entry.sidebarIds().any { it in ids }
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
                        )
                    } else {
                        null
                    }
                ShelvedSession(id, title, SessionShelf.valueOf(data.getString("shelf")), entry)
            }.getOrNull()
    }
}

private fun SessionSidebarItem.shelfEntry(): DirectorySession? {
    val (profile, id) = resolveSidebarPhysicalSessionId(this) ?: return null
    directoryEntry?.let { return it }
    val stored = profileSessionKey(profile, id)
    val root = key.removePrefix("session:").takeIf { it in sessionIds } ?: stored
    return DirectorySession(
        sessionId = root,
        aliases = sessionIds,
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
    ): Boolean {
        val previous = entries.filter { it.matches(row) }
        // Removing an old local record only needs a matching row, never a guessed write target.
        val entry = shelf?.let { row.shelfEntry() }
        if (shelf != null && entry == null && !row.key.startsWith("group:")) return false
        val id = entry?.let { "session:${it.lineageRootId}" } ?: row.key
        val next = shelf?.let { ShelvedSession(id, row.title, it, entry) }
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

    fun forget(storedId: String) {
        val removed = entries.filter { storedId in it.entry?.sidebarIds().orEmpty() }
        if (removed.isEmpty()) return
        prefs.edit { removed.forEach { remove(it.id) } }
        entries = entries - removed.toSet()
    }
}

internal fun List<ShelvedSession>.missingRows(
    current: List<SessionSidebarItem>,
    canDisplay: (String?) -> Boolean,
    onOpen: (DirectorySession) -> Unit,
): List<SessionSidebarItem> =
    mapNotNull { saved ->
        val entry = saved.entry ?: return@mapNotNull null
        if (!canDisplay(entry.sessionId.sessionProfile()) || current.any(saved::matches)) return@mapNotNull null
        SessionSidebarItem(
            saved.id,
            entry.title,
            null,
            false,
            entry.lastActiveAt,
            { onOpen(entry) },
            directoryEntry = entry,
            sessionIds = entry.sidebarIds(),
        )
    }
