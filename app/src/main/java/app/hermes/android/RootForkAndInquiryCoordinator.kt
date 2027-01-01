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
    runtime: RootAccountRuntime,
    session: SessionState,
    navigation: MobileNavigation,
    forkAction: DirectForkAction,
    forkState: QuestionForkState,
    forkContext: String?,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
    handle401: (Int) -> Unit,
): RootForkAndInquiryCoordinator {
    val minimal = runtime.minimal

    fun createFork(
        message: ChatMsg,
        initialDraft: String?,
        permitted: () -> Boolean,
    ) {
        val auth = runtime.state.authGeneration
        val edit = session.rewrite?.takeIf { it.message == message && initialDraft != null }
        if (!permitted()) {
            session.queueNotice = "原会话或连接已变化。请重新选择。"
            return
        }
        forkAction.start(
            runtime.state.appScope,
            ForkSource(session, message),
            canNavigate = {
                permitted() &&
                    runtime.state.logged &&
                    runtime.state.authGeneration == auth &&
                    runtime.state.current === session &&
                    navigation.workspace == null &&
                    navigation.page == HomePage.Chat
            },
            onOpen = openFork@{ destination ->
                val id = destination.child
                val owner = session.botProfile
                if (owner == null || runtime.taskAccess.sessionHidden(owner, id) || !permitted()) {
                    runtime.state.hint = "已停止切换。请在原会话中核对分支。"
                    return@openFork false
                }
                val child =
                    runtime.state.sessions.values.firstOrNull {
                        it.botProfile == session.botProfile &&
                            (it.sessionId == id || it.storedSessionId == id)
                    }
                        ?: runtime.state.trackSession(id, session.botProfile, exactSlotOnly = true).also {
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
                            !runtime.taskAccess.sessionHidden(owner, id) &&
                            (cleanDraft == null || target.acceptsForkDraft())
                    }
                if (opened && edit != null && session.rewrite === edit && edit.editor.text.toString() == cleanDraft) {
                    session.finishRewrite(edit, handedOff = true)
                } else if (!opened && runtime.state.current === session) {
                    runtime.state.hint = "分支已创建。草稿保留在原会话，请在对话列表中核对。"
                }
                opened
            },
            onFailure = { error ->
                if (runtime.state.logged && runtime.state.authGeneration == auth && runtime.state.current === session) {
                    if (error is ApiException && error.httpCode == 401) {
                        handle401(auth)
                    } else {
                        runtime.state.hint = parallelError(error)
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
        val owner = profile?.let(runtime.taskAccess::owner)
        val grant = runtime.taskAccess.routeEpoch
        val permitted = profile?.let { runtime.sprint.captureSessionRecheck(it, session.knownSessionKeys()) }
        val observed = session.appliedHistory

        fun current() =
            origin != null &&
                origin.belongsTo(session) &&
                origin.hasCandidate(session) &&
                profile != null &&
                owner != null &&
                runtime.state.current === session &&
                runtime.taskAccess.routeEpoch == grant &&
                permitted?.invoke() == true &&
                runtime.taskAccess.retains(owner, session.sessionId) &&
                runtime.taskAccess.retains(owner, session.historySessionId) &&
                runtime.access.canChat(profile) &&
                runtime.access.canEditTarget(session) &&
                isPrivateAuthorityContract(runtime.chatContracts[profile]) &&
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
        runtime.state.logged &&
            auth == runtime.state.authGeneration &&
            !minimal &&
            runtime.access.canChat(question.profile) &&
            !runtime.taskAccess.sessionHidden(question.profile, question.session) &&
            !runtime.workspaces.forProfile(question.profile).cannotReadRun(question.jobId, question.session) &&
            runtime.groups.roomForDraft(runtime.state.privateDraftSlot(question.profile)) == null

    fun openScheduledInquiry(
        question: ScheduledInquiry,
        auth: Int,
        returnTo: String?,
    ): Boolean {
        if (!canPrepareInquiry(question, auth)) return false
        val target = question.profile
        val editor = runtime.state.composerFor(target)
        if (runtime.groups.roomForDraft(editor.composerSlot) != null || !runtime.access.canEditTarget(editor)) return false
        val placement = editor.prepareInquiry(question, runtime.accountKey, runtime.prefs)
        if (placement == InquiryDestination.Unavailable) return false
        runtime.botPreferences.select(target)
        runtime.botPreferences.selectOrClear(target)
        runtime.state.nextBot = target
        runtime.state.openComposer()
        runtime.persistence.persist()
        runtime.wave2.closeSplit()
        revealDestinationChat()
        navigation.scheduleReturn = returnTo
        return true
    }

    fun insertConfirmedInquiry(
        request: ScheduledInquiry,
        uiAuth: Int,
    ) {
        insertConfirmedInquiryIfAllowed(
            state = runtime.state,
            session = session,
            request = request,
            uiAuth = uiAuth,
            accountKey = runtime.accountKey,
            prefs = runtime.prefs,
            canPrepareInquiry = ::canPrepareInquiry,
            onPersist = runtime.persistence::persist,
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
    runtime: RootAccountRuntime,
    session: SessionState,
    navigation: MobileNavigation,
    turnRuntime: RootTurnRuntime,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
    handle401: (Int) -> Unit,
): RootForkHost {
    val libraryRoute = runtime.access.nextRoute().takeIf(runtime.access::canDisplayProfile)
    var branchCount by remember(runtime.state, runtime.state.authGeneration) { mutableIntStateOf(0) }
    LaunchedEffect(
        runtime.state.logged,
        runtime.state.authGeneration,
        libraryRoute,
        runtime.profiles.directoryVerified,
        runtime.profiles.directoryDenied,
    ) {
        if (!runtime.state.logged || !runtime.access.canDisplayProfile(libraryRoute)) {
            branchCount = 0
            return@LaunchedEffect
        }
        val store = ParallelStore(runtime.branchPrefs(libraryRoute))
        ParallelStore.changes.collect {
            branchCount =
                withContext(Dispatchers.IO) {
                    runCatching { store.list().size }.getOrDefault(0)
                }
        }
    }
    val forkClicks = remember(runtime.state, runtime.state.authGeneration) { ForkClickWindow() }
    val forkAction =
        remember(runtime.prefs, session, runtime.state.authGeneration) {
            DirectForkAction(
                ParallelStore(runtime.branchPrefs(session.botProfile)),
                runtime.api.parallelBackend(runtime.api.nativeGateway.forSession(session.botProfile)),
                forkClicks,
            )
        }
    DisposableEffect(forkAction) { onDispose { forkAction.leave() } }
    val forkContext = resolveForkContext(session, runtime.forkLinks)
    val forkState = rememberQuestionForkState(forkAction, runtime.taskAccess, session.historySessionId)
    val planSubmitter =
        remember(
            runtime.state,
            runtime.profiles,
            runtime.taskAccess,
            runtime.directoryRouter,
            runtime.persistence,
            runtime.api,
            runtime.accountKey,
            turnRuntime.orchestrator,
        ) {
            createParallelPlanSubmitter(
                runtime = runtime,
                startNative = { target, text, key ->
                    turnRuntime.commands.sendPlainText(target, text, key)
                },
            )
        }
    val coordinator =
        rememberRootForkAndInquiryCoordinator(
            runtime = runtime,
            session = session,
            navigation = navigation,
            forkAction = forkAction,
            forkState = forkState,
            forkContext = forkContext,
            sessionOpener = sessionOpener,
            revealDestinationChat = revealDestinationChat,
            handle401 = handle401,
        )
    return RootForkHost(
        branchCount = branchCount,
        forkAction = forkAction,
        forkContext = forkContext,
        planSubmitter = planSubmitter,
        coordinator = coordinator,
    )
}
