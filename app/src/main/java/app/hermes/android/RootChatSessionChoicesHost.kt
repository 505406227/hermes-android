package app.hermes.android

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Stable
internal interface ChatSessionControlPort {
    val state: ChatState
    val scope: CoroutineScope
    val profiles: BotProfileStore
    val sprint: SprintWorkspaceController
    val taskAccess: TaskAccess
    val access: RootSessionAccessPolicy
    val botPreferences: BotProfilePreferences
    val chatContracts: Map<String, NativeChatContract>
    val capabilitySnapshots: Map<String, ProfileCapabilitySnapshot>
    val networkOnline: Boolean
    val networkRestricted: Boolean
    val networkRevision: Int

    fun refreshCapabilities(
        targetProfile: String?,
        includeDetails: Boolean,
        manual: Boolean = false,
    )

    fun requestSessionHistory(
        session: SessionState,
        force: Boolean = false,
    )

    fun notifyDirectoryChanged(profile: String? = null)

    fun historyFingerprint(key: String): TranscriptFingerprint

    fun hermesFeatures(): HermesFeatures

    fun onUnauthorized(authGen: Int)
}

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

@Stable
internal class RootChatControlSync(
    val choicesState: RootChatChoicesState,
    val canReadSessionControls: Boolean,
    val pendingChoice: DeferredChoice?,
    val requestExplicitControlAttach: (String) -> Unit,
    val recheckModelChoices: (String, Int) -> Unit,
)

@Composable
internal fun rememberRootChatControlSync(
    lifecycle: Lifecycle,
    port: ChatSessionControlPort,
    directoryOwner: SessionDirectoryObservationOwner,
    session: SessionState,
    activeChatProfile: String?,
    currentRoom: HostedGroupRoom?,
    showSessionHistory: Boolean,
    showVerifiedHistory: Boolean,
    chatConnection: Long?,
    resources: () -> Resources,
): RootChatControlSync {
    val state = port.state
    val networkRevision = port.networkRevision
    val capabilitySnapshots = port.capabilitySnapshots
    val profiles = port.profiles
    val sprint = port.sprint
    val taskAccess = port.taskAccess
    val scope = port.scope
    val access = port.access
    val handle401 = port::onUnauthorized
    val choicesState =
        remember(session, state.authGeneration) {
            RootChatChoicesState()
        }
    val foreground by lifecycle.currentStateFlow.collectAsState()
    val started = foreground.isAtLeast(Lifecycle.State.STARTED)
    val logged = state.logged
    val authGeneration = state.authGeneration
    val directoryVerified = profiles.directoryVerified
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
            directoryOwner.refreshCapabilities(activeChatProfile, includeDetails = false)
        }
    }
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
            port.refreshCapabilities(profile, includeDetails = false, manual = true)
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
    val currentRequestExplicitControlAttach by rememberUpdatedState(::requestExplicitControlAttach)
    val currentRecheckModelChoices by rememberUpdatedState(::recheckModelChoices)
    return remember(choicesState, canReadSessionControls, pendingChoice) {
        RootChatControlSync(
            choicesState = choicesState,
            canReadSessionControls = canReadSessionControls,
            pendingChoice = pendingChoice,
            requestExplicitControlAttach = { profile -> currentRequestExplicitControlAttach(profile) },
            recheckModelChoices = { profile, auth -> currentRecheckModelChoices(profile, auth) },
        )
    }
}

