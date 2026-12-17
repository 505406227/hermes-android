package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import kotlinx.coroutines.CancellationException

@Composable
internal fun PhoneAccountMenu(
    selected: AccountProvider?,
    start: (AccountProvider) -> Unit,
) {
    var show by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("模型服务", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        Box {
            TextButton(onClick = { show = true }, modifier = Modifier.testTag("account-menu")) {
                AppIcon(AppIconName.Shield, size = 18.dp)
                Text(if (selected == null) "用账号登录" else "登录账号", Modifier.padding(horizontal = 6.dp))
                AppIcon(AppIconName.ChevronDown, size = 16.dp)
            }
            DropdownMenu(expanded = show, onDismissRequest = { show = false }, shape = MaterialTheme.shapes.large) {
                AccountProvider.entries.forEach { provider ->
                    DropdownMenuItem(
                        text = { Text(if (provider == selected) "${provider.label} · 重新登录" else provider.label) },
                        modifier = Modifier.testTag("account-${provider.slug}"),
                        onClick = {
                            show = false
                            start(provider)
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun PhoneAccountLogin(
    provider: AccountProvider,
    signIn: suspend (AccountProvider, (AccountChallenge) -> Unit) -> String,
    approved: suspend (String) -> Unit,
    failed: (String) -> Unit,
    cancel: () -> Unit,
) {
    val context = LocalContext.current
    var challenge by remember(provider) { mutableStateOf<AccountChallenge?>(null) }
    var browserMissing by remember(provider) { mutableStateOf(false) }
    var copied by remember(provider) { mutableIntStateOf(0) }
    BackHandler(onBack = cancel)
    LaunchedEffect(provider) {
        try {
            approved(signIn(provider) { challenge = it })
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayIssue) {
            failed(e.reason)
        } catch (_: Exception) {
            failed("login")
        }
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(provider.label, style = MaterialTheme.typography.titleLarge)
        val pending = challenge
        if (pending == null) {
            CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
        } else {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("account-challenge"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(pending.code, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    HermesIconButton(AppIconName.Copy, "复制授权码", {
                        val clip = ClipData.newPlainText("授权码", pending.code)
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                        runCatching { context.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip) }
                            .onSuccess { copied++ }
                    }, feedback = copied)
                }
            }
            Button(
                onClick = {
                    browserMissing = runCatching {
                        val url = checkNotNull(provider.verifyLink(pending.link))
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
                    }.isFailure
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("account-open"),
            ) { Text("打开授权页") }
            if (browserMissing) Text("请先设置手机浏览器。", color = MaterialTheme.colorScheme.error)
        }
        TextButton(onClick = cancel, modifier = Modifier.testTag("account-cancel")) { Text("取消") }
    }
}
