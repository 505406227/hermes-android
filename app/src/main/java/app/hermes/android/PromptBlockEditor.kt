package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import org.json.JSONArray
import java.time.ZonedDateTime

private val blockSaver =
    Saver<PromptBlock, String>(
        save = { encodePromptBlocks(listOf(it.copy(body = ""))).toString() },
        restore = { decodePromptBlocks(JSONArray(it)).single() },
    )

@Composable
internal fun <T> PromptPicker(
    label: String,
    choices: List<T>,
    display: (T) -> String,
    onPick: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    // This menu leaves focus in the editor. Consume Back before the enclosing settings page.
    BackHandler(enabled = open) { open = false }
    Box {
        TextButton(onClick = { open = true }) { Text(label) }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            properties = PopupProperties(focusable = false),
        ) {
            for (value in choices) {
                DropdownMenuItem(
                    text = { Text(display(value)) },
                    onClick = {
                        open = false
                        onPick(value)
                    },
                )
            }
        }
    }
}

internal fun TextFieldValue.insertPromptValue(value: String): TextFieldValue {
    val edited = text.replaceRange(selection.min, selection.max, value)
    return TextFieldValue(edited, TextRange(selection.min + value.length))
}

@Composable
internal fun PromptBlockEditor(
    original: PromptBlock,
    saveAsCopy: Boolean = false,
    snippets: List<PromptBlock>,
    onBack: () -> Unit,
    onSave: (PromptBlock) -> Unit,
) {
    var block by rememberSaveable(original, stateSaver = blockSaver) { mutableStateOf(original) }
    var body by rememberSaveable(original, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(original.body, TextRange(original.body.length)))
    }
    val scroll = androidx.compose.foundation.rememberScrollState()
    var condition by rememberSaveable { mutableStateOf<Int?>(null) }

    fun insert(value: String) {
        body = body.insertPromptValue(value)
    }

    val edit = condition
    if (edit != null) {
        PromptConditionEditor(
            original = block.conditions.getOrNull(edit),
            onCancel = { condition = null },
            onSave = { next ->
                val list = block.conditions.toMutableList()
                if (next == null) {
                    if (edit in list.indices) list.removeAt(edit)
                } else if (edit !in list.indices) {
                    list.add(next)
                } else {
                    list[edit] = next
                }
                block = block.copy(conditions = list)
                condition = null
            },
        )
        return
    }
    ProfileSettingsLayout(
        title = "编辑区块",
        onBack = onBack,
        scrollState = scroll,
        action = {
            TextButton(
                onClick = { onSave(block.copy(title = block.title.trim(), group = block.group.trim(), body = body.text)) },
                modifier = Modifier.testTag("save-prompt-block"),
                enabled = body.text.isNotBlank(),
            ) { Text(if (saveAsCopy) "另存为新区块" else "保存") }
        },
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            PromptPicker(block.phase.label, PromptPhase.entries, { it.label }) { block = block.copy(phase = it) }
            Switch(checked = block.enabled, onCheckedChange = { block = block.copy(enabled = it) })
        }
        OutlinedTextField(
            value = block.title,
            label = { Text("区块标题（可选）") },
            onValueChange = { block = block.copy(title = it) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("block-title"),
        )
        OutlinedTextField(
            value = body,
            label = { Text("正文") },
            onValueChange = { body = it },
            minLines = 4,
            modifier = Modifier.fillMaxWidth().testTag("block-body"),
        )
        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
            PromptPicker("变量", PromptVariable.entries, { it.label }) { insert(it.token) }
            PromptPicker("固定此刻", PromptVariable.entries.filter { it.time }, { it.label }) { field ->
                field.value(PhoneContextSnapshot(ZonedDateTime.now()))?.let(::insert)
            }
            if (snippets.isNotEmpty()) PromptPicker("常用片段", snippets, { it.label }) { insert(it.body) }
        }
        if (PromptVariable.Location.token in body.text) {
            Text("没开位置或无法定位时，跳过整个区块。", style = MaterialTheme.typography.bodySmall)
        }
        if (block.conditions.isNotEmpty()) SettingsSectionHeader("附加条件")
        if (block.conditions.size > 1) {
            PromptPicker(if (block.any) "任一满足" else "全部满足", listOf(false, true), { if (it) "任一满足" else "全部满足" }) {
                block = block.copy(any = it)
            }
        }
        for ((index, item) in block.conditions.withIndex()) {
            HermesListRow(title = item.label, onClick = { condition = index })
        }
        HermesButton("添加条件", onClick = { condition = block.conditions.size }, style = HermesButtonStyle.Text)
        OutlinedTextField(
            value = block.group,
            onValueChange = { block = block.copy(group = it) },
            singleLine = true,
            label = { Text("互斥组（可选）") },
            supportingText = if (block.group.isBlank()) null else ({ Text("同组只发送第一个符合条件的区块。") }),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun PromptConditionEditor(
    original: PromptCondition?,
    onCancel: () -> Unit,
    onSave: (PromptCondition?) -> Unit,
) {
    var field by rememberSaveable { mutableStateOf(original?.field ?: ConditionField.Battery) }
    var op by rememberSaveable { mutableStateOf(original?.op ?: ConditionOp.Less) }
    var value by rememberSaveable { mutableStateOf(original?.value ?: "20") }
    val active = PromptCondition(field, op, value)
    ProfileSettingsLayout(
        title = "附加条件",
        onBack = onCancel,
        action = { TextButton(enabled = active.valid, onClick = { onSave(active) }) { Text("完成") } },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PromptPicker(field.label, ConditionField.entries, { it.label }) { kind ->
                if (kind != field) {
                    field = kind
                    op = if (kind == ConditionField.Battery) ConditionOp.Less else ConditionOp.Equals
                    value = kind.choices.firstOrNull() ?: "20"
                }
            }
            if (field == ConditionField.Battery) {
                PromptPicker(op.label, ConditionOp.entries, { it.label }) { op = it }
                OutlinedTextField(
                    value = value,
                    onValueChange = { if (it.length <= 3 && it.all(Char::isDigit)) value = it },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    label = { Text("电量百分比（0–100）") },
                    isError = !active.valid,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                fun label(wire: String) =
                    when (wire) {
                        "true" -> "是"
                        "false" -> "否"
                        else -> wire
                    }
                PromptPicker(label(value), field.choices, ::label) { value = it }
            }
            if (original != null) HermesButton("移除条件", onClick = { onSave(null) }, style = HermesButtonStyle.Text)
        }
    }
}
