package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import java.io.File
import java.util.Locale
import java.util.UUID

internal const val VOICE_DICTATION_MAX_DURATION_SEC = 120
internal const val VOICE_DICTATION_WARNING_REMAINING_SEC = 10
internal const val VOICE_DICTATION_MAX_BYTES = 8L * 1024L * 1024L
internal const val VOICE_DICTATION_MIME_TYPE = "audio/mp4"
private const val VOICE_DICTATION_CACHE_SUBDIR = "voice_dictation"

@Immutable
internal sealed interface VoiceDictationState {
    data object Idle : VoiceDictationState

    data class Recording(
        val elapsedSec: Int = 0,
        val amplitudeNormalized: Float = 0f,
        val slideToCancelActive: Boolean = false,
        val tempFilePath: String? = null,
        val sendFinal: Boolean = false,
        val partial: String? = null,
    ) : VoiceDictationState {
        val nearDurationLimit: Boolean
            get() = elapsedSec >= (VOICE_DICTATION_MAX_DURATION_SEC - VOICE_DICTATION_WARNING_REMAINING_SEC)
    }

    data class Transcribing(
        val tempFilePath: String? = null,
    ) : VoiceDictationState

    data class Failed(
        val shortReason: String,
        val canRetry: Boolean = false,
        val retryTempFilePath: String? = null,
    ) : VoiceDictationState
}

internal fun formatVoiceDurationClock(elapsedSec: Int): String {
    val safe = elapsedSec.coerceIn(0, VOICE_DICTATION_MAX_DURATION_SEC)
    val minutes = safe / 60
    val seconds = safe % 60
    return String.format(Locale.US, "%d:%02d", minutes, seconds)
}

/** Keeps user-visible failure toast strictly <= 10 Chinese characters per design_system.md §8. */
internal fun shortVoiceFailureToast(rawReason: String?): String {
    val clean = rawReason?.trim().orEmpty()
    if (clean.isEmpty()) return "转写失败"
    return when {
        "权限" in clean -> "请先允许麦克风权限"
        "太短" in clean -> "录音时间太短"
        "上限" in clean || "过大" in clean || "8MB" in clean || "8 MiB" in clean -> "录音超过大小上限"
        "未配置" in clean || "暂不支持" in clean -> "服务端未开启转写"
        "取消" in clean -> "已取消录音"
        clean.length <= 10 -> clean
        else -> "转写失败"
    }
}

/** Appends a voice transcript onto an existing composer draft without ever auto-sending. */
internal fun appendVoiceTranscriptToDraft(
    currentDraft: String,
    rawTranscript: String,
): String {
    val clean = boundedTranscript(rawTranscript)
    if (clean.isEmpty()) return currentDraft
    if (currentDraft.isBlank()) return clean
    val separator = if (currentDraft.endsWith(" ") || currentDraft.endsWith("\n")) "" else " "
    return currentDraft + separator + clean
}

internal interface VoiceAudioRecorderBackend {
    fun startRecording(): Result<File>

    fun stopRecording(): File?

    fun cancelAndDelete()

    fun currentAmplitudeNormalized(): Float

    fun captureProblem(): String? = null

    fun openLive(): LiveMicrophone = throw UnsupportedOperationException()
}

internal fun deleteVoiceTempFile(file: File?) = TemporaryUse.discard(file)

internal fun cleanupVoiceDictationCache(cacheDir: File) {
    val dir = File(cacheDir, VOICE_DICTATION_CACHE_SUBDIR)
    if (!dir.exists() || !dir.isDirectory) return
    runCatching {
        dir.listFiles()?.forEach { file ->
            if (speechRecordingName.matches(file.name) && TemporaryUse.idle(file)) TemporaryUse.discard(file)
        }
    }
}

/**
 * Pure testable state machine driving mobile voice dictation (`audio/mp4` AAC, <=120s, <=8 MiB).
 *
 * Red lines & feedback rules:
 * - Transcript ONLY appends to composer draft; NEVER auto-sends.
 * - Temp audio file is deleted immediately on success, cancel, discard, size overflow, or background/account switch.
 * - ZERO Toast on recording completion or cancellation; ONLY short (<=10 chars) Toast on failure.
 */
