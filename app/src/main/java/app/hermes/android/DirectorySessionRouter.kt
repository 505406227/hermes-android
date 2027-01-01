package app.hermes.android

internal enum class ReadOnlyReason {
    ExternalChannel,
    Archived,
    LegacyUnattachable,
    LocalArchiveOnly,
    ProfileMissing,
}

internal sealed interface SessionWritePolicy {
    data object Writable : SessionWritePolicy

    /** Cold-start or workspace open whose sourceChannel has not yet been verified by directory/resume. */
    data object PendingSourceVerification : SessionWritePolicy

    data class ReadOnly(
        val reason: ReadOnlyReason,
        val channelLabel: String? = null,
    ) : SessionWritePolicy

    val canWrite: Boolean get() = this is Writable
    val isReadOnly: Boolean get() = this is ReadOnly
}

internal enum class AttachmentState {
    /** Readable via HTTP; composer & local queue remain UNLOCKED if writePolicy.canWrite; submit attaches lazily. */
    Detached,

    /** Active attachNative/session.resume in flight. */
    Attaching,

    /** Verified attachment completed. */
    Attached,

    /** Legacy session confirmed refused (not_found/permission_denied) -> ReadOnly(LegacyUnattachable). */
    Unattachable,
}

internal sealed interface SessionOpenAction {
    data object ReadOnlyHistoryOnly : SessionOpenAction

    data object ReconcileObservedReceipt : SessionOpenAction

    data object AttachLiveStream : SessionOpenAction
}

internal data class DirectoryOpenPlan(
    val session: SessionState,
    val policy: SessionWritePolicy,
    val action: SessionOpenAction,
    val needsForkSnapshot: Boolean,
)

internal data class WorkspaceOpenPlan(
    val session: SessionState,
    val entry: DirectorySession?,
    val policy: SessionWritePolicy,
    val action: SessionOpenAction,
)

internal data class AliasMergeResult(
    val survivor: SessionState,
    val removedDuplicateKey: String?,
    val transferredComposer: Boolean,
)

internal fun DirectorySession.isRealFork(forkChildKeys: Set<String> = emptySet()): Boolean =
    !branchedFrom.isNullOrBlank() ||
        forkAfterRowId != null ||
        sessionId in forkChildKeys ||
        storedSessionId in forkChildKeys

internal fun sessionForkChildKeys(
    entries: Sequence<DirectorySession>,
    links: Collection<SessionForkLink>,
): Set<String> =
    buildSet {
        val entryList = entries.toList()
        val linkChildIds =
            links.mapNotNullTo(linkedSetOf()) { link ->
                val child = link.childSessionId.takeIf(String::isNotBlank)
                val parent = link.parentSessionId.takeIf(String::isNotBlank)
                if (child != null && parent != null && child != parent) child else null
            }
        val forkParentsByChild = sessionForkParentMap(entryList.asSequence(), links)
        val nonForkStoredIds =
            entryList
                .asSequence()
                .filterNot { it.isRealFork(linkChildIds) }
                .map { it.storedSessionId }
                .filter(String::isNotBlank)
                .toSet()
        addAll(linkChildIds)
        for (entry in entryList) {
            if (!entry.isRealFork(linkChildIds)) continue
            if (entry.storedSessionId.isNotBlank()) add(entry.storedSessionId)
            val parents = entry.declaredForkParents(forkParentsByChild)
            val sid = entry.sessionId
            if (sid.isNotBlank() &&
                sid !in parents &&
                !(sid != entry.storedSessionId && sid in nonForkStoredIds) &&
                (sid == entry.storedSessionId || parents.isNotEmpty())
            ) {
                add(sid)
            }
        }
    }

internal fun sessionForkParentMap(
    entries: Sequence<DirectorySession>,
    links: Collection<SessionForkLink>,
): Map<String, Set<String>> {
    val map = LinkedHashMap<String, MutableSet<String>>()
    val entryList = entries.toList()
    val otherStoredIds =
        entryList
            .asSequence()
            .map { it.storedSessionId }
            .filter(String::isNotBlank)
            .toSet()

    fun addParent(
        child: String,
        parent: String,
    ) {
        if (child.isBlank() || parent.isBlank() || child == parent) return
        map.getOrPut(child) { linkedSetOf() }.add(parent)
    }
    for (link in links) {
        addParent(link.childSessionId, link.parentSessionId)
    }
    for (entry in entryList) {
        val rawParent = entry.branchedFrom?.takeIf(String::isNotBlank)
        val child = entry.storedSessionId.takeIf(String::isNotBlank) ?: continue
        if (rawParent != null) {
            val qualifiedParent =
                if (rawParent.sessionProfile() != null) rawParent else profileSessionKey(child.sessionProfile(), rawParent)
            addParent(child, qualifiedParent)
        } else if (entry.isRealFork() &&
            entry.sessionId.isNotBlank() &&
            entry.sessionId != child &&
            entry.sessionId in otherStoredIds
        ) {
            addParent(child, entry.sessionId)
        }
    }
    return map
}

internal fun DirectorySession.declaredForkParents(forkParentsByChild: Map<String, Set<String>> = emptyMap()): Set<String> =
    buildSet {
        forkParentsByChild[storedSessionId]?.let(::addAll)
        branchedFrom?.takeIf(String::isNotBlank)?.let { raw ->
            val qualified =
                if (raw.sessionProfile() != null) raw else profileSessionKey(storedSessionId.sessionProfile(), raw)
            if (qualified.isNotBlank() && qualified != storedSessionId) add(qualified)
        }
    }

private inline fun crossesKnownFork(
    qKeys: Collection<String>,
    forkChildKeys: Set<String>,
    shareRow: (String, String) -> Boolean,
): Boolean {
    if (qKeys.size < 2 || forkChildKeys.isEmpty()) return false
    val distinct = qKeys.filter(String::isNotBlank).distinct()
    if (distinct.size < 2 || distinct.none { it in forkChildKeys }) return false
    // A single row can only own its logical and stored IDs. At least one is already a known fork key.
    return distinct.size > 2 || !shareRow(distinct[0], distinct[1])
}

private fun Map<String, DirectorySession>.sharesRow(
    a: String,
    b: String,
): Boolean = this[a]?.sessionId == b || this[b]?.sessionId == a

