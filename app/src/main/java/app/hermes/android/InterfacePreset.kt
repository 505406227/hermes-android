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
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon

internal enum class InterfaceMode(
    val label: String,
    val description: String,
) {
    Simple("简洁", "先看聊天、查找和分享。其他操作随时可展开。"),
    Advanced("进阶", "优先显示可用的分支、分屏和记忆与技能。"),
    Full("完整", "展开全部可用的会话操作和高级设置。"),
}

private const val PRESET_KEY = "standard_menu_preset"

// Device appearance only. No account, bot, permission or service preferences.
internal val LocalInterfacePreferences = staticCompositionLocalOf<SharedPreferences?> { null }

@Composable
private fun interfacePreferences(): SharedPreferences =
    LocalInterfacePreferences.current
        ?: LocalContext.current.applicationContext.getSharedPreferences("hermes_interface", Context.MODE_PRIVATE)

private fun SharedPreferences.readPreset(): InterfaceMode {
    val name = getString(PRESET_KEY, null)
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
        title = "快捷设置",
        value = "菜单布局 · ${mode.label}",
        iconRes = HermesIcon.Mode.drawableRes,
        modifier = Modifier.testTag("interface-preset"),
        onClick = { open = true },
    )
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("菜单布局") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                InterfacePresetOptions { open = false }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("取消") } },
    )
}

@Composable
internal fun InterfacePresetOptions(onChosen: () -> Unit) {
    val mode = rememberInterfaceMode()
    val prefs = interfacePreferences()
    Text("仅调整这台设备上的标准界面。不会修改授权、模型或通知。")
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
                            prefs.edit().putString(PRESET_KEY, option.name).apply()
                            onChosen()
                        },
                    ).padding(vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = option == mode, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(option.label, style = MaterialTheme.typography.titleSmall)
                    Text(option.description, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
internal fun WelcomeQuickStart() {
    var show by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        InterfacePresetRow()
        TextButton(
            onClick = { show = !show },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("welcome-tutorial"),
        ) {
            Text(if (show) "收起入门指南" else "第一次使用？看看怎么开始")
        }
        if (show) {
            QuickStartGuide()
        }
    }
}

@Composable
internal fun QuickStartGuide() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("选择连接方式", style = MaterialTheme.typography.titleSmall)
        Text("已有 Hermes 地址就连接服务器。想在手机上运行，可以选本机，再配置模型服务。")
        Text("试着聊一句", style = MaterialTheme.typography.titleSmall)
        Text("选好助手后，试试“帮我把今天的计划分成三步”。发送前可以改写或添加附件。")
        Text("按需开启手机能力", style = MaterialTheme.typography.titleSmall)
        Text("需要读取日历或文件时，再选择允许访问的范围。可在设置中查看和撤销。")
    }
}
