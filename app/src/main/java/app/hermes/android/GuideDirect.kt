package app.hermes.android

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.UserHandle
import android.provider.AlarmClock
import android.provider.CalendarContract
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal fun GuideDirectCommand.intent(): Intent {
    check(problem == null)
    val page = when (kind) {
        GuideDirectKind.Calendar -> Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI).apply {
            if (value.isNotEmpty()) putExtra(CalendarContract.Events.TITLE, value)
            begin?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, it) }
        }
        GuideDirectKind.Map -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(value)))
        GuideDirectKind.Web -> Intent(Intent.ACTION_VIEW, Uri.parse(value).normalizeScheme()).addCategory(Intent.CATEGORY_BROWSABLE)
        GuideDirectKind.Alarms -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        GuideDirectKind.Timers -> Intent(AlarmClock.ACTION_SHOW_TIMERS)
        // Supplying a time or length may commit it immediately even if EXTRA_SKIP_UI is false.
        GuideDirectKind.AlarmEditor -> Intent(AlarmClock.ACTION_SET_ALARM)
        GuideDirectKind.TimerEditor -> Intent(AlarmClock.ACTION_SET_TIMER)
    }
    return page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

private fun Context.usableActivity(activity: ActivityInfo): Boolean {
    val app = activity.applicationInfo ?: return false
    return activity.exported && activity.enabled && app.enabled &&
        app.flags and ApplicationInfo.FLAG_SUSPENDED == 0 &&
        UserHandle.getUserHandleForUid(app.uid) == Process.myUserHandle() &&
        (activity.permission == null || checkSelfPermission(activity.permission) == PackageManager.PERMISSION_GRANTED)
}

internal fun <T> guideDirectTarget(
    grant: GuideGrant,
    launchable: Set<String>,
    candidates: Map<T, String>,
    systemChoice: T?,
): T? {
    if (!grant.valid) return null
    val allowed = candidates.filterValues { it in launchable && grant.canControl(it) }
    return systemChoice?.takeIf { it in allowed } ?: allowed.keys.singleOrNull()
}

private class DirectActivity(
    val component: ComponentName,
    val uid: Int,
    val system: Boolean,
)

private fun Context.resolveDirect(
    kind: GuideDirectKind,
    intent: Intent,
    grant: GuideGrant,
): DirectActivity? {
    val pm = packageManager
    val flags = PackageManager.MATCH_DEFAULT_ONLY
    val selected = pm.resolveActivity(intent, flags)?.activityInfo?.let { ComponentName(it.packageName, it.name) }
    val launchable = phoneAssistLaunchers(this).mapNotNullTo(mutableSetOf()) {
        it.activityInfo?.takeIf(this::usableActivity)?.packageName
    }
    // A domain-specific app link is not a browser. Require the same component to handle arbitrary HTTPS.
    val browsers = if (kind == GuideDirectKind.Web) {
        val browser = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/")).addCategory(Intent.CATEGORY_BROWSABLE)
        pm.queryIntentActivities(browser, flags).mapNotNullTo(mutableSetOf()) {
            it.activityInfo?.takeIf(this::usableActivity)?.let { activity -> ComponentName(activity.packageName, activity.name) }
        }
    } else null
    val activities = pm.queryIntentActivities(intent, flags).mapNotNull { it.activityInfo }
        .filter(this::usableActivity)
        .associateBy { ComponentName(it.packageName, it.name) }
        .filterKeys { browsers == null || it in browsers }
    val target = guideDirectTarget(grant, launchable, activities.mapValues { it.key.packageName }, selected) ?: return null
    val app = activities.getValue(target).applicationInfo
    return DirectActivity(target, app.uid, app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
}

/** Null means not a direct command. A recognized but blocked request must never fall through to an agent. */
internal suspend fun guideDirect(
    context: Context,
    input: GuideRequest,
    grant: GuideGrant,
    permitted: () -> Boolean,
): String? {
    val command = parseGuideDirect(input) ?: return null
    command.problem?.let { return it }
    val kind = command.kind
    if (!grant.valid || !permitted()) return "已取消"
    if (!grant.controlAll && grant.controls.isEmpty()) return "请先允许操作${kind.app}"
    if (command.needsFill && !grant.fill) return "请先允许填字"
    if ((kind == GuideDirectKind.AlarmEditor || kind == GuideDirectKind.TimerEditor) &&
        context.checkSelfPermission(Manifest.permission.SET_ALARM) != PackageManager.PERMISSION_GRANTED
    ) return "请在时钟里手动设置"
    return try {
        val intent = command.intent()
        val target = withContext(Dispatchers.IO) { context.resolveDirect(kind, intent, grant) }
            ?: return "请选一个可操作的${kind.app}应用"
        val pkg = target.component.packageName
        fun live(): Boolean {
            if (!grant.canControl(pkg) || !permitted()) return false
            val latest = context.packageManager.getActivityInfo(target.component, 0)
            return latest.applicationInfo.uid == target.uid && context.usableActivity(latest)
        }
        currentCoroutineContext().ensureActive()
        if (!live()) return "已取消"
        if (Build.VERSION.SDK_INT >= 36 && target.system && kind.displayFunction != null) {
            val result = guideDirectFunction(context, pkg, kind, ::live)
            if (result != null) return result
        }
        currentCoroutineContext().ensureActive()
        if (!live()) return "已取消"
        // Never invoke a chooser or allow another app to intercept this user's input.
        context.startActivity(intent.setComponent(target.component))
        command.handoff()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        "没能打开${kind.app}"
    }
}