internal fun sessionCrossesForkBoundary(
    qKeys: Collection<String>,
    forkChildKeys: Set<String>,
    entries: Iterable<DirectorySession>,
    forkParentsByChild: Map<String, Set<String>> = emptyMap(),
): Boolean =
    crossesKnownFork(qKeys, forkChildKeys) { a, b ->
        // Parent discovery needs the whole directory. Only the two possible physical rows need merging.
        val rows = if (forkParentsByChild.isEmpty() && entries !is Collection<*>) entries.toList() else entries
        val parents = forkParentsByChild.ifEmpty { sessionForkParentMap(rows.asSequence(), emptyList()) }
        val pair = mutableMapOf<String, DirectorySession>()
        for (row in rows) {
            if (row.storedSessionId != a && row.storedSessionId != b) continue
            val entry = row.normalizedForForks(forkChildKeys, parents)
            val stored = entry.storedSessionId
            val previous = pair[stored]
            pair[stored] =
                if (previous == null) {
                    entry
                } else {
                    mergeDuplicateStoredEntry(previous, entry, forkChildKeys, parents)
                }
        }
        pair.sharesRow(a, b)
    }

private fun SessionState.forkBoundaryKeys(): Set<String> {
    val known = knownSessionKeys()
    val history = historySessionId?.takeIf(String::isNotBlank) ?: return known
    val key = if (history.sessionProfile() != null) history else profileSessionKey(botProfile, history)
    return if (key in known) known else known + key
}

private inline fun SessionState.checkForkBoundary(check: (Set<String>) -> Boolean): Boolean {
    if (placeholderSid) return false
    if (forkQuarantined) return true
    val keys = forkBoundaryKeys()
    return keys.size > 1 && check(keys)
}

internal fun SessionState.crossesForkBoundary(
    forkChildKeys: Set<String>,
    entries: Iterable<DirectorySession>,
    forkParentsByChild: Map<String, Set<String>> = emptyMap(),
): Boolean = checkForkBoundary { keys -> sessionCrossesForkBoundary(keys, forkChildKeys, entries, forkParentsByChild) }

internal fun SessionState.crossesForkBoundary(
    state: ChatState,
    archivedEntries: () -> Collection<DirectorySession>,
): Boolean =
    checkForkBoundary { keys ->
        // Resolve both sources once per decision. A single verified identity never needs a directory scan.
        val combined = state.directory.sessions() + archivedEntries()
        val entries = combined.asSequence()
        val links = state.knownForkLinks
        val children = sessionForkChildKeys(entries, links)
        if (keys.none { it in children }) return@checkForkBoundary false
        if (keys.size > 2) return@checkForkBoundary true
        sessionCrossesForkBoundary(keys, children, combined, sessionForkParentMap(entries, links))
    }

/** The keys that can identify this row. Deletion and revocation still review the full set of aliases. */
internal fun DirectorySession.routingKeys(
    forkChildKeys: Set<String>,
    forkParentsByChild: Map<String, Set<String>> = emptyMap(),
): Set<String> =
    if (isRealFork(forkChildKeys)) {
        normalizedForForks(forkChildKeys, forkParentsByChild).sidebarIds(forkChildKeys)
    } else {
        allKnownKeys() - forkChildKeys
    }

private fun sourceRestrictivenessRank(entry: DirectorySession): Int =
    when {
        entry.isExternalChannel -> 3
        entry.isUnknownSource -> 2
        else -> 1
    }

private fun compareDuplicateTie(
    a: DirectorySession,
    b: DirectorySession,
    forkChildKeys: Set<String>,
): Int {
    val rankCmp = sourceRestrictivenessRank(b).compareTo(sourceRestrictivenessRank(a))
    if (rankCmp != 0) return rankCmp
    val forkCmp = b.isRealFork(forkChildKeys).compareTo(a.isRealFork(forkChildKeys))
    if (forkCmp != 0) return forkCmp
    val idCmp = a.sessionId.compareTo(b.sessionId)
    if (idCmp != 0) return idCmp
    val srcCmp = a.source.compareTo(b.source)
    if (srcCmp != 0) return srcCmp
    val titleA = a.title.ifBlank { "\uffff" }
    val titleB = b.title.ifBlank { "\uffff" }
    val titleCmp = titleA.compareTo(titleB)
    if (titleCmp != 0) return titleCmp
    val rootCmp = a.lineageRootId.compareTo(b.lineageRootId)
    if (rootCmp != 0) return rootCmp
    val brA = a.branchedFrom?.ifBlank { null } ?: "\uffff"
    val brB = b.branchedFrom?.ifBlank { null } ?: "\uffff"
    val brCmp = brA.compareTo(brB)
    if (brCmp != 0) return brCmp
    val projA = a.projectId?.ifBlank { null } ?: "\uffff"
    val projB = b.projectId?.ifBlank { null } ?: "\uffff"
    val projCmp = projA.compareTo(projB)
    if (projCmp != 0) return projCmp
    val unreadCmp = compareValues(b.unread, a.unread)
    if (unreadCmp != 0) return unreadCmp
    val forkRowCmp = compareValues(b.forkAfterRowId, a.forkAfterRowId)
    if (forkRowCmp != 0) return forkRowCmp
    val resetA = a.resetFrom?.ifBlank { null } ?: "\uffff"
    val resetB = b.resetFrom?.ifBlank { null } ?: "\uffff"
    val resetCmp = resetA.compareTo(resetB)
    if (resetCmp != 0) return resetCmp
    val msgA = a.firstBranchMessage?.ifBlank { null } ?: "\uffff"
    val msgB = b.firstBranchMessage?.ifBlank { null } ?: "\uffff"
    val msgCmp = msgA.compareTo(msgB)
    if (msgCmp != 0) return msgCmp
    return b.messageCount.compareTo(a.messageCount)
}

