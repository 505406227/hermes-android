package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

@Stable
internal class RootChatChoicesState {
    var choiceRecheck by mutableIntStateOf(0)
        private set

    fun recheckChoice() {
        choiceRecheck++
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
        confirmation != null &&
        choices.parameterMenu == SessionMenu.Models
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
