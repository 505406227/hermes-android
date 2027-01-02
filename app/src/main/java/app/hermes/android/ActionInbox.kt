package app.hermes.android

import android.content.res.Resources

internal sealed interface InboxTarget {
    data class Prompt(
        val sessionKey: String,
        val startedAt: Long? = null,
        val section: String? = null,
        val location: TaskLocation? = null,
        val prompt: Part? = null,
    ) : InboxTarget

    data class Directory(
        val entry: DirectorySession,
        val owner: TaskOwner? = null,
    ) : InboxTarget

    data class Group(
        val room: HostedGroupRoom,
        val action: HostedGroupAction? = null,
        val pendingSend: Boolean = false,
    ) : InboxTarget
}

internal data class InboxItem(
    val source: String,
    val label: String,
    val detail: String,
    val target: InboxTarget,
)

internal fun InboxTarget.matches(selected: InboxTarget): Boolean =
    when (this) {
        is InboxTarget.Prompt -> selected is InboxTarget.Prompt && this == selected && prompt === selected.prompt
        is InboxTarget.Directory -> selected is InboxTarget.Directory && entry == selected.entry && owner == selected.owner
        is InboxTarget.Group ->
            selected is InboxTarget.Group &&
                room.profile == selected.room.profile &&
                room.key == selected.room.key &&
                pendingSend == selected.pendingSend &&
                (selected.action == null || action?.sameCard(selected.action) == true)
    }

internal fun Part.promptSection(): String? =
    when (this) {
        is Part.Approval -> "approval:$requestId"
        is Part.Clarify -> "clarify:$requestId"
        else -> null
    }

internal fun SessionState.pendingInboxTurn(
    isSessionDenied: (profile: String?, sessionId: String?) -> Boolean,
    allowed: (String?) -> Boolean,
): LiveTurn? {
    if (hostedRoomKey != null ||
        !allowed(botProfile) ||
        stale ||
        previewUnavailable ||
        isSessionDenied(botProfile, sessionId) ||
        isSessionDenied(botProfile, storedSessionId) ||
        isSessionDenied(botProfile, confirmedRealSid)
    ) {
        return null
    }
    return live?.takeUnless { it.finished }
}

internal fun privateInboxItems(
    sessions: Collection<SessionState>,
    directory: SessionDirectory,
    allowed: (String?) -> Boolean,
    resources: Resources,
): List<InboxItem> =
    privateInboxItems(
        sessions = sessions,
        directory = directory,
        isSessionDenied = { _, _ -> false },
        allowed = allowed,
        resources = resources,
    )

internal fun privateInboxItems(
    sessions: Collection<SessionState>,
    directory: SessionDirectory,
    isSessionDenied: (profile: String?, sessionId: String?) -> Boolean,
    allowed: (String?) -> Boolean,
    forkLinks: Collection<SessionForkLink> = emptyList(),
    resources: Resources,
): List<InboxItem> =
    buildList {
        val forkChildKeys = forkLinks.mapNotNullTo(mutableSetOf()) { it.childSessionId.takeIf(String::isNotBlank) }
        for (session in sessions) {
            val turn = session.pendingInboxTurn(isSessionDenied, allowed) ?: continue
            if (session.blocksPromptResponses(turn)) continue
            val source = listOfNotNull(session.botProfile, session.displayTitle).joinToString(" · ")
            for (part in turn.promptParts.filter(Part::pendingQuestionOrApproval)) {
                val target = InboxTarget.Prompt(session.key, turn.startedAt, part.promptSection())
                when (part) {
                    is Part.Approval -> add(InboxItem(source, "私聊待审批", part.safeSummary(resources), target))
                    is Part.Clarify -> {
                        val question = part.questions.firstOrNull { it.qid !in part.lockedAnswers } ?: part.questions.firstOrNull()
                        add(InboxItem(source, "Bot 追问", question?.question.orEmpty(), target))
                    }
                    else -> Unit
                }
            }
        }
        for (entry in directory.sessions()) {
            val profile = entry.sessionId.sessionProfile()
            val local = entry.findLocal(sessions, forkLinks)
            if (!allowed(profile) ||
                entry.activityIn(directory.activities, forkChildKeys) != NativeSessionActivity.Waiting ||
                local?.previewUnavailable == true ||
                isSessionDenied(profile, entry.sessionId) ||
                isSessionDenied(profile, entry.storedSessionId) ||
                (
                    local != null &&
                        (
                            isSessionDenied(local.botProfile, local.sessionId) ||
                                isSessionDenied(local.botProfile, local.storedSessionId) ||
                                isSessionDenied(local.botProfile, local.confirmedRealSid)
                        )
                )
            ) {
                continue
            }
            val turn = local?.live
            // The live card carries the settlement before the next directory activity update arrives.
            if (turn != null &&
                (turn.finished || turn.promptParts.isNotEmpty() || local.blocksPromptResponses(turn))
            ) {
                continue
            }
            val source = listOfNotNull(profile, entry.title).joinToString(" · ")
            add(InboxItem(source, "私聊待输入", "", InboxTarget.Directory(entry)))
        }
    }

internal fun groupInboxItems(
    room: HostedGroupRoom,
    actions: List<HostedGroupAction>,
    pendingDelivery: GroupMessageDelivery?,
    resources: Resources? = null,
): List<InboxItem> =
    buildList {
        if (pendingDelivery != null && pendingDelivery != GroupMessageDelivery.Accepted) {
            add(InboxItem(room.name, pendingDelivery.label, "", InboxTarget.Group(room, pendingSend = true)))
        }
        if (!room.needsAction) return@buildList
        if (actions.isEmpty()) add(InboxItem(room.name, "群聊待处理", "", InboxTarget.Group(room)))
        for (action in actions) {
            val label =
                when (action.kind) {
                    "approval" -> "群聊待审批"
                    "retry" -> "成员任务待重试"
                    "discard" -> "成员任务待确认"
                    else -> continue
                }
            val member = room.members.find { it.id == action.memberId }?.label ?: action.memberId
            val detail =
                action.approval
                    ?.let { info ->
                        when {
                            resources != null -> info.safeSummary(resources)
                            info.edit == null && !info.editUnavailable ->
                                sanitizeApprovalFreeText(info.description).ifBlank { sanitizeApprovalFreeText(info.command) }
                            else -> ""
                        }
                    }.orEmpty()
            add(
                InboxItem(
                    room.name,
                    label,
                    listOf(member, detail).filter(String::isNotBlank).joinToString(" · "),
                    InboxTarget.Group(room, action),
                ),
            )
        }
    }

internal fun HostedGroupAction.sameCard(other: HostedGroupAction): Boolean =
    kind == other.kind &&
        memberId == other.memberId &&
        taskId == other.taskId &&
        generation == other.generation &&
        requestId == other.requestId
