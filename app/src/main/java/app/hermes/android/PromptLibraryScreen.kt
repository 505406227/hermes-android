package app.hermes.android

import android.content.ContentResolver
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun ContentResolver.readPrompts(uri: Uri): List<SavedPrompt> = decodePromptLibrary(readSettingsDocument(uri))

@Composable
internal fun PromptLibraryScreen(
    current: PhonePrompts,
    profile: String?,
    library: List<SavedPrompt>,
    error: String?,
    onUpdate: (List<SavedPrompt>) -> Unit,
    onBack: () -> Unit,
    onApply: (PhonePrompts) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var snippet by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<SavedPrompt?>(null) }
    var remove by remember { mutableStateOf<SavedPrompt?>(null) }
    var incoming by remember { mutableStateOf<List<SavedPrompt>?>(null) }
    var exporting by remember { mutableStateOf<List<SavedPrompt>?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val openFile =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                busy = true
                try {
                    incoming = withContext(Dispatchers.IO) { resolver.readPrompts(uri) }
                    result = null
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    result = "请选择 2 MB 以内的提示词文件。"
                } finally {
                    busy = false
                }
            }
        }
    val createFile =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val items = exporting
            exporting = null
            if (uri == null || items == null) return@rememberLauncherForActivityResult
            scope.launch {
                busy = true
                try {
                    withContext(Dispatchers.IO) {
                        resolver.writeSettingsDocument(uri, encodePromptLibrary(items))
                    }
                    result = null
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    result = "未能导出，请换个位置重试。"
                } finally {
                    busy = false
                }
            }
        }

    fun saveFile(items: List<SavedPrompt>) {
        exporting = items
        createFile.launch("prompt-library.json")
    }

    ProfileSettingsLayout("模板与常用片段", onBack) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesFilterChip(label = "模板", selected = !snippet, onClick = { snippet = false })
            HermesFilterChip(label = "常用片段", selected = snippet, onClick = { snippet = true })
        }
        error?.let { SettingsNoticeCard(it) }
        if (busy) SettingsProgress() else result?.let { SettingsNoticeCard(it) }
        val visible = (listOf(dailyPrompt) + library).filter { it.snippet == snippet }
        if (visible.isEmpty()) Text("还没有常用片段")
        for (item in visible) {
            val builtIn = item === dailyPrompt
            val choices = if (builtIn) listOf("复制", "导出") else listOf("复制", "导出", "删除")
            HermesListRow(
                title = item.name,
                subtitle = if (item.snippet) item.blocks.single().body else (if (builtIn) "内置 · " else "") + "${item.blocks.size} 个区块",
                modifier = Modifier.hermesSegmentedCard(0, 1),
                trailingContent = {
                    PromptPicker("更多", choices, { it }) {
                        when (it) {
                            "复制" -> onUpdate(mergePromptLibrary(library, listOf(item)))
                            "导出" -> saveFile(listOf(item))
                            "删除" -> remove = item
                        }
                    }
                },
                onClick = { selected = item },
            )
        }
        Row {
            TextButton(enabled = !busy, onClick = { openFile.launch(arrayOf("application/json", "text/plain")) }) {
                Text("导入提示词")
            }
            TextButton(enabled = library.isNotEmpty() && !busy, onClick = { saveFile(library) }) {
                Text("导出个人库")
            }
        }
        Text(
            "导出文件含提示词原文，请妥善保管。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    val candidate = selected
    if (candidate != null) {
        ApplyBlocksDialog(
            item = candidate,
            current = current,
            profile = profile,
            onClose = { selected = null },
            onApply = onApply,
        )
    }
    remove?.let { deleted ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("从本机库删除「${deleted.name}」？") },
            text = { Text("Bot 正在使用的内容会保留。") },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    remove = null
                    onUpdate(library - deleted)
                }) { Text("确认删除") }
            },
        )
    }
    incoming?.let { items ->
        val combined = mergePromptLibrary(library, items)
        AlertDialog(
            onDismissRequest = { incoming = null },
            title = { Text("导入到本机库") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("同名项会另存，Bot 的设置不变。")
                    for (item in combined.drop(library.size)) {
                        Text(item.name, style = MaterialTheme.typography.titleSmall)
                        for (block in item.blocks) {
                            Text(block.applicationSummary(), style = MaterialTheme.typography.labelMedium)
                            Text(block.body)
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { incoming = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    onUpdate(combined)
                    incoming = null
                }) { Text("导入 ${items.size} 项") }
            },
        )
    }
}

private fun PromptBlock.applicationSummary(): String =
    buildList {
        add(phase.label)
        if (!enabled) add("停用")
        if (group.isNotBlank()) add("互斥组 $group")
        if (conditions.isNotEmpty()) add(conditions.joinToString(if (any) " 或 " else " 且 ") { it.label })
    }.joinToString(" · ")

@Composable
private fun ApplyBlocksDialog(
    item: SavedPrompt,
    current: PhonePrompts,
    profile: String?,
    onClose: () -> Unit,
    onApply: (PhonePrompts) -> Unit,
) {
    var checked by remember(item) { mutableStateOf(item.blocks.indices.toSet()) }
    var replace by remember(item) { mutableStateOf(false) }
    val chosen = item.blocks.filterIndexed { index, _ -> index in checked }
    val removed = current.blocks.filter { existing -> replace && chosen.any { it.phase == existing.phase } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(item.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(profile?.let { "应用到 @$it" } ?: "保存到本机旧版说明")
                item.blocks.forEachIndexed { index, block ->
                    val selected = index in checked
                    HermesListRow(
                        title = block.label,
                        subtitle = block.applicationSummary() + "\n" + block.body,
                        modifier = Modifier.fillMaxWidth(),
                        trailingContent = { Checkbox(checked = selected, onCheckedChange = null) },
                        onClick = { checked = if (selected) checked - index else checked + index },
                    )
                }
                if (!item.snippet) {
                    HermesListRow(
                        title = "替换所选组的区块",
                        trailingContent = { Checkbox(checked = replace, onCheckedChange = null) },
                        onClick = { replace = !replace },
                    )
                }
                if (removed.isNotEmpty()) Text("将移除  " + removed.joinToString("、") { it.label })
                val disabled = chosen.map { it.phase }.distinct().filter {
                    if (it == PromptPhase.First) !current.firstEnabled else !current.everyEnabled
                }
                if (disabled.isNotEmpty()) Text(disabled.joinToString("、") { it.label } + "仍将关闭")
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("取消") } },
        confirmButton = {
            TextButton(enabled = chosen.isNotEmpty(), onClick = { onApply(current.applyBlocks(chosen, replace)) }) {
                Text(if (replace) "确认替换" else "追加区块")
            }
        },
    )
}
