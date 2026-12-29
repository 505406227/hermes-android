package app.hermes.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** Permission, capture, upload, retry and final text all belong to one visible, writable draft. */
internal class VoiceDraftTarget(
    private val state: ChatState,
    private val session: SessionState,
    val profile: String,
    val options: VoiceOptions = VoiceOptions(),
    private val onSend: ((String) -> Unit)? = null,
    private val grant: () -> Long?,
    private val available: () -> Boolean,
) {
    val auth = state.authGeneration
    private val expectedGrant = grant()
    private val slot = session.composerSlot
    private val id = session.sessionId
    private val microphone = Any()
    private var sendRequested = options.sendFinal && onSend != null && cleanTarget()
    val sendFinal: Boolean get() = sendRequested && cleanTarget()

    fun permissionMessage(): String {
        val capture = if (options.liveInput) "录音时会实时传给所选 Bot 转写。取消会停止传输，已传出的声音无法撤回。" else "结束录音后，应用会把录音传给所选 Bot 转写。取消录音不会上传。"
        val send = if (sendFinal) "识别完成后将自动发送本次文字。有其他草稿时只追加文字。" else "识别结果只追加到草稿，由你确认发送。"
        return capture + send
    }

    private fun cleanTarget(): Boolean =
        state.queueRestoreReady &&
            session.input.isEmpty() &&
            session.draftAttachments.isEmpty() &&
            session.queue == ComposerQueue(firstTurn = session.queue.firstTurn) &&
            !session.holdingQueue &&
            session.approvalBusy == null &&
            session.live == null &&
            session.nativePending == null &&
            session.pendingInquiry == null &&
            session.projectIssue == null &&
            session.pendingForkSnapshot == null &&
            !session.showingPreview &&
            session.canSubmitInDirectory()

    fun keepAsDraft() {
        sendRequested = false
    }

    @Volatile private var closed = false

    fun current(): Boolean =
        !closed &&
            state.logged &&
            auth == state.authGeneration &&
            state.current === session &&
            expectedGrant != null &&
            grant() == expectedGrant &&
            session.sessionId == id &&
            session.composerSlot == slot &&
            session.hostedRoomKey == null &&
            (session.botProfile == null || session.botProfile == profile) &&
            !session.directoryViewOnly &&
            !session.placeholderSid &&
            !session.stale &&
            available()

    fun beginCapture(): Boolean {
        if (!current()) return false
        if (ListeningQueue.beginDictation(microphone)) return true
        session.queueNotice = "请先结束当前口述"
        return false
    }

    fun endCapture() = ListeningQueue.endDictation(microphone)

    fun cancel() {
        closed = true
        endCapture()
    }

    fun deliver(
        transcript: String,
        truncated: Boolean = false,
    ): Boolean {
        val full = transcript.trim()
        if (!current() || full.isEmpty()) return false
        val exceeded = truncated || full.codePointCount(0, full.length) >= MAX_VOICE_TRANSCRIPT_CHARS
        val submit = sendFinal && !exceeded && !full.startsWith("/")
        val nextDraft = appendVoiceTranscriptToDraft(session.input, full)
        if (!session.saveComposer(session.queue, nextDraft)) {
            endCapture()
            return false
        }
        cancel()
        if (submit && session.input == full && nextDraft == full) onSend?.invoke(full)
        return true
    }
}

/** Keep an in-flight launch reserved until Android returns it. A later draft must never claim an old result. */
@Composable
internal fun rememberSystemDictation(
    state: ChatState,
    session: SessionState,
    profile: String?,
    enabled: Boolean,
    options: VoiceOptions = VoiceOptions(input = VoiceInputMode.System),
    onSend: ((String) -> Unit)? = null,
    onSaveFailed: ((String) -> Unit)? = null,
    grant: () -> Long?,
    canRecord: () -> Boolean,
): () -> Unit {
    val appName = appDisplayName()
    val available by rememberUpdatedState(canRecord)
    var waiting by rememberSaveable { mutableStateOf(false) }
    var pending by remember { mutableStateOf<VoiceDraftTarget?>(null) }
    DisposableEffect(state, state.authGeneration, session, session.sessionId, session.composerSlot, profile, enabled) {
        onDispose { pending?.cancel() }
    }
    val speech =
        rememberLauncherForActivityResult(remember { ActivityResultContracts.StartActivityForResult() }) { result ->
            val target = pending
            pending = null
            waiting = false
            if (target == null && state.logged && result.resultCode == Activity.RESULT_OK) {
                state.hint = "应用已重启，请重新口述"
            } else if (target?.current() == true) {
                val words =
                    if (result.resultCode == Activity.RESULT_OK) {
                        runCatching {
                            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull(String::isNotBlank)
                        }.getOrNull()
                    } else {
                        null
                    }
                when {
                    result.resultCode == Activity.RESULT_CANCELED -> Unit
                    result.resultCode == Activity.RESULT_OK && words != null -> {
                        session.queueNotice = null
                        val delivered = target.deliver(words)
                        if (!delivered && target.current()) {
                            onSaveFailed?.invoke(words.trim())
                                ?: run { session.queueNotice = "草稿未能保存，请检查手机存储（未自动发送）" }
                        }
                    }
                    result.resultCode == Activity.RESULT_OK || result.resultCode == RecognizerIntent.RESULT_NO_MATCH ->
                        session.queueNotice = "没有识别到文字，请重新口述"
                    else -> session.queueNotice = "系统语音识别未完成，请重试"
                }
            }
            target?.cancel()
        }
    return launch@{
        if (waiting || !enabled || profile == null) return@launch
        val target = VoiceDraftTarget(state, session, profile, options, onSend, grant) { available() }
        if (!target.beginCapture()) return@launch
        waiting = true
        pending = target
        try {
            speech.launch(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, if (target.sendFinal) "$appName 识别后自动发送" else "口述任务，识别后可在 $appName 草稿中编辑"),
            )
        } catch (_: RuntimeException) {
            waiting = false
            pending = null
            target.cancel()
            session.queueNotice = "此设备没有可用的语音识别服务"
        }
    }
}

