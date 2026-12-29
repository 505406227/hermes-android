package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AttachmentTray(
    p: Palette,
    session: SessionState,
    intake: AttachmentIntake,
    allowRemove: Boolean = true,
    keyboardOwnerCurrent: () -> Boolean = { true },
    onPreview: (List<RecentComposerPhoto>, Int) -> Unit,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val itemShape = RoundedCornerShape(12.dp)
    var preview by remember(session, session.composerSlot, session.accessRevision, allowRemove) {
        mutableStateOf<ComposerAttachment?>(null)
    }
    val files = session.draftAttachments
    val allowRemoveNow by rememberUpdatedState(allowRemove)
    preview
        ?.takeIf {
            it in session.draftAttachments &&
                if (allowRemove) intake.dropOwner(session) != null else intake.canPreview(session)
        }?.let { file ->
            DraftDocumentPreview(session, intake, file, allowExpand = allowRemove, keyboardOwnerCurrent = keyboardOwnerCurrent) {
                preview = null
            }
        }
    val copies = session.draftAttachments.any { it.processedCopy && it.isImage }
    if (session.hostedRoomKey != null) {
        Text(
            "发给 " + session.attachmentRecipient,
            Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp),
            style = typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (copies) {
        Text(
            processedPhotoNoticeFor(session.draftAttachments),
            Modifier.padding(horizontal = 12.dp),
            style = typography.labelSmall,
            color = scheme.primary,
        )
    }
    LazyRow(
        Modifier.padding(start = 8.dp, top = 6.dp, end = 6.dp, bottom = 6.dp).testTag("draft-attachments"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(files, key = { it.id }) { item ->
            val label = files.selectionLabel(item)
            Row(
                Modifier
                    .clip(itemShape)
                    .background(scheme.surfaceContainerHigh, itemShape)
                    .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.65f), itemShape),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val uri = if (item.isImage) intake.store.previewUri(item) else null
                val previewValid =
                    remember(session, session.accessRevision, session.composerSlot, item.id) { booleanArrayOf(true) }
                val previewReadOwner =
                    remember(
                        session,
                        session.accessRevision,
                        session.composerSlot,
                        item.id,
                        session.hostedRoomKey,
                        session.previewUnavailable,
                        session.writePolicy,
                        session.forkQuarantined,
                    ) { intake.readOwner(session) }
                DisposableEffect(session, session.accessRevision, session.composerSlot, item.id) {
                    onDispose { previewValid[0] = false }
                }
                Row(
                    Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp, max = 168.dp)
                        .clickable(role = Role.Button, onClickLabel = "预览$label") {
                            if (previewValid[0] &&
                                keyboardOwnerCurrent() &&
                                item in session.draftAttachments &&
                                previewReadOwner != null &&
                                intake.canRead(previewReadOwner) &&
                                (
                                    !allowRemoveNow ||
                                        (intake.dropOwner(session) != null && !session.forkQuarantined && session.writePolicy.canWrite)
                                )
                            ) {
                                if (item.isImage) {
                                    val photos = session.draftAttachments.filter { it.isImage }
                                    val start = photos.indexOfFirst { it.id == item.id }
                                    if (start >= 0) {
                                        onPreview(
                                            photos.map {
                                                RecentComposerPhoto(
                                                    intake.store.previewUri(it),
                                                    files.selectionLabel(it),
                                                    it.id,
                                                )
                                            },
                                            start,
                                        )
                                    }
                                } else {
                                    preview = item
                                }
                            }
                        }.padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (item.isImage) {
                        ComposerPicture(
                            requireNotNull(uri),
                            160,
                            p,
                            Modifier.size(38.dp).clip(MaterialTheme.shapes.small),
                            ContentScale.Crop,
                            label,
                        )
                        if (item.processedCopy) Text("处理副本", style = typography.labelSmall, color = scheme.primary)
                    } else {
                        AppIcon(name = AppIconName.Doc, size = 20.dp, tint = scheme.primary)
                        Column {
                            Text(
                                if (item.isClipboardText) "粘贴的长文" else label,
                                color = scheme.onSurface,
                                style = typography.labelMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                android.text.format.Formatter
                                    .formatShortFileSize(context, item.size),
                                color = scheme.onSurfaceVariant,
                                style = typography.labelSmall.tabular(),
                            )
                        }
                    }
                }
                if (allowRemove) {
                    val removeValid = remember(session, session.accessRevision, session.composerSlot, item.id) { booleanArrayOf(true) }
                    val removeOwner =
                        remember(
                            session,
                            session.accessRevision,
                            session.composerSlot,
                            item.id,
                            session.previewUnavailable,
                            session.writePolicy,
                            session.forkQuarantined,
                        ) { intake.dropOwner(session) }
                    DisposableEffect(session, session.accessRevision, session.composerSlot, item.id) {
                        onDispose { removeValid[0] = false }
                    }
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClickLabel = "移除$label") {
                                if (removeValid[0] &&
                                    allowRemoveNow &&
                                    keyboardOwnerCurrent() &&
                                    !session.forkQuarantined &&
                                    session.writePolicy.canWrite &&
                                    removeOwner != null &&
                                    intake.owns(removeOwner) &&
                                    item in session.draftAttachments
                                ) {
                                    session.removeDraftAttachment(item.id)
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        AppIcon(name = AppIconName.Close, contentDescription = "移除$label", size = 16.dp, tint = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private data class PastePreview(
    val body: String,
    val excerpt: String,
    val pages: List<String>,
)

private fun readPaste(
    store: ComposerAttachmentStore,
    file: ComposerAttachment,
): PastePreview {
    val body = store.read(file).decodeToString(throwOnInvalidSequence = true)
    val pages =
        buildList {
            var start = 0
            while (start < body.length) {
                val end = minOf(start + 2_048, body.length)
                val until = if (end < body.length && body[end - 1].isHighSurrogate()) end - 1 else end
                add(body.substring(start, until))
                start = until
            }
        }
    return PastePreview(body, SmartPastePolicy.buildPreviewExcerpt(body), pages)
}

@Composable
private fun DraftDocumentPreview(
    session: SessionState,
    intake: AttachmentIntake,
    file: ComposerAttachment,
    allowExpand: Boolean = true,
    keyboardOwnerCurrent: () -> Boolean = { true },
    dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val allowExpandNow by rememberUpdatedState(allowExpand)
    val target = remember(session, file) { PasteTarget(session) }
    var issue by remember(file) { mutableStateOf<String?>(null) }
    var expanded by remember(file) { mutableStateOf(false) }
    val contents by produceState<PastePreview?>(null, file, intake) {
        if (file.isClipboardText) {
            try {
                value = withContext(Dispatchers.IO) { readPaste(intake.store, file) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                issue = "无法读取长文。请重新粘贴。"
            }
        }
    }
    val preview = contents

    val scheme = MaterialTheme.colorScheme

    fun valid() = intake.dropOwner(session) != null && target.current(session) && file in session.draftAttachments
    AlertDialog(
        onDismissRequest = dismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                if (file.isClipboardText) "粘贴的长文" else "预览文件",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
        },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text(
                        session.draftAttachments.selectionLabel(file),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface,
                    )
                    Text(
                        SmartPastePolicy.formatByteSize(file.size),
                        style = MaterialTheme.typography.labelMedium.tabular(),
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (file.isClipboardText) {
                    if (preview != null) {
                        if (preview.excerpt != preview.body) {
                            item {
                                HermesButton(
                                    text = if (expanded) "收起" else "查看全文",
                                    style = HermesButtonStyle.Text,
                                    onClick = { expanded = !expanded },
                                )
                            }
                        }
                        if (expanded) {
                            items(preview.pages) { block -> Text(block, color = scheme.onSurface) }
                        } else {
                            item { Text(preview.excerpt, color = scheme.onSurface) }
                        }
                    } else if (issue == null) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                HermesShimmerBox(Modifier.fillMaxWidth(0.92f).height(14.dp), RoundedCornerShape(6.dp))
                                HermesShimmerBox(Modifier.fillMaxWidth(0.76f).height(14.dp), RoundedCornerShape(6.dp))
                                HermesShimmerBox(Modifier.fillMaxWidth(0.58f).height(14.dp), RoundedCornerShape(6.dp))
                            }
                        }
                    }
                } else if (allowExpand && intake.dropOwner(session) != null) {
                    item { Text("所选应用可以读取这份文件。", color = scheme.onSurfaceVariant) }
                }
                issue?.let { message -> item { SettingsNoticeCard(text = message, tone = HermesBadgeTone.Danger) } }
            }
        },
        confirmButton = {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HermesButton(
                    text = "关闭",
                    style = HermesButtonStyle.Tonal,
                    onClick = dismiss,
                    modifier = Modifier.weight(1f),
                )
                if (allowExpand && intake.dropOwner(session) != null) {
                    val actionValid =
                        remember(session, session.accessRevision, session.composerSlot, file.id) { booleanArrayOf(true) }
                    val actionOwner =
                        remember(
                            session,
                            session.accessRevision,
                            session.composerSlot,
                            file.id,
                            allowExpand,
                            session.previewUnavailable,
                            session.writePolicy,
                            session.forkQuarantined,
                        ) { intake.dropOwner(session) }
                    DisposableEffect(session, session.accessRevision, session.composerSlot, file.id) {
                        onDispose { actionValid[0] = false }
                    }
                    HermesButton(
                        text = if (file.isClipboardText) "展开为正文" else "用其他应用打开",
                        style = HermesButtonStyle.Primary,
                        enabled = if (file.isClipboardText) preview != null else file.size > 0L,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            when {
                                !actionValid[0] ||
                                    !allowExpandNow ||
                                    !keyboardOwnerCurrent() ||
                                    session.forkQuarantined ||
                                    !session.writePolicy.canWrite ||
                                    actionOwner == null ||
                                    !intake.owns(actionOwner) ||
                                    !valid() -> issue = "草稿已变化。请重新打开文件。"
                                preview != null -> {
                                    if (target.expand(file, preview.body)) {
                                        dismiss()
                                    } else {
                                        issue = "转换失败。请检查草稿和本机存储。"
                                    }
                                }
                                !file.isClipboardText -> {
                                    try {
                                        val view =
                                            Intent(Intent.ACTION_VIEW)
                                                .setDataAndType(intake.store.previewUri(file), file.mime)
                                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        context.startActivity(Intent.createChooser(view, "选择查看应用"))
                                        dismiss()
                                    } catch (_: IllegalArgumentException) {
                                        issue = "文件不可用。请重新选择。"
                                    } catch (_: ActivityNotFoundException) {
                                        issue = "没有可打开此文件的应用。"
                                    } catch (_: SecurityException) {
                                        issue = "无法授权查看。请重新选择文件。"
                                    }
                                }
                            }
                        },
                    )
                }
            }
        },
    )
}
