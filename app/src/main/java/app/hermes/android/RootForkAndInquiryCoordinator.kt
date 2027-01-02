package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun insertConfirmedInquiryIfAllowed(
    state: ChatState,
    session: SessionState,
    request: ScheduledInquiry,
    uiAuth: Int,
    accountKey: String,
    prefs: SharedPreferences,
    canPrepareInquiry: (ScheduledInquiry, Int) -> Boolean,
    onPersist: () -> Unit,
): Boolean {
    if (state.current === session &&
        session === state.composer &&
        canPrepareInquiry(request, uiAuth) &&
        session.prepareInquiry(request, accountKey, prefs, confirmed = true) ==
        InquiryDestination.Inserted
    ) {
        onPersist()
        return true
    }
    session.feedback.report(SessionIssue.Sending, "无法插入问询，原有草稿已保留")
    return false
}

internal fun resolveForkContext(
    session: SessionState,
    forkLinks: Collection<SessionForkLink>,
): String? =
    listOfNotNull(session.sessionId, session.storedSessionId).firstOrNull { id ->
        val qualified = profileSessionKey(session.botProfile, id)
        forkLinks.any {
            it.childSessionId == qualified ||
                it.parentSessionId == qualified ||
                it.parentAlias == qualified
        }
    }

internal fun buildChatBranchSlice(
    forkAction: DirectForkAction,
    forkCoordinator: RootForkAndInquiryCoordinator,
    forkContext: String?,
    authoritativeHistoryCurrent: Boolean,
    parity: ParityRootState,
): ChatBranchSlice =
    ChatBranchSlice(
        forkingRow = forkAction.busyRow,
        onBranch = forkCoordinator::startFork,
        onBranchWithDraft =
            if (authoritativeHistoryCurrent) {
                forkCoordinator::startFork
            } else {
                null
            },
        onOpenBranches = {
            if (forkContext != null) {
                forkCoordinator.showForkComparison()
            } else {
                parity.openChatOverlay(ParityChatOverlay.BranchSwitcher)
            }
        },
    )

@Stable
internal class RootForkAndInquiryCoordinator(
    private val createForkAction: (ChatMsg, String?, () -> Boolean) -> Unit,
    private val startForkAction: (ChatMsg, String?) -> Unit,
    private val showForkComparisonAction: () -> Unit,
    private val canPrepareInquiryAction: (ScheduledInquiry, Int) -> Boolean,
    private val openScheduledInquiryAction: (ScheduledInquiry, Int, String?) -> Boolean,
    private val insertConfirmedInquiryAction: (ScheduledInquiry, Int) -> Unit,
) {
    fun createFork(
        message: ChatMsg,
        initialDraft: String?,
        permitted: () -> Boolean,
    ) = createForkAction(message, initialDraft, permitted)

    fun startFork(
        message: ChatMsg,
        initialDraft: String? = null,
    ) = startForkAction(message, initialDraft)

    fun showForkComparison() = showForkComparisonAction()

    fun canPrepareInquiry(
        question: ScheduledInquiry,
        auth: Int,
    ): Boolean = canPrepareInquiryAction(question, auth)

    fun openScheduledInquiry(
        question: ScheduledInquiry,
        auth: Int,
        returnTo: String?,
    ): Boolean = openScheduledInquiryAction(question, auth, returnTo)

    fun insertConfirmedInquiry(
        request: ScheduledInquiry,
        uiAuth: Int,
    ) = insertConfirmedInquiryAction(request, uiAuth)
}

