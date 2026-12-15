package app.hermes.android

import androidx.compose.foundation.layout.Column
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
import kotlinx.coroutines.launch

@Composable
internal fun LegacyDataClaimScreen(
    dashboard: DashboardSessions,
    account: DashboardAccount,
) {
    val scope = rememberCoroutineScope()
    var importing by remember(account) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!importing) dashboard.deferClaim(account) },
        title = { Text("认领旧版本机数据") },
        text = {
            Column {
                Text("旧版按服务器和账号编号保存资料，没有区分登录方式。请确认旧版只有以下账号使用过这个编号，再合并草稿、附件和会话。")
                Text("服务器 ${account.api.origin.toString().removeSuffix("/")}")
                Text("${account.api.authProvider.orEmpty()} 账号 ${account.api.userId.orEmpty()}")
                Text("如果用过其他登录方式或无法确定，请选稍后。原件将继续隔离，可从设置返回。")
                dashboard.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !importing,
                onClick = {
                    importing = true
                    scope.launch {
                        try {
                            dashboard.claim(account)
                        } finally {
                            importing = false
                        }
                    }
                },
            ) { Text(if (importing) "正在核对旧资料…" else "确认归属并合并") }
        },
        dismissButton = {
            TextButton(enabled = !importing, onClick = { dashboard.deferClaim(account) }) { Text("稍后") }
        },
    )
}
