package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private fun readableAuthProviderLabel(raw: String?): String =
    when (raw?.trim()?.lowercase()) {
        "nous" -> "Nous 账号"
        "password", "local", "basic" -> "密码登录账号"
        "oauth" -> "OAuth 账号"
        "token" -> "令牌登录"
        null, "" -> "当前账号"
        else -> raw.trim()
    }

@Composable
internal fun LegacyDataClaimScreen(
    dashboard: DashboardSessions,
    account: DashboardAccount,
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    var importing by remember(account) { mutableStateOf(false) }
    val serverText =
        account.api.origin
            .toString()
            .removeSuffix("/")
    val providerLabel = readableAuthProviderLabel(account.api.authProvider)
    val userId =
        account.api.userId
            ?.trim()
            .orEmpty()
    val shortId =
        if (userId.length > 16) {
            "${userId.take(8)}…${userId.takeLast(4)}"
        } else {
            userId
        }
    val cardShape = RoundedCornerShape(24.dp)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = scheme.surface,
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .displayCutoutPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier =
                    Modifier
                        .widthIn(max = 460.dp)
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(scheme.surfaceContainerLow, cardShape)
                        .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "合并旧版数据？",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                Text(
                    text = "将旧版保存在本机的草稿、附件和会话合并到当前账号。仅确认旧版只由这个账号使用过时再合并。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(scheme.surfaceContainer, RoundedCornerShape(14.dp))
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "服务器 · $serverText",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                    )
                    Text(
                        text =
                            if (shortId.isNotEmpty()) {
                                "登录方式 · $providerLabel（$shortId）"
                            } else {
                                "登录方式 · $providerLabel"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "如果用过其他登录方式或不确定，请选「稍后」保留原件，之后可在设置中处理。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                if (dashboard.error != null) {
                    SettingsNoticeCard(
                        text = "未能合并，请稍后再试。",
                        tone = HermesBadgeTone.Danger,
                    )
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        enabled = !importing,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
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
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            if (importing && !reducedMotion) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = scheme.onPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                text = if (importing) "合并中…" else "确认合并",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    HermesButton(
                        text = "稍后",
                        onClick = { dashboard.deferClaim(account) },
                        enabled = !importing,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
