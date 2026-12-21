package app.hermes.android

import android.app.Activity
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Intent
import android.os.PowerManager

// Older browsers dispatch into a second Activity without forwarding the caller's
// result. finishActivity(requestCode) can then finish only the dispatcher.
internal fun returnFromForwardedLoginTab(
    activity: Activity,
    provider: String,
) {
    if (activity.isFinishing || activity.isDestroyed || activity.hasWindowFocus()) return
    if (activity.getSystemService(PowerManager::class.java)?.isInteractive != true ||
        activity.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
    ) {
        return
    }
    val manager = activity.getSystemService(ActivityManager::class.java) ?: return
    val id = activity.taskId
    val task =
        runCatching {
            manager.appTasks
                .asSequence()
                .map { it.taskInfo }
                .firstOrNull { it?.taskId == id }
        }.getOrNull() ?: return
    // Never lift a background task, reuse another browser window, or clear an
    // intervening app or picker. The only child must be the selected browser.
    if (!task.isVisible ||
        task.numActivities != 2 ||
        task.baseActivity != activity.componentName ||
        task.topActivity?.packageName != provider
    ) {
        return
    }
    val resume =
        Intent(activity, activity.javaClass)
            .setAction(LOGIN_TAB_RETURN)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    try {
        activity.startActivity(resume)
    } catch (_: SecurityException) {
        // The OS can withdraw permission to return while the task is changing.
    }
}

internal const val LOGIN_TAB_RETURN = "app.hermes.android.LOGIN_TAB_RETURN"