internal fun mergeDuplicateStoredEntry(
    existing: DirectorySession,
    incoming: DirectorySession,
    forkChildKeys: Set<String>,
    forkParentsByChild: Map<String, Set<String>> = emptyMap(),
): DirectorySession {
    val cmp = mostRecentDirectorySession.compare(incoming, existing)
    val primary =
        when {
            cmp < 0 -> incoming
            cmp > 0 -> existing
            compareDuplicateTie(incoming, existing, forkChildKeys) < 0 -> incoming
            else -> existing
        }
    val secondary = if (primary === incoming) existing else incoming
    val isFork = primary.isRealFork(forkChildKeys) || secondary.isRealFork(forkChildKeys)
    val mergedArchived = existing.archived || incoming.archived
    val primaryBase = primary.normalizedForForks(forkChildKeys, forkParentsByChild)
    val secondaryBase = secondary.normalizedForForks(forkChildKeys, forkParentsByChild)
    val primaryHasDirectFork = !primary.branchedFrom.isNullOrBlank() || primary.forkAfterRowId != null
    val secondaryHasDirectFork = !secondary.branchedFrom.isNullOrBlank() || secondary.forkAfterRowId != null
    val primaryWasNormalizedToStored =
        primaryBase.sessionId != primary.sessionId && primaryBase.sessionId == primaryBase.storedSessionId
    val adoptSecondaryAlias =
        isFork &&
            !primaryHasDirectFork &&
            secondaryHasDirectFork &&
            secondaryBase.sessionId != secondaryBase.storedSessionId &&
            (primaryBase.sessionId == primaryBase.storedSessionId || primaryWasNormalizedToStored)
    val normalizePrimary =
        isFork &&
            !primaryHasDirectFork &&
            secondaryBase.isRealFork(forkChildKeys) &&
            primaryBase.sessionId != primaryBase.storedSessionId &&
            primaryBase.sessionId !in secondaryBase.routingKeys(forkChildKeys, forkParentsByChild)
    val primaryForMerge =
        when {
            adoptSecondaryAlias -> primaryBase.copy(sessionId = secondaryBase.sessionId)
            normalizePrimary -> {
                val replacementId =
                    if (secondaryHasDirectFork && secondaryBase.sessionId != secondaryBase.storedSessionId) {
                        secondaryBase.sessionId
                    } else {
                        primaryBase.storedSessionId
                    }
                primaryBase.copy(sessionId = replacementId)
            }
            else -> primaryBase
        }
    val normalizeSecondary =
        isFork &&
            !secondaryHasDirectFork &&
            primaryBase.isRealFork(forkChildKeys) &&
            secondaryBase.sessionId != secondaryBase.storedSessionId &&
            secondaryBase.sessionId !in primaryForMerge.routingKeys(forkChildKeys, forkParentsByChild)
    val secondaryForMerge =
        if (normalizeSecondary) secondaryBase.copy(sessionId = secondaryBase.storedSessionId) else secondaryBase
    val mergedAliases =
        if (isFork) {
            primaryForMerge.routingKeys(forkChildKeys, forkParentsByChild) +
                secondaryForMerge.routingKeys(forkChildKeys, forkParentsByChild)
        } else {
            (primary.aliases + secondary.aliases) - forkChildKeys
        }
    val mergedSource =
        when {
            primary.isExternalChannel -> primary.source
            secondary.isExternalChannel -> secondary.source
            primary.isUnknownSource || secondary.isUnknownSource -> ""
            else -> primary.source.ifBlank { secondary.source }
        }
    val strippedSessionIds =
        buildSet {
            if (primaryForMerge.sessionId != primary.sessionId && primary.sessionId.isNotBlank()) add(primary.sessionId)
            if (secondaryForMerge.sessionId != secondary.sessionId && secondary.sessionId.isNotBlank()) add(secondary.sessionId)
        }
    return primaryForMerge.copy(
        aliases = mergedAliases,
        title = primary.title.ifBlank { secondary.title },
        running = if (mergedArchived) false else (primary.running || secondary.running),
        pinned = primary.pinned || secondary.pinned,
        archived = mergedArchived,
        lineageRootId = if (isFork) primary.storedSessionId else primary.lineageRootId,
        source = mergedSource,
        projectId = primary.projectId ?: secondary.projectId,
        unread = primary.unread ?: secondary.unread,
        branchedFrom = primary.branchedFrom ?: secondary.branchedFrom,
        resetFrom = primary.resetFrom ?: secondary.resetFrom,
        forkAfterRowId = primary.forkAfterRowId ?: secondary.forkAfterRowId,
        firstBranchMessage = primary.firstBranchMessage ?: secondary.firstBranchMessage,
        deletionLineage =
            primary.deletionLineage +
                secondary.deletionLineage +
                primaryForMerge.deletionLineage +
                secondaryForMerge.deletionLineage +
                strippedSessionIds,
    )
}

private fun mergeLineageCanonicalEntry(
    existing: DirectorySession,
    incoming: DirectorySession,
    forkChildKeys: Set<String> = emptySet(),
): DirectorySession {
    val cmp = mostRecentDirectorySession.compare(incoming, existing)
    val primary =
        when {
            cmp < 0 -> incoming
            cmp > 0 -> existing
            incoming.storedSessionId < existing.storedSessionId -> incoming
            else -> existing
        }
    val secondary = if (primary === incoming) existing else incoming
    val mergedArchived = existing.archived || incoming.archived
    val mergedSource =
        pickDeterministicExternalSource(primary.source, secondary.source)
            ?: if (primary.isUnknownSource || secondary.isUnknownSource) {
                ""
            } else {
                primary.source.ifBlank { secondary.source }
            }
    return primary.copy(
        aliases = (primary.aliases + secondary.aliases) - forkChildKeys,
        title = primary.title.ifBlank { secondary.title },
        running = if (mergedArchived) false else (primary.running || secondary.running),
        pinned = primary.pinned || secondary.pinned,
        archived = mergedArchived,
        source = mergedSource,
        deletionLineage =
            primary.deletionLineage +
                secondary.deletionLineage +
                primary.storedSessionId +
                secondary.storedSessionId,
    )
}

