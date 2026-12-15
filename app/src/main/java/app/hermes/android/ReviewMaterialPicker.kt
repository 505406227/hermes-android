package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ReviewMaterialPicker(
    attachments: List<ComposerAttachment>,
    busy: Boolean,
    onBusy: (Boolean) -> Unit,
    onFiles: (List<ComposerAttachment>) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val blobs = remember(context) { ComposerAttachmentStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val publish by rememberUpdatedState(onFiles)
    val current by rememberUpdatedState(attachments)
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { found ->
            val uris = found.distinct().filter { uri -> current.none { it.sourceUri == uri.toString() } }
            if (uris.isNotEmpty()) {
                onBusy(true)
                scope.launch {
                    val staged = mutableListOf<ComposerAttachment>()
                    try {
                        withContext(Dispatchers.IO) { uris.forEach { staged += blobs.importUri(it, photoOnly = false) } }
                        val next = current + staged
                        require(next.count { it.isImage } <= MAX_COMPOSER_IMAGES) { "每次评审最多附 $MAX_COMPOSER_IMAGES 张图片" }
                        publish(next)
                        staged.clear()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: AttachmentTooLarge) {
                        onError("文件超过手机单附件大小限制")
                    } catch (failure: Exception) {
                        onError(if (failure is IllegalArgumentException) "请核对附件与图片数量" else "附件未能读入，请重选")
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { staged.forEach(blobs::discard) }
                        onBusy(false)
                    }
                }
            }
        }
    TextButton(enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text(if (busy) "正在读取附件…" else "选择评审附件") }
    for (file in attachments) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(file.name, Modifier.weight(1f))
            TextButton(enabled = !busy, onClick = { onFiles(attachments - file) }) { Text("移除") }
        }
    }
}
