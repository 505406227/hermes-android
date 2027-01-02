package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun ObserveWave2SessionArtifacts(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    parity: ParityRootState,
) {
    val session = target.session
    val activeChatProfile = target.profile
    val activeSidForWave2 = session.historySessionId ?: session.sessionId ?: session.storedSessionId
    val artifactOwner = activeChatProfile?.let(port.wave2.libraryIndex::observedOwner)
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
        port.wave2.trackSessionIdentity(session.key, activeChatProfile, activeSidForWave2)
        port.wave2.seedReactionsFromHistory(session)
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
            port.wave2.indexSessionMessages(
                activeChatProfile,
                activeSidForWave2,
                session.displayTitle,
                session.messages,
                parity.receiveVerifiedTools(port.api, port.taskAccess, session, port.wave2.libraryIndex, live = false),
                onAmbiguousCallId = {
                    if (shouldRefreshAmbiguousCallId(
                            target = target,
                            ambiguousRefreshed = ambiguousRefreshed,
                            expectedHistory = expectedHistory,
                            expectedEpoch = expectedEpoch,
                            expectedOwner = expectedOwner,
                            currentOwner = port.wave2.libraryIndex.sourceOwner(activeChatProfile),
                        )
                    ) {
                        port.historyLoader.requestSessionHistory(session, force = true)
                    }
                },
            )
            parity.observeArtifacts(
                port.api,
                port.taskAccess,
                port.taskAccess.locate(session),
                session,
                session.messages,
                port.wave2.libraryIndex,
            )
        }
    }
}
