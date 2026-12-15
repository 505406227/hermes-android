package app.hermes.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable

internal interface LiveMicrophone : Closeable {
    fun read(): ByteString?

    fun captureProblem(): String?
}

/** Nonblocking reads on the owner thread. Closing or leaving the composer never waits on a blocking read. */
internal class AndroidLiveMicrophone(
    private val context: Context,
) : LiveMicrophone {
    private val recorder: AudioRecord
    private val buffer = ByteArray(LIVE_INPUT_RATE * 2 * 80 / 1000)

    init {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException()
        }
        val minimum = AudioRecord.getMinBufferSize(LIVE_INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val format =
            AudioFormat
                .Builder()
                .setSampleRate(LIVE_INPUT_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
        recorder =
            AudioRecord
                .Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minimum * 2, LIVE_INPUT_RATE))
                .build()
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (error: RuntimeException) {
            recorder.release()
            throw error
        }
    }

    override fun read(): ByteString? {
        val size = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
        check(size >= 0)
        return if (size == 0) null else buffer.toByteString(0, size)
    }

    override fun captureProblem(): String? {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return "录音权限已收回"
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) return "麦克风不可用，请重新录音"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recorder.activeRecordingConfiguration?.isClientSilenced == true) {
            return "麦克风已被系统静音"
        }
        return null
    }

    override fun close() {
        try {
            recorder.stop()
        } finally {
            recorder.release()
            buffer.fill(0)
        }
    }
}
