package app.hermes.android

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import androidx.annotation.RequiresApi

internal data class PlaybackPort(
    val id: Int,
    val type: Int,
) {
    // A2DP, SCO, generic USB and BLE speakers can all be public speakers.
    val headphones get() =
        id > 0 &&
            when (type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                -> true
                else -> false
            }
}

/** The first verified sink is pinned across paragraphs. A lost route cannot resume. */
internal class HeadphoneRoute {
    private var pinned: PlaybackPort? = null
    private var lost = false

    fun confirm(outputs: List<PlaybackPort>): Boolean {
        val device = outputs.singleOrNull()
        if (lost || device == null || !device.headphones || pinned?.let { it != device } == true) {
            lost = true
            return false
        }
        pinned = device
        return true
    }

    fun available(audio: AudioManager): Boolean =
        Build.VERSION.SDK_INT >= 28 &&
            runCatching {
                audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                    it.isSink &&
                        it.port.headphones &&
                        (pinned == null || pinned == it.port)
                }
            }.getOrDefault(false)

    fun verified(player: AudioRouting) =
        runCatching {
            val devices = if (Build.VERSION.SDK_INT >= 36) player.routedDevices else listOfNotNull(player.routedDevice)
            confirm(devices.map { it.port })
        }.getOrDefault(false)

    /** MediaPlayer only reports an actual route during playback. Start muted, then recheck before unmuting. */
    @RequiresApi(28)
    fun monitor(
        player: MediaPlayer,
        handler: Handler,
        current: () -> Boolean,
        stop: () -> Unit,
    ): () -> Unit {
        fun verify() = verified(player)

        fun silence() {
            runCatching { player.setVolume(0f, 0f) }
            stop()
        }
        val listener =
            AudioRouting.OnRoutingChangedListener {
                if (current() && !verify()) silence()
            }
        val timeout = Runnable { if (current()) silence() }
        player.addOnRoutingChangedListener(listener, handler)
        handler.postDelayed(timeout, 2_000)
        player.setOnSeekCompleteListener {
            if (current()) {
                handler.removeCallbacks(timeout)
                if (!verify() || runCatching { player.setVolume(1f, 1f) }.isFailure) silence()
            }
        }
        // Keep the first syllable after the muted route probe.
        if (verify()) player.seekTo(0L, MediaPlayer.SEEK_CLOSEST_SYNC) else handler.post(timeout)
        return {
            handler.removeCallbacks(timeout)
            player.removeOnRoutingChangedListener(listener)
            player.setOnSeekCompleteListener(null)
        }
    }

    private val AudioDeviceInfo.port get() = PlaybackPort(id, type)
}
