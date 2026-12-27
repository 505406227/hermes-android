package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.hermes.android.designsystem.HermesIcon

internal enum class InterfaceMode(
    val labelKey: AppStringKey,
    val descriptionKey: AppStringKey,
) {
    Simple(AppStringKey.PRESET_SIMPLE, AppStringKey.PRESET_SIMPLE_HINT),
    Advanced(AppStringKey.PRESET_ADVANCED, AppStringKey.PRESET_ADVANCED_HINT),
    Full(AppStringKey.PRESET_FULL, AppStringKey.PRESET_FULL_HINT),
}

@Composable
internal fun InterfaceMode.layoutValue(): String = hermesString(AppStringKey.PRESET_LAYOUT_VALUE, hermesString(labelKey))

internal fun HermesLocale.listSeparator(): String =
    when (this) {
        HermesLocale.ZH_CN, HermesLocale.SYSTEM -> "、"
        HermesLocale.AR -> "، "
        else -> ", "
    }

private const val PRESET_KEY = "standard_menu_preset"

// Device appearance only. No account, bot, permission or service preferences.
internal val LocalInterfacePreferences = staticCompositionLocalOf<SharedPreferences?> { null }

@Composable
private fun interfacePreferences(): SharedPreferences =
    LocalInterfacePreferences.current
        ?: LocalContext.current.applicationContext.getSharedPreferences("hermes_interface", Context.MODE_PRIVATE)

private fun SharedPreferences.readPreset(): InterfaceMode {
    val name = all[PRESET_KEY] as? String
    return InterfaceMode.entries.firstOrNull { it.name == name } ?: InterfaceMode.Simple
}

@Composable
internal fun rememberInterfaceMode(): InterfaceMode {
    val prefs = interfacePreferences()
    var mode by remember(prefs) { mutableStateOf(prefs.readPreset()) }
    DisposableEffect(prefs) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
                if (key == null || key == PRESET_KEY) mode = source.readPreset()
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        mode = prefs.readPreset()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return mode
}

@Composable
internal fun InterfacePresetRow() {
    val mode = rememberInterfaceMode()
    var open by rememberSaveable { mutableStateOf(false) }
    ProfileSettingsRow(
        title = hermesString(AppStringKey.PRESET_QUICK),
        supportingContent = { SettingsDetailText(mode.layoutValue()) },
        iconRes = HermesIcon.Mode.drawableRes,
        modifier = Modifier.testTag("interface-preset"),
        onClick = { open = true },
    )
    if (open) InterfacePresetDialog { open = false }
}

@Composable
internal fun InterfacePresetDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(hermesString(AppStringKey.PRESET_LAYOUT)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                InterfacePresetOptions(onChosen = onDismiss)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(hermesString(AppStringKey.ACTION_CANCEL)) } },
    )
}

@Composable
internal fun InterfacePresetOptions(onChosen: () -> Unit) {
    val mode = rememberInterfaceMode()
    val prefs = interfacePreferences()
    Text(hermesString(AppStringKey.PRESET_SCOPE))
    Column(Modifier.selectableGroup()) {
        InterfaceMode.entries.forEach { option ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("preset-${option.name}")
                    .selectable(
                        selected = option == mode,
                        role = Role.RadioButton,
                        onClick = {
                            prefs.edit { putString(PRESET_KEY, option.name) }
                            onChosen()
                        },
                    ).padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = option == mode, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(hermesString(option.labelKey), style = MaterialTheme.typography.titleSmall)
                    Text(hermesString(option.descriptionKey), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
internal fun WelcomeQuickStart(
    show: Boolean,
    onToggle: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InterfacePresetRow()
        val expansion = hermesString(if (show) AppStringKey.SETUP_EXPANDED else AppStringKey.SETUP_COLLAPSED)
        TextButton(
            onClick = onToggle,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("welcome-tutorial")
                    .semantics { stateDescription = expansion },
        ) {
            Text(hermesString(if (show) AppStringKey.START_HIDE else AppStringKey.START_SHOW))
        }
        if (show) {
            QuickStartGuide()
            Text(hermesString(AppStringKey.START_REPLAY))
        }
    }
}

@Composable
internal fun QuickStartGuide() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val heading = Modifier.semantics { heading() }
        Text(hermesString(AppStringKey.START_CONNECT), modifier = heading, style = MaterialTheme.typography.titleSmall)
        Text(hermesString(AppStringKey.START_CONNECT_HINT))
        Text(hermesString(AppStringKey.START_CHAT), modifier = heading, style = MaterialTheme.typography.titleSmall)
        Text(hermesString(AppStringKey.START_CHAT_HINT))
        Text(hermesString(AppStringKey.START_PHONE), modifier = heading, style = MaterialTheme.typography.titleSmall)
        Text(hermesString(AppStringKey.START_PHONE_HINT))
    }
}
