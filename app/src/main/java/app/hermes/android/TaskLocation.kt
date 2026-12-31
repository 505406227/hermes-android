package app.hermes.android

/**
 * An action never inherits the foreground identity or composer. The account key is already the
 * application storage namespace. Reopening a peer creates a new Api, so the peer's credential
 * revision and verified account have to survive that handover even for the same server URL.
 */
internal data class TaskOwner(
    val server: String,
    val account: String,
    val login: Int,
    val authentication: Long,
    val profile: String,
    val grant: Long,
    val profileEpoch: Pair<Long, Long>,
    val peerRevision: Int? = null,
) {
    fun matches(
        api: Api,
        revision: Int? = null,
    ): Boolean =
        server.trimEnd('/') == api.origin.toString().trimEnd('/') &&
            account.isNotBlank() &&
            account == api.taskAccountKey() &&
            if (peerRevision == null) {
                authentication == api.nativeGateway.authenticationGeneration
            } else {
                revision == peerRevision
            }
}

internal fun Api.taskAccountKey(): String? = identity?.let { AccountStorageScope.forAccount(origin, it).key }

/** Used in-memory only. Both object identity and all transport coordinates must still agree. */
internal data class TaskLocation(
    val owner: TaskOwner,
    val sessionKey: String,
    val sessionId: String?,
    val historySessionId: String?,
    val accessRevision: Long,
    val sessionEpoch: Long,
    val startedAt: Long?,
    val admission: String?,
    val generation: Long?,
    val replayEpoch: String?,
    val submission: String,
    private val session: SessionState,
    private val turn: LiveTurn?,
    private val stream: NativeTurnStream?,
    private val connection: NativeGatewayConnection?,
    private val subscription: NativeGatewaySubscription?,
) {
    fun identifies(current: SessionState?): Boolean =
        current === session &&
            current.key == sessionKey &&
            current.sessionId == sessionId &&
            current.historySessionId == historySessionId &&
            current.botProfile == owner.profile &&
            current.accessRevision == accessRevision &&
            !current.stale &&
            !current.previewUnavailable

    fun sameTurn(current: SessionState?): Boolean =
        identifies(current) &&
            current?.live === turn &&
            turn?.startedAt == startedAt &&
            turn?.native === stream &&
            stream?.admissionId == admission &&
            stream?.connection === connection &&
            connection?.subscription == subscription &&
            stream?.epoch == replayEpoch &&
            stream?.generation == generation &&
            session.lastCreateKey == submission

    fun retains(
        current: SessionState?,
        api: Api,
        auth: Int,
        profiles: BotProfileStore,
        sprint: SprintWorkspaceController,
    ): Boolean =
        identifies(current) &&
            owner.peerRevision == null &&
            owner.matches(api) &&
            auth == owner.login &&
            profiles.canReceiveChat(owner.profile, owner.grant) &&
            sprint.captureProfileEpoch(owner.profile) == owner.profileEpoch &&
            sprint.isSessionEpochCurrent(sessionKey, sessionEpoch) &&
            !sprint.isDirectoryDenied(owner.profile) &&
            listOfNotNull(sessionId, historySessionId, session.storedSessionId, session.confirmedRealSid)
                .none { sprint.isPhysicalSessionDenied(owner.profile, it) }

    companion object {
        fun capture(
            owner: TaskOwner,
            session: SessionState,
            sessionEpoch: Long,
        ): TaskLocation {
            val turn = session.live
            val stream = turn?.native
            return TaskLocation(
                owner,
                session.key,
                session.sessionId,
                session.historySessionId,
                session.accessRevision,
                sessionEpoch,
                turn?.startedAt,
                stream?.admissionId,
                stream?.generation,
                stream?.epoch,
                session.lastCreateKey,
                session,
                turn,
                stream,
                stream?.connection,
                stream?.connection?.subscription,
            )
        }
    }
}

internal fun taskOwner(
    api: Api,
    auth: Int,
    profile: String,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
): TaskOwner? {
    val account = api.taskAccountKey() ?: return null
    val grant = profiles.avatarGrant(profile) ?: return null
    return TaskOwner(
        api.origin.toString().trimEnd('/'),
        account,
        auth,
        api.nativeGateway.authenticationGeneration,
        profile,
        grant,
        sprint.captureProfileEpoch(profile),
    )
}

