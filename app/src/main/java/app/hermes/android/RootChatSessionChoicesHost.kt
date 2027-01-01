package app.hermes.android

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class ExplicitControlAttach(
    val profile: String,
    val sessionId: String,
    val routeEpoch: Long,
)

internal fun pendingChoiceRecheckDelayMs(review: ChoiceReview): Long = if (review == ChoiceReview.Waiting) 900L else 250L

internal fun shouldRecheckPendingChoice(
    canReadSessionControls: Boolean,
    applyingChoice: Boolean,
    pendingChoice: DeferredChoice?,
    liveFinished: Boolean?,
): Boolean =
    canReadSessionControls &&
        !applyingChoice &&
        pendingChoice != null &&
        pendingChoice.review != ChoiceReview.Different &&
        liveFinished != false

internal fun consumeAndEvaluateExplicitAttach(
    choicesState: RootChatChoicesState,
    canReadSessionControls: Boolean,
    profile: String?,
    sessionId: String?,
    routeEpoch: Long,
    queueEmpty: Boolean,
): Boolean {
    // Always drain the pending attach marker even when reads are currently blocked,
    // so regaining access never attaches a stale explicit request unexpectedly.
    val pendingAttach = choicesState.consumeExplicitAttach()
    if (!canReadSessionControls || profile == null || sessionId.isNullOrBlank()) return false
    return pendingAttach != null &&
        pendingAttach.profile == profile &&
        pendingAttach.sessionId == sessionId &&
        pendingAttach.routeEpoch == routeEpoch &&
        queueEmpty
}

@Stable
internal class RootChatChoicesState {
    var choiceRecheck by mutableIntStateOf(0)
        private set

    var explicitAttach: ExplicitControlAttach? = null
        private set

    fun recheckChoice() {
        choiceRecheck++
    }

    fun requestExplicitControlAttach(
        session: SessionState,
        profile: String,
        routeEpoch: Long,
    ) {
        val currentSid = session.sessionId?.takeIf(String::isNotBlank) ?: return
        if (session.queue.entries.isEmpty()) {
            explicitAttach = ExplicitControlAttach(profile, currentSid, routeEpoch)
        }
    }

    fun consumeExplicitAttach(): ExplicitControlAttach? {
        val pending = explicitAttach
        explicitAttach = null
        return pending
    }
}

@Composable
internal fun rememberRootChatChoicesState(
    session: SessionState,
    authGeneration: Int,
): RootChatChoicesState =
    remember(session, authGeneration) {
        RootChatChoicesState()
    }

@Composable
internal fun ForegroundCapabilityRefreshEffect(
    lifecycle: Lifecycle,
    logged: Boolean,
    authGeneration: Int,
    activeChatProfile: String?,
    showSessionHistory: Boolean,
    directoryVerified: Boolean,
    networkRevision: Int,
    chatConnection: Long?,
    refreshCapabilities: (String, Boolean) -> Unit,
) {
    val foreground by lifecycle.currentStateFlow.collectAsState()
    val started = foreground.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(
        logged,
        authGeneration,
        activeChatProfile,
        showSessionHistory,
        directoryVerified,
        networkRevision,
        chatConnection,
        started,
    ) {
        if (!logged || !showSessionHistory || activeChatProfile == null) return@LaunchedEffect
        if (started) {
            refreshCapabilities(activeChatProfile, false)
        }
    }
}

@Stable
internal class RootChatControlSync(
    val canReadSessionControls: Boolean,
    val pendingChoice: DeferredChoice?,
    val requestExplicitControlAttach: (String) -> Unit,
    val recheckModelChoices: (String, Int) -> Unit,
)