internal class SessionIdentityIndex private constructor(
    private val entryByCanonical: Map<String, DirectorySession>,
    private val canonicalByEntryStored: Map<String, String>,
    private val canonicalByQualifiedKey: Map<String, String>,
    private val ambiguousKeys: Set<String>,
    val forkChildKeys: Set<String>,
    private val forkCanonicalKeys: Set<String>,
    private val archivedStoredIds: Set<String>,
    private val entriesByStoredId: Map<String, DirectorySession>,
    val forkParentsByChild: Map<String, Set<String>>,
) {
    private fun crossesForkBoundary(keys: Collection<String>): Boolean =
        crossesKnownFork(keys, forkChildKeys) { a, b -> entriesByStoredId.sharesRow(a, b) }

    fun isArchived(session: SessionState): Boolean {
        if (session.placeholderSid) return false
        val profile = session.botProfile ?: return false
        return listOfNotNull(
            session.historySessionId,
            session.storedSessionId,
            session.sessionId,
            session.confirmedRealSid,
        ).asSequence()
            .filter(String::isNotBlank)
            .map { if (it.sessionProfile() != null) it else profileSessionKey(profile, it) }
            .any(::isArchivedKey)
    }

    fun isArchivedKey(qualifiedKey: String): Boolean =
        when {
            qualifiedKey in archivedStoredIds -> true
            qualifiedKey in canonicalByEntryStored && qualifiedKey !in ambiguousKeys ->
                entryByCanonical[canonicalByEntryStored[qualifiedKey]]?.archived == true
            qualifiedKey in canonicalByQualifiedKey && qualifiedKey !in ambiguousKeys ->
                entryByCanonical[canonicalByQualifiedKey[qualifiedKey]]?.archived == true
            else -> entriesByStoredId.values.any { it.archived && qualifiedKey in it.routingKeys(forkChildKeys, forkParentsByChild) }
        }

    fun entriesMatching(qualifiedKey: String): List<DirectorySession> =
        entriesByStoredId.values.filter { it.sessionId == qualifiedKey || it.storedSessionId == qualifiedKey }

    fun canonicalKey(
        profile: String?,
        id: String?,
    ): String? {
        val raw = id?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val qKey = if (raw.sessionProfile() != null) raw else profileSessionKey(profile, raw)
        if (qKey in ambiguousKeys) return null
        return canonicalByQualifiedKey[qKey] ?: "raw:$qKey"
    }

    fun canonicalKey(entry: DirectorySession): String =
        canonicalByEntryStored[entry.storedSessionId]
            ?: if (entry.isRealFork(forkChildKeys)) {
                "fork:${entry.storedSessionId}"
            } else {
                "lineage:${entry.lineageRootId}"
            }

    fun normalizedForRouting(entry: DirectorySession): DirectorySession = entry.normalizedForForks(forkChildKeys, forkParentsByChild)

    fun mergedArchivedEntries(archivedEntries: Collection<DirectorySession>): List<DirectorySession> {
        val requestedCanonical = archivedEntries.mapTo(linkedSetOf()) { canonicalKey(it) }
        val byCanonical = LinkedHashMap<String, DirectorySession>()
        entriesByStoredId.values
            .asSequence()
            .filter { it.archived && canonicalKey(it) in requestedCanonical }
            .forEach { entry ->
                val canonical = canonicalKey(entry)
                val existing = byCanonical[canonical]
                byCanonical[canonical] =
                    if (existing == null) {
                        entry
                    } else {
                        mergeDuplicateStoredEntry(existing, entry, forkChildKeys, forkParentsByChild)
                    }
            }
        return byCanonical.values.sortedByDescending { it.lastActiveAt }
    }

    fun crossesForkBoundary(session: SessionState): Boolean = session.checkForkBoundary { keys -> crossesForkBoundary(keys) }

    fun wouldCrossForkBoundary(
        session: SessionState,
        candidateStoredId: String?,
    ): Boolean {
        if (session.placeholderSid) return false
        if (session.forkQuarantined || crossesForkBoundary(session)) return true
        val target = candidateStoredId?.takeIf(String::isNotBlank) ?: return false
        val qualified = if (target.sessionProfile() != null) target else profileSessionKey(session.botProfile, target)
        return crossesForkBoundary(session.forkBoundaryKeys() + qualified)
    }

    fun sessionActivity(
        session: SessionState,
        states: Map<String, NativeSessionActivity>,
    ): NativeSessionActivity? {
        val profile = session.botProfile ?: return null
        val sessionKey = session.sessionId?.takeIf(String::isNotBlank)?.let { profileSessionKey(profile, it) }
        val storedKey =
            if (crossesForkBoundary(session)) {
                null
            } else {
                session.storedSessionId
                    ?.takeIf(String::isNotBlank)
                    ?.let { profileSessionKey(profile, it) }
                    ?.takeUnless { sessionKey !in forkChildKeys && it in forkChildKeys }
            }
        return sessionKey?.let(states::get) ?: storedKey?.let(states::get)
    }

    fun canonicalKey(session: SessionState): String? {
        if (session.placeholderSid) {
            return session.sessionId?.takeIf(String::isNotBlank)?.let {
                "archive:${profileSessionKey(session.botProfile, it)}"
            }
        }
        if (session.forkQuarantined) return null
        val profile = session.botProfile
        val qKeys =
            buildList {
                session.storedSessionId?.takeIf(String::isNotBlank)?.let { add(profileSessionKey(profile, it)) }
                session.sessionId?.takeIf(String::isNotBlank)?.let { add(profileSessionKey(profile, it)) }
                session.confirmedRealSid?.takeIf(String::isNotBlank)?.let { add(profileSessionKey(profile, it)) }
            }.distinct()
        if (qKeys.isEmpty()) return null
        if (qKeys.any { it in ambiguousKeys }) return null
        if (crossesForkBoundary(qKeys)) return null
        val known = qKeys.mapNotNull { canonicalByQualifiedKey[it] }.distinct()
        return when {
            known.size > 1 -> null
            known.size == 1 -> known.single()
            else -> "raw:${qKeys.first()}"
        }
    }

    fun isFork(entry: DirectorySession): Boolean = entry.isRealFork(forkChildKeys) || canonicalKey(entry) in forkCanonicalKeys

    fun stableSidebarId(entry: DirectorySession): String =
        if (isFork(entry)) {
            entry.storedSessionId
        } else {
            entry.lineageRootId
        }

    fun sidebarDedupKey(item: SessionSidebarItem): String {
        val entry = item.directoryEntry
        if (entry != null) return canonicalKey(entry)
        if (item.isFork) return "fork:${item.key}"
        if (item.key.startsWith("local:") || item.key.startsWith("group:")) return item.key
        return when {
            item.key.startsWith("archived:") -> "lineage:${item.key.removePrefix("archived:")}"
            item.key.startsWith("session:") -> "lineage:${item.key.removePrefix("session:")}"
            else -> item.key
        }
    }

    fun findDirectoryEntry(session: SessionState): DirectorySession? {
        if (session.placeholderSid) return null
        val canonical = canonicalKey(session) ?: return null
        return entryByCanonical[canonical]
    }

    fun findDirectoryEntry(
        profile: String?,
        rawId: String?,
    ): DirectorySession? {
        val canonical = canonicalKey(profile, rawId) ?: return null
        return entryByCanonical[canonical]
    }

    fun findLocalSession(
        entry: DirectorySession,
        sessions: Collection<SessionState>,
    ): SessionState? {
        val profile = entry.storedSessionId.sessionProfile() ?: entry.sessionId.sessionProfile() ?: return null
        val canonical = canonicalKey(entry)
        val matches =
            sessions.filter { session ->
                !session.placeholderSid &&
                    session.hostedRoomKey == null &&
                    session.botProfile == profile &&
                    canonicalKey(session) == canonical
            }
        if (matches.size == 1) return matches.single()
        val rawStored = entry.storedSessionId.rawSessionId()
        return matches.singleOrNull { it.storedSessionId == rawStored }
    }

    fun findLocalSession(
        profile: String?,
        rawId: String,
        localArchive: Boolean,
        sessions: Collection<SessionState>,
    ): SessionState? {
        if (rawId.isBlank()) return null
        if (localArchive) {
            return sessions.singleOrNull {
                it.placeholderSid &&
                    it.hostedRoomKey == null &&
                    it.botProfile == profile &&
                    it.sessionId == rawId
            }
        }
        val canonical = canonicalKey(profile, rawId) ?: return null
        return sessions.singleOrNull { session ->
            !session.placeholderSid &&
                session.hostedRoomKey == null &&
                session.botProfile == profile &&
                canonicalKey(session) == canonical
        }
    }

    companion object {
        fun from(
            directory: SessionDirectory,
            archived: Collection<DirectorySession> = emptyList(),
            forkLinks: Collection<SessionForkLink> = emptyList(),
        ): SessionIdentityIndex {
            val combined = (directory.sessions().asSequence() + archived.asSequence()).toList()
            val forkChildKeys = sessionForkChildKeys(combined.asSequence(), forkLinks)
            val forkParentsByChild = sessionForkParentMap(combined.asSequence(), forkLinks)
            val archivedStoredIds =
                combined.mapNotNullTo(mutableSetOf()) { entry ->
                    entry.storedSessionId.takeIf { entry.archived && it.isNotBlank() }
                }
            val allEntries = LinkedHashMap<String, DirectorySession>()
            for (entry in combined) {
                if (entry.storedSessionId.isBlank()) continue
                val normalized =
                    if (entry.isRealFork(forkChildKeys)) {
                        entry.normalizedForForks(forkChildKeys, forkParentsByChild)
                    } else {
                        entry
                    }
                val existing = allEntries[normalized.storedSessionId]
                allEntries[normalized.storedSessionId] =
                    if (existing == null) {
                        normalized
                    } else {
                        mergeDuplicateStoredEntry(existing, normalized, forkChildKeys, forkParentsByChild)
                    }
            }
            // Linear compression groups share lineageRootId; real forks never coalesce with parent or siblings.
            val entryByCanonical = LinkedHashMap<String, DirectorySession>()
            val canonicalByEntryStored = LinkedHashMap<String, String>()
            val forkCanonicalKeys = mutableSetOf<String>()
            val keyOwners = LinkedHashMap<String, MutableSet<String>>()

            fun claim(
                qKey: String,
                canonical: String,
            ) {
                if (qKey.isBlank()) return
                keyOwners.getOrPut(qKey) { linkedSetOf() }.add(canonical)
            }

            for (entry in allEntries.values) {
                val isFork = entry.isRealFork(forkChildKeys)
                val canonical =
                    if (isFork) {
                        "fork:${entry.storedSessionId}"
                    } else {
                        "lineage:${entry.lineageRootId}"
                    }
                if (isFork) forkCanonicalKeys.add(canonical)
                canonicalByEntryStored[entry.storedSessionId] = canonical
                val existing = entryByCanonical[canonical]
                entryByCanonical[canonical] =
                    if (existing == null) {
                        // Preserve single-entry raw DirectorySession verbatim (SessionIdentityIsolationTest);
                        // routingKeys enforces fork isolation and mergeLineageCanonicalEntry strips forkChildKeys.
                        entry
                    } else {
                        mergeLineageCanonicalEntry(existing, entry, forkChildKeys)
                    }
                for (qKey in entry.routingKeys(forkChildKeys, forkParentsByChild)) claim(qKey, canonical)
            }
            val canonicalByQualifiedKey = LinkedHashMap<String, String>()
            val ambiguousKeys = mutableSetOf<String>()
            for ((qKey, owners) in keyOwners) {
                if (owners.size == 1) {
                    canonicalByQualifiedKey[qKey] = owners.single()
                } else {
                    ambiguousKeys.add(qKey)
                }
            }
            return SessionIdentityIndex(
                entryByCanonical = entryByCanonical,
                canonicalByEntryStored = canonicalByEntryStored,
                canonicalByQualifiedKey = canonicalByQualifiedKey,
                ambiguousKeys = ambiguousKeys,
                forkChildKeys = forkChildKeys,
                forkCanonicalKeys = forkCanonicalKeys,
                archivedStoredIds = archivedStoredIds,
                entriesByStoredId = allEntries,
                forkParentsByChild = forkParentsByChild,
            )
        }
    }
}

