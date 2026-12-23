package app.hermes.android

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local-only representation of an attachment inside a sent user bubble.
 * Never loads network URLs: [localUri] is accepted only for device-local `content://` or `file://` URIs.
 */
@Immutable
internal data class UserBubbleAttachment(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val localUri: Uri? = null,
    val source: LibrarySentPhoto? = null,
)

internal fun isLocalOnlyAttachmentUriString(rawUri: String?): Boolean {
    val value = rawUri?.trim() ?: return false
    val colon = value.indexOf(':')
    if (colon <= 0) return false
    val scheme = value.substring(0, colon).lowercase()
    return scheme == "content" || scheme == "file"
}

internal fun isLocalOnlyAttachmentUri(uri: Uri?): Boolean {
    val scheme = uri?.scheme?.lowercase() ?: return false
    return scheme == "content" || scheme == "file"
}

internal fun isLikelyImageFilename(name: String): Boolean {
    val ext = name.substringAfterLast('.', "").lowercase()
    return ext in IMAGE_FILENAME_EXTENSIONS
}

internal data class ResolvedBubbleAttachment<T>(
    val id: String,
    val name: String,
    val isImage: Boolean,
    val preview: T? = null,
)

internal fun <T : Any> resolveUserBubbleAttachmentsForMessage(
    names: List<String>,
    ids: List<String>,
    previewsById: Map<String, T>,
    isLocalPreview: (T) -> Boolean,
): List<ResolvedBubbleAttachment<T>> {
    if (names.isEmpty()) return emptyList()
    val seenIds = HashSet<String>(names.size)
    return List(names.size) { index ->
        val cleanName = names[index].trim().ifBlank { "附件 ${index + 1}" }
        val boundId = ids.getOrNull(index)?.trim()?.takeIf { it.isNotEmpty() }
        val safePreview = boundId?.let(previewsById::get)?.takeIf(isLocalPreview)
        val isImage = safePreview != null || isLikelyImageFilename(cleanName)
        val itemId =
            when {
                boundId != null && seenIds.add(boundId) -> boundId
                boundId != null -> "$index:$boundId"
                else -> "$index:$cleanName"
            }
        ResolvedBubbleAttachment(
            id = itemId,
            name = cleanName,
            isImage = isImage,
            preview = safePreview,
        )
    }
}

internal fun userBubbleAttachmentsForMessage(
    names: List<String>,
    ids: List<String>,
    urisById: Map<String, Uri> = emptyMap(),
): List<UserBubbleAttachment> =
    resolveUserBubbleAttachmentsForMessage(
        names = names,
        ids = ids,
        previewsById = urisById,
        isLocalPreview = ::isLocalOnlyAttachmentUri,
    ).map {
        UserBubbleAttachment(
            id = it.id,
            name = it.name,
            isImage = it.isImage,
            localUri = it.preview,
        )
    }

internal fun userBubbleAttachmentsFromNames(
    names: List<String>,
    localUrisByName: Map<String, Uri> = emptyMap(),
): List<UserBubbleAttachment> =
    names.mapIndexed { index, rawName ->
        val cleanName = rawName.trim().ifBlank { "附件 ${index + 1}" }
        val candidateUri = localUrisByName[rawName] ?: localUrisByName[cleanName]
        val safeLocalUri = candidateUri?.takeIf(::isLocalOnlyAttachmentUri)
        val isImage = safeLocalUri != null || isLikelyImageFilename(cleanName)
        UserBubbleAttachment(
            id = "$index:$cleanName",
            name = cleanName,
            isImage = isImage,
            localUri = safeLocalUri,
        )
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UserMessagePhotoGrid(
    p: Palette,
    attachments: List<UserBubbleAttachment>,
    modifier: Modifier = Modifier,
    onKeep: ((UserBubbleAttachment) -> Unit)? = null,
    onShare: (() -> Unit)? = null,
) {
    if (attachments.isEmpty()) return
    val images = remember(attachments) { attachments.filter { it.isImage }.take(MAX_COMPOSER_IMAGES) }
    val documents = remember(attachments) { attachments.filterNot { it.isImage } }
    var viewerIndex by remember(attachments) { mutableStateOf<Int?>(null) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (images.isNotEmpty()) {
            val hasAnyLocalThumb = images.any { isLocalOnlyAttachmentUri(it.localUri) }
            if (!hasAnyLocalThumb) {
                // Cross-device or pruned local cache: clean placeholder chips, zero network requests.
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    images.forEach { photo ->
                        MissingPhotoFallbackChip(name = photo.name)
                    }
                }
            } else {
                LocalPhotoThumbnailGrid(
                    p = p,
                    images = images,
                    onOpenPhoto = { index -> viewerIndex = index },
                    onKeep = onKeep,
                    onShare = onShare,
                )
            }
        }
        if (documents.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                documents.forEach { doc ->
                    SentDocumentChip(name = doc.name)
                }
            }
        }
    }

    val openIndex = viewerIndex
    if (openIndex != null && images.isNotEmpty()) {
        SentPhotoFullscreenViewer(
            images = images,
            initialIndex = openIndex.coerceIn(0, images.lastIndex),
            onKeep = onKeep,
            onShare =
                onShare?.let { share ->
                    {
                        viewerIndex = null
                        share()
                    }
                },
            onDismiss = { viewerIndex = null },
        )
    }
}

