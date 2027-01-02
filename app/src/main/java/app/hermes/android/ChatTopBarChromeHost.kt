package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope

@Stable
internal interface ChatTopBarChromePort {
    val state: ChatState
    val scope: CoroutineScope
    val profiles: BotProfileStore
    val access: RootSessionAccessPolicy
    val taskAccess: TaskAccess
    val groups: HostedGroups
    val organization: SessionOrganization

    fun directoryIdentityIndex(): SessionIdentityIndex

    fun displayStatus(
        session: SessionState,
        activity: NativeSessionActivity?,
    ): SessionDisplayStatus
}

internal class ChatTitleState(
    val visibleTitle: String,
    val instanceName: String,
    val minimal: Boolean,
    val showPrivateBotIdentity: Boolean,
    val activeChatProfile: String?,
    val avatarBitmap: Bitmap?,
    val privateWorking: Boolean,
    val botLabel: String?,
    val executionStatus: SessionDisplayStatus?,
    val otherSessionsAttention: Boolean,
    val compactHeight: Boolean,
    val onOpenBotQuickPanel: ((String) -> Unit)?,
)

internal fun resolveCurrentChatSidebarItem(
    target: ActiveChatSessionTarget,
    port: ChatTopBarChromePort,
    menuRevision: Long,
    editRows: SessionEditRows,
): SessionSidebarItem? {
    val session = target.session
    val state = port.state
    val profiles = port.profiles
    val routes = port.access.routes
    return if (!target.isAuthCurrent() ||
        profiles.loginExpired ||
        profiles.directoryDenied ||
        !session.matchesChatMenu(state.current, menuRevision) ||
        session.botProfile?.let(profiles::avatarGrant) == null ||
        target.isDeniedNow() ||
        !target.canListSessionsNow(session.botProfile) ||
        target.room != null ||
        !target.showVerifiedHistory ||
        session.botProfile !in routes
    ) {
        null
    } else {
        sessionSidebarItems(
            state,
            onLocal = {},
            onRemote = {},
            forkLinks = state.knownForkLinks,
            canDisplayProfile = { target.canListSessionsNow(it) },
            index = port.directoryIdentityIndex(),
        ).singleOrNull { it.selected }
            ?.takeIf {
                it.targetsHistory(session) &&
                    it.allowsSessionAccess(session.botProfile, port.taskAccess::sessionHidden)
            }?.withCurrentChatStatus(editRows)
    }
}

internal fun resolveChatTopBarTitleState(
    target: ActiveChatSessionTarget,
    port: ChatTopBarChromePort,
    currentInstanceName: String,
    currentGroupWorking: Boolean,
    compactHeight: Boolean,
    visibleChatTitle: String,
    taskSnapshot: CommandCenterSnapshot,
    onOpenBotQuickPanel: ((String) -> Unit)?,
): ChatTitleState {
    val session = target.session
    val currentRoom = target.room
    val activeChatProfile = target.profile
    val profiles = port.profiles
    val groups = port.groups
    val privateStatus =
        if (currentRoom == null && target.showVerifiedHistory && !session.previewUnavailable) {
            val activityStatus =
                activeChatProfile?.takeIf { target.canDisplayProfileNow(it) }?.let {
                    port
                        .directoryIdentityIndex()
                        .sessionActivity(session, port.state.directory.activities)
                }
            port.displayStatus(session, activityStatus)
        } else {
            SessionDisplayStatus.Idle
        }
    val otherSessionsAttention =
        !target.minimal &&
            taskSnapshot.items.any { item ->
                item.needsAttention &&
                    port.taskAccess.resolve(item.source.location, sameTurn = true) !== session
            }
    val identityBot =
        if (!target.minimal &&
            currentRoom == null &&
            target.showVerifiedHistory &&
            !session.previewUnavailable
        ) {
            activeChatProfile?.takeIf { target.canDisplayProfileNow(it) }
        } else {
            null
        }
    val botLabel =
        if (target.showSessionHistory &&
            (currentRoom == null || groups.canReadRoom(currentRoom))
        ) {
            (currentRoom?.profile ?: activeChatProfile)
                ?.takeIf { target.canDisplayProfileNow(it) }
                ?.let { bot ->
                    profiles.summaries[bot]?.label?.takeIf(String::isNotBlank) ?: bot
                }
        } else {
            null
        }
    val executionStatus =
        when {
            !target.showSessionHistory -> null
            currentRoom == null -> privateStatus
            !groups.canReadRoom(currentRoom) -> null
            groups.history(currentRoom).actions.any { it.kind == "approval" } ->
                SessionDisplayStatus.NeedsConfirmation
            currentGroupWorking -> SessionDisplayStatus.Thinking
            else -> null
        }
    return ChatTitleState(
        visibleTitle = visibleChatTitle,
        instanceName = currentInstanceName,
        minimal = target.minimal,
        showPrivateBotIdentity = identityBot != null,
        activeChatProfile = identityBot ?: activeChatProfile,
        avatarBitmap = identityBot?.let(profiles.avatars::get),
        privateWorking = privateStatus == SessionDisplayStatus.Thinking,
        botLabel = botLabel,
        executionStatus = executionStatus,
        otherSessionsAttention = otherSessionsAttention,
        compactHeight = compactHeight,
        onOpenBotQuickPanel = onOpenBotQuickPanel,
    )
}

