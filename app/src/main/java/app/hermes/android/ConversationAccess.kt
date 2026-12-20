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

internal fun privateEntrySnapshot(
    target: SessionState?,
    entry: DirectorySession?,
    results: List<TaskResult>,
    marked: (String) -> Boolean,
    hasRead: (String) -> Boolean,
): UnreadSnapshot {
    val profile =
        target?.botProfile ?: entry?.sessionId?.sessionProfile() ?: return UnreadSnapshot()
    if (target?.previewUnavailable == true ||
        target?.hostedRoomKey != null ||
        entry != null &&
        (
            entry.sessionId.sessionProfile() != profile ||
                target != null &&
                entry.findLocal(listOf(target)) !== target
        )
    ) {
        return UnreadSnapshot()
    }
    val ids =
        (entry?.allKnownKeys().orEmpty() + target?.knownSessionKeys().orEmpty()).filter {
            it.sessionProfile() ==
                profile
        }
    val items =
        results
            .filter { item ->
                item.unread && item.source.profile == profile && ids.any(item.source::belongsToSession)
            }.mapTo(linkedSetOf()) { it.key }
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
            entry?.lineageRootId?.takeIf { it.sessionProfile() == profile }?.let { add("lineage:$it") }
            if (entry ==
                null
            ) {
                target?.sessionId?.let { add("lineage:${profileSessionKey(profile, it)}") }
            }
        }
    return UnreadSnapshot(items, notices, keys.filter(marked).toSet())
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