/** An acceptance acknowledges one operation. Only independent terminal evidence means completion. */
internal sealed interface TaskReceipt {
    val message: String

    data class Acknowledged(
        override val message: String,
    ) : TaskReceipt

    data class Completed(
        override val message: String,
    ) : TaskReceipt

    data class Unconfirmed(
        override val message: String,
    ) : TaskReceipt

    data class Refused(
        override val message: String,
    ) : TaskReceipt
}

internal fun taskKey(vararg values: String?): String =
    values.joinToString("") { value -> if (value == null) "-:" else "${value.length}:$value" }

internal fun taskProfileKey(
    server: String,
    profile: String,
): String = taskKey(server, profile)

/**
 * Scope-bound resolver for temporary views. Never changes navigation, the active recipient, the
 * composer or read state. Keep the returned location, not a key to look up in a new account.
 */
internal class TaskAccess(
    private val api: Api,
    private val state: ChatState,
    private val profiles: BotProfileStore,
    private val sprint: SprintWorkspaceController,
    private val personalAccess: PersonalSessionAccess? = null,
) {
    private val login = state.authGeneration
    private val authentication = api.nativeGateway.authenticationGeneration
    private val account = api.taskAccountKey()
    val active: Boolean
        get() =
            state.logged &&
                account != null &&
                state.authGeneration == login &&
                api.nativeGateway.authenticationGeneration == authentication &&
                api.taskAccountKey() == account

    fun owner(profile: String): TaskOwner? {
        if (!active || profile.isBlank() || sprint.isDirectoryDenied(profile)) return null
        return taskOwner(api, login, profile, profiles, sprint)?.takeIf { profiles.canReceiveChat(profile, it.grant) }
    }

    /** Temporary privacy hold for views and actions. It is not a server-side revocation. */
    fun sessionHidden(
        profile: String?,
        id: String?,
    ): Boolean =
        profiles.awaitingDirectoryCheck ||
            personalAccess?.awaitingRecovery(profile, id) == true ||
            sprint.isPhysicalSessionDenied(profile, id)

    fun attachmentHidden(
        profile: String?,
        attached: NativeAttachment,
    ): Boolean =
        sessionHidden(profile, attached.sessionId) ||
            sessionHidden(profile, attached.storedSessionId) ||
            sessionHidden(profile, attached.resumeSessionId)

    fun retains(
        owner: TaskOwner,
        id: String? = null,
    ): Boolean =
        owner.peerRevision == null &&
            this.owner(owner.profile) == owner &&
            (id == null || id.isNotBlank() && !sessionHidden(owner.profile, id))

    /** A name reappearing after revocation never revives a picker, link or selection. */
    fun captureDirectoryPermission(
        owner: TaskOwner,
        ids: Set<String>,
    ): DeliveryPermission {
        val generations = sprint.captureSessionRecheck(owner.profile, ids)
        return {
            generations() &&
                retains(owner) &&
                ids.all { key ->
                    (key.sessionProfile()?.let { it == owner.profile } != false) &&
                        key.rawSessionId().let { it.isNotBlank() && it.sessionProfile() == null && retains(owner, it) }
                }
        }
    }

    private fun crossesForkBoundary(session: SessionState): Boolean =
        session.crossesForkBoundary(state) { sprint.archivedEntries.values.flatten() }

    fun session(key: String): SessionState? = state.sessions[key] ?: state.composer.takeIf { it.key == key }

    fun locate(session: SessionState?): TaskLocation? {
        if (session == null || session !== this.session(session.key)) return null
        val owner = owner(session.botProfile ?: return null) ?: return null
        return TaskLocation
            .capture(owner, session, sprint.captureSessionEpoch(session.key))
            .takeIf { resolve(it) === session }
    }

    fun paletteHistories(): List<PaletteHistory> {
        if (!active) return emptyList()
        return (state.sessions.values.toList() + state.composer).distinctBy { it.key }.mapNotNull { session ->
            if (session.hostedRoomKey != null || session.placeholderSid || session.previewUnavailable || session.stale) {
                return@mapNotNull null
            }
            val location = locate(session) ?: return@mapNotNull null
            PaletteHistory(location, session.historyEpoch, session.displayTitle, session.displayHistory)
        }
    }

    fun locate(
        profile: String,
        id: String,
    ): TaskLocation? {
        if (id.isBlank()) return null
        return locate(
            state.sessions.values.singleOrNull {
                it.botProfile == profile &&
                    !it.placeholderSid &&
                    (it.sessionId == id || it.historySessionId == id || it.confirmedRealSid == id) &&
                    !crossesForkBoundary(it)
            },
        )
    }

    fun resolve(
        target: TaskLocation?,
        sameTurn: Boolean = false,
    ): SessionState? {
        if (!active || target == null) return null
        val current = session(target.sessionKey) ?: return null
        if (personalAccess?.awaitingRecovery(current) == true || crossesForkBoundary(current)) return null
        if (!target.retains(current, api, login, profiles, sprint) || sameTurn && !target.sameTurn(current)) return null
        return current
    }

    val routeEpoch: Long get() = api.services.routeEpoch

    fun canReachTarget(
        target: TaskLocation,
        method: String = "prompt.submit",
    ): Boolean = api.services.canAttemptTask(target.owner.profile, target.sessionId, method)

    /** A stop review must not open a different conversation just to discover its objective. */
    suspend fun inspectGoal(
        target: TaskLocation,
        current: () -> Boolean,
    ): SessionGoalSnapshot? {
        val sid = target.sessionId?.takeIf(String::isNotBlank) ?: return null
        val profile = target.owner.profile

        fun verify() {
            if (!current() || actionable(target) == null || !canReachTarget(target, "session.control.read")) {
                throw NativeTurnUnconfirmed()
            }
        }
        verify()
        if (target.replayEpoch.isNullOrBlank() && !canReachTarget(target, "session.events.since")) {
            throw NativeTurnUnconfirmed()
        }
        return sprint.readStoredGoal(profile, sid, target.replayEpoch, manual = false) {
            current() && actionable(target) != null && canReachTarget(target, "session.control.read")
        }
    }

    fun maySubmit(target: TaskLocation): Boolean {
        val session = actionable(target) ?: return false
        if (!profiles.canStartChat(target.owner.profile) || session.placeholderSid) return false
        val index =
            SessionIdentityIndex.from(
                state.directory,
                archived = sprint.archivedEntries.values.flatten(),
                forkLinks = state.knownForkLinks,
            )
        return !index.crossesForkBoundary(session) &&
            !index.isArchived(session) &&
            index.findDirectoryEntry(session)?.archived != true
    }

    fun actionable(target: TaskLocation?): SessionState? = resolve(target, sameTurn = true)?.takeUnless { it.directoryViewOnly }
}

internal fun ServiceState.blocksTaskAction(): Boolean =
    when (issue) {
        ServiceIssue.OFFLINE, ServiceIssue.APP_RESTRICTED, ServiceIssue.CAPTIVE_PORTAL, ServiceIssue.AUTHENTICATION,
        ServiceIssue.PERMISSION, ServiceIssue.TLS, ServiceIssue.GATEWAY_STOPPED, ServiceIssue.UNSUPPORTED, ServiceIssue.DNS,
        ServiceIssue.CONNECTION, ServiceIssue.TIMEOUT, ServiceIssue.INTERRUPTED,
        -> true
        ServiceIssue.RATE_LIMITED, ServiceIssue.SERVER -> retryAtMs != null
        else -> false
    }

internal fun ServiceAvailability.canAttemptTask(
    profile: String,
    id: String?,
    method: String,
): Boolean {
    val operation = rpc(method, profile, id)
    if (method in
        setOf("subagent.list", "subagent.tail", "process.list", "session.events.since", "session.control.read", "session.active_list")
    ) {
        return gatewayReads(profile).all { mayRead(it) } && mayRead(operation)
    }
    return !state(socket(profile)).blocksTaskAction() && !state(operation).blocksTaskAction()
}
