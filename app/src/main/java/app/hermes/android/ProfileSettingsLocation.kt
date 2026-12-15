package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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

@Composable
internal fun ProfileSettingsLocation(
    value: PhonePrompts,
    onChange: (PhonePrompts) -> Unit,
    onPreview: () -> Unit,
) {
    val context = LocalContext.current
    val access = rememberPhoneLocationAccess()
    val active = value.everyEnabled && value.location
    ProfileSettingSwitch(
        "位置",
        value.location,
        { enabled ->
            onChange(value.copy(location = enabled))
            if (enabled) access.requestIfNeeded(value.precision)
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
    val status =
        when {
            !active -> ""
            !access.approximate && !access.precise -> "未获得位置权限，本轮略过位置。"
            value.precision == PhoneLocationPrecision.PRECISE && !access.precise -> "系统仅允许近似位置"
            else -> ""
        }
    if (status.isNotEmpty()) {
        Text(
            text = status,
            modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
            color = LocalHermesSemanticColors.current.warning,
            style = MaterialTheme.typography.bodySmall,
        )
    }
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
