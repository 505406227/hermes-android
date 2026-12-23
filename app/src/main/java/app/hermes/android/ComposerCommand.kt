package app.hermes.android

/** A particular editor revision, not just equal text in a newly selected conversation. */
internal class ComposerCommandDraft(
    val session: SessionState,
    private val permitted: () -> Boolean,
) {
    private val editor = session.composerEditor.text
    private val slot = session.composerSlot
    private val profile = session.botProfile
    private val identity = session.sessionId
    private val turn = session.live
    private val revision = session.accessRevision
    private val history = session.appliedHistory
    private val messages = session.messages
    private val finished = turn?.finished
    val files = session.draftAttachments
    val queue = session.queue
    val input = editor.toString()

    fun ownsTarget() =
        session.composerSlot == slot &&
            session.botProfile == profile &&
            session.sessionId == identity &&
            session.live === turn &&
            turn?.finished == finished &&
            session.accessRevision == revision &&
            !session.directoryViewOnly &&
            !session.stale &&
            !session.previewUnavailable &&
            session.hostedRoomKey == null &&
            permitted()

    fun current() =
        ownsTarget() &&
            session.composerEditor.text === editor &&
            session.queue === queue &&
            session.draftAttachments === files &&
            !session.workflow.writing &&
            !session.replacement.writing &&
            session.sideImageDispatch == null &&
            queue.steering?.keptDraft != true

    fun sameHistory() =
        current() &&
            history == session.appliedHistory &&
            session.messages === messages &&
            session.historyRequest == null &&
            !session.showingPreview

    fun place(text: String): Boolean = current() && session.saveComposer(queue, text)

    fun discardWaiting(): Boolean =
        current() &&
            queue.clearableCount > 0 &&
            queue.steering == null &&
            !session.holdingQueue &&
            session.saveComposer(queue.discardWaiting(), "")

    fun enqueue(body: String): Boolean =
        current() &&
            (body.isNotBlank() || files.isNotEmpty()) &&
            session.enqueuePrompt(body, consumedInput = input)
}

internal class ComposerCommand(
    val draft: ComposerCommandDraft,
    val spec: SlashCommandSpec,
    val selected: Boolean,
) {
    val id get() = spec.id
    val argument =
        if (selected) {
            ""
        } else {
            draft.input
                .trim()
                .dropWhile { !it.isWhitespace() }
                .trim()
        }

    fun issue(): String? =
        when {
            !draft.current() -> "会话或草稿已变化。请重新选择。"
            spec.issue != null -> spec.issueText ?: spec.issue.reason
            !selected && id == SlashCommandId.Stop && (draft.files.isNotEmpty() || draft.queue.hasSources) ->
                "停止任务不会发送附件或引用。请使用停止按钮。"
            argument.isNotEmpty() && !acceptsArgument -> "请单独使用 " + spec.command + "。原稿已保留。"
            id in setOf(SlashCommandId.Undo, SlashCommandId.Rewind) &&
                (draft.files.isNotEmpty() || draft.queue.hasSources) -> "请先处理草稿中的附件和引用，再回退对话。"
            draft.queue.hasSources && id in sendsContent && id != SlashCommandId.Queue -> "这条指令不能携带引用。请移除引用或将消息排队。"
            draft.files.isNotEmpty() && id in sendsContent && id !in fileCommands -> "这条指令不能携带附件。请移除附件或将消息排队。"
            else -> null
        }

    private val acceptsArgument get() =
        id in sendsContent || id == SlashCommandId.Title || id == SlashCommandId.Timestamps || id == SlashCommandId.Handoff

    fun prefix() = draft.place(spec.command + " ")

    fun open(action: () -> Unit) {
        if (draft.place("")) action()
    }

    companion object {
        private val fileCommands =
            setOf(
                SlashCommandId.Queue,
                SlashCommandId.Steer,
                SlashCommandId.Btw,
                SlashCommandId.Bg,
                SlashCommandId.Review,
                SlashCommandId.Refine,
            )
        private val sendsContent =
            fileCommands +
                setOf(
                    SlashCommandId.Moa,
                    SlashCommandId.Goal,
                    SlashCommandId.Loop,
                    SlashCommandId.Plan,
                )
    }
}

internal fun NativeComposerActions.queueCommand(command: ComposerCommand): Boolean {
    val draft = command.draft
    val target = access.locate(session) ?: return false
    return session === draft.session &&
        state.current === session &&
        access.actionable(target) === session &&
        access.maySubmit(target) &&
        owner.allowed() &&
        draft.enqueue(command.argument)
}

internal fun NativeComposerActions.steerCommand(command: ComposerCommand): String? {
    val draft = command.draft
    val target = access.locate(session)
    val route = access.routeEpoch
    val turn = session.live
    if (target == null ||
        turn == null ||
        session !== draft.session ||
        state.current !== session ||
        !draft.current() ||
        draft.queue.hasSources ||
        draft.files.isNotEmpty() ||
        command.argument.isBlank()
    ) {
        return "任务或草稿已变化。请重新选择。"
    }
    access.interjectionIssue(target, session, route)?.let { return it }
    var staged = false
    steerPrompt(
        state,
        session,
        turn,
        command.argument,
        separateDraft = true,
        commandInput = draft.input,
        onStaged = { staged = true },
        allowSend = {
            (if (staged) draft.ownsTarget() else draft.current()) &&
                owner.allowed() &&
                state.current === session &&
                access.interjectionIssue(target, session, route, staged) == null
        },
    )
    return if (staged) null else "未能插话。请核对本轮任务和手机存储。"
}

internal fun nextMessageTimeDisplay(
    current: Boolean,
    argument: String,
): Boolean? =
    when (argument.lowercase()) {
        "", "toggle" -> !current
        "on" -> true
        "off" -> false
        "status" -> current
        else -> null
    }
