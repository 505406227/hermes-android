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
import androidx.compose.ui.res.stringResource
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
    val chooser by rememberUpdatedState(stringResource(R.string.parity_share_chooser))
    var status by remember(result) { mutableStateOf<Int?>(null) }
    var pending by remember(result) { mutableStateOf<PreparedTranscript?>(null) }
    var writing by remember(result) { mutableStateOf(false) }

    fun busy() = pending != null || writing

    fun permitted() = permission() && result.readable()
    val stale = R.string.parity_share_source_changed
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
                    status = if (permitted()) R.string.parity_share_saved else stale
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    status =
                        if (permitted()) {
                            R.string.parity_share_write_failed
                        } else {
                            R.string.parity_share_write_stopped
                        }
                } finally {
                    writing = false
                }
            }
        }

    fun share() {
        if (busy()) return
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
                context.startActivity(Intent.createChooser(checkNotNull(copy).intent, chooser))
                copy = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                status = if (permitted()) R.string.parity_share_open_failed else stale
            } finally {
                copy?.discard()
                writing = false
            }
        }
    }

    status?.let { resId ->
        val message =
            if (resId == R.string.parity_share_saved) {
                stringResource(resId, stringResource(result.format.labelKey))
            } else {
                stringResource(resId)
            }
        Text(message, color = LocalPalette.current.ink2, fontSize = 13.sp)
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(
            onClick = action@{
                if (busy()) return@action
                if (!permitted()) {
                    status = stale
                } else {
                    val value = result.text ?: result.excerpt.plainText()
                    status =
                        when {
                            value.length > 256 * 1024 -> R.string.parity_share_copy_limit
                            !permitted() -> stale
                            copyPlainTextSilently(context, result.excerpt.subject, value) ->
                                R.string.parity_share_copied
                            else -> R.string.parity_share_copy_failed
                        }
                }
            },
            enabled = !busy(),
        ) {
            Text(
                stringResource(
                    if (result.text == null) R.string.parity_share_copy_text else R.string.parity_action_copy,
                ),
            )
        }
        TextButton(
            onClick = action@{
                if (busy()) return@action
                if (!permitted()) {
                    status = stale
                } else {
                    try {
                        status = null
                        pending = result
                        save.launch(result.name)
                    } catch (_: RuntimeException) {
                        pending = null
                        status = R.string.parity_share_save_failed
                    }
                }
            },
            enabled = !busy(),
        ) { Text(stringResource(R.string.parity_share_save)) }
        HermesButton(stringResource(R.string.parity_action_share), ::share, enabled = !busy())
    }
}
