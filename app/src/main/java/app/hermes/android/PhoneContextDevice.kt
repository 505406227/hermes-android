package app.hermes.android

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime

internal suspend fun buildPhonePrompt(
    context: Context,
    model: PhonePrompts,
    first: Boolean,
): String = preparePhonePrompt(context, model, first).text

internal suspend fun preparePhonePrompt(
    context: Context,
    model: PhonePrompts,
    first: Boolean,
    freshLocation: Boolean = false,
    onOrdinary: ((PhonePromptPreview) -> Unit)? = null,
): PhonePromptPreview {
    val now = ZonedDateTime.now()
    val active = model.activeBlocks(first)

    fun uses(field: PromptVariable) = active.any { field.token in it.body }
    val readLanguage = (first && model.firstEnabled && model.language) || uses(PromptVariable.Language)
    val showState = model.everyEnabled && model.deviceState
    val readFacts = showState || active.any { it.conditions.isNotEmpty() } || PromptVariable.entries.any { it.sensor && uses(it) }
    val facts = if (readFacts) currentDeviceFacts(context) else PhoneFacts()
    val location = if (model.everyEnabled && model.location) readPhoneLocation(context, model.precision, now.zone, preview = freshLocation, fresh = freshLocation, minutes = model.reuseMinutes) else null
    val snapshot =
        PhoneContextSnapshot(
            now = now,
            language = if (readLanguage) phoneLanguage(context) else null,
            location = location,
            facts = facts,
            model = if (uses(PromptVariable.Model)) Build.MODEL.takeUnless { it == Build.UNKNOWN } else null,
            system = if (uses(PromptVariable.Version)) "Android ${Build.VERSION.RELEASE}" else null,
            display =
                if (uses(PromptVariable.Display)) {
                    val screen = context.resources.configuration
                    val w = screen.screenWidthDp
                    val h = screen.screenHeightDp
                    if (w > 0 && h > 0) {
                        val orientation =
                            when {
                                w > h -> "横屏"
                                w < h -> "竖屏"
                                else -> "方形"
                            }
                        "窗口 $w × $h dp（$orientation）"
                    } else {
                        null
                    }
                } else {
                    null
                },
        )
    if (first) onOrdinary?.invoke(previewPhonePrompt(model, false, snapshot))
    return previewPhonePrompt(model, first, snapshot)
}

internal suspend fun previewPhoneField(
    context: Context,
    model: PhonePrompts,
    field: PhonePromptField,
    freshLocation: Boolean = false,
): String {
    val now = ZonedDateTime.now()
    val snapshot =
        when (field) {
            PhonePromptField.LANGUAGE -> PhoneContextSnapshot(now, language = phoneLanguage(context))
            PhonePromptField.DEVICE_STATE -> PhoneContextSnapshot(now, facts = currentDeviceFacts(context))
            PhonePromptField.LOCATION -> {
                if (!model.location || !model.everyEnabled) {
                    return if (model.precision == PhoneLocationPrecision.PRECISE) {
                        "开启后可附加经纬度、定位时间和估算误差。"
                    } else {
                        "开启后可附加城市或区县名称。"
                    }
                }
                PhoneContextSnapshot(now, location = readPhoneLocation(context, model.precision, now.zone, preview = true, fresh = freshLocation, minutes = model.reuseMinutes))
            }
            else -> PhoneContextSnapshot(now)
        }
    return snapshot.text(field, model) ?: if (field == PhonePromptField.LOCATION) "暂时没有定位" else "暂无数据"
}

private fun phoneLanguage(context: Context): String? {
    val locale = context.resources.configuration.locales[0] ?: return null
    return locale.toLanguageTag()
}

private suspend fun currentDeviceFacts(context: Context): PhoneFacts =
    withContext(Dispatchers.IO) {
        val battery = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 0) ?: 0
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val charging =
            when (status) {
                BatteryManager.BATTERY_STATUS_CHARGING -> true
                BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false
                else -> null
            }
        PhoneFacts(
            battery = if (scale > 0 && level in 0..scale) (100L * level / scale).toInt() else null,
            charging = charging,
            full = status == BatteryManager.BATTERY_STATUS_FULL,
            network = runCatching { networkLabel(context) }.getOrNull(),
            powerSave = runCatching { context.getSystemService(PowerManager::class.java)?.isPowerSaveMode }.getOrNull(),
        )
    }

private fun networkLabel(context: Context): String? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val network = manager.activeNetwork ?: return "无活动网络"
    val caps = manager.getNetworkCapabilities(network) ?: return null
    return when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝网络"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "蓝牙网络"
        else -> "其他网络"
    }
}
