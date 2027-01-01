package app.hermes.android

import androidx.compose.runtime.Composable

@Composable
internal fun rememberChatInlineTasksSlice(
    target: ActiveChatSessionTarget,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    taskAccess: TaskAccess,
    canChangeTab: () -> Boolean,
    openBotDraft: (String, Int) -> Boolean,
    handle401: (Int) -> Unit,
): ChatInlineTasksSlice {
    val session = target.session
    val activeChatProfile = target.profile
    val isPrivateAuthority = target.isPrivateAuthority
    return ChatInlineTasksSlice(
        toolFullOutputs =
            rememberToolFullOutputMap(
                session.displayHistory,
                session.live,
                sprint.visibleToolOutput(session),
            ),
        onLoadToolFullOutput =
            activeChatProfile?.takeIf { target.room == null }?.let { profile ->
                val bound = TimelineLocation(session.key, null).boundTo(session)
                val location = taskAccess.locate(session)
                val read: (Part.Tool) -> Unit = { part ->
                    if (target.isCurrent() &&
                        bound.belongsTo(session) &&
                        target.ownsTask(taskAccess, location, requireActionable = false)
                    ) {
                        sprint.loadToolFullOutput(
                            session,
                            profile,
                            part,
                            target.capturedAuth,
                            handle401,
                        )
                    }
                }
                read
            },
        subagentRoster =
            if (isPrivateAuthority && activeChatProfile != null) {
                sprint.subagentRosters[activeChatProfile]
                    .orEmpty()
                    .filterNot {
                        taskAccess.sessionHidden(
                            activeChatProfile,
                            it.sessionId,
                        )
                    }
            } else {
                emptyList()
            },
        teammateWaits =
            if (isPrivateAuthority && activeChatProfile != null) {
                sprint.teammateWaits[activeChatProfile].orEmpty()
            } else {
                emptyList()
            },
        onOpenTeammateTarget = { wait ->
            openTeammateTarget(
                wait = wait,
                expectedAuth = target.capturedAuth,
                currentAuth = { target.capturedAuth },
                isLogged = target::isAuthCurrent,
                canChangeTab = canChangeTab,
                canDisplayProfile = { target.canDisplayProfileNow(it) },
                openBotDraft = openBotDraft,
            )
        },
        btwExchanges =
            if (isPrivateAuthority) {
                sprint.btwExchanges[session.key].orEmpty()
            } else {
                emptyList()
            },
        onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
        backgroundTasks =
            if (isPrivateAuthority) {
                wave2.backgroundTasksBySession[session.key].orEmpty()
            } else {
                emptyList()
            },
        onDismissBackgroundTask = { taskId ->
            wave2.dismissBackgroundTask(session.key, taskId)
        },
        moaProgress = wave2.moaProgressBySession[session.key] ?: MoaTurnProgress(),
        moaReferencesByRowId = wave2.moaReferencesBySession[session.key].orEmpty(),
        moaAggregatorByRowId = wave2.moaAggregatorBySession[session.key].orEmpty(),
    )
}
