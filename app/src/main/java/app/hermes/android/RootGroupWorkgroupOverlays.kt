package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

@Composable
internal fun CollaborationOverlaysHost(
    groupState: GroupAndWorkgroupState,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    turnCommands: RootTurnCommands,
    session: SessionState,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
) {
    val api = identity.api
    val appState = identity.state
    val profiles = workspace.profiles
    val workspaces = workspace.workspaces
    val taskAccess = workspace.taskAccess
    val chatContracts = workspace.chatContracts
    val latestIdentity by rememberUpdatedState(identity)
    val latestWorkspace by rememberUpdatedState(workspace)
    val latestTurnCommands by rememberUpdatedState(turnCommands)
    val latestSessionOpener by rememberUpdatedState(sessionOpener)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)

    fun canUseCollaboration(target: TaskLocation): Boolean =
        canUseCollaborationTarget(
            minimal = latestIdentity.botPreferences.activeMode == UsageMode.Minimal,
            isCurrentSession = appState.current === session,
            matchesTaskAccess = taskAccess.resolve(target) === session,
            canEdit = latestWorkspace.access.canEditTarget(session),
            stale = session.stale,
            hostedRoomKey = session.hostedRoomKey,
            hasBoundRoom = latestWorkspace.access.roomSlot(session)?.let(groups::roomForDraft) != null,
        )

    fun appendCollaboration(
        target: TaskLocation,
        text: String,
    ): Boolean =
        canAppendCollaborationText(
            allowed = canUseCollaboration(target),
            replacementWriting = session.replacement.writing,
            workflowWriting = session.workflow.writing,
            hasSideImageDispatch = session.sideImageDispatch != null,
            keptSteeringDraft = session.queue.steering?.keptDraft == true,
        ) &&
            session.appendToDraft(text)

    groupState.delegateDraft?.let { target ->
        DelegationDraft(
            owner = target.owner,
            allowed = { canUseCollaboration(target) },
            onAppend = { appendCollaboration(target, it) },
            onDismiss = groupState::dismissDelegateDraft,
        )
    }

    groupState.independentReview?.let { target ->
        val source = reviewSourceKey(target)
        if (source != null) {
            IndependentReviewDialog(
                sourceKey = source,
                initialMaterial = session.input.takeIf { canUseCollaboration(target) }.orEmpty(),
                profiles = profiles,
                store = workgroupStore,
                api = api,
                caches = workspaces,
                access = taskAccess,
                sourceAllowed = { canUseCollaboration(target) },
                sourceRetained = {
                    taskAccess.resolve(target) === session &&
                        workgroupStore.canReviewSource(source)
                },
                supportsFiles = { chatContracts[it] != NativeChatContract.PlainDesktop },
                onSubmit = { delivery, question, files ->
                    val lane = delivery.lane
                    val reviewer = appState.reserveReview(lane)
                    var started = false
                    try {
                        if (reviewer.fitsComposerAttachments(files)) {
                            started =
                                latestTurnCommands.startNative(
                                    s = reviewer,
                                    text = question,
                                    key = lane.submission,
                                    attachments = files,
                                    consumeDraft = false,
                                    reviewDelivery = delivery,
                                    onAdmissionOutcome = { result ->
                                        try {
                                            delivery.acknowledge(result)
                                        } catch (_: Exception) {
                                            // The persisted pending marker remains authoritative on a failed commit.
                                        }
                                    },
                                )
                        }
                        started
                    } finally {
                        if (!started) {
                            appState.releaseUnusedReview(reviewer)
                            if (reviewer.nativePending == null && reviewer.live == null) {
                                delivery.notStarted()
                            }
                        }
                    }
                },
                onReturn = { appendCollaboration(target, it) },
                onUnauthorized = {
                    if (taskAccess.active) latestWorkspace.lifecycle.handle401(target.owner.login)
                },
                onDismiss = groupState::dismissIndependentReview,
                onOpenReviewer = { lane ->
                    val id = lane.session
                    val pending =
                        appState.sessions.values.singleOrNull {
                            it.botProfile == lane.profile &&
                                it.lastCreateKey == lane.submission &&
                                !latestWorkspace.access.isSessionDenied(it)
                        }
                    val opened =
                        when {
                            !canUseCollaboration(target) -> false
                            id != null -> latestSessionOpener.openSession(id = id, profile = lane.profile)
                            pending != null && taskAccess.locate(pending) != null -> {
                                appState.currentKey = pending.key
                                latestRevealDestinationChat()
                                true
                            }
                            else -> false
                        }
                    if (opened) groupState.dismissIndependentReview()
                    opened
                },
            )
        }
    }
}

