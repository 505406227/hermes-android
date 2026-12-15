package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun PromptBlocksScreen(
    profile: String?,
    preferences: BotProfilePreferences,
    chatContract: NativeChatContract?,
    model: PhonePrompts,
    onSave: (PhonePrompts) -> Unit,
    onBack: () -> Unit,
) {
    val rows = remember(model) { model.blocks.sortedBy { it.phase } }
    var edit by rememberSaveable(profile) { mutableStateOf<Int?>(null) }
    var remove by remember { mutableStateOf<Int?>(null) }
    var preview by remember { mutableStateOf(false) }
    var showLibrary by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf<SavedPrompt?>(null) }
    var library by remember(preferences) { mutableStateOf(preferences.promptLibrary()) }
    var failure by remember { mutableStateOf<String?>(null) }

    fun saveLibrary(next: List<SavedPrompt>) {
        if (preferences.saveLibrary(next)) {
            library = next
            adding = null
            failure = null
        } else {
            failure = "无法写入提示词库，已保留原有内容。"
        }
    }

    fun update(next: List<PromptBlock>) = onSave(model.copy(blocks = next.sortedBy { it.phase }))

    val edited = edit
    if (edited != null) {
        PromptBlockEditor(
            original = rows.getOrNull(edited) ?: PromptBlock(),
            snippets = library.filter { it.snippet }.map { it.blocks.single().copy(title = it.name) },
            onBack = { edit = null },
            onSave = { block ->
                val next = rows.toMutableList()
                if (edited == next.size) next.add(block) else next[edited] = block
                update(next)
                edit = null
            },
        )
        return
    }
    if (showLibrary) {
        PromptLibraryScreen(
            current = model,
            profile = profile,
            library = library,
            error = failure,
            onUpdate = ::saveLibrary,
            onBack = { showLibrary = false },
            onApply = {
                onSave(it)
                showLibrary = false
            },
        )
        return
    }
    ProfileSettingsLayout(
        title = "提示词区块",
        onBack = onBack,
        action = { TextButton(onClick = { preview = true }) { Text("预览") } },
    ) {
        failure?.let { SettingsNoticeCard(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesButton("添加区块", onClick = { edit = rows.size })
            HermesButton("模板与常用片段", onClick = { showLibrary = true }, style = HermesButtonStyle.Tonal)
        }
        for (phase in PromptPhase.entries) {
            val indices = rows.indices.filter { rows[it].phase == phase }
            val active = if (phase == PromptPhase.First) model.firstEnabled else model.everyEnabled
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SettingsSectionHeader(phase.label, Modifier.weight(1f))
                Switch(
                    checked = active,
                    onCheckedChange = { enabled ->
                        onSave(
                            if (phase == PromptPhase.First) {
                                model.copy(firstEnabled = enabled)
                            } else {
                                model.copy(everyEnabled = enabled)
                            },
                        )
                    },
                )
            }
            if (!active && indices.isNotEmpty()) Text("该组已关闭。", style = MaterialTheme.typography.bodySmall)
            if (indices.isEmpty()) {
                Text("还没有区块", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            for ((position, index) in indices.withIndex()) {
                val row = rows[index]
                val summary =
                    buildList {
                        if (!row.enabled) add("已停用")
                        if (row.group.isNotBlank()) add("互斥组 ${row.group}")
                        if (row.conditions.size == 1) add(row.conditions.single().label)
                        if (row.conditions.size > 1) add(if (row.any) "任一满足" else "全部满足")
                    }.joinToString(" · ")
                Column(
                    modifier = Modifier.fillMaxWidth().hermesSegmentedCard(0, 1).padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    HermesListRow(
                        title = row.label,
                        subtitle = summary.ifBlank { row.body.take(80) },
                        onClick = { edit = index },
                        trailingContent = {
                            Switch(
                                checked = row.enabled,
                                onCheckedChange = { enabled ->
                                    update(rows.toMutableList().apply { set(index, row.copy(enabled = enabled)) })
                                },
                            )
                        },
                    )
                    Row {
                        fun move(positionInPhase: Int) {
                            update(
                                rows.toMutableList().apply {
                                    removeAt(index)
                                    add(indices[positionInPhase], row)
                                },
                            )
                        }
                        TextButton(enabled = position > 0, onClick = { move(position - 1) }) { Text("上移") }
                        TextButton(enabled = position < indices.lastIndex, onClick = { move(position + 1) }) { Text("下移") }
                        PromptPicker("更多", listOf("复制到另一组", "存为常用片段", "删除"), { it }) { action ->
                            when (action) {
                                "复制到另一组" -> {
                                    val target = if (phase == PromptPhase.First) PromptPhase.Every else PromptPhase.First
                                    update(rows + row.copy(phase = target))
                                }
                                "存为常用片段" ->
                                    adding = SavedPrompt(row.label, listOf(PromptBlock(body = row.body)), snippet = true)
                                "删除" -> remove = index
                            }
                        }
                    }
                }
            }
        }
        if (rows.isNotEmpty()) {
            HermesButton("存为模板", onClick = { adding = SavedPrompt("我的模板", rows) }, style = HermesButtonStyle.Tonal)
        }
    }
    val pending = adding
    if (pending != null) {
        var name by remember(pending) { mutableStateOf(pending.name) }
        AlertDialog(
            onDismissRequest = { adding = null },
            title = { Text(if (pending.snippet) "存为常用片段" else "存为模板") },
            text = {
                Column {
                    OutlinedTextField(name, { name = it }, label = { Text("名称") }, singleLine = true)
                    Text(
                        if (pending.snippet) {
                            "只保存正文和变量。"
                        } else {
                            "只保存区块及其条件与顺序。固定文字会保留，不保存设备实时取值或权限。"
                        },
                    )
                    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = { TextButton(onClick = { adding = null }) { Text("取消") } },
            confirmButton = {
                TextButton(
                    enabled = name.isNotBlank(),
                    onClick = { saveLibrary(mergePromptLibrary(library, listOf(pending.copy(name = name)))) },
                ) { Text("保存") }
            },
        )
    }
    remove?.let { index ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("删除「${rows[index].label}」？") },
            confirmButton = {
                TextButton(onClick = {
                    update(rows.filterIndexed { i, _ -> i != index })
                    remove = null
                }) { Text("删除区块") }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } },
        )
    }
    if (preview) {
        ProfileSettingsPromptPreview(PhonePreview.FULL_FIRST, model, chatContract, onClose = { preview = false })
    }
}
