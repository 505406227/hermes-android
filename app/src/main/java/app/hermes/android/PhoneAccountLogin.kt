package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.tabular
import app.hermes.android.gateway.AccountChallenge
import app.hermes.android.gateway.AccountProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class PhoneAccountLabels(
    val menuTitle: String,
    val chooseAccount: String,
    val signedInBadge: String,
    val reauthorize: String,
    val authorizedBadge: String,
    val authorize: String,
    val browserOpenError: String,
    val requestingCode: String,
    val verifyCodeHint: String,
    val copyCode: String,
    val codeLabel: String,
    val openAuthPage: String,
    val cancel: String,
)

internal fun phoneAccountLabels(
    context: Context,
    locale: HermesLocale,
): PhoneAccountLabels {
    val resources = context.forHermesLocale(locale).resources
    return PhoneAccountLabels(
        menuTitle = resources.getString(R.string.sys_misc_phone_account_menu_title),
        chooseAccount = resources.getString(R.string.sys_misc_phone_account_choose),
        signedInBadge = resources.getString(R.string.sys_misc_phone_account_signed_in_badge),
        reauthorize = resources.getString(R.string.sys_misc_phone_account_reauthorize),
        authorizedBadge = resources.getString(R.string.sys_misc_phone_account_authorized_badge),
        authorize = resources.getString(R.string.sys_misc_phone_account_authorize),
        browserOpenError = resources.getString(R.string.sys_misc_phone_account_browser_open_error),
        requestingCode = resources.getString(R.string.sys_misc_phone_account_requesting_code),
        verifyCodeHint = resources.getString(R.string.sys_misc_phone_account_verify_code_hint),
        copyCode = resources.getString(R.string.sys_misc_phone_account_copy_code),
        codeLabel = resources.getString(R.string.sys_misc_phone_account_code_label),
        openAuthPage = resources.getString(R.string.sys_misc_phone_account_open_auth_page),
        cancel = resources.getString(R.string.sys_misc_phone_account_cancel),
    )
}

