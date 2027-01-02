package app.hermes.android

import android.content.res.Resources

/** Live cards, executions and durable results are different objects, even for one conversation. */
internal fun LiveTurn.taskStage(): CommandCenterStage {
    val stream = native
    return when {
        stream?.stopping == true || stream?.held != null || stream?.recoveryAction != null -> CommandCenterStage.UNCONFIRMED
        promptParts.any(Part::pendingQuestionOrApproval) -> CommandCenterStage.WAITING_INPUT
        stream?.inputQueued == true -> CommandCenterStage.QUEUED
        parts.any { it is Part.Subagent && it.status.lowercase() in setOf("running", "active", "pending") } -> CommandCenterStage.DELEGATING
        parts.any { it is Part.Tool && it.isRunningProcess() } -> CommandCenterStage.TOOL_CALLING
        parts.any { it is Part.Reasoning && !it.done } -> CommandCenterStage.THINKING
        (parts.lastOrNull() as? Part.Text)?.text?.isNotEmpty() == true -> CommandCenterStage.STREAMING
        else -> CommandCenterStage.RUNNING
    }
}

internal fun TaskResult.nativeTaskRun(artifactCount: Int): CommandCenterRunInput? {
    val profile = source.profile ?: return null
    if (source.kind != ResultKind.Native) return null
    return CommandCenterRunInput(
        source.task,
        profile,
        sessionId = source.owner,
        sessionTitle = source.title,
        stage =
            when {
                interrupted -> CommandCenterStage.INTERRUPTED
                failed -> CommandCenterStage.FAILED
                else -> CommandCenterStage.COMPLETED
            },
        title = source.title.ifBlank { displayLabel },
        detail = displayLabel,
        artifactCount = artifactCount,
        updatedAtEpochMs = occurred,
        unread = unread,
        canContinue = true,
        canStop = false,
        result = this,
    )
}