@Composable
internal fun WorkgroupInviteHost(
    groupState: GroupAndWorkgroupState,
    meetingController: WorkgroupMeetingController,
    state: ChatState,
    profiles: BotProfileStore,
    access: RootSessionAccessPolicy,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    attachmentStore: ComposerAttachmentStore,
    session: SessionState,
) {
    val palette = LocalPalette.current
    val preferredMember = session.botProfile ?: profiles.directory?.defaultProfile
    val inviteSession = groupState.activeInvite
    if (state.logged && groupState.inviteGroup && inviteSession != null) {
        key(inviteSession) {
            val origin = inviteSession.origin
            val inviteAuth = remember(inviteSession) { state.authGeneration }
            val materialActions =
                rememberWorkgroupMaterialActions(origin, workgroupStore, attachmentStore)
            HostedGroupInvite(
                p = palette,
                groups = groups,
                profile = origin.host,
                draftKey = inviteSession.inviteKey,
                profiles = profiles,
                preferredMember = preferredMember,
                workgroup = groupState.meetingPlan,
                onWorkgroupChange = { plan ->
                    meetingController.updateMeeting(inviteSession, plan)
                },
                onWorkgroupDone = { room, plan ->
                    if (!groupState.meeting.isCurrent(inviteSession)) return@HostedGroupInvite
                    check(!materialActions.busy) { MATERIALS_STILL_LOADING_ERROR }
                    meetingController.prepareMeeting(inviteSession, room, plan)
                },
                materials = {
                    groupState.meetingPlan?.let { plan ->
                        WorkgroupMaterials(
                            origin,
                            groups,
                            attachmentStore,
                            plan,
                            { next -> meetingController.updateMeeting(inviteSession, next) },
                            materialActions,
                            workgroupStore,
                        )
                    }
                },
                canCommitDraft = { nextRoom ->
                    canCommitInviteDraftBinding(
                        meeting = groupState.meeting,
                        inviteSession = inviteSession,
                        logged = state.logged,
                        capturedAuth = inviteAuth,
                        currentAuth = state.authGeneration,
                        currentRoomSlot = access.roomSlot(state.current),
                        nextRoom = nextRoom,
                        canDisplayProfile = access::canDisplayProfile,
                    )
                },
                onDismiss = { groupState.dismissInvite(inviteSession) },
            )
        }
    }
}

@Composable
internal fun GroupRoomSheetSyncEffect(
    groupState: GroupAndWorkgroupState,
    appState: ChatState,
    currentRoom: HostedGroupRoom?,
    groups: HostedGroups,
    canDisplayProfile: (String?) -> Boolean,
) {
    val activeSessionRoomKey = appState.current.hostedRoomKey
    val currentRoomKey = currentRoom?.key
    val canReadCurrentManageRoom =
        appState.logged &&
            currentRoom != null &&
            currentRoom.created &&
            currentRoom.members.isNotEmpty() &&
            canDisplayProfile(currentRoom.profile) &&
            groups.canReadRoom(currentRoom)
    val latestCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    LaunchedEffect(
        currentRoomKey,
        activeSessionRoomKey,
        groupState.sheets.pendingManageRequest,
        appState.authGeneration,
        canReadCurrentManageRoom,
    ) {
        groupState.syncRoomState(
            currentRoomKey = currentRoomKey,
            activeSessionRoomKey = activeSessionRoomKey,
            authGeneration = appState.authGeneration,
            canDisplayProfile = { latestCanDisplayProfile(it) },
            canReadCurrentRoom = canReadCurrentManageRoom,
        )
    }
}

