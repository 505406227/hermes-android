package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

internal fun promptBlockTicket(
    index: Int,
    row: PromptBlock,
): String = "$index:" + phoneTextDigest(encodePromptBlocks(listOf(row)).toString())

/** Never apply a restored edit to another row, even when it happens to share the same title. */
internal fun List<PromptBlock>.editingIndex(ticket: String): Int? {
    val index = ticket.substringBefore(':').toIntOrNull() ?: return null
    val row = getOrNull(index) ?: return null
    return index.takeIf { promptBlockTicket(index, row) == ticket }
}

@Composable
internal fun PromptBlocksScreen(
    owner: String,
    profile: String?,
    preferences: BotProfilePreferences,
    chatContract: NativeChatContract?,
    model: PhonePrompts,
    onSave: (PhonePrompts) -> Unit,
    onBack: () -> Unit,
) {
    val rows = remember(model) { model.blocks.sortedBy { it.phase } }
    val scroll = androidx.compose.foundation.rememberScrollState()
    var edit by rememberSaveable(owner, profile) { mutableStateOf<String?>(null) }
    var remove by remember(rows) { mutableStateOf<Int?>(null) }
    var preview by remember { mutableStateOf(false) }
    var showLibrary by rememberSaveable { mutableStateOf(false) }
    var adding by remember { mutableStateOf<SavedPrompt?>(null) }
    var savedLibrary by remember(preferences) { mutableStateOf<List<SavedPrompt>?>(null) }
    val currentLibrary by remember(preferences) { derivedStateOf { savedLibrary ?: preferences.promptLibrary() } }
    val library = currentLibrary
    var failure by remember { mutableStateOf<String?>(null) }

    fun saveLibrary(next: List<SavedPrompt>): Boolean {
        if (preferences.saveLibrary(next, expected = library)) {
            savedLibrary = next
            adding = null
            failure = null
            return true
        }
        val fresh = runCatching { preferences.portablePrompts() }.getOrNull()
        if (fresh != null && fresh != library) {
            savedLibrary = fresh
            failure = "提示词库已在其他窗口更新，未保存本次更改。请核对后重试。"
        } else {
            failure = "无法写入提示词库，已保留原有内容。"
        }
        return false
    }

    fun update(next: List<PromptBlock>) = onSave(model.copy(blocks = next.sortedBy { it.phase }))

    // Keep the last unfinished editor on Back, without serializing a copy of the whole library.
    val drafts = rememberSaveableStateHolder()
    var draftKey by rememberSaveable { mutableStateOf<String?>(null) }

    fun openEditor(ticket: String) {
        draftKey?.takeIf { it != ticket }?.let(drafts::removeState)
        draftKey = ticket
        edit = ticket
    }

    val edited = edit
    if (edited != null) {
        val index = remember(rows, edited) { rows.editingIndex(edited) }
        val original = remember(edited) { index?.let(rows::get) ?: PromptBlock() }
        drafts.SaveableStateProvider(edited) {
            PromptBlockEditor(
                original = original,
                saveAsCopy = index == null && edited != "new",
                snippets = library.filter { it.snippet }.map { it.blocks.single().copy(title = it.name) },
                onBack = { edit = null },
                onSave = { block ->
                    val next = rows.toMutableList()
                    if (index == null) next.add(block) else next[index] = block
                    update(next)
                    drafts.removeState(edited)
                    draftKey = null
                    edit = null
                },
            )
        }
        return
    }
    if (showLibrary) {
        val access = LocalPromptFileAccess.current?.takeIf { it.owner == owner }
        key(access?.grant?.scope, profile) {
            PromptLibraryScreen(
                access = access,
                preferences = preferences,
                current = model,
                profile = profile,
                library = library,
                error = failure,
                onUpdate = ::saveLibrary,
                onRefresh = { savedLibrary = preferences.promptLibrary() },
                onBack = { showLibrary = false },
                onApply = {
                    onSave(it)
                    showLibrary = false
                },
            )
        }
        return
    }
    ProfileSettingsLayout(
        title = "提示词区块",
        onBack = onBack,
        scrollState = scroll,
        action = { TextButton(onClick = { preview = true }) { Text("预览") } },
    ) {
        if (adding == null) failure?.let { SettingsNoticeCard(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            HermesButton("添加区块", onClick = { openEditor("new") })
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
                    colors = hermesSwitchColors(LocalPalette.current),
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
            for ((position, index) in indices.withIndex()) {
                val row = rows[index]
                val summary =
                    buildList {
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
                        onClick = { openEditor(promptBlockTicket(index, row)) },
                        trailingContent = {
                            Switch(
                                checked = row.enabled,
                                colors = hermesSwitchColors(LocalPalette.current),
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
        SettingsConfirmDialog(
            title = if (pending.snippet) "存为常用片段" else "存为模板",
            confirmLabel = "保存",
            confirmEnabled = name.isNotBlank(),
            onConfirm = { saveLibrary(mergePromptLibrary(library, listOf(pending.copy(name = name)))) },
            onDismiss = { adding = null },
            body = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    failure?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
        )
    }
    remove?.let { index ->
        SettingsConfirmDialog(
            title = "删除「${rows[index].label}」？",
            confirmLabel = "删除区块",
            destructive = true,
            onConfirm = {
                update(rows.filterIndexed { i, _ -> i != index })
                remove = null
            },
            onDismiss = { remove = null },
        )
    }
    if (preview) {
        ProfileSettingsPromptPreview(PhonePreview.FULL_FIRST, model, chatContract, onClose = { preview = false })
    }
}
