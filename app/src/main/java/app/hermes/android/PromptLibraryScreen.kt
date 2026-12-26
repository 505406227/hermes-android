package app.hermes.android

import android.content.ContentResolver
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LocalPromptFileAccess = staticCompositionLocalOf<StorageAccess?> { null }

@Composable
internal fun ProvidePromptFileAccess(
    access: StorageAccess?,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalPromptFileAccess provides access, content = content)
}

internal fun promptReader(
    grant: SettingsFileGrant,
    profile: String?,
): String = exportProof(grant.read, profile.orEmpty())

internal fun promptExportTicket(
    reader: String,
    library: List<SavedPrompt>,
    selection: String,
): String? {
    val text = promptExportText(library, selection) ?: return null
    return "$selection:" + exportProof("$reader:$selection", text)
}

internal fun BotProfilePreferences.confirmedPromptExport(
    reader: String,
    ticket: String,
): String? {
    val selection = ticket.substringBefore(':')
    val stored = if (selection == "daily") emptyList() else portablePrompts()
    val text = promptExportText(stored, selection) ?: return null
    return text.takeIf { ticket == "$selection:" + exportProof("$reader:$selection", text) }
}

internal fun promptExportText(
    library: List<SavedPrompt>,
    selection: String,
): String? {
    val items =
        when (selection) {
            "all" -> library.takeIf { it.isNotEmpty() } ?: return null
            "daily" -> listOf(dailyPrompt)
            else -> listOf(library.getOrNull(selection.toIntOrNull() ?: return null) ?: return null)
        }
    return encodePromptLibrary(items)
}

@Composable
internal fun PromptLibraryScreen(
    access: StorageAccess?,
    preferences: BotProfilePreferences,
    current: PhonePrompts,
    profile: String?,
    library: List<SavedPrompt>,
    error: String?,
    onUpdate: (List<SavedPrompt>) -> Boolean,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    onApply: (PhonePrompts) -> Unit,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var snippet by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<SavedPrompt?>(null) }
    var remove by remember { mutableStateOf<SavedPrompt?>(null) }
    val latest by rememberUpdatedState(access)
    val reader = remember(access, profile) { access?.let { promptReader(it.grant, profile) } }
    var incoming by retain(reader) { mutableStateOf<List<SavedPrompt>?>(null) }
    var importing by rememberSaveable(reader) { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable(reader) { mutableStateOf<String?>(null) }
    var result by rememberSaveable(reader) { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val canPick = reader != null && importing == null && exporting == null && !busy

    fun currentAccess(): Boolean = access != null && latest === access && access.current()

    fun canReportToVisible(): Boolean {
        val visible = latest ?: return false
        return access != null && access.grant.mayReportTo(visible.grant) && visible.current()
    }

    val openFile =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val expected = importing
            importing = null
            if (uri == null || reader == null || expected != reader || busy || !currentAccess()) return@rememberLauncherForActivityResult
            busy = true
            scope.launch {
                try {
                    val items =
                        withContext(Dispatchers.IO) {
                            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                            val job = currentCoroutineContext()
                            val raw =
                                readReviewedSettings(
                                    checkCurrent = {
                                        job.ensureActive()
                                        check(currentAccess())
                                    },
                                    open = { resolver.openInputStream(uri) },
                                )
                            decodePromptLibrary(raw)
                        }
                    if (!currentAccess()) return@launch
                    incoming = items
                    result = null
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    if (currentAccess()) result = "请选择 2 MB 以内的提示词文件。"
                } finally {
                    busy = false
                }
            }
        }
    val createFile =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val ticket = exporting
            exporting = null
            if (uri == null || reader == null || ticket == null || busy || !currentAccess()) {
                return@rememberLauncherForActivityResult
            }
            busy = true
            scope.launch {
                try {
                    // If rotation interrupts the provider, the same login must still see the warning.
                    result = SettingsExportResult.Unconfirmed.warning
                    val written =
                        withContext(Dispatchers.IO) {
                            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                            writeReviewedSettings(
                                current = ::currentAccess,
                                confirmed = { preferences.confirmedPromptExport(reader, ticket) },
                                open = { resolver.openOutputStream(uri, "wt") },
                            )
                        }
                    if (canReportToVisible()) {
                        result = if (written == SettingsExportResult.Changed) "模板已变化，请重新选择" else written.warning
                        if (written != SettingsExportResult.Saved && currentAccess()) onRefresh()
                    }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    if (canReportToVisible()) result = "未能导出，请换个位置重试。"
                } finally {
                    busy = false
                }
            }
        }

    fun saveFile(selection: String) {
        val currentReader = reader ?: return
        if (!canPick || !currentAccess()) return
        busy = true
        scope.launch {
            try {
                val ticket =
                    withContext(Dispatchers.IO) {
                        promptExportTicket(currentReader, library, selection)?.takeIf {
                            preferences.confirmedPromptExport(currentReader, it) != null
                        }
                    }
                if (!currentAccess()) return@launch
                if (ticket == null) {
                    onRefresh()
                    result = "模板已变化，请重新选择"
                    return@launch
                }
                exporting = ticket
                createFile.launch("prompt-library.json")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                exporting = null
                result = "无法准备导出，请重试"
            } finally {
                busy = false
            }
        }
    }

    ProfileSettingsLayout("模板与常用片段", onBack, backEnabled = !busy) {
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
            val choices =
                buildList {
                    add("复制")
                    if (canPick) add("导出")
                    if (!builtIn) add("删除")
                }
            HermesListRow(
                title = item.name,
                subtitle = if (item.snippet) item.blocks.single().body else (if (builtIn) "内置 · " else "") + "${item.blocks.size} 个区块",
                modifier = Modifier.hermesSegmentedCard(0, 1),
                trailingContent = {
                    PromptPicker("更多", choices, { it }) {
                        when (it) {
                            "复制" -> if (!onUpdate(mergePromptLibrary(library, listOf(item)))) result = "未能保存提示词，请重试"
                            "导出" -> saveFile(if (builtIn) "daily" else library.indexOf(item).toString())
                            "删除" -> remove = item
                        }
                    }
                },
                onClick = { selected = item },
            )
        }
        Row {
            TextButton(enabled = canPick, onClick = {
                if (!currentAccess()) return@TextButton
                importing = reader
                runCatching { openFile.launch(arrayOf("application/json", "text/plain")) }.onFailure {
                    importing = null
                    result = "无法打开文件选择器"
                }
            }) {
                Text("导入提示词")
            }
            TextButton(enabled = library.isNotEmpty() && canPick, onClick = { saveFile("all") }) {
                Text("导出个人库")
            }
        }
        Text(
            "导出文件含提示词原文，请妥善保管。保存中断时文件可能为空或不完整。",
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
                    if (currentAccess() && onUpdate(library - deleted)) remove = null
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
                    error?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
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
                    if (currentAccess() && onUpdate(combined)) incoming = null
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
                val disabled =
                    chosen.map { it.phase }.distinct().filter {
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