@Composable
internal fun CurrentGroupRoomSheetsHost(
    groupState: GroupAndWorkgroupState,
    state: ChatState,
    profiles: BotProfileStore,
    access: RootSessionAccessPolicy,
    lifecycle: RootWorkspaceLifecycleOwner,
    groups: HostedGroups,
    groupPeers: GroupPeerCoordinator,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    memberApprovalState: GroupMemberApprovalState,
    openMemberApproval: (HostedGroupMember) -> Unit,
    onNewChat: () -> Unit,
) {
    val palette = LocalPalette.current
    val appState = state
    val canDisplayProfile: (String?) -> Boolean = access::canDisplayProfile
    val latestOnNewChat by rememberUpdatedState(onNewChat)
    val latestLifecycle by rememberUpdatedState(lifecycle)
    if (!appState.logged || currentRoom == null) return

    val groupAuth = appState.authGeneration
    val groupHist = groups.history(currentRoom)
    val groupCaps = groups.manageCapabilities(currentRoom)
    val canReadCurrentRoom =
        currentRoom.created &&
            currentRoom.members.isNotEmpty() &&
            canDisplayProfile(currentRoom.profile) &&
            groups.canReadRoom(currentRoom)
    val groupContextLoaded =
        canReadCurrentRoom && (currentRoom.contextLoaded || groupHist.contextLoaded)
    val groupContext =
        when {
            !groupContextLoaded -> HostedGroupRoomContext()
            groupHist.contextLoaded -> groupHist.roomContext
            else -> currentRoom.context
        }
    LaunchedEffect(currentRoom.key, canReadCurrentRoom, groupContextLoaded) {
        groupState.sheets.syncRoomAccess(
            canReadCurrentRoom = canReadCurrentRoom,
            groupContextLoaded = groupContextLoaded,
            onApprovalRevoked = { memberApprovalState.dismiss() },
        )
    }
    val groupMemberEdit = groups.memberEditState(currentRoom)
    val groupProfileLabels =
        profiles.summaries.mapValues { (name, item) ->
            item.label.takeIf { it.isNotBlank() } ?: name
        }

    suspend fun runGroupMutation(
        capturedAuth: Int,
        onSuccess: () -> Unit = {},
        action: suspend () -> Unit,
    ): Result<Unit> =
        runAuthorizedGroupMutation(
            capturedAuth = capturedAuth,
            isLogged = { appState.logged },
            currentAuth = { appState.authGeneration },
            onUnauthorized = { latestLifecycle.handle401(it) },
            onSuccess = onSuccess,
            action = action,
        )

    if (groupState.showMembers && canReadCurrentRoom) {
        HostedGroupMembers(
            p = palette,
            room = currentRoom,
            avatars = profiles.avatars,
            onMember = openMemberApproval,
            peerLinkStatus = groups.peerLinkStatus(currentRoom),
            leadMemberId = groupContext.leadMemberId,
            canManageMembers = groupCaps.canUpdateMembers,
            onManageMembers =
                if (groupCaps.canUpdateMembers) {
                    groupState::openGroupMembersSheet
                } else {
                    null
                },
            hostCapabilitiesNote =
                if (groups.cachedCapabilities(currentRoom.profile)?.supportsCreation == false) {
                    SECONDARY_BOT_MEMBER_ONLY_NOTICE
                } else {
                    null
                },
            onDismiss = groupState::closeMembers,
        )
    }

    if (groupState.showGroupManage &&
        currentRoom.created &&
        currentRoom.members.isNotEmpty() &&
        canReadCurrentRoom
    ) {
        val manageAuth = groupAuth
        val manageCaps = groupCaps
        HostedGroupManageDialog(
            roomName = currentRoom.name,
            capabilities = manageCaps,
            working = groupHist.working,
            onRename =
                if (manageCaps.canRename) {
                    { newName ->
                        runGroupMutation(manageAuth) {
                            groups.renameRoom(currentRoom, newName)
                        }
                    }
                } else {
                    null
                },
            onStop =
                if (manageCaps.canStop) {
                    {
                        runGroupMutation(manageAuth) {
                            groups.stopRoom(currentRoom)
                        }
                    }
                } else {
                    null
                },
            onDisband =
                if (manageCaps.canDisband) {
                    {
                        runGroupMutation(
                            capturedAuth = manageAuth,
                            onSuccess = {
                                if (appState.current === session) latestOnNewChat()
                            },
                        ) {
                            groups.disbandRoom(currentRoom)
                        }
                    }
                } else {
                    null
                },
            bounded = groupHist.boundedState,
            memberEditState = groupMemberEdit,
            roomContext = groupContext,
            onManageMembers =
                if (manageCaps.canUpdateMembers) {
                    groupState::openGroupMembersSheet
                } else {
                    null
                },
            onEditContext =
                if (manageCaps.canEditContext) {
                    groupState::openGroupContextSheet
                } else {
                    null
                },
            onContinueDiscussion =
                if (manageCaps.canContinue) {
                    { eventId ->
                        runGroupMutation(manageAuth) {
                            groups.continueDiscussion(
                                currentRoom,
                                expectedDiscussionEventId = eventId,
                            )
                        }
                    }
                } else {
                    null
                },
            peerLinkStatus = groups.peerLinkStatus(currentRoom),
            peerRoom = currentRoom,
            peerCoordinator = groupPeers,
            onDismiss = groupState::closeGroupManage,
        )
    }

    if (groupState.showGroupMembersSheet && currentRoom.created && canReadCurrentRoom) {
        HostedGroupMembersSheet(
            roomName = currentRoom.name,
            state = groupMemberEdit,
            profileLabels = groupProfileLabels,
            canChangeLead = groupCaps.canEditContext,
            contextLoaded = groupContextLoaded,
            onSave = { draft ->
                runGroupMutation(groupAuth) {
                    applyGroupMemberAndLeadUpdate(
                        room = currentRoom.copy(context = groupContext, contextLoaded = groupContextLoaded),
                        draft = draft,
                        labels = groupProfileLabels,
                        canEditContext = groupCaps.canEditContext,
                        updateMembers = { roomTarget, selected, labelsMap ->
                            groups.updateMembers(roomTarget, selected, labelsMap)
                        },
                        updateContext = { roomTarget, ctxDraft ->
                            groups.updateContext(roomTarget, ctxDraft, expected = roomTarget.context)
                        },
                    )
                }
            },
            onDismiss = groupState::closeGroupMembersSheet,
            peerLinkStatus = groups.peerLinkStatus(currentRoom),
        )
    }

    if (groupState.showGroupContextSheet &&
        currentRoom.created &&
        canReadCurrentRoom &&
        groupContextLoaded
    ) {
        HostedGroupContextSheet(
            roomName = currentRoom.name,
            roomKey = currentRoom.key,
            initial = groupContext,
            members = currentRoom.members,
            contextLoaded = groupContextLoaded,
            onSave = { draft ->
                runGroupMutation(groupAuth) {
                    groups.updateContext(currentRoom, draft, expected = groupContext)
                }
            },
            onDismiss = groupState::closeGroupContextSheet,
        )
    }

    memberApprovalState.current
        ?.takeIf { memberApprovalState.isActive() && canDisplayProfile(it.member.profile) }
        ?.let { active ->
            MemberApprovalSheet(
                profiles,
                currentRoom,
                active.member,
                active.owner.grant,
                active.allowed,
            ) {
                memberApprovalState.dismiss(active)
            }
        }
}

