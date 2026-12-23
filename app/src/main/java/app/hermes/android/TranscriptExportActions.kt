package app.hermes.android

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TranscriptExportActions(
    result: PreparedTranscript,
    allowed: () -> Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val permission by rememberUpdatedState(allowed)
    var status by remember(result) { mutableStateOf<String?>(null) }
    var pending by remember(result) { mutableStateOf<PreparedTranscript?>(null) }
    var writing by remember(result) { mutableStateOf(false) }
    val busy = pending != null || writing

    fun permitted() = permission() && result.readable()
    val stale = "来源已变化，请重新预览"
    val save =
        rememberLauncherForActivityResult(remember(result.mime) { ActivityResultContracts.CreateDocument(result.mime) }) { uri ->
            val requested = pending
            pending = null
            if (uri == null || requested !== result) return@rememberLauncherForActivityResult
            if (!permitted()) {
                status = stale
                return@rememberLauncherForActivityResult
            }
            writing = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        check(permitted())
                        val stream = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("无法打开文件")
                        stream.use {
                            check(permitted())
                            result.write(it) { permission() }
                        }
                    }
                    status = if (permitted()) "${result.format.label} 已保存" else stale
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status = if (permitted()) "保存中断。请检查文件是否完整，再选择保存位置。" else "已停止保存。请检查文件是否完整。"
                } finally {
                    writing = false
                }
            }
        }

    fun share() {
        if (busy) return
        if (!permitted()) {
            status = stale
            return
        }
        writing = true
        status = null
        scope.launch {
            var copy: StagedShare? = null
            try {
                withContext(Dispatchers.IO) {
                    check(permitted())
                    copy = result.stage(context)
                }
                check(permitted())
                context.startActivity(Intent.createChooser(checkNotNull(copy).intent, "分享对话"))
                copy = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = if (permitted()) "未能打开系统分享" else stale
            } finally {
                copy?.discard()
                writing = false
            }
        }
    }

    status?.let { Text(it, color = LocalPalette.current.ink2, fontSize = 13.sp) }
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(
            onClick = {
                if (!permitted()) {
                    status = stale
                } else {
                    val value = result.text ?: result.excerpt.plainText()
                    status =
                        when {
                            value.length > 256 * 1024 -> "内容较长，请保存文件"
                            copyPlainTextSilently(context, result.excerpt.subject, value) -> "已复制"
                            else -> "未能复制"
                        }
                }
            },
            enabled = !busy,
        ) { Text(if (result.text == null) "复制文字" else "复制") }
        TextButton(
            onClick = {
                if (!permitted()) {
                    status = stale
                } else {
                    try {
                        pending = result
                        save.launch(result.name)
                    } catch (_: RuntimeException) {
                        pending = null
                        status = "未能打开文件保存位置"
                    }
                }
            },
            enabled = !busy,
        ) { Text("保存文件") }
        HermesButton("分享", ::share, enabled = !busy)
    }
}
