package app.hermes.android

import android.content.ActivityNotFoundException
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalPhoneApi = staticCompositionLocalOf<Api?> { null }

@Composable
internal fun ExportDocument(
    text: String,
    table: AssistantTable? = null,
) {
    val save = currentDeliverySaver() ?: return
    val context = LocalContext.current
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
            val tables =
                remember(text, table) {
                    if (table != null) listOf(table) else assistantRichBlocks(text).mapNotNull { it.table }
                }
            val title = if (table != null) "对比表" else documentTitle(text)
            ContextActionMenu(true, { open = false }) {
                for (format in OfficeFormat.entries) {
                    if (table != null && format != OfficeFormat.Excel) continue
                    if (format == OfficeFormat.Excel && tables.size !in 1..16) continue
                    val icon =
                        when (format) {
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
        value =
            withContext(Dispatchers.IO) {
                val home = context.noBackupFilesDir
                val dir = java.io.File(home.canonicalFile, "hermes-home/.hermes/android-exports")
                if (dir.canonicalFile != dir) return@withContext emptyList()
                dir
                    .listFiles()
                    .orEmpty()
                    .asSequence()
                    .filter { it.extension == "json" }
                    .mapNotNull { officeFile(home, it.nameWithoutExtension) }
                    .sortedByDescending { it.file.lastModified() }
                    .toList()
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
        }?.let { OfficeFileRow(it, source.actions, source.current) }
}

@Composable
internal fun OfficeFileRow(
    file: OfficeFile,
    actions: LibraryActions,
    sourceAllowed: DeliveryPermission = { true },
) {
    val api = LocalPhoneApi.current ?: return

    fun allowed() = sourceAllowed() && file.available(api, actions)
    if (!allowed()) return
    val context = LocalContext.current
    var saved by remember(file.saveIdentity, actions.accessId) { mutableStateOf<SavedDelivery?>(null) }
    val save =
        rememberDeliverySaver(
            "${actions.owner}:office:${file.saveIdentity}",
            ::allowed,
            capture = {
                val origin = file.origin
                if (origin == null) actions.current else actions.capture(origin.profile, origin.session)
            },
            recheck = file::recheck,
            onSaved = { saved = it },
        ) { message ->
            if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    val label = file.origin?.let { "${file.name} · ${rememberBotDisplayLabel(it.profile)}" } ?: file.name
    DocumentCard(label, "office-file") {
        save(file.name, file.format.mime) {
            check(allowed()) { "文件来源已不可访问" }
            file.load().also { check(allowed()) { "文件来源已不可访问" } }
        }
    }
    saved?.let { OpenSavedDelivery(it) { reason -> Toast.makeText(context, reason, Toast.LENGTH_SHORT).show() } }
}

/** Share the same save journal between a reply and its authorized preview. */
internal fun SafeLibraryArtifact.saveOwner(
    account: String,
    delivery: Boolean = true,
): String {
    val owner = if (delivery) "$account:delivery" else account
    return "$owner:${inIndexScope(id)}:$messageId"
}

/** A reply card may only open the same evidence as the authorized library row.
 * A dismissed/unindexed receipt can still be saved from its own reply after rechecking it. */
@Composable
internal fun GeneratedFileRow(
    file: SafeLibraryArtifact,
    source: PrivateFileSource,
) {
    GeneratedFileCard(file, source.actions) {
        source.current() &&
            file.profile == source.profile &&
            file.sessionId in source.sessions &&
            source.actions.privateAllowed(file.profile, file.sessionId)
    }
}

@Composable
internal fun GeneratedFileCard(
    file: SafeLibraryArtifact,
    actions: LibraryActions,
    allowed: DeliveryPermission,
) {
    val reference = file.deliveryReference() ?: return
    val client = actions.deliveries ?: return
    val context = LocalContext.current
    if (!allowed()) return
    // A flat historical message without an owner stamp cannot acquire the current
    // generation merely because a replacement Bot reuses its profile and message ID.
    if (!actions.matchesReplyOwner(file)) {
        FileHint("无法核对文件来源。请在「资料」中查看成果。")
        return
    }

    val canonical = actions.resolveGenerated(file)
    val record = canonical ?: file
    val edited = record.let(actions.editor)?.edited == true
    val preview = canonical?.takeIf { reference.hasLibraryPreview && actions.canRead(it) }
    var open by remember(actions.accessId, file) { mutableStateOf<LibraryChoice?>(null) }
    val onPreview: (() -> Unit)? =
        preview?.let { item ->
            {
                val grant = actions.captureItem(item)
                if (allowed() && grant() && actions.resolveGenerated(file) == item) {
                    open = LibraryChoice(item, grant)
                }
            }
        }

    if (reference.large || reference.media) {
        ManagedSaveCard(record, actions, allowed, showTitle = true, onPreview = onPreview)
    } else {
        val owner = record.saveOwner(actions.owner)
        var saved by remember(owner, actions.accessId) { mutableStateOf<SavedDelivery?>(null) }
        val save =
            rememberDeliverySaver(
                owner,
                allowed,
                capture = {
                    if (canonical != null) {
                        actions.captureItem(record, transfer = true)
                    } else if (actions.editor(record)?.edited == true) {
                        { false }
                    } else {
                        val grant = actions.capture(file.profile, file.sessionId)
                        val route = actions.networkGrant()
                        val check: DeliveryPermission = {
                            grant?.invoke() == true && route() && allowed() && actions.editor(record)?.edited != true
                        }
                        check
                    }
                },
                recheck = { client.source(record, client.lease(record, allowed)) },
                onSaved = { saved = it },
            ) { message ->
                if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        DocumentCard(
            label = file.title,
            tag = "generated-file",
            image = reference.mime.startsWith("image/"),
            detail =
                when {
                    edited -> "已在手机上编辑"
                    preview == null -> "保存原件 · ${formatArtifactSize(reference.size)}"
                    else -> "预览 · ${formatArtifactSize(reference.size)}"
                },
            onPreview = onPreview,
            download =
                if (edited) {
                    null
                } else {
                    (
                        {
                            save.toDownloads(file.title, reference.mime) { client.download(record, allowed) }
                        }
                    )
                },
        ) {
            if (!edited) save(file.title, reference.mime) { client.download(record, allowed) }
        }
        saved?.let { OpenSavedDelivery(it) { reason -> Toast.makeText(context, reason, Toast.LENGTH_SHORT).show() } }
    }

    val choice = open ?: return
    val item = canonical?.takeIf { it.copy(kept = choice.item.kept) == choice.item }
    if (item == null || !allowed() || !choice.authorized()) {
        LaunchedEffect(choice) { open = null }
        return
    }
    val uriHandler = LocalUriHandler.current
    key(choice) {
        LibraryArtifactPreviewSheet(
            p = LocalPalette.current,
            pages = listOf(item),
            initialPage = 0,
            cache = remember { LibraryPhotos() },
            actions = actions,
            onJumpToSession = {
                if (allowed() && choice.authorized()) {
                    open = null
                    actions.jump(it)
                }
            },
            onOpenExternalUrl = { url ->
                if (allowed() && choice.authorized()) {
                    try {
                        uriHandler.openUri(url)
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
                    } catch (_: IllegalArgumentException) {
                        Toast.makeText(context, "链接无效", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            network = libraryNetwork(actions),
            onRemove = { target ->
                val grant = actions.capture(target.profile, target.sessionId)
                if (allowed() && choice.authorized() && grant != null && grant() && actions.dismiss(target)) {
                    open = null
                    Toast.makeText(context, "已移除。原消息仍在。", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, FILE_SOURCE_CHANGED, Toast.LENGTH_SHORT).show()
                }
            },
            closeForDraft = { open = null },
            onDismiss = { open = null },
        )
    }
}

@Composable
internal fun DocumentHeading(
    label: String,
    image: Boolean,
    preview: Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(if (image) AppIconName.Photo else AppIconName.Doc, size = 24.dp, tint = scheme.primary)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        AppIcon(if (preview) AppIconName.ChevronRight else AppIconName.Download, size = 20.dp, tint = scheme.onSurfaceVariant)
    }
}

@Composable
private fun DocumentCard(
    label: String,
    tag: String,
    image: Boolean = false,
    detail: String = "保存原件",
    onPreview: (() -> Unit)? = null,
    download: (() -> Unit)? = null,
    save: () -> Unit,
) {
    val primary = onPreview ?: save
    Column(
        Modifier
            .fillMaxWidth()
            .hermesSegmentedCard(0, 1)
            .testTag(tag)
            .clickable(onClickLabel = if (onPreview != null) "预览文件" else "保存原件", onClick = primary),
    ) {
        DocumentHeading(label, image, onPreview != null)
        Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
            FileHint(detail)
            if (download != null) {
                FileActions {
                    WorkspaceFileButton("保存到下载", HermesButtonStyle.Text, icon = AppIconName.Download, click = download)
                    if (onPreview != null) WorkspaceFileButton("另存", HermesButtonStyle.Text, click = save)
                }
            }
        }
    }
}
