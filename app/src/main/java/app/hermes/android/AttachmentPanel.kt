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
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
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
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        repeat(4) {
                            HermesShimmerBox(
                                modifier = Modifier.weight(1f).aspectRatio(1f),
                                shape = RoundedCornerShape(13.dp),
                            )
                        }
                    }
                } else if (allowed) {
                    Text(
                        "暂无最近照片",
                        Modifier.fillMaxWidth().padding(12.dp),
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                } else {
                    val cardShape = RoundedCornerShape(16.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clip(cardShape)
                            .background(colors.surfaceContainerLow, cardShape)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "允许访问可快捷选取最近照片，也可直接使用系统相册。",
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            HermesButton(
                                text = "允许访问最近照片",
                                style = HermesButtonStyle.Tonal,
                                enabled = gesturesEnabled,
                                onClick = intake::requestPhotoAccess,
                            )
                            HermesButton(
                                text = "系统选图",
                                style = HermesButtonStyle.Text,
                                enabled = gesturesEnabled,
                                onClick = { intake.openPhotos(session) },
                            )
                        }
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
            val canChooseAlbum = albums.isNotEmpty()
            val albumShape = RoundedCornerShape(10.dp)
            Row(
                Modifier
                    .heightIn(min = 48.dp)
                    .clip(albumShape)
                    .clickable(enabled = enabled && canChooseAlbum, role = Role.Button, onClick = { choose = true })
                    .padding(horizontal = 4.dp),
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
                if (canChooseAlbum) {
                    HermesIconGlyph(HermesIcon.ChevronDown, null, size = 18.dp, tint = colors.onSurfaceVariant)
                }
            }
            if (canChooseAlbum) {
                DropdownMenu(expanded = choose, onDismissRequest = { choose = false }) {
                    for (album in listOf(null) + albums) {
                        val isSelected = album == selected
                        DropdownMenuItem(
                            text = { Text(album ?: "最近照片", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon =
                                if (isSelected) {
                                    { AppIcon(name = AppIconName.Check, size = 18.dp, tint = colors.primary) }
                                } else {
                                    null
                                },
                            onClick = {
                                choose = false
                                onSelect(album)
                            },
                        )
                    }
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
    label: String,
    icon: HermesIcon,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .clip(shape)
            .background(scheme.surfaceContainerHigh, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(horizontal = 4.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        HermesIconGlyph(icon, null, size = 22.dp, tint = scheme.primary, enabled = enabled)
        Text(
            text = label,
            color = if (enabled) scheme.onSurface else scheme.onSurface.copy(alpha = 0.38f),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
internal fun rememberDraftPhotoMarks(
    session: SessionState,
    intake: AttachmentIntake,
): List<ComposerAttachment?>? {
    val items = session.draftAttachments
    if (items.none { it.isImage }) return emptyList()
    return key(session, items, intake, intake.photoAccessRevision) {
        val marks by produceState<List<ComposerAttachment?>?>(null) {
            value = withContext(Dispatchers.IO) { items.recentPhotoMarks(intake.store::hasFile) }
        }
        marks
    }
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
    val circle = with(LocalDensity.current) { (12.sp.toDp() * 1.45f + 6.dp).coerceIn(26.dp, 38.dp) }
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
        val semantic = LocalHermesSemanticColors.current
        Box(
            Modifier
                .size(circle)
                .background(if (order >= 0) scheme.primary else semantic.mediaOverlayScrim, CircleShape)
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
