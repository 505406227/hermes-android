package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

internal const val PALETTE_RECORD_CHANGED_MESSAGE = "内容或权限已变化。请重新搜索。"
internal const val PALETTE_PENDING_EDIT_MESSAGE = "请先完成当前修改。"
internal const val PALETTE_MESSAGE_STALE_MESSAGE = "消息已变化。请重新搜索。"

internal sealed interface TemplateSourceDecision {
    data object Denied : TemplateSourceDecision

    data object UnscopedActive : TemplateSourceDecision

    data class Scoped(
        val owner: TaskOwner,
        val rawSessionId: String?,
        val room: HostedGroupRoom?,
    ) : TemplateSourceDecision
}

internal fun canPlacePrivateDraft(
    recipientMatches: Boolean,
    canLeaveWorkspace: Boolean,
    canLeavePane: Boolean,
): Boolean = recipientMatches && canLeaveWorkspace && canLeavePane

internal fun resolveTemplateSourceDecision(
    template: TaskTemplate,
    active: Boolean,
    ownerForProfile: (String) -> TaskOwner?,
    retains: (TaskOwner, String?) -> Boolean,
    rooms: List<HostedGroupRoom>,
    canReadRoom: (HostedGroupRoom) -> Boolean,
): TemplateSourceDecision {
    if (!active || template.sourceUnavailable) return TemplateSourceDecision.Denied
    val profile =
        template.profile
            ?: return if (template.room == null && template.session == null) {
                TemplateSourceDecision.UnscopedActive
            } else {
                TemplateSourceDecision.Denied
            }
    val owner = ownerForProfile(profile) ?: return TemplateSourceDecision.Denied
    val sid = template.session
    val rawSessionId = sid?.rawSessionId()
    if (sid?.sessionProfile()?.let { it != profile } == true || !retains(owner, rawSessionId)) {
        return TemplateSourceDecision.Denied
    }
    val room =
        template.room?.let { id ->
            rooms.singleOrNull { it.profile == profile && it.key == id && canReadRoom(it) }
                ?: return TemplateSourceDecision.Denied
        }
    return TemplateSourceDecision.Scoped(owner = owner, rawSessionId = rawSessionId, room = room)
}

internal fun resolveTemplateSourcePermission(
    template: TaskTemplate,
    active: () -> Boolean,
    ownerForProfile: (String) -> TaskOwner?,
    retains: (TaskOwner, String?) -> Boolean,
    rooms: List<HostedGroupRoom>,
    canReadRoom: (HostedGroupRoom) -> Boolean,
    captureRoomRead: (HostedGroupRoom) -> DeliveryPermission,
    captureSessionAccess: (String, String) -> DeliveryPermission,
): DeliveryPermission? =
    when (
        val decision =
            resolveTemplateSourceDecision(
                template = template,
                active = active(),
                ownerForProfile = ownerForProfile,
                retains = retains,
                rooms = rooms,
                canReadRoom = canReadRoom,
            )
    ) {
        TemplateSourceDecision.Denied -> null
        TemplateSourceDecision.UnscopedActive -> ({ active() })
        is TemplateSourceDecision.Scoped -> {
            val checkRoom = decision.room?.let(captureRoomRead)
            val checkSession =
                decision.rawSessionId?.let { rawId -> captureSessionAccess(decision.owner.profile, rawId) }
            val owner = decision.owner
            ({ retains(owner, null) && checkSession?.invoke() != false && checkRoom?.invoke() != false })
        }
    }

internal fun validatePaletteOpenPreconditions(
    retainsOwner: Boolean,
    permissionCheck: DeliveryPermission?,
    minimal: Boolean,
    canListSessions: Boolean,
    canLeaveWorkspace: Boolean,
    canLeavePane: Boolean,
): String? =
    when {
        !retainsOwner || permissionCheck?.invoke() == false || minimal || !canListSessions ->
            PALETTE_RECORD_CHANGED_MESSAGE
        !canLeaveWorkspace || !canLeavePane -> PALETTE_PENDING_EDIT_MESSAGE
        else -> null
    }

