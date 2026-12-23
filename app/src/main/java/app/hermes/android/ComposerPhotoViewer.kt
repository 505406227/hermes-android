package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class ComposerPhotoPages(
    val photos: List<RecentComposerPhoto>,
    val start: Int,
    val canSelect: Boolean,
)

@Composable
internal fun ComposerPhotoViewer(
    p: Palette,
    pages: ComposerPhotoPages,
    session: SessionState,
    intake: AttachmentIntake,
    close: () -> Unit,
) {
    val photos =
        if (pages.canSelect || pages.photos.none { it.attachmentId != null }) {
            pages.photos
        } else {
            val selected = session.draftAttachments.map { it.id }.toSet()
            pages.photos.filter { it.attachmentId in selected }
        }
    if (photos.isEmpty()) {
        LaunchedEffect(pages) { close() }
        return
    }
    val pager = rememberPagerState(initialPage = pages.start.coerceIn(0, photos.lastIndex)) { photos.size }
    var editing by remember(pages) { mutableStateOf<ComposerAttachment?>(null) }
    val item = editing
    if (item != null) {
        ScreenshotEditor(session, item, intake, cancel = { editing = null }, saved = close)
        return
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        DialogSystemBars(Color.Black)
        val page = pager.currentPage.coerceIn(0, photos.lastIndex)
        val current = photos[page]
        Column(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .safeDrawingPadding()
                .testTag("attachment-viewer"),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp)
                    .background(Color.Black.copy(alpha = .58f)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = close) {
                    Icon(painterResource(R.drawable.ic_add), "关闭预览", Modifier.size(24.dp).rotate(45f), tint = Color.White)
                }
                Text(
                    (page + 1).toString() + " / " + photos.size,
                    Modifier.weight(1f),
                    color = Color.White,
                    fontSize = 14.sp,
                )
                if (current.attachmentId != null) {
                    val selected = session.draftAttachments.firstOrNull { it.id == current.attachmentId }
                    if (selected != null && intake.dropOwner(session) != null) {
                        TextButton(onClick = { editing = selected }) { Text("标注", color = Color.White) }
                        TextButton(onClick = {
                            if (intake.dropOwner(session) != null) session.removeDraftAttachment(selected.id)
                        }) { Text("移除", color = Color.White) }
                    }
                } else if (pages.canSelect) {
                    val selected = rememberDraftPhotoSources(session).indexOf(current.uri.toString())
                    PhotoMark(p, selected, current.name, intake.isImporting(session, current.uri), Modifier, cancelImport = true) {
                        intake.toggleRecent(session, current.uri)
                    }
                }
            }
            HorizontalPager(
                pager,
                Modifier.fillMaxWidth().weight(1f),
                key = { photos[it].attachmentId ?: photos[it].uri.toString() },
            ) { index ->
                val picture = photos[index]
                val changed = session.draftAttachments.any { it.id == picture.attachmentId && it.processedCopy }
                Column(Modifier.fillMaxSize()) {
                    LocalPhotoReader(picture.uri, picture.name, Modifier.fillMaxWidth().weight(1f))
                    if (changed) Text(PROCESSED_PHOTO_NOTICE, color = Color.White, modifier = Modifier.padding(8.dp))
                }
            }
        }
    }
}
