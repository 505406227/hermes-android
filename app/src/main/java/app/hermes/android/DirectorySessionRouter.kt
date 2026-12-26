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

internal class SessionIdentityIndex private constructor(
    private val entryByCanonical: Map<String, DirectorySession>,
    private val canonicalByEntryStored: Map<String, String>,
    private val canonicalByQualifiedKey: Map<String, String>,
    private val ambiguousKeys: Set<String>,
    private val forkChildKeys: Set<String>,
    private val forkCanonicalKeys: Set<String>,
) {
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

    fun canonicalKey(session: SessionState): String? {
        if (session.placeholderSid) {
            return session.sessionId?.takeIf(String::isNotBlank)?.let {
                "archive:${profileSessionKey(session.botProfile, it)}"
            }
        }
        val profile = session.botProfile
        val qKeys =
            buildList {
                session.storedSessionId?.takeIf(String::isNotBlank)?.let { add(profileSessionKey(profile, it)) }
                session.sessionId?.takeIf(String::isNotBlank)?.let { add(profileSessionKey(profile, it)) }
                session.confirmedRealSid?.takeIf(String::isNotBlank)?.let { add(profileSessionKey(profile, it)) }
            }.distinct()
        if (qKeys.isEmpty()) return null
        if (qKeys.any { it in ambiguousKeys }) return null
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
            val allEntries = LinkedHashMap<String, DirectorySession>()
            for (entry in directory.sessions().asSequence() + archived.asSequence()) {
                val existing = allEntries[entry.storedSessionId]
                allEntries[entry.storedSessionId] =
                    if (existing == null || !existing.archived && entry.archived) existing ?: entry else entry
            }
            val forkChildKeys = mutableSetOf<String>()
            for (link in forkLinks) {
                if (link.childSessionId.isNotBlank()) forkChildKeys.add(link.childSessionId)
            }
            for (entry in allEntries.values) {
                if (!entry.branchedFrom.isNullOrBlank() || entry.forkAfterRowId != null) {
                    if (entry.sessionId.isNotBlank()) forkChildKeys.add(entry.sessionId)
                    if (entry.storedSessionId.isNotBlank()) forkChildKeys.add(entry.storedSessionId)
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
                if (existing == null) {
                    entryByCanonical[canonical] = entry
                } else if (mostRecentDirectorySession.compare(entry, existing) < 0) {
                    entryByCanonical[canonical] = entry
                }
                if (isFork) {
                    // Never pull parent lineageRootId, branchedFrom, or deletionLineage into fork ownership.
                    claim(entry.sessionId, canonical)
                    claim(entry.storedSessionId, canonical)
                } else {
                    for (qKey in entry.allKnownKeys()) {
                        if (qKey !in forkChildKeys) claim(qKey, canonical)
                    }
                }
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
            )
        }
    }
}