internal fun isPaletteMessageOwnerValid(
    historyOwner: TaskOwner,
    owner: TaskOwner,
): Boolean = historyOwner == owner

internal fun isPaletteSessionRowValid(
    row: DirectorySession,
    profile: String,
    directorySessions: List<DirectorySession>,
    isSessionHidden: (String, String) -> Boolean,
): Boolean =
    row.sessionId.sessionProfile() == profile &&
        directorySessions.singleOrNull { it.sessionId == row.sessionId } == row &&
        row.allKnownKeys().none { isSessionHidden(profile, it.rawSessionId()) }

internal fun isPaletteSessionHistoryValid(
    hasHistory: Boolean,
    resolvedLocalPresent: Boolean,
    historyOwner: TaskOwner?,
    owner: TaskOwner,
): Boolean = !hasHistory || (resolvedLocalPresent && historyOwner == owner)

internal fun isPaletteSessionTargetValid(
    rawSessionId: String,
    retainsSession: () -> Boolean,
    localMatchesRow: () -> Boolean,
): Boolean =
    rawSessionId.isNotBlank() &&
        rawSessionId.sessionProfile() == null &&
        retainsSession() &&
        localMatchesRow()

internal fun isPaletteSessionOpenStillValid(
    currentRow: DirectorySession?,
    expectedRow: DirectorySession,
    targetBotProfile: String?,
    profile: String,
    denied: Boolean,
    stale: Boolean,
    localMatchesTarget: Boolean,
    retainsSession: () -> Boolean,
): Boolean =
    currentRow == expectedRow &&
        targetBotProfile == profile &&
        !denied &&
        !stale &&
        localMatchesTarget &&
        retainsSession()

internal fun isPaletteGroupRoomValid(
    room: HostedGroupRoom,
    profile: String,
    rooms: List<HostedGroupRoom>,
    canReadRoom: (HostedGroupRoom) -> Boolean,
): Boolean =
    room.profile == profile &&
        rooms.singleOrNull { it.key == room.key } === room &&
        canReadRoom(room)

internal fun isPaletteProjectListingValid(
    listing: ProjectListing,
    profile: String,
    ownerGrant: Long,
    visibleProfiles: Set<String>,
    grants: Map<String, Long>,
    entries: List<ProjectListing>,
): Boolean {
    val project = listing.project
    return project.profile == profile &&
        profile in visibleProfiles &&
        ownerGrant == grants[profile] &&
        entries.singleOrNull { it.project.id == project.id && it.project.profile == profile } === listing
}

internal fun openPaletteProjectIfAllowed(
    proof: PaletteProof.Project,
    owner: TaskOwner,
    retainsOwner: Boolean,
    minimal: Boolean,
    canListSessions: Boolean,
    scheduleNavigation: ScheduleNavigation,
    searchState: RootSearchNavigationState,
    navigation: MobileNavigation,
): String? {
    validatePaletteOpenPreconditions(
        retainsOwner = retainsOwner,
        permissionCheck = proof.permission,
        minimal = minimal,
        canListSessions = canListSessions,
        canLeaveWorkspace = scheduleNavigation.canLeaveWorkspace(),
        canLeavePane = scheduleNavigation.canLeavePane(),
    )?.let { return it }
    val catalog = searchState.projectCatalog ?: return PALETTE_RECORD_CHANGED_MESSAGE
    if (!isPaletteProjectListingValid(
            listing = proof.listing,
            profile = owner.profile,
            ownerGrant = owner.grant,
            visibleProfiles = catalog.visible.toSet(),
            grants = catalog.grants.mapNotNull { (k, v) -> v?.let { k to it } }.toMap(),
            entries = catalog.entries,
        )
    ) {
        return PALETTE_RECORD_CHANGED_MESSAGE
    }
    navigation.requestProject(DirectedProject(owner, proof.listing))
    navigation.openProjects()
    return null
}

internal fun isPaletteArtifactValid(
    item: SafeLibraryArtifact,
    profile: String,
    canReadArtifact: (SafeLibraryArtifact) -> Boolean,
): Boolean = item.profile == profile && canReadArtifact(item)

