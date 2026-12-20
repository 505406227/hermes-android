package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun ConversationRecheckAction(
    requests: List<HeldConversation>,
    check: suspend (List<HeldConversation>) -> List<HeldConversation>,
    visible: (HeldConversation) -> Boolean,
    open: (SessionState) -> Unit,
    currentOnly: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var available by remember { mutableStateOf<List<HeldConversation>?>(null) }
    var incomplete by remember { mutableStateOf(false) }
    if (currentOnly) {
        Text(
            if (requests.isEmpty()) {
                "暂时无法核实访问权限，请先刷新消息列表"
            } else {
                "暂时无法打开此会话。本机草稿与发送记录会保留，核对权限不会重发消息。"
            },
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (requests.isNotEmpty() || busy) {
        TextButton(
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true
                scope.launch {
                    try {
                        val found = check(requests)
                        incomplete = found.size < requests.size
                        available = found
                    } finally {
                        busy = false
                    }
                }
            },
        ) {
            Text(if (busy) "正在核对会话权限…" else "重新核对会话权限")
        }
    }
    val checked = available ?: return
    val readable = checked.filter(visible)
    AlertDialog(
        onDismissRequest = { available = null },
        title = { Text(if (readable.isEmpty()) "暂时无法核实" else "可重新打开的会话") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.Start,
            ) {
                if (incomplete || readable.size < checked.size) {
                    Text("未能核实的会话仍会隐藏。请检查网络和访问权限后再试。")
                }
                Text("本次只核对了权限和历史，没有重发消息。")
                for (item in readable) {
                    TextButton(onClick = {
                        if (visible(item)) {
                            available = null
                            open(item.target)
                        }
                    }) {
                        Text("${item.profile} · ${item.target.displayTitle}", maxLines = 2)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { available = null }) { Text("关闭") } },
    )
}
