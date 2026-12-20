package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun rememberSideValue(
    owner: SessionActionOwner,
    key: String,
): String? {
    var current by remember(owner, key) { mutableStateOf(owner.prefs.getString(key, null)) }
    DisposableEffect(owner, key) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { prefs, change ->
                if (change == null || change == key) current = prefs.getString(key, null)
            }
        owner.prefs.registerOnSharedPreferenceChangeListener(listener)
        current = owner.prefs.getString(key, null)
        onDispose { owner.prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return current
}

@Composable
internal fun SideTaskHistoryPanel(actions: NativeComposerActions) {
    val owner = actions.owner
    val raw = rememberSideValue(owner, owner.sideHistoryKey)
    if (raw == null || !owner.allowed()) return
    val rows = remember(owner, raw) { SideTaskReceipt.decode(raw, actions.uploadOwner, owner.id) }
    if (rows?.isEmpty() == true) return
    var open by remember(owner) { mutableStateOf(false) }
    var remove by remember(owner) { mutableStateOf<String?>(null) }
    TextButton(onClick = { open = true }) {
        Text(if (rows == null) "本机任务记录无法读取" else "后台与提问记录 · ${rows.size}")
    }
    if (!open) return
    if (remove != null) {
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("清除本机任务记录？") },
            text = { Text("清除后无法再按编号核对。这不会取消任务，也不会重新发送。") },
            confirmButton = {
                TextButton(onClick = {
                    if (owner.allowed() &&
                        owner.prefs.getString(owner.sideHistoryKey, null) == raw
                    ) {
                        val left = rows?.filterNot { it.token == remove }
                        val edit = owner.prefs.edit()
                        if (left.isNullOrEmpty()) {
                            edit.remove(owner.sideHistoryKey)
                        } else {
                            edit.putString(owner.sideHistoryKey, SideTaskReceipt.encode(left))
                        }
                        edit.apply()
                    }
                    remove = null
                }) { Text("清除记录") }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("返回") } },
        )
        return
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("后台与临时提问") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("只核对原会话的同一任务。服务端回放过期后可能无法再取回结果。")
                if (rows == null) {
                    Text("本机记录损坏或归属无法确认。原稿保留，请先核对服务端情况。")
                    TextButton(onClick = { remove = "" }) { Text("清除损坏记录") }
                } else {
                    for (entry in rows.asReversed()) {
                        key(entry.token) {
                            SideTaskHistoryItem(actions, entry) { remove = entry.token }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("关闭") } },
    )
}

@Composable
private fun SideTaskHistoryItem(
    actions: NativeComposerActions,
    entry: SideTaskReceipt,
    remove: () -> Unit,
) {
    val owner = actions.owner
    val scope = rememberCoroutineScope()
    var pending by remember(owner) { mutableStateOf(false) }
    var note by remember(owner) { mutableStateOf<String?>(null) }
    var text by remember(owner) { mutableStateOf<String?>(null) }
    Text(
        "${entry.destination.label} · ${entry.taskId}",
        style = MaterialTheme.typography.titleSmall,
    )
    if (entry.count > 0) Text("附 ${entry.count} 项，受理回执不能证明附件已被读取。")
    Text(note ?: if (entry.completedAt == null) "已受理，结果待核对" else "已收到结束事件，可查回结果")
    text?.let { SelectionContainer { Text(it) } }
    Row {
        TextButton(enabled = !pending, onClick = {
            if (!owner.allowed() || pending) return@TextButton
            pending = true
            text = null
            scope.launch {
                try {
                    val result =
                        owner.attached { connection, attached ->
                            entry.refresh(connection, attached, actions.uploadOwner, owner::verify)
                        }
                    if (!owner.allowed() ||
                        actions.sideRecords()?.none { it.token == entry.token } != false
                    ) {
                        return@launch
                    }
                    if (result == null) {
                        note = "已受理，结果无法确认"
                    } else {
                        actions.recordSideResult(entry.token, entry.taskId, result)
                        text = result.text?.takeIf(String::isNotBlank)
                        note =
                            when {
                                result.error != null -> "已收到结束事件，结果不可用"
                                text == null -> "已结束，服务未返回可显示的内容"
                                else -> "已收到结果"
                            }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    note =
                        if (error is ApiException &&
                            error.httpCode in listOf(401, 403)
                        ) {
                            owner.errorMessage(error, false)
                        } else {
                            "已受理，结果无法确认"
                        }
                } finally {
                    pending = false
                }
            }
        }) { Text(if (pending) "核对中…" else "核对结果") }
        TextButton(enabled = !pending, onClick = remove) { Text("清除本机记录") }
    }
}
