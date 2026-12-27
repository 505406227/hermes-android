package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.derivedStateOf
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
    // Current evidence is a view of this receipt, never part of its saved representation.
    val knownChildren: Set<String> = emptySet(),
    // Persist permission evidence independently of the physical open target.
    val reviewAliases: Set<String> = emptySet(),
) {
    fun matches(
        row: SessionSidebarItem,
        forkChildKeys: Set<String> = knownChildren,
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
                if (reviewAliases.isNotEmpty()) put("reviewAliases", org.json.JSONArray(reviewAliases))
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
                val review =
                    if (data.has("reviewAliases")) {
                        val values = data.getJSONArray("reviewAliases")
                        List(values.length()) { values.getString(it).also { value -> require(value.isNotBlank()) } }.toSet()
                    } else {
                        emptySet()
                    }
                ShelvedSession(
                    id,
                    title,
                    SessionShelf.valueOf(data.getString("shelf")),
                    entry,
                    data.optBoolean("fork"),
                    reviewAliases = review,
                )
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
    currentForkChildKeys: () -> Set<String> = { emptySet() },
) {
    private var records by mutableStateOf(
        prefs.all.mapNotNull { (id, value) -> (value as? String)?.let { ShelvedSession.decode(id, it) } },
    )
    private val children by derivedStateOf {
        currentForkChildKeys() + records.mapNotNull { it.entry?.storedSessionId?.takeIf { _ -> it.isFork } }
    }
    val entries by derivedStateOf {
        if (records.isEmpty()) return@derivedStateOf records
        val known = children
        if (known.isEmpty()) return@derivedStateOf records
        records.map { record ->
            val entry = record.entry ?: return@map record
            record.copy(knownChildren = known, isFork = record.isFork || entry.storedSessionId in known)
        }
    }

    fun change(
        row: SessionSidebarItem,
        shelf: SessionShelf?,
        forkChildKeys: Set<String> = emptySet(),
        forkParentsByChild: Map<String, Set<String>> = emptyMap(),
    ): Boolean {
        if (row.isQuarantined) return false
        val allForks = if (forkChildKeys.isEmpty()) children else children + forkChildKeys
        val fork = row.isConfirmedFork(allForks)
        val previous = records.filter { it.matches(row, allForks) }
        // Removing an old local record only needs a matching row, never a guessed write target.
        val entry = shelf?.let { row.shelfEntry(allForks, confirmedFork = fork) }
        if (shelf != null && entry == null && !row.key.startsWith("group:")) return false
        val id = entry?.let { "session:${it.lineageRootId}" } ?: row.key
        val next =
            shelf?.let { chosen ->
                val original = row.directoryEntry
                val declaredParents = original?.declaredForkParents(forkParentsByChild).orEmpty()
                val stored =
                    original?.storedSessionId
                        ?: resolveSidebarPhysicalSessionId(row)?.let { (profile, sid) -> profileSessionKey(profile, sid) }
                val extra =
                    if (fork) {
                        row.sessionIds.filter { key ->
                            key != stored &&
                                key !in declaredParents &&
                                (
                                    key.sessionProfile() != stored?.sessionProfile() ||
                                        key !in allForks ||
                                        key == original?.sessionId ||
                                        key == original?.lineageRootId
                                )
                        }
                    } else {
                        emptyList()
                    }
                val review = if (extra.isEmpty()) row.reviewAliases else row.reviewAliases + extra
                val saved = entry?.copy(deletionLineage = entry.deletionLineage + row.deletionAliases)
                ShelvedSession(id, row.title, chosen, saved, fork, reviewAliases = review)
            }
        if (next != null && records.any { it.id == id && it !in previous }) return false
        val fields =
            buildMap<String, Any?> {
                previous.forEach { put(it.id, null) }
                if (next != null) put(id, next.encode())
            }
        if (fields.isNotEmpty() && !prefs.commitOrRestore(fields)) return false
        records = records - previous.toSet() + listOfNotNull(next)
        return true
    }

    fun retainProfiles(allowed: Set<String>) {
        val removed =
            records.filter {
                it.entry
                    ?.sessionId
                    ?.sessionProfile()
                    ?.let { name -> name !in allowed } == true
            }
        if (removed.isEmpty()) return
        prefs.edit { removed.forEach { remove(it.id) } }
        records = records - removed.toSet()
    }

    fun forget(
        storedId: String,
        forkChildKeys: Set<String> = emptySet(),
    ) {
        val knownForks = forkChildKeys + children
        val removed =
            records.filter { shelved ->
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
        records = records - removed.toSet()
    }
}

internal fun List<ShelvedSession>.missingRows(
    current: List<SessionSidebarItem>,
    canDisplay: (String?) -> Boolean,
    forkChildKeys: Set<String> = emptySet(),
    forkParentsByChild: Map<String, Set<String>>? = null,
    onOpen: (DirectorySession) -> Unit,
): List<SessionSidebarItem> {
    val allForkKeys =
        buildSet {
            addAll(forkChildKeys)
            var lastKnown: Set<String>? = null
            for (saved in this@missingRows) {
                if (lastKnown !== saved.knownChildren) {
                    addAll(saved.knownChildren)
                    lastKnown = saved.knownChildren
                }
                if (saved.isFork) saved.entry?.storedSessionId?.let(::add)
            }
            for (row in current) {
                if (row.isQuarantined || !row.isConfirmedFork(forkChildKeys)) continue
                val key = row.directoryEntry?.storedSessionId ?: row.localHistoryKey ?: row.sessionIds.singleOrNull()
                if (key != null) add(key)
            }
        }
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
        val resolvedParents = forkParentsByChild.orEmpty()
        val normalized = base.normalizedForForks(forkKeys, resolvedParents)
        val routed = normalized.routingKeys(forkKeys, resolvedParents)
        val separate = if (isFork) entry.declaredForkParents(resolvedParents) else forkKeys
        val retained =
            saved.reviewAliases.filterNot { alias ->
                alias.sessionProfile() == entry.storedSessionId.sessionProfile() && alias in separate
            }
        val access =
            entry.branchAccessKeys(
                normalized,
                forkKeys,
                resolvedParents,
                allowLegacyParentFallback = !saved.isFork && forkParentsByChild == null,
            ) + retained
        SessionSidebarItem(
            if (isFork) "session:${entry.storedSessionId}" else saved.id,
            normalized.title,
            null,
            false,
            normalized.lastActiveAt,
            { onOpen(normalized) },
            directoryEntry = normalized,
            sessionIds = routed,
            reviewAliases = access - routed,
            deletionAliases = entry.allKnownKeys() + saved.reviewAliases - access,
            isFork = isFork,
        )
    }
}