internal class VoiceDictationController(
    private val backend: VoiceAudioRecorderBackend,
    private val deleteFile: (File?) -> Unit = ::deleteVoiceTempFile,
    private val fileSizeBytes: (File) -> Long = { if (it.exists()) it.length() else 0L },
    private val onStateChanged: (VoiceDictationState) -> Unit = {},
    private val onAppendTranscriptToDraft: (String) -> Unit = {},
    private val onFailureToast: (String) -> Unit = {},
) {
    var state: VoiceDictationState = VoiceDictationState.Idle
        private set

    private var activeFile: File? = null
    private var transcribingFile: File? = null
    private var transcribeJob: Job? = null
    private var detector: VoicePauseDetector? = null
    private var retryFile: File? = null

    private fun updateState(next: VoiceDictationState) {
        state = next
        onStateChanged(next)
    }

    fun startRecording(options: VoiceOptions = VoiceOptions()): Boolean {
        if (state is VoiceDictationState.Recording || state is VoiceDictationState.Transcribing) {
            return false
        }
        discardRetryFile()
        val started = backend.startRecording()
        val file = started.getOrNull()
        if (file == null) {
            val toast = shortVoiceFailureToast(started.exceptionOrNull()?.message ?: "录音启动失败")
            updateState(VoiceDictationState.Failed(shortReason = toast, canRetry = false))
            onFailureToast(toast)
            return false
        }
        activeFile = file
        detector = if (options.stopOnSilence) VoicePauseDetector(options.pauseMs) else null
        updateState(
            VoiceDictationState.Recording(
                elapsedSec = 0,
                amplitudeNormalized = 0f,
                slideToCancelActive = false,
                tempFilePath = file.path,
                sendFinal = options.sendFinal,
            ),
        )
        return true
    }

    private fun interrupted(reason: String? = backend.captureProblem()): Boolean {
        if (reason == null) return false
        backend.cancelAndDelete()
        deleteFile(activeFile)
        activeFile = null
        detector = null
        updateState(VoiceDictationState.Failed(reason, canRetry = false))
        onFailureToast(reason)
        return true
    }

    /** Finish after sustained sound and a configured pause, or at the absolute duration cap. */
    fun tick(
        elapsedSec: Int,
        amplitudeNormalized: Float = backend.currentAmplitudeNormalized(),
        elapsedMs: Long = elapsedSec * 1000L,
    ): Boolean {
        val current = state as? VoiceDictationState.Recording ?: return false
        if (interrupted()) return false
        val clampedSec = elapsedSec.coerceIn(0, VOICE_DICTATION_MAX_DURATION_SEC)
        val clampedAmp = if (amplitudeNormalized.isFinite()) amplitudeNormalized.coerceIn(0f, 1f) else 0f
        updateState(
            current.copy(
                elapsedSec = clampedSec,
                amplitudeNormalized = clampedAmp,
            ),
        )
        val paused = !current.slideToCancelActive && detector?.reached(elapsedMs, amplitudeNormalized) == true
        val expired = clampedSec >= VOICE_DICTATION_MAX_DURATION_SEC
        if (expired && detector?.heardSound == false && !current.slideToCancelActive) {
            interrupted("未检测到说话声，请重新录音")
            return false
        }
        return expired || paused
    }

    /** Returns `true` on the transition into slide-to-cancel state so caller can trigger light haptic once. */
    fun updateSlideToCancel(
        dragUpPx: Float,
        thresholdPx: Float,
    ): Boolean {
        val current = state as? VoiceDictationState.Recording ?: return false
        val shouldCancel = dragUpPx >= thresholdPx
        if (shouldCancel == current.slideToCancelActive) return false
        updateState(current.copy(slideToCancelActive = shouldCancel))
        return shouldCancel
    }

    /** Cancels recording, immediately deletes temp file, emits ZERO Toast. */
    fun cancelRecording() {
        val jobToCancel = transcribeJob
        transcribeJob = null
        backend.cancelAndDelete()
        deleteFile(activeFile)
        activeFile = null
        deleteFile(transcribingFile)
        transcribingFile = null
        discardRetryFile()
        updateState(VoiceDictationState.Idle)
        jobToCancel?.cancel()
    }

    /** Lifecycle / session / account switch cleanup: deletes all temp files immediately, ZERO Toast. */
    fun onBackgroundOrReset() {
        val jobToCancel = transcribeJob
        transcribeJob = null
        if (state is VoiceDictationState.Recording) {
            backend.cancelAndDelete()
        }
        deleteFile(activeFile)
        activeFile = null
        deleteFile(transcribingFile)
        transcribingFile = null
        discardRetryFile()
        updateState(VoiceDictationState.Idle)
        jobToCancel?.cancel()
    }

    fun discardFailed() {
        discardRetryFile()
        if (state is VoiceDictationState.Failed) {
            updateState(VoiceDictationState.Idle)
        }
    }

    suspend fun stopAndTranscribe(transcribe: suspend (File) -> VoiceTranscribeResult): Boolean {
        val current = state as? VoiceDictationState.Recording ?: return false
        if (current.slideToCancelActive) {
            cancelRecording()
            return false
        }
        if (interrupted()) return false
        val previousActive = activeFile
        val recordedFile = backend.stopRecording()
        activeFile = null
        if (recordedFile == null) {
            deleteFile(previousActive)
            val toast = "录音失败"
            updateState(VoiceDictationState.Failed(shortReason = toast, canRetry = false))
            onFailureToast(toast)
            return false
        }
        if (previousActive != null && previousActive != recordedFile) {
            deleteFile(previousActive)
        }
        val size = fileSizeBytes(recordedFile)
        if (size <= 0L) {
            deleteFile(recordedFile)
            val toast = "录音时间太短"
            updateState(VoiceDictationState.Failed(shortReason = toast, canRetry = false))
            onFailureToast(toast)
            return false
        }
        if (size > VOICE_DICTATION_MAX_BYTES) {
            deleteFile(recordedFile)
            val toast = "录音超过大小上限"
            updateState(VoiceDictationState.Failed(shortReason = toast, canRetry = false))
            onFailureToast(toast)
            return false
        }
        return runTranscription(recordedFile, transcribe)
    }

    suspend fun retryFailed(transcribe: suspend (File) -> VoiceTranscribeResult): Boolean {
        val file = retryFile ?: return false
        val size = fileSizeBytes(file)
        if (size <= 0L || size > VOICE_DICTATION_MAX_BYTES) {
            discardRetryFile()
            val toast = "录音文件已失效"
            updateState(VoiceDictationState.Failed(shortReason = toast, canRetry = false))
            onFailureToast(toast)
            return false
        }
        retryFile = null
        return runTranscription(file, transcribe)
    }

    private suspend fun runTranscription(
        file: File,
        transcribe: suspend (File) -> VoiceTranscribeResult,
    ): Boolean {
        val currentJob = currentCoroutineContext()[Job]
        transcribingFile = file
        transcribeJob = currentJob
        updateState(VoiceDictationState.Transcribing(tempFilePath = file.path))
        try {
            val outcome =
                try {
                    transcribe(file)
                } catch (cancelled: CancellationException) {
                    deleteFile(file)
                    if (transcribingFile === file) updateState(VoiceDictationState.Idle)
                    throw cancelled
                } catch (err: Exception) {
                    VoiceTranscribeResult.Failed(reason = err.message ?: "转写失败", keepTempForRetry = true)
                }
            // If controller was reset/backgrounded while transcribing, always wipe the file and abort.
            if (state !is VoiceDictationState.Transcribing || transcribingFile !== file) {
                deleteFile(file)
                return false
            }
            return when (outcome) {
                is VoiceTranscribeResult.Transcript -> {
                    deleteFile(file)
                    val clean = boundedTranscript(outcome.text)
                    updateState(VoiceDictationState.Idle)
                    if (clean.isNotEmpty()) {
                        onAppendTranscriptToDraft(clean)
                    }
                    true
                }
                is VoiceTranscribeResult.Failed -> {
                    val shortMsg = shortVoiceFailureToast(outcome.reason)
                    if (outcome.keepTempForRetry && fileSizeBytes(file) in 1L..VOICE_DICTATION_MAX_BYTES) {
                        retryFile = file
                        updateState(
                            VoiceDictationState.Failed(
                                shortReason = shortMsg,
                                canRetry = true,
                                retryTempFilePath = file.path,
                            ),
                        )
                    } else {
                        deleteFile(file)
                        updateState(
                            VoiceDictationState.Failed(
                                shortReason = shortMsg,
                                canRetry = false,
                            ),
                        )
                    }
                    onFailureToast(shortMsg)
                    false
                }
            }
        } finally {
            if (transcribingFile === file) {
                transcribingFile = null
            }
            if (transcribeJob === currentJob) {
                transcribeJob = null
            }
        }
    }

    private fun discardRetryFile() {
        deleteFile(retryFile)
        retryFile = null
    }
}