internal class RootChatChoicesHandle(
    val sessionChoices: SessionChoiceControls?,
    val openModelParameters: (() -> Unit)?,
    val openContextUsage: (() -> Unit)?,
    val compactActiveSession: (() -> Unit)?,
    val reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    val dismissParameterMenu: () -> Unit,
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
    chatPrep: RootActiveChatPrep,
    port: ChatSessionControlPort,
    homeNav: RootHomeNavigationOwner,
): RootChatChoicesHandle {
    val target = chatPrep.target
    val controlSync = chatPrep.controlSync
    val authority = chatPrep.authority
    val parity = homeNav.parity
    val navigation = homeNav.navigation
    val choicesState = controlSync.choicesState
    val state = port.state
    val activeRuntimeIssue = target.profile?.let { port.capabilitySnapshots[it]?.runtimeIssue }
    val pendingChoice = controlSync.pendingChoice
    val networkRevision = port.networkRevision
    val features = port.hermesFeatures()
    val sprint = port.sprint
    val profiles = port.profiles
    val taskAccess = port.taskAccess
    val botPreferences = port.botPreferences
    val recheckModelChoices = controlSync.recheckModelChoices
    val requestExplicitControlAttach = controlSync.requestExplicitControlAttach
    val handle401 = port::onUnauthorized
    val session = target.session
    val activeChatProfile = target.profile
    val uiAuth = target.capturedAuth
    val minimal = target.minimal
    val isInGroupRoom = target.room != null
    val showVerifiedHistory = target.showVerifiedHistory
    val isPrivateAuthority = authority.isPrivateAuthority
    val modelGrant = authority.modelGrant
    val modelRouteIssue = authority.modelRouteIssue
    val activeChatRuntimeSummary = authority.activeChatRuntimeSummary
    val activeChoiceAvailability = authority.activeChoiceAvailability
    val activeParamState = authority.activeParamState
    val activeContextSummary = authority.activeContextSummary
    val readableCatalog = authority.readableCatalog
    val lastKnownModel = authority.lastKnownModel
    val activeRouteLoading = authority.activeRouteLoading
    val parameterMenuState =
        remember(session.key, activeChatProfile, modelGrant, uiAuth, minimal) {
            SessionParameterMenuState()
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
                parameterMenuState.openModels()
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
                        port.requestSessionHistory(session, force = true)
                        port.notifyDirectoryChanged(activeChatProfile)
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
                    target.isCurrent() &&
                    taskAccess.routeEpoch == controlRoute &&
                    taskAccess.actionable(controlTarget) === session &&
                    botPreferences.activeMode != UsageMode.Minimal &&
                    navigation.page == HomePage.Chat &&
                    target.canChatNow(activeChatProfile) &&
                    session.controlsAvailable(activeChatProfile) &&
                    sprint.compactingSessionKey == null &&
                    !target.isDeniedNow(session)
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
                menu = parameterMenuState.activeMenu,
                catalog = readableCatalog,
                localLibrary =
                    if (parameterMenuState.activeMenu == SessionMenu.Models && readableCatalog != null) {
                        sprint.modelLibrary(activeChatProfile, uiAuth)
                    } else {
                        null
                    },
                catalogWatch =
                    if (parameterMenuState.activeMenu == SessionMenu.Models && activeParamState.canSwitchModel) {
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
                    if (target.isCurrent() &&
                        (session.botProfile ?: profiles.directory?.defaultProfile) == activeChatProfile &&
                        !target.isDeniedNow(session) &&
                        modelRouteIssue == null &&
                        profiles.directoryVerified &&
                        target.canChatNow(activeChatProfile)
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
                open = { menu ->
                    sprint.parameterErrors.remove(session.key)
                    when (menu) {
                        SessionMenu.Models -> {
                            if (openModelParameters != null) {
                                openModelParameters()
                            } else if (readableCatalog != null) {
                                parameterMenuState.openModels()
                            }
                        }
                        SessionMenu.Reasoning -> {
                            parameterMenuState.openReasoning()
                            if (activeParamState.reasoningEffort == null) {
                                requestExplicitControlAttach(activeChatProfile)
                                choicesState.recheckChoice()
                            }
                        }
                        SessionMenu.Usage -> {
                            parameterMenuState.openContextUsage()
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
                dismiss = parameterMenuState::dismiss,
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
                            parameterMenuState.dismiss()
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
        dismissParameterMenu = parameterMenuState::dismiss,
    )
}

@Composable
internal fun ChatSessionChoicesOverlaysHost(
    target: ActiveChatSessionTarget,
    port: ChatSessionControlPort,
    choices: RootChatChoicesHandle,
    authority: ChatSessionAuthoritySnapshot,
) {
    RootChatModelConfirmationHost(
        activeChatProfile = target.profile,
        choices = choices,
        session = target.session,
        sprint = port.sprint,
        uiAuth = target.capturedAuth,
        handle401 = port::onUnauthorized,
    )
    RootContextUsageDialogHost(
        sprint = port.sprint,
        session = target.session,
        activeContextSummary = authority.activeContextSummary,
        minimal = target.minimal,
    )
}

internal fun buildChatStatusAndControlsSlice(
    target: ActiveChatSessionTarget,
    port: ChatSessionControlPort,
    choices: RootChatChoicesHandle,
    authority: ChatSessionAuthoritySnapshot,
    sidePanel: ChatPanelMotion?,
    parity: ParityRootState,
    liveMetrics: SessionLiveMetrics,
): ChatStatusAndControlsSlice =
    ChatStatusAndControlsSlice(
        sidePanel = sidePanel,
        contextSummary = authority.activeContextSummary,
        onOpenContextUsage = choices.openContextUsage,
        sessionChoices = choices.sessionChoices,
        onOpenModelParameters = choices.openModelParameters,
        statusBarConfig = parity.activeChatStatusBarConfig,
        liveMetrics = liveMetrics,
        onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
        compactingContext = port.sprint.compactingSessionKey == target.session.key,
    )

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
