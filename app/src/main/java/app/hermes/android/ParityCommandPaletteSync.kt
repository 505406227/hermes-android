package app.hermes.android

import android.app.Activity
import android.widget.Toast
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun resolveParityPageOwner(
    profile: String,
    api: Api,
    uiAuth: Int,
    taskAccess: TaskAccess,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
): TaskOwner? =
    if (!taskAccess.active || sprint.isDirectoryDenied(profile)) {
        null
    } else {
        taskOwner(api, uiAuth, profile, profiles, sprint)
    }

/**
 * Shared timeline-node merge used by both `CommandPaletteSheet` and `TopSearchDropdownPanel`
 * so both search surfaces stay synchronized without duplicating derivation logic.
 */
@Composable
internal fun rememberMergedTimelineNodes(
    timelineReading: TimelineReading,
    session: SessionState,
): List<ConversationTimelineNode> {
    val entries = timelineReading.index?.entries.orEmpty()
    val visible = if (timelineReading.current()) session.displayHistory else emptyList()
    val bookmarks = timelineReading.bookmarks
    return remember(visible, bookmarks, entries) {
        if (visible.isEmpty() && entries.isEmpty()) {
            emptyList()
        } else {
            mergeTimelineWithServerIndex(
                deriveLoadedTimelineNodes(visible, bookmarks),
                entries,
                bookmarks,
            )
        }
    }
}

internal fun refreshParityPalette(
    profile: String,
    includeProjects: Boolean,
    searchState: RootSearchNavigationState,
    directoryOwner: SessionDirectoryObservationOwner,
) {
    if (includeProjects) searchState.projectCatalog?.refresh()
    directoryOwner.refreshCapabilities(
        targetProfile = profile,
        includeDetails = true,
        manual = true,
        includeMemory = false,
    )
}

internal fun handlePaletteDraftAction(
    actor: TaskOwner,
    selectBot: Boolean,
    taskAccess: TaskAccess,
    scheduleNavigation: ScheduleNavigation,
    privateDraftRecipient: (String) -> PrivateDraftRecipient?,
    state: ChatState,
    persistence: WorkspacePersistenceCoordinator,
    canChat: (String?) -> Boolean,
    openBotDraft: (String, Int) -> Unit,
    revealDestinationChat: () -> Unit,
): String? {
    if (!taskAccess.retains(actor) || !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
        return "目标已变化。请先完成当前操作。"
    }
    val profile = actor.profile
    val recipient = privateDraftRecipient(profile) ?: return "请先处理该 Bot 的工作组草稿或检查权限。"
    if (selectBot) {
        if (!canChat(profile)) return "请先连接实例并刷新 Bot 列表。"
        openBotDraft(profile, actor.login)
    } else {
        val target =
            state.preparePrivateDraft(profile, recipient.binding.slot) {
                privateDraftRecipient(profile) == recipient
            } ?: return "无法打开原草稿。请重新选择。"
        state.openComposer()
        if (state.current !== target) return CHANGED_ROUTE_OWNER
        persistence.persist()
        revealDestinationChat()
    }
    return if (state.current === state.composer && state.current.botProfile == profile) {
        null
    } else {
        CHANGED_ROUTE_OWNER
    }
}

internal fun insertPaletteQuickCommand(
    location: TaskLocation,
    command: CommandPaletteTarget.RunQuickCommand,
    taskAccess: TaskAccess,
    parity: ParityRootState,
    state: ChatState,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    canEditTarget: (SessionState) -> Boolean,
    revealDestinationChat: () -> Unit,
): String? {
    val target = taskAccess.resolve(location) ?: return "对话已变化。请重新选择。"
    val caps = parity.chatCommands
    val spec = caps?.let { typedSlashCommand(command.command, it) }
    if (!command.insertOnly ||
        spec == null ||
        spec.id != command.slashId ||
        spec.issue != null ||
        target !== state.current ||
        !canEditTarget(target) ||
        target.input.isNotEmpty() ||
        target.draftAttachments.isNotEmpty() ||
        target.rewrite != null ||
        navigation.page != HomePage.Chat ||
        !scheduleNavigation.canLeaveWorkspace() ||
        !scheduleNavigation.canLeavePane()
    ) {
        return spec?.issueText ?: "请先处理当前草稿，再填入命令。"
    }
    if (!target.addPreparedDraft(spec.command, emptyList(), 0)) return "未能保存草稿。请检查存储后重试。"
    revealDestinationChat()
    return null
}

internal fun checkUpdatesFromPalette(
    activity: Activity,
    updatePanel: RootUpdatePanelState,
) {
    val updater = AndroidUpdates.get(activity)
    if (updater != null) {
        updatePanel.show()
    } else {
        Toast.makeText(activity, "当前版本无需应用内更新检查", Toast.LENGTH_SHORT).show()
    }
}

internal fun openPaletteWorkspace(
    profile: String?,
    primaryBot: String?,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    onHint: (String) -> Unit,
    workspace: (TaskOwner) -> HermesWorkspace.SidebarPage,
) {
    val owner = (profile ?: primaryBot)?.let(taskAccess::owner)
    if (owner == null) {
        onHint(CHANGED_ROUTE_OWNER)
    } else {
        navigation.showDetail(workspace(owner))
    }
}

internal fun openPaletteScheduledTasks(
    profile: String?,
    primaryBot: String?,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    onHint: (String) -> Unit,
) = openPaletteWorkspace(profile, primaryBot, taskAccess, navigation, onHint) { owner ->
    HermesWorkspace.Schedule(sourceProfile = owner.profile, requestedOwner = owner)
}

