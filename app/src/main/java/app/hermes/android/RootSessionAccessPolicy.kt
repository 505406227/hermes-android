package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared Root session access, fork isolation, reading-position, and input-history policy.
 * Directory owners ([SprintWorkspaceController], [PersonalSessionAccess], [TaskAccess]) are
 * attached via [bindDirectoryOwners] after they are created so earlier callers fail closed
 * with empty archived entries, `canListSessions == false`, and `isSessionDenied == true`.
 */
@Stable
internal class RootSessionAccessPolicy(
    private val state: ChatState,
    private val profiles: BotProfileStore,
    private val botPreferences: BotProfilePreferences,
    private val groups: HostedGroups,
    private val readingPositions: ChatReadingPositionStore,
    private val inputHistories: ComposerHistoryBook,
) {
    private data class DirectoryOwners(
        val sprint: SprintWorkspaceController,
        val personalAccess: PersonalSessionAccess,
        val taskAccess: TaskAccess,
    )

    private val ownersRef = AtomicReference<DirectoryOwners?>(null)

    fun bindDirectoryOwners(
        sprint: SprintWorkspaceController,
        personalAccess: PersonalSessionAccess,
        taskAccess: TaskAccess,
    ) {
        ownersRef.set(DirectoryOwners(sprint, personalAccess, taskAccess))
    }

    val routes: List<String>
        get() = profiles.directory?.profiles.orEmpty()

    val verifiedRoutes: List<String>
        get() = if (profiles.directoryVerified) routes else emptyList()

    fun canDisplayProfile(name: String?): Boolean =
        canDisplayBotProfile(name, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)

    fun currentArchivedEntries(): Collection<DirectorySession> =
        ownersRef
            .get()
            ?.sprint
            ?.archivedEntries
            ?.values
            ?.flatten()
            .orEmpty()

    fun currentForkChildKeys(links: Collection<SessionForkLink> = state.knownForkLinks): Set<String> =
        sessionForkChildKeys(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    fun currentForkParentMap(links: Collection<SessionForkLink> = state.knownForkLinks): Map<String, Set<String>> =
        sessionForkParentMap(
            state.directory.sessions().asSequence() + currentArchivedEntries().asSequence(),
            links,
        )

    fun crossesForkBoundary(session: SessionState): Boolean = session.crossesForkBoundary(state, ::currentArchivedEntries)

    fun sessionAliases(
        profile: String,
        id: String?,
    ): Set<String> = sessionAliasesFrom(state.directory, currentArchivedEntries(), state.knownForkLinks, profile, id)

    fun canListSessions(name: String?): Boolean {
        val owners = ownersRef.get() ?: return false
        return canDisplayProfile(name) && !owners.sprint.isDirectoryDenied(name)
    }

    fun nextRoute(): String? = botPreferences.activeProfile ?: profiles.directory?.defaultProfile

    fun canChat(profile: String?): Boolean = profiles.canStartChat(profile)

    fun roomSlot(session: SessionState): String? = session.hostedRoomKey ?: if (session === state.composer) session.composerSlot else null

    fun isSessionDenied(session: SessionState): Boolean {
        val owners = ownersRef.get() ?: return true
        return isRootSessionDenied(
            session = session,
            awaitingDirectoryCheck = profiles.awaitingDirectoryCheck,
            awaitingRecovery = owners.personalAccess::awaitingRecovery,
            isPhysicalHidden = owners.taskAccess::sessionHidden,
        )
    }

    fun canEditTarget(session: SessionState): Boolean {
        if (session.directoryViewOnly ||
            session.forkQuarantined ||
            isSessionDenied(session) ||
            !canDisplayProfile(session.botProfile) ||
            crossesForkBoundary(session)
        ) {
            return false
        }
        val room = roomSlot(session)?.let(groups::roomForDraft) ?: return session.hostedRoomKey == null
        return room.members.isNotEmpty() && canDisplayProfile(room.profile) && groups.canReadRoom(room)
    }

    fun inputHistoryGrant(target: SessionState): Long? =
        inputHistories.grantForTarget(
            target = target,
            state = state,
            profiles = profiles,
            botPreferences = botPreferences,
            hasRoomForDraft = { slot -> groups.roomForDraft(slot) != null },
            canEditTarget = ::canEditTarget,
            roomSlot = ::roomSlot,
        )

    fun inputHistoryFor(target: SessionState): ComposerHistory? =
        inputHistories.historyForTarget(
            target = target,
            state = state,
            profiles = profiles,
            botPreferences = botPreferences,
            hasRoomForDraft = { slot -> groups.roomForDraft(slot) != null },
            canEditTarget = ::canEditTarget,
            roomSlot = ::roomSlot,
        )

    fun hydrateReadingPosition(
        session: SessionState,
        touch: Boolean = true,
    ) {
        readingPositions.hydrateSession(
            session = session,
            logged = state.logged,
            canDisplayProfile = ::canDisplayProfile,
            crossesForkBoundary = ::crossesForkBoundary,
            touch = touch,
        )
    }

    fun touchReadingPosition(session: SessionState) {
        readingPositions.touchSession(
            session = session,
            logged = state.logged,
            canDisplayProfile = ::canDisplayProfile,
            crossesForkBoundary = ::crossesForkBoundary,
        )
    }

    fun saveReadingPositionNow(session: SessionState) {
        readingPositions.saveSessionNow(
            session = session,
            logged = state.logged,
            canDisplayProfile = ::canDisplayProfile,
            crossesForkBoundary = ::crossesForkBoundary,
        )
    }
}

@Composable
internal fun rememberRootSessionAccessPolicy(
    state: ChatState,
    profiles: BotProfileStore,
    botPreferences: BotProfilePreferences,
    groups: HostedGroups,
    readingPositions: ChatReadingPositionStore,
    inputHistories: ComposerHistoryBook,
): RootSessionAccessPolicy =
    remember(state, profiles, botPreferences, groups, readingPositions, inputHistories) {
        RootSessionAccessPolicy(
            state = state,
            profiles = profiles,
            botPreferences = botPreferences,
            groups = groups,
            readingPositions = readingPositions,
            inputHistories = inputHistories,
        )
    }
