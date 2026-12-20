package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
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
    val pager = rememberPagerState(initialPage = pages.start) { pages.photos.size }
    var editing by remember(pages) { mutableStateOf<ComposerAttachment?>(null) }
    val item = editing
    if (item != null) {
        ScreenshotEditor(session, item, intake, cancel = { editing = null }, saved = close)
        return
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val current = pages.photos[pager.currentPage]
        Box(Modifier.fillMaxSize().background(Color.Black).testTag("attachment-viewer")) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = { pages.photos[it].uri.toString() }) { index ->
                val picture = pages.photos[index]
                ComposerPicture(picture.uri, 1440, p, Modifier.fillMaxSize(), ContentScale.Fit, picture.name)
            }
            if (session.draftAttachments.any { it.id == current.attachmentId && it.processedCopy }) {
                Text(
                    PROCESSED_PHOTO_NOTICE,
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomCenter).safeDrawingPadding().background(Color.Black.copy(alpha = .7f)).padding(8.dp),
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .safeDrawingPadding()
                    .padding(horizontal = 4.dp)
                    .background(Color.Black.copy(alpha = .58f)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = close) {
                    Icon(painterResource(R.drawable.ic_add), "关闭预览", Modifier.size(24.dp).rotate(45f), tint = Color.White)
                }
                Text(
                    (pager.currentPage + 1).toString() + " / " + pages.photos.size,
                    Modifier.weight(1f),
                    color = Color.White,
                    fontSize = 14.sp,
                )
                if (current.attachmentId != null) {
                    val selected = session.draftAttachments.firstOrNull { it.id == current.attachmentId }
                    if (selected != null) {
                        TextButton(onClick = { editing = selected }) { Text("标注", color = Color.White) }
                    }
                } else if (pages.canSelect) {
                    val selected = rememberDraftPhotoSources(session).indexOf(current.uri.toString())
                    PhotoMark(p, selected, current.name, intake.isImporting(session, current.uri), Modifier, cancelImport = true) {
                        intake.toggleRecent(session, current.uri)
                    }
                }
            }
        }
    }
}
