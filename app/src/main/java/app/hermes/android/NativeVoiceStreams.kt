package app.hermes.android

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal enum class StreamedSpeech { Complete, Fallback }

internal sealed interface StreamedSpeechResult {
    data object Complete : StreamedSpeechResult

    data class Fallback(
        val reason: String? = null,
    ) : StreamedSpeechResult
}

internal class VoiceLiveSttUnavailableException(
    message: String = "当前 Bot 暂时无法实时转写",
) : ApiException(message = message, httpCode = 501, retryable = false)

internal const val LIVE_INPUT_RATE = 16_000

internal data class VoiceLiveTranscript(
    val text: String,
    val truncated: Boolean = false,
)

/** Pure wire driver for `/api/audio/transcribe-stream`: only a final received after local EOS leaves this call. */
internal suspend fun driveTranscribeLiveDetailed(
    wire: NativeVoiceSocket,
    samples: ReceiveChannel<ByteString>,
    sampleRate: Int = LIVE_INPUT_RATE,
    onPartial: (String) -> Unit,
): VoiceLiveTranscript {
    if (sampleRate !in 8_000..48_000) voiceStreamFailed()
    return coroutineScope {
        wire.send(JSONObject().put("sample_rate", sampleRate))
        val endSent = AtomicBoolean(false)
        val capture =
            launch {
                var bytes = 0L
                for (pcm in samples) {
                    bytes += pcm.size
                    if (pcm.size !in 2..32_000 || pcm.size % 2 != 0 || bytes > MAX_VOICE_TRANSCRIBE_BYTES) voiceStreamFailed()
                    wire.send(pcm)
                }
                if (bytes == 0L) voiceStreamFailed()
                endSent.set(true)
                try {
                    wire.send(JSONObject().put("eos", true))
                } catch (error: Throwable) {
                    endSent.set(false)
                    throw error
                }
            }
        try {
            var final: VoiceLiveTranscript? = null
            while (final == null) {
                val control = (wire.receive() as? VoiceFrame.Control)?.data ?: voiceStreamFailed()
                when (control.opt("type") as? String) {
                    "partial" -> {
                        val text = control.opt("text") as? String ?: voiceStreamFailed()
                        if (!endSent.get()) onPartial(boundedTranscript(text))
                    }
                    "final" -> {
                        val err = (control.opt("error") as? String)?.trim()?.takeIf(String::isNotEmpty)
                        if (err != null) throw ApiException("当前 Bot 暂时无法实时转写")
                        val text = control.opt("transcript") as? String ?: voiceStreamFailed()
                        if (!endSent.get()) voiceStreamFailed()
                        final = VoiceLiveTranscript(text = text.trim(), truncated = control.optBoolean("truncated", false))
                    }
                    "error" -> {
                        val rawMsg = (control.opt("message") as? String).orEmpty()
                        if (rawMsg.contains("no live stt", ignoreCase = true)) {
                            throw VoiceLiveSttUnavailableException()
                        }
                        throw ApiException("当前 Bot 暂时无法实时转写")
                    }
                    else -> voiceStreamFailed()
                }
            }
            wire.completed()
            final
        } finally {
            capture.cancel()
        }
    }
}

/** Pure wire driver for `/api/audio/transcribe-stream`: only a final received after local EOS leaves this call. */
internal suspend fun driveTranscribeLive(
    wire: NativeVoiceSocket,
    samples: ReceiveChannel<ByteString>,
    sampleRate: Int = LIVE_INPUT_RATE,
    onPartial: (String) -> Unit,
): String = driveTranscribeLiveDetailed(wire, samples, sampleRate, onPartial).text

/** Only a final received after the local end of speech may leave this invocation. */
internal suspend fun NativeGateway.transcribeLiveDetailed(
    samples: ReceiveChannel<ByteString>,
    permitted: () -> Boolean,
    onPartial: (String) -> Unit,
): VoiceLiveTranscript =
    withVoiceSocket(VoiceStreamPath.Input, permitted) { wire ->
        driveTranscribeLiveDetailed(wire, samples, LIVE_INPUT_RATE, onPartial)
    }

/** Only a final received after the local end of speech may leave this invocation. */
internal suspend fun NativeGateway.transcribeLive(
    samples: ReceiveChannel<ByteString>,
    permitted: () -> Boolean,
    onPartial: (String) -> Unit,
): String = transcribeLiveDetailed(samples, permitted, onPartial).text

