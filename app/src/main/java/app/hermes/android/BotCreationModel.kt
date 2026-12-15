package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal class BotCreationCatalog(
    val snapshot: ModelCatalogSnapshot?,
    val loading: Boolean,
    val failed: Boolean,
    val watch: ModelCatalogWatch? = null,
    val load: () -> Unit,
)

/** The launching Bot suggests options. A selection changes the draft only. */
@Composable
internal fun BotCreationModel(
    source: String?,
    choices: ((String) -> BotCreationCatalog)?,
    provider: String,
    model: String,
    onChange: (String, String) -> Unit,
) {
    val focus = LocalFocusManager.current
    var manual by rememberSaveable(source) { mutableStateOf(false) }
    var choosing by remember(source) { mutableStateOf(false) }
    val explicit = provider.isNotBlank() || model.isNotBlank()
    val inherit = "沿用服务器默认模型"
    val catalog = if (source != null) choices?.invoke(source) else null

    fun open() {
        focus.clearFocus()
        if (catalog == null) {
            manual = true
            return
        }
        manual = false
        choosing = true
        if (catalog.watch == null && !catalog.loading) catalog.load()
    }

    fun reset() {
        focus.clearFocus()
        choosing = false
        manual = false
        onChange("", "")
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ProfileSettingsRow(
            title = "默认模型",
            value = if (explicit) listOf(provider, model).filter { it.isNotBlank() }.joinToString(" / ") else inherit,
            iconRes = R.drawable.ic_skills,
            onClick = ::open,
        )
        if (manual) {
            OutlinedTextField(
                value = provider,
                onValueChange = { onChange(it, model) },
                label = { Text("服务商 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("bot-model-provider"),
            )
            OutlinedTextField(
                value = model,
                onValueChange = { onChange(provider, it) },
                label = { Text("模型 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("bot-model-id"),
            )
        }
        if (manual || explicit) {
            Row {
                if (manual && catalog != null) TextButton(onClick = ::open) { Text("从目录选择") }
                TextButton(onClick = ::reset) { Text(if (explicit) inherit else "取消手动输入") }
            }
        }
        if (choosing && catalog != null) {
            WatchOpenModelCatalog(catalog.watch, catalog.load)
            val choicesNow = catalog.snapshot
            if (choicesNow != null && choicesNow.providers.any { it.models.isNotEmpty() }) {
                ModelCatalogPickerSheet(
                    title = "选择默认模型",
                    catalog = choicesNow,
                    selectedProvider = provider,
                    selectedModel = model,
                    onSelect = onChange,
                    onDismiss = { choosing = false },
                    onSwitchToManual = { manual = true },
                )
            } else {
                Text(
                    when {
                        catalog.loading -> "正在读取可选模型…"
                        catalog.failed -> "暂时读不到模型目录"
                        else -> "当前目录没有可选模型"
                    },
                )
                Row {
                    if (!catalog.loading) TextButton(onClick = catalog.load) { Text("重新读取") }
                    TextButton(onClick = {
                        choosing = false
                        manual = true
                    }) { Text("手动输入") }
                    TextButton(onClick = { choosing = false }) { Text("取消") }
                }
            }
        }
    }
}
