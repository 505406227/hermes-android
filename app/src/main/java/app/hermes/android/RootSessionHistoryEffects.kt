package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember

/** Read-only visibility flags controlling whether history, fork guards, and previews may render. */
internal data class SessionHistoryVisibility(
    val showSessionHistory: Boolean,
    val mixedForkHistory: Boolean,
    val showVerifiedHistory: Boolean,
)

/** Computes [SessionHistoryVisibility] from explicit profile, denial, and fork-boundary predicates. */
internal fun computeSessionHistoryVisibility(
    session: SessionState,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    crossesForkBoundary: (SessionState) -> Boolean,
): SessionHistoryVisibility {
    val showSessionHistory = canDisplayProfile(session.botProfile) && !isSessionDenied(session)
    val mixedForkHistory = showSessionHistory && crossesForkBoundary(session)
    val showVerifiedHistory = showSessionHistory && !mixedForkHistory
    return SessionHistoryVisibility(
        showSessionHistory = showSessionHistory,
        mixedForkHistory = mixedForkHistory,
        showVerifiedHistory = showVerifiedHistory,
    )
}

/**
 * Computes [SessionHistoryVisibility] using [historyLoader]'s fork-boundary check and [access]'s
 * profile/denial checks.
 */
internal fun computeSessionHistoryVisibility(
    session: SessionState,
    historyLoader: SessionHistoryLoader,
    access: RootSessionAccessPolicy,
): SessionHistoryVisibility =
    computeSessionHistoryVisibility(
        session = session,
        canDisplayProfile = access::canDisplayProfile,
        isSessionDenied = access::isSessionDenied,
        crossesForkBoundary = historyLoader::crossesForkBoundary,
    )

/**
 * Returns true when the current session should invoke `coldStartRestore.restorePending(session)`.
 * Intentionally checks `session.runJob?.isActive != true` (distinct from `turnExecution.hasActiveOwner`).
 */
internal fun shouldResumeCurrentSession(
    session: SessionState,
    canResumeCurrent: Boolean,
    isLogged: Boolean,
    hasDeferredDraft: Boolean,
): Boolean =
    canResumeCurrent &&
        isLogged &&
        session.live == null &&
        session.runJob?.isActive != true &&
        !session.preparingPhonePrompt &&
        (
            session.nativePending != null ||
                session.observedNative != null ||
                hasDeferredDraft ||
                (session.lastCreateKey.isNotBlank() && !session.sessionId.isNullOrBlank() && !session.placeholderSid)
        )

/**
 * Runs the active-session interjection sync, pending-turn resume, revoked-profile cleanup /
 * initial history fetch, and read-only cached preview effects verbatim over [SessionHistoryLoader].
 */
@Composable
internal fun RootSessionHistorySyncEffects(
    port: ChatReadingRestorePort,
    session: SessionState,
    coldStartRestore: ColdStartRestoreCoordinator,
    visibility: SessionHistoryVisibility = computeSessionHistoryVisibility(session, port.historyLoader, port.access),
) {
    val state = port.state
    val profiles = port.profiles
    val localSearch = port.localSearch
    val historyLoader = port.historyLoader
    val access = port.access
    val showSessionHistory = visibility.showSessionHistory
    val mixedForkHistory = visibility.mixedForkHistory
    val showVerifiedHistory = visibility.showVerifiedHistory
    val interjection =
        if (
            showVerifiedHistory &&
            session.live == null &&
            session.queue.steering == null &&
            !session.previewUnavailable
        ) {
            remember(session.messages) {
                session.messages.lastOrNull { it.localInterjectionOf != null }?.localInterjectionOf
            }
        } else {
            null
        }
    LaunchedEffect(session, session.historySessionId, interjection) {
        if (state.logged && interjection != null && !access.isSessionDenied(session)) {
            historyLoader.requestSessionHistory(session, interjection = interjection)
        }
    }
    val canResumeCurrent = showVerifiedHistory && !session.previewUnavailable && access.canChat(session.botProfile)
    LaunchedEffect(session, session.historySessionId, canResumeCurrent) {
        val checkDeferredDraft =
            canResumeCurrent &&
                state.logged &&
                session.live == null &&
                session.runJob?.isActive != true &&
                !session.preparingPhonePrompt &&
                session.nativePending == null &&
                session.observedNative == null
        if (
            shouldResumeCurrentSession(
                session = session,
                canResumeCurrent = canResumeCurrent,
                isLogged = state.logged,
                hasDeferredDraft = checkDeferredDraft && coldStartRestore.hasDeferredDraft(session),
            )
        ) {
            coldStartRestore.restorePending(session)
        }
    }
    LaunchedEffect(localSearch, session, session.historySessionId, showSessionHistory, mixedForkHistory) {
        clearRevokedProfileHistory(
            listOf(session),
            profiles.awaitingDirectoryCheck,
            state.turnExecution,
            access::canDisplayProfile,
        )
        if (!showSessionHistory) {
            historyLoader.evictRevokedProfiles()
            return@LaunchedEffect
        }
        if (mixedForkHistory) return@LaunchedEffect
        session.historySessionId ?: return@LaunchedEffect
        if (
            state.logged &&
            session.messages.isEmpty() &&
            session.appliedHistory == null &&
            session.historyError == null
        ) {
            historyLoader.requestSessionHistory(session)
        }
    }
    CachedSessionPreviewEffect(
        session = session,
        profiles = profiles,
        searchKey = localSearch,
        showSessionHistory = showSessionHistory,
        mixedForkHistory = mixedForkHistory,
        isLogged = { state.logged },
        authGeneration = { state.authGeneration },
        isSessionActive = { state.sessions[session.key] === session || state.composer === session },
        canDisplayProfile = access::canDisplayProfile,
        isSessionDenied = access::isSessionDenied,
        crossesForkBoundary = historyLoader::crossesForkBoundary,
        sourceOwner = historyLoader::sourceAt,
        sessionInvalidationEpoch = localSearch::sessionInvalidationEpoch,
        loadPreview = localSearch::historyPreview,
        matchesCurrentOwner = historyLoader::matchesCurrentOwnerForPreview,
    )
}
