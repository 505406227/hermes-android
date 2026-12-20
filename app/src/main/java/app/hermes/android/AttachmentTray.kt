package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun AttachmentTray(
    p: Palette,
    session: SessionState,
    intake: AttachmentIntake,
    onPreview: (List<RecentComposerPhoto>, Int) -> Unit,
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val itemShape = RoundedCornerShape(14.dp)
    val copies = session.draftAttachments.any { it.processedCopy && it.isImage }
    Text(
        "发给 " + session.attachmentRecipient,
        Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp),
        style = typography.labelMedium,
        color = scheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
    if (copies) {
        Text(
            PROCESSED_PHOTO_NOTICE,
            Modifier.padding(horizontal = 12.dp),
            style = typography.labelSmall,
            color = scheme.primary,
        )
    }
    LazyRow(
        Modifier.padding(start = 8.dp, top = 6.dp, end = 6.dp).testTag("draft-attachments"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(session.draftAttachments, key = { it.id }) { item ->
            Row(
                Modifier.clip(itemShape).background(scheme.surfaceContainerLow, itemShape),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val uri = intake.store.previewUri(item)
                Row(
                    Modifier
                        .heightIn(min = 48.dp)
                        .widthIn(min = 48.dp, max = 168.dp)
                        .clickable(role = Role.Button, onClickLabel = "预览" + item.name) {
                            if (item.isImage) {
                                val photos = session.draftAttachments.filter { it.isImage }
                                val start = photos.indexOfFirst { it.id == item.id }
                                if (start >= 0) {
                                    onPreview(photos.map { RecentComposerPhoto(intake.store.previewUri(it), it.name, it.id) }, start)
                                }
                            } else {
                                val intent =
                                    Intent(Intent.ACTION_VIEW)
                                        .setDataAndType(uri, item.mime)
                                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                try {
                                    context.startActivity(intent)
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(context, "没有可打开此文件的应用", Toast.LENGTH_SHORT).show()
                                } catch (_: SecurityException) {
                                    Toast.makeText(context, "当前无法预览此文件", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }.padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (item.isImage) {
                        ComposerPicture(uri, 160, p, Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)), ContentScale.Crop, item.name)
                        if (item.processedCopy) Text("处理副本", style = typography.labelSmall, color = scheme.primary)
                    } else {
                        Icon(painterResource(R.drawable.ic_attach_document), null, Modifier.size(20.dp), tint = scheme.primary)
                        Column {
                            Text(
                                item.name,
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
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClickLabel = "移除" + item.name) {
                            session.removeDraftAttachment(item.id)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painterResource(R.drawable.ic_session_search_clear),
                        "移除" + item.name,
                        Modifier.size(16.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
