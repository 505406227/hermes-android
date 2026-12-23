package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun PhoneAccountMenu(
    selected: AccountProvider?,
    start: (AccountProvider) -> Unit,
) {
    var show by remember { mutableStateOf(false) }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text("模型服务", style = MaterialTheme.typography.titleMedium)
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
    browser: LoginBrowser? = (LocalActivity.current as? MainActivity)?.loginTabs,
) {
    val context = LocalContext.current
    var challenge by remember(provider) { mutableStateOf<AccountChallenge?>(null) }
    var browserError by remember(provider) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var opening by remember(provider) { mutableStateOf<Job?>(null) }
    var window by remember(provider) { mutableStateOf<LoginWindow?>(null) }
    var stopped by remember(provider) { mutableStateOf(false) }
    var polling by remember(provider) { mutableStateOf<Job?>(null) }
    val cancelLogin by rememberUpdatedState(cancel)
    var copied by remember(provider) { mutableIntStateOf(0) }

    fun stop() {
        if (stopped) return
        stopped = true
        opening?.cancel()
        polling?.cancel()
        window?.close()
        window = null
        cancelLogin()
    }

    fun open(challenge: AccountChallenge) {
        if (stopped || opening != null || window?.inApp == true) return
        window?.close()
        window = null
        browserError = null
        val launchJob =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val url = requireNotNull(provider.verifyLink(challenge.link)?.toHttpUrlOrNull())
                    window = requireNotNull(browser).open(url, ::stop)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: NativeSignInException) {
                    browserError = failure.message
                } catch (_: Exception) {
                    browserError = "无法打开授权页，请重试。"
                } finally {
                    opening = null
                }
            }
        opening = launchJob
        launchJob.start()
    }

    DisposableEffect(provider) {
        onDispose {
            stopped = true
            opening?.cancel()
            window?.close()
        }
    }
    BackHandler(onBack = ::stop)
    LaunchedEffect(provider) {
        polling = coroutineContext.job
        try {
            val id =
                signIn(provider) { pending ->
                    if (stopped || challenge != null) return@signIn
                    challenge = pending
                    // Hermes 1.0.8 supplies verification_uri_complete for Nous. Other providers
                    // can require a short code, which the owner must see before opening the tab.
                    val url = provider.verifyLink(pending.link)?.toHttpUrlOrNull()
                    if (provider == AccountProvider.Nous || url?.queryParameter("user_code") == pending.code) open(pending)
                }
            ensureActive()
            opening?.cancel()
            if (!stopped) approved(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GatewayIssue) {
            if (!stopped) failed(e.reason)
        } catch (_: Exception) {
            if (!stopped) failed("login")
        } finally {
            polling = null
            opening?.cancel()
            window?.close()
            window = null
        }
    }
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(provider.label, style = MaterialTheme.typography.titleLarge)
        Text(
            if (challenge == null) "正在申请授权码…" else "请在授权页核对账号和授权码。",
            style = MaterialTheme.typography.bodyMedium,
        )
        val pending = challenge
        if (pending == null) {
            if (!rememberReducedMotion()) {
                CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
            }
        } else {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("account-challenge"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(pending.code, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                    HermesIconButton(AppIconName.Copy, "复制授权码", {
                        val clip = ClipData.newPlainText("授权码", pending.code)
                        clip.description.extras =
                            PersistableBundle().apply {
                                putBoolean("android.content.extra.IS_SENSITIVE", true)
                            }
                        runCatching { context.getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(clip) }
                            .onSuccess { copied++ }
                    }, feedback = copied)
                }
            }
            Button(
                onClick = { open(pending) },
                enabled = opening == null && window?.inApp != true,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("account-open"),
            ) { Text("打开授权页") }
            browserError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        TextButton(onClick = ::stop, modifier = Modifier.testTag("account-cancel")) { Text("取消") }
    }
}
