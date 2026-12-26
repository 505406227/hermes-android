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
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import app.hermes.android.designsystem.HermesIcon

internal enum class InterfaceMode(
    val label: String,
    val description: String,
) {
    Simple("简洁", "会话右上角先显示常用操作，点「展开全部操作」查看更多。记忆与技能在「高级设置」里。"),
    Advanced("进阶", "右上角优先显示分支、分屏等可用操作，点「整理与更多操作」查看更多。记忆与技能移到设置首页。"),
    Full("完整", "右上角直接展开整理选项，其他工具仍在「对话工具」里。高级功能按组放在设置首页。"),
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
    if (open) InterfacePresetDialog { open = false }
}

@Composable
internal fun InterfacePresetDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("菜单布局") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                InterfacePresetOptions(onChosen = onDismiss)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun InterfacePresetOptions(onChosen: () -> Unit) {
    val mode = rememberInterfaceMode()
    val prefs = interfacePreferences()
    Text("点选立即生效，适用于本机所有账号的标准界面。不会修改授权、模型或通知。")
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
                    Text(option.label, style = MaterialTheme.typography.titleSmall)
                    Text(option.description, style = MaterialTheme.typography.bodyMedium)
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
        TextButton(
            onClick = onToggle,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("welcome-tutorial"),
        ) {
            Text(if (show) "收起入门指南" else "第一次使用？看看怎么开始")
        }
        if (show) {
            QuickStartGuide()
            Text("连接后，在标准界面打开「设置」里的「使用指南」，点「重看操作提示」就能再看这份指南。")
        }
    }
}

@Composable
internal fun QuickStartGuide() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val heading = Modifier.semantics { heading() }
        Text("选择连接方式", modifier = heading, style = MaterialTheme.typography.titleSmall)
        Text("已有 Hermes 地址就连接服务器。想在手机上运行，可以选本机，再配置模型服务。")
        Text("试着聊一句", modifier = heading, style = MaterialTheme.typography.titleSmall)
        Text("选好助手后，试试“帮我把今天的计划分成三步”。发送前可以改写或添加附件。")
        Text("按需开启手机能力", modifier = heading, style = MaterialTheme.typography.titleSmall)
        Text("需要读取日历或文件时，再选择允许访问的范围。可在设置中查看和撤销。")
    }
}
