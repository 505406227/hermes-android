package app.hermes.android

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred

internal val SessionState.attachmentRecipient: String
    get() {
        val title = displayTitle.ifBlank { "新会话" }
        if (hostedRoomKey != null) return "群聊 · $title"
        val bot = botProfile?.takeIf { it.isNotBlank() } ?: "默认 Bot"
        return if (title == bot) bot else "$bot · $title"
    }

/** The UI owns the authorization to send, while the intake owns the temporary file. */
internal class PhotoDropReview {
    var file by mutableStateOf<ComposerAttachment?>(null)
        private set
    var current = true
        private set
    private var pending: CompletableDeferred<PhotoDropDelivery?>? = null

    suspend fun confirm(item: ComposerAttachment): PhotoDropDelivery? {
        if (!current || pending != null) return null
        val answer = CompletableDeferred<PhotoDropDelivery?>()
        pending = answer
        file = item
        return try {
            answer.await().takeIf { current }
        } finally {
            if (pending === answer) {
                file = null
                pending = null
            }
        }
    }

    fun choose(
        item: ComposerAttachment,
        action: PhotoDropDelivery?,
    ) {
        if (current &&
            item === file &&
            action != PhotoDropDelivery.Unavailable
        ) {
            pending?.complete(action)
        }
    }

    fun dispose() {
        current = false
        pending?.complete(null)
    }
}

@Composable
internal fun DroppedPhotoPreview(
    session: SessionState,
    intake: AttachmentIntake,
    review: PhotoDropReview,
    item: ComposerAttachment,
    delivery: PhotoDropDelivery,
    attachmentNotice: String? = null,
) {
    val p = LocalPalette.current
    val uri = remember(intake, item) { intake.store.previewUri(item) }
    var reading by remember(item) { mutableStateOf(false) }
    if (reading) {
        val pages =
            remember(item) {
                ComposerPhotoPages(listOf(RecentComposerPhoto(uri, item.name)), 0, false)
            }
        ComposerPhotoViewer(p, pages, session, intake) { reading = false }
        return
    }
    val cancel = { review.choose(item, null) }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text("单独发送这张图片？") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("发给 " + session.attachmentRecipient)
                attachmentNotice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                ComposerPicture(
                    uri,
                    960,
                    p,
                    Modifier
                        .fillMaxWidth()
                        .height(
                            172.dp,
                        ).clickable(role = Role.Button, onClickLabel = "放大查看") {
                            reading =
                                true
                        },
                    ContentScale.Fit,
                    item.name,
                )
                Text(
                    item.name + " · " +
                        Formatter.formatShortFileSize(LocalContext.current, item.size),
                )
                if (item.processedCopy) {
                    Text(
                        processedPhotoNoticeFor(item),
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text("输入框里的内容会保留。", style = MaterialTheme.typography.bodySmall)
                if (delivery == PhotoDropDelivery.Unavailable) Text("当前无法发送，请返回检查会话。")
            }
        },
        confirmButton = {
            TextButton(
                onClick = { review.choose(item, delivery) },
                enabled = delivery != PhotoDropDelivery.Unavailable,
            ) {
                Text(if (delivery == PhotoDropDelivery.Queue) "加入待发" else "发送")
            }
        },
        dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
    )
}