internal fun buildParityCommandCenterSnapshot(
    serverOrigin: String,
    serverLabel: String,
    allowedProfiles: Set<String>,
    state: ChatState,
    access: TaskAccess,
    sprint: SprintWorkspaceController,
    results: List<TaskResult>,
    artifacts: List<SafeLibraryArtifact>,
    resources: Resources,
): CommandCenterSnapshot {
    val owners = allowedProfiles.mapNotNull { profile -> access.owner(profile)?.let { profile to it } }.toMap()
    val runs = mutableListOf<CommandCenterRunInput>()
    val approvals = mutableListOf<CommandCenterApprovalInput>()
    val questions = mutableListOf<CommandCenterClarifyInput>()
    val known = mutableSetOf<String>()

    fun permitted(
        profile: String,
        sid: String,
    ) = owners[profile]?.let { access.retains(it, sid) } == true
    val artifactCounts = artifacts.filter { it.group == null }.groupingBy { it.profile to it.sessionId }.eachCount()
    for (session in (state.sessions.values + state.composer).distinctBy { it.key }) {
        if (session.hostedRoomKey != null || session.placeholderSid || session.previewUnavailable) continue
        val turn = session.live?.takeUnless { it.finished } ?: continue
        val location = access.locate(session) ?: continue
        val profile = location.owner.profile
        if (owners[profile] != location.owner) continue
        val sid = location.sessionId.orEmpty()
        val title = session.displayTitle.ifBlank { "新对话" }
        listOfNotNull(location.sessionId, location.historySessionId, session.confirmedRealSid)
            .forEach { known += profileSessionKey(profile, it) }
        var addedPrompt = false
        if (!session.blocksPromptResponses(turn)) {
            for (part in turn.promptParts.filter(Part::pendingQuestionOrApproval)) {
                when (part) {
                    is Part.Approval -> {
                        addedPrompt = true
                        approvals +=
                            CommandCenterApprovalInput(
                                part.requestId,
                                profile,
                                sessionId = sid,
                                sessionTitle = title,
                                summary = part.safeSummary(resources),
                                createdAtEpochMs = turn.startedAt,
                                expiresAtEpochMs = part.expiresAt,
                                location = location,
                                prompt = part,
                            )
                    }
                    is Part.Clarify -> {
                        addedPrompt = true
                        val pending = part.questions.filterNot { it.qid in part.lockedAnswers }
                        questions +=
                            CommandCenterClarifyInput(
                                part.requestId,
                                profile,
                                sessionId = sid,
                                sessionTitle = title,
                                question = (pending.firstOrNull() ?: part.questions.firstOrNull())?.question.orEmpty(),
                                pendingQuestionCount = pending.size,
                                createdAtEpochMs = turn.startedAt,
                                expiresAtEpochMs = part.promptExpiry(),
                                location = location,
                                prompt = part,
                            )
                    }
                    else -> Unit
                }
            }
        }
        val children = turn.parts.filterIsInstance<Part.Subagent>().distinctBy { it.subagentId }
        val stage = if (session.feedback.pendingStop() == null) turn.taskStage() else CommandCenterStage.UNCONFIRMED
        if (!(addedPrompt && stage == CommandCenterStage.WAITING_INPUT)) {
            runs +=
                CommandCenterRunInput(
                    runId = location.admission?.takeIf { it.isNotBlank() } ?: taskKey(session.key, turn.startedAt.toString()),
                    profile = profile,
                    sessionId = sid,
                    sessionTitle = title,
                    stage = stage,
                    title = title,
                    subagentCount = children.size,
                    activeSubagentCount = children.count { it.status.lowercase() in setOf("running", "active", "pending") },
                    artifactCount = artifactCounts[profile to (location.historySessionId ?: sid)] ?: 0,
                    updatedAtEpochMs = turn.startedAt,
                    location = location,
                    canStop = session.canRequestStop(turn),
                )
        }
    }
    for (entry in state.directory.sessions()) {
        val activity = entry.activityIn(state.directory.activities)
        val activeFromActivity =
            activity in
                setOf(
                    NativeSessionActivity.Starting,
                    NativeSessionActivity.Working,
                    NativeSessionActivity.Waiting,
                )
        if ((!entry.running && !activeFromActivity) ||
            activity == NativeSessionActivity.Idle ||
            entry.sessionId in known ||
            entry.aliases.any(known::contains)
        ) {
            continue
        }
        val profile = entry.sessionId.sessionProfile() ?: continue
        val sid = entry.sessionId.rawSessionId()
        if (!permitted(profile, sid) || entry.aliases.any { !permitted(profile, it.rawSessionId()) }) continue
        val stage =
            when (activity) {
                NativeSessionActivity.Waiting -> CommandCenterStage.WAITING_INPUT
                NativeSessionActivity.Starting -> CommandCenterStage.QUEUED
                else -> CommandCenterStage.RUNNING
            }
        runs +=
            CommandCenterRunInput(
                runId = taskKey("directory", sid, entry.startedAt.toString()),
                profile = profile,
                sessionId = sid,
                sessionTitle = entry.title,
                title = entry.title.ifBlank { "未命名对话" },
                stage = stage,
                updatedAtEpochMs = entry.lastActiveAt * 1000L,
                canStop = false,
            )
    }
    for (result in results) {
        val source = result.source
        val profile = source.profile ?: continue
        val run = result.nativeTaskRun(artifactCounts[profile to source.storedId] ?: 0) ?: continue
        if (!permitted(profile, source.owner) || !permitted(profile, source.storedId)) continue
        runs.removeAll { it.profile == profile && it.sessionId == source.owner && it.runId == source.task }
        runs += run
    }
    val local =
        CommandCenterServerSlice(
            serverOrigin,
            serverLabel,
            owners.keys,
            runs,
            approvals,
            questions,
            scheduledResults =
                deduplicateRoutinesInboxItems(
                    sprint.routinesSnapshots.filterKeys { it in owners.keys }.flatMap { (profile, snapshot) ->
                        snapshot.items.filter { it.profile == profile && permitted(profile, it.sessionId) }
                    },
                ),
            owners = owners,
        )
    return CommandCenterAggregator.aggregate(listOf(local)).copy(localSlice = local, lastSyncedEpochMs = 0L)
}