@Composable
internal fun rememberRootChatControlSync(
    choicesState: RootChatChoicesState,
    state: ChatState,
    session: SessionState,
    activeChatProfile: String?,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    networkRevision: Int,
    chatConnection: Long?,
    capabilitySnapshots: Map<String, ProfileCapabilitySnapshot>,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    scope: CoroutineScope,
    resources: () -> Resources,
    access: RootSessionAccessPolicy,
    refreshCapabilities: (String, Boolean, Boolean) -> Unit,
    handle401: (Int) -> Unit,
): RootChatControlSync {
    val canReadSessionControls =
        state.logged &&
            showVerifiedHistory &&
            currentRoom == null &&
            !session.directoryViewOnly &&
            !access.isSessionDenied(session) &&
            access.canChat(activeChatProfile)

    fun requestExplicitControlAttach(profile: String) {
        choicesState.requestExplicitControlAttach(session, profile, taskAccess.routeEpoch)
    }

    // Capability reads require a verified directory. A manual retry while the roster
    // is stale must reach that prerequisite first, without resuming a model change.
    fun recheckModelChoices(
        profile: String,
        auth: Int,
    ) {
        val grant = profiles.avatarGrant(profile)

        fun sameSession() =
            state.logged &&
                state.authGeneration == auth &&
                state.current === session &&
                (session.botProfile ?: profiles.directory?.defaultProfile) == profile &&
                !access.isSessionDenied(session)

        fun refresh() {
            if (!sameSession() || !profiles.canStartChat(profile) || profiles.avatarGrant(profile) != grant) return
            sprint.parameterErrors.remove(session.key)
            refreshCapabilities(profile, false, true)
            requestExplicitControlAttach(profile)
            choicesState.recheckChoice()
        }
        if (!sameSession()) return
        if (profiles.directoryVerified) {
            refresh()
            return
        }
        val owner = sprint.modelAccess(profile, auth, profiles, grant, handle401)
        scope.launch {
            try {
                owner.recheck()
                if (owner.permission == ModelPermission.Current) refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (sameSession() && owner.permission != ModelPermission.Revoked) {
                    val problem =
                        providerOperationProblem(
                            failure,
                            "暂时无法核对 Bot 权限。请重试。",
                            resources(),
                        )
                    if (session.sessionId == null) {
                        session.feedback.report(SessionIssue.FirstTurn, problem)
                    } else {
                        sprint.parameterErrors[session.key] = problem
                    }
                }
            } finally {
                owner.retire()
            }
        }
    }

    val pendingChoice = sprint.deferredHints[session.key]
    val applyingChoice = sprint.sessionParameters[session.key]?.applying == true
    LaunchedEffect(session, pendingChoice, session.live?.finished, canReadSessionControls, applyingChoice) {
        if (!shouldRecheckPendingChoice(
                canReadSessionControls,
                applyingChoice,
                pendingChoice,
                session.live?.finished,
            )
        ) {
            return@LaunchedEffect
        }
        val currentPending = pendingChoice ?: return@LaunchedEffect
        // Completion and the owner's next-turn commit can cross. This is a read only.
        delay(pendingChoiceRecheckDelayMs(currentPending.review))
        if (sprint.deferredHints[session.key] == currentPending) choicesState.recheckChoice()
    }
    LaunchedEffect(
        state.authGeneration,
        session.key,
        session.sessionId,
        session.live?.finished,
        activeChatProfile,
        canReadSessionControls,
        networkRevision,
        chatConnection,
        choicesState.choiceRecheck,
    ) {
        val allowAttachNow =
            consumeAndEvaluateExplicitAttach(
                choicesState = choicesState,
                canReadSessionControls = canReadSessionControls,
                profile = activeChatProfile,
                sessionId = session.sessionId,
                routeEpoch = taskAccess.routeEpoch,
                queueEmpty = session.queue.entries.isEmpty(),
            )
        if (!canReadSessionControls) return@LaunchedEffect
        val profile = activeChatProfile ?: return@LaunchedEffect
        val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val details = profiles.details[profile]
        val runtimeSummary = capabilitySnapshots[profile]?.runtimeSummary
        val fallbackProvider = details?.provider.orEmpty()
        val fallbackModel = details?.model?.takeIf { it.isNotBlank() } ?: runtimeSummary?.model.orEmpty()
        val visibleIds =
            (
                state.directory
                    .sessions()
                    .filter { it.sessionId.sessionProfile() == profile }
                    .mapTo(mutableSetOf()) { it.storedSessionId.rawSessionId() } +
                    sid
            ).filterNot { taskAccess.sessionHidden(profile, it) }.toSet()
        sprint.refreshSessionControls(
            session = session,
            profile = profile,
            fallbackProvider = fallbackProvider,
            fallbackModel = fallbackModel,
            aliases = access.sessionAliases(profile, sid),
            authorizedProfiles = access.verifiedRoutes.toSet(),
            visibleSessionIds = visibleIds,
            authGen = state.authGeneration,
            allowAttach = allowAttachNow,
            onUnauthorized = handle401,
            stillVisible = { state.current === session && access.canChat(profile) && !access.isSessionDenied(session) },
        )
    }
    return RootChatControlSync(
        canReadSessionControls = canReadSessionControls,
        pendingChoice = pendingChoice,
        requestExplicitControlAttach = ::requestExplicitControlAttach,
        recheckModelChoices = ::recheckModelChoices,
    )
}

