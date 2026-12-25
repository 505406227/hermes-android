package app.hermes.android

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import app.hermes.android.designsystem.HermesBubbleState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/** Full answer text with whitespace trimmed; never truncates long replies. */
internal fun normalizeBubbleReply(raw: String?): String? = raw?.trim()?.ifEmpty { null }

/** Shared single-flight dispatch gate for both inline bubble reply and SessionReplyActivity. */
internal fun canDispatchBubbleReply(
    authorized: Boolean,
    sending: Boolean,
    hasRecovery: Boolean,
    expected: ComposerAction?,
    current: ComposerAction?,
    expectedTurn: LiveTurn?,
    currentTurn: LiveTurn?,
    text: String,
): Boolean =
    authorized &&
        !sending &&
        !hasRecovery &&
        expected != null &&
        expected == current &&
        expectedTurn === currentTurn &&
        text.isNotBlank() &&
        blockedCommandNotice(text) == null

/** The original ChatState owns sending, receipt reconciliation, recovery and the reply stream. */
internal class SessionBubbleHost(
    private val activity: MainActivity,
    private val state: ChatState,
    val target: BubbleTarget,
    private val allowed: (SessionState) -> Boolean,
    private val deliver: suspend (SessionState, String) -> Boolean,
    private val visit: (SessionState) -> Unit,
    private val preference: () -> RunningInput = { RunningInput.Queue },
) {
    val draft = BubbleDraft()
    val session get() = target.session
    val action get() = session.bubbleAction(preference())
    val appearance get() = activity.visibleAppearance()
    val pendingConfirmation get() = session.live?.parts?.any { it.pendingQuestionOrApproval() } == true
    val canUseInlineReply: Boolean
        get() = overlay?.canInlineReply == true && overlay?.isAccessibilityOverlay == false
    private val auth = state.authGeneration
    private val app = activity.applicationContext
    private val screenLock = app.getSystemService(KeyguardManager::class.java)
    private var overlay: GuideBubble? = null
    private var watcher: Job? = null
    private var registered = false
    private var editor by mutableStateOf<String?>(null)
    private var shownInlineAction: ComposerAction? = null
    private var shownInlineTurn: LiveTurn? = null
    private val lockReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) = close()
        }

    private fun available(): Boolean {
        if (!state.logged ||
            state.authGeneration != auth ||
            activity.isDestroyed ||
            activity.isFinishing ||
            screenLock.isDeviceLocked ||
            screenLock.isKeyguardLocked
        ) {
            return false
        }
        val candidate = state.sessions[session.key] ?: state.composer.takeIf { it === session }
        return target.matches(candidate) && allowed(session)
    }

    fun attach() {
        if (!available()) return
        current?.close()
        state.bubbleDraftFor(session)?.let(draft::bind)
        current = this
        val context = PhoneAssistService.active ?: app
        val inlineAllowed = context !is android.accessibilityservice.AccessibilityService
        val view =
            GuideBubble(
                context = context,
                close = ::close,
                write = ::edit,
                appearance = appearance,
                inlineReplySupported = inlineAllowed,
                openSession = ::openFromBubble,
                onInlineSend = { text, onResult ->
                    submitInlineReply(text, shownInlineAction, shownInlineTurn, onResult)
                },
                draftText = { draft.text },
                onDraftChange = { next ->
                    if (current === this@SessionBubbleHost && available() && draft.recovery == null && !draft.sending) {
                        draft.text = next
                    }
                },
                hasRecoveryDraft = { draft.recovery != null },
            )
        overlay = view
        if (runCatching {
                app.registerReceiver(
                    lockReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                registered = true
                view.show()
            }.getOrDefault(false).not()
        ) {
            close()
            PhoneAssist.notice(activity, "请允许 Hermes 显示悬浮窗")
            return
        }
        watcher =
            state.appScope.launch {
                try {
                    snapshotFlow {
                        if (current !== this@SessionBubbleHost || !available()) {
                            null
                        } else {
                            val busy =
                                session.live?.finished == false ||
                                    draft.sending ||
                                    !session.queue.paused &&
                                    session.queue.entries.any { it.fromBubble }
                            val prompt = session.live?.parts?.lastOrNull { it.pendingQuestionOrApproval() }
                            val answer = normalizeBubbleReply(session.bubbleAnswer())
                            val currentAction = action
                            val currentTurn = session.live
                            shownInlineAction = currentAction
                            shownInlineTurn = currentTurn
                            val sendText =
                                currentAction?.let {
                                    if (draft.text.isLongBubbleText()) "${it.label}全文" else it.label
                                }
                            val sendEnabled = currentAction != null && !draft.sending && draft.recovery == null
                            when {
                                prompt != null ->
                                    BubblePresentation(
                                        text = "有待确认请求 · 点开处理",
                                        state = if (prompt is Part.Clarify) HermesBubbleState.Clarify else HermesBubbleState.Approval,
                                        appearance = appearance,
                                        actionLabel = sendText,
                                        actionEnabled = sendEnabled,
                                        statusNotice = draft.failure,
                                        hasRecoveryDraft = draft.recovery != null,
                                    )
                                busy && answer == null ->
                                    BubblePresentation(
                                        text = "处理中",
                                        state = HermesBubbleState.Working,
                                        appearance = appearance,
                                        actionLabel = sendText,
                                        actionEnabled = sendEnabled,
                                        statusNotice = draft.failure,
                                        hasRecoveryDraft = draft.recovery != null,
                                    )
                                else ->
                                    BubblePresentation(
                                        text = answer ?: "回复",
                                        state = if (busy) HermesBubbleState.Streaming else HermesBubbleState.Reading,
                                        appearance = appearance,
                                        actionLabel = sendText,
                                        actionEnabled = sendEnabled,
                                        statusNotice = draft.failure,
                                        hasRecoveryDraft = draft.recovery != null,
                                    )
                            }
                        }
                    }.collect { value ->
                        if (value == null) close() else view.update(value)
                    }
                } finally {
                    close()
                }
            }
    }

    private fun edit() {
        if (!available()) return close()
        if (current !== this || editor != null) return
        overlay?.releaseFocus()
        val ticket = UUID.randomUUID().toString()
        editor = ticket
        runCatching {
            app.startActivity(
                Intent(app, SessionReplyActivity::class.java)
                    .putExtra(PHONE_ASSIST_TOKEN, ticket)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }.onFailure { editor = null }
    }

    fun dismiss(id: String?) {
        if (editor == id) editor = null
    }

    fun openConversation(id: String?) {
        if (editing(id) !== this || !available()) return
        dismiss(id)
        visit(session)
        activity.startActivity(
            Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    private fun openFromBubble() {
        if (current !== this || !available()) return close()
        visit(session)
        activity.startActivity(
            Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    fun send(
        id: String?,
        expected: ComposerAction?,
        turn: LiveTurn?,
    ) {
        submitDraft(
            expected = expected,
            turn = turn,
            stillAuthorized = { editing(id) === this },
            onFinished = { accepted, _ ->
                if (accepted) dismiss(id)
            },
        )
    }

    /** Sends an inline bubble reply through the same single-flight, draft-preserving path as SessionReplyActivity. */
    fun submitInlineReply(
        text: String,
        expected: ComposerAction? = shownInlineAction ?: action,
        turn: LiveTurn? = shownInlineTurn ?: session.live,
        onResult: (accepted: Boolean, error: String?) -> Unit = { _, _ -> },
    ) {
        if (!canDispatchBubbleReply(
                authorized = current === this && editor == null && available(),
                sending = draft.sending,
                hasRecovery = draft.recovery != null,
                expected = expected,
                current = action,
                expectedTurn = turn,
                currentTurn = session.live,
                text = text,
            )
        ) {
            onResult(false, blockedCommandNotice(text) ?: draft.failure ?: "当前无法发送，请打开回复面板核对")
            return
        }
        if (draft.text != text) {
            draft.text = text
        }
        submitDraft(
            expected = expected,
            turn = turn,
            stillAuthorized = { current === this && editor == null },
            onFinished = onResult,
        )
    }

    private fun submitDraft(
        expected: ComposerAction?,
        turn: LiveTurn?,
        stillAuthorized: () -> Boolean,
        onFinished: (accepted: Boolean, error: String?) -> Unit,
    ) {
        val valid =
            canDispatchBubbleReply(
                authorized = stillAuthorized() && available(),
                sending = draft.sending,
                hasRecovery = draft.recovery != null,
                expected = expected,
                current = action,
                expectedTurn = turn,
                currentTurn = session.live,
                text = draft.text,
            )
        if (!valid) {
            onFinished(false, draft.failure ?: blockedCommandNotice(draft.text) ?: "当前状态已变化，请核对后再发送")
            return
        }
        state.appScope.launch {
            val accepted =
                draft.send { text ->
                    try {
                        stillAuthorized() &&
                            available() &&
                            expected == action &&
                            session.live === turn &&
                            deliver(session, text)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        false
                    }
                }
            if (accepted && available()) {
                val problem = draft.failure
                if (problem == null) {
                    session.feedback.resolve(SessionIssue.DraftStore, "bubble")
                } else {
                    session.feedback.report(SessionIssue.DraftStore, problem, "bubble")
                }
            }
            onFinished(accepted, draft.failure)
        }
    }

    fun close() {
        if (current === this) current = null
        editor = null
        shownInlineAction = null
        shownInlineTurn = null
        if (registered) {
            registered = false
            runCatching { app.unregisterReceiver(lockReceiver) }
        }
        overlay?.let {
            overlay = null
            it.close()
        }
        watcher?.cancel()
        watcher = null
    }

    companion object {
        var current by mutableStateOf<SessionBubbleHost?>(null)
            private set

        fun editing(id: String?) = current?.takeIf { id != null && it.editor == id }

        fun covers(bounds: Rect) = current?.overlay?.covers(bounds) == true

        fun detach(state: ChatState) = current?.takeIf { it.state === state }?.close()
    }
}

@Composable
internal fun rememberBubbleAction(
    activity: MainActivity,
    state: ChatState,
    session: SessionState,
    allowed: (SessionState) -> Boolean,
    send: suspend (SessionState, String) -> Boolean,
    visit: (SessionState) -> Unit,
    preference: () -> RunningInput = { RunningInput.Queue },
): (() -> Unit)? {
    val authorized by rememberUpdatedState(allowed)
    val deliver by rememberUpdatedState(send)
    val navigate by rememberUpdatedState(visit)
    val policy by rememberUpdatedState(preference)
    val captured = remember(session, state.authGeneration) { BubbleTarget(session) }

    fun show() {
        if (!captured.matches(session) || !authorized(session)) return
        SessionBubbleHost(
            activity,
            state,
            captured,
            { authorized(it) },
            { s, text -> deliver(s, text) },
            { navigate(it) },
            { policy() },
        ).attach()
    }
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(activity)) show()
        }
    if (!captured.matches(session) || !allowed(session)) return null
    return {
        val open = SessionBubbleHost.current
        when {
            open?.session === session -> open.close()
            PhoneAssistService.active != null || Settings.canDrawOverlays(activity) -> show()
            else ->
                runCatching {
                    request.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + activity.packageName)))
                }.onFailure { PhoneAssist.notice(activity, "请在系统设置中允许悬浮窗") }
        }
    }
}
