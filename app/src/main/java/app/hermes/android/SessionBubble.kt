package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** One attachment to one conversation. Never resolve "the current chat" when the user presses Send. */
internal class BubbleTarget(
    val session: SessionState,
) {
    private val profile = session.botProfile
    private val accessRevision = session.accessRevision
    private var stored = session.historySessionId
    private var liveId = session.sessionId

    fun matches(candidate: SessionState?): Boolean {
        if (candidate !== session ||
            session.botProfile != profile ||
            session.accessRevision != accessRevision ||
            profile.isNullOrBlank() ||
            session.directoryViewOnly ||
            session.hostedRoomKey != null ||
            session.stale ||
            session.placeholderSid ||
            session.previewUnavailable
        ) {
            return false
        }
        if (stored != null && session.historySessionId != stored && (session.sessionId != liveId || liveId == null)) return false
        if (liveId == null && session.sessionId != null) liveId = session.sessionId
        if (stored == null || stored == liveId && session.sessionId == liveId) stored = session.historySessionId
        return stored == session.historySessionId
    }
}

internal data class BubbleRecovery(
    val text: String,
    val uncertain: Boolean,
)

internal fun appendBubbleDictation(
    original: String,
    phrase: String,
): String = original + phrase

/** This is a review cue, never a truncation or submission limit. */
internal fun String.isLongBubbleText(): Boolean = length > 4096

/** The preferences are account-local. Compare the exact revision so a closing host cannot erase a newer edit. */
internal class BubbleDraftStore(
    preferences: SharedPreferences,
    private val currentKey: () -> String?,
) {
    constructor(prefs: SharedPreferences, key: String) : this(prefs, { key })

    private val prefs = ChatPreferences.of(preferences)
    private var expected = currentKey()?.let { prefs.getString(it, null) }

    fun read(): BubbleRecovery? =
        expected?.let { raw ->
            runCatching {
                val json = JSONObject(raw)
                BubbleRecovery(json.getString("text"), json.optBoolean("sending"))
            }.getOrNull()
        }

    fun update(
        value: String,
        sending: Boolean = false,
        sync: Boolean = false,
    ): Boolean =
        prefs.writing {
            val key = currentKey() ?: return@writing false
            if (expected != prefs.getString(key, null)) return@writing false
            val editor = prefs.edit()
            val next =
                if (value.isEmpty()) {
                    null
                } else {
                    JSONObject()
                        .put("id", Api.newIdempotencyKey())
                        .put("text", value)
                        .put("sending", sending)
                        .toString()
                }
            if (next == null) editor.remove(key) else editor.putString(key, next)
            val saved =
                if (sync) {
                    editor.commit()
                } else {
                    editor.apply()
                    true
                }
            if (saved || prefs.getString(key, null) == next) expected = next
            saved
        }
}

internal class BubbleDraft {
    private var store: BubbleDraftStore? = null
    var recovery by mutableStateOf<BubbleRecovery?>(null)
        private set
    private var value by mutableStateOf("")
    var text: String
        get() = value
        set(next) {
            if (recovery != null || sending) return
            value = next
            failure = SAVE_FAILED.takeIf { store?.update(next) == false }
        }

    fun bind(authorized: BubbleDraftStore) {
        store = authorized
        recovery = authorized.read()
    }

    fun resolveRecovery(restore: Boolean) {
        val saved = recovery ?: return
        val next = if (restore) saved.text else ""
        if (store?.update(next, sync = true) != true) {
            failure = SAVE_FAILED
            return
        }
        recovery = null
        value = next
        failure = null
    }

    var sending by mutableStateOf(false)
        private set
    var failure by mutableStateOf<String?>(null)
        private set

    suspend fun send(deliver: suspend (String) -> Boolean): Boolean {
        val raw = text
        if (sending || recovery != null || raw.isBlank()) return false
        if (store?.update(raw, sending = true, sync = true) == false) {
            failure = SAVE_FAILED
            return false
        }
        sending = true
        failure = null
        try {
            val accepted = deliver(raw.trim())
            if (accepted && value == raw) value = ""
            val stored = store?.update(value, sync = true) != false
            failure =
                when {
                    accepted && !stored -> "追问已交给原会话，气泡草稿清理未确认。请先查看原会话，避免重复发送"
                    !stored -> SAVE_FAILED
                    !accepted -> "没能发送，草稿已保留"
                    else -> null
                }
            return accepted
        } finally {
            sending = false
        }
    }

    private companion object {
        const val SAVE_FAILED = "气泡草稿未能保存，请先复制内容，再回原会话核对"
    }
}

/** Only the text about to be sent from the bubble participates in routing. */
internal fun SessionState.bubbleAction(preference: RunningInput): ComposerAction? {
    if (directoryViewOnly ||
        previewUnavailable ||
        stale ||
        placeholderSid ||
        hostedRoomKey != null ||
        queue.paused ||
        holdingQueue ||
        preparingPhonePrompt ||
        attachmentState == AttachmentState.Attaching ||
        attachmentState == AttachmentState.Unattachable ||
        projectStart != null ||
        pendingInquiry != null ||
        desktopUnconfirmed
    ) {
        return null
    }
    val turn = live
    if (turn == null && queue.entries.isEmpty()) {
        return ComposerAction.Send.takeIf { nativePending == null && canSubmitInDirectory() }
    }
    val native = turn?.native
    val canSteer =
        feedback.pendingStop() == null &&
            turn != null &&
            !turn.finished &&
            native?.canControl == true &&
            native.generation != null &&
            !native.steering &&
            !native.stopping &&
            !sessionId.isNullOrBlank() &&
            queue.steering == null &&
            turn.parts.none { it.pendingQuestionOrApproval() }
    return if (canSteer && preference == RunningInput.Interject) ComposerAction.Interject else ComposerAction.Queue
}