/**
 * Android `MediaRecorder` implementation recording private-cache `audio/mp4` (AAC),
 * strictly bounded to 120s and 8 MiB.
 */
internal class AndroidMediaVoiceRecorder(
    private val context: Context,
) : VoiceAudioRecorderBackend {
    override fun openLive(): LiveMicrophone = AndroidLiveMicrophone(context)

    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null

    override fun startRecording(): Result<File> =
        runCatching {
            cancelAndDelete()
            val dir = File(context.applicationContext.cacheDir, VOICE_DICTATION_CACHE_SUBDIR)
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "stt_${UUID.randomUUID()}.m4a")
            val mediaRecorder = createMediaRecorder()
            TemporaryUse.reserve(file)
            try {
                mediaRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
                mediaRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                mediaRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                mediaRecorder.setAudioSamplingRate(16_000)
                mediaRecorder.setAudioEncodingBitRate(64_000)
                mediaRecorder.setMaxDuration(VOICE_DICTATION_MAX_DURATION_SEC * 1_000)
                mediaRecorder.setMaxFileSize(VOICE_DICTATION_MAX_BYTES)
                mediaRecorder.setOutputFile(file.absolutePath)
                mediaRecorder.prepare()
                mediaRecorder.start()
                recorder = mediaRecorder
                currentFile = file
                file
            } catch (err: Exception) {
                runCatching { mediaRecorder.release() }
                deleteVoiceTempFile(file)
                throw err
            }
        }

    override fun stopRecording(): File? {
        val active = recorder ?: return null
        val file = currentFile
        recorder = null
        currentFile = null
        return try {
            active.stop()
            file
        } catch (_: RuntimeException) {
            deleteVoiceTempFile(file)
            null
        } finally {
            runCatching { active.reset() }
            runCatching { active.release() }
        }
    }

    override fun cancelAndDelete() {
        val active = recorder
        val file = currentFile
        recorder = null
        currentFile = null
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.reset() }
            runCatching { active.release() }
        }
        deleteVoiceTempFile(file)
    }

    override fun captureProblem(): String? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "录音权限已收回"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                if (recorder?.activeRecordingConfiguration?.isClientSilenced == true) return "麦克风已被系统静音"
            } catch (_: RuntimeException) {
                return "麦克风不可用，请重新录音"
            }
        }
        return null
    }

    override fun currentAmplitudeNormalized(): Float {
        val amp = runCatching { recorder?.maxAmplitude ?: 0 }.getOrDefault(0)
        return (amp.toFloat() / 20_000f).coerceIn(0f, 1f)
    }

    private fun createMediaRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context.applicationContext)
        } else {
            MediaRecorder()
        }
}

@Composable
internal fun VoicePermissionRationaleDialog(
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "开启麦克风用于语音输入",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Text(
                text = message,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
                color = scheme.onSurfaceVariant,
            )
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "暂不",
                    style = HermesButtonStyle.Tonal,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = "允许麦克风",
                    style = HermesButtonStyle.Primary,
                    onClick = onConfirm,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}