/** Pure wire driver for single-shot `/api/audio/speak-stream`. Never resubmits after even one audible buffer. */
internal suspend fun driveSpeakLive(
    wire: NativeVoiceSocket,
    text: String,
    onAudio: suspend (sampleRate: Int, samples: ByteString) -> Unit,
): StreamedSpeech {
    if (text.isBlank() || text.length > MAX_VOICE_SPEAK_TEXT_CHARS) voiceStreamFailed()
    wire.send(JSONObject().put("text", text).put("done", true))
    return when (receiveSpeakStream(wire, onAudio)) {
        StreamedSpeechResult.Complete -> StreamedSpeech.Complete
        is StreamedSpeechResult.Fallback -> StreamedSpeech.Fallback
    }
}

/** Incremental `/api/audio/speak-stream` driver feeding text deltas into the server's sentence chunker. */
internal suspend fun driveSpeakLiveDeltas(
    wire: NativeVoiceSocket,
    deltas: ReceiveChannel<String>,
    onAudio: suspend (sampleRate: Int, samples: ByteString) -> Unit,
): StreamedSpeechResult =
    coroutineScope {
        val feeder =
            launch {
                var chars = 0
                var sentAny = false
                for (delta in deltas) {
                    if (delta.isEmpty()) continue
                    chars += delta.length
                    if (chars > MAX_VOICE_SPEAK_TEXT_CHARS) voiceStreamFailed()
                    wire.send(JSONObject().put("text", delta))
                    sentAny = true
                }
                if (!sentAny) voiceStreamFailed()
                wire.send(JSONObject().put("done", true))
            }
        try {
            receiveSpeakStream(wire, onAudio)
        } finally {
            feeder.cancel()
        }
    }

private suspend fun receiveSpeakStream(
    wire: NativeVoiceSocket,
    onAudio: suspend (sampleRate: Int, samples: ByteString) -> Unit,
): StreamedSpeechResult {
    var rate: Int? = null
    var produced = false
    var outcome: StreamedSpeechResult? = null
    while (outcome == null) {
        when (val frame = wire.receive()) {
            is VoiceFrame.Audio -> {
                val sampleRate = rate ?: voiceStreamFailed()
                produced = true
                onAudio(sampleRate, frame.bytes)
            }
            is VoiceFrame.Control -> {
                val data = frame.data
                when (data.opt("type") as? String) {
                    "start" -> {
                        val hz = data.nativeInteger("sample_rate") ?: voiceStreamFailed()
                        if (rate != null || hz !in 8000L..48000L || data.nativeInteger("channels") != 1L) voiceStreamFailed()
                        rate = hz.toInt()
                    }
                    "end" -> {
                        if (!produced) voiceStreamFailed()
                        outcome = StreamedSpeechResult.Complete
                    }
                    "fallback" -> {
                        if (produced || rate != null) voiceStreamFailed()
                        val reason = (data.opt("error") as? String)?.let(::sanitizeLiveVoiceErrorMessage)?.takeIf(String::isNotBlank)
                        outcome = StreamedSpeechResult.Fallback(reason)
                    }
                    else -> voiceStreamFailed()
                }
            }
        }
    }
    wire.completed()
    return outcome
}

/** A failed or interrupted stream is never resubmitted after even one audible buffer. */
internal suspend fun NativeGateway.speakLive(
    text: String,
    permitted: () -> Boolean,
    onAudio: suspend (sampleRate: Int, samples: ByteString) -> Unit,
): StreamedSpeech {
    if (text.isBlank() || text.length > MAX_VOICE_SPEAK_TEXT_CHARS) voiceStreamFailed()
    return withVoiceSocket(VoiceStreamPath.Output, permitted) { wire ->
        driveSpeakLive(wire, text, onAudio)
    }
}

internal suspend fun NativeGateway.speakLiveDeltas(
    deltas: ReceiveChannel<String>,
    permitted: () -> Boolean,
    onAudio: suspend (sampleRate: Int, samples: ByteString) -> Unit,
): StreamedSpeechResult =
    withVoiceSocket(VoiceStreamPath.Output, permitted) { wire ->
        driveSpeakLiveDeltas(wire, deltas, onAudio)
    }
