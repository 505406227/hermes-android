package app.hermes.android

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

// Header, camera and file picker precede the first photo. Only the header spans four cells.
internal const val PHOTO_GRID_PREFIX = 3

@Composable
internal fun RecentPhotoGrid(
    p: Palette,
    photos: List<RecentComposerPhoto>,
    session: SessionState,
    intake: AttachmentIntake,
    enabled: Boolean,
    photoDrag: ComposerPhotoDrag?,
    album: String? = null,
    header: @Composable () -> Unit = {},
    empty: @Composable () -> Unit = {},
    onPreview: (Int) -> Unit,
) {
    val list = rememberLazyGridState()
    LaunchedEffect(album) {
        if (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0) list.scrollToItem(0)
    }
    val selectedPhotos = rememberDraftPhotoSources(session)
    val thumbnails = remember { mutableMapOf<Uri, ImageBitmap>() }
    val gesture = remember(list, photos, session, intake) { RecentPhotoGesture(photos, list, session, intake) }
    val feedback = LocalHapticFeedback.current
    val speed = with(LocalDensity.current) { 320.dp.toPx() }
    val range = gesture.range
    val atEdge = range?.atEdge == true
    LaunchedEffect(enabled, range, atEdge, speed) {
        if (enabled && atEdge && range != null) gesture.scrollEdge(range, speed)
    }
    // The gallery and ordered drag selection use the same left-to-right reading order.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            modifier =
                Modifier
                    .fillMaxSize()
                    .testTag("recent-photos")
                    .onGloballyPositioned { gesture.layout = it }
                    .recentPhotoGestures(gesture, enabled, photoDrag, feedback) { thumbnails[it.uri] },
            state = list,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            item("gallery-header", span = { GridItemSpan(maxLineSpan) }) { header() }
            item("camera") {
                SourceTile(p, "拍照", R.drawable.ic_attach_camera, Modifier.aspectRatio(1f)) {
                    if (enabled) intake.openCamera(session)
                }
            }
            item("files") {
                SourceTile(p, "文件", R.drawable.ic_attach_file, Modifier.aspectRatio(1f)) {
                    if (enabled) intake.openFiles(session)
                }
            }
            if (photos.isEmpty()) {
                item("gallery-empty", span = { GridItemSpan(2) }) { Column { empty() } }
            }
            itemsIndexed(photos, key = { _, photo -> photo.uri.toString() }) { index, photo ->
                val selected = selectedPhotos.indexOf(photo.uri.toString())
                val pending = intake.isImporting(session, photo.uri)
                DisposableEffect(gesture, photo.uri) {
                    onDispose {
                        thumbnails.remove(photo.uri)
                        gesture.tiles.remove(photo.uri)
                    }
                }
                val faded = photoDrag?.photo?.uri == photo.uri
                Box(
                    Modifier
                        .aspectRatio(1f)
                        .onGloballyPositioned { gesture.tiles[photo.uri] = it }
                        .clip(RoundedCornerShape(13.dp))
                        .background(p.field)
                        .alpha(if (faded) .4f else 1f),
                ) {
                    ComposerPicture(
                        photo.uri,
                        288,
                        p,
                        Modifier
                            .fillMaxSize()
                            .clickable(
                                enabled = enabled,
                                role = Role.Button,
                                onClickLabel = "预览" + photo.name,
                            ) { onPreview(index) }
                            .semantics {
                                if (enabled && selected < 0 && !pending) {
                                    customActions = listOf(CustomAccessibilityAction("加入草稿") { intake.selectRecent(session, photo.uri) })
                                }
                            },
                        ContentScale.Crop,
                        photo.name,
                    ) { thumbnails[photo.uri] = it }
                    PhotoMark(p, selected, photo.name, pending, Modifier.align(Alignment.TopEnd), cancelImport = true, enabled = enabled) {
                        intake.toggleRecent(session, photo.uri)
                    }
                }
            }
        }
    }
}