internal fun openPaletteLibrary(
    profile: String?,
    primaryBot: String?,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    onHint: (String) -> Unit,
) = openPaletteWorkspace(profile, primaryBot, taskAccess, navigation, onHint) { owner ->
    HermesWorkspace.Library(profile = owner.profile, requestedOwner = owner)
}

@Composable
internal fun RootParityAndDeepLinkTailHost(
    runtime: RootAccountRuntime,
    turnRuntime: RootTurnRuntime,
    activity: MainActivity,
    parity: ParityRootState,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    sessionNavigation: SessionNavigationCoordinator,
    searchState: RootSearchNavigationState,
    searchHost: RootSearchNavigationHost,
    drawer: DrawerState,
    updatePanel: RootUpdatePanelState,
    attachmentIntake: AttachmentIntake,
    webDraft: WebDraftDelivery?,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    noticeOpenings: NoticeOpenings,
    transcriptTools: TranscriptToolController,
    timelineReading: TimelineReading,
    forkCoordinator: RootForkAndInquiryCoordinator,
    batchAccess: SessionBatchAccess,
    homeNav: RootHomeNavigationOwner,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    revealQuestion: (TimelineLocation?) -> Unit,
    revealDestinationChat: () -> Unit,
    onSwitchServer: () -> Unit,
) {
    with(runtime) {
        val ctx = LocalContext.current

        fun localSnapshot(target: SessionState): UnreadSnapshot =
            resultAccess.localSnapshot(target, state, directoryRouter, access::canListSessions)

        fun openLocalEntry(entry: ConversationReads.Entry): Boolean = sessionNavigation.openLocalEntry(entry)

        fun openBotDraft(
            target: String,
            expectedAuth: Int,
        ) = sessionNavigation.openBotDraft(target, expectedAuth)

        val paletteRouter =
            RootPaletteRecordRouter(
                runtime = runtime,
                navigation = navigation,
                sessionNavigation = sessionNavigation,
                scheduleNavigation = scheduleNavigation,
                parity = parity,
                attachmentIntake = attachmentIntake,
                privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                localSnapshot = ::localSnapshot,
                revealDestinationChat = revealDestinationChat,
                searchState = searchState,
            )

        RootUpdateSheetOverlay(updatePanel)
        val parityContext = rememberParitySessionContext(runtime = runtime)
        val parityBot = parityContext.parityBot
        val parityBotLabel = parityContext.parityBotLabel
        val parityAuthBots = parityContext.parityAuthBots
        val localAgentProgressRuns = parityContext.localAgentProgressRuns
        val activeAccountIdentity = parityContext.activeAccountIdentity
        PhoneGrantLifecycleHost(
            runtime = runtime,
            parity = parity,
            activeGrantBot = parityBot,
            activeGrantBotLabel = parityBotLabel,
        )

        fun pageOwner(profile: String): TaskOwner? =
            resolveParityPageOwner(
                profile = profile,
                api = api,
                uiAuth = state.authGeneration,
                taskAccess = taskAccess,
                profiles = profiles,
                sprint = sprint,
            )

        fun pendingRoster(): Boolean =
            profiles.directory == null && !profiles.directoryDenied && !profiles.loginExpired && taskAccess.active
        val stopParityTurn: (TaskLocation) -> TaskReceipt = { location ->
            stopParityTurn(location, taskAccess, turnRuntime.commands::stop)
        }
        val openParitySession: (String, String) -> Unit = { prof, sid ->
            openParityVerifiedSession(
                profile = prof,
                sessionId = sid,
                taskAccess = taskAccess,
                sessionOpener = sessionNavigation,
                isSessionDenied = access::isSessionDenied,
                onHint = { state.hint = it },
            )
        }
        val handleParityTaskAction: (CommandCenterAction) -> Unit = { action ->
            handleParityCommandCenterAction(
                action = action,
                taskAccess = taskAccess,
                scheduleNavigation = scheduleNavigation,
                sprint = sprint,
                parity = parity,
                resultAccess = resultAccess,
                resultCoordinator = resultCoordinator,
                sessionNavigation = sessionNavigation,
                localSnapshot = ::localSnapshot,
                openLocalEntry = ::openLocalEntry,
                isSessionDenied = access::isSessionDenied,
                onHint = { state.hint = it },
            )
        }
        val addPreparedParityText: (SessionState, String) -> Boolean = { target, text ->
            navigation.appendPreparedDraft(target, state.current, text, access::canEditTarget, revealDestinationChat)
        }
        ParityPlatformEffectsHost(
            parity = parity,
            api = api,
            accountKey = accountKey,
            activeAccountIdentity = activeAccountIdentity,
            activeProfile = parityBot,
            activeProfileLabel = parityBotLabel,
            authorizedBots = parityAuthBots,
            isDirectoryDenied = sprint::isDirectoryDenied,
            session = state.current,
            taskAccess = taskAccess,
            taskTools = runtime.subagentControlClient,
            sprint = sprint,
            commandCenterSnapshot = resultAccess.taskSnapshot,
            localAgentRuns = localAgentProgressRuns,
            webDraft = webDraft,
            onStopTurn = stopParityTurn,
            onRunScheduled = { ticket, task ->
                runScheduledParityRecovery(
                    ticket = ticket,
                    task = task,
                    scheduler = parity.errorRecoveryController.scheduler,
                    taskAccess = taskAccess,
                    botPreferences = botPreferences,
                    connectNative = { target, turn, onOutcome, epoch, retryTicket, allowRetry ->
                        turnRuntime.commands.connectNative(
                            target,
                            turn,
                            retrySubmission = false,
                            onAdmissionOutcome = onOutcome,
                            expectedSessionEpoch = epoch,
                            retryTicket = retryTicket,
                            allowRetry = allowRetry,
                        )
                    },
                )
            },
        )
        val paletteScope = rememberCoroutineScope()
        val paletteSession = state.current
        val uiAuth = state.authGeneration
        val projects = searchState.projectCatalog?.entries.orEmpty()
        val commandCenterSnapshot = resultAccess.taskSnapshot
        val directorySessions = state.directory.sessions()
        val libraryArtifacts = accountLibrary.visible
        val online = profiles.directoryVerified

        SideEffect {
            parity.ownerForBot = ::pageOwner
            parity.defaultPage = { route ->
                route.boundPage(
                    paletteSession.botProfile ?: parityBot,
                    pendingRoster(),
                    ::pageOwner,
                )
            }
            parity.onCommandPaletteTarget = dispatch@{ target, item ->
                val audience = item.scope.audience
                val currentProfile = item.scope.profileId ?: parityBot
                val owner = audience?.owners?.get(currentProfile)
                if (audience == null ||
                    !taskAccess.active ||
                    audience.login != uiAuth ||
                    audience.authentication != api.nativeGateway.authenticationGeneration ||
                    item.scope.accountId != accountKey ||
                    item.scope.normalizedServerOrigin != api.origin.toString().trimEnd('/') ||
                    pageOwner(currentProfile) != owner ||
                    audience.origin != null &&
                    (
                        taskAccess.resolve(audience.origin) !== paletteSession ||
                            paletteSession.historyEpoch != audience.originHistory
                    )
                ) {
                    parity.commandPaletteController.reject("内容或权限已变化。请重新搜索。")
                    return@dispatch
                }
                dispatchParityCommandPaletteTarget(
                    item = item,
                    owner = owner,
                    onRecord = paletteRouter::openPaletteRecord,
                    onQuick = { location, command ->
                        insertPaletteQuickCommand(
                            location = location,
                            command = command,
                            taskAccess = taskAccess,
                            parity = parity,
                            state = state,
                            navigation = navigation,
                            scheduleNavigation = scheduleNavigation,
                            canEditTarget = access::canEditTarget,
                            revealDestinationChat = revealDestinationChat,
                        )
                    },
                    onManagementPage = { page, targetOwner ->
                        openParityManagementPage(navigation, page, targetOwner, parityBot)
                    },
                    target = target,
                    parity = parity,
                    activeProfile = parityBot,
                    onSessionModel = { selection ->
                        val commands = parity.sessionModelCommands
                        val issue =
                            if (commands == null ||
                                item.scope.accountId != accountKey ||
                                item.scope.normalizedServerOrigin != api.origin.toString().trimEnd('/') ||
                                item.scope.profileId != parityBot ||
                                item.scope.sessionId != paletteSession.sessionId
                            ) {
                                "先打开要切换模型的对话。"
                            } else {
                                commands.execute(item.scope, selection)
                            }
                        if (issue != null) parity.commandPaletteController.reject(issue)
                    },
                    onRunAction = { selection ->
                        val location = selection.location
                        if (taskAccess.actionable(location) !== paletteSession ||
                            location == null ||
                            selection.sessionId != location.sessionId ||
                            selection.runId != location.startedAt?.toString()
                        ) {
                            parity.commandPaletteController.reject("原任务已变化。请重新选择。")
                        } else {
                            when (selection.action) {
                                CommandPaletteActiveRunAction.STOP_CURRENT_TURN -> {
                                    val receipt = stopParityTurn(location)
                                    Toast.makeText(ctx, receipt.message, Toast.LENGTH_SHORT).show()
                                }
                                CommandPaletteActiveRunAction.STOP_ENTIRE_TASK ->
                                    parity.chooseStop(paletteSession, location)
                                CommandPaletteActiveRunAction.STEER_ACTIVE_RUN ->
                                    parity.openChatOverlay(
                                        ParityChatOverlay.Interject(location, taskAccess.routeEpoch),
                                    )
                                CommandPaletteActiveRunAction.OPEN_QUEUE ->
                                    parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                                CommandPaletteActiveRunAction.INSPECT_ERROR_RECOVERY -> {
                                    val ticket = selection.recovery
                                    val controller = parity.errorRecoveryController
                                    val card = controller.visibleCard
                                    if (ticket != null &&
                                        card != null &&
                                        card.first === ticket &&
                                        controller.recoveries.ticket(paletteSession, taskAccess) === ticket
                                    ) {
                                        paletteScope.launch {
                                            if (controller.visibleCard === card &&
                                                taskAccess.resolve(location, true) === paletteSession &&
                                                parity.navigation.page == HomePage.Chat &&
                                                parity.navigation.workspace == null
                                            ) {
                                                card.second.bringIntoView()
                                            }
                                        }
                                    } else {
                                        parity.commandPaletteController.reject("原错误已变化。请重新查看。")
                                    }
                                }
                                CommandPaletteActiveRunAction.INSPECT_SUBAGENTS,
                                CommandPaletteActiveRunAction.REVIEW_PENDING_APPROVAL,
                                CommandPaletteActiveRunAction.REVIEW_PENDING_CLARIFICATION,
                                -> {
                                    val reviewed = selection.reviewed
                                    val row =
                                        commandCenterSnapshot.items.singleOrNull {
                                            it.source == reviewed &&
                                                it.source.prompt === reviewed.prompt &&
                                                !it.expired
                                        }
                                    val parent = taskAccess.resolve(reviewed?.location, sameTurn = true)
                                    when {
                                        row == null || parent == null || reviewed == null ->
                                            parity.commandPaletteController.reject("原任务已变化。请刷新后查看。")
                                        selection.action == CommandPaletteActiveRunAction.INSPECT_SUBAGENTS &&
                                            row.activeSubagentCount > 0 ->
                                            handleParityTaskAction(CommandCenterAction.JumpToSource(row))
                                        row.canApproveOrRespond && reviewed.pendingCard(parent) != null ->
                                            handleParityTaskAction(CommandCenterAction.ApproveOrRespond(row))
                                        else ->
                                            Toast
                                                .makeText(ctx, "原请求已处理或已失效。", Toast.LENGTH_SHORT)
                                                .show()
                                    }
                                }
                            }
                        }
                    },
                    onDraft = { actor, selectBot ->
                        handlePaletteDraftAction(
                            actor = actor,
                            selectBot = selectBot,
                            taskAccess = taskAccess,
                            scheduleNavigation = scheduleNavigation,
                            privateDraftRecipient = resultCoordinator::privateDraftRecipient,
                            state = state,
                            persistence = persistence,
                            canChat = access::canChat,
                            openBotDraft = ::openBotDraft,
                            revealDestinationChat = revealDestinationChat,
                        )
                    },
                    onExportSession = {
                        transcriptTools.exportFromPalette(
                            isCurrentSession = state.current === session,
                            canReadSource =
                                currentRoom?.let { groups.canReadRoom(it) } ?: timelineReading.current(),
                            onReveal = revealDestinationChat,
                            onReject = parity.commandPaletteController::reject,
                        )
                    },
                    onReconnectServer = {
                        turnRuntime.coldStartRestore.retryHistory(state.current)
                        directoryPolling.changed(parityBot)
                    },
                    onCheckUpdates = { checkUpdatesFromPalette(activity, updatePanel) },
                    onOpenScheduledTasks = { prof ->
                        openPaletteScheduledTasks(prof, runtime.primaryBot, taskAccess, navigation) {
                            state.hint = it
                        }
                    },
                    onOpenLibrary = { prof ->
                        openPaletteLibrary(prof, runtime.primaryBot, taskAccess, navigation) {
                            state.hint = it
                        }
                    },
                )
            }
        }

        // Never send a search term for indexing. An explicit refresh updates the current Bot.
        val searching = parity.commandPaletteController.visible
        val roster =
            profiles.directory
                ?.profiles
                .orEmpty()
                .mapNotNull(::pageOwner)
                .associateBy { it.profile }
        val activeOwner = roster[parityBot]
        val histories = if (searching) taskAccess.paletteHistories() else emptyList()
        val currentCommandIssue =
            when {
                parity.chatCommands == null -> "先打开可编辑的私聊。"
                paletteSession.input.isNotEmpty() || paletteSession.draftAttachments.isNotEmpty() ->
                    "先处理当前草稿，再填入命令。"
                else -> null
            }
        var refresh by remember(activeOwner) { mutableStateOf(0) }
        var refreshing by remember(activeOwner) { mutableStateOf(false) }
        var issue by remember(activeOwner) { mutableStateOf<String?>(null) }
        var livePlugins by remember(activeOwner) { mutableStateOf<List<HubAgentPlugin>>(emptyList()) }
        var liveToolsets by remember(activeOwner) { mutableStateOf<List<ToolsetItem>>(emptyList()) }
        val savedJobs =
            if (searching) {
                roster.keys.flatMap { profile ->
                    key(profile) {
                        val cache = workspaces.forProfile(profile)
                        val revision by cache.accessRevision.collectAsState()
                        remember(cache, revision, refresh, refreshing) {
                            cache
                                .cachedJobs()
                                .orEmpty()
                                .filter {
                                    (it.profile == null || it.profile == profile) && !cache.cannotReadJob(it.id)
                                }.map { profile to it }
                        }
                    }
                }
            } else {
                emptyList()
            }
        LaunchedEffect(activeOwner, refresh) {
            if (activeOwner == null || refresh == 0 || !online) return@LaunchedEffect
            refreshing = true
            issue = null
            var failed = false

            suspend fun read(action: suspend () -> Unit) {
                if (pageOwner(parityBot) != activeOwner || !profiles.directoryVerified) return
                try {
                    action()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (problem: Exception) {
                    failed = true
                    if ((problem as? ApiException)?.httpCode == 401 && pageOwner(parityBot) == activeOwner) {
                        lifecycle.handle401(uiAuth)
                    }
                }
            }
            try {
                read { api.scheduledTasks(parityBot).jobs(workspaces.forProfile(parityBot), true) }
                read {
                    val data = parity.capabilityClient.getPluginsHub(parityBot).plugins
                    if (pageOwner(parityBot) == activeOwner) livePlugins = data
                }
                read {
                    val data = parity.capabilityClient.listToolsets(parityBot)
                    if (pageOwner(parityBot) == activeOwner) liveToolsets = data
                }
                if (failed) issue = "部分目录未更新。可再次刷新。"
            } finally {
                refreshing = false
            }
        }

        val runLocation = taskAccess.locate(paletteSession)
        val runItem =
            commandCenterSnapshot.items.singleOrNull {
                runLocation != null && it.source.location == runLocation && it.source.runId != null
            }
        val pendingCards =
            commandCenterSnapshot.items.filter { item ->
                !item.expired &&
                    item.canApproveOrRespond &&
                    item.source.pendingCard(taskAccess.resolve(item.source.location, sameTurn = true)) != null
            }
        val approvals = pendingCards.filter { it.category == CommandCenterCategory.APPROVAL }
        val questions = pendingCards.filter { it.category == CommandCenterCategory.CLARIFICATION }

        fun firstSource(items: List<CommandCenterItem>) =
            (items.firstOrNull { it.source.location == runLocation } ?: items.firstOrNull())?.source
        val errorTicket =
            parity.errorRecoveryController.visibleCard?.first?.takeIf {
                parity.navigation.page == HomePage.Chat &&
                    parity.navigation.workspace == null &&
                    parity.errorRecoveryController.recoveries.ticket(paletteSession, taskAccess) === it
            }
        val currentTurnRunning = paletteSession.live != null && paletteSession.live?.finished == false
        val canStopRun = paletteSession.live?.let(paletteSession::canRequestStop) == true
        val supportsHold = sprint.serverQueueSupportsHold[paletteSession.key] == true
        val steerIssue =
            if (currentTurnRunning && parity.commandPaletteController.visible) {
                taskAccess.interjectionIssue(runLocation, paletteSession, taskAccess.routeEpoch)
            } else {
                null
            }
        val modelOwner = parity.sessionModelCommands?.owner
        val catalogForProfile =
            sprint.modelCatalogFor(parityBot)?.takeIf {
                parityAuthBots.any { (id, _) -> id == parityBot }
            }
        val choices = sprint.sessionParameters[paletteSession.key]
        val draft =
            paletteSession.queue.firstTurn?.takeIf {
                paletteSession.sessionId == null && it.profile == parityBot
            }
        val chosenProvider =
            if (paletteSession.sessionId == null) {
                draft?.provider ?: catalogForProfile?.currentProvider
            } else {
                choices?.provider
            }
        val chosenModel =
            if (paletteSession.sessionId == null) {
                draft?.model ?: catalogForProfile?.currentModel
            } else {
                choices?.model
            }
        val modelIssue =
            when {
                modelOwner == null -> "先打开可切换模型的对话。"
                choices?.modelIssue != null -> choices.modelIssue.reason
                else -> sprint.modelCatalogIssues[parityBot]?.reason
            }
        val modelFavorites = sprint.modelLibrary(parityBot, uiAuth)?.favorites.orEmpty()
        val modelEntries =
            remember(catalogForProfile, chosenProvider, chosenModel, modelFavorites) {
                catalogForProfile
                    ?.paletteModels(chosenProvider.orEmpty(), chosenModel.orEmpty(), modelFavorites)
                    .orEmpty()
            }
        val paletteLocale = LocalHermesLocale.current
        LaunchedEffect(
            accountKey,
            paletteLocale,
            parityBot,
            paletteSession.sessionId,
            modelOwner,
            modelIssue,
            modelEntries,
            runLocation,
            canStopRun,
            supportsHold,
            steerIssue,
            paletteSession.displayTitle,
            paletteSession.queue.entries.size,
            commandCenterSnapshot.counts,
            histories,
            searching,
            roster,
            uiAuth,
            paletteSession.historyEpoch,
            currentCommandIssue,
            parity.chatCommands,
            directorySessions,
            parityAuthBots,
            parityContext.parityWorkgroups,
            projects,
            capabilitySnapshots.toMap(),
            libraryArtifacts,
            parity.artifactTracker.revision,
            savedJobs,
            livePlugins,
            liveToolsets,
            sprint.modelCatalogFor(parityBot),
            parityContext.parityCurrentModel,
            runItem,
            approvals,
            questions,
            errorTicket,
            online,
        ) {
            val originStr = api.origin.toString().trimEnd('/')
            val scopeMeta =
                CommandPaletteScope(
                    serverOrigin = originStr,
                    accountId = accountKey,
                    profileId = parityBot,
                    sessionId = paletteSession.sessionId,
                    modelOwner = modelOwner,
                    audience =
                        PaletteAudience(
                            uiAuth,
                            api.nativeGateway.authenticationGeneration,
                            roster,
                            runLocation,
                            paletteSession.historyEpoch,
                        ),
                )
            if (!searching) {
                parity.commandPaletteController.updateSnapshot(
                    CommandPaletteDataSourceSnapshot(scope = scopeMeta, locale = paletteLocale),
                )
                return@LaunchedEffect
            }
            val profileLabels =
                roster.keys.associateWith { profiles.summaries[it]?.label?.ifBlank { null } ?: it }
            val allowedProfileSet = roster.keys
            val agents =
                profileLabels.map { (prof, label) ->
                    val summary = profiles.summaries[prof]
                    val catalog = sprint.modelCatalogFor(prof)
                    CommandPaletteAgentEntry(
                        profileId = prof,
                        displayName = label,
                        description = summary?.title.orEmpty(),
                        currentModel = catalog?.currentModel?.takeIf(String::isNotBlank),
                        isCurrent = prof == parityBot,
                    )
                }
            val byLogical = histories.groupBy { it.location.owner.profile to it.location.sessionId }
            val byPhysical = histories.groupBy { it.location.owner.profile to it.location.historySessionId }
            val sessions =
                directorySessions
                    .mapNotNull { entry ->
                        val profile = entry.sessionId.sessionProfile() ?: return@mapNotNull null
                        if (profile !in allowedProfileSet ||
                            entry.allKnownKeys().any {
                                sprint.isPhysicalSessionDenied(profile, it.rawSessionId())
                            }
                        ) {
                            return@mapNotNull null
                        }
                        val logical = byLogical[profile to entry.sessionId.rawSessionId()].orEmpty()
                        val physical = byPhysical[profile to entry.storedSessionId.rawSessionId()].orEmpty()
                        val history = logical.singleOrNull() ?: physical.singleOrNull()
                        if (logical.any { it !== history } || physical.any { it !== history }) {
                            return@mapNotNull null
                        }
                        val selection =
                            taskAccess.captureDirectoryPermission(roster.getValue(profile), entry.allKnownKeys())
                        entry.paletteSession(profileLabels[profile], history, selection)
                    }.toMutableList()
            val indexed = sessions.mapTo(mutableSetOf()) { it.profileId to it.sessionId }
            histories.forEach { history ->
                val profile = history.location.owner.profile
                val sid = history.location.sessionId ?: return@forEach
                if (indexed.add(profile to sid)) {
                    sessions +=
                        CommandPaletteSessionEntry(
                            sid,
                            history.title,
                            profileId = profile,
                            profileLabel = profileLabels[profile],
                            proof = PaletteProof.Session(null, history),
                        )
                }
            }
            val messages =
                withContext(Dispatchers.Default) {
                    histories.flatMap { it.messagesForSearch() }
                }
            val workgroups =
                parityContext.parityWorkgroups.map { room ->
                    CommandPaletteWorkgroupEntry(
                        workgroupId = room.key,
                        name = room.name,
                        membersSummary = "${room.profile} · ${room.members.size} 位成员",
                        proof = PaletteProof.Group(room),
                        updatedAtMs = room.updatedAt,
                    )
                }
            val projectEntries =
                projects.map { listing ->
                    CommandPaletteProjectEntry(
                        projectId = listing.project.id,
                        proof = PaletteProof.Project(listing),
                        name = listing.project.name,
                        pathOrSummary = listing.project.directories.firstOrNull() ?: listing.project.description,
                        sharedBotCount =
                            listing.project.record
                                ?.agents
                                ?.size ?: 1,
                    )
                }
            val trackedArtifacts =
                parity.artifactTracker.allTrackedArtifacts(
                    allowed = { source ->
                        val issuer = roster[source.profile]
                        issuer != null && source.ownedBy(issuer) && taskAccess.retains(issuer, source.sessionId)
                    },
                )
            val artifactEntries =
                (
                    libraryArtifacts.mapNotNull { item ->
                        val address = roster[item.profile] ?: return@mapNotNull null
                        val permit = taskAccess.captureDirectoryPermission(address, setOf(item.sessionId))
                        CommandPaletteArtifactEntry(
                            artifactId = item.id,
                            proof = PaletteProof.Artifact(item, permit),
                            title = item.title,
                            kindLabel = item.kind.name,
                            profileId = item.profile,
                            updatedAtMs = item.timestampMs,
                        )
                    } +
                        trackedArtifacts.map { tracked ->
                            CommandPaletteArtifactEntry(
                                artifactId = phoneTextDigest(tracked.key),
                                proof =
                                    PaletteProof.Tracked(
                                        tracked,
                                        permission =
                                            taskAccess.captureDirectoryPermission(
                                                roster.getValue(tracked.profile),
                                                setOf(tracked.sessionId),
                                            ),
                                    ),
                                title = tracked.title,
                                kindLabel =
                                    if (tracked.path == null) {
                                        tracked.kind.label
                                    } else {
                                        "${tracked.area.label} · ${tracked.kind.label}"
                                    },
                                profileId = tracked.profile,
                                updatedAtMs = tracked.updatedAtMs,
                            )
                        }
                )
            val fileEntries =
                trackedArtifacts.mapNotNull { tracked ->
                    val path = tracked.path?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    CommandPaletteFileEntry(
                        path = path,
                        displayName = tracked.title,
                        proof =
                            PaletteProof.Tracked(
                                tracked,
                                openFile = true,
                                permission =
                                    taskAccess.captureDirectoryPermission(
                                        roster.getValue(tracked.profile),
                                        setOf(tracked.sessionId),
                                    ),
                            ),
                        locationSummary = "${tracked.profile} · ${tracked.area.label} · $path",
                        sessionId = tracked.sessionId,
                        profileId = tracked.profile,
                    )
                }
            val capSnap = capabilitySnapshots[parityBot]
            val skillEntries =
                capSnap?.skills.orEmpty().map { sk ->
                    CommandPaletteSkillEntry(
                        skillId = sk.name,
                        name = sk.name,
                        description = sk.description,
                        enabled = sk.enabled,
                        profileId = parityBot,
                    )
                }
            val toolEntries =
                buildList {
                    liveToolsets.forEach { ts ->
                        add(
                            CommandPaletteToolEntry(
                                toolName = ts.name,
                                displayName = ts.label.ifBlank { ts.name },
                                description =
                                    (listOf(ts.description) + ts.tools)
                                        .filter(String::isNotBlank)
                                        .joinToString(" · "),
                                toolsetOrServer = ts.platformLabel.ifBlank { ts.platform },
                                profileId = parityBot,
                            ),
                        )
                    }
                    capSnap?.mcpServers.orEmpty().forEach { mcp ->
                        add(
                            CommandPaletteToolEntry(
                                toolName = "mcp:${mcp.name}",
                                displayName = mcp.name,
                                description = if (mcp.enabled) "MCP 已启用" else "MCP 未启用",
                                toolsetOrServer = "MCP",
                                profileId = parityBot,
                            ),
                        )
                    }
                }
            val pluginEntries =
                livePlugins.map { pl ->
                    CommandPalettePluginEntry(
                        pluginId = pl.name,
                        name = pl.name,
                        description = pl.description,
                        enabled = !pl.userHidden && pl.runtimeStatus != "disabled",
                        profileId = parityBot,
                    )
                }
            val providerEntries =
                catalogForProfile
                    ?.uniqueRoutes()
                    .orEmpty()
                    .map { prov ->
                        CommandPaletteProviderEntry(
                            slug = prov.slug,
                            name = prov.name,
                            authenticated = prov.authenticated,
                            modelCount = prov.models.size,
                        )
                    }.withLocalProviderCatalog()
            val scheduledEntries =
                savedJobs.map { (profile, task) ->
                    CommandPaletteScheduledTaskEntry(
                        taskId = task.id,
                        name = task.name,
                        scheduleSummary =
                            task.schedule.display.ifBlank { task.schedule.value.ifBlank { task.next } },
                        ownerProfileId = profile,
                        proof = PaletteProof.Schedule(task),
                        paused = !task.enabled || task.state.equals("paused", ignoreCase = true),
                    )
                }
            val activeRun =
                CommandPaletteActiveRunSnapshot(
                    isRunning = currentTurnRunning,
                    location = runLocation,
                    runId = paletteSession.live?.startedAt?.toString(),
                    sessionId = paletteSession.sessionId,
                    queuedCount = paletteSession.queue.entries.size,
                    activeSubagentCount = runItem?.activeSubagentCount ?: 0,
                    childRun = runItem?.source,
                    pendingApprovalCount = approvals.size,
                    approval = firstSource(approvals),
                    pendingClarificationCount = questions.size,
                    clarification = firstSource(questions),
                    hasActiveError = errorTicket != null,
                    recovery = errorTicket,
                    statusSummary =
                        if (currentTurnRunning) {
                            listOf(originStr, parityBot, paletteSession.displayTitle).joinToString(" · ")
                        } else {
                            ""
                        },
                    stopUnavailable = if (canStopRun) null else "请先核对原任务和停止状态。",
                    stopImpact =
                        if (supportsHold) {
                            "服务器也会暂停后续消息及关联目标。"
                        } else {
                            "服务器上的后续消息可能继续执行。"
                        },
                    steerUnavailable = steerIssue,
                )
            parity.commandPaletteController.updateSnapshot(
                CommandPaletteDataSourceSnapshot(
                    scope = scopeMeta,
                    locale = paletteLocale,
                    connected = online,
                    currentModelLabel = chosenModel?.takeIf { it.isNotBlank() },
                    modelIssue = modelIssue,
                    modelScopeLabel =
                        if (paletteSession.sessionId == null) {
                            "$parityBot 的新对话"
                        } else {
                            "$parityBot · ${paletteSession.displayTitle}"
                        },
                    defaultModelLabel = catalogForProfile?.currentModel?.takeIf(String::isNotBlank),
                    activeSessionId = paletteSession.sessionId,
                    activeProfileId = parityBot,
                    sessions = sessions,
                    messages = messages,
                    agents = agents,
                    workgroups = workgroups,
                    projects = projectEntries,
                    artifacts = artifactEntries,
                    files = fileEntries,
                    skills = skillEntries,
                    tools = toolEntries,
                    plugins = pluginEntries,
                    models = modelEntries,
                    providers = providerEntries,
                    scheduledTasks = scheduledEntries,
                    activeRun = activeRun,
                    slashCapabilities = parity.chatCommands ?: SlashCommandCapabilities(),
                    commandIssue = currentCommandIssue,
                ),
            )
        }

        val paletteTimelineNodes = rememberMergedTimelineNodes(timelineReading, paletteSession)
        if (navigation.page != HomePage.Chat || navigation.workspace != null) {
            CommandPaletteSheet(
                controller = parity.commandPaletteController,
                onSearchHistory = { query ->
                    searchState.openHistorySearchFromChrome(
                        query = query,
                        sessionQuery = searchHost.sessionQuery,
                        navigation = navigation,
                        current = state.current,
                        taskAccess = taskAccess,
                        minimal = minimal,
                        scheduleNavigation = scheduleNavigation,
                        scope = runtime.scope,
                        drawer = drawer,
                    )
                },
                scopeLabel =
                    when {
                        refreshing -> "正在刷新目录…"
                        issue != null -> issue
                        !online -> "仅查本机已载入的对话和功能。连接后可刷新。"
                        else -> "查本机已载入的对话和功能。计划和扩展按 $parityBotLabel 刷新。"
                    },
                onRefresh =
                    if (!online || activeOwner == null || refreshing) {
                        null
                    } else {
                        {
                            if (searching &&
                                !refreshing &&
                                pageOwner(parityBot) == activeOwner &&
                                profiles.directoryVerified
                            ) {
                                refreshing = true
                                refreshParityPalette(parityBot, true, searchState, directoryOwner)
                                refresh++
                            }
                        }
                    },
                timelineNodes = paletteTimelineNodes,
                questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
                onToggleQuestionsOnly = { enabled ->
                    if (timelineReading.current()) timelineReading.navigator.questionsOnlyReadingMode = enabled
                },
                onJumpToTimelineNode = { node ->
                    parity.commandPaletteController.close()
                    revealQuestion(timelineReading.locate(node))
                },
                onToggleTimelineBookmark = timelineReading::toggle,
            )
        }
        parity.activeChatOverlay?.let { overlay ->
            ParityChatOverlayHost(
                overlay = overlay,
                taskAccess = taskAccess,
                libraryIndex = wave2.libraryIndex,
                parity = parity,
                api = api,
                accountKey = accountKey,
                activeProfile = parityBot,
                agentActions = resultCoordinator.agentActions,
                session = state.current,
                inputHistory = access.inputHistoryFor(state.current),
                addPreparedText = addPreparedParityText,
                sprint = sprint,
                directorySessions = state.directory.sessions(),
                batchAccess = batchAccess,
                uiAuth = state.authGeneration,
                timelineReading = timelineReading,
                onJumpToTimelineRow = revealQuestion,
                onSearchInConversation = { query ->
                    transcriptTools.openSearchQueryIfCurrent(query, timelineReading)
                },
                onExecuteBranchFromMessage = forkCoordinator::startFork,
                onPaste = { target -> attachmentIntake.pasteClipboard(ctx, target) },
                queueScreen = { dismiss ->
                    QueueWorkspace(
                        api = api,
                        access = taskAccess,
                        session = state.current,
                        sprint = sprint,
                        prefs = runtime.prefs,
                        contract = runtime.chatContracts[parityBot],
                        onUnauthorized = lifecycle::handle401,
                        dismiss = dismiss,
                        onAction = { request ->
                            request.dispatch(
                                state = state,
                                access = taskAccess,
                                sprint = sprint,
                                finish = turnRuntime.commands::commitTurn,
                                start = { target, item, selected, onResult ->
                                    turnRuntime.commands.dispatchQueued(
                                        s = target,
                                        item = item,
                                        singleEntry = selected,
                                        onAdmissionOutcome = onResult,
                                    )
                                },
                            )
                        },
                    )
                },
                interjectionScreen = { request, dismiss ->
                    TaskInterjectionHost(
                        request,
                        taskAccess,
                        state,
                        writable = { target ->
                            access.canChat(target.botProfile) &&
                                access.canEditTarget(target) &&
                                target.hasVerifiedWritableSource(
                                    state.directory,
                                    sprint.routinesSnapshots,
                                    sprint.archivedEntries.values.flatten(),
                                    state.knownForkLinks,
                                )
                        },
                        dismiss = dismiss,
                    )
                },
                onOpenSession = openParitySession,
                onDismiss = { parity.dismissChatOverlay(overlay) },
            )
        }
        ParityRouteOverlayHost(
            parity = parity,
            env =
                ParityRouteEnvironment(
                    api = api,
                    accountKey = accountKey,
                    dashboardAccount = dashboardAccount,
                    profiles = profiles,
                    templates = runtime.templates,
                    templateRouting =
                        TemplateRouting(
                            paletteRouter::templateSource,
                            resultCoordinator::privateDraftRecipient,
                            paletteRouter::placePrivateDraft,
                        ),
                    attachments = runtime.attachmentStore,
                    avatars = profiles.avatars,
                    sprint = sprint,
                    wave2 = wave2,
                    localeManager = activity.localeManager,
                    themeLibrary = activity.themeLibrary,
                    themePreferences = activity.themePreferences,
                ),
            callbacks =
                ParityRouteCallbacks(
                    onRefreshCapabilities = { profile ->
                        directoryOwner.refreshCapabilities(
                            profile,
                            includeDetails = true,
                            manual = true,
                            includeMemory = false,
                        )
                    },
                    onOpenManagementPage = { page, owner ->
                        openParityManagementPage(navigation, page, owner, parityBot)
                    },
                    onUseExample = { destination, text ->
                        useOnboardingExampleDraft(
                            destination = destination,
                            text = text,
                            state = state,
                            parity = parity,
                            profiles = profiles,
                            scheduleNavigation = scheduleNavigation,
                            access = access,
                            revealDestinationChat = revealDestinationChat,
                        )
                    },
                    onOpenSession = openParitySession,
                    onTaskAction = handleParityTaskAction,
                    onContinueRoutineInChat = sessionNavigation::continueRoutineInChat,
                    onSwitchServer = { lifecycle.leaveWorkspace(onSwitchServer) },
                    onSignOut = { lifecycle.endSession(state.authGeneration, null) },
                    onUnauthorized = lifecycle::handle401,
                    canChangeTab = homeNav::canChangeTab,
                    onNavigate = homeNav::navigateTab,
                    onSelectBot = { target -> openBotDraft(target, state.authGeneration) },
                    addKanbanQuote = homeNav::addKanbanQuote,
                    addPreparedText = addPreparedParityText,
                ),
            activeProfile = parityBot,
            authorizedBots = parityAuthBots,
            session = state.current,
            directorySessions = state.directory.sessions(),
            capabilitySnapshots = runtime.capabilitySnapshots,
            commandCenterSnapshot = resultAccess.taskSnapshot,
            taskAccess = taskAccess,
            uiAuth = state.authGeneration,
            online = profiles.directoryVerified,
            pageOwner = ::pageOwner,
            pendingRoster = ::pendingRoster,
        )
        RootInboundDeepLinkHost(
            activity = activity,
            runtime = runtime,
            parity = parity,
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            noticeOpenings = noticeOpenings,
            recipient = resultCoordinator::privateDraftRecipient,
            sessionOpener = sessionNavigation,
            placePrivateDraft = paletteRouter::placePrivateDraft,
            revealDestinationChat = revealDestinationChat,
            openBotDraft = ::openBotDraft,
        )
    }
}
