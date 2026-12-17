package app.hermes.android

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun AttachmentPanel(
    p: Palette,
    session: SessionState,
    intake: AttachmentIntake,
    gesturesEnabled: Boolean = true,
    photoDrag: ComposerPhotoDrag? = null,
    onPreview: (List<RecentComposerPhoto>, Int) -> Unit,
) {
    val context = LocalContext.current
    val revision = intake.photoAccessRevision
    val allowed = canReadRecentPhotos(context)
    val images = intake.recentPhotos.takeIf { allowed }
    LaunchedEffect(intake, revision, allowed) { intake.refreshRecentPhotos(context) }
    var filter by remember(session, intake, revision, allowed) { mutableStateOf<String?>(null) }
    val albums = remember(images) { images.orEmpty().mapNotNull { it.album }.distinct() }
    val selected = filter?.takeIf { it in albums }
    val photos = remember(images, selected) { images.orEmpty().filter { selected == null || it.album == selected } }
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().testTag("attachment-panel")) {
        RecentPhotoGrid(
            p = p,
            photos = photos,
            session = session,
            intake = intake,
            enabled = gesturesEnabled,
            photoDrag = photoDrag,
            album = selected,
            header = {
                PhotoAlbumHeader(session, intake, selected, albums, gesturesEnabled) { filter = it }
            },
            empty = {
                if (allowed && images == null) {
                    ResponseWaitingDots(p, description = "读取照片")
                } else if (allowed) {
                    Text(
                        "暂无最近照片",
                        Modifier.fillMaxWidth().padding(12.dp),
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    TextButton(onClick = intake::requestPhotoAccess, enabled = gesturesEnabled) {
                        Text("允许访问最近照片")
                    }
                    TextButton(onClick = { intake.openPhotos(session) }, enabled = gesturesEnabled) {
                        Text("系统选图")
                    }
                }
            },
            onPreview = { onPreview(photos, it) },
        )
    }
}

@Composable
private fun PhotoAlbumHeader(
    session: SessionState,
    intake: AttachmentIntake,
    selected: String?,
    albums: List<String>,
    enabled: Boolean,
    onSelect: (String?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val group = session.hostedRoomKey != null
    val limit = if (group) GROUP_ATTACHMENT_LIMIT else MAX_COMPOSER_IMAGES
    val count = limit - intake.remainingPhotoSlots(session)
    var choose by remember(session) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f)) {
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClick = { choose = true }),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    selected ?: "最近照片",
                    Modifier.weight(1f, fill = false),
                    color = colors.onSurface,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Icon(
                    painterResource(R.drawable.ic_arrow_down),
                    null,
                    Modifier.size(17.dp),
                    tint = colors.onSurfaceVariant,
                )
            }
            DropdownMenu(expanded = choose, onDismissRequest = { choose = false }) {
                DropdownMenuItem(
                    text = { Text("从系统相册选择") },
                    onClick = {
                        choose = false
                        intake.openPhotos(session)
                    },
                )
                for (album in listOf(null) + albums) {
                    DropdownMenuItem(
                        text = { Text(album ?: "最近照片", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = {
                            choose = false
                            onSelect(album)
                        },
                    )
                }
            }
        }
        if (count > 0) {
            Text(
                if (group) "已选 $count/$limit 件" else "已选 $count/$limit 张",
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium.tabular(),
            )
        }
    }
}

@Composable
internal fun SourceTile(
    p: Palette,
    label: String,
    icon: Int,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .clip(shape)
            .background(p.field, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = 4.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = scheme.onSecondaryContainer)
        Text(label, color = p.ink, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ComposerPicture(
    uri: Uri,
    limit: Int,
    p: Palette,
    modifier: Modifier,
    scale: ContentScale,
    name: String?,
    onReady: ((ImageBitmap) -> Unit)? = null,
) {
    val context = LocalContext.current
    key(uri, limit) {
        val image by produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.IO) { loadComposerPreview(context, uri, limit)?.asImageBitmap() }
        }
        val loaded = image
        // Keep the touch and accessibility node alive if decoding finishes between DOWN and UP.
        Box(modifier.semantics { if (name != null) contentDescription = name }, contentAlignment = Alignment.Center) {
            if (loaded != null) {
                if (onReady != null) SideEffect { onReady(loaded) }
                Image(loaded, null, Modifier.matchParentSize(), contentScale = scale)
            } else {
                AppIcon(name = AppIconName.Photo, size = 24.dp, tint = p.ink2)
            }
        }
    }
}

@Composable
internal fun rememberDraftPhotoSources(session: SessionState): List<String?> {
    val items = session.draftAttachments
    return remember(items) { items.filter { it.isImage }.map { it.sourceUri } }
}

@Composable
internal fun PhotoMark(
    p: Palette,
    order: Int,
    name: String,
    importing: Boolean,
    modifier: Modifier,
    cancelImport: Boolean = false,
    enabled: Boolean = true,
    onToggle: () -> Unit,
) {
    val checked = order >= 0 || (importing && cancelImport)
    val label = if (checked) "取消选择$name" else "选择$name"
    val circle = with(LocalDensity.current) { (12.sp.toDp() * 1.45f + 6.dp).coerceIn(24.dp, 38.dp) }
    Box(
        modifier
            .size(48.dp)
            .toggleable(value = checked, enabled = enabled && (!importing || cancelImport), role = Role.Checkbox) { onToggle() }
            .semantics {
                contentDescription = label
                stateDescription =
                    when {
                        importing -> "正在加入草稿"
                        order >= 0 -> "已选第 " + (order + 1) + " 项"
                        else -> "未选中"
                    }
            }.padding(5.dp),
        contentAlignment = Alignment.TopEnd,
    ) {
        val scheme = MaterialTheme.colorScheme
        Box(
            Modifier
                .size(circle)
                .background(if (order >= 0) scheme.primary else Color.Black.copy(alpha = .4f), CircleShape)
                .border(1.5.dp, Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (order >= 0 || importing) {
                Text(
                    if (importing) "…" else (order + 1).toString(),
                    color = if (order >= 0) scheme.onPrimary else Color.White,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                )
            }
        }
    }
}
