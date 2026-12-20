package app.hermes.android

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat

/** A screen-off boundary invalidates old work even when the phone has no lock credential. */
internal interface PhoneLock {
    fun unlocked(): Boolean

    fun observe(onLock: () -> Unit): AutoCloseable
}

internal class AndroidPhoneLock(
    context: Context,
) : PhoneLock {
    private val app = context.applicationContext
    private val power = app.getSystemService(PowerManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)

    override fun unlocked() =
        runCatching {
            power.isInteractive && !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
        }.getOrDefault(false)

    override fun observe(onLock: () -> Unit): AutoCloseable {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    if (intent.action == Intent.ACTION_SCREEN_OFF) onLock()
                }
            }
        ContextCompat.registerReceiver(
            app,
            receiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return AutoCloseable { app.unregisterReceiver(receiver) }
    }
}