@Composable
internal fun RootGroupAndWorkgroupOverlaysHost(
    owner: RootGroupWorkgroupOwner,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    collaboration: CollaborationStoresHandle,
    turnCommands: RootTurnCommands,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    sessionOpener: WorkspaceSessionOpener,
    onNewChat: () -> Unit,
    revealDestinationChat: () -> Unit,
) {
    CollaborationOverlaysHost(
        groupState = owner.groupState,
        identity = identity,
        workspace = workspace,
        groups = collaboration.groups,
        workgroupStore = collaboration.workgroupStore,
        turnCommands = turnCommands,
        session = session,
        sessionOpener = sessionOpener,
        revealDestinationChat = revealDestinationChat,
    )
    WorkgroupInviteHost(
        groupState = owner.groupState,
        meetingController = owner.meetingController,
        state = identity.state,
        profiles = workspace.profiles,
        access = workspace.access,
        groups = collaboration.groups,
        workgroupStore = collaboration.workgroupStore,
        attachmentStore = collaboration.attachmentStore,
        session = session,
    )
    CurrentGroupRoomSheetsHost(
        groupState = owner.groupState,
        state = identity.state,
        profiles = workspace.profiles,
        access = workspace.access,
        lifecycle = workspace.lifecycle,
        groups = collaboration.groups,
        groupPeers = collaboration.groupPeers,
        session = session,
        currentRoom = currentRoom,
        memberApprovalState = owner.memberApprovalState,
        openMemberApproval = owner.openMemberApproval,
        onNewChat = onNewChat,
    )
}
