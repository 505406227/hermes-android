package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun ObserveWave2SessionArtifacts(
    api: Api,
    state: ChatState,
    session: SessionState,
    activeChatProfile: String?,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
    access: RootSessionAccessPolicy,
) {
    val activeSidForWave2 = session.historySessionId ?: session.sessionId ?: session.storedSessionId
    val artifactOwner = activeChatProfile?.let(wave2.libraryIndex::observedOwner)
    LaunchedEffect(
        session,
        activeChatProfile,
        activeSidForWave2,
        session.historyEpoch,
        session.accessRevision,
        session.messages,
        artifactOwner,
        showVerifiedHistory,
        session.directoryViewOnly,
    ) {
        if (!showVerifiedHistory ||
            access.isSessionDenied(session) ||
            session.directoryViewOnly ||
            historyLoader.crossesForkBoundary(session)
        ) {
            return@LaunchedEffect
        }
        wave2.trackSessionIdentity(session.key, activeChatProfile, activeSidForWave2)
        wave2.seedReactionsFromHistory(session)
        if (currentRoom == null &&
            artifactOwner != null &&
            !session.showingPreview &&
            !session.directoryLegacy &&
            !session.placeholderSid &&
            !session.previewUnavailable &&
            !activeChatProfile.isNullOrBlank() &&
            session.botProfile == activeChatProfile &&
            !activeSidForWave2.isNullOrBlank() &&
            session.messages.isNotEmpty()
        ) {
            val expectedAuth = state.authGeneration
            val expectedHistory = session.historySessionId
            val expectedEpoch = session.historyEpoch
            val expectedOwner = artifactOwner
            val ambiguousRefreshed = AtomicBoolean(false)
            wave2.indexSessionMessages(
                activeChatProfile,
                activeSidForWave2,
                session.displayTitle,
                session.messages,
                parity.receiveVerifiedTools(api, taskAccess, session, wave2.libraryIndex, live = false),
                onAmbiguousCallId = {
                    if (ambiguousRefreshed.compareAndSet(false, true) &&
                        state.logged &&
                        state.authGeneration == expectedAuth &&
                        state.current === session &&
                        !access.isSessionDenied(session) &&
                        !historyLoader.crossesForkBoundary(session) &&
                        session.historySessionId == expectedHistory &&
                        session.historyEpoch == expectedEpoch &&
                        wave2.libraryIndex.sourceOwner(activeChatProfile) == expectedOwner
                    ) {
                        historyLoader.requestSessionHistory(session, force = true)
                    }
                },
            )
            parity.observeArtifacts(
                api,
                taskAccess,
                taskAccess.locate(session),
                session,
                session.messages,
                wave2.libraryIndex,
            )
        }
    }
}
