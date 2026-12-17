package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.time.ZoneId

internal fun SessionState.appendGroupLocation(snapshot: String): Boolean {
    val draft = input
    val text = if (draft.isEmpty() || draft.endsWith('\n')) draft + snapshot else draft + "\n" + snapshot
    return saveComposer(queue, text)
}

@Composable
internal fun GroupLocationDialog(
    roomName: String,
    onDismiss: () -> Unit,
    onAdd: (String) -> Boolean,
) {
    val context = LocalContext.current
    var precision by remember { mutableStateOf(PhoneLocationPrecision.APPROXIMATE) }
    var sample by remember { mutableStateOf<String?>(null) }
    var sampleNeedsFine by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    val access =
        rememberPhoneLocationAccess { allowed ->
            if (allowed) {
                attempt++
            } else {
                busy = false
                feedback = "未获得位置权限，可以取消或重新选择精度。"
            }
        }
    LaunchedEffect(attempt) {
        if (attempt == 0) return@LaunchedEffect
        sampleNeedsFine = precision == PhoneLocationPrecision.PRECISE && access.precise
        val actualPrecision = if (sampleNeedsFine) PhoneLocationPrecision.PRECISE else PhoneLocationPrecision.APPROXIMATE
        val value = readPhoneLocation(context, actualPrecision, ZoneId.systemDefault(), preview = true)
        sample = value?.label
        if (value == null) feedback = "暂未取得可分享的位置，请检查系统定位后重试。"
        busy = false
    }
    val snapshot = sample
    val permitted = if (sampleNeedsFine) access.precise else access.approximate || access.precise
    LaunchedEffect(permitted, snapshot) {
        if (snapshot != null && !permitted) {
            sample = null
            feedback = "位置权限已变更，请重新预览。"
        }
    }
    if (snapshot != null && permitted) {
        GroupLocationPreview(roomName, snapshot, feedback, onDismiss) {
            if (sample == snapshot) {
                if (onAdd(snapshot)) {
                    sample = null
                    onDismiss()
                } else {
                    feedback = "无法保存群聊草稿，请重试。"
                }
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分享位置") },
        text = {
            Column(Modifier.selectableGroup()) {
                Text("选择发到「$roomName」的位置精度。")
                for (mode in PhoneLocationPrecision.entries) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(precision == mode, enabled = !busy, role = Role.RadioButton, onClick = {
                                precision = mode
                                feedback = ""
                            }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = precision == mode, onClick = null, enabled = !busy)
                        Text(if (mode == PhoneLocationPrecision.PRECISE) "精确位置（经纬度）" else "近似位置（城市或区县）")
                    }
                }
                if (feedback.isNotEmpty()) Text(feedback, color = LocalPalette.current.ink2)
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!busy) {
                        busy = true
                        feedback = ""
                        if (!access.requestIfNeeded(precision)) attempt++
                    }
                },
                enabled = !busy,
            ) { Text(if (busy) "正在获取…" else "预览位置") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun GroupLocationPreview(
    roomName: String,
    snapshot: String,
    feedback: String,
    onDismiss: () -> Unit,
    onAdd: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分享给$roomName") },
        text = {
            Column {
                Text(snapshot)
                if (feedback.isNotEmpty()) Text(feedback, color = LocalPalette.current.ink2)
            }
        },
        confirmButton = { TextButton(onClick = onAdd) { Text("加入群聊草稿") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
