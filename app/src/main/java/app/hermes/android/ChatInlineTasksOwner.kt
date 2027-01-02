package app.hermes.android

import androidx.compose.runtime.Composable

@Composable
internal fun rememberChatInlineTasksSlice(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    homeNav: RootHomeNavigationOwner,
): ChatInlineTasksSlice {
    val session = target.session
    val activeChatProfile = target.profile
    val isPrivateAuthority = target.isPrivateAuthority
    return ChatInlineTasksSlice(
        toolFullOutputs =
            rememberToolFullOutputMap(
                session.displayHistory,
                session.live,
                port.sprint.visibleToolOutput(session),
            ),
        onLoadToolFullOutput =
            activeChatProfile?.takeIf { target.room == null }?.let { profile ->
                val bound = TimelineLocation(session.key, null).boundTo(session)
                val location = port.taskAccess.locate(session)
                val read: (Part.Tool) -> Unit = { part ->
                    if (target.isCurrent() &&
                        bound.belongsTo(session) &&
                        target.ownsTask(port.taskAccess, location, requireActionable = false)
                    ) {
                        port.sprint.loadToolFullOutput(
                            session,
                            profile,
                            part,
                            target.capturedAuth,
                            port::onUnauthorized,
                        )
                    }
                }
                read
            },
        subagentRoster =
            if (isPrivateAuthority && activeChatProfile != null) {
                port.sprint.subagentRosters[activeChatProfile]
                    .orEmpty()
                    .filterNot {
                        port.taskAccess.sessionHidden(
                            activeChatProfile,
                            it.sessionId,
                        )
                    }
            } else {
                emptyList()
            },
        teammateWaits =
            if (isPrivateAuthority && activeChatProfile != null) {
                port.sprint.teammateWaits[activeChatProfile].orEmpty()
            } else {
                emptyList()
            },
        onOpenTeammateTarget = { wait ->
            openTeammateTarget(
                wait = wait,
                expectedAuth = target.capturedAuth,
                currentAuth = { target.capturedAuth },
                isLogged = target::isAuthCurrent,
                canChangeTab = homeNav::canChangeTab,
                canDisplayProfile = { target.canDisplayProfileNow(it) },
                openBotDraft = { botProfile, auth ->
                    if (target.isAuthCurrent() && auth == target.capturedAuth) {
                        homeNav.sessionNavigation.openBotDraft(botProfile, auth)
                    } else {
                        false
                    }
                },
            )
        },
        btwExchanges =
            if (isPrivateAuthority) {
                port.sprint.btwExchanges[session.key].orEmpty()
            } else {
                emptyList()
            },
        onDismissBtw = { taskId -> port.sprint.dismissBtw(session.key, taskId) },
        backgroundTasks =
            if (isPrivateAuthority) {
                port.wave2.backgroundTasksBySession[session.key].orEmpty()
            } else {
                emptyList()
            },
        onDismissBackgroundTask = { taskId ->
            port.wave2.dismissBackgroundTask(session.key, taskId)
        },
        moaProgress = port.wave2.moaProgressBySession[session.key] ?: MoaTurnProgress(),
        moaReferencesByRowId = port.wave2.moaReferencesBySession[session.key].orEmpty(),
        moaAggregatorByRowId = port.wave2.moaAggregatorBySession[session.key].orEmpty(),
    )
}
