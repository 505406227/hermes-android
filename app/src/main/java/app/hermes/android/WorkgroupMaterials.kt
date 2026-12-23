package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class WorkgroupOrigin(
    val key: String,
    val host: String?,
    val room: HostedGroupRoom? = null,
    val event: HostedGroupEvent? = null,
    val excerpt: String = "",
    val fileNames: List<String> = emptyList(),
    val localFiles: List<ComposerAttachment> = emptyList(),
    val editing: HostedGroupRoom? = null,
)

internal data class WorkgroupMaterialActions(
    val selected: List<ComposerAttachment>,
    val busy: Boolean,
    val error: String,
    val pick: () -> Unit,
    val add: (suspend () -> List<ComposerAttachment>) -> Unit,
    val remove: (ComposerAttachment) -> Unit,
    val addHandoff: (suspend () -> ImportedProjectHandoff, (ImportedProjectHandoff, List<ComposerAttachment>) -> Unit) -> Unit,
)

@Composable
internal fun rememberWorkgroupMaterialActions(
    origin: WorkgroupOrigin,
    store: WorkgroupDraftStore,
    blobs: ComposerAttachmentStore,
): WorkgroupMaterialActions {
    val scope = rememberCoroutineScope()
    var selected by remember(origin.key) { mutableStateOf(store.materials(origin.key)) }
    var error by remember(origin.key) { mutableStateOf("") }
    var busy by remember(origin.key) { mutableStateOf(false) }

    fun importMaterials(
        load: suspend () -> ImportedProjectHandoff,
        save: (ImportedProjectHandoff, List<ComposerAttachment>) -> Unit,
        staged: MutableList<ComposerAttachment>? = null,
    ) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                val extra = load()
                val next = selected.addingImports(extra.files)
                if (next.size > GROUP_ATTACHMENT_LIMIT || next.sumOf { it.size } > GROUP_ATTACHMENT_BYTES || next.any { it.size <= 0 }) {
                    error = "最多 8 个非空附件，合计不超过 25 MB"
                    return@launch
                }
                save(extra, next)
                staged?.removeAll(next.toSet())
                selected = next
            } catch (e: CancellationException) {
                throw e
            } catch (_: AttachmentTooLarge) {
                error = "文件太大，请换个小一些的文件"
            } catch (_: Exception) {
                error = "未能添加附件，请重新选择"
            } finally {
                // Only the picker owns fresh files. Handoff and draft files can still have other owners.
                if (!staged.isNullOrEmpty()) withContext(NonCancellable + Dispatchers.IO) { staged.forEach(blobs::discard) }
                busy = false
            }
        }
    }

    fun add(load: suspend () -> List<ComposerAttachment>) {
        importMaterials({ ImportedProjectHandoff("", load()) }, { _, next -> store.saveMaterials(origin.key, next) })
    }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val unique = uris.distinct()
            val known = selected.mapNotNull { it.sourceUri }.toSet()
            if (unique.count { it.toString() !in known } + selected.size > GROUP_ATTACHMENT_LIMIT) {
                error = "最多 8 个附件"
            } else if (unique.isNotEmpty()) {
                val staged = mutableListOf<ComposerAttachment>()
                importMaterials(
                    {
                        for (uri in unique) {
                            withContext(Dispatchers.IO) { staged += blobs.importUri(uri, photoOnly = false) }
                        }
                        ImportedProjectHandoff("", staged.toList())
                    },
                    { _, next -> store.saveMaterials(origin.key, next) },
                    staged,
                )
            }
        }
    return WorkgroupMaterialActions(selected, busy, error, { picker.launch(arrayOf("*/*")) }, ::add, { file ->
        try {
            val next = selected - file
            store.saveMaterials(origin.key, next)
            selected = next
            error = ""
        } catch (_: Exception) {
            error = "未能移除附件"
        }
    }, { load, save -> importMaterials(load, save) })
}

@Composable
internal fun WorkgroupMaterials(
    origin: WorkgroupOrigin,
    groups: HostedGroups,
    blobs: ComposerAttachmentStore,
    plan: WorkgroupProposal,
    onEdit: (WorkgroupProposal) -> Unit,
    actions: WorkgroupMaterialActions,
    store: WorkgroupDraftStore,
) {
    val (selected, busy, error, pick, add, remove) = actions
    var excerptError by remember(origin.key) { mutableStateOf("") }
    var displayCount by remember(origin.key) { mutableIntStateOf(6) }
    val room = origin.room
    val thread = origin.event?.threadId?.takeIf(String::isNotEmpty)
    val events =
        room
            ?.let(groups::history)
            ?.events
            .orEmpty()
            .filter { thread == null || it.threadId == thread }
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("交接材料", Modifier.weight(1f), color = LocalPalette.current.ink)
            if (busy) {
                SettingsProgress(Modifier)
            } else {
                TextButton(enabled = selected.size < 8, onClick = pick) { Text("从手机选择") }
            }
        }
        ProjectHandoffPicker(origin, groups, blobs, store, plan, onEdit, actions)
        val excerpt = origin.excerpt.trim()
        if (excerpt.isNotEmpty()) {
            TextButton(enabled = !busy && !plan.brief.contains(excerpt), onClick = {
                val combined = listOf(plan.brief.trim(), excerpt).filter(String::isNotEmpty).joinToString("\n\n")
                if (workgroupBriefError(combined) != null) {
                    excerptError = "摘录超过议题长度，请手动选取相关部分"
                } else {
                    excerptError = ""
                    onEdit(plan.copy(brief = combined))
                }
            }) { Text("将原回复摘录加入议题") }
        }
        val missing = origin.fileNames.filter { filename -> selected.none { it.name == filename } }
        if (missing.isNotEmpty()) {
            Text(
                "请重新选择 " + missing.joinToString("、"),
                color = LocalPalette.current.ink2,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        for (file in origin.localFiles.filter { f -> selected.none { it.id == f.id } }) {
            TextButton(enabled = !busy && selected.size < 8, onClick = { add { listOf(file) } }) {
                Text("带入 ${file.name}", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val sourceFiles =
            remember(events) {
                events.asReversed().flatMap { event -> event.files.map { event to it } }.distinctBy {
                    it.first.id to
                        it.second.id
                }
            }
        for ((event, file) in sourceFiles.take(displayCount)) {
            val reference = projectAttachmentReference(room?.key.orEmpty(), event.id, file.id)
            if (selected.none { it.sourceUri == reference } && room != null) {
                TextButton(enabled = !busy && selected.size < 8, onClick = {
                    add {
                        val bytes = groups.download(room, event, file)
                        listOf(withContext(Dispatchers.IO) { blobs.importGroupFile(file, bytes, reference) })
                    }
                }) { Text("带入 ${file.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (displayCount < sourceFiles.size) TextButton(onClick = { displayCount += 6 }) { Text("显示更多群附件") }
        for (file in selected) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    selected.selectionLabel(file),
                    Modifier.weight(1f),
                    color = LocalPalette.current.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(enabled = !busy, onClick = { remove(file) }) { Text("移除") }
            }
        }
        if (error.isNotBlank()) Text(error, color = LocalPalette.current.ink)
        if (excerptError.isNotBlank()) Text(excerptError, color = LocalPalette.current.ink2)
    }
}