internal class RootChatChoicesHandle(
    val sessionChoices: SessionChoiceControls?,
    val openModelParameters: (() -> Unit)?,
    val openContextUsage: (() -> Unit)?,
    val compactActiveSession: (() -> Unit)?,
    val reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    val recheckChoice: () -> Unit,
    val parameterMenu: SessionMenu?,
    val dismissParameterMenu: () -> Unit,
)

@Composable
internal fun rememberRootChatSessionChoicesHost(
    choicesState: RootChatChoicesState,
    state: ChatState,
    session: SessionState,
    activeChatProfile: String?,
    uiAuth: Int,
    minimal: Boolean,
    authority: ChatSessionAuthoritySnapshot,
    isInGroupRoom: Boolean,
    showVerifiedHistory: Boolean,
    activeRuntimeIssue: ControlIssue?,
    pendingChoice: DeferredChoice?,
    networkRevision: Int,
    features: HermesFeatures,
    sprint: SprintWorkspaceController,
    profiles: BotProfileStore,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    navigation: MobileNavigation,
    historyLoader: SessionHistoryLoader,
    directoryPolling: DirectoryPolling,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    recheckModelChoices: (String, Int) -> Unit,
    requestExplicitControlAttach: (String) -> Unit,
    handle401: (Int) -> Unit,
): RootChatChoicesHandle =
    rememberRootChatSessionChoicesHost(
        choicesState = choicesState,
        state = state,
        session = session,
        activeChatProfile = activeChatProfile,
        uiAuth = uiAuth,
        minimal = minimal,
        isPrivateAuthority = authority.isPrivateAuthority,
        isInGroupRoom = isInGroupRoom,
        showVerifiedHistory = showVerifiedHistory,
        modelGrant = authority.modelGrant,
        modelRouteIssue = authority.modelRouteIssue,
        activeRuntimeIssue = activeRuntimeIssue,
        activeChatRuntimeSummary = authority.activeChatRuntimeSummary,
        activeChoiceAvailability = authority.activeChoiceAvailability,
        activeParamState = authority.activeParamState,
        activeContextSummary = authority.activeContextSummary,
        readableCatalog = authority.readableCatalog,
        lastKnownModel = authority.lastKnownModel,
        activeRouteLoading = authority.activeRouteLoading,
        pendingChoice = pendingChoice,
        networkRevision = networkRevision,
        features = features,
        sprint = sprint,
        profiles = profiles,
        parity = parity,
        taskAccess = taskAccess,
        botPreferences = botPreferences,
        navigation = navigation,
        historyLoader = historyLoader,
        directoryPolling = directoryPolling,
        canChat = canChat,
        isSessionDenied = isSessionDenied,
        recheckModelChoices = recheckModelChoices,
        requestExplicitControlAttach = requestExplicitControlAttach,
        handle401 = handle401,
    )

