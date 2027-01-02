package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal interface ParallelPlanSubmitPorts {
    fun isLogged(): Boolean

    fun authGeneration(): Int

    fun canChat(profile: String?): Boolean

    fun isSessionHidden(
        profile: String?,
        id: String,
    ): Boolean

    suspend fun hasParallelReceipt(
        profile: String?,
        id: String,
        key: String,
    ): Boolean

    fun identityIndex(): SessionIdentityIndex

    fun resolveWritePolicy(
        session: SessionState,
        index: SessionIdentityIndex,
    ): SessionWritePolicy

    fun quarantineForkSession(session: SessionState)

    fun sessions(): Map<String, SessionState>

    fun canCreateLocal(profile: String?): Boolean

    fun trackSession(
        id: String,
        profile: String?,
        fromNativeCreate: Boolean,
    ): SessionState

    fun discardUnusedFreshSession(
        session: SessionState,
        originalSessionId: String,
        originalProfile: String?,
        expectedStoredId: String? = null,
    ): Boolean

    suspend fun startNative(
        target: SessionState,
        text: String,
        key: String,
    ): Boolean
}

internal class ParallelPlanSubmitter(
    private val ports: ParallelPlanSubmitPorts,
) {
    suspend fun submit(
        profile: String?,
        pageAuth: Int,
        id: String,
        text: String,
        key: String,
    ): Boolean {
        if (!ports.isLogged() ||
            ports.authGeneration() != pageAuth ||
            id.isBlank() ||
            id.sessionProfile() != null ||
            !ports.canChat(profile) ||
            ports.isSessionHidden(profile, id)
        ) {
            return false
        }
        val hasParallelReceipt = ports.hasParallelReceipt(profile, id, key)
        if (!ports.isLogged() ||
            ports.authGeneration() != pageAuth ||
            !ports.canChat(profile) ||
            ports.isSessionHidden(profile, id)
        ) {
            return false
        }
        val index = ports.identityIndex()
        val qualified = profileSessionKey(profile, id)
        val canonical = index.canonicalKey(profile, id) ?: return false
        val allMatches = index.entriesMatching(qualified)
        if (allMatches.size > 1) return false
        val isCanonical = !canonical.startsWith("raw:")
        val existingMatches =
            ports.sessions().values.filter {
                !it.placeholderSid &&
                    it.hostedRoomKey == null &&
                    it.botProfile == profile &&
                    (
                        it.sessionId == id ||
                            (
                                !index.crossesForkBoundary(it) &&
                                    (
                                        it.storedSessionId == id ||
                                            (isCanonical && index.canonicalKey(it) == canonical)
                                    )
                            )
                    )
            }
        if (existingMatches.size > 1) return false
        val existing = existingMatches.singleOrNull()
        val dirEntry =
            allMatches.singleOrNull()
                ?: existing?.let(index::findDirectoryEntry)
                ?: index.findDirectoryEntry(profile, id)
        if (dirEntry?.archived == true || index.isArchivedKey(qualified)) {
            existing?.let { it.writePolicy = ports.resolveWritePolicy(it, index) }
            return false
        }
        var createdFresh = false
        var boundLinearStored: String? = null
        val target =
            if (existing != null) {
                if (index.crossesForkBoundary(existing)) {
                    ports.quarantineForkSession(existing)
                    return false
                }
                if (index.isArchived(existing)) {
                    existing.writePolicy = ports.resolveWritePolicy(existing, index)
                    return false
                }
                dirEntry?.let { existing.applyMergedDirectorySource(it) }
                existing.writePolicy = ports.resolveWritePolicy(existing, index)
                if (!existing.writePolicy.canWrite) return false
                existing
            } else {
                val canCreateLocal =
                    allMatches.isEmpty() &&
                        canonical.startsWith("raw:") &&
                        ports.canCreateLocal(profile) &&
                        hasParallelReceipt
                val knownDirect = dirEntry != null && isVerifiedDirectSource(dirEntry.source)
                if (!canCreateLocal && !knownDirect) return false
                val priorKeys = ports.sessions().keys.toSet()
                val created =
                    ports.trackSession(
                        id = id,
                        profile = profile,
                        fromNativeCreate = canCreateLocal,
                    )
                createdFresh = created.key !in priorKeys
                dirEntry?.let { created.applyMergedDirectorySource(it) }
                created.writePolicy = ports.resolveWritePolicy(created, index)
                if (index.crossesForkBoundary(created) ||
                    index.isArchived(created) ||
                    !created.writePolicy.canWrite
                ) {
                    if (createdFresh) {
                        ports.discardUnusedFreshSession(created, id, profile)
                    }
                    return false
                }
                val resolvedStored =
                    dirEntry
                        ?.storedSessionId
                        ?.rawSessionId()
                        ?.takeIf { it.isNotBlank() && it != id }
                if (resolvedStored != null &&
                    ports.sessions().values.any {
                        it !== created &&
                            !it.placeholderSid &&
                            it.hostedRoomKey == null &&
                            it.botProfile == profile &&
                            (
                                it.sessionId == resolvedStored ||
                                    it.storedSessionId == resolvedStored ||
                                    it.confirmedRealSid == resolvedStored
                            )
                    }
                ) {
                    if (createdFresh) {
                        ports.discardUnusedFreshSession(created, id, profile)
                    }
                    return false
                }
                if (resolvedStored != null && created.storedSessionId == null) {
                    created.storedSessionId = resolvedStored
                    created.writePolicy = ports.resolveWritePolicy(created, index)
                    if (index.crossesForkBoundary(created) ||
                        index.isArchived(created) ||
                        !created.writePolicy.canWrite
                    ) {
                        if (createdFresh) {
                            ports.discardUnusedFreshSession(
                                created,
                                id,
                                profile,
                                expectedStoredId = resolvedStored,
                            )
                        }
                        return false
                    }
                    boundLinearStored = resolvedStored
                }
                created
            }
        return if (target.live?.createKey == key ||
            (target.nativePending != null && target.lastCreateKey == key)
        ) {
            true
        } else {
            val started = ports.startNative(target, text, key)
            if (!started && createdFresh) {
                ports.discardUnusedFreshSession(
                    target,
                    id,
                    profile,
                    expectedStoredId = boundLinearStored,
                )
            }
            started
        }
    }
}