internal fun phoneAccountLabels(locale: HermesLocale): PhoneAccountLabels =
    when (locale) {
        HermesLocale.ZH_CN ->
            PhoneAccountLabels(
                menuTitle = "订阅账号授权",
                chooseAccount = "选择订阅账号",
                signedInBadge = "已登录",
                reauthorize = "重新授权",
                authorizedBadge = "已授权",
                authorize = "授权",
                browserOpenError = "无法打开授权页，请重试。",
                requestingCode = "正在申请授权码…",
                verifyCodeHint = "请在授权页核对账号和授权码。",
                copyCode = "复制授权码",
                codeLabel = "授权码",
                openAuthPage = "打开授权页",
                cancel = "取消",
            )
        HermesLocale.AR ->
            PhoneAccountLabels(
                menuTitle = "تسجيل دخول حساب الاشتراك",
                chooseAccount = "اختر حسابًا",
                signedInBadge = "تم تسجيل الدخول",
                reauthorize = "إعادة التفويض",
                authorizedBadge = "مفوّض",
                authorize = "تفويض",
                browserOpenError = "تعذّر فتح صفحة التفويض. يُرجى إعادة المحاولة.",
                requestingCode = "جارٍ طلب رمز التفويض...",
                verifyCodeHint = "تحقّق من الحساب والرمز في صفحة التفويض.",
                copyCode = "نسخ رمز التفويض",
                codeLabel = "رمز التفويض",
                openAuthPage = "فتح صفحة التفويض",
                cancel = "إلغاء",
            )
        else ->
            PhoneAccountLabels(
                menuTitle = "Subscription account sign-in",
                chooseAccount = "Choose account",
                signedInBadge = "Signed in",
                reauthorize = "Reauthorize",
                authorizedBadge = "Authorized",
                authorize = "Authorize",
                browserOpenError = "Could not open the authorization page. Please try again.",
                requestingCode = "Requesting authorization code...",
                verifyCodeHint = "Verify your account and code on the authorization page.",
                copyCode = "Copy authorization code",
                codeLabel = "Authorization code",
                openAuthPage = "Open authorization page",
                cancel = "Cancel",
            )
    }

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun PhoneAccountMenu(
    selected: AccountProvider?,
    start: (AccountProvider) -> Unit,
) {
    val labels = phoneAccountLabels(LocalContext.current, LocalHermesLocale.current)
    var show by remember { mutableStateOf(false) }
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(labels.menuTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Box {
            TextButton(onClick = { show = true }, modifier = Modifier.testTag("account-menu")) {
                Text(if (selected == null) labels.chooseAccount else selected.label, Modifier.padding(end = 4.dp))
                AppIcon(AppIconName.ChevronDown, size = 16.dp)
            }
            DropdownMenu(expanded = show, onDismissRequest = { show = false }, shape = MaterialTheme.shapes.large) {
                val reloginLabel = stringResource(R.string.parity_error_relogin)
                AccountProvider.entries.forEach { provider ->
                    DropdownMenuItem(
                        text = { Text(if (provider == selected) "${provider.label} · $reloginLabel" else provider.label) },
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
internal fun PhoneAccountProviderList(
    selected: AccountProvider?,
    savedAccounts: Map<AccountProvider, SavedService>,
    onSelectSaved: (SavedService) -> Unit,
    onAuthorize: (AccountProvider) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val labels = phoneAccountLabels(LocalContext.current, LocalHermesLocale.current)
    val providers = AccountProvider.entries
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        providers.forEach { provider ->
            val saved = savedAccounts[provider]
            val active = provider == selected
            val rowShape = RoundedCornerShape(12.dp)
            val containerColor = if (active) scheme.primaryContainer.copy(alpha = 0.72f) else scheme.surfaceContainer
            val titleColor = if (active) scheme.onPrimaryContainer else scheme.onSurface
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = HandTarget)
                        .clip(rowShape)
                        .background(containerColor, rowShape)
                        .testTag("account-${provider.slug}")
                        .then(
                            if (active) {
                                Modifier
                            } else {
                                Modifier.clickable(role = Role.Button) {
                                    if (saved != null) {
                                        onSelectSaved(saved)
                                    } else {
                                        onAuthorize(provider)
                                    }
                                }
                            },
                        ).padding(start = 14.dp, end = if (active) 6.dp else 14.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = provider.label,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = titleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (active) {
                            HermesTonalBadge(text = labels.signedInBadge, tone = HermesBadgeTone.Primary, tabular = false)
                        }
                    }
                    val savedModel = saved?.model?.takeIf(String::isNotBlank)
                    if (savedModel != null) {
                        Text(
                            text = savedModel,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (active) scheme.onPrimaryContainer.copy(alpha = 0.78f) else scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                when {
                    active -> {
                        TextButton(
                            onClick = { onAuthorize(provider) },
                            modifier =
                                Modifier
                                    .heightIn(min = HandTarget)
                                    .testTag("account-reauth-${provider.slug}"),
                        ) {
                            Text(
                                text = labels.reauthorize,
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.primary,
                            )
                        }
                    }
                    saved != null -> {
                        HermesTonalBadge(text = labels.authorizedBadge, tone = HermesBadgeTone.Neutral, tabular = false)
                    }
                    else -> {
                        Text(
                            text = labels.authorize,
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.primary,
                        )
                        AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                    }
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
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val labels = phoneAccountLabels(context, locale)
    val scheme = MaterialTheme.colorScheme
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
                    browserError =
                        localizeLoginTabMessage(context, failure.message, locale)?.takeIf(String::isNotBlank)
                            ?: labels.browserOpenError
                } catch (_: Exception) {
                    browserError = labels.browserOpenError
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
    val cardShape = RoundedCornerShape(16.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(scheme.surfaceContainerLow, cardShape)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(provider.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(
            if (challenge == null) labels.requestingCode else labels.verifyCodeHint,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
        )
        val pending = challenge
        if (pending == null) {
            if (!rememberReducedMotion()) {
                CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
            }
        } else {
            Surface(shape = RoundedCornerShape(14.dp), color = scheme.surfaceContainer) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("account-challenge"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        pending.code,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall.tabular(),
                    )
                    HermesIconButton(AppIconName.Copy, labels.copyCode, {
                        val clip = ClipData.newPlainText(labels.codeLabel, pending.code)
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
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("account-open"),
            ) { Text(labels.openAuthPage) }
            browserError?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger) }
        }
        TextButton(onClick = ::stop, modifier = Modifier.testTag("account-cancel")) { Text(labels.cancel) }
    }
}
