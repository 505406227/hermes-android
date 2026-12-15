package app.hermes.android

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal enum class StreamedSpeech { Complete, Fallback }

internal const val LIVE_INPUT_RATE = 16_000

/** Only a final received after the local end of speech may leave this invocation. */
internal suspend fun NativeGateway.transcribeLive(
    samples: ReceiveChannel<ByteString>,
    permitted: () -> Boolean,
    onPartial: (String) -> Unit,
): String =
    withVoiceSocket(VoiceStreamPath.Input, permitted) { wire ->
        coroutineScope {
            wire.send(JSONObject().put("sample_rate", LIVE_INPUT_RATE))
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
                    wire.send(JSONObject().put("eos", true))
                    endSent.set(true)
                }
            try {
                var final: String? = null
                while (final == null) {
                    val control = (wire.receive() as? VoiceFrame.Control)?.data ?: voiceStreamFailed()
                    when (control.opt("type") as? String) {
                        "partial" -> {
                            val text = control.opt("text") as? String ?: voiceStreamFailed()
                            if (!endSent.get()) onPartial(boundedTranscript(text))
                        }
                        "final" -> {
                            val text = control.opt("transcript") as? String ?: voiceStreamFailed()
                            if (!endSent.get()) voiceStreamFailed()
                            final = boundedTranscript(text)
                        }
                        "error" -> throw ApiException("当前 Bot 暂时无法实时转写")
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

/** A failed or interrupted stream is never resubmitted after even one audible buffer. */
internal suspend fun NativeGateway.speakLive(
    text: String,
    permitted: () -> Boolean,
    onAudio: suspend (sampleRate: Int, samples: ByteString) -> Unit,
): StreamedSpeech {
    if (text.isBlank() || text.length > MAX_VOICE_SPEAK_TEXT_CHARS) voiceStreamFailed()
    return withVoiceSocket(VoiceStreamPath.Output, permitted) { wire ->
        wire.send(JSONObject().put("text", text).put("done", true))
        var rate: Int? = null
        var produced = false
        var outcome: StreamedSpeech? = null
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
                            outcome = StreamedSpeech.Complete
                        }
                        "fallback" -> {
                            if (produced || rate != null) voiceStreamFailed()
                            outcome = StreamedSpeech.Fallback
                        }
                        else -> voiceStreamFailed()
                    }
                }
            }
        }
        wire.completed()
        outcome
    }
}
