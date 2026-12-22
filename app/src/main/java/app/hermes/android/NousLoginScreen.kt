package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal enum class LoginAuthTab(
    val label: String,
) {
    NOUS("Nous"),
    PASSWORD("密码"),
}

@Immutable
internal data class LoginAuthModeUiState(
    val supportsNous: Boolean,
    val supportsPassword: Boolean,
    val passwordProviderName: String?,
    val showModeSwitcher: Boolean,
)

internal fun resolveLoginAuthModeUiState(
    providers: List<DashboardAuthProviderOption>,
    hasPasswordSignInHandler: Boolean,
): LoginAuthModeUiState {
    val supportsNous = providers.any { it.name == "nous" }
    val passwordProvider = resolvePasswordAuthProvider(providers)
    val supportsPassword = passwordProvider != null && hasPasswordSignInHandler
    return LoginAuthModeUiState(
        supportsNous = supportsNous,
        supportsPassword = supportsPassword,
        passwordProviderName = passwordProvider?.name,
        showModeSwitcher = supportsNous && supportsPassword,
    )
}

internal fun canSubmitPasswordLogin(
    target: DashboardServer?,
    username: String,
    password: String,
    pending: Boolean,
    modeState: LoginAuthModeUiState,
): Boolean =
    target != null &&
        !pending &&
        modeState.supportsPassword &&
        !modeState.passwordProviderName.isNullOrBlank() &&
        username.isNotBlank() &&
        password.isNotEmpty()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun NousLoginScreen(
    sharedCount: Int,
    initialError: String?,
    activeServer: DashboardServer?,
    servers: List<DashboardServer>,
    onSelectServer: (DashboardServer) -> Unit,
    onRemoveServer: (DashboardServer) -> Unit,
    signIn: suspend (DashboardServer) -> String?,
    onCancel: () -> Unit,
    onSignedIn: () -> Unit,
    discoverProviders: suspend (DashboardServer) -> List<DashboardAuthProviderOption>,
    lastProvider: (DashboardServer) -> String? = { null },
    onDevice: (() -> Unit)? = null,
    signInWithPassword: (suspend (DashboardServer, provider: String, username: String, password: CharArray) -> String?)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var address by rememberSaveable { mutableStateOf(activeServer?.display.orEmpty()) }
    var confirmedPrivateHttpAddress by rememberSaveable {
        mutableStateOf(activeServer?.takeIf { it.isCleartextHttp }?.display)
    }
    val parsed =
        remember(address, confirmedPrivateHttpAddress) {
            enteredDashboardAddress(
                input = address,
                allowConfirmedPrivateHttp =
                    !confirmedPrivateHttpAddress.isNullOrBlank() &&
                        confirmedPrivateHttpAddress.equals(address.trim(), ignoreCase = true),
            )
        }
    val target = (parsed as? DashboardServerInput.Valid)?.server
    val invalid = (parsed as? DashboardServerInput.Invalid)?.takeIf { address.isNotEmpty() }
    var job by remember { mutableStateOf<Job?>(null) }
    val pending = job != null
    var about by rememberSaveable { mutableStateOf(false) }
    var error by remember(initialError) { mutableStateOf(initialError) }
    val complete by rememberUpdatedState(onSignedIn)

    var confirmed by rememberSaveable { mutableStateOf(activeServer?.originKey) }
    val loginSite = target?.takeIf { it.originKey == confirmed }
    var retry by remember { mutableIntStateOf(0) }
    var removal by remember { mutableStateOf<DashboardServer?>(null) }
    var providers by remember(loginSite, retry) { mutableStateOf<List<DashboardAuthProviderOption>?>(null) }
    var discoveryError by remember(loginSite, retry) { mutableStateOf<String?>(null) }
    val modeState = resolveLoginAuthModeUiState(providers.orEmpty(), signInWithPassword != null)
    var selectedProvider by remember(loginSite) { mutableStateOf(loginSite?.let(lastProvider)) }
    val activeTab =
        if (modeState.supportsPassword && (!modeState.supportsNous || selectedProvider == modeState.passwordProviderName)) {
            LoginAuthTab.PASSWORD
        } else {
            LoginAuthTab.NOUS
        }
    var username by remember(loginSite) { mutableStateOf("") }
    var password by remember(loginSite) { mutableStateOf("") }
    var passwordVisible by remember(loginSite) { mutableStateOf(false) }

    LaunchedEffect(loginSite, retry) {
        if (loginSite == null) return@LaunchedEffect
        try {
            val result = discoverProviders(loginSite)
            ensureActive()
            providers = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: NativeSignInException) {
            discoveryError = failure.message
        } catch (_: Exception) {
            discoveryError = "无法获取登录方式，请检查地址和网络。"
        }
    }

    fun editAddress() {
        focus.clearFocus()
        confirmed = null
        password = ""
        error = null
    }

    fun cancel() {
        job?.cancel()
        job = null
        onCancel()
    }
    BackHandler(enabled = loginSite != null && !pending, onBack = ::editAddress)
    BackHandler(enabled = pending, onBack = ::cancel)

    fun startNous(server: DashboardServer) {
        if (job != null || loginSite != server || !modeState.supportsNous) return
        focus.clearFocus()
        error = null
        val attempt =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val failure = signIn(server)
                    ensureActive()
                    error = failure
                    if (failure == null) complete()
                } finally {
                    if (job === coroutineContext[Job]) job = null
                }
            }
        job = attempt
        attempt.start()
    }

    fun startPassword(server: DashboardServer) {
        val handler = signInWithPassword ?: return
        val providerName = modeState.passwordProviderName ?: return
        if (loginSite != server || !canSubmitPasswordLogin(server, username, password, pending, modeState)) return
        focus.clearFocus()
        error = null
        val trimmedUser = username.trim()
        val secretChars = password.toCharArray()
        val attempt =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val failure = handler(server, providerName, trimmedUser, secretChars)
                    ensureActive()
                    error = failure
                    if (failure == null) {
                        password = ""
                        passwordVisible = false
                        complete()
                    }
                } finally {
                    secretChars.fill('\u0000')
                    if (job === coroutineContext[Job]) job = null
                }
            }
        job = attempt
        attempt.start()
    }

    removal?.let { server ->
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text("移除这台服务器？") },
            text = { Text(serverRemovalExplanation(server.display)) },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    if (job != null && (server == activeServer || server == target)) cancel()
                    if (server == target) {
                        editAddress()
                        address = ""
                    }
                    removal = null
                    onRemoveServer(server)
                }) { Text("确认移除", color = scheme.error) }
            },
        )
    }

    val page =
        Modifier
            .fillMaxSize()
            .background(scheme.surface)
            .systemBarsPadding()
            .displayCutoutPadding()
    if (about && !pending) {
        Box(page) { AboutHermes(onBack = { about = false }, signedIn = false) }
        return
    }
    Column(
        page.imePadding().padding(horizontal = 24.dp, vertical = 20.dp),
    ) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Top,
        ) {
            ConnectionHeader(false, !pending, onDevice?.let { open ->
                {
                    focus.clearFocus()
                    open()
                }
            })
            Spacer(Modifier.height(14.dp))
            when {
                loginSite == null -> Unit
                discoveryError != null -> Text(discoveryError.orEmpty(), color = scheme.error)
                providers == null -> SettingsProgress()
                !modeState.supportsNous && !modeState.supportsPassword ->
                    Text("此服务器不支持手机登录", color = scheme.onSurfaceVariant)
                pending && activeTab == LoginAuthTab.NOUS -> Text("正在等待 Nous 授权，完成后将自动核对账号。", color = scheme.onSurfaceVariant)
            }
            if (sharedCount > 0) {
                Spacer(Modifier.height(16.dp))
                SettingsNoticeCard(
                    "登录后选择会话，发送 $sharedCount 项分享内容",
                    tone = HermesBadgeTone.Secondary,
                    iconRes = R.drawable.ic_share,
                )
            }
            if (loginSite == null) {
                OutlinedTextField(
                    value = address,
                    onValueChange = {
                        address = it
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth().testTag("login-address"),
                    label = { Text("服务器地址") },
                    placeholder = { Text("https://hermes.example.com") },
                    singleLine = true,
                    enabled = !pending,
                    isError = invalid != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = MaterialTheme.shapes.large,
                )
                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = {
                        focus.clearFocus()
                        error = null
                        confirmed = target?.originKey
                    },
                    enabled = target != null && !pending,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) { Text("继续") }
                if (target != null && !address.startsWith("https://", ignoreCase = true)) {
                    Text(target.display, style = MaterialTheme.typography.bodyMedium)
                }
                if (target != null && target.isCleartextHttp) {
                    SettingsNoticeCard(
                        text = target.transportSecurityNotice ?: "私有网络明文 HTTP 连接（未加密）",
                        tone = HermesBadgeTone.Warning,
                    )
                }
                if (invalid != null) {
                    Text(invalid.message, color = scheme.error, style = MaterialTheme.typography.bodySmall)
                }
                invalid?.suggestion?.let { suggestion ->
                    if (invalid.requiresHttpConfirmation) {
                        SettingsNoticeCard(
                            text = suggestion.transportSecurityNotice ?: "私有网络明文 HTTP 连接需要显式确认",
                            tone = HermesBadgeTone.Warning,
                        )
                        TextButton(
                            onClick = {
                                DashboardServerStore(context).add(suggestion, confirmPrivateHttp = true)
                                confirmedPrivateHttpAddress = suggestion.display
                                address = suggestion.display
                                error = null
                            },
                        ) { Text("确认使用私有网络 HTTP：${suggestion.display}") }
                    } else {
                        TextButton(onClick = { address = suggestion.display }) { Text("采用 ${suggestion.display}") }
                    }
                }
            } else {
                Text(loginSite.display, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = ::editAddress, enabled = !pending) { Text("修改地址") }
            }

            if (modeState.showModeSwitcher && loginSite != null) {
                Spacer(Modifier.height(14.dp))
                HermesSegmentedControl(
                    options = LoginAuthTab.entries.map { it.label },
                    selectedIndex = if (activeTab == LoginAuthTab.PASSWORD) 1 else 0,
                    enabled = !pending,
                    onSelect = { idx ->
                        selectedProvider = if (idx == 1) modeState.passwordProviderName else "nous"
                        password = ""
                        passwordVisible = false
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (activeTab == LoginAuthTab.PASSWORD && loginSite != null) {
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = username,
                    onValueChange = {
                        username = it
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth().testTag("login-username"),
                    label = { Text("账号") },
                    singleLine = true,
                    enabled = !pending,
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Text,
                            imeAction = ImeAction.Next,
                        ),
                    shape = MaterialTheme.shapes.medium,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth().testTag("login-password"),
                    label = { Text("密码") },
                    singleLine = true,
                    enabled = !pending,
                    visualTransformation =
                        if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(
                            enabled = !pending,
                            onClick = { passwordVisible = !passwordVisible },
                            modifier =
                                Modifier.semantics {
                                    stateDescription = if (passwordVisible) "密码可见" else "密码已隐藏"
                                },
                        ) {
                            Text(if (passwordVisible) "隐藏" else "显示")
                        }
                    },
                    keyboardOptions =
                        KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                    keyboardActions =
                        KeyboardActions(
                            onDone = {
                                if (canSubmitPasswordLogin(target, username, password, pending, modeState)) {
                                    startPassword(target)
                                }
                            },
                        ),
                    shape = MaterialTheme.shapes.medium,
                )
            }

            if (servers.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                SettingsSectionHeader("已保存的服务器")
                SettingsSegmentedGroup {
                    servers.forEachIndexed { index, server ->
                        Row(
                            Modifier.fillMaxWidth().hermesSegmentedCard(index, servers.size),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = {
                                    if (job != null) cancel()
                                    address = server.display
                                    confirmed = server.originKey
                                    error = null
                                    password = ""
                                    passwordVisible = false
                                    focus.clearFocus()
                                    onSelectServer(server)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(server.display, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            HermesIconButton(
                                icon = AppIconName.Trash,
                                contentDescription = "从列表移除 ${server.display}",
                                onClick = { removal = server },
                            )
                        }
                    }
                }
            }
            error?.let { message ->
                Spacer(Modifier.height(14.dp))
                SettingsNoticeCard(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, tone = HermesBadgeTone.Danger)
            }
        }
        Spacer(Modifier.height(10.dp))
        if (loginSite != null && (discoveryError != null || (providers != null && !modeState.supportsPassword && !modeState.supportsNous))) {
            Button(onClick = { retry++ }, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) { Text("重试") }
        } else if (loginSite != null && activeTab == LoginAuthTab.PASSWORD) {
            val canSubmit = canSubmitPasswordLogin(target, username, password, pending, modeState)
            Button(
                onClick = { startPassword(loginSite) },
                enabled = canSubmit,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            ) {
                if (pending && !reducedMotion) {
                    LoadingIndicator(modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = if (pending) "正在登录…" else "密码登录",
                    style = MaterialTheme.typography.labelLargeEmphasized,
                )
            }
        } else if (loginSite != null && modeState.supportsNous) {
            Button(
                onClick = { startNous(loginSite) },
                enabled = !pending,
                shape = CircleShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
            ) {
                if (pending && !reducedMotion) {
                    LoadingIndicator(modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = if (pending) "正在登录…" else "使用 Nous 登录",
                    style = MaterialTheme.typography.labelLargeEmphasized,
                )
            }
        }
        if (pending) {
            Spacer(Modifier.height(4.dp))
            TextButton(onClick = ::cancel, modifier = Modifier.fillMaxWidth()) { Text("取消登录") }
        } else {
            TextButton(onClick = {
                passwordVisible = false
                focus.clearFocus()
                about = true
            }, modifier = Modifier.fillMaxWidth()) { AboutClientLabel() }
        }
    }
}
