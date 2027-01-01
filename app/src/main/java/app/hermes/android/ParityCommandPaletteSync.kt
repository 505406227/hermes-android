package app.hermes.android

import android.app.Activity
import android.widget.Toast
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

internal class ParityPaletteScope(
    val api: Api,
    val accountKey: String,
    val parityContext: ParitySessionContext,
    val session: SessionState,
    val uiAuth: Int,
    val taskAccess: TaskAccess,
    val pageOwner: (String) -> TaskOwner?,
    val pendingRoster: () -> Boolean,
)

internal class ParityPaletteSources(
    val profiles: BotProfileStore,
    val sprint: SprintWorkspaceController,
    val workspaces: WorkspaceReadStores,
    val directorySessions: List<DirectorySession>,
    val projects: List<ProjectListing>,
    val capabilitySnapshots: Map<String, ProfileCapabilitySnapshot>,
    val libraryArtifacts: List<SafeLibraryArtifact>,
    val commandCenterSnapshot: CommandCenterSnapshot,
)

internal class ParityPaletteActions(
    val onRefreshPalette: (String, Boolean) -> Unit,
    val onSearchHistory: (String) -> Boolean,
    val onOpenManagementPage: (String, TaskOwner?) -> Unit,
    val onOpenPaletteRecord: (PaletteProof, TaskOwner) -> String?,
    val onPaletteDraft: (TaskOwner, Boolean) -> String?,
    val onInsertQuickCommand: (TaskLocation, CommandPaletteTarget.RunQuickCommand) -> String?,
    val onTaskAction: (CommandCenterAction) -> Unit,
    val onStopTurn: (TaskLocation) -> TaskReceipt,
    val onExportSession: () -> Unit,
    val onReconnectServer: () -> Unit,
    val onCheckUpdates: () -> Unit,
    val onOpenScheduledTasks: (String?) -> Unit,
    val onOpenLibrary: (String?) -> Unit,
    val onUnauthorized: (Int) -> Unit,
)

