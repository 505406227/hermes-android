package app.hermes.android

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalPhoneApi = staticCompositionLocalOf<Api?> { null }

@Composable
internal fun ExportDocument(text: String, table: AssistantTable? = null) {
    val save = currentDeliverySaver() ?: return
    val context = LocalContext.current
    if (Build.VERSION.SDK_INT < 29) {
        if (table != null) DeliveryTextAction("保存 CSV", "对比表.csv", "text/csv", table::toCsv)
        return
    }
    var open by remember(text, table) { mutableStateOf(false) }
    Box {
        if (table == null) {
            HermesIconButton(
                AppIconName.Download,
                "保存为文档",
                onClick = { open = true },
                modifier = Modifier.testTag("message-document"),
            )
        } else {
            TextButton(onClick = { open = true }) { Text("保存表格") }
        }
        if (open) {
            val tables = remember(text, table) {
                if (table != null) listOf(table) else assistantRichBlocks(text).mapNotNull { it.table }
            }
            val title = if (table != null) "对比表" else documentTitle(text)
            ContextActionMenu(true, { open = false }) {
                for (format in OfficeFormat.entries) {
                    if (table != null && format != OfficeFormat.Excel) continue
                    if (format == OfficeFormat.Excel && tables.size !in 1..16) continue
                    val icon = when (format) {
                        OfficeFormat.Word -> AppIconName.Doc
                        OfficeFormat.Excel -> AppIconName.Analytics
                        OfficeFormat.Slides -> AppIconName.SplitH
                    }
                    ContextActionItem(format.label, simpleIcon(icon)) {
                        open = false
                        save("$title.${format.ext}", format.mime) {
                            withContext(Dispatchers.Default) {
                                convertOffice(context, officeRequest(format, title, text, tables))
                            }
                        }
                    }
                }
                if (table != null) {
                    ContextActionItem("CSV", simpleIcon(AppIconName.Doc)) {
                        open = false
                        save("$title.csv", "text/csv") { withContext(Dispatchers.Default) { table.toCsv().encodeToByteArray() } }
                    }
                }
            }
        }
    }
}


// Recover completed tool deliveries even if a provider rewrites or omits its attachment fence.
internal fun referencedOfficeFiles(parts: List<Part>): List<String> {
    val keys = linkedSetOf<String>()
    for (part in parts) {
        if (part is Part.Tool && !part.failed && part.name == "phone_office") {
            val id = runCatching { org.json.JSONObject(part.result).optString("id") }.getOrNull()
            if (id != null && id.matches(Regex("[a-f0-9]{32}"))) keys += id
        }
    }
    return keys.filterNot { id -> parts.any { it is Part.Text && "hermes-file" in it.text && id in it.text } }
}

@Composable
internal fun MissingOfficeAttachments(parts: List<Part>) {
    if (LocalPhoneApi.current != null) {
        for (key in remember(parts) { referencedOfficeFiles(parts) }) OfficeAttachment(key)
    }
}
@Composable
internal fun phoneOfficeLibrary(): List<OfficeFile> {
    if (LocalPhoneApi.current == null) return emptyList()
    val context = LocalContext.current
    val files by produceState<List<OfficeFile>>(emptyList(), context) {
        value = withContext(Dispatchers.IO) {
            val home = context.noBackupFilesDir
            val dir = java.io.File(home.canonicalFile, "hermes-home/.hermes/android-exports")
            if (dir.canonicalFile != dir) return@withContext emptyList()
            dir.listFiles().orEmpty().asSequence()
                .filter { it.extension == "json" }
                .mapNotNull { officeFile(home, it.nameWithoutExtension) }
                .sortedByDescending { it.file.lastModified() }.toList()
        }
    }
    return files
}

@Composable
internal fun OfficeAttachment(id: String) {
    if (LocalPhoneApi.current == null) return
    val context = LocalContext.current
    val file by produceState<OfficeFile?>(null, id) {
        value = withContext(Dispatchers.IO) { officeFile(context.noBackupFilesDir, id) }
    }
    file?.let { OfficeFileRow(it) }
}

@Composable
internal fun OfficeFileRow(file: OfficeFile) {
    val save = currentDeliverySaver() ?: return
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().hermesSegmentedCard(0, 1)
            .clickable(onClickLabel = "保存文件") { save(file.name, file.format.mime, file::load) }
            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp).testTag("office-file"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(AppIconName.Doc, size = 24.dp, tint = scheme.primary)
        Text(file.name, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        AppIcon(AppIconName.Download, size = 20.dp, tint = scheme.onSurfaceVariant)
    }
}
