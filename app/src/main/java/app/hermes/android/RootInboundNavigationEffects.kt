package app.hermes.android

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext

/** Supersedes delayed pending openings if and only if inbound navigation succeeded. */
internal fun completeInboundNavigation(
    opened: Boolean,
    noticeOpenings: NoticeOpenings,
): Boolean {
    if (opened) noticeOpenings.supersede()
    return opened
}

@Composable
internal fun RootQuickReplyReturnEffect(
    activity: MainActivity,
    dashboardAccount: DashboardAccount?,
    state: ChatState,
    profiles: BotProfileStore,
    taskAccess: TaskAccess,
    access: RootSessionAccessPolicy,
    scheduleNavigation: ScheduleNavigation,
    noticeOpenings: NoticeOpenings,
    sessionOpener: WorkspaceSessionOpener,
) {
    val canListSessions = access::canListSessions
    val isSessionDenied = access::isSessionDenied
    val ctx = LocalContext.current
    LaunchedEffect(activity.pendingQuickReplyReturn, profiles.directoryVerified, state.logged) {
        val record = activity.pendingQuickReplyReturn ?: return@LaunchedEffect
        if (!state.logged || !profiles.directoryVerified) return@LaunchedEffect
        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
            Toast.makeText(ctx, "请先完成当前编辑。", Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        if (!activity.consumeQuickReplyReturn(record)) return@LaunchedEffect
        val activeAccount = dashboardAccount
        val matchesAccount =
            activeAccount != null &&
                externalHandoffAccountHash(activeAccount.storage.identity) == record.accountKeyHash &&
                activeAccount.api.origin
                    .toString()
                    .trimEnd('/') == record.origin.trimEnd('/')
        if (!matchesAccount ||
            !canListSessions(record.profile) ||
            taskAccess.sessionHidden(record.profile, record.sessionId)
        ) {
            Toast.makeText(ctx, "请连接原账号后打开原会话核对草稿。", Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            sessionOpener.openSession(
                id = record.sessionId,
                profile = record.profile,
            ) { target, directory ->
                target.botProfile == record.profile &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !isSessionDenied(target) &&
                    directory?.archived != true &&
                    directory?.allKnownKeys()?.any { taskAccess.sessionHidden(record.profile, it) } != true
            }
        if (completeInboundNavigation(opened, noticeOpenings)) {
            val current = state.current
            if (current.botProfile == record.profile &&
                current.sessionId == record.sessionId &&
                current.hostedRoomKey == null &&
                !current.placeholderSid &&
                !current.previewUnavailable &&
                !isSessionDenied(current) &&
                !taskAccess.sessionHidden(record.profile, record.sessionId)
            ) {
                current.absorbPendingExternalDrafts(
                    state.drafts,
                    localSessionSlot(record.profile, record.sessionId, localArchive = false),
                )
            }
        }
    }
}

@Composable
internal fun RootAgentProgressJumpEffect(
    activity: MainActivity,
    accountKey: String,
    api: Api,
    state: ChatState,
    profiles: BotProfileStore,
    taskAccess: TaskAccess,
    access: RootSessionAccessPolicy,
    parity: ParityRootState,
    scheduleNavigation: ScheduleNavigation,
    noticeOpenings: NoticeOpenings,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    openLocalEntry: (ConversationReads.Entry) -> Boolean,
    sessionOpener: WorkspaceSessionOpener,
) {
    val verifiedRoutes = access.verifiedRoutes
    val canListSessions = access::canListSessions
    val isSessionDenied = access::isSessionDenied
    val ctx = LocalContext.current
    val currentLocale by rememberUpdatedState(LocalHermesLocale.current)
    LaunchedEffect(
        activity.pendingAgentProgressJump,
        profiles.directoryVerified,
        profiles.directoryDenied,
        state.logged,
        state.restored,
        parity.agentProgressPublisher,
    ) {
        val route = activity.pendingAgentProgressJump ?: return@LaunchedEffect
        if (!state.logged) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast.makeText(ctx, AgentProgressCopy.staleJumpNoAccount(currentLocale, ctx), Toast.LENGTH_LONG).show()
            }
            return@LaunchedEffect
        }
        if (profiles.directoryDenied) {
            if (activity.consumeAgentProgressJump(route)) {
                Toast.makeText(ctx, AgentProgressCopy.staleJumpDenied(currentLocale, ctx), Toast.LENGTH_LONG).show()
            }
            return@LaunchedEffect
        }
        if (!state.restored || !profiles.directoryVerified) return@LaunchedEffect
        if (!activity.consumeAgentProgressJump(route)) return@LaunchedEffect
        val authorizedSet =
            filterAuthorizedProgressProfiles(
                profiles = verifiedRoutes,
                isDirectoryDenied = { prof -> !canListSessions(prof) },
            )
        val localCandidates =
            buildList {
                addAll(state.sessions.values)
                if (state.sessions[state.composer.key] !== state.composer) add(state.composer)
            }
        val localMatches =
            localCandidates.filter { target ->
                target.botProfile == route.profileKey &&
                    target.hostedRoomKey == null &&
                    !target.stale &&
                    !target.archivedKnown &&
                    !isSessionDenied(target) &&
                    (
                        target.sessionId == route.sessionKey ||
                            target.storedSessionId == route.sessionKey ||
                            target.key == route.sessionKey
                    )
            }
        val localTarget = localMatches.singleOrNull()
        val dirKey = profileSessionKey(route.profileKey, route.sessionKey)
        val dirMatches =
            state.directory.sessions().filter { row ->
                row.sessionId == dirKey || row.storedSessionId == dirKey
            }
        val dirTarget = dirMatches.singleOrNull()
        val validation =
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = accountKey,
                activeServerOrigin = api.origin.toString(),
                authorizedProfiles = authorizedSet,
                isExpiredOrDismissed = parity.agentProgressPublisher.isRouteDismissedOrSuperseded(route),
                isSessionValid = { profileKey, sessionKey, runKey ->
                    when {
                        localMatches.size > 1 || dirMatches.size > 1 -> false
                        localTarget != null -> {
                            val live = localTarget.live
                            val runValid =
                                isAgentProgressLocalRunValid(
                                    routeRunKey = runKey,
                                    routeSessionKey = sessionKey,
                                    liveRunKey = live?.startedAt?.toString(),
                                    liveFinished = live?.finished == true,
                                )
                            val dirBlocked =
                                dirTarget != null &&
                                    (
                                        dirTarget.archived ||
                                            !dirTarget.allowsWorkspaceTarget(profileKey) {
                                                taskAccess.sessionHidden(profileKey, it)
                                            }
                                    )
                            runValid && !dirBlocked
                        }
                        dirTarget != null ->
                            !dirTarget.archived &&
                                dirTarget.allowsWorkspaceTarget(profileKey) {
                                    taskAccess.sessionHidden(profileKey, it)
                                } &&
                                !taskAccess.sessionHidden(profileKey, sessionKey)
                        else -> false
                    }
                },
            )
        if (validation !is AgentProgressJumpValidation.Valid) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpDenied(currentLocale, ctx), Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpFinishEdit(currentLocale, ctx), Toast.LENGTH_LONG).show()
            return@LaunchedEffect
        }
        val opened =
            when {
                localTarget != null ->
                    openLocalEntry(
                        ConversationReads.Entry(localTarget, localSnapshot(localTarget)),
                    )
                dirTarget != null -> {
                    val sid = dirTarget.sessionId.rawSessionId().ifBlank { route.sessionKey }
                    sessionOpener.openSession(
                        id = sid,
                        profile = route.profileKey,
                    ) { target, directory ->
                        target.botProfile == route.profileKey &&
                            target.hostedRoomKey == null &&
                            !target.previewUnavailable &&
                            !isSessionDenied(target) &&
                            directory?.archived != true &&
                            directory?.allKnownKeys()?.any {
                                taskAccess.sessionHidden(route.profileKey, it)
                            } != true
                    }
                }
                else -> false
            }
        if (!completeInboundNavigation(opened, noticeOpenings)) {
            Toast.makeText(ctx, AgentProgressCopy.staleJumpOpenFailed(currentLocale, ctx), Toast.LENGTH_LONG).show()
        }
    }
}