internal fun SessionState.permanentReadOnlyPolicy(): SessionWritePolicy.ReadOnly? =
    when {
        placeholderSid -> SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
        sessionId?.takeIf(String::isNotBlank) != null && botProfile.isNullOrBlank() ->
            SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
        attachmentState == AttachmentState.Unattachable -> SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
        writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly) ||
            writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) ||
            writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable) ->
            writePolicy as SessionWritePolicy.ReadOnly
        else -> null
    }

internal fun SessionState.applyQuarantinedWritePolicy() {
    forkQuarantined = true
    writePolicy = permanentReadOnlyPolicy() ?: SessionWritePolicy.PendingSourceVerification
}

internal fun SessionState.applyArchivedWritePolicy(crossesFork: Boolean) {
    archivedKnown = true
    writePolicy =
        permanentReadOnlyPolicy()
            ?: if (crossesFork) {
                SessionWritePolicy.PendingSourceVerification
            } else {
                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            }
}

internal fun resolveSessionWritePolicy(
    session: SessionState,
    index: SessionIdentityIndex,
    routinesSnapshots: Map<String, RoutinesInboxSnapshot>,
): SessionWritePolicy {
    session.permanentReadOnlyPolicy()?.let { return it }
    val sid = session.sessionId?.takeIf(String::isNotBlank)
    if (sid == null) return SessionWritePolicy.Writable
    val dirEntry = index.findDirectoryEntry(session)
    val effectiveSource =
        when {
            dirEntry != null && isExternalChannelSource(dirEntry.source) -> dirEntry.source
            isExternalChannelSource(session.sourceChannel) -> session.sourceChannel
            dirEntry != null && dirEntry.isUnknownSource -> null
            else -> resolveSessionSourceChannel(dirEntry?.source, session.sourceChannel)
        }
    if (index.crossesForkBoundary(session)) {
        return SessionWritePolicy.PendingSourceVerification
    }
    if (dirEntry?.archived == true || index.isArchived(session)) {
        return SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
    }
    if (session.routineContinuationUnlocked) {
        val sourceOk = effectiveSource.isNullOrBlank() || effectiveSource.equals("cron", ignoreCase = true)
        val snap = session.botProfile?.let { routinesSnapshots[it] }
        val routineItem =
            snap?.items?.firstOrNull { it.sessionId == sid || it.sessionId == session.storedSessionId }
        if (sourceOk && routineItem != null && !routineItem.running) {
            return SessionWritePolicy.Writable
        }
    }
    if (isExternalChannelSource(effectiveSource)) {
        return SessionWritePolicy.ReadOnly(
            ReadOnlyReason.ExternalChannel,
            externalChannelDisplayLabel(effectiveSource),
        )
    }
    if (dirEntry == null) {
        if (session.archivedKnown) return SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        when (val existing = session.writePolicy) {
            SessionWritePolicy.PendingSourceVerification -> return existing
            is SessionWritePolicy.ReadOnly -> if (existing.reason == ReadOnlyReason.Archived) return existing
            SessionWritePolicy.Writable -> Unit
        }
    }
    if (isVerifiedDirectSource(effectiveSource)) {
        return SessionWritePolicy.Writable
    }
    return SessionWritePolicy.PendingSourceVerification
}

