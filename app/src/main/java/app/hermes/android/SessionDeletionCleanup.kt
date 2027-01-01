package app.hermes.android

import kotlinx.coroutines.launch

/**
 * Partitions deleted sessions around fork boundaries, removes clean sessions, quarantines mixed
 * sessions, and fans out cleanup across local search, history, sprint, inbox, archives, and disk.
 */
internal fun evictDeletedRootSessions(
    profile: String,
    deletedIds: Set<String>,
    accountKey: String,
    serverOrigin: String,
    state: ChatState,
    localSearch: LocalSessionSearch,
    historyLoader: SessionHistoryLoader,
    sprint: SprintWorkspaceController,
    organization: SessionOrganization,
    resultInbox: ResultInboxStore,
    archives: ArchiveChanges,
    readingPositions: ChatReadingPositionStore,
    wave2: Wave2WorkspaceController,
    artifactTracker: ArtifactDiscoveryTracker,
    directoryPolling: DirectoryPolling,
    persistence: WorkspacePersistenceCoordinator,
    currentForkChildKeys: () -> Set<String>,
    currentForkParentMap: () -> Map<String, Set<String>>,
    currentArchivedEntries: () -> Collection<DirectorySession>,
    clearSearchMatchesForKeys: (Set<String>, Set<String>) -> Unit,
    onNewChat: () -> Unit,
) {
    if (deletedIds.isEmpty()) return
    val qualifiedIds = deletedIds.mapTo(mutableSetOf()) { profileSessionKey(profile, it) }
    val deleteForkChildKeys = currentForkChildKeys()
    val deleteForkParents = currentForkParentMap()
    val combinedEntries = state.directory.sessions() + currentArchivedEntries()
    val (mixedMatches, matches) =
        state.sessions.values
            .filter {
                !it.placeholderSid &&
                    it.botProfile == profile &&
                    (
                        it.sessionId in deletedIds ||
                            it.storedSessionId in deletedIds ||
                            it.confirmedRealSid in deletedIds ||
                            it.historySessionId in deletedIds
                    )
            }.partition {
                it.crossesForkBoundary(deleteForkChildKeys, combinedEntries, deleteForkParents) ||
                    (
                        it.writePolicy == SessionWritePolicy.PendingSourceVerification &&
                            listOfNotNull(
                                it.sessionId?.takeIf(String::isNotBlank),
                                it.storedSessionId?.takeIf(String::isNotBlank),
                                it.confirmedRealSid?.takeIf(String::isNotBlank),
                            ).distinct().size > 1
                    )
            }
    if (matches.any { it.key == state.currentKey }) onNewChat()
    matches.forEach { doomed ->
        state.turnExecution.invalidateAndCancel(doomed)
        doomed.subagentWatchJob?.cancel()
        doomed.saveComposer(ComposerQueue(), "", emptyList())
        state.sessions.remove(doomed.key)
        state.order.remove(doomed.key)
    }
    mixedMatches.forEach { mixed ->
        mixed.applyQuarantinedWritePolicy()
        mixed.clearUnavailableHistory(state.turnExecution)
    }
    state.appScope.launch {
        qualifiedIds.forEach { localSearch.forget(it) }
    }
    historyLoader.evictSessions(qualifiedIds)
    clearSearchMatchesForKeys(qualifiedIds, (matches + mixedMatches).map { it.key }.toSet())
    qualifiedIds.forEach { qualified ->
        sprint.evictParentSession(qualified)
        organization.forget(qualified, deleteForkChildKeys)
        ListeningQueue.forgetSession(accountKey, qualified)
        resultInbox.forget { it.belongsToSession(qualified) }
    }
    deletedIds.forEach { deletedId ->
        archives.forget(profile, deletedId)
        readingPositions.save(profile, deletedId, null)
    }
    wave2.removeDeletedSessionArtifacts(profile, deletedIds)
    artifactTracker.removeSessions(serverOrigin, profile, deletedIds)
    directoryPolling.changed(profile)
    persistence.persist(sync = mixedMatches.isNotEmpty())
}
