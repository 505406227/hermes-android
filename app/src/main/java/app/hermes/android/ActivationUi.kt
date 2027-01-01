package app.hermes.android

import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.delay
import java.util.WeakHashMap

/** Multiple account forms can overlap briefly during an animated transition. */
private class SecureUsers(
    val installed: Boolean,
    var readers: Int = 0,
)

private val windows = WeakHashMap<Window, SecureUsers>()

@Composable
internal fun SecureWindowEffect(window: Window?) {
    if (window == null) return
    DisposableEffect(window) {
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val users = windows.getOrPut(window) { SecureUsers(window.attributes.flags and flag == 0) }
        if (users.readers++ == 0 && users.installed) window.addFlags(flag)
        onDispose {
            if (--users.readers == 0) {
                windows.remove(window)
                if (users.installed) window.clearFlags(flag)
            }
        }
    }
}

@Composable
internal fun ProtectSetupSecrets(active: Boolean) {
    if (!active) return
    SecureWindowEffect(LocalActivity.current?.window)
}

@Composable
internal fun rememberServerRetryHint(retryAtMs: Long?): String? {
    val locale = LocalHermesLocale.current
    val resources = LocalResources.current
    var hint by remember(retryAtMs, locale, resources) { mutableStateOf(serverRetryHint(resources, retryAtMs)) }
    LaunchedEffect(retryAtMs, locale, resources) {
        if (retryAtMs == null) return@LaunchedEffect
        while (true) {
            val now = System.nanoTime() / 1_000_000L
            hint = serverRetryHint(resources, retryAtMs, now) ?: break
            val remaining = retryAtMs - now
            delay(minOf(remaining, if (remaining < 60_000L) 1_000L else 60_000L))
        }
        hint = null
    }
    return hint
}
