package app.hermes.android

/** A Bot may allow opening a known conversation without granting access to its directory.
 * Inbox totals and notifications expose a list of conversations and therefore require both grants. */
internal fun ResultSource.canListInInbox(
    directoryDenied: (String) -> Boolean,
    sessionDenied: (String, String) -> Boolean,
): Boolean {
    if (kind != ResultKind.Native) return true
    val bot = profile?.takeIf { it.isNotBlank() } ?: return false
    return owner.isNotBlank() &&
        storedId.isNotBlank() &&
        !directoryDenied(bot) &&
        !sessionDenied(bot, owner) &&
        !sessionDenied(bot, storedId)
}

/** Only ordinary compression may share a read receipt. Unclaimed old aliases remain valid on a linear chain. */
private fun SessionIdentityIndex.oneReadOwner(
    profile: String,
    keys: Set<String>,
): Boolean {
    val fork = keys.any(forkChildKeys::contains)
    var known: String? = null
    for (key in keys) {
        if (key.sessionProfile() != profile) return false
        val owner = canonicalKey(profile, key) ?: return false
        if (!fork && owner.startsWith("raw:")) continue
        if (known != null && known != owner) return false
        known = owner
    }
    return true
}

private fun ResultSource.readKeys(profile: String): Set<String> =
    setOf(profileSessionKey(profile, owner), profileSessionKey(profile, storedId))

internal fun ResultSource.belongsToRead(
    ids: Set<String>,
    index: SessionIdentityIndex,
): Boolean {
    val bot = profile ?: return false
    if (kind != ResultKind.Native || ids.none(::belongsToSession)) return false
    return index.oneReadOwner(bot, ids + readKeys(bot))
}

/** The unread result may name an earlier alias absent from the visible row. Recheck it before acknowledgement. */
internal class PrivateReadScope private constructor(
    private val profile: String,
    val sessions: Set<String>,
    private val evidence: Set<String>,
    private val children: Set<String>,
) {
    fun retains(
        target: SessionState,
        index: SessionIdentityIndex,
    ): Boolean {
        if (target.botProfile != profile || target.hostedRoomKey != null || target.previewUnavailable) return false
        if (index.crossesForkBoundary(target)) return false
        val now = target.knownSessionKeys()
        if (sessions.isEmpty()) return now.isEmpty()
        return now.any(sessions::contains) &&
            evidence.intersect(index.forkChildKeys) == children &&
            index.oneReadOwner(profile, evidence + now)
    }

    companion object {
        fun capture(
            profile: String,
            ids: Set<String>,
            matching: List<TaskResult>,
            index: SessionIdentityIndex,
        ): PrivateReadScope? {
            val evidence = matching.flatMapTo(ids.toMutableSet()) { it.source.readKeys(profile) }
            if (!index.oneReadOwner(profile, evidence)) return null
            return PrivateReadScope(profile, ids, evidence, evidence.intersect(index.forkChildKeys))
        }
    }
}

internal fun privateEntrySnapshot(
    target: SessionState?,
    entry: DirectorySession?,
    results: List<TaskResult>,
    marked: (String) -> Boolean,
    hasRead: (String) -> Boolean,
    index: SessionIdentityIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOfNotNull(entry))),
): UnreadSnapshot {
    val profile = target?.botProfile ?: entry?.sessionId?.sessionProfile() ?: return UnreadSnapshot()
    if (target?.previewUnavailable == true || target?.hostedRoomKey != null) return UnreadSnapshot()
    if (target != null && index.crossesForkBoundary(target)) return UnreadSnapshot()
    if (entry != null &&
        (entry.sessionId.sessionProfile() != profile || target != null && index.findLocalSession(entry, listOf(target)) !== target)
    ) {
        return UnreadSnapshot()
    }
    val routed = entry?.let(index::normalizedForRouting)
    val ids = routed?.routingKeys(index.forkChildKeys).orEmpty() + target?.knownSessionKeys().orEmpty()
    val matching = results.filter { it.unread && it.source.profile == profile && it.source.belongsToRead(ids, index) }
    val scope = PrivateReadScope.capture(profile, ids, matching, index) ?: return UnreadSnapshot()
    val notices =
        target
            ?.messageRequests()
            .orEmpty()
            .map { it.key }
            .filterNot(hasRead)
            .toSet()
    val keys =
        buildSet {
            target?.let { add("local:${it.key}") }
            if (entry != null) {
                add(index.canonicalKey(entry))
            } else if (target != null) {
                val owner = index.canonicalKey(target)
                if (owner?.startsWith("fork:") == true) {
                    add(owner)
                } else {
                    target.sessionId?.let { add("lineage:${profileSessionKey(profile, it)}") }
                }
            }
        }
    return UnreadSnapshot(
        results = matching.mapTo(linkedSetOf()) { it.key },
        notices = notices,
        marks = keys.filter(marked).toSet(),
        privateScope = scope,
    )
}

internal fun groupEntrySnapshot(
    room: HostedGroupRoom,
    history: HostedGroupHistory,
    results: List<TaskResult>,
    marked: (String) -> Boolean,
    hasRead: (String) -> Boolean,
): UnreadSnapshot {
    val snapshot = groupMessageSummary(room, history, results, read = hasRead).unreadItems
    return if (marked(
            room.key,
        )
    ) {
        snapshot.copy(
            marks = setOf(room.key),
            count = snapshot.count.coerceAtLeast(1),
        )
    } else {
        snapshot
    }
}

internal fun MessageFeedRow.namesDestination(session: SessionState): Boolean {
    if (profile != session.botProfile || session.previewUnavailable) return false
    if (room != null) return room.key == session.hostedRoomKey
    if (session.hostedRoomKey != null) return false
    return if (item.sessionIds.isEmpty()) {
        local === session
    } else {
        session.knownSessionKeys().any(
            item.sessionIds::contains,
        )
    }
}

/** Reading a result itself doesn't count as entering the conversation that produced it. */
internal fun ResultSource.discussionEntry(
    target: SessionState,
    snapshot: UnreadSnapshot,
): ConversationReads.Entry? {
    if (profile == null || profile != target.botProfile || target.previewUnavailable) return null
    val matches =
        when (kind) {
            ResultKind.Native -> target.hostedRoomKey == null && target.knownSessionKeys().any(::belongsToSession)
            ResultKind.Group -> target.hostedRoomKey == owner
            ResultKind.Schedule, ResultKind.Legacy -> false
        }
    return if (matches) ConversationReads.Entry(target, snapshot) else null
}