internal fun createParallelPlanSubmitter(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directoryOwner: SessionDirectoryObservationOwner,
    startNative: suspend (SessionState, String, String) -> Boolean,
): ParallelPlanSubmitter {
    val state = identity.state
    val profiles = workspace.profiles
    val taskAccess = workspace.taskAccess
    val directoryRouter = directoryOwner.directoryRouter
    val persistence = workspace.persistence
    val checkCanChat = workspace.access::canChat
    val launchNative = startNative
    return ParallelPlanSubmitter(
        object : ParallelPlanSubmitPorts {
            override fun isLogged(): Boolean = state.logged

            override fun authGeneration(): Int = state.authGeneration

            override fun canChat(profile: String?): Boolean = checkCanChat(profile)

            override fun isSessionHidden(
                profile: String?,
                id: String,
            ): Boolean = taskAccess.sessionHidden(profile, id)

            override suspend fun hasParallelReceipt(
                profile: String?,
                id: String,
                key: String,
            ): Boolean =
                withContext(Dispatchers.IO) {
                    ParallelStore(identity.branchPrefs(profile)).list().any { plan ->
                        plan.lanes.any { it.child == id && it.submissionId == key }
                    }
                }

            override fun identityIndex(): SessionIdentityIndex = directoryRouter.identityIndex()

            override fun resolveWritePolicy(
                session: SessionState,
                index: SessionIdentityIndex,
            ): SessionWritePolicy = directoryRouter.resolveWritePolicy(session, index)

            override fun quarantineForkSession(session: SessionState) = persistence.quarantineForkSession(session)

            override fun sessions(): Map<String, SessionState> = state.sessions

            override fun canCreateLocal(profile: String?): Boolean =
                profiles.directoryVerified &&
                    state.directory.hasResult &&
                    profile !in state.directory.failedProfiles

            override fun trackSession(
                id: String,
                profile: String?,
                fromNativeCreate: Boolean,
            ): SessionState =
                state.trackSession(
                    id,
                    profile,
                    fromNativeCreate = fromNativeCreate,
                    exactSlotOnly = true,
                )

            override fun discardUnusedFreshSession(
                session: SessionState,
                originalSessionId: String,
                originalProfile: String?,
                expectedStoredId: String?,
            ): Boolean =
                state.discardUnusedFreshSession(
                    session,
                    originalSessionId,
                    originalProfile,
                    expectedStoredId = expectedStoredId,
                )

            override suspend fun startNative(
                target: SessionState,
                text: String,
                key: String,
            ): Boolean = launchNative(target, text, key)
        },
    )
}
