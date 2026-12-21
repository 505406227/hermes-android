package app.hermes.android

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * Browsers implementing Chromium's Custom Tabs KEEP_ALIVE extension bind here while
 * showing our tab. The binding carries no callback, login state or callable interface.
 */
class LoginTabService : Service() {
    override fun onBind(intent: Intent): IBinder = Binder()

    // This component is only a binding target. An explicit start must do no work.
    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}
