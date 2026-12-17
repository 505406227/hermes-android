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
        title = { Text("合并旧版数据？") },
        text = {
            Column {
                Text("确认旧版只有这个账号使用过此编号，再合并草稿、附件和会话。")
                Text("服务器 ${account.api.origin.toString().removeSuffix("/")}")
                Text("${account.api.authProvider.orEmpty()} 账号 ${account.api.userId.orEmpty()}")
                Text("用过其他登录方式或不确定时，选「稍后」保留原件，可在设置中处理。")
                if (dashboard.error != null) Text("未能合并，请稍后再试", color = MaterialTheme.colorScheme.error)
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
            ) { Text(if (importing) "合并中" else "确认合并") }
        },
        dismissButton = {
            TextButton(enabled = !importing, onClick = { dashboard.deferClaim(account) }) { Text("稍后") }
        },
    )
}