@Composable
internal fun RootInboundDeepLinkHost(
    activity: MainActivity,
    state: ChatState,
    profiles: BotProfileStore,
    taskAccess: TaskAccess,
    access: RootSessionAccessPolicy,
    parity: ParityRootState,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    noticeOpenings: NoticeOpenings,
    recipient: (String) -> PrivateDraftRecipient?,
    sessionOpener: WorkspaceSessionOpener,
    placePrivateDraft: (PrivateDraftRecipient, String, List<ComposerAttachment>) -> Boolean,
    revealDestinationChat: () -> Unit,
    openBotDraft: (String, Int) -> Unit,
) {
    activity.pendingParityAction?.let { delivery ->
        InboundReviewHost(
            delivery = delivery,
            account = { activity.dashboard.account },
            state = state,
            profiles = profiles,
            access = taskAccess,
            recipient = recipient,
            claim = { activity.consumeInbound(delivery) },
            onPermissions = { parity.openRoute(ParityRoute.MobileGrants) },
            notify = { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() },
            onOpen = { review ->
                val opened =
                    resolveInboundDeepLinkOpen(
                        delivery = delivery,
                        review = review,
                        state = state,
                        taskAccess = taskAccess,
                        parity = parity,
                        navigation = navigation,
                        scheduleNavigation = scheduleNavigation,
                        canChat = access::canChat,
                        canEditTarget = access::canEditTarget,
                        isSessionDenied = access::isSessionDenied,
                        sessionOpener = sessionOpener,
                        placePrivateDraft = placePrivateDraft,
                        revealDestinationChat = revealDestinationChat,
                        openBotDraft = openBotDraft,
                    )
                completeInboundNavigation(opened, noticeOpenings)
            },
        )
    }
}