internal fun resolveSessionWritePolicy(
    session: SessionState,
    index: SessionIdentityIndex,
    routinesSnapshots: Map<String, RoutinesInboxSnapshot>,
): SessionWritePolicy {
    if (session.placeholderSid) return SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
    val sid = session.sessionId?.takeIf(String::isNotBlank)
    if (sid != null && session.botProfile.isNullOrBlank()) {
        return SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
    }
    if (session.attachmentState == AttachmentState.Unattachable) {
        return SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
    }
    if (sid == null) return SessionWritePolicy.Writable
    val dirEntry = index.findDirectoryEntry(session)
    val effectiveSource = resolveSessionSourceChannel(dirEntry?.source, session.sourceChannel)
    if (dirEntry?.archived == true) return SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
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
) {
    fun identityIndex(): SessionIdentityIndex = SessionIdentityIndex.from(state.directory, archivedEntries(), forkLinks())

    /** 100% pure read predicate: never mutates SessionState fields. */
    fun resolveWritePolicy(
        session: SessionState,
        index: SessionIdentityIndex = identityIndex(),
    ): SessionWritePolicy = resolveSessionWritePolicy(session, index, routinesSnapshots())

    fun syncDirectoryWritePolicies(snapshot: Collection<DirectorySession>): Int {
        val index = identityIndex()
        val routines = routinesSnapshots()
        var updated = 0
        for (entry in snapshot) {
            val local = index.findLocalSession(entry, state.sessions.values) ?: continue
            val resolved = resolveSessionSourceChannel(entry.source, local.sourceChannel)
            if (!resolved.isNullOrBlank() && local.sourceChannel != resolved) {
                local.sourceChannel = resolved
            }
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
            val next = resolveWritePolicy(local, index)
            if (local.writePolicy != next) {
                local.writePolicy = next
                updated++
            }
        }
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
        val exact =
            state.sessions.values.firstOrNull {
                !it.placeholderSid &&
                    it.hostedRoomKey == null &&
                    it.botProfile == profile &&
                    (it.sessionId == rawStored || it.sessionId == rawSession)
            }
        if (exact != null) return exact
        return state.trackSession(rawStored.ifBlank { rawSession }, profile)
    }

    private fun openActionFor(
        session: SessionState,
        policy: SessionWritePolicy,
        activity: NativeSessionActivity?,
        skipObserve: Boolean,
        passive: Boolean,
    ): SessionOpenAction {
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
        if (entry.title.isNotBlank()) session.title = entry.title
        val resolvedSource = resolveSessionSourceChannel(entry.source, session.sourceChannel)
        if (!resolvedSource.isNullOrBlank()) session.sourceChannel = resolvedSource
        val policy = resolveWritePolicy(session, index)
        val qualified = session.sessionId?.let { profileSessionKey(session.botProfile, it) }
        val needsForkSnapshot =
            forkLinks().any { it.needsForkSnapshot && (it.childSessionId == qualified || it.childSessionId == entry.storedSessionId) }
        val forkChildKeys = forkLinks().mapNotNullTo(mutableSetOf()) { it.childSessionId.takeIf(String::isNotBlank) }
        val activity = entry.activityIn(state.directory.activities, forkChildKeys) ?: qualified?.let { state.directory.activities[it] }
        val action = openActionFor(session, policy, activity, skipObserve, passive)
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
        val entries = state.directory.sessions().filter { it.sessionId == qualified || it.storedSessionId == qualified }
        if (entries.size > 1) return null
        val entry = entries.singleOrNull()
        if (entry != null && !entry.allowsWorkspaceTarget(profile) { isPhysicalDenied(profile, it) }) return null
        val locals =
            state.sessions.values.filter {
                !it.placeholderSid && it.botProfile == profile && (it.sessionId == id || it.storedSessionId == id)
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
        val session = entry?.let { resolveOrTrack(it, index) } ?: local ?: state.trackSession(id, profile)
        if (beforeOpen?.invoke(session, entry) == false) return null
        val resolvedSource = resolveSessionSourceChannel(entry?.source, sourceHint, session.sourceChannel)
        if (!resolvedSource.isNullOrBlank()) session.sourceChannel = resolvedSource
        val unlockRoutine = !archived && canUnlockRoutineContinuation(resolvedSource, allowRoutineContinuation)
        if (unlockRoutine) session.routineContinuationUnlocked = true
        val policy =
            if (archived) {
                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            } else {
                resolveWritePolicy(session, index)
            }
        val forkChildKeys = forkLinks().mapNotNullTo(mutableSetOf()) { it.childSessionId.takeIf(String::isNotBlank) }
        val activity =
            entry?.activityIn(state.directory.activities, forkChildKeys)
                ?: state.directory.activities[qualified]
                ?: session.storedSessionId?.let { state.directory.activities[profileSessionKey(profile, it)] }
        val action = openActionFor(session, policy, activity, skipObserve = unlockRoutine, passive = passive)
        return WorkspaceOpenPlan(session, entry, policy, action)
    }

    fun planLocalOpen(
        target: SessionState,
        hasExplicitLocation: Boolean,
    ): SessionOpenAction {
        if (target.observedNative != null && target.live == null) {
            return SessionOpenAction.ReconcileObservedReceipt
        }
        val policy = resolveWritePolicy(target)
        if (hasExplicitLocation || !policy.canWrite) return SessionOpenAction.ReadOnlyHistoryOnly
        val profile = target.botProfile
        val activity =
            target.sessionId?.let { state.directory.activities[profileSessionKey(profile, it)] }
                ?: target.storedSessionId?.let { state.directory.activities[profileSessionKey(profile, it)] }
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
            duplicate.hostedRoomKey != null ||
            survivor.hostedRoomKey != null ||
            duplicate.previewUnavailable ||
            survivor.previewUnavailable ||
            duplicate.stale ||
            survivor.stale ||
            duplicate.botProfile == null ||
            duplicate.botProfile != survivor.botProfile ||
            isSessionDenied(survivor) ||
            duplicate.live != null ||
            duplicate.nativePending != null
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
        val sameTranscript =
            duplicate.historySessionId != null && duplicate.historySessionId == survivor.historySessionId
        if (survivor.readingPosition == null && duplicate.readingPosition != null && sameTranscript) {
            survivor.readingPosition = duplicate.readingPosition
        }
        duplicate.observedNative = null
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