internal fun isPaletteTrackedArtifactValid(
    item: TrackedArtifact,
    owner: TaskOwner,
    retainsSession: (TaskOwner, String) -> Boolean,
    trackerCurrent: (TrackedArtifact, TaskOwner) -> Boolean,
): Boolean =
    item.profile == owner.profile &&
        item.serverOrigin.trimEnd('/') == owner.server.trimEnd('/') &&
        retainsSession(owner, item.sessionId.rawSessionId()) &&
        trackerCurrent(item, owner)

internal fun isPaletteScheduleTaskValid(
    task: ScheduledTask,
    cannotReadJob: (String) -> Boolean,
    cachedJobs: () -> List<ScheduledTask>?,
): Boolean = !cannotReadJob(task.id) && cachedJobs()?.singleOrNull { it.id == task.id } == task

internal class RootPaletteRecordRouter(
    private val state: ChatState,
    private val navigation: MobileNavigation,
    private val sessionNavigation: SessionNavigationCoordinator,
    private val scheduleNavigation: ScheduleNavigation,
    private val taskAccess: TaskAccess,
    private val access: RootSessionAccessPolicy,
    private val sprint: SprintWorkspaceController,
    private val wave2: Wave2WorkspaceController,
    private val groups: HostedGroups,
    private val parity: ParityRootState,
    private val workspaces: WorkspaceReadStores,
    private val accountLibrary: AccountLibrary,
    private val botPreferences: BotProfilePreferences,
    private val persistence: WorkspacePersistenceCoordinator,
    private val directoryRouter: DirectorySessionRouter,
    private val attachmentIntake: AttachmentIntake,
    private val privateDraftRecipient: (String) -> PrivateDraftRecipient?,
    private val localSnapshot: (SessionState) -> UnreadSnapshot,
    private val revealDestinationChat: () -> Unit,
    private val searchState: RootSearchNavigationState,
) {
    constructor(
        runtime: RootAccountRuntime,
        navigation: MobileNavigation,
        sessionNavigation: SessionNavigationCoordinator,
        scheduleNavigation: ScheduleNavigation,
        parity: ParityRootState,
        attachmentIntake: AttachmentIntake,
        privateDraftRecipient: (String) -> PrivateDraftRecipient?,
        localSnapshot: (SessionState) -> UnreadSnapshot,
        revealDestinationChat: () -> Unit,
        searchState: RootSearchNavigationState,
    ) : this(
        state = runtime.state,
        navigation = navigation,
        sessionNavigation = sessionNavigation,
        scheduleNavigation = scheduleNavigation,
        taskAccess = runtime.taskAccess,
        access = runtime.access,
        sprint = runtime.sprint,
        wave2 = runtime.wave2,
        groups = runtime.groups,
        parity = parity,
        workspaces = runtime.workspaces,
        accountLibrary = runtime.accountLibrary,
        botPreferences = runtime.botPreferences,
        persistence = runtime.persistence,
        directoryRouter = runtime.directoryRouter,
        attachmentIntake = attachmentIntake,
        privateDraftRecipient = privateDraftRecipient,
        localSnapshot = localSnapshot,
        revealDestinationChat = revealDestinationChat,
        searchState = searchState,
    )

    fun placePrivateDraft(
        recipient: PrivateDraftRecipient,
        text: String,
        files: List<ComposerAttachment>,
    ): Boolean {
        val profile = recipient.owner.profile
        if (!canPlacePrivateDraft(
                recipientMatches = privateDraftRecipient(profile) == recipient,
                canLeaveWorkspace = scheduleNavigation.canLeaveWorkspace(),
                canLeavePane = scheduleNavigation.canLeavePane(),
            )
        ) {
            return false
        }
        val saved =
            state.preparePrivateDraft(profile, recipient.binding.slot) { draft ->
                access.canEditTarget(draft) &&
                    draft.addPreparedDraft(text, files, attachmentIntake.remainingPhotoSlots(draft))
            } ?: return false
        if (state.composer !== saved) return false
        botPreferences.select(profile)
        state.nextBot = profile
        state.openComposer()
        persistence.persist()
        wave2.closeSplit()
        revealDestinationChat()
        return true
    }

    fun templateSource(template: TaskTemplate): DeliveryPermission? =
        resolveTemplateSourcePermission(
            template = template,
            active = { taskAccess.active },
            ownerForProfile = taskAccess::owner,
            retains = taskAccess::retains,
            rooms = groups.rooms,
            canReadRoom = groups::canReadRoom,
            captureRoomRead = groups::captureRoomRead,
            captureSessionAccess = sprint::captureDeliveryAccess,
        )

    fun openPaletteRecord(
        proof: PaletteProof,
        owner: TaskOwner,
    ): String? {
        val profile = owner.profile
        val minimal = botPreferences.activeMode == UsageMode.Minimal
        if (proof is PaletteProof.Project) {
            return openPaletteProjectIfAllowed(
                proof = proof,
                owner = owner,
                retainsOwner = taskAccess.retains(owner),
                minimal = minimal,
                canListSessions = access.canListSessions(profile),
                scheduleNavigation = scheduleNavigation,
                searchState = searchState,
                navigation = navigation,
            )
        }
        validatePaletteOpenPreconditions(
            retainsOwner = taskAccess.retains(owner),
            permissionCheck = proof.permission,
            minimal = minimal,
            canListSessions = access.canListSessions(profile),
            canLeaveWorkspace = scheduleNavigation.canLeaveWorkspace(),
            canLeavePane = scheduleNavigation.canLeavePane(),
        )?.let { return it }

        when (proof) {
            is PaletteProof.Message -> {
                if (!isPaletteMessageOwnerValid(proof.history.location.owner, owner)) {
                    return PALETTE_MESSAGE_STALE_MESSAGE
                }
                val target = proof.history.resolve(taskAccess) ?: return PALETTE_MESSAGE_STALE_MESSAGE
                val location = target.locateHistoryMessage(proof.row) ?: return PALETTE_MESSAGE_STALE_MESSAGE
                val entry = ConversationReads.Entry(target, localSnapshot(target))
                if (!sessionNavigation.openLocalEntryAt(entry, location)) {
                    return PALETTE_MESSAGE_STALE_MESSAGE
                }
                searchState.markPaletteConversation(target)
            }
            is PaletteProof.Session -> {
                val row = proof.entry
                if (row != null &&
                    !isPaletteSessionRowValid(
                        row = row,
                        profile = profile,
                        directorySessions = state.directory.sessions(),
                        isSessionHidden = taskAccess::sessionHidden,
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                val local = proof.history?.resolve(taskAccess)
                if (!isPaletteSessionHistoryValid(
                        hasHistory = proof.history != null,
                        resolvedLocalPresent = local != null,
                        historyOwner = proof.history?.location?.owner,
                        owner = owner,
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                if (row == null) {
                    if (local == null ||
                        !sessionNavigation.openLocalEntry(
                            ConversationReads.Entry(local, localSnapshot(local)),
                        )
                    ) {
                        return PALETTE_RECORD_CHANGED_MESSAGE
                    }
                } else {
                    val raw = row.sessionId.rawSessionId()
                    if (!isPaletteSessionTargetValid(
                            rawSessionId = raw,
                            retainsSession = { taskAccess.retains(owner, raw) },
                            localMatchesRow = {
                                directoryRouter
                                    .identityIndex()
                                    .findLocalSession(row, state.sessions.values) === local
                            },
                        )
                    ) {
                        return PALETTE_RECORD_CHANGED_MESSAGE
                    }
                    val opened =
                        sessionNavigation.openSession(
                            id = raw,
                            profile = profile,
                            sourceHint = row.source,
                        ) { target, current ->
                            isPaletteSessionOpenStillValid(
                                currentRow = current,
                                expectedRow = row,
                                targetBotProfile = target.botProfile,
                                profile = profile,
                                denied = access.isSessionDenied(target),
                                stale = target.stale,
                                localMatchesTarget = local == null || local === target,
                                retainsSession = { taskAccess.retains(owner, raw) },
                            )
                        }
                    if (!opened) return PALETTE_RECORD_CHANGED_MESSAGE
                }
                searchState.markPaletteConversation(state.current)
            }
            is PaletteProof.Group -> {
                val room = proof.room
                if (!isPaletteGroupRoomValid(room, profile, groups.rooms, groups::canReadRoom)) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                sessionNavigation.openGroup(room)
                revealDestinationChat()
                searchState.markPaletteConversation(state.current)
            }
            is PaletteProof.Project -> error("Handled before switch")
            is PaletteProof.Artifact -> {
                val item = proof.item
                if (!isPaletteArtifactValid(item, profile, accountLibrary::canRead)) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                navigation.showDetail(HermesWorkspace.Library(profile, item.id, owner, item))
            }
            is PaletteProof.Tracked -> {
                val item = proof.item
                if (!isPaletteTrackedArtifactValid(
                        item = item,
                        owner = owner,
                        retainsSession = taskAccess::retains,
                        trackerCurrent = parity.artifactTracker::current,
                    ) ||
                    !parity.openForBot(
                        ParityRoute.WorkspaceFiles(),
                        owner,
                        RouteFocus.File(item, !proof.openFile),
                    )
                ) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
            }
            is PaletteProof.Schedule -> {
                val cache = workspaces.forProfile(profile)
                if (!isPaletteScheduleTaskValid(proof.task, cache::cannotReadJob, cache::cachedJobs)) {
                    return PALETTE_RECORD_CHANGED_MESSAGE
                }
                navigation.showDetail(
                    HermesWorkspace.Schedule(
                        sourceProfile = profile,
                        taskId = proof.task.id,
                        requestedOwner = owner,
                    ),
                )
            }
        }
        return null
    }
}

@Composable
internal fun RootTransferDestinationOverlay(
    runtime: RootAccountRuntime,
    sessionNavigation: SessionNavigationCoordinator,
    scheduleNavigation: ScheduleNavigation,
    libraryActions: LibraryActions,
    attachmentIntake: AttachmentIntake,
    sharedContent: SharedContentInbox?,
    currentAssistDraft: () -> PhoneAssistDraft?,
    clearAssistDraft: () -> Unit,
    showFirstQuestion: Boolean,
    firstQuestionHost: FirstQuestionPlacementState,
    currentRoom: HostedGroupRoom?,
    isSameDashboardAccount: () -> Boolean,
    canReadAssistPage: () -> Boolean,
    shareAccountLabel: () -> String,
    privateDraftRecipient: (String) -> PrivateDraftRecipient?,
    revealDestinationChat: () -> Unit,
) {
    val state = runtime.state
    val profiles = runtime.profiles
    val sprint = runtime.sprint
    val wave2 = runtime.wave2
    val groups = runtime.groups
    val taskAccess = runtime.taskAccess
    val access = runtime.access
    val botPreferences = runtime.botPreferences
    val persistence = runtime.persistence
    val attachmentStore = runtime.attachmentStore
    val accountLibrary = runtime.accountLibrary
    val minimal = botPreferences.activeMode == UsageMode.Minimal
    val scope = rememberCoroutineScope()
    val pageDraft = currentAssistDraft()
    val forwarded = accountLibrary.pendingDraft
    val selectedTransfer = forwarded?.takeIf { pageDraft == null && !minimal && it.available(libraryActions) }
    if (forwarded != null && selectedTransfer == null) {
        LaunchedEffect(forwarded) {
            accountLibrary.clearPendingDraft(forwarded)
        }
    }
    if (selectedTransfer == null &&
        pageDraft == null &&
        (sharedContent == null || (sharedContent.batches.isEmpty() && sharedContent.notice == null))
    ) {
        return
    }
    val page =
        remember(pageDraft) {
            pageDraft?.let { draft ->
                MobilePageDestination(draft) {
                    if (currentAssistDraft() === draft) clearAssistDraft()
                }
            }
        }
    val shareAuth = state.authGeneration

    fun allowedRecipient(profile: String?) =
        profile != null &&
            taskAccess.owner(profile) != null &&
            isSameDashboardAccount()

    fun shareDirectory() = ShareDirectorySnapshot(state, sprint.archivedEntries.values.flatten())

    fun stillOpen(target: SessionState): Boolean = shareDirectory().isOpen(target)

    fun canShareWithEditor(
        target: SessionState,
        directory: ShareDirectorySnapshot,
    ): Boolean {
        if (!state.logged || state.authGeneration != shareAuth || !allowedRecipient(target.botProfile)) {
            return false
        }
        if (!access.canEditTarget(target) ||
            access.isSessionDenied(target) ||
            directory.index.crossesForkBoundary(target) ||
            target.stale ||
            target.placeholderSid ||
            target.preparingPhonePrompt ||
            target.workflow.writing ||
            target.replacement.writing ||
            target.sideImageDispatch != null ||
            target.rewrite != null ||
            target.queue.steering?.keptDraft == true
        ) {
            return false
        }
        val room = access.roomSlot(target)?.let(groups::roomForDraft)
        if (room != null) return page == null && !minimal && groups.canReadRoom(room)
        if (target.hostedRoomKey != null || isExternalChannelSource(target.sourceChannel)) return false
        if (target.sessionId != null && !access.canListSessions(target.botProfile)) return false
        return directory.isOpen(target)
    }

    fun canShareInto(target: SessionState): Boolean = canShareWithEditor(target, shareDirectory())

    fun canShareEntry(
        entry: DirectorySession,
        current: ShareDirectorySnapshot,
    ): Boolean {
        val owner = entry.sessionId.sessionProfile()
        return state.logged &&
            state.authGeneration == shareAuth &&
            allowedRecipient(owner) &&
            access.canListSessions(owner) &&
            current.isOpen(entry) &&
            !entry.isExternalChannel &&
            !entry.isUnknownSource &&
            current.accessKeys(entry).none {
                it.sessionProfile() != owner || taskAccess.sessionHidden(owner, it.rawSessionId())
            }
    }

    fun placeIncoming(
        target: SessionState,
        batch: SharedContentBatch,
    ): Boolean {
        if (page == null) {
            return sharedContent?.place(
                batch,
                state,
                target,
                attachmentIntake.remainingPhotoSlots(target),
                ::canShareInto,
            ) == true
        }
        if (currentAssistDraft() !== pageDraft || batch !== page.batch || !canShareInto(target)) return false
        if (!canReadAssistPage()) {
            page.dismiss()
            state.hint = "已关闭页面读取"
            return false
        }
        if (target !== state.composer &&
            state.sessions[target.key] !== target &&
            !state.savingPrivateDraft(target)
        ) {
            return false
        }
        return page.place(target)
    }

    fun place(
        target: SessionState,
        batch: SharedContentBatch,
        stillSelected: () -> Boolean = { true },
        open: () -> Unit,
    ) {
        if (!stillSelected() ||
            !canShareInto(target) ||
            !stillOpen(target) ||
            !scheduleNavigation.canLeaveWorkspace() ||
            !scheduleNavigation.canLeavePane()
        ) {
            state.hint = "原目标已变化或暂时不可编辑。请重新选择。"
            return
        }
        val request = selectedTransfer
        if (request == null) {
            if (placeIncoming(target, batch)) open()
            return
        }
        if (batch !== request.batch || accountLibrary.pendingDraft !== request || request.busy) return
        val owner = attachmentIntake.dropOwner(target) ?: return
        scope.launch {
            val saved =
                request.place(
                    libraryActions,
                    target,
                    attachmentStore,
                    { attachmentIntake.remainingPhotoSlots(target) },
                ) {
                    accountLibrary.pendingDraft === request &&
                        currentAssistDraft() == null &&
                        attachmentIntake.owns(owner) &&
                        stillOpen(target) &&
                        canShareInto(target) &&
                        stillSelected()
                }
            if (saved) {
                accountLibrary.clearPendingDraft(request)
                open()
            }
        }
    }

    fun placePrivate(
        target: SessionState,
        batch: SharedContentBatch,
    ) {
        place(target, batch) {
            revealDestinationChat()
            sessionNavigation.switchTo(target.key)
        }
    }

    fun placeNew(
        recipient: PrivateDraftRecipient,
        batch: SharedContentBatch,
    ) {
        val profile = recipient.owner.profile
        val slot = recipient.binding.slot
        val original = state.composer

        fun permitted() =
            state.composer === original &&
                privateDraftRecipient(profile) == recipient &&
                state.authGeneration == shareAuth &&
                allowedRecipient(profile)
        if (!permitted() ||
            !scheduleNavigation.canLeaveWorkspace() ||
            !scheduleNavigation.canLeavePane()
        ) {
            return
        }
        val target = state.privateCandidate(profile, slot) ?: return
        if (!canShareInto(target)) return

        fun finish() {
            botPreferences.select(profile)
            state.nextBot = profile
            state.openComposer()
            persistence.persist()
            wave2.closeSplit()
            revealDestinationChat()
        }
        val request = selectedTransfer
        if (request == null) {
            val prepared =
                state.preparePrivateDraft(profile, slot, target) {
                    permitted() && placeIncoming(it, batch)
                }
            if (prepared != null) finish()
            return
        }
        if (batch !== request.batch || accountLibrary.pendingDraft !== request || request.busy) return
        val editor = PasteTarget(target)
        scope.launch {
            val saved =
                request.place(
                    libraryActions,
                    target,
                    attachmentStore,
                    { attachmentIntake.remainingPhotoSlots(target) },
                ) {
                    accountLibrary.pendingDraft === request &&
                        currentAssistDraft() == null &&
                        permitted() &&
                        canShareInto(target) &&
                        editor.current(target)
                }
            if (saved) {
                accountLibrary.clearPendingDraft(request)
                if (permitted() && state.preparePrivateDraft(profile, slot, target) { true } != null) {
                    finish()
                }
            }
        }
    }

    SharedContentDestination(
        sharedContent,
        page,
        state,
        attachmentStore,
        library = selectedTransfer,
        showFirstQuestion = showFirstQuestion,
        postponeFirstQuestion = firstQuestionHost::postpone,
        cancelLibrary = {
            selectedTransfer?.let(accountLibrary::clearPendingDraft)
        },
        rooms =
            if (minimal || page != null) {
                emptyList()
            } else {
                groups.rooms.filter(groups::canReadRoom)
            },
        currentRoom = currentRoom,
        canEdit = ::canShareWithEditor,
        canUseEntry = ::canShareEntry,
        currentDirectory = ::shareDirectory,
        canDisplayProfile = ::allowedRecipient,
        newDrafts =
            (listOfNotNull(access.nextRoute()) + profiles.directory?.profiles.orEmpty())
                .distinct()
                .filter(::allowedRecipient)
                .mapNotNull(privateDraftRecipient),
        access = taskAccess,
        intake = attachmentIntake,
        groupScope = groups::attachmentScope,
        server = shareAccountLabel(),
        onNew = ::placeNew,
        onLocal = ::placePrivate,
        onRemote = { entry, batch ->
            val directory = shareDirectory()
            if (entry in state.directory.sessions() && canShareEntry(entry, directory)) {
                val index = directory.index
                val canonical = index.canonicalKey(entry)
                val routed = index.normalizedForRouting(entry)
                val target = sessionNavigation.directorySession(routed)
                place(target, batch, {
                    val latest = shareDirectory()
                    entry in state.directory.sessions() &&
                        canShareEntry(entry, latest) &&
                        target.botProfile == entry.sessionId.sessionProfile() &&
                        latest.matches(entry, canonical, target, routed)
                }) {
                    revealDestinationChat()
                    sessionNavigation.selectDirectorySession(routed)
                }
            }
        },
        onGroup = { group, batch ->
            if (page == null &&
                !minimal &&
                groups.rooms.any { it === group } &&
                groups.canReadRoom(group) &&
                allowedRecipient(group.profile)
            ) {
                val target = sessionNavigation.draftForGroup(group)
                val check = groups.captureRoomRead(group)
                place(target, batch, {
                    groups.rooms.any { it === group } &&
                        check() &&
                        target.hostedRoomKey == group.key &&
                        target.botProfile == group.profile
                }) {
                    revealDestinationChat()
                    state.currentKey = target.key
                    persistence.persist()
                }
            }
        },
    )
}