@Composable
internal fun ParityCommandPaletteOwner(
    parity: ParityRootState,
    scopeState: ParityPaletteScope,
    sources: ParityPaletteSources,
    actions: ParityPaletteActions,
    timelineReading: TimelineReading,
    onJumpToTimelineRow: (TimelineLocation?) -> Unit,
    suppressOverlay: Boolean = false,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = scopeState.api
    val accountKey = scopeState.accountKey
    val parityContext = scopeState.parityContext
    val activeProfile = parityContext.parityBot
    val activeProfileLabel = parityContext.parityBotLabel
    val authorizedBots = parityContext.parityAuthBots
    val workgroupRooms = parityContext.parityWorkgroups
    val currentModelLabel = parityContext.parityCurrentModel
    val session = scopeState.session
    val uiAuth = scopeState.uiAuth
    val online = sources.profiles.directoryVerified
    val taskAccess = scopeState.taskAccess
    val pageOwner = scopeState.pageOwner
    val profiles = sources.profiles
    val sprint = sources.sprint
    val workspaces = sources.workspaces
    val commandCenterSnapshot = sources.commandCenterSnapshot

    SideEffect {
        parity.ownerForBot = pageOwner
        parity.defaultPage = { route ->
            route.boundPage(
                session.botProfile ?: activeProfile,
                scopeState.pendingRoster(),
                pageOwner,
            )
        }
        parity.onCommandPaletteTarget = dispatch@{ target, item ->
            val audience = item.scope.audience
            val currentProfile = item.scope.profileId ?: activeProfile
            val owner = audience?.owners?.get(currentProfile)
            if (audience == null ||
                !taskAccess.active ||
                audience.login != uiAuth ||
                audience.authentication != api.nativeGateway.authenticationGeneration ||
                item.scope.accountId != accountKey ||
                item.scope.normalizedServerOrigin != api.origin.toString().trimEnd('/') ||
                pageOwner(currentProfile) != owner ||
                audience.origin != null &&
                (taskAccess.resolve(audience.origin) !== session || session.historyEpoch != audience.originHistory)
            ) {
                parity.commandPaletteController.reject("内容或权限已变化。请重新搜索。")
                return@dispatch
            }
            dispatchParityCommandPaletteTarget(
                item = item,
                owner = owner,
                onRecord = actions.onOpenPaletteRecord,
                onQuick = actions.onInsertQuickCommand,
                onManagementPage = actions.onOpenManagementPage,
                target = target,
                parity = parity,
                activeProfile = activeProfile,
                onSessionModel = { selection ->
                    val commands = parity.sessionModelCommands
                    val issue =
                        if (commands == null ||
                            item.scope.accountId != accountKey ||
                            item.scope.normalizedServerOrigin != api.origin.toString().trimEnd('/') ||
                            item.scope.profileId != activeProfile ||
                            item.scope.sessionId != session.sessionId
                        ) {
                            "先打开要切换模型的对话。"
                        } else {
                            commands.execute(item.scope, selection)
                        }
                    if (issue != null) parity.commandPaletteController.reject(issue)
                },
                onRunAction = { selection ->
                    val location = selection.location
                    if (taskAccess.actionable(location) !== session ||
                        location == null ||
                        selection.sessionId != location.sessionId ||
                        selection.runId != location.startedAt?.toString()
                    ) {
                        parity.commandPaletteController.reject("原任务已变化。请重新选择。")
                    } else {
                        when (selection.action) {
                            CommandPaletteActiveRunAction.STOP_CURRENT_TURN -> {
                                val receipt = actions.onStopTurn(location)
                                Toast.makeText(context, receipt.message, Toast.LENGTH_SHORT).show()
                            }
                            CommandPaletteActiveRunAction.STOP_ENTIRE_TASK ->
                                parity.chooseStop(session, location)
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
                                    controller.recoveries.ticket(session, taskAccess) === ticket
                                ) {
                                    scope.launch {
                                        if (controller.visibleCard === card &&
                                            taskAccess.resolve(location, true) === session &&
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
                                            it.source.prompt === reviewed?.prompt &&
                                            !it.expired
                                    }
                                val parent = taskAccess.resolve(reviewed?.location, sameTurn = true)
                                when {
                                    row == null || parent == null || reviewed == null ->
                                        parity.commandPaletteController.reject("原任务已变化。请刷新后查看。")
                                    selection.action == CommandPaletteActiveRunAction.INSPECT_SUBAGENTS &&
                                        row.activeSubagentCount > 0 ->
                                        actions.onTaskAction(CommandCenterAction.JumpToSource(row))
                                    row.canApproveOrRespond && reviewed.pendingCard(parent) != null ->
                                        actions.onTaskAction(CommandCenterAction.ApproveOrRespond(row))
                                    else ->
                                        Toast
                                            .makeText(context, "原请求已处理或已失效。", Toast.LENGTH_SHORT)
                                            .show()
                                }
                            }
                        }
                    }
                },
                onDraft = actions.onPaletteDraft,
                onExportSession = actions.onExportSession,
                onReconnectServer = actions.onReconnectServer,
                onCheckUpdates = actions.onCheckUpdates,
                onOpenScheduledTasks = actions.onOpenScheduledTasks,
                onOpenLibrary = actions.onOpenLibrary,
            )
        }
    }

    // Never send a search term for indexing. An explicit refresh updates the current Bot.
    val searching = parity.commandPaletteController.visible
    val roster =
        profiles.directory
            ?.profiles
            .orEmpty()
            .mapNotNull(pageOwner)
            .associateBy { it.profile }
    val activeOwner = roster[activeProfile]
    val histories = if (searching) taskAccess.paletteHistories() else emptyList()
    val currentCommandIssue =
        when {
            parity.chatCommands == null -> "先打开可编辑的私聊。"
            session.input.isNotEmpty() || session.draftAttachments.isNotEmpty() -> "先处理当前草稿，再填入命令。"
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
            if (pageOwner(activeProfile) != activeOwner || !profiles.directoryVerified) return
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                failed = true
                if ((problem as? ApiException)?.httpCode == 401 && pageOwner(activeProfile) == activeOwner) {
                    actions.onUnauthorized(uiAuth)
                }
            }
        }
        try {
            read { api.scheduledTasks(activeProfile).jobs(workspaces.forProfile(activeProfile), true) }
            read {
                val data = parity.capabilityClient.getPluginsHub(activeProfile).plugins
                if (pageOwner(activeProfile) == activeOwner) livePlugins = data
            }
            read {
                val data = parity.capabilityClient.listToolsets(activeProfile)
                if (pageOwner(activeProfile) == activeOwner) liveToolsets = data
            }
            if (failed) issue = "部分目录未更新。可再次刷新。"
        } finally {
            refreshing = false
        }
    }

    val runLocation = taskAccess.locate(session)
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
                parity.errorRecoveryController.recoveries.ticket(session, taskAccess) === it
        }
    val currentTurnRunning = session.live != null && session.live?.finished == false
    val canStopRun = session.live?.let(session::canRequestStop) == true
    val supportsHold = sprint.serverQueueSupportsHold[session.key] == true
    val steerIssue =
        if (currentTurnRunning && parity.commandPaletteController.visible) {
            taskAccess.interjectionIssue(runLocation, session, taskAccess.routeEpoch)
        } else {
            null
        }
    val modelOwner = parity.sessionModelCommands?.owner
    val catalogForProfile =
        sprint.modelCatalogFor(activeProfile)?.takeIf {
            authorizedBots.any { (id, _) -> id == activeProfile }
        }
    val choices = sprint.sessionParameters[session.key]
    val draft = session.queue.firstTurn?.takeIf { session.sessionId == null && it.profile == activeProfile }
    val chosenProvider =
        if (session.sessionId == null) draft?.provider ?: catalogForProfile?.currentProvider else choices?.provider
    val chosenModel =
        if (session.sessionId == null) draft?.model ?: catalogForProfile?.currentModel else choices?.model
    val modelIssue =
        when {
            modelOwner == null -> "先打开可切换模型的对话。"
            choices?.modelIssue != null -> choices.modelIssue.reason
            else -> sprint.modelCatalogIssues[activeProfile]?.reason
        }
    val modelFavorites = sprint.modelLibrary(activeProfile, uiAuth)?.favorites.orEmpty()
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
        activeProfile,
        session.sessionId,
        modelOwner,
        modelIssue,
        modelEntries,
        runLocation,
        canStopRun,
        supportsHold,
        steerIssue,
        session.displayTitle,
        session.queue.entries.size,
        commandCenterSnapshot.counts,
        histories,
        searching,
        roster,
        uiAuth,
        session.historyEpoch,
        currentCommandIssue,
        parity.chatCommands,
        sources.directorySessions,
        authorizedBots,
        workgroupRooms,
        sources.projects,
        sources.capabilitySnapshots.toMap(),
        sources.libraryArtifacts,
        parity.artifactTracker.revision,
        savedJobs,
        livePlugins,
        liveToolsets,
        sprint.modelCatalogFor(activeProfile),
        currentModelLabel,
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
                profileId = activeProfile,
                sessionId = session.sessionId,
                modelOwner = modelOwner,
                audience =
                    PaletteAudience(
                        uiAuth,
                        api.nativeGateway.authenticationGeneration,
                        roster,
                        runLocation,
                        session.historyEpoch,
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
                    isCurrent = prof == activeProfile,
                )
            }
        val byLogical = histories.groupBy { it.location.owner.profile to it.location.sessionId }
        val byPhysical = histories.groupBy { it.location.owner.profile to it.location.historySessionId }
        val sessions =
            sources.directorySessions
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
            workgroupRooms.map { room ->
                CommandPaletteWorkgroupEntry(
                    workgroupId = room.key,
                    name = room.name,
                    membersSummary = "${room.profile} · ${room.members.size} 位成员",
                    proof = PaletteProof.Group(room),
                    updatedAtMs = room.updatedAt,
                )
            }
        val projectEntries =
            sources.projects.map { listing ->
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
                sources.libraryArtifacts.mapNotNull { item ->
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
        val capSnap = sources.capabilitySnapshots[activeProfile]
        val skillEntries =
            capSnap?.skills.orEmpty().map { sk ->
                CommandPaletteSkillEntry(
                    skillId = sk.name,
                    name = sk.name,
                    description = sk.description,
                    enabled = sk.enabled,
                    profileId = activeProfile,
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
                            profileId = activeProfile,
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
                            profileId = activeProfile,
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
                    profileId = activeProfile,
                )
            }
        val catalog = catalogForProfile
        val providerEntries =
            catalog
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
                runId = session.live?.startedAt?.toString(),
                sessionId = session.sessionId,
                queuedCount = session.queue.entries.size,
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
                        listOf(originStr, activeProfile, session.displayTitle).joinToString(" · ")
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
                    if (session.sessionId == null) {
                        "$activeProfile 的新对话"
                    } else {
                        "$activeProfile · ${session.displayTitle}"
                    },
                defaultModelLabel = catalog?.currentModel?.takeIf(String::isNotBlank),
                activeSessionId = session.sessionId,
                activeProfileId = activeProfile,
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

    val paletteTimelineNodes = rememberMergedTimelineNodes(timelineReading, session)
    if (!suppressOverlay) {
        CommandPaletteSheet(
            controller = parity.commandPaletteController,
            onSearchHistory = actions.onSearchHistory,
            scopeLabel =
                when {
                    refreshing -> "正在刷新目录…"
                    issue != null -> issue
                    !online -> "仅查本机已载入的对话和功能。连接后可刷新。"
                    else -> "查本机已载入的对话和功能。计划和扩展按 $activeProfileLabel 刷新。"
                },
            onRefresh =
                if (!online || activeOwner == null || refreshing) {
                    null
                } else {
                    {
                        if (searching &&
                            !refreshing &&
                            pageOwner(activeProfile) == activeOwner &&
                            profiles.directoryVerified
                        ) {
                            refreshing = true
                            actions.onRefreshPalette(activeProfile, true)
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
                onJumpToTimelineRow(timelineReading.locate(node))
            },
            onToggleTimelineBookmark = timelineReading::toggle,
        )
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