@Composable
internal fun ColumnScope.ChatTopBarChromeHost(
    chatPrep: RootActiveChatPrep,
    port: ChatTopBarChromePort,
    chatInput: ChatInputSession,
    splitChrome: ChatSplitChromeState,
    homeNav: RootHomeNavigationOwner,
    feedController: RootMessageFeedController,
    resultHost: RootResultAndInboxHost,
    displaySettings: TranscriptDisplaySettings,
    firstQuestionBanner: @Composable () -> Unit,
    openSidebar: () -> Unit,
    content: @Composable ColumnScope.(openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit) -> Unit,
) {
    val choices = chatInput.choices
    val bubbleAction = chatInput.bubbleAction
    val structuredActions = chatInput.structuredActions
    val target = chatPrep.target
    val transcriptTools = chatPrep.readingSession.transcriptTools
    val session = target.session
    val menuRevision = target.accessRevision
    val navigation = homeNav.navigation
    val resultAccess = resultHost.access
    val currentGroupWorking = target.room?.let { port.groups.history(it).working } == true
    val visibleChatTitle =
        target.room?.name
            ?: session.visiblePrivateTitle(target.showVerifiedHistory, LocalResources.current)
    val renameMutations = feedController.sidebarMutations

    fun currentChatItem(): SessionSidebarItem? =
        resolveCurrentChatSidebarItem(
            target = target,
            port = port,
            menuRevision = menuRevision,
            editRows = feedController.editRows,
        )

    var renaming by remember(session, target.capturedAuth, menuRevision) {
        mutableStateOf<ChatTitleRequest?>(null)
    }
    renaming?.let { request ->
        val item = request.current(currentChatItem())
        SessionEditDialog(
            ChatEdit.Rename,
            item,
            request.target.physical,
            renameMutations,
            resolveSidebarRowActionPolicy(item, false, renameMutations, null),
            initialTitle = request.argument,
            onSaved = request::clearCommand,
            recheck = { review ->
                if (renaming !== request || !port.access.canChat(session.botProfile)) {
                    null
                } else {
                    request.current(currentChatItem())?.takeIf { current ->
                        review.allows(
                            current,
                            resolveSidebarRowActionPolicy(current, false, renameMutations, null),
                        )
                    }
                }
            },
        ) { renaming = null }
    }
    val titleUi =
        resolveChatTopBarTitleState(
            target = target,
            port = port,
            currentInstanceName = feedController.currentInstanceName,
            currentGroupWorking = currentGroupWorking,
            compactHeight = splitChrome.compactHeight,
            visibleChatTitle = visibleChatTitle,
            taskSnapshot = resultAccess.taskSnapshot,
            onOpenBotQuickPanel = { bot ->
                if (target.isLockedTargetCurrent(port.groups) &&
                    target.canDisplayProfileNow(bot) &&
                    !target.isDeniedNow()
                ) {
                    homeNav.parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot))
                }
            },
        )
    val onBackToMessages: (() -> Unit)? =
        when {
            splitChrome.activeSplitPane != null -> splitChrome.onCloseSplitOrBackInPane
            navigation.canReturnFromChat(target.minimal) -> homeNav::backToMessages
            else -> null
        }
    firstQuestionBanner()
    if (!transcriptTools.isShareActive) {
        val renameItem = currentChatItem()
        val renamePolicy =
            resolveSidebarRowActionPolicy(renameItem, false, renameMutations, null)
        val renameKey = renameItem?.let(::resolveSidebarPhysicalSessionId)
        val renameTitleAction: (suspend (String) -> Result<Unit>)? =
            if (target.room == null &&
                target.showVerifiedHistory &&
                renameItem != null &&
                renameKey != null &&
                renamePolicy.canRename &&
                renameMutations.onRename != null
            ) {
                { newTitle ->
                    saveChatTitle(renameItem, currentChatItem(), renameMutations, newTitle)
                }
            } else {
                null
            }
        TopBar(
            title = titleUi.visibleTitle,
            instance = titleUi.instanceName,
            minimal = titleUi.minimal,
            onSearch = homeNav::openSearch,
            searchController = homeNav.parity.commandPaletteController,
            renameSessionKey =
                listOf(
                    session,
                    target.capturedAuth,
                    menuRevision,
                    renameKey,
                    renameKey?.first?.let(port.profiles::avatarGrant),
                ),
            renamePause = renamePolicy.shelfIssue.renamePause(),
            renameTitle = renameItem?.title,
            retainRename = {
                val owner = ChatMenuTarget(renameItem, renameMutations.retainEdit)
                val retained = { owner.accepts(currentChatItem()) }
                retained
            },
            onRenameTitle = renameTitleAction,
            botIdentity = {
                val bot = titleUi.activeChatProfile
                val openPanel = titleUi.onOpenBotQuickPanel
                if (titleUi.showPrivateBotIdentity && bot != null && openPanel != null) {
                    val context = LocalContext.current
                    val locale = LocalHermesLocale.current
                    val configuration = LocalConfiguration.current
                    val grantLabels =
                        remember(context, locale, configuration) {
                            locale.mobileGrantLabels(context)
                        }
                    AgentAvatarLongPressTarget(
                        profileId = bot,
                        size = 34.dp,
                        onClick = { openPanel(bot) },
                        onLongPress = { openPanel(bot) },
                        modifier = Modifier.size(48.dp).testTag("chat-bot-avatar"),
                        contentDescription = grantLabels.openPartnerQuickActions,
                        bitmap = titleUi.avatarBitmap,
                        working = titleUi.privateWorking,
                    )
                }
            },
            botLabel = titleUi.botLabel,
            execution = titleUi.executionStatus,
            otherSessionsAttention = titleUi.otherSessionsAttention,
            onOpenSidebar = openSidebar,
            onBackToMessages = onBackToMessages,
            splitOpen = splitChrome.activeSplitPane != null,
            onToggleSplit = splitChrome.onToggleSplit.takeIf { splitChrome.canToggleSplit },
            overflow = { showSplitInMenu ->
                if (titleUi.minimal) {
                    MinimalConversationMenu(
                        homeNav.sessionNavigation::newChat,
                        homeNav::navigateTab,
                        homeNav::openDirectory,
                    )
                } else {
                    key(
                        target.capturedAuth,
                        session.key,
                        target.room?.key,
                        menuRevision,
                        titleUi.activeChatProfile,
                    ) {
                        ChatOverflowMenu(
                            onNewChat = homeNav.sessionNavigation::newChat,
                            onDirectory = homeNav::openDirectory,
                            onRecents = openSidebar,
                            splitOpen = splitChrome.activeSplitPane != null,
                            onToggleSplit =
                                if (showSplitInMenu && splitChrome.canToggleSplit) {
                                    splitChrome.onToggleSplit
                                } else {
                                    null
                                },
                            bubbleOpen = SessionBubbleHost.current?.session === session,
                            onBubble = bubbleAction,
                            actions = structuredActions,
                            target = ::currentChatItem,
                            organization = port.organization,
                            mutations = renameMutations,
                            forkChildKeys = feedController.archivedForkChildKeys,
                        ) { tools, dismiss ->
                            SessionToolsSheet(
                                title = titleUi.visibleTitle,
                                settings = displaySettings,
                                actions = tools,
                                onDismiss = dismiss,
                                parameterState = chatPrep.authority.activeParamState,
                                onOpenModelParameters = choices.openModelParameters,
                                contextSummary = chatPrep.authority.activeContextSummary,
                                onOpenContextUsage = choices.openContextUsage,
                            ) {
                                val roomReview = resultAccess.roomResultReview()
                                if (roomReview != null) {
                                    RoomResultTool(roomReview, resultAccess.resultEntries) { result ->
                                        resultHost.coordinator.showResultDetails(result, dismiss)
                                    }
                                }
                                val editable = port.access.canEditTarget(session)
                                ConversationTools(
                                    profile =
                                        target.profile?.takeIf {
                                            target.historyReady && target.canDisplayProfileNow(it)
                                        },
                                    review = resultAccess.privateChatReview(),
                                    editable = editable,
                                    canUseQueue = target.room == null && editable,
                                    openOverlay = { targetOverlay ->
                                        dismiss()
                                        if (target.isLockedTargetCurrent(port.groups)) {
                                            homeNav.parity.openChatOverlay(targetOverlay)
                                        }
                                    },
                                    openPage = { targetRoute ->
                                        dismiss()
                                        if (target.isLockedTargetCurrent(port.groups)) {
                                            homeNav.parity.openRoute(targetRoute)
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            },
            compactHeight = titleUi.compactHeight,
        )
    }

    val openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit = { request, sameEditor ->
        renaming =
            ChatTitleRequest.open(
                request,
                currentChatItem(),
                renameMutations,
                sameEditor,
            )
        if (renaming == null && target.isLockedTargetCurrent(port.groups)) {
            session.queueNotice = "请先刷新对话列表，核对当前会话。"
        }
    }
    Box(Modifier.weight(1f).fillMaxWidth()) {
        Column(Modifier.fillMaxSize()) {
            content(openTitleRenameOrNotice)
        }
        RootTopSearchDropdownHost(
            controller = homeNav.parity.commandPaletteController,
            searchState = homeNav.searchState,
            searchHost = homeNav.searchHost,
            navigation = navigation,
            state = port.state,
            session = port.state.current,
            profiles = port.profiles,
            taskAccess = port.taskAccess,
            minimal = target.minimal,
            scheduleNavigation = homeNav.scheduleNavigation,
            scope = port.scope,
            drawer = homeNav.drawer,
            timelineReading = chatPrep.readingSession.timelineReading,
            revealQuestion = chatPrep.revealQuestion,
        )
    }
}