internal class DirectorySessionRouter(
    private val state: ChatState,
    private val archivedEntries: () -> Collection<DirectorySession>,
    private val forkLinks: () -> Collection<SessionForkLink>,
    private val routinesSnapshots: () -> Map<String, RoutinesInboxSnapshot>,
    private val isProfileActive: (String?) -> Boolean,
    private val canListSessions: (String?) -> Boolean,
    private val isSessionDenied: (SessionState) -> Boolean,
    private val isPhysicalDenied: (String?, String?) -> Boolean,
    private val onForkQuarantined: (() -> Unit)? = null,
) {
    fun identityIndex(): SessionIdentityIndex = SessionIdentityIndex.from(state.directory, archivedEntries(), forkLinks())

    /** 100% pure read predicate: never mutates SessionState fields. */
    fun resolveWritePolicy(
        session: SessionState,
        index: SessionIdentityIndex = identityIndex(),
    ): SessionWritePolicy = resolveSessionWritePolicy(session, index, routinesSnapshots())

    fun hasFinishedRoutine(
        profile: String,
        sessionId: String,
    ): Boolean {
        val snapshot = routinesSnapshots()[profile]?.takeIf { it.supported } ?: return false
        val item = snapshot.items.singleOrNull { it.sessionId == sessionId } ?: return false
        return item.profile == profile && !item.running
    }

    fun syncDirectoryWritePolicies(snapshot: Collection<DirectorySession>): Int {
        val index = identityIndex()
        val routines = routinesSnapshots()
        var updated = 0
        var newlyQuarantined = false
        for (entry in snapshot) {
            val local = index.findLocalSession(entry, state.sessions.values) ?: continue
            val merged = index.findDirectoryEntry(local) ?: entry
            local.applyMergedDirectorySource(merged)
            val resolved = local.sourceChannel
            if (local.routineContinuationUnlocked) {
                val sid = local.sessionId?.takeIf(String::isNotBlank)
                val sourceOk = resolved.isNullOrBlank() || resolved.equals("cron", ignoreCase = true)
                val snap = local.botProfile?.let { routines[it] }
                val routineItem =
                    snap?.items?.firstOrNull {
                        (sid != null && it.sessionId == sid) || it.sessionId == local.storedSessionId
                    }
                if (!sourceOk || routineItem == null || routineItem.running) {
                    local.routineContinuationUnlocked = false
                }
            }
            if (merged.archived || entry.archived || index.isArchived(local)) {
                local.archivedKnown = true
            } else if (!local.forkQuarantined && !index.crossesForkBoundary(local)) {
                local.archivedKnown = false
            }
            val next = resolveWritePolicy(local, index)
            if (index.crossesForkBoundary(local) && !local.forkQuarantined) {
                local.forkQuarantined = true
                newlyQuarantined = true
            }
            if (local.writePolicy != next) {
                local.writePolicy = next
                updated++
            }
        }
        for (local in state.sessions.values) {
            if (local.placeholderSid || local.hostedRoomKey != null) continue
            val crosses = index.crossesForkBoundary(local)
            if (index.isArchived(local)) {
                local.archivedKnown = true
            }
            if (crosses && !local.forkQuarantined) {
                local.forkQuarantined = true
                newlyQuarantined = true
            }
            if (!crosses &&
                !index.isArchived(local) &&
                local.writePolicy != SessionWritePolicy.PendingSourceVerification
            ) {
                continue
            }
            val next = resolveWritePolicy(local, index)
            if (local.writePolicy != next) {
                local.writePolicy = next
                updated++
            }
        }
        if (newlyQuarantined) onForkQuarantined?.invoke()
        return updated
    }

    fun resolveOrTrack(
        entry: DirectorySession,
        index: SessionIdentityIndex = identityIndex(),
    ): SessionState {
        index.findLocalSession(entry, state.sessions.values)?.let { return it }
        val profile = entry.storedSessionId.sessionProfile() ?: entry.sessionId.sessionProfile()
        val rawStored = entry.storedSessionId.rawSessionId()
        val rawSession = entry.sessionId.rawSessionId()
        // On conflict (e.g. root and tip drafts both exist), reuse the exact physical slot instead of creating a 3rd editor.
        val isFork = index.isFork(entry)
        val exact =
            state.sessions.values.firstOrNull {
                !it.placeholderSid &&
                    it.hostedRoomKey == null &&
                    it.botProfile == profile &&
                    !index.crossesForkBoundary(it) &&
                    if (isFork) {
                        it.sessionId == rawStored
                    } else {
                        it.sessionId == rawStored || it.sessionId == rawSession
                    }
            }
        if (exact != null) return exact
        return state.trackSession(rawStored.ifBlank { rawSession }, profile, exactSlotOnly = true)
    }

    private fun openActionFor(
        session: SessionState,
        policy: SessionWritePolicy,
        activity: NativeSessionActivity?,
        skipObserve: Boolean,
        passive: Boolean,
        crossesFork: Boolean = false,
    ): SessionOpenAction {
        if (crossesFork) return SessionOpenAction.ReadOnlyHistoryOnly
        if (session.observedNative != null && session.live == null) {
            return SessionOpenAction.ReconcileObservedReceipt
        }
        if (passive || skipObserve || !policy.canWrite) {
            return SessionOpenAction.ReadOnlyHistoryOnly
        }
        val active = isProfileActive(session.botProfile) && activity != null && activity != NativeSessionActivity.Idle
        return if (active) SessionOpenAction.AttachLiveStream else SessionOpenAction.ReadOnlyHistoryOnly
    }

    fun planDirectoryOpen(
        entry: DirectorySession,
        skipObserve: Boolean = false,
        passive: Boolean = false,
    ): DirectoryOpenPlan {
        val index = identityIndex()
        val session = resolveOrTrack(entry, index)
        val crossesFork = index.crossesForkBoundary(session)
        if (crossesFork && !session.forkQuarantined) {
            session.forkQuarantined = true
            onForkQuarantined?.invoke()
        }
        if (!crossesFork) {
            if (entry.title.isNotBlank()) session.title = entry.title
            session.applyMergedDirectorySource(index.findDirectoryEntry(session) ?: entry)
        }
        val policy = resolveWritePolicy(session, index)
        val qualified = session.sessionId?.let { profileSessionKey(session.botProfile, it) }
        val needsForkSnapshot =
            forkLinks().any { it.needsForkSnapshot && (it.childSessionId == qualified || it.childSessionId == entry.storedSessionId) }
        val forkChildKeys = index.forkChildKeys
        val fallbackActivity =
            qualified
                ?.takeIf { entry.isRealFork(forkChildKeys) || it !in forkChildKeys }
                ?.let { state.directory.activities[it] }
        val activity = entry.activityIn(state.directory.activities, forkChildKeys) ?: fallbackActivity
        val action = openActionFor(session, policy, activity, skipObserve, passive, crossesFork = crossesFork)
        return DirectoryOpenPlan(session, policy, action, needsForkSnapshot)
    }

    fun planWorkspaceOpen(
        id: String,
        profile: String?,
        allowRoutineContinuation: Boolean = false,
        sourceHint: String? = null,
        archived: Boolean = false,
        passive: Boolean = false,
        beforeOpen: ((SessionState, DirectorySession?) -> Boolean)? = null,
    ): WorkspaceOpenPlan? {
        if (!state.logged ||
            !canListSessions(profile) ||
            id.isBlank() ||
            id.sessionProfile() != null ||
            isPhysicalDenied(profile, id)
        ) {
            return null
        }
        val index = identityIndex()
        val qualified = profileSessionKey(profile, id)
        val entries = index.entriesMatching(qualified)
        if (entries.size > 1) return null
        val entry = entries.singleOrNull()
        if (entry != null && !entry.allowsWorkspaceTarget(profile) { isPhysicalDenied(profile, it) }) return null
        val locals =
            state.sessions.values.filter {
                !it.placeholderSid &&
                    it.botProfile == profile &&
                    (it.sessionId == id || (!index.crossesForkBoundary(it) && it.storedSessionId == id))
            }
        if (locals.size > 1) return null
        val local = entry?.let { index.findLocalSession(it, state.sessions.values) } ?: locals.singleOrNull()
        if (local != null &&
            (
                local.botProfile != profile ||
                    local.hostedRoomKey != null ||
                    local.stale ||
                    isSessionDenied(local) ||
                    locals.any { it !== local }
            )
        ) {
            return null
        }
        val priorKeys = state.sessions.keys.toSet()
        val session =
            local?.takeIf { index.crossesForkBoundary(it) }
                ?: entry?.let { resolveOrTrack(it, index) }
                ?: local
                ?: state.trackSession(id, profile, exactSlotOnly = true)
        val createdFresh = session.key !in priorKeys
        val originalSessionId = session.sessionId
        if (beforeOpen?.invoke(session, entry) == false) {
            if (createdFresh) state.discardUnusedFreshSession(session, originalSessionId, profile)
            return null
        }
        val postIndex = identityIndex()
        val postEntry = postIndex.findDirectoryEntry(session) ?: entry
        val crossesFork = postIndex.crossesForkBoundary(session)
        if (crossesFork && !session.forkQuarantined) {
            session.forkQuarantined = true
            onForkQuarantined?.invoke()
        }
        val resolvedSource =
            if (crossesFork) {
                session.sourceChannel
            } else if (postEntry != null) {
                session.applyMergedDirectorySource(postEntry)
                session.sourceChannel
            } else {
                resolveSessionSourceChannel(sourceHint, session.sourceChannel).also {
                    if (!it.isNullOrBlank()) session.sourceChannel = it
                }
            }
        val isEntryArchived = archived || postIndex.isArchived(session) || postIndex.findDirectoryEntry(session)?.archived == true
        if (isEntryArchived) session.archivedKnown = true
        val unlockRoutine = !crossesFork && !isEntryArchived && canUnlockRoutineContinuation(resolvedSource, allowRoutineContinuation)
        if (unlockRoutine) session.routineContinuationUnlocked = true
        val policy =
            session.permanentReadOnlyPolicy()
                ?: when {
                    crossesFork -> SessionWritePolicy.PendingSourceVerification
                    isEntryArchived -> SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                    else -> resolveWritePolicy(session, postIndex)
                }
        val isForkSession = postEntry?.isRealFork(postIndex.forkChildKeys) == true || qualified in postIndex.forkChildKeys
        val qualifiedActivity =
            if (postEntry == null || isForkSession || qualified !in postIndex.forkChildKeys) {
                state.directory.activities[qualified]
            } else {
                null
            }
        val storedActivity =
            if (postIndex.crossesForkBoundary(session)) {
                null
            } else {
                session.storedSessionId
                    ?.takeIf(String::isNotBlank)
                    ?.let { profileSessionKey(profile, it) }
                    ?.takeUnless { !isForkSession && it in postIndex.forkChildKeys }
                    ?.let { state.directory.activities[it] }
            }
        val activity =
            postEntry?.activityIn(state.directory.activities, postIndex.forkChildKeys)
                ?: qualifiedActivity
                ?: storedActivity
        val action = openActionFor(session, policy, activity, skipObserve = unlockRoutine, passive = passive, crossesFork = crossesFork)
        return WorkspaceOpenPlan(session, postEntry, policy, action)
    }

    fun planLocalOpen(
        target: SessionState,
        hasExplicitLocation: Boolean,
    ): SessionOpenAction {
        val index = identityIndex()
        if (index.crossesForkBoundary(target)) return SessionOpenAction.ReadOnlyHistoryOnly
        if (target.observedNative != null && target.live == null) {
            return SessionOpenAction.ReconcileObservedReceipt
        }
        val policy = resolveWritePolicy(target, index)
        if (hasExplicitLocation || !policy.canWrite) return SessionOpenAction.ReadOnlyHistoryOnly
        val activity = index.sessionActivity(target, state.directory.activities)
        return openActionFor(target, policy, activity, skipObserve = false, passive = false)
    }

    fun mergeResolvedAliasShell(
        duplicate: SessionState,
        survivor: SessionState,
        onDetachDuplicate: (SessionState) -> Unit = {},
    ): AliasMergeResult {
        if (duplicate === survivor ||
            duplicate.placeholderSid ||
            survivor.placeholderSid ||
            duplicate.permanentReadOnlyPolicy() != null ||
            survivor.permanentReadOnlyPolicy() != null ||
            duplicate.hostedRoomKey != null ||
            survivor.hostedRoomKey != null ||
            duplicate.previewUnavailable ||
            survivor.previewUnavailable ||
            duplicate.stale ||
            survivor.stale ||
            duplicate.botProfile == null ||
            duplicate.botProfile != survivor.botProfile ||
            isSessionDenied(survivor) ||
            isSessionDenied(duplicate) ||
            duplicate.live != null ||
            duplicate.nativePending != null ||
            duplicate.observedNative != null ||
            duplicate.firstPhoneInput != null ||
            duplicate.desktopUnconfirmed
        ) {
            return AliasMergeResult(survivor, null, transferredComposer = false)
        }
        val index = identityIndex()
        val dupCanonical = index.canonicalKey(duplicate)
        val survCanonical = index.canonicalKey(survivor)
        if (dupCanonical == null || survCanonical == null || dupCanonical != survCanonical) {
            return AliasMergeResult(survivor, null, transferredComposer = false)
        }
        if (!duplicate.transferQueuedComposerTo(survivor)) {
            return AliasMergeResult(survivor, null, transferredComposer = false)
        }
        val dupArchived = duplicate.archivedKnown || duplicate.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        if (dupArchived) survivor.archivedKnown = true
        if (duplicate.directoryLegacy) survivor.directoryLegacy = true
        val dupPending = duplicate.writePolicy == SessionWritePolicy.PendingSourceVerification
        val survPending = survivor.writePolicy == SessionWritePolicy.PendingSourceVerification
        val mergedExt = pickDeterministicExternalSource(survivor.sourceChannel, duplicate.sourceChannel)
        if (mergedExt != null) {
            survivor.sourceChannel = mergedExt
        } else if (!isVerifiedDirectSource(duplicate.sourceChannel) || dupPending) {
            survivor.sourceChannel = null
        }
        survivor.writePolicy =
            survivor.permanentReadOnlyPolicy()
                ?: when {
                    survivor.forkQuarantined -> SessionWritePolicy.PendingSourceVerification
                    survivor.archivedKnown || survivor.writePolicy == SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) ->
                        SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                    isExternalChannelSource(survivor.sourceChannel) ->
                        SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, externalChannelDisplayLabel(survivor.sourceChannel))
                    dupPending || survPending || !isVerifiedDirectSource(survivor.sourceChannel) ->
                        SessionWritePolicy.PendingSourceVerification
                    else -> survivor.writePolicy
                }
        val sameTranscript =
            duplicate.historySessionId != null && duplicate.historySessionId == survivor.historySessionId
        if (survivor.readingPosition == null && duplicate.readingPosition != null && sameTranscript) {
            survivor.readingPosition = duplicate.readingPosition
        }
        duplicate.detachDraft()
        onDetachDuplicate(duplicate)
        duplicate.historyEpoch++
        duplicate.messages = emptyList()
        if (state.currentKey == duplicate.key) state.currentKey = survivor.key
        state.sessions.remove(duplicate.key)
        state.order.remove(duplicate.key)
        return AliasMergeResult(survivor, duplicate.key, transferredComposer = true)
    }
}

internal fun sessionAliasesFrom(
    directory: SessionDirectory,
    archivedEntries: Collection<DirectorySession>,
    forkLinks: Collection<SessionForkLink>,
    profile: String,
    id: String?,
): Set<String> {
    val index = SessionIdentityIndex.from(directory, archivedEntries, forkLinks)
    val entry = index.findDirectoryEntry(profile, id) ?: return emptySet()
    if (index.isFork(entry)) {
        return listOf(entry.sessionId, entry.storedSessionId)
            .filter(String::isNotBlank)
            .mapTo(mutableSetOf()) { it.rawSessionId() }
    }
    return (entry.aliases - index.forkChildKeys)
        .filter(String::isNotBlank)
        .mapTo(mutableSetOf()) { it.rawSessionId() }
}
