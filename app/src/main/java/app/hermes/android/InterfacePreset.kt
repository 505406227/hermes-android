package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.edit
import app.hermes.android.designsystem.HermesIcon

internal enum class InterfaceMode(
    @param:StringRes val labelKey: Int,
    @param:StringRes val descriptionKey: Int,
) {
    Simple(R.string.parity_preset_simple, R.string.parity_preset_simple_hint),
    Advanced(R.string.parity_preset_advanced, R.string.parity_preset_advanced_hint),
    Full(R.string.parity_preset_full, R.string.parity_preset_full_hint),
}

@Composable
internal fun InterfaceMode.layoutValue(): String =
    stringResource(R.string.parity_preset_layout_value, stringResource(labelKey))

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
    SettingsHomeRow(
        title = stringResource(R.string.parity_preset_layout),
        icon = HermesIcon.Mode.drawableRes,
        value = stringResource(mode.labelKey),
        modifier = Modifier.testTag("interface-preset"),
        onClick = { open = true },
    )
    if (open) InterfacePresetDialog { open = false }
}

/**
 * Cancel, Back and the three radio rows answer the same opening. Ignore callbacks
 * already queued when it closes. An embedded picker can answer again on its next render.
 */
@Composable
internal fun rememberPresetResponse(onDismiss: () -> Unit): (InterfaceMode?) -> Unit {
    val prefs = interfacePreferences()
    var generation by remember(prefs) { mutableIntStateOf(0) }
    val shown = generation
    DisposableEffect(prefs) {
        onDispose { generation++ }
    }
    return { choice ->
        if (generation == shown) {
            generation++
            if (choice != null) prefs.edit { putString(PRESET_KEY, choice.name) }
            onDismiss()
        }
    }
}

@Composable
internal fun InterfacePresetDialog(onDismiss: () -> Unit) {
    val finish = rememberPresetResponse(onDismiss)
    Dialog(onDismissRequest = { finish(null) }) {
        InterfacePresetPanel(finish)
    }
}

@Composable
internal fun InterfacePresetPanel(finish: (InterfaceMode?) -> Unit) {
    val title = stringResource(R.string.parity_preset_layout)
    Surface(
        modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth().semantics { paneTitle = title },
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        BoxWithConstraints {
            // Keep Cancel in reach. When even two touch targets barely fit, let it scroll with the choices.
            val inlineCancel = maxHeight < 144.dp
            val cancel: @Composable () -> Unit = {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                    TextButton(onClick = { finish(null) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.parity_action_cancel))
                    }
                }
            }
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        title,
                        modifier = Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    PresetChoices(finish)
                    if (inlineCancel) cancel()
                }
                if (!inlineCancel) cancel()
            }
        }
    }
}

@Composable
internal fun InterfacePresetOptions(onChosen: () -> Unit) {
    PresetChoices(rememberPresetResponse(onChosen))
}

@Composable
private fun PresetChoices(finish: (InterfaceMode?) -> Unit) {
    val mode = rememberInterfaceMode()
    val input = LocalInputModeManager.current
    // Touch starts at the explanation. Keyboard users start at their current choice.
    val initialFocus = remember { mode.takeIf { input.inputMode == InputMode.Keyboard } }
    Column(Modifier.selectableGroup()) {
        InterfaceMode.entries.forEach { option ->
            PresetOption(
                option = option,
                selected = option == mode,
                requestFocus = option == initialFocus,
                onSelect = { finish(option) },
            )
        }
    }
}

@Composable
private fun PresetOption(
    option: InterfaceMode,
    selected: Boolean,
    requestFocus: Boolean,
    onSelect: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    val title = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    if (requestFocus) LaunchedEffect(focus) { focus.requestFocus() }
    if (focused) {
        // The description can be taller than the viewport. Keep the title and radio together.
        LaunchedEffect(title) {
            withFrameNanos { }
            title.bringIntoView()
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("preset-${option.name}")
            .focusRequester(focus)
            .onFocusChanged { focused = it.isFocused }
            .selectable(
                selected = selected,
                role = Role.RadioButton,
                onClick = onSelect,
            ).padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().bringIntoViewRequester(title),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                modifier = Modifier.testTag("preset-mark-${option.name}"),
            )
            Text(stringResource(option.labelKey), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        }
        Text(
            stringResource(option.descriptionKey),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun QuickStartGuide() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val heading = Modifier.semantics { heading() }
        Text(
            stringResource(R.string.parity_start_connect),
            modifier = heading,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(stringResource(R.string.parity_start_connect_hint))
        Text(
            stringResource(R.string.parity_start_chat),
            modifier = heading,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(stringResource(R.string.parity_start_chat_hint))
        Text(
            stringResource(R.string.parity_start_phone),
            modifier = heading,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(stringResource(R.string.parity_start_phone_hint))
    }
}