@Composable
private fun rememberRootForkAndInquiryCoordinator(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    session: SessionState,
    navigation: MobileNavigation,
    forkAction: DirectForkAction,
    forkState: QuestionForkState,
    forkContext: String?,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
): RootForkAndInquiryCoordinator {
    val minimal = identity.minimal
    val state = identity.state
    val access = workspace.access
    val taskAccess = workspace.taskAccess
    val sprint = workspace.sprint
    val chatContracts = workspace.chatContracts
    val workspaces = workspace.workspaces
    val persistence = workspace.persistence
    val wave2 = workspace.wave2

    fun createFork(
        message: ChatMsg,
        initialDraft: String?,
        permitted: () -> Boolean,
    ) {
        val auth = state.authGeneration
        val edit = session.rewrite?.takeIf { it.message == message && initialDraft != null }
        if (!permitted()) {
            session.queueNotice = "原会话或连接已变化。请重新选择。"
            return
        }
        forkAction.start(
            state.appScope,
            ForkSource(session, message),
            canNavigate = {
                permitted() &&
                    state.logged &&
                    state.authGeneration == auth &&
                    state.current === session &&
                    navigation.workspace == null &&
                    navigation.page == HomePage.Chat
            },
            onOpen = openFork@{ destination ->
                val id = destination.child
                val owner = session.botProfile
                if (owner == null || taskAccess.sessionHidden(owner, id) || !permitted()) {
                    state.hint = "已停止切换。请在原会话中核对分支。"
                    return@openFork false
                }
                val child =
                    state.sessions.values.firstOrNull {
                        it.botProfile == session.botProfile &&
                            (it.sessionId == id || it.storedSessionId == id)
                    }
                        ?: state.trackSession(id, session.botProfile, exactSlotOnly = true).also {
                            // Only a verified branch receipt inherits its direct parent's channel before refresh.
                            it.sourceChannel = session.sourceChannel?.takeIf(::isVerifiedDirectSource)
                        }
                if (child.title.isNullOrBlank()) child.title = destination.title
                if (destination.watermark == null) child.pendingForkSnapshot = id
                if (child.messages.isEmpty() && child.appliedHistory == null) {
                    child.forkPreview = forkPreview(session.displayHistory, destination.sourceRowIds)
                }
                val cleanDraft = initialDraft?.takeIf(String::isNotBlank)
                val opened =
                    sessionOpener.openSession(
                        id = id,
                        profile = owner,
                        rowId = destination.watermark,
                        draft = cleanDraft,
                    ) { target, _ ->
                        permitted() &&
                            target === child &&
                            target.botProfile == owner &&
                            !taskAccess.sessionHidden(owner, id) &&
                            (cleanDraft == null || target.acceptsForkDraft())
                    }
                if (opened && edit != null && session.rewrite === edit && edit.editor.text.toString() == cleanDraft) {
                    session.finishRewrite(edit, handedOff = true)
                } else if (!opened && state.current === session) {
                    state.hint = "分支已创建。草稿保留在原会话，请在对话列表中核对。"
                }
                opened
            },
            onFailure = { error ->
                if (state.logged && state.authGeneration == auth && state.current === session) {
                    if (error is ApiException && error.httpCode == 401) {
                        workspace.lifecycle.handle401(auth)
                    } else {
                        state.hint = parallelError(error)
                    }
                }
            },
        )
    }

    fun startFork(
        message: ChatMsg,
        initialDraft: String? = null,
    ) {
        val origin = session.locateHistoryMessage(message)
        val edit = session.rewrite?.takeIf { initialDraft != null }
        val profile = session.botProfile
        val owner = profile?.let(taskAccess::owner)
        val grant = taskAccess.routeEpoch
        val permitted = profile?.let { sprint.captureSessionRecheck(it, session.knownSessionKeys()) }
        val observed = session.appliedHistory

        fun current() =
            origin != null &&
                origin.belongsTo(session) &&
                origin.hasCandidate(session) &&
                profile != null &&
                owner != null &&
                state.current === session &&
                taskAccess.routeEpoch == grant &&
                permitted?.invoke() == true &&
                taskAccess.retains(owner, session.sessionId) &&
                taskAccess.retains(owner, session.historySessionId) &&
                access.canChat(profile) &&
                access.canEditTarget(session) &&
                isPrivateAuthorityContract(chatContracts[profile]) &&
                session.appliedHistory == observed &&
                !session.stale &&
                !session.running &&
                !session.directoryLegacy &&
                !session.showingPreview &&
                (
                    initialDraft == null ||
                        edit != null &&
                        edit.message == message &&
                        session.rewrite === edit &&
                        edit.editor.text.toString() == initialDraft &&
                        !edit.submitting
                )

        if (!current()) {
            session.queueNotice = "请先同步原会话，核对分支起点。"
            return
        }
        if (message.role == "user") {
            forkState.open(
                QuestionFork(message, initialDraft, ::current) {
                    createFork(message, initialDraft, ::current)
                },
            )
        } else {
            createFork(message, initialDraft, ::current)
        }
    }

    fun showForkComparison() {
        val id = forkContext ?: return
        forkAction.leave()
        navigation.workspace = HermesWorkspace.Plans(ParallelRoute.Context(id), session.botProfile)
    }

    fun canPrepareInquiry(
        question: ScheduledInquiry,
        auth: Int,
    ): Boolean =
        state.logged &&
            auth == state.authGeneration &&
            !minimal &&
            access.canChat(question.profile) &&
            !taskAccess.sessionHidden(question.profile, question.session) &&
            !workspaces.forProfile(question.profile).cannotReadRun(question.jobId, question.session) &&
            groups.roomForDraft(state.privateDraftSlot(question.profile)) == null

    fun openScheduledInquiry(
        question: ScheduledInquiry,
        auth: Int,
        returnTo: String?,
    ): Boolean {
        if (!canPrepareInquiry(question, auth)) return false
        val target = question.profile
        val editor = state.composerFor(target)
        if (groups.roomForDraft(editor.composerSlot) != null || !access.canEditTarget(editor)) return false
        val placement = editor.prepareInquiry(question, identity.accountKey, identity.prefs)
        if (placement == InquiryDestination.Unavailable) return false
        identity.botPreferences.select(target)
        identity.botPreferences.selectOrClear(target)
        state.nextBot = target
        state.openComposer()
        persistence.persist()
        wave2.closeSplit()
        revealDestinationChat()
        navigation.scheduleReturn = returnTo
        return true
    }

    fun insertConfirmedInquiry(
        request: ScheduledInquiry,
        uiAuth: Int,
    ) {
        insertConfirmedInquiryIfAllowed(
            state = state,
            session = session,
            request = request,
            uiAuth = uiAuth,
            accountKey = identity.accountKey,
            prefs = identity.prefs,
            canPrepareInquiry = ::canPrepareInquiry,
            onPersist = persistence::persist,
        )
    }

    QuestionForkHost(forkState)

    return RootForkAndInquiryCoordinator(
        createForkAction = ::createFork,
        startForkAction = ::startFork,
        showForkComparisonAction = ::showForkComparison,
        canPrepareInquiryAction = ::canPrepareInquiry,
        openScheduledInquiryAction = ::openScheduledInquiry,
        insertConfirmedInquiryAction = ::insertConfirmedInquiry,
    )
}

