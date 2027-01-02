package app.hermes.android

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString
import kotlin.math.abs

/** One foreground visit, one microphone and one WebSocket. Previews never enter draft storage. */
internal class LiveVoiceDictation(
    private val scope: CoroutineScope,
    private val open: () -> LiveMicrophone,
    private val options: VoiceOptions,
    private val current: () -> Boolean,
    private val transfer: suspend (ReceiveChannel<ByteString>, () -> Boolean, (String) -> Unit) -> String = { _, _, _ -> "" },
    private val keepAsDraft: () -> Unit,
    private val onState: (VoiceDictationState) -> Unit,
    private val onFinal: (String) -> Unit = {},
    private val onUnauthorized: () -> Unit,
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    private val transferDetailed: (suspend (ReceiveChannel<ByteString>, () -> Boolean, (String) -> Unit) -> VoiceLiveTranscript)? = null,
    private val onFinalDetailed: ((String, Boolean) -> Unit)? = null,
    private val onDeliverDetailed: ((String, Boolean) -> Boolean)? = null,
) {
    private val samples = Channel<ByteString>(125)
    private val detector = if (options.stopOnSilence) VoicePauseDetector(options.pauseMs) else null
    private var microphone: LiveMicrophone? = null
    private var job: Job? = null
    private var closed = false
    private var state = VoiceDictationState.Recording(partial = "", sendFinal = options.sendFinal)
    private var received = false

    private fun valid() = !closed && current()

    fun start(): Boolean {
        if (job != null || !valid() || !scope.isActive || !options.liveInput) return false
        microphone =
            try {
                open()
            } catch (_: RuntimeException) {
                end(VoiceDictationState.Failed("麦克风不可用，请重新录音"))
                return false
            }
        onState(state)
        job =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    val outcome = runCapture()
                    val clean = outcome.text.trim()
                    if (valid() && clean.isNotEmpty()) {
                        if (onDeliverDetailed != null) {
                            val saved = onDeliverDetailed.invoke(clean, outcome.truncated)
                            if (saved) {
                                end(VoiceDictationState.Idle)
                            } else {
                                end(
                                    VoiceDictationState.Failed(
                                        shortReason = "草稿未能保存，请检查手机存储",
                                        canRetry = false,
                                        recoverableTranscript = clean,
                                    ),
                                )
                            }
                        } else {
                            end(VoiceDictationState.Idle)
                            if (onFinalDetailed != null) {
                                onFinalDetailed.invoke(clean, outcome.truncated)
                            } else {
                                onFinal(clean)
                            }
                        }
                    } else {
                        end(VoiceDictationState.Failed("未识别到文字，请重新录音"))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val unauthorized = error is ApiException && error.httpCode == 401 && valid()
                    val message =
                        when {
                            error is CaptureInterrupted -> error.reason
                            unauthorized -> "登录已失效"
                            error is ApiException && error.httpCode == 403 -> "当前 Bot 无权实时转写"
                            else -> "实时转写不可用，可关闭实时转写后重新录音"
                        }
                    end(VoiceDictationState.Failed(message))
                    if (unauthorized) onUnauthorized()
                } finally {
                    end(VoiceDictationState.Idle)
                }
            }
        return true
    }

    private suspend fun runCapture() =
        coroutineScope {
            val start = now()
            var lastRead = start
            val response =
                async {
                    if (transferDetailed != null) {
                        transferDetailed.invoke(samples, ::valid, ::preview)
                    } else {
                        VoiceLiveTranscript(transfer(samples, ::valid, ::preview), truncated = false)
                    }
                }
            while (isActive && microphone != null) {
                if (!valid()) throw CancellationException()
                if (response.isCompleted) voiceStreamFailed()
                val elapsed = now() - start
                if (elapsed >= VOICE_DICTATION_MAX_DURATION_SEC * 1000L) {
                    keepAsDraft()
                    finish()
                    break
                }
                val mic = microphone ?: break
                mic.captureProblem()?.let { throw CaptureInterrupted(it) }
                val pcm = mic.read()
                if (pcm != null) {
                    mic.captureProblem()?.let { throw CaptureInterrupted(it) }
                    if (!valid()) throw CancellationException()
                    if (pcm.size !in 2..32_000 || pcm.size % 2 != 0 || !samples.trySend(pcm).isSuccess) voiceStreamFailed()
                    lastRead = now()
                    received = true
                    val level = pcm.peak()
                    update(state.copy(elapsedSec = (elapsed / 1000L).toInt(), amplitudeNormalized = level))
                    if (!state.slideToCancelActive && detector?.reached(elapsed, level) == true) {
                        finish()
                        break
                    }
                } else if (now() - lastRead > 2_000L) {
                    throw CaptureInterrupted("没有收到录音，请检查麦克风")
                }
                delay(40L)
            }
            withTimeoutOrNull(20_000L) { response.await() } ?: voiceStreamFailed()
        }

    private fun preview(text: String) {
        if (valid() && microphone != null) update(state.copy(partial = boundedTranscript(text)))
    }

    private fun update(next: VoiceDictationState.Recording) {
        if (next == state) return
        state = next
        onState(next)
    }

    /** Returns `true` on the transition into slide-to-cancel state so caller can trigger light haptic once. */
    fun updateSlideToCancel(
        dragUpPx: Float,
        thresholdPx: Float,
    ): Boolean {
        if (closed || !current() || microphone == null || !dragUpPx.isFinite() || !thresholdPx.isFinite() || thresholdPx <= 0f) {
            return false
        }
        val shouldCancel = dragUpPx >= thresholdPx
        if (shouldCancel == state.slideToCancelActive) return false
        update(state.copy(slideToCancelActive = shouldCancel))
        return shouldCancel
    }

    fun finish() {
        val mic = microphone ?: return
        if (!valid() || state.slideToCancelActive) return cancel()
        val issue =
            try {
                mic.captureProblem()
            } catch (_: RuntimeException) {
                "麦克风不可用，请重新录音"
            }
        if (issue != null || !received) {
            end(VoiceDictationState.Failed(issue ?: "未收到录音，请重试"))
            job?.cancel()
            return
        }
        release()
        onState(VoiceDictationState.Transcribing())
        samples.close()
    }

    fun cancel() {
        end(VoiceDictationState.Idle)
        job?.cancel()
    }

    private fun release() {
        val mic = microphone ?: return
        microphone = null
        runCatching { mic.close() }
    }

    private fun end(next: VoiceDictationState) {
        if (closed) return
        closed = true
        release()
        samples.cancel()
        state = VoiceDictationState.Recording()
        onState(if (current()) next else VoiceDictationState.Idle)
    }
}

private class CaptureInterrupted(
    val reason: String,
) : Exception()

private fun ByteString.peak(): Float {
    var peak = 0
    for (i in 0 until size step 2) {
        val sample = (this[i].toInt() and 255) or (this[i + 1].toInt() shl 8)
        peak = maxOf(peak, abs(sample))
    }
    return (peak / 20_000f).coerceAtMost(1f)
}
