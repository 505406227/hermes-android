package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun ObserveWave2SessionArtifacts(
    target: ActiveChatSessionTarget,
    api: Api,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
) {
    val session = target.session
    val activeChatProfile = target.profile
    val activeSidForWave2 = session.historySessionId ?: session.sessionId ?: session.storedSessionId
    val artifactOwner = activeChatProfile?.let(wave2.libraryIndex::observedOwner)
    LaunchedEffect(
        session,
        target.capturedAuth,
        activeChatProfile,
        activeSidForWave2,
        session.historyEpoch,
        session.accessRevision,
        session.messages,
        artifactOwner,
        target.showVerifiedHistory,
        session.directoryViewOnly,
    ) {
        if (!target.showVerifiedHistory ||
            target.isDeniedNow() ||
            session.directoryViewOnly ||
            target.crossesForkNow()
        ) {
            return@LaunchedEffect
        }
        wave2.trackSessionIdentity(session.key, activeChatProfile, activeSidForWave2)
        wave2.seedReactionsFromHistory(session)
        if (target.room == null &&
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
                    if (shouldRefreshAmbiguousCallId(
                            target = target,
                            ambiguousRefreshed = ambiguousRefreshed,
                            expectedHistory = expectedHistory,
                            expectedEpoch = expectedEpoch,
                            expectedOwner = expectedOwner,
                            currentOwner = wave2.libraryIndex.sourceOwner(activeChatProfile),
                        )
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
