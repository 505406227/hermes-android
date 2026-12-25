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

internal fun phoneAssistLaunchers(
    context: Context,
    allowSelfApp: Boolean = false,
    allowSystemUi: Boolean = false,
): List<ResolveInfo> {
    val exclusions =
        phoneAssistExcludedPackages(
            context = context,
            allowSelfApp = allowSelfApp,
            allowSystemUi = allowSystemUi,
        )
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return context.packageManager
        .queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        .filter {
            it.activityInfo.exported && it.activityInfo.packageName !in exclusions
        }
}

internal fun phoneAssistTargets(
    context: Context,
    allowSelfApp: Boolean = false,
    allowSystemUi: Boolean = false,
): List<PhoneAssistTarget> {
    val manager = context.packageManager
    val order = Collator.getInstance()
    return phoneAssistLaunchers(
        context = context,
        allowSelfApp = allowSelfApp,
        allowSystemUi = allowSystemUi,
    ).distinctBy { it.activityInfo.packageName }
        .map { info ->
            val activity = info.activityInfo
            PhoneAssistTarget(
                ComponentName(activity.packageName, activity.name),
                info.loadLabel(manager).toString().ifBlank { activity.packageName },
            )
        }.sortedWith { a, b -> order.compare(a.label, b.label) }
}

/**
 * OS permission, Settings, System UI consent, VPN dialog, and package-installer packages that are
 * ALWAYS blocked from automated screen reading or interaction regardless of user grant settings
 * (anti-self-escalation floor).
 */
internal fun phoneAssistHardSecurityPackages(): Set<String> =
    setOf(
        "android",
        "com.android.settings",
        "com.android.systemui",
        "com.android.vpndialogs",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
    )

internal fun phoneAssistImePackage(context: Context): String? =
    runCatching {
        Settings.Secure
            .getString(context.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.let { ComponentName.unflattenFromString(it)?.packageName }
            ?.takeIf(String::isNotBlank)
    }.getOrNull()

/**
 * System UI, Settings, framework dialogs, and Home/Launcher packages that may be included when
 * the user explicitly grants `allowSystemUiControl`.
 */
internal fun phoneAssistSystemUiPackages(context: Context): Set<String> {
    val manager = context.packageManager
    val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
    val flags = PackageManager.ResolveInfoFlags.of(0)
    return buildSet {
        add("android")
        add("com.android.systemui")
        add("com.android.settings")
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
    }
}

internal fun phoneAssistExcludedPackages(
    context: Context,
    allowSelfApp: Boolean = false,
    allowSystemUi: Boolean = false,
): Set<String> =
    buildSet {
        addAll(phoneAssistHardSecurityPackages())
        phoneAssistImePackage(context)?.let(::add)
        if (!allowSelfApp) add(context.packageName)
        if (!allowSystemUi) addAll(phoneAssistSystemUiPackages(context))
    }

internal data class ScreenAccessPolicyDecision(
    val canRead: Boolean,
    val canControl: Boolean,
    val blockedReason: String? = null,
)

/**
 * Pure screen-access evaluator enforcing:
 * 1. Hard-security OS floor ([phoneAssistHardSecurityPackages] + IME) — always blocked.
 * 2. Self-app (`context.packageName`) — requires [GuideGrant.allowSelfApp] AND blocks while
 *    [SelfAppControlGuard.isProtected] (grant editor / permission confirmation screens).
 * 3. System UI / Settings / Home launchers — requires [GuideGrant.allowSystemUi].
 * 4. Standard apps — governed by [GuideGrant.readAll] / [GuideGrant.apps] / [GuideGrant.controlAll] / [GuideGrant.controls].
 */
internal fun evaluateScreenPackageAccess(
    pkg: String,
    grant: GuideGrant,
    selfPackage: String,
    systemUiPackages: Set<String>,
    imePackage: String? = null,
    selfAppProtectedScreenActive: Boolean = SelfAppControlGuard.isProtected,
): ScreenAccessPolicyDecision {
    if (pkg.isBlank()) {
        return ScreenAccessPolicyDecision(canRead = false, canControl = false, blockedReason = "blank_package")
    }
    if (pkg in phoneAssistHardSecurityPackages() || (imePackage != null && pkg == imePackage)) {
        return ScreenAccessPolicyDecision(canRead = false, canControl = false, blockedReason = "hard_security_package")
    }
    val resolved = grant.resolveForDevice(selfPackage, systemUiPackages)
    if (pkg == selfPackage) {
        if (!grant.allowSelfApp) {
            return ScreenAccessPolicyDecision(canRead = false, canControl = false, blockedReason = "self_app_not_granted")
        }
        if (selfAppProtectedScreenActive) {
            return ScreenAccessPolicyDecision(canRead = false, canControl = false, blockedReason = "self_app_protected_screen")
        }
        val canRead = resolved.canRead(pkg)
        val canControl = canRead && grant.allowSelfAppControl && resolved.canControl(pkg)
        return ScreenAccessPolicyDecision(
            canRead = canRead,
            canControl = canControl,
            blockedReason = if (canRead) null else "self_app_not_granted",
        )
    }
    if (pkg in systemUiPackages) {
        if (!grant.allowSystemUi) {
            return ScreenAccessPolicyDecision(canRead = false, canControl = false, blockedReason = "system_ui_not_granted")
        }
        val canRead = resolved.canRead(pkg)
        val canControl = canRead && grant.allowSystemUiControl && resolved.canControl(pkg)
        return ScreenAccessPolicyDecision(
            canRead = canRead,
            canControl = canControl,
            blockedReason = if (canRead) null else "system_ui_not_granted",
        )
    }
    val canRead = resolved.canRead(pkg)
    val canControl = resolved.canControl(pkg)
    return ScreenAccessPolicyDecision(
        canRead = canRead,
        canControl = canControl,
        blockedReason = if (canRead) null else "app_not_in_grant",
    )
}
