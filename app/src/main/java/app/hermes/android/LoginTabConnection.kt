package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsServiceConnection
import androidx.browser.customtabs.CustomTabsSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** One browser binding per login attempt. A session is optional for ordinary Custom Tabs. */
internal class LoginTabConnection(
    private val context: Context,
    private val provider: String,
) : CustomTabsServiceConnection(),
    AutoCloseable {
    private val connected = CompletableDeferred<CustomTabsClient?>()
    private var closed = false

    suspend fun session(): CustomTabsSession? {
        try {
            if (!CustomTabsClient.bindCustomTabsService(context, provider, this)) return null
            val client = withTimeoutOrNull(2_500) { connected.await() } ?: return null
            return client.newSession(null)
        } catch (_: SecurityException) {
            // A browser can advertise its activity but refuse service connections.
            return null
        }
    }

    override fun onCustomTabsServiceConnected(
        name: ComponentName,
        client: CustomTabsClient,
    ) {
        connected.complete(client.takeIf { name.packageName == provider })
    }

    override fun onServiceDisconnected(name: ComponentName) {
        connected.complete(null)
    }

    override fun onBindingDied(name: ComponentName) {
        connected.complete(null)
    }

    override fun onNullBinding(name: ComponentName) {
        connected.complete(null)
    }

    override fun close() {
        if (closed) return
        closed = true
        connected.complete(null)
        try {
            context.unbindService(this)
        } catch (_: IllegalArgumentException) {
            // The platform might not have registered the failed connection.
        }
    }
}

// Chromium's ClientManager checks that this explicit component belongs to the
// bound session's UID. No authorization URL or redirect details go to the service.
internal fun Intent.attachLoginTabService(context: Context) {
    putExtra("android.support.customtabs.extra.KEEP_ALIVE", Intent(context, LoginTabService::class.java))
}
