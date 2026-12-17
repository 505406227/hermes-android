package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.PhoneProtocol

internal val serviceTemplates =
    listOf(
        "Ollama" to PhoneProtocol.OLLAMA,
        "DeepSeek" to "https://api.deepseek.com/v1",
        "OpenAI" to "https://api.openai.com/v1",
        "Gemini" to "https://generativelanguage.googleapis.com/v1beta/openai",
        "Claude" to "https://api.anthropic.com/v1",
        "OpenRouter" to "https://openrouter.ai/api/v1",
        "自定义" to "",
    )

@Composable
internal fun ServiceChoice(
    services: List<SavedService>,
    selected: String,
    title: String,
    choose: (SavedService) -> Unit,
    create: (String) -> Unit,
    customize: (() -> Unit)?,
) {
    val focus = LocalFocusManager.current
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth()) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.surfaceContainer,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).heightIn(min = 52.dp)
                        .testTag("local-profiles").clickable { focus.clearFocus(); expanded = true }
                        .padding(horizontal = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(if (customize == null) AppIconName.Shield else AppIconName.Cloud, tint = colors.primary)
                    Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    AppIcon(AppIconName.ChevronDown, size = 18.dp)
                }
                if (customize != null) HermesIconButton(AppIconName.Edit, "名称和地址", customize)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth(.8f).heightIn(max = 416.dp),
        ) {
            services.forEach { item ->
                DropdownMenuItem(
                    leadingIcon = { AppIcon(if (item.account != null) AppIconName.Shield else AppIconName.Cloud) },
                    text = {
                        Column {
                            Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(item.model, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    },
                    trailingIcon = { if (item.id == selected) AppIcon(AppIconName.Check, tint = colors.primary) },
                    onClick = { expanded = false; choose(item) },
                )
            }
            if (services.isNotEmpty()) HorizontalDivider()
            serviceTemplates.forEach { (label, base) ->
                DropdownMenuItem(
                    leadingIcon = { AppIcon(if (services.isEmpty()) AppIconName.Cloud else AppIconName.Add) },
                    text = { Text(label) },
                    onClick = { expanded = false; create(base) },
                )
            }
        }
    }
}

@Composable
internal fun LocalModelChoice(
    model: String,
    models: List<String>,
    loading: Boolean,
    onChange: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    var menu by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val matching = remember(query, models) { models.filter { it.contains(query.trim(), ignoreCase = true) } }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        OutlinedTextField(
            value = model,
            onValueChange = {
                onChange(it)
                query = it
                // A catalog arriving after the user moved on must not move the start button.
                menu = !loading && models.isNotEmpty() && it.trim() !in models
            },
            label = { Text("模型") },
            singleLine = true,
            shape = MaterialTheme.shapes.large,
            isError = model.isNotEmpty() && !PhoneProtocol.modelId.matches(model.trim()),
            modifier = Modifier.fillMaxWidth().testTag("local-model")
                .onFocusChanged { if (!it.hasFocus) menu = false },
            keyboardActions = KeyboardActions(onDone = { menu = false; focus.clearFocus() }),
            trailingIcon = {
                if (loading) {
                    CircularProgressIndicator(Modifier.size(17.dp), strokeWidth = 2.dp)
                } else if (models.isNotEmpty()) {
                    HermesIconButton(
                        AppIconName.ChevronDown,
                        "选择模型",
                        {
                            val show = !menu || matching.isEmpty()
                            focus.clearFocus()
                            query = ""
                            menu = show
                        },
                        modifier = Modifier.testTag("local-choices"),
                        selected = menu && matching.isNotEmpty(),
                    )
                }
            },
        )
        if (menu && matching.isNotEmpty()) {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 226.dp).testTag("local-model-list")) {
                    items(matching, key = { it }) { name ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable {
                                focus.clearFocus()
                                onChange(name)
                                menu = false
                                query = ""
                            }.padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(name, Modifier.weight(1f), color = if (model == name) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface)
                            if (model == name) AppIcon(AppIconName.Check)
                        }
                    }
                }
            }
        }
    }
}
