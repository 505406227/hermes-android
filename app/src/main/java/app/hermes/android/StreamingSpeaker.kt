package app.hermes.android

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Handler
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okio.ByteString
import java.io.Closeable

/** Mono PCM16. write returns bytes accepted, played counts frames that reached the playback head. */
internal interface SpeechSink : Closeable {
    val bufferFrames: Int
    val played: Long

    fun write(
        data: ByteArray,
        offset: Int,
        size: Int,
    ): Int
}

internal class StreamingSpeaker(
    private val current: () -> Boolean,
    private val start: (rate: Int) -> SpeechSink,
) : Closeable {
    private var sink: SpeechSink? = null
    private var sampleRate = 0
    private var targetFrames = 0L
    private var closed = false

    private suspend fun verify() {
        currentCoroutineContext().ensureActive()
        if (closed || !current()) voiceStreamFailed()
    }

    suspend fun write(
        rate: Int,
        samples: ByteString,
    ) {
        verify()
        if (rate !in 8_000..48_000 || samples.size == 0 || samples.size % 2 != 0) voiceStreamFailed()
        val active =
            sink ?: start(rate).also {
                sampleRate = rate
                sink = it
            }
        if (sampleRate != rate) voiceStreamFailed()
        val bytes = samples.toByteArray()
        var offset = 0
        var blocked = 0
        while (offset < bytes.size) {
            verify()
            val count = active.write(bytes, offset, bytes.size - offset)
            if (count !in 0..(bytes.size - offset) || count % 2 != 0) voiceStreamFailed()
            if (count == 0) {
                if (++blocked > 500) voiceStreamFailed()
                delay(10)
            } else {
                blocked = 0
                offset += count
            }
        }
        targetFrames += bytes.size / 2
    }

    suspend fun finish() {
        val active = sink ?: voiceStreamFailed()
        if (active.bufferFrames !in 1..sampleRate * 2) voiceStreamFailed()
        // After an underrun a short final syllable can be below the device's start threshold.
        // Pad the buffer with silence, but only wait for the actual speech to finish.
        val tail = ByteArray(active.bufferFrames * 2)
        var padding = 0
        var previous = -1L
        var stalls = 0
        while (true) {
            verify()
            val head = active.played
            if (head >= targetFrames) return
            if (head < previous || stalls > 500) voiceStreamFailed()
            stalls = if (head == previous) stalls + 1 else 0
            previous = head
            if (padding < tail.size) {
                val count = active.write(tail, padding, tail.size - padding)
                if (count !in 0..(tail.size - padding) || count % 2 != 0) voiceStreamFailed()
                padding += count
            }
            delay(10)
        }
    }

    override fun close() {
        closed = true
        sink?.close()
        sink = null
    }
}

/** Runs on the service thread. No blocking writes: pause, focus loss and account revocation can flush immediately. */
internal class AndroidSpeechSink(
    attributes: AudioAttributes,
    rate: Int,
    speed: Float,
    private val route: HeadphoneRoute?,
    handler: Handler,
    stop: () -> Unit,
) : SpeechSink {
    private val track: AudioTrack
    private var prefixFrames = 0L
    private var closed = false
    private var listener: AudioRouting.OnRoutingChangedListener? = null

    init {
        val minimum = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum !in 1..rate * 2) voiceStreamFailed()
        val format =
            AudioFormat
                .Builder()
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .build()
        track =
            AudioTrack
                .Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minimum * 2)
                .build()
        try {
            if (track.state != AudioTrack.STATE_INITIALIZED) voiceStreamFailed()
            if (route != null && track.setVolume(0f) != AudioTrack.SUCCESS) voiceStreamFailed()
            if (speed != 1f) track.playbackParams = PlaybackParams().allowDefaults().setSpeed(speed)
            track.play()
            if (route != null) {
                val monitor =
                    AudioRouting.OnRoutingChangedListener {
                        if (!closed && !route.verified(track)) {
                            runCatching { track.setVolume(0f) }
                            stop()
                        }
                    }
                listener = monitor
                track.addOnRoutingChangedListener(monitor, handler)
                if (bufferFrames !in 1..rate * 2) voiceStreamFailed()
                val probe = ByteArray(bufferFrames * 2)
                val sent = track.write(probe, 0, probe.size, AudioTrack.WRITE_NON_BLOCKING)
                if (sent <= 0 || !route.verified(track)) voiceStreamFailed()
                prefixFrames = sent / 2L
                if (track.setVolume(1f) != AudioTrack.SUCCESS) voiceStreamFailed()
            }
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    override val bufferFrames get() = track.bufferSizeInFrames
    override val played get() = (track.playbackHeadPosition.toLong() - prefixFrames).coerceAtLeast(0L)

    override fun write(
        data: ByteArray,
        offset: Int,
        size: Int,
    ): Int {
        if (closed || route?.verified(track) == false) voiceStreamFailed()
        return track.write(data, offset, size, AudioTrack.WRITE_NON_BLOCKING)
    }

    override fun close() {
        if (closed) return
        closed = true
        listener?.let { runCatching { track.removeOnRoutingChangedListener(it) } }
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