@Stable
internal class RootForkHost(
    val branchCount: Int,
    val forkAction: DirectForkAction,
    val forkContext: String?,
    val planSubmitter: ParallelPlanSubmitter,
    val coordinator: RootForkAndInquiryCoordinator,
)

@Composable
internal fun rememberRootForkHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    groups: HostedGroups,
    session: SessionState,
    turnRuntime: RootTurnRuntime,
    homeNav: RootHomeNavigationOwner,
): RootForkHost {
    val host =
        rememberRootForkHost(
            identity = identity,
            workspace = workspace,
            directory = directory,
            groups = groups,
            session = session,
            navigation = homeNav.navigation,
            turnRuntime = turnRuntime,
            sessionOpener = homeNav.sessionNavigation,
            revealDestinationChat = homeNav::revealDestinationChat,
        )
    DisposableEffect(homeNav, host.forkAction) {
        val leave: () -> Unit = host.forkAction::leave
        homeNav.bindLeaveFork(leave)
        onDispose { homeNav.unbindLeaveFork(leave) }
    }
    return host
}

@Composable
internal fun rememberRootForkHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    groups: HostedGroups,
    session: SessionState,
    navigation: MobileNavigation,
    turnRuntime: RootTurnRuntime,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
): RootForkHost {
    val state = identity.state
    val api = identity.api
    val profiles = workspace.profiles
    val access = workspace.access
    val taskAccess = workspace.taskAccess
    val persistence = workspace.persistence
    val directoryOwner = directory.directoryOwner
    val libraryRoute = access.nextRoute().takeIf(access::canDisplayProfile)
    var branchCount by remember(state, state.authGeneration) { mutableIntStateOf(0) }
    LaunchedEffect(
        state.logged,
        state.authGeneration,
        libraryRoute,
        profiles.directoryVerified,
        profiles.directoryDenied,
    ) {
        if (!state.logged || !access.canDisplayProfile(libraryRoute)) {
            branchCount = 0
            return@LaunchedEffect
        }
        val store = ParallelStore(identity.branchPrefs(libraryRoute))
        ParallelStore.changes.collect {
            branchCount =
                withContext(Dispatchers.IO) {
                    runCatching { store.list().size }.getOrDefault(0)
                }
        }
    }
    val forkClicks = remember(state, state.authGeneration) { ForkClickWindow() }
    val forkAction =
        remember(identity.prefs, session, state.authGeneration) {
            DirectForkAction(
                ParallelStore(identity.branchPrefs(session.botProfile)),
                api.parallelBackend(api.nativeGateway.forSession(session.botProfile)),
                forkClicks,
            )
        }
    DisposableEffect(forkAction) { onDispose { forkAction.leave() } }
    val forkContext = resolveForkContext(session, directory.environment.forkLinks)
    val forkState = rememberQuestionForkState(forkAction, taskAccess, session.historySessionId)
    val planSubmitter =
        remember(
            state,
            profiles,
            taskAccess,
            directoryOwner.directoryRouter,
            persistence,
            api,
            identity.accountKey,
            turnRuntime.orchestrator,
        ) {
            createParallelPlanSubmitter(
                identity = identity,
                workspace = workspace,
                directoryOwner = directoryOwner,
                startNative = { target, text, key ->
                    turnRuntime.commands.sendPlainText(target, text, key)
                },
            )
        }
    val coordinator =
        rememberRootForkAndInquiryCoordinator(
            identity = identity,
            workspace = workspace,
            groups = groups,
            session = session,
            navigation = navigation,
            forkAction = forkAction,
            forkState = forkState,
            forkContext = forkContext,
            sessionOpener = sessionOpener,
            revealDestinationChat = revealDestinationChat,
        )
    return RootForkHost(
        branchCount = branchCount,
        forkAction = forkAction,
        forkContext = forkContext,
        planSubmitter = planSubmitter,
        coordinator = coordinator,
    )
}
