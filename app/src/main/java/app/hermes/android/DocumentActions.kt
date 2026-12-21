package app.hermes.android

import android.os.Build
import android.widget.Toast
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

private fun OfficeFile.available(
    api: Api,
    actions: LibraryActions,
): Boolean {
    val instance = api.phone?.identity?.userId ?: return false
    if (!actions.current()) return false
    return origin == null || origin.account == phoneTextDigest(instance) && actions.privateAllowed(origin.profile, origin.session)
}

@Composable
internal fun phoneOfficeLibrary(actions: LibraryActions): List<OfficeFile> {
    val api = LocalPhoneApi.current ?: return emptyList()
    if (api.phone?.identity == null || !actions.current()) return emptyList()
    val context = LocalContext.current
    val resume = rememberProfileResumeRevision()
    val files by produceState<List<OfficeFile>>(emptyList(), api, actions.owner, resume) {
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
    return files.filter { it.available(api, actions) }
}

@Composable
internal fun OfficeAttachment(
    source: PrivateFileSource,
    id: String,
) {
    val api = LocalPhoneApi.current?.takeIf { it === source.account.api } ?: return
    val owner =
        api.phone
            ?.identity
            ?.userId
            ?.let(::phoneTextDigest) ?: return
    val context = LocalContext.current
    val file by produceState<OfficeFile?>(null, api, id) {
        value = withContext(Dispatchers.IO) { officeFile(context.noBackupFilesDir, id) }
    }
    file
        ?.takeIf {
            it.file.nameWithoutExtension == id && it.origin?.matches(owner, source.profile, source.sessions) == true
        }?.let { OfficeFileRow(it, source.actions) }
}

@Composable
internal fun OfficeFileRow(
    file: OfficeFile,
    actions: LibraryActions,
) {
    val api = LocalPhoneApi.current ?: return

    fun allowed() = file.available(api, actions)
    if (!allowed()) return
    val context = LocalContext.current
    val save =
        rememberDeliverySaver(
            "${actions.owner}:office:${file.saveIdentity}",
            ::allowed,
            capture = {
                val origin = file.origin
                if (origin == null) actions.current else actions.capture(origin.profile, origin.session)
            },
            recheck = file::recheck,
        ) { message ->
            if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    val label = file.origin?.let { "${file.name} · ${it.profile}" } ?: file.name
    DocumentCard(label, "office-file") {
        save(file.name, file.format.mime) {
            check(allowed()) { "文件来源已不可访问" }
            file.load().also { check(allowed()) { "文件来源已不可访问" } }
        }
    }
}

@Composable
internal fun GeneratedFileRow(
    file: SafeLibraryArtifact,
    source: PrivateFileSource,
) {
    val actions = source.actions
    val reference = file.deliveryReference() ?: return

    fun allowed() =
        file.profile == source.profile &&
            file.sessionId in source.sessions &&
            actions.privateAllowed(file.profile, file.sessionId)
    if (!allowed()) return
    if (reference.large || reference.media) {
        ManagedSaveCard(file, actions, ::allowed, showTitle = true)
        return
    }
    val client = actions.deliveries ?: return
    val context = LocalContext.current
    val save =
        rememberDeliverySaver(
            "${actions.owner}:delivery:${file.id}:${file.messageId}",
            ::allowed,
            capture = { actions.capture(file.profile, file.sessionId) },
            recheck = { client.source(file, client.lease(file, ::allowed)) },
        ) { message ->
            if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    DocumentCard(
        "${file.title} · 取回当前路径的文件",
        "generated-file",
        image = reference.mime.startsWith("image/"),
        download = { save.toDownloads(file.title, reference.mime) { client.download(file, ::allowed) } },
    ) {
        save(file.title, reference.mime) { client.download(file, ::allowed) }
    }
}

@Composable
private fun DocumentCard(
    label: String,
    tag: String,
    image: Boolean = false,
    download: (() -> Unit)? = null,
    save: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().hermesSegmentedCard(0, 1)
            .clickable(onClickLabel = "保存文件", onClick = save)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(if (image) AppIconName.Photo else AppIconName.Doc, size = 24.dp, tint = scheme.primary)
        Text(label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
        if (download != null) TextButton(onClick = download) { Text("保存到下载") }
        AppIcon(AppIconName.Download, size = 20.dp, tint = scheme.onSurfaceVariant)
    }
}
