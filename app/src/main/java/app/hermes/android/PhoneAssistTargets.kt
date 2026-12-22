package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.provider.Settings
import java.text.Collator

internal data class PhoneAssistTarget(
    val component: ComponentName,
    val label: String,
) {
    val pkg: String get() = component.packageName

    fun launch(context: Context) {
        context.startActivity(Intent.makeMainActivity(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal fun phoneAssistLaunchers(context: Context): List<ResolveInfo> {
    val exclusions = phoneAssistExcludedPackages(context)
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return context.packageManager
        .queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        .filter {
            it.activityInfo.exported && it.activityInfo.packageName !in exclusions
        }
}

internal fun phoneAssistTargets(context: Context): List<PhoneAssistTarget> {
    val manager = context.packageManager
    val order = Collator.getInstance()
    return phoneAssistLaunchers(context)
        .distinctBy { it.activityInfo.packageName }
        .map { info ->
            val activity = info.activityInfo
            PhoneAssistTarget(
                ComponentName(activity.packageName, activity.name),
                info.loadLabel(manager).toString().ifBlank { activity.packageName },
            )
        }
        .sortedWith { a, b -> order.compare(a.label, b.label) }
}

internal fun phoneAssistExcludedPackages(context: Context): Set<String> {
    val manager = context.packageManager
    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    return buildSet {
        add(context.packageName)
        add("android")
        add("com.android.systemui")
        add("com.android.settings")
        add("com.android.packageinstaller")
        add("com.google.android.packageinstaller")
        add("com.android.permissioncontroller")
        add("com.google.android.permissioncontroller")
        val flags = PackageManager.ResolveInfoFlags.of(0)
        manager
            .resolveActivity(Intent(Settings.ACTION_SETTINGS), flags)
            ?.activityInfo
            ?.packageName
            ?.let(::add)
        manager
            .resolveActivity(home, flags)
            ?.activityInfo
            ?.packageName
            ?.let(::add)
        // A launcher can be installed without being the current default home.
        manager.queryIntentActivities(home, flags).forEach { add(it.activityInfo.packageName) }
        Settings.Secure.getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.let {
            ComponentName.unflattenFromString(it)?.packageName?.let(::add)
        }
    }
}