@Composable
private fun LocalPhotoThumbnailGrid(
    p: Palette,
    images: List<UserBubbleAttachment>,
    onOpenPhoto: (Int) -> Unit,
    onKeep: ((UserBubbleAttachment) -> Unit)?,
    onShare: (() -> Unit)? = null,
) {
    val total = images.size
    if (total == 1) {
        SinglePhotoTile(p, images.first(), onKeep, onShare) { onOpenPhoto(0) }
        return
    }
    val columns = if (total == 2 || total == 4) 2 else 3
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        images.take(9).chunked(columns).forEachIndexed { row, items ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                items.forEachIndexed { column, photo ->
                    val index = row * columns + column
                    val overflow = if (index == 8 && total > 9) total - 8 else 0
                    SquarePhotoTile(
                        p = p,
                        photo = photo,
                        index = index,
                        total = total,
                        cornerRadius = if (total == 2) 12.dp else 10.dp,
                        overflowCount = overflow,
                        modifier = Modifier.weight(1f),
                        onKeep = if (overflow == 0) onKeep else null,
                        onShare = onShare,
                        onClick = { onOpenPhoto(index) },
                    )
                }
                repeat(columns - items.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun PhotoTarget(
    photo: UserBubbleAttachment,
    enabled: Boolean,
    onClick: () -> Unit,
    onKeep: ((UserBubbleAttachment) -> Unit)?,
    onShare: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    var menu by remember(photo) { mutableStateOf(false) }
    val keep: (() -> Unit)? = if (onKeep != null && enabled) ({ onKeep(photo) }) else null
    val hasActions = enabled && (onShare != null || keep != null)
    Box(
        modifier.combinedClickable(
            enabled = enabled,
            onClickLabel = "查看大图",
            onClick = onClick,
            onLongClickLabel =
                if (hasActions) {
                    if (onShare == null) {
                        "保留到成果"
                    } else {
                        "图片操作"
                    }
                } else {
                    null
                },
            onLongClick = if (hasActions) ({ menu = true }) else null,
        ),
        contentAlignment = Alignment.Center,
    ) {
        content()
        if (hasActions) TranscriptItemMenu(menu, keep, onShare) { menu = false }
    }
}

@Composable
private fun SinglePhotoTile(
    p: Palette,
    photo: UserBubbleAttachment,
    onKeep: ((UserBubbleAttachment) -> Unit)?,
    onShare: (() -> Unit)?,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val uri = photo.localUri?.takeIf(::isLocalOnlyAttachmentUri)
    var ratio by remember(uri) { mutableFloatStateOf(1f) }
    val description = "已发送图片 1/1，${photo.name}，点按查看大图"
    PhotoTarget(
        photo,
        uri != null,
        onClick,
        onKeep,
        onShare,
        modifier =
            Modifier
                .widthIn(max = 228.dp)
                .heightIn(max = 228.dp)
                .aspectRatio(ratio.coerceIn(0.75f, 1.33f))
                .clip(shape)
                .background(scheme.onPrimaryContainer.copy(alpha = 0.10f), shape)
                .semantics {
                    role = Role.Image
                    contentDescription = description
                },
    ) {
        if (uri != null) {
            LocalOnlyThumbnailImage(
                uri = uri,
                limitPx = 640,
                p = p,
                scale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onAspectRatio = { loadedRatio -> ratio = loadedRatio.coerceIn(0.75f, 1.33f) },
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_attach_photo),
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = scheme.onPrimaryContainer.copy(alpha = 0.72f),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SquarePhotoTile(
    p: Palette,
    photo: UserBubbleAttachment,
    index: Int,
    total: Int,
    cornerRadius: Dp,
    overflowCount: Int,
    modifier: Modifier,
    onKeep: ((UserBubbleAttachment) -> Unit)?,
    onShare: (() -> Unit)?,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(cornerRadius)
    val uri = photo.localUri?.takeIf(::isLocalOnlyAttachmentUri)
    val description =
        if (overflowCount > 0) {
            "已发送图片 ${index + 1}/$total，还有 $overflowCount 张，点按查看大图"
        } else {
            "已发送图片 ${index + 1}/$total，${photo.name}，点按查看大图"
        }
    PhotoTarget(
        photo,
        uri != null || overflowCount > 0,
        onClick,
        onKeep,
        onShare,
        modifier =
            modifier
                .aspectRatio(1f)
                .clip(shape)
                .background(scheme.onPrimaryContainer.copy(alpha = 0.10f), shape)
                .semantics {
                    role = Role.Image
                    contentDescription = description
                },
    ) {
        if (uri != null) {
            LocalOnlyThumbnailImage(
                uri = uri,
                limitPx = 400,
                p = p,
                scale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_attach_photo),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = scheme.onPrimaryContainer.copy(alpha = 0.72f),
            )
        }
        if (overflowCount > 0) {
            Box(
                modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.54f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "+$overflowCount",
                    color = Color.White,
                    style = MaterialTheme.typography.titleMediumEmphasized.tabular(),
                )
            }
        }
    }
}

@Composable
internal fun rememberLocalPhotoPreview(
    uri: Uri,
    limitPx: Int,
): ImageBitmap? {
    if (!isLocalOnlyAttachmentUri(uri)) return null
    val context = LocalContext.current
    // A recycled tile must not show pixels from the previous URI while its new bitmap is loading.
    return key(uri, limitPx, context) {
        produceState<ImageBitmap?>(null) {
            value = withContext(Dispatchers.IO) { loadComposerPreview(context, uri, limitPx)?.asImageBitmap() }
        }.value
    }
}

@Composable
private fun LocalOnlyThumbnailImage(
    uri: Uri,
    limitPx: Int,
    p: Palette,
    scale: ContentScale,
    modifier: Modifier,
    onAspectRatio: ((Float) -> Unit)? = null,
) {
    val loaded = rememberLocalPhotoPreview(uri, limitPx)
    if (loaded != null) {
        if (onAspectRatio != null && loaded.height > 0) {
            onAspectRatio(loaded.width.toFloat() / loaded.height.toFloat())
        }
        Image(
            bitmap = loaded,
            contentDescription = null,
            modifier = modifier,
            contentScale = scale,
        )
    } else {
        Box(modifier, contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(R.drawable.ic_attach_photo),
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = p.ink2.copy(alpha = 0.65f),
            )
        }
    }
}

@Composable
private fun MissingPhotoFallbackChip(name: String) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(scheme.onPrimaryContainer.copy(alpha = 0.10f), shape)
                .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_attach_photo),
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = scheme.onPrimaryContainer.copy(alpha = 0.78f),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = name,
                color = scheme.onPrimaryContainer,
                style = typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "已发图片 · 本机无缩略图",
                color = scheme.onPrimaryContainer.copy(alpha = 0.74f),
                style = typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SentDocumentChip(name: String) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.onPrimaryContainer.copy(alpha = 0.12f), shape)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_attach_file),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = scheme.onPrimaryContainer.copy(alpha = 0.80f),
        )
        Text(
            text = name,
            color = scheme.onPrimaryContainer,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SentPhotoFullscreenViewer(
    images: List<UserBubbleAttachment>,
    initialIndex: Int,
    onDismiss: () -> Unit,
    onKeep: ((UserBubbleAttachment) -> Unit)?,
    onShare: (() -> Unit)?,
) {
    val pager = rememberPagerState(initialPage = initialIndex) { images.size }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        DialogSystemBars(Color.Black)
        val current = images[pager.currentPage]
        var menu by remember(images, pager.currentPage) { mutableStateOf(false) }
        val keep = onKeep?.takeIf { isLocalOnlyAttachmentUri(current.localUri) }?.let { save -> { save(current) } }
        val actions = keep != null || onShare != null
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(
                state = pager,
                modifier =
                    Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
                        .padding(top = 56.dp)
                        .testTag("sent-photo-pager"),
                key = { it },
            ) { index ->
                val item = images[index]
                val uri = item.localUri?.takeIf(::isLocalOnlyAttachmentUri)
                if (uri != null) {
                    LocalPhotoReader(
                        uri,
                        item.name,
                        Modifier.fillMaxSize(),
                        onLongPress = if (actions && pager.currentPage == index) ({ menu = true }) else null,
                    )
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("本机无缩略图", color = Color.White.copy(alpha = .8f))
                    }
                }
            }

            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .safeDrawingPadding()
                        .background(Color.Black.copy(alpha = 0.58f))
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesIconTouchButton(HermesIcon.Close, "关闭大图预览", onDismiss, tint = Color.White)
                Text(
                    text = "${pager.currentPage + 1} / ${images.size}",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge.tabular(),
                )
                Text(
                    text = current.name,
                    modifier = Modifier.weight(1f),
                    color = Color.White.copy(alpha = 0.86f),
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (actions) {
                    Box {
                        HermesIconTouchButton(HermesIcon.More, "图片操作", onClick = { menu = true }, tint = Color.White)
                        TranscriptItemMenu(menu, keep, onShare) { menu = false }
                    }
                }
            }
        }
    }
}

private val IMAGE_FILENAME_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
