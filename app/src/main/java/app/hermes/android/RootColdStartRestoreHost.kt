package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CoroutineScope

/**
 * Builds [ColdStartRestoreCoordinator] over [ChatStateColdStartAdapter] with explicit room,
 * physical-denial, verification, and side-effect adapters. Keeps [isPhysicalSessionDenied]
 * bound to caller-supplied `sprint.isPhysicalSessionDenied` rather than `taskAccess`.
 */
internal fun buildColdStartRestoreCoordinator(
    prefs: SharedPreferences,
    accountKey: String,
    state: ChatState,
    scope: CoroutineScope,
    persistence: WorkspacePersistenceCoordinator,
    historyLoader: SessionHistoryLoader,
    observationCoordinator: SessionObservationCoordinator,
    bindGroup: (String, HostedGroupRoom) -> Unit,
    roomForDraft: (String) -> HostedGroupRoom?,
    isPhysicalSessionDenied: (String?, String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    awaitingVerification: (SessionState) -> Boolean,
    crossesForkBoundary: (SessionState) -> Boolean,
    canDisplayProfile: (String?) -> Boolean,
    canChat: (String?) -> Boolean,
    nextRoute: () -> String?,
    hydrateReadingPosition: (SessionState, Boolean) -> Unit,
    touchReadingPosition: (SessionState) -> Unit,
    watchSubagents: (SessionState) -> Unit,
    holdDesktopDelivery: (SessionState) -> Unit,
    startNativeRestoring: suspend (SessionState, String, String) -> Boolean,
): ColdStartRestoreCoordinator {
    val chatStateAdapter = ChatStateColdStartAdapter(state, prefs)
    return ColdStartRestoreCoordinator(
        prefs = prefs,
        accountKey = accountKey,
        scope = scope,
        persistence = persistence,
        historyLoader = historyLoader,
        observationCoordinator = observationCoordinator,
        sessionHost = chatStateAdapter,
        recovery = chatStateAdapter,
        access =
            object : ColdStartAccessAndRooms {
                override fun prepareSavedRoom(draftKey: String): (() -> String)? =
                    roomForDraft(draftKey)?.let { room ->
                        {
                            bindGroup(room.key, room)
                            state.groupSession(room.key, room.profile).key
                        }
                    }

                override fun hasRoomForDraft(draftKey: String): Boolean = roomForDraft(draftKey) != null

                override fun isPhysicalSessionDenied(
                    profile: String?,
                    sessionId: String?,
                ): Boolean = isPhysicalSessionDenied(profile, sessionId)

                override fun isSessionDenied(session: SessionState): Boolean = isSessionDenied(session)

                override fun awaitingVerification(session: SessionState): Boolean = awaitingVerification(session)

                override fun crossesForkBoundary(session: SessionState): Boolean = crossesForkBoundary(session)

                override fun canDisplayProfile(profile: String?): Boolean = canDisplayProfile(profile)

                override fun canChat(profile: String?): Boolean = canChat(profile)

                override fun nextRoute(): String? = nextRoute()
            },
        effects =
            object : ColdStartSideEffects {
                override fun hydrateReadingPosition(
                    session: SessionState,
                    touch: Boolean,
                ) = hydrateReadingPosition(session, touch)

                override fun touchReadingPosition(session: SessionState) = touchReadingPosition(session)

                override fun watchSubagents(session: SessionState) = watchSubagents(session)

                override fun holdDesktopDelivery(session: SessionState) = holdDesktopDelivery(session)

                override suspend fun startNativeRestoring(
                    session: SessionState,
                    text: String,
                    key: String,
                ): Boolean = startNativeRestoring(session, text, key)
            },
    )
}

/**
 * Remembers one [ColdStartRestoreCoordinator] bound to the exact cold-start restore keys,
 * keeping `sprint.isPhysicalSessionDenied(profile, sessionId)` and
 * `profiles.awaitingDirectoryCheck || personalAccess.awaitingRecovery(session)` intact.
 */
@Composable
internal fun rememberRootColdStartRestore(
    prefs: SharedPreferences,
    accountKey: String,
    state: ChatState,
    scope: CoroutineScope,
    access: RootSessionAccessPolicy,
    directoryOwner: SessionDirectoryObservationOwner,
    persistence: WorkspacePersistenceCoordinator,
    groups: HostedGroups,
    profiles: BotProfileStore,
    personalAccess: PersonalSessionAccess,
    sprint: SprintWorkspaceController,
    watchSubagents: (SessionState) -> Unit,
    holdDesktopDelivery: (SessionState) -> Unit,
    startNativeRestoring: suspend (SessionState, String, String) -> Boolean,
): ColdStartRestoreCoordinator {
    val latestAccess by rememberUpdatedState(access)
    val latestProfiles by rememberUpdatedState(profiles)
    val latestPersonalAccess by rememberUpdatedState(personalAccess)
    val latestWatchSubagents by rememberUpdatedState(watchSubagents)
    val latestHoldDesktopDelivery by rememberUpdatedState(holdDesktopDelivery)
    val latestStartNativeRestoring by rememberUpdatedState(startNativeRestoring)

    return remember(
        prefs,
        accountKey,
        state,
        scope,
        persistence,
        directoryOwner.historyLoader,
        directoryOwner.observationCoordinator,
        groups,
        sprint,
    ) {
        buildColdStartRestoreCoordinator(
            prefs = prefs,
            accountKey = accountKey,
            state = state,
            scope = scope,
            persistence = persistence,
            historyLoader = directoryOwner.historyLoader,
            observationCoordinator = directoryOwner.observationCoordinator,
            bindGroup = groups::bind,
            roomForDraft = groups::roomForDraft,
            isPhysicalSessionDenied = { profile, sessionId ->
                sprint.isPhysicalSessionDenied(profile, sessionId)
            },
            isSessionDenied = { latestAccess.isSessionDenied(it) },
            awaitingVerification = { session ->
                latestProfiles.awaitingDirectoryCheck || latestPersonalAccess.awaitingRecovery(session)
            },
            crossesForkBoundary = { latestAccess.crossesForkBoundary(it) },
            canDisplayProfile = { latestAccess.canDisplayProfile(it) },
            canChat = { latestAccess.canChat(it) },
            nextRoute = { latestAccess.nextRoute() },
            hydrateReadingPosition = { s, touch -> latestAccess.hydrateReadingPosition(s, touch) },
            touchReadingPosition = { latestAccess.touchReadingPosition(it) },
            watchSubagents = { latestWatchSubagents(it) },
            holdDesktopDelivery = { latestHoldDesktopDelivery(it) },
            startNativeRestoring = { s, text, key -> latestStartNativeRestoring(s, text, key) },
        )
    }
}

/**
 * Restores the default composer profile once directory verification succeeds, unless a saved
 * editor or group draft already owns the composer slot.
 */
internal fun restoreDefaultComposerIfVerified(
    state: ChatState,
    prefs: SharedPreferences,
    accountKey: String,
    profiles: BotProfileStore,
    hasRoomDraft: () -> Boolean,
    inviteGroup: Boolean,
    nextRoute: () -> String?,
) {
    if (!profiles.directoryVerified) return
    state.restoreDefaultComposer(
        nextRoute()?.takeIf { it in profiles.directory?.profiles.orEmpty() },
        hasSavedEditor = prefs.getString("mo_current_editor:" + accountKey, null) != null,
        groupDraft = inviteGroup || hasRoomDraft(),
    )
}

/**
 * Restores the default composer profile once directory verification succeeds, unless a saved
 * editor or group draft already owns the composer slot.
 */
internal fun restoreDefaultComposerIfVerified(
    state: ChatState,
    prefs: SharedPreferences,
    accountKey: String,
    profiles: BotProfileStore,
    groups: HostedGroups,
    inviteGroup: Boolean,
    nextRoute: () -> String?,
) = restoreDefaultComposerIfVerified(
    state = state,
    prefs = prefs,
    accountKey = accountKey,
    profiles = profiles,
    hasRoomDraft = { groups.roomForDraft(state.composer.composerSlot) != null },
    inviteGroup = inviteGroup,
    nextRoute = nextRoute,
)