/** Only actual answers. Neither the prompt, processing log, private reasoning nor tool outputs belong here. */
internal fun SessionState.bubbleAnswer(): String? {
    live?.let { turn ->
        return (turn.parts.lastOrNull { it is Part.Text && it.text.isNotBlank() } as? Part.Text)?.text
    }
    return displayHistory.lastOrNull { it.role == "assistant" || it.role == "user" }?.replyBodyForActions()
}

/** A bubble owns neither the conversation's editor nor its pending uploads, quote or selection. */
internal suspend fun deliverBubbleText(
    session: SessionState,
    text: String,
    preference: RunningInput,
    steer: (LiveTurn, String) -> Unit,
    start: suspend (String) -> Boolean,
): Boolean {
    if (text.isBlank()) return false
    val action = session.bubbleAction(preference) ?: return false
    if (action == ComposerAction.Send) return start(text)
    val turn = session.live
    // Stage the bubble as its own queue card. Steer can then remove only that card.
    if (!session.enqueuePrompt(text, attachments = emptyList(), consumeDraft = false, fromBubble = true)) return false
    if (turn != null && action == ComposerAction.Interject) {
        val id =
            session.queue.entries
                .last()
                .id
        steer(turn, id)
        if (session.queue.entries.any { it.id == id }) {
            session.saveComposer(session.queue.pauseWaiting())
            session.queueNotice = "插话未发出，已单独保留在暂停的待发列表"
        }
    }
    return true
}

internal fun isChatBubbleAllowed(
    target: ActiveChatSessionTarget,
    candidate: SessionState,
    groups: HostedGroups,
    currentDashboardAccount: DashboardAccount?,
    expectedDashboardAccount: DashboardAccount?,
): Boolean =
    candidate === target.session &&
        !target.minimal &&
        target.isAuthCurrent() &&
        candidate.accessRevision == target.accessRevision &&
        candidate.botProfile == target.sessionBotProfile &&
        expectedDashboardAccount != null &&
        currentDashboardAccount === expectedDashboardAccount &&
        target.canChatNow(candidate.botProfile) &&
        target.canEditTargetNow(candidate) &&
        !target.isDeniedNow(candidate) &&
        candidate.hostedRoomKey == null &&
        candidate.projectStart == null &&
        candidate.pendingInquiry == null &&
        target.roomSlotOf(candidate)?.let(groups::roomForDraft) == null

internal suspend fun deliverChatBubbleText(
    target: ActiveChatSessionTarget,
    state: ChatState,
    session: SessionState,
    text: String,
    preference: RunningInput,
    turnCommands: RootTurnCommands,
): Boolean {
    fun canDeliver(): Boolean =
        session === target.session &&
            !target.minimal &&
            target.isAuthCurrent() &&
            session.accessRevision == target.accessRevision &&
            session.botProfile == target.sessionBotProfile &&
            session.hostedRoomKey == null &&
            target.canChatNow(session.botProfile) &&
            target.canEditTargetNow(session) &&
            !target.isDeniedNow(session)
    if (!canDeliver()) return false
    return deliverBubbleText(
        session = session,
        text = text,
        preference = preference,
        steer = { turn, card ->
            steerPrompt(state, session, turn, text, card, allowSend = ::canDeliver)
        },
    ) { message ->
        turnCommands.sendPlainText(
            session,
            message,
            Api.newIdempotencyKey(),
        )
    }
}

@Composable
internal fun rememberChatBubbleAction(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    activity: MainActivity,
    turnCommands: RootTurnCommands,
    homeNav: RootHomeNavigationOwner,
    reads: ConversationReads,
    localSnapshot: (SessionState) -> UnreadSnapshot,
): (() -> Unit)? {
    val session = target.session
    val dashboardAccount = port.dashboardAccount
    return key(
        target.capturedAuth,
        session.key,
        target.room?.key,
        target.accessRevision,
        target.profile,
        target.minimal,
        dashboardAccount,
    ) {
        if (!target.minimal && target.room == null && dashboardAccount != null) {
            rememberBubbleAction(
                activity,
                port.state,
                session,
                preference = port::runningInput,
                allowed = { s ->
                    isChatBubbleAllowed(
                        target = target,
                        candidate = s,
                        groups = port.groups,
                        currentDashboardAccount = activity.dashboard.account,
                        expectedDashboardAccount = dashboardAccount,
                    )
                },
                send = { s, text ->
                    if (!isChatBubbleAllowed(
                            target = target,
                            candidate = s,
                            groups = port.groups,
                            currentDashboardAccount = activity.dashboard.account,
                            expectedDashboardAccount = dashboardAccount,
                        )
                    ) {
                        false
                    } else {
                        deliverChatBubbleText(
                            target = target,
                            state = port.state,
                            session = s,
                            text = text,
                            preference = port.runningInput(),
                            turnCommands = turnCommands,
                        )
                    }
                },
                visit = { s ->
                    if (isChatBubbleAllowed(
                            target = target,
                            candidate = s,
                            groups = port.groups,
                            currentDashboardAccount = activity.dashboard.account,
                            expectedDashboardAccount = dashboardAccount,
                        ) &&
                        (port.state.sessions[s.key] === s || port.state.composer === s) &&
                        homeNav.canChangeTab()
                    ) {
                        val snapshot = localSnapshot(s)
                        if (homeNav.sessionNavigation.switchTo(s.key) && port.state.current === s) {
                            homeNav.revealDestinationChat()
                            reads.entering(s, snapshot)
                        }
                    }
                },
            )
        } else {
            null
        }
    }
}
