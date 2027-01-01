package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun MessageFeedRow.projectSessionId(profile: String): String? {
    if (room != null || this.profile != profile || archived || item.hasPendingApproval) return null
    if (summary.status == MessageStatus.Waiting || summary.status == MessageStatus.Working || local?.live != null) return null
    val entry = item.directoryEntry ?: return null
    if (entry.running || entry.archived || entry.storedSessionId.sessionProfile() != profile) return null
    return resolveSidebarPhysicalSessionId(item)?.takeIf { it.first == profile }?.second
}

internal fun createRootProjectSessionAccess(
    api: Api,
    state: ChatState,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    directoryPolling: DirectoryPolling,
    uiAuth: Int,
    canListSessions: (String?) -> Boolean,
): ProjectSessionAccess =
    ProjectSessionAccess(
        gateway = api.nativeGateway,
        profiles = profiles,
        sprint = sprint,
        current = { profile ->
            state.logged &&
                state.authGeneration == uiAuth &&
                profiles.directoryVerified &&
                canListSessions(profile)
        },
        sharingUnavailable = { wave2.hermesFeatures(api).sharingIssue(api.identity != null) },
        changed = { profile -> directoryPolling.changed(profile) },
    )

internal class ProjectSessionAccess(
    private val gateway: NativeGateway,
    private val profiles: BotProfileStore,
    private val sprint: SprintWorkspaceController,
    private val current: (String) -> Boolean,
    private val sharingUnavailable: () -> String? = { "尚未核实共享权限" },
    val changed: (String) -> Unit,
) {
    fun canEdit(profile: String): Boolean = current(profile) && !sprint.isDirectoryDenied(profile)

    fun sharingIssue(profile: String): String? =
        sharingUnavailable() ?: when {
            profiles.directoryDenied || sprint.isDirectoryDenied(profile) -> "没有当前 Bot 的目录权限"
            !profiles.directoryVerified -> "尚未核实当前 Bot 目录"
            !canEdit(profile) || !profiles.canStartChat(profile) -> "当前无权调整该项目的共享成员"
            else -> null
        }

    // The pinned native Dashboard grants the signed-in owner management rights. Limit the operation
    // further to confirmed local ProjectWrite grants, never a cached or denied directory.
    fun sharingGrants(): Map<String, Long> =
        profiles.directory
            ?.profiles
            .orEmpty()
            .mapNotNull { profile ->
                if (!canEdit(profile) || !profiles.canStartChat(profile)) return@mapNotNull null
                val grant = runCatching { profiles.profileGrant(profile) }.getOrNull() ?: return@mapNotNull null
                profile to grant
            }.toMap()

    suspend fun files(
        path: ProjectPath,
        grant: Long,
        authentication: Long,
    ): ProjectContent {
        val owner = path.project.profile
        val guard = {
            if (!canEdit(owner) ||
                gateway.authenticationGeneration != authentication ||
                runCatching { profiles.profileGrant(owner) }.getOrNull() != grant
            ) {
                throw ApiException("项目所属 Bot 或登录已变化", 403)
            }
        }
        guard()
        val roster = mobileProjects(owner, gateway.callProfile(owner, "projects.list"))
        currentCoroutineContext().ensureActive()
        guard()
        val current = roster.singleOrNull { it.id == path.project.id }?.record
        if (current == null || !current.sameIdentity(path.project) || current.archived || path.folder !in current.folders) {
            throw ApiException("项目目录已变化，请返回重新选择", 409)
        }
        return sprint.sessionControl.readProjectPath(path, guard)
    }

    suspend fun submit(
        draft: ProjectEditorTarget,
        attempt: ProjectAttempt,
    ): ProjectOutcome {
        val owner = draft.owner
        val sharing = attempt.change.sharing
        val guard: () -> Unit = {
            if (attempt.change.profile != owner ||
                sharing != null &&
                (sharingIssue(owner) != null || !sharing.permits(sharingGrants())) ||
                !canEdit(owner) ||
                gateway.authenticationGeneration != draft.authentication ||
                runCatching { profiles.profileGrant(owner) }.getOrNull() != draft.grant
            ) {
                throw ApiException("项目所属 Bot 或登录已变化", 403)
            }
        }
        guard()
        if (sharing != null && !attempt.dispatched) {
            profiles.freshDirectory()
            guard()
        }
        return attempt.applyOnce(
            read = { gateway.callProfile(owner, "projects.list") },
            readFrom = { profile -> gateway.callProfile(profile, "projects.list") },
            checkAccess = guard,
            write = { gateway.writeProject(attempt.change, draft.authentication, guard) },
        )
    }

    suspend fun review(
        project: MobileProject,
        sessionId: String,
        row: () -> MessageFeedRow?,
    ): ProjectSessionReview {
        val owner = project.profile
        val grant = profiles.profileGrant(owner)
        val liveKey = row()?.local?.key
        val stamp = liveKey?.let(sprint::captureSessionEpoch)
        val check = {
            val source = row()
            val allowed = runCatching { profiles.profileGrant(owner) == grant }.getOrDefault(false)
            if (!canEdit(owner) ||
                project.kind != ProjectKind.Saved ||
                project.archived ||
                !allowed ||
                source == null ||
                source.projectSessionId(owner) != sessionId ||
                !source.item.allowsSessionAccess(owner, sprint::isPhysicalSessionDenied) ||
                (liveKey != null && (source.local?.key != liveKey || !sprint.isSessionEpochCurrent(liveKey, requireNotNull(stamp))))
            ) {
                throw ApiException("会话或 Bot 的状态已变化，请返回重新选择", 403)
            }
        }
        check()
        val snapshot = sprint.sessionControl.fetchMutationSnapshot(owner, sessionId, beforeSend = check)
        check()
        if (!snapshot.exists || snapshot.membership == null) throw ApiException("服务器未提供当前归类")
        return ProjectSessionReview(gateway, sprint.sessionControl, snapshot, project, check)
    }
}

internal class ProjectSessionReview(
    private val gateway: NativeGateway,
    private val client: SessionControlClient,
    private val snapshot: SessionMutationSnapshot,
    private val selected: MobileProject,
    private val check: () -> Unit,
) {
    val membership = requireNotNull(snapshot.membership)

    suspend fun apply(choice: ProjectMembership): SessionMutationOutcome<ProjectMembership> {
        val owner = selected.profile
        check()
        val latest = mobileProjects(owner, gateway.callProfile(owner, "projects.list"))
        currentCoroutineContext().ensureActive()
        check()
        if (selected.kind != ProjectKind.Saved ||
            selected.archived ||
            selected !in latest ||
            choice is ProjectMembership.Assigned &&
            choice.projectId != selected.id
        ) {
            return SessionMutationOutcome.Rejected("项目资料已变化，请返回重新选择")
        }
        val result = client.changeProjectMembership(snapshot, choice, check)
        currentCoroutineContext().ensureActive()
        check()
        return result
    }
}