internal data class VoiceCaptureAction(
    val sendFinal: Boolean,
    val start: () -> Unit,
)

@Composable
internal fun rememberVoiceInput(
    state: ChatState,
    session: SessionState,
    profile: String?,
    controller: Wave2WorkspaceController,
    grant: () -> Long?,
    canRecord: () -> Boolean,
    onSend: (String) -> Unit,
    onUnauthorized: (Int) -> Unit,
): VoiceCaptureAction? {
    val context = LocalContext.current
    val available by rememberUpdatedState(canRecord)
    val options = ListeningVoiceSettings.effective(profile)
    val mode = options.input
    val send by rememberUpdatedState(onSend)

    fun selected() =
        ListeningVoiceSettings.activeAccountKey == controller.accountKey &&
            ListeningVoiceSettings.effective(profile).let {
                it.input == mode &&
                    it.liveInput == options.liveInput &&
                    it.sendFinal == options.sendFinal
            } &&
            available()
    val system = mode == VoiceInputMode.System
    val allowed = profile != null && (system || controller.supportsVoiceInput(profile)) && selected()
    val sendConfirmed: (String) -> Unit = { text ->
        if (selected() && ListeningVoiceSettings.effective(profile).sendFinal) send(text)
    }
    val dictate =
        rememberSystemDictation(
            state = state,
            session = session,
            profile = profile,
            enabled = allowed && system,
            options = options,
            onSend = sendConfirmed,
            onSaveFailed = controller::reportVoiceSaveFailure,
            grant = grant,
            canRecord = ::selected,
        )
    var confirming by remember(controller) { mutableStateOf<VoiceDraftTarget?>(null) }
    var waiting by remember(controller) { mutableStateOf<VoiceDraftTarget?>(null) }

    DisposableEffect(
        controller,
        session,
        session.sessionId,
        session.composerSlot,
        profile,
        grant(),
        mode,
        options.liveInput,
        options.sendFinal,
        allowed,
    ) {
        onDispose {
            confirming?.cancel()
            confirming = null
            waiting?.cancel()
            controller.resetVoiceForSessionSwitch()
        }
    }

    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val target = waiting
            waiting = null
            if (target?.current() == true) {
                if (granted) {
                    controller.startVoiceRecording(target, onUnauthorized)
                } else {
                    target.cancel()
                }
            }
        }
    confirming?.let { target ->
        VoicePermissionRationaleDialog(
            message = target.permissionMessage(),
            onConfirm = {
                confirming = null
                if (target.current()) {
                    if (!target.sendFinal) target.keepAsDraft()
                    waiting = target
                    runCatching { request.launch(Manifest.permission.RECORD_AUDIO) }.onFailure {
                        waiting = null
                        target.cancel()
                        Toast.makeText(context, "无法申请录音权限", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onDismiss = {
                confirming = null
                target.cancel()
            },
        )
    }
    if (!allowed) return null
    if (system) return VoiceCaptureAction(options.sendFinal, dictate).takeIf { controller.voiceState == VoiceDictationState.Idle }
    return VoiceCaptureAction(options.sendFinal) {
        if (confirming == null && waiting == null && selected()) {
            val target = VoiceDraftTarget(state, session, profile, options, sendConfirmed, grant) { selected() }
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                controller.startVoiceRecording(target, onUnauthorized)
            } else {
                confirming = target
            }
        }
    }
}
