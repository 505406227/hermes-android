package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import kotlinx.coroutines.CompletableDeferred

internal data class ParitySessionContext(
    val parityBot: String,
    val parityBotLabel: String,
    val parityAuthBots: List<Pair<String, String>>,
    val parityWorkgroups: List<HostedGroupRoom>,
    val parityCurrentModel: String?,
    val localAgentProgressRuns: List<LocalAgentRunProgress>,
    val activeAccountIdentity: String,
)

@Composable
internal fun rememberParitySessionContext(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
): ParitySessionContext {
    val state = identity.state
    val api = identity.api
    val accountKey = identity.accountKey
    val dashboardAccount = identity.dashboardAccount
    val access = workspace.access
    val profiles = workspace.profiles
    val sprint = workspace.sprint
    val taskAccess = workspace.taskAccess
    val primaryBot = profiles.directory?.defaultProfile
    val verifiedRoutes = access.verifiedRoutes
    val parityBot = state.current.botProfile?.takeIf(access::canDisplayProfile) ?: primaryBot ?: "default"
    val parityBotLabel = profiles.summaries[parityBot]?.label?.takeIf(String::isNotBlank) ?: parityBot
    val parityAuthBots = authorizedBotPairs(verifiedRoutes, profiles.summaries)
    val parityWorkgroups =
        groups.rooms.filter { access.canDisplayProfile(it.profile) && groups.canReadRoom(it) }
    val parityCurrentModel =
        sprint.sessionParameters[state.current.key]?.model?.ifBlank { null }
            ?: sprint.modelCatalogFor(parityBot)?.currentModel?.ifBlank { null }
    val localAgentProgressRuns by
        remember(state, taskAccess, sprint, profiles, verifiedRoutes, accountKey, api.origin, access) {
            derivedStateOf(structuralEqualityPolicy()) {
                val botLabels =
                    verifiedRoutes.associateWith { prof ->
                        profiles.summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof
                    }
                val allowedProfiles =
                    filterAuthorizedProgressProfiles(
                        profiles = verifiedRoutes,
                        isDirectoryDenied = { prof ->
                            !canDisplayBotProfile(
                                prof,
                                profiles.directory,
                                profiles.directoryVerified,
                                profiles.directoryDenied,
                            ) ||
                                sprint.isDirectoryDenied(prof)
                        },
                    )
                collectLocalAgentRunProgress(
                    sessions = (state.sessions.values + state.composer).distinctBy { it.key },
                    allowedProfiles = allowedProfiles,
                    activeServerOrigin = normalizeProgressOrigin(api.origin.toString()),
                    activeAccountId = accountKey,
                    botLabels = botLabels,
                    locateSession = taskAccess::locate,
                    isSessionDenied = access::isSessionDenied,
                )
            }
        }
    val activeAccountIdentity = dashboardAccount?.storage?.identity ?: accountKey
    return ParitySessionContext(
        parityBot = parityBot,
        parityBotLabel = parityBotLabel,
        parityAuthBots = parityAuthBots,
        parityWorkgroups = parityWorkgroups,
        parityCurrentModel = parityCurrentModel,
        localAgentProgressRuns = localAgentProgressRuns,
        activeAccountIdentity = activeAccountIdentity,
    )
}

internal fun stopParityTurn(
    location: TaskLocation,
    taskAccess: TaskAccess,
    onStopTurn: (SessionState, LiveTurn) -> Unit,
): TaskReceipt {
    val target = taskAccess.actionable(location)
    val turn = target?.live
    if (target == null || turn == null || !target.canRequestStop(turn)) {
        return TaskReceipt.Refused("任务已变化。请重新核对。")
    }
    val localOnly = target.stillBeforeSubmission(turn)
    onStopTurn(target, turn)
    val pending = target.feedback.pendingStop()
    return when {
        pending?.stopDispatched == true -> TaskReceipt.Acknowledged(pending.text)
        pending != null -> TaskReceipt.Unconfirmed(pending.text)
        localOnly && target.live !== turn && target.nativePending == null -> TaskReceipt.Completed("已取消本机发送。")
        else -> TaskReceipt.Unconfirmed("尚未确认任务状态。请核对原会话。")
    }
}

internal suspend fun runScheduledParityRecovery(
    ticket: RecoveryTicket,
    task: ArmedRetryTask,
    scheduler: RetryAfterScheduler,
    taskAccess: TaskAccess,
    botPreferences: BotProfilePreferences,
    connectNative: (
        target: SessionState,
        turn: LiveTurn,
        onAdmissionOutcome: (Result<Unit>) -> Unit,
        expectedSessionEpoch: Long?,
        retryTicket: RecoveryTicket,
        allowRetry: () -> Boolean,
    ) -> Unit,
): Result<Unit> {
    val target = taskAccess.actionable(ticket.target)
    val turn = target?.live
    if (target == null ||
        turn == null ||
        !ticket.sameOperation(task) ||
        !scheduler.executing(task) ||
        !ticket.eligible(taskAccess)
    ) {
        return Result.failure(ApiException("原任务已变化。请先核对记录。"))
    }
    val savedPrompt = target.nativePending
    val targetProfile = target.botProfile
    if (savedPrompt != null &&
        !savedPrompt.hasSubmissionRisk &&
        savedPrompt.phonePrompt.isNotBlank() &&
        targetProfile != null &&
        !botPreferences
            .prompts(targetProfile)
            .matchesPromptSnapshot(
                savedPrompt.phonePrompt,
                savedPrompt.phonePromptFingerprint,
                savedPrompt.phonePromptFirst,
            )
    ) {
        return Result.failure(
            ApiException(
                "手机附加说明或自定义块设置已变更，已取消旧预约并保留原稿。",
                httpCode = 403,
                maybeAccepted = false,
            ),
        )
    }
    val receipt = CompletableDeferred<Result<Unit>>()
    connectNative(
        target,
        turn,
        { receipt.complete(it) },
        ticket.target.sessionEpoch,
        ticket,
        { scheduler.executing(task) },
    )
    return receipt.await()
}

internal fun useOnboardingExampleDraft(
    destination: ExampleDestination,
    text: String,
    state: ChatState,
    parity: ParityRootState,
    profiles: BotProfileStore,
    scheduleNavigation: ScheduleNavigation,
    access: RootSessionAccessPolicy,
    revealDestinationChat: () -> Unit,
): Int? {
    if (!state.logged || parity.activeRoute != ParityRoute.OnboardingReplay) {
        return R.string.parity_guide_sign_in_changed
    }
    val current = state.current
    val profile = current.botProfile ?: profiles.directory?.defaultProfile
    val grant = profile?.takeIf(profiles::canStartChat)?.let(profiles::avatarGrant)
    val editable = access.canEditTarget(current) && !access.crossesForkBoundary(current)
    destination.rejection(current, state.authGeneration, profile.orEmpty(), grant, editable)?.let { return it }
    if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
        return R.string.parity_guide_pending_edit
    }
    if (!current.appendToDraft(text)) return R.string.parity_guide_save_draft
    revealDestinationChat()
    return null
}