@Composable
internal fun RootContextUsageDialogHost(
    sprint: SprintWorkspaceController,
    session: SessionState,
    activeContextSummary: SessionContextSummary?,
    minimal: Boolean,
) {
    if (sprint.contextSessionKey == session.key && activeContextSummary != null && !minimal) {
        ContextUsageDialog(
            summary = activeContextSummary,
            onDismiss = { sprint.contextSessionKey = null },
        )
    }
}

@Composable
internal fun rememberRootChatSessionChoicesHost(
    choicesState: RootChatChoicesState,
    state: ChatState,
    session: SessionState,
    activeChatProfile: String?,
    uiAuth: Int,
    minimal: Boolean,
    isPrivateAuthority: Boolean,
    isInGroupRoom: Boolean,
    showVerifiedHistory: Boolean,
    modelGrant: Long?,
    modelRouteIssue: ControlIssue?,
    activeRuntimeIssue: ControlIssue?,
    activeChatRuntimeSummary: RuntimeSummary?,
    activeChoiceAvailability: ChoiceAvailability,
    activeParamState: SessionParameterState?,
    activeContextSummary: SessionContextSummary?,
    readableCatalog: ModelCatalogSnapshot?,
    lastKnownModel: LastKnownModelSnapshot?,
    activeRouteLoading: Boolean,
    pendingChoice: DeferredChoice?,
    networkRevision: Int,
    features: HermesFeatures,
    sprint: SprintWorkspaceController,
    profiles: BotProfileStore,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    navigation: MobileNavigation,
    historyLoader: SessionHistoryLoader,
    directoryPolling: DirectoryPolling,
    canChat: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    recheckModelChoices: (String, Int) -> Unit,
    requestExplicitControlAttach: (String) -> Unit,
    handle401: (Int) -> Unit,
): RootChatChoicesHandle {
    var parameterMenu by remember(session.key, activeChatProfile, modelGrant, uiAuth, minimal) {
        mutableStateOf<SessionMenu?>(null)
    }
    DisposableEffect(session.key, activeChatProfile, uiAuth, isPrivateAuthority, minimal) {
        onDispose {
            if (sprint.contextSessionKey == session.key) sprint.contextSessionKey = null
            if (sprint.pendingModelConfirmFor(session) != null) sprint.clearPendingModelConfirm()
        }
    }
    val openModelParameters: (() -> Unit)? =
        if (!minimal &&
            activeParamState?.canSwitchModel == true &&
            activeChatProfile != null &&
            session.sessionId != null
        ) {
            {
                sprint.parameterErrors.remove(session.key)
                parameterMenu = SessionMenu.Models
            }
        } else {
            null
        }
    val openContextUsage: (() -> Unit)? =
        if (!minimal &&
            activeContextSummary != null &&
            activeChatProfile != null &&
            session.sessionId != null
        ) {
            {
                sprint.contextSessionKey = session.key
                sprint.refreshContextSummary(session, activeChatProfile, uiAuth, handle401)
            }
        } else {
            null
        }
    val toggleFastMode: (() -> Unit)? =
        if (!minimal &&
            isPrivateAuthority &&
            activeChatProfile != null &&
            activeParamState?.canToggleFast == true
        ) {
            {
                val currentlyFast = activeParamState.serviceTier.equals("fast", ignoreCase = true)
                sprint.toggleFastMode(
                    session = session,
                    profile = activeChatProfile,
                    enable = !currentlyFast,
                    authGen = uiAuth,
                    onHint = { session.queueNotice = it },
                    onUnauthorized = handle401,
                )
            }
        } else {
            null
        }
    val compactActiveSession: (() -> Unit)? =
        if (!minimal &&
            isPrivateAuthority &&
            activeChatProfile != null &&
            session.sessionId != null &&
            activeParamState?.visible == true &&
            activeContextSummary != null
        ) {
            {
                sprint.compactSession(
                    session = session,
                    profile = activeChatProfile,
                    authGen = uiAuth,
                    onSuccess = {
                        historyLoader.requestSessionHistory(session, force = true)
                        directoryPolling.changed(activeChatProfile)
                        sprint.refreshContextSummary(session, activeChatProfile, uiAuth, handle401)
                    },
                    onHint = { session.queueNotice = it },
                    onUnauthorized = handle401,
                )
            }
        } else {
            null
        }
    val controlRoute = taskAccess.routeEpoch
    val controlTarget = taskAccess.locate(session)
    val reviewSessionControl =
        rememberSessionControlReview(
            session = session,
            auth = uiAuth,
            route = controlRoute,
            parameters = { sprint.sessionParameters[session.key] },
            authorized = {
                activeChatProfile != null &&
                    state.current === session &&
                    state.logged &&
                    state.authGeneration == uiAuth &&
                    taskAccess.routeEpoch == controlRoute &&
                    taskAccess.actionable(controlTarget) === session &&
                    botPreferences.activeMode != UsageMode.Minimal &&
                    navigation.page == HomePage.Chat &&
                    canChat(activeChatProfile) &&
                    session.controlsAvailable(activeChatProfile) &&
                    sprint.compactingSessionKey == null &&
                    !isSessionDenied(session)
            },
            toggleFast = toggleFastMode,
            compact = compactActiveSession,
        )
    val sessionChoices =
        if (!minimal &&
            activeChatProfile != null &&
            session.sessionId == null &&
            !isInGroupRoom &&
            showVerifiedHistory
        ) {
            rememberFirstTurnChoices(
                state,
                session,
                activeChatProfile,
                isPrivateAuthority || readableCatalog != null,
                activeChatRuntimeSummary,
                sprint,
                features,
                profiles,
                uiAuth,
                networkRevision,
                handle401,
                issue = modelRouteIssue ?: activeRuntimeIssue,
                recheck = { recheckModelChoices(activeChatProfile, uiAuth) },
                optimisticSnapshot = lastKnownModel,
                routeLoading = activeRouteLoading,
            )
        } else if (!minimal &&
            activeChatProfile != null &&
            activeParamState?.visible == true
        ) {
            val knownParams =
                sprint.sessionParameters[session.key]?.takeIf {
                    isPrivateAuthority || readableCatalog != null
                }
            val hydratingSessionChoices =
                resolveExistingChatHydrating(
                    hasKnownParams = knownParams != null,
                    hasCatalog = readableCatalog != null,
                    availability = activeChoiceAvailability,
                )
            SessionChoiceControls(
                state = activeParamState,
                preferences = sprint.modelSettings(session, activeChatProfile),
                menu = parameterMenu,
                catalog = readableCatalog,
                localLibrary =
                    if (parameterMenu == SessionMenu.Models && readableCatalog != null) {
                        sprint.modelLibrary(activeChatProfile, uiAuth)
                    } else {
                        null
                    },
                catalogWatch =
                    if (parameterMenu == SessionMenu.Models && activeParamState.canSwitchModel) {
                        sprint.modelCatalogWatch(activeChatProfile, uiAuth, features, handle401)
                    } else {
                        null
                    },
                summary = activeContextSummary,
                busy = !session.choiceAvailable(activeChatProfile),
                compacting = sprint.compactingSessionKey == session.key,
                loading = sprint.modelCatalogLoading[activeChatProfile] == true,
                hydrating = hydratingSessionChoices,
                error =
                    sprint.parameterErrors[session.key]
                        ?: sprint.modelCatalogErrors[activeChatProfile],
                pending = pendingChoice?.takeIf { isPrivateAuthority },
                recheck = {
                    recheckModelChoices(activeChatProfile, uiAuth)
                    if (state.logged &&
                        state.authGeneration == uiAuth &&
                        state.current === session &&
                        (session.botProfile ?: profiles.directory?.defaultProfile) == activeChatProfile &&
                        !isSessionDenied(session) &&
                        modelRouteIssue == null &&
                        profiles.directoryVerified &&
                        canChat(activeChatProfile)
                    ) {
                        sprint.loadModelCatalog(
                            activeChatProfile,
                            uiAuth,
                            force = true,
                            onUnauthorized = handle401,
                        )
                    }
                },
                notice = sprint.parameterErrors[session.key],
                checkChoice = {
                    requestExplicitControlAttach(activeChatProfile)
                    choicesState.recheckChoice()
                },
                confirmation = sprint.pendingModelConfirmFor(session),
                open = { target ->
                    sprint.parameterErrors.remove(session.key)
                    when (target) {
                        SessionMenu.Models -> {
                            if (openModelParameters != null) {
                                openModelParameters()
                            } else if (readableCatalog != null) {
                                parameterMenu = SessionMenu.Models
                            }
                        }
                        SessionMenu.Reasoning -> {
                            parameterMenu = target
                            if (activeParamState.reasoningEffort == null) {
                                requestExplicitControlAttach(activeChatProfile)
                                choicesState.recheckChoice()
                            }
                        }
                        SessionMenu.Usage -> {
                            parameterMenu = target
                            sprint.refreshContextSummary(session, activeChatProfile, uiAuth, handle401)
                        }
                    }
                },
                retry = {
                    sprint.loadModelCatalog(
                        activeChatProfile,
                        uiAuth,
                        force = true,
                        onUnauthorized = handle401,
                    )
                },
                dismiss = { parameterMenu = null },
                selectModel = { provider, model ->
                    sprint.selectSessionModel(
                        session,
                        activeChatProfile,
                        provider,
                        model,
                        uiAuth,
                        handle401,
                    )
                },
                selectEffort = { level ->
                    sprint.selectSessionReasoning(
                        session,
                        activeChatProfile,
                        level,
                        uiAuth,
                        handle401,
                    )
                },
                toggleFast =
                    if (toggleFastMode != null && session.controlsAvailable(activeChatProfile)) {
                        {
                            parameterMenu = null
                            reviewSessionControl(SlashCommandId.Fast, null)
                        }
                    } else {
                        null
                    },
            )
        } else {
            null
        }
    BindSessionModelCommands(parity, state, session, activeChatProfile, profiles, sessionChoices, uiAuth)
    return RootChatChoicesHandle(
        sessionChoices = sessionChoices,
        openModelParameters = openModelParameters,
        openContextUsage = openContextUsage,
        compactActiveSession = compactActiveSession,
        reviewSessionControl = reviewSessionControl,
        recheckChoice = choicesState::recheckChoice,
        parameterMenu = parameterMenu,
        dismissParameterMenu = { parameterMenu = null },
    )
}

@Composable
internal fun RootChatModelConfirmationHost(
    activeChatProfile: String?,
    choices: RootChatChoicesHandle,
    session: SessionState,
    sprint: SprintWorkspaceController,
    uiAuth: Int,
    handle401: (Int) -> Unit,
) {
    val confirmation = choices.sessionChoices?.confirmation
    val choiceState = choices.sessionChoices?.state
    if (activeChatProfile != null &&
        choiceState != null &&
        confirmation != null
    ) {
        SessionModelConfirmation(
            state = choiceState,
            pendingConfirmation = confirmation,
            onConfirmModelSwitch = { pending ->
                sprint.confirmSessionModel(
                    session,
                    activeChatProfile,
                    pending,
                    uiAuth,
                    handle401,
                )
            },
            onDismissConfirmation = {
                sprint.clearPendingModelConfirm()
                choices.dismissParameterMenu()
            },
        )
    }
}
