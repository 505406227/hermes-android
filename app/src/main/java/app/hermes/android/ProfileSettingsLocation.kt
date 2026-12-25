package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.hermesChevron
import java.time.ZoneId

internal fun PhonePlace.canReuse(
    now: Long,
    minutes: Int,
): Boolean = minutes > 0 && sampledNanos in 1L..now && now - sampledNanos <= locationLifetime(minutes)

@Composable
internal fun ProfileSettingsLocation(
    value: PhonePrompts,
    onChange: (PhonePrompts) -> Unit,
    onPreview: () -> Unit,
    available: Boolean = true,
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val access = rememberPhoneLocationAccess()
    val active = available && value.everyEnabled && value.location
    ProfileSettingSwitch(
        "位置",
        value.location,
        { enabled ->
            onChange(value.copy(location = enabled))
            if (enabled && available) access.requestIfNeeded(value.precision)
        },
        enabled = value.everyEnabled,
        onPreview = onPreview,
        accessory = {
            LocationPrecisionPicker(
                precision = value.precision,
                enabled = value.everyEnabled,
                active = active,
                onPick = { precision ->
                    onChange(value.copy(precision = precision))
                    if (active) access.requestIfNeeded(precision)
                },
                onOpenSettings = {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                    try {
                        context.startActivity(intent)
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "无法打开系统应用设置", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        },
    )
    if (!active) return
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val allowed = access.approximate || access.precise
    val zone = ZoneId.systemDefault()
    // Keep the last sample in memory only, and never reuse it after a permission or precision change.
    val key = listOf(value.precision, access.approximate, access.precise, zone)
    var refresh by remember(key) { mutableStateOf(0) }
    var consumed by remember(key) { mutableStateOf(0) }
    var sample by remember(key) { mutableStateOf<PhonePlace?>(null) }
    var loading by remember(key) { mutableStateOf(false) }
    var failed by remember(key) { mutableStateOf(false) }
    LaunchedEffect(lifecycle, key, value.reuseMinutes, refresh) {
        if (!allowed) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val required = if (access.precise) value.precision else PhoneLocationPrecision.APPROXIMATE
            if (!context.allowsPhoneLocation(value, required)) {
                sample = null
                failed = true
                return@repeatOnLifecycle
            }
            val force = refresh != consumed
            consumed = refresh
            val valid = sample?.canReuse(SystemClock.elapsedRealtimeNanos(), value.reuseMinutes) == true
            if (valid && !force) return@repeatOnLifecycle
            loading = true
            try {
                val next =
                    readPhoneLocation(
                        context,
                        value.precision,
                        zone,
                        preview = true,
                        fresh = force,
                        minutes = value.reuseMinutes,
                    )
                if (!context.allowsPhoneLocation(value, next?.precision ?: required)) {
                    sample = null
                    failed = true
                } else {
                    failed = next == null
                    if (next != null) sample = next
                }
            } finally {
                loading = false
            }
        }
    }
    LocationDial(
        value.reuseMinutes,
        sample,
        loading,
        when {
            !allowed -> "未授权 · 不发送位置"
            failed -> "未获取新位置"
            value.precision == PhoneLocationPrecision.PRECISE && !access.precise -> "仅限近似位置"
            else -> ""
        },
        refresh = if (allowed) ({ refresh++ }) else null,
        change = { onChange(value.copy(reuseMinutes = it)) },
    )
}

@Composable
private fun LocationPrecisionPicker(
    precision: PhoneLocationPrecision,
    enabled: Boolean,
    active: Boolean,
    onPick: (PhoneLocationPrecision) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    fun label(mode: PhoneLocationPrecision): String = if (mode == PhoneLocationPrecision.PRECISE) "精确" else "近似"
    val scheme = MaterialTheme.colorScheme
    Box {
        TextButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier =
                Modifier.semantics {
                    contentDescription = "位置精度"
                    stateDescription = label(precision)
                },
        ) {
            Text(label(precision))
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = null,
                modifier = Modifier.size(14.dp).hermesChevron(expanded, closedDegrees = 90f, openDegrees = -90f),
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = scheme.surfaceContainerHigh,
        ) {
            for (mode in PhoneLocationPrecision.entries) {
                DropdownMenuItem(
                    text = { Text(label(mode), color = scheme.onSurface) },
                    modifier = Modifier.semantics { selected = precision == mode },
                    trailingIcon = { if (precision == mode) Text("✓", color = scheme.primary) },
                    onClick = {
                        expanded = false
                        onPick(mode)
                    },
                )
            }
            if (active) {
                DropdownMenuItem(
                    text = { Text("系统位置权限", color = scheme.onSurface) },
                    onClick = {
                        expanded = false
                        onOpenSettings()
                    },
                )
            }
        }
    }
}