private fun resolveInboundDeepLinkOpen(
    delivery: InboundDelivery,
    review: InboundReview,
    state: ChatState,
    taskAccess: TaskAccess,
    parity: ParityRootState,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    canChat: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    sessionOpener: WorkspaceSessionOpener,
    placePrivateDraft: (PrivateDraftRecipient, String, List<ComposerAttachment>) -> Boolean,
    revealDestinationChat: () -> Unit,
    openBotDraft: (String, Int) -> Unit,
): Boolean {
    val owner = review.owner
    val profile = owner.profile
    if (!taskAccess.retains(owner) ||
        !scheduleNavigation.canLeaveWorkspace() ||
        !scheduleNavigation.canLeavePane()
    ) {
        return false
    }
    return when (val link = delivery.link) {
        is HermesDeepLink.PluginInstall ->
            parity.openForBot(ParityRoute.Plugins, owner, RouteFocus.InstallPlugin(link))
        is HermesDeepLink.SkillInstall ->
            parity.openForBot(ParityRoute.Plugins, owner, RouteFocus.InstallSkill(link))
        is HermesDeepLink.ConnectionsDone ->
            parity.openForBot(ParityRoute.HostedConnectors, owner)
        is HermesDeepLink.BlueprintInstantiate -> {
            navigation.showDetail(
                HermesWorkspace.Schedule(
                    sourceProfile = profile,
                    blueprint = link.blueprintName,
                    requestedOwner = owner,
                ),
            )
            true
        }
        is HermesDeepLink.Unsupported -> false
        is HermesDeepLink.Launch, null -> {
            val prompt = delivery.prompt
            val sid = delivery.sessionId
            val requested = review.session
            val targetSid =
                sid
                    ?: requested
                        ?.directory
                        ?.sessionId
                        ?.rawSessionId()
                        ?.takeIf(String::isNotBlank)
                    ?: requested
                        ?.local
                        ?.let { taskAccess.resolve(it)?.sessionId }
                        ?.takeIf(String::isNotBlank)
            when {
                targetSid != null && requested != null -> {
                    val local = requested.local?.let { taskAccess.resolve(it) }
                    val opened =
                        sessionOpener.openSession(
                            id = targetSid,
                            profile = profile,
                            draft = prompt,
                        ) { target, row ->
                            val directoryAllowed =
                                when {
                                    requested.directory != null -> row == requested.directory
                                    sid != null -> row == null
                                    else ->
                                        row == null ||
                                            (
                                                !row.archived &&
                                                    !row.isExternalChannel &&
                                                    !row.isUnknownSource &&
                                                    row.allowsWorkspaceTarget(profile) { !taskAccess.retains(owner, it) }
                                            )
                                }
                            val localAllowed =
                                sid != null ||
                                    (
                                        !target.archivedKnown &&
                                            !isExternalChannelSource(target.sourceChannel) &&
                                            target.hostedRoomKey == null &&
                                            !target.placeholderSid
                                    )
                            directoryAllowed &&
                                localAllowed &&
                                target.botProfile == profile &&
                                !target.stale &&
                                !isSessionDenied(target) &&
                                (requested.local == null || local === target) &&
                                taskAccess.retains(owner, targetSid) &&
                                (
                                    prompt == null ||
                                        canEditTarget(target) &&
                                        target.hostedRoomKey == null &&
                                        !target.workflow.writing &&
                                        !target.replacement.writing &&
                                        target.sideImageDispatch == null &&
                                        target.queue.steering?.keptDraft != true
                                )
                        }
                    if (!opened) return false
                }
                prompt != null -> {
                    val draft = review.draft ?: return false
                    if (!placePrivateDraft(draft, prompt, emptyList())) return false
                }
                review.origin != null -> {
                    if (taskAccess.resolve(review.origin) !== state.current) return false
                    revealDestinationChat()
                }
                delivery.mode == HermesLaunchTargetMode.NEW_CHAT ||
                    delivery.mode == HermesLaunchTargetMode.CHAT -> {
                    if (!canChat(profile)) return false
                    openBotDraft(profile, owner.login)
                    if (state.current !== state.composer || state.current.botProfile != profile) {
                        return false
                    }
                }
            }
            when (delivery.mode) {
                HermesLaunchTargetMode.FILES -> parity.openForBot(ParityRoute.WorkspaceFiles(), owner)
                HermesLaunchTargetMode.COMMAND_CENTER -> parity.openForBot(ParityRoute.CommandCenter, owner)
                HermesLaunchTargetMode.VOICE -> parity.openForBot(ParityRoute.LiveVoice, owner)
                else -> true
            }
        }
    }
}
