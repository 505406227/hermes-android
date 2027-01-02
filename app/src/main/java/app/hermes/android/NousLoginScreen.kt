package app.hermes.android

import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerBox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal enum class LoginAuthTab { NOUS, PASSWORD }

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

// Raw pasted links can contain credentials or private query arguments. Never put them in a Bundle.
internal fun restorableServerAddress(input: String): String {
    val parsed = enteredDashboardAddress(input, allowConfirmedPrivateHttp = true)
    return if (parsed is DashboardServerInput.Valid) input else ""
}

internal class LoginDiscoveryProblem(
    private val issue: ServiceIssue?,
    private val detail: String? = null,
    @param:StringRes private val label: Int? = if (issue == ServiceIssue.TLS) R.string.parity_guide_tls else null,
) {
    constructor(failure: NativeSignInException) : this(failure.issue, failure.message, failure.discoveryLabel)

    fun message(resources: Resources): String =
        when {
            label != null -> resources.getString(label)
            !detail.isNullOrBlank() -> detail
            else -> resources.getString(connectionProblemKey(issue))
        }
}

private val serverAddressSaver =
    Saver<String, String>(
        save = { restorableServerAddress(it) },
        restore = { restorableServerAddress(it) },
    )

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
    questions: SharedContentInbox? = null,
    confirmPrivateServer: ((DashboardServer) -> Unit)? = null,
    signInWithPassword: (suspend (DashboardServer, provider: String, username: String, password: CharArray) -> String?)? = null,
    links: ProjectLinks = rememberProjectLinks(),
    companionTermuxSheet: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
    standaloneRuntimeSheet: (@Composable (dismiss: () -> Unit) -> Unit)? = null,
) {
    SelfAppControlGuard.ProtectScreen()
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val resources = LocalResources.current
    val currentResources by rememberUpdatedState(resources)
    var address by rememberSaveable(stateSaver = serverAddressSaver) { mutableStateOf(activeServer?.display.orEmpty()) }
    val parsed = remember(address) { enteredDashboardAddress(input = address, allowConfirmedPrivateHttp = false) }
    val target = (parsed as? DashboardServerInput.Valid)?.server
    val invalid = (parsed as? DashboardServerInput.Invalid)?.takeIf { address.isNotEmpty() }
    var job by remember { mutableStateOf<Job?>(null) }
    val pending = job != null
    var about by rememberSaveable { mutableStateOf(false) }
    var error by remember(initialError) { mutableStateOf(initialError) }
    val complete by rememberUpdatedState(onSignedIn)

    var confirmed by rememberSaveable { mutableStateOf(activeServer?.originKey) }
    val loginSite = target?.takeIf { it.originKey == confirmed && !it.isCleartextHttp }
    var retry by remember { mutableIntStateOf(0) }
    var removal by remember { mutableStateOf<DashboardServer?>(null) }
    var providers by remember(loginSite, retry) { mutableStateOf<List<DashboardAuthProviderOption>?>(null) }
    var discoveryError by remember(loginSite, retry) { mutableStateOf<LoginDiscoveryProblem?>(null) }
    val modeState = resolveLoginAuthModeUiState(providers.orEmpty(), signInWithPassword != null)
    var selectedProvider by rememberSaveable(loginSite?.originKey) { mutableStateOf(loginSite?.let(lastProvider)) }
    val activeTab =
        if (modeState.supportsPassword && (!modeState.supportsNous || selectedProvider == modeState.passwordProviderName)) {
            LoginAuthTab.PASSWORD
        } else {
            LoginAuthTab.NOUS
        }
    var username by remember(loginSite) { mutableStateOf("") }
    var password by remember(loginSite) { mutableStateOf("") }
    var passwordVisible by remember(loginSite) { mutableStateOf(false) }
    var retryAtMs by remember(loginSite, retry) { mutableStateOf<Long?>(null) }
    var showTermuxSheet by rememberSaveable { mutableStateOf(false) }
    var showStandaloneSheet by rememberSaveable { mutableStateOf(false) }
    val retryHint = rememberServerRetryHint(retryAtMs)
    ProtectSetupSecrets(password.isNotEmpty())
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) { passwordVisible = false }

    LaunchedEffect(loginSite, retry) {
        if (loginSite == null) return@LaunchedEffect
        try {
            val result = discoverProviders(loginSite)
            ensureActive()
            providers = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: NativeSignInException) {
            retryAtMs = failure.retryAtMs
            discoveryError = LoginDiscoveryProblem(failure)
        } catch (failure: Exception) {
            discoveryError = LoginDiscoveryProblem(transportIssue(failure))
        }
    }

    val canConnect = target != null && !target.isCleartextHttp && !pending

    fun connectAddress() {
        focus.clearFocus()
        if (!canConnect || job != null) return
        // A keyboard action can arrive in the same frame as the last edit. Only contact the displayed HTTPS site.
        val current = (enteredDashboardAddress(address) as? DashboardServerInput.Valid)?.server ?: return
        if (current != target || current.isCleartextHttp) return
        error = null
        confirmed = current.originKey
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
        password = ""
        passwordVisible = false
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
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: NativeSignInException) {
                    error =
                        resolveSignInFailureMessage(failure, currentResources)
                            ?: "Nous 登录未完成，请重试。"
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
        password = ""
        passwordVisible = false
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
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: NativeSignInException) {
                    error =
                        resolveSignInFailureMessage(failure, currentResources)
                            ?: "本机暂时无法保存或清除登录状态，请重试。"
                } finally {
                    secretChars.fill('\u0000')
                    if (job === coroutineContext[Job]) job = null
                }
            }
        attempt.invokeOnCompletion { secretChars.fill('\u0000') }
        job = attempt
        attempt.start()
    }

    removal?.let { server ->
        SettingsConfirmDialog(
            title = stringResource(R.string.parity_start_remove_site),
            impact = serverRemovalExplanation(server.display, LocalHermesLocale.current, resources),
            cancelLabel = stringResource(R.string.parity_action_cancel),
            confirmLabel = stringResource(R.string.parity_start_remove_confirm),
            destructive = true,
            onConfirm = {
                if (job != null && (server == activeServer || server == target)) cancel()
                if (server == target) {
                    editAddress()
                    address = ""
                }
                removal = null
                onRemoveServer(server)
            },
            onDismiss = { removal = null },
        )
    }

    val cardShape = RoundedCornerShape(16.dp)
    val buttonShape = RoundedCornerShape(16.dp)
    val fieldShape = RoundedCornerShape(14.dp)
    val page =
        Modifier
            .fillMaxSize()
            .background(scheme.surface)
            .statusBarsPadding()
            .displayCutoutPadding()
    if (about && !pending) {
        Box(page) { AboutHermes(onBack = { about = false }, signedIn = false, links = links) }
        return
    }
    Box(page.imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 584.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ConnectionHeader(
                local = false,
                enabled = !pending,
                onAbout = {
                    passwordVisible = false
                    focus.clearFocus()
                    about = true
                },
                switch =
                    onDevice?.let { open ->
                        {
                            focus.clearFocus()
                            open()
                        }
                    },
            )
            if (sharedCount > 0) {
                SettingsNoticeCard(
                    stringResource(R.string.parity_start_login_shared, sharedCount),
                    tone = HermesBadgeTone.Secondary,
                    iconRes = R.drawable.ic_share,
                )
            }
            if (loginSite == null) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(scheme.surfaceContainerLow, cardShape)
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.parity_start_sign_in),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                    OutlinedTextField(
                        value = address,
                        onValueChange = {
                            address = it
                            error = null
                        },
                        modifier = Modifier.fillMaxWidth().testTag("login-address"),
                        label = { Text(stringResource(R.string.parity_start_address)) },
                        placeholder = { Text("https://hermes.example.com") },
                        singleLine = true,
                        enabled = !pending,
                        isError = invalid != null,
                        supportingText =
                            when {
                                invalid != null -> {
                                    { Text(invalid.message, color = scheme.error) }
                                }
                                target != null && !address.startsWith("https://", ignoreCase = true) -> {
                                    { Text(target.display) }
                                }
                                address.isEmpty() -> {
                                    { Text(stringResource(R.string.parity_start_address_hint)) }
                                }
                                else -> null
                            },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { connectAddress() }, onDone = { connectAddress() }),
                        shape = fieldShape,
                    )
                    if (target != null && target.isCleartextHttp) {
                        SettingsNoticeCard(
                            text = HTTPS_LOGIN_REQUIRED,
                            tone = HermesBadgeTone.Warning,
                        )
                        HermesButton(
                            text = stringResource(R.string.parity_start_use_https),
                            onClick = {
                                address = target.display.replaceFirst("http://", "https://")
                                confirmed = null
                                error = null
                            },
                            style = HermesButtonStyle.Tonal,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    invalid?.suggestion?.let { suggestion ->
                        if (invalid.requiresHttpConfirmation) {
                            SettingsNoticeCard(
                                text = HTTPS_LOGIN_REQUIRED,
                                tone = HermesBadgeTone.Warning,
                            )
                            HermesButton(
                                text = stringResource(R.string.parity_start_use_https),
                                onClick = {
                                    address = suggestion.display.replaceFirst("http://", "https://")
                                    error = null
                                },
                                style = HermesButtonStyle.Tonal,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            TextButton(onClick = { address = suggestion.display }) {
                                Text(
                                    stringResource(
                                        R.string.parity_start_suggest,
                                        LocalHermesLocale.current.isolateTitle(suggestion.display),
                                    ),
                                )
                            }
                        }
                    }
                    Button(
                        onClick = ::connectAddress,
                        enabled = canConnect,
                        shape = buttonShape,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("login-continue"),
                    ) {
                        Text(
                            stringResource(R.string.parity_action_connect),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (companionTermuxSheet != null) {
                        HermesButton(
                            text = stringResource(R.string.termux_companion_entry_title),
                            style = HermesButtonStyle.Tonal,
                            enabled = !pending,
                            modifier = Modifier.fillMaxWidth().testTag("login-open-companion-termux"),
                            leadingIcon = AppIconName.Terminal,
                            onClick = {
                                focus.clearFocus()
                                showTermuxSheet = true
                            },
                        )
                    }
                    if (standaloneRuntimeSheet != null) {
                        HermesButton(
                            text = stringResource(R.string.standalone_runtime_entry_title),
                            style = HermesButtonStyle.Tonal,
                            enabled = !pending,
                            modifier = Modifier.fillMaxWidth().testTag("login-open-standalone-runtime"),
                            leadingIcon = AppIconName.Shield,
                            onClick = {
                                focus.clearFocus()
                                showStandaloneSheet = true
                            },
                        )
                    }
                }
            } else {
                // Connected server header bar directly below ConnectionHeader
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(scheme.surfaceContainerLow, cardShape)
                            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        loginSite.display,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(
                        onClick = ::editAddress,
                        enabled = !pending,
                        modifier = Modifier.heightIn(min = HandTarget),
                    ) { Text(stringResource(R.string.parity_start_edit_address)) }
                }

                when {
                    discoveryError != null ->
                        SettingsNoticeCard(
                            text = discoveryError?.message(resources).orEmpty(),
                            tone = HermesBadgeTone.Danger,
                        )
                    providers == null ->
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(cardShape)
                                    .background(scheme.surfaceContainerLow, cardShape)
                                    .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.45f).height(14.dp), shape = RoundedCornerShape(6.dp))
                            HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(52.dp), shape = buttonShape)
                        }
                    !modeState.supportsNous && !modeState.supportsPassword ->
                        SettingsNoticeCard(
                            text = stringResource(R.string.parity_start_not_supported),
                            tone = HermesBadgeTone.Neutral,
                        )
                    pending && activeTab == LoginAuthTab.NOUS ->
                        SettingsNoticeCard(
                            text = stringResource(R.string.parity_start_wait_nous),
                            tone = HermesBadgeTone.Secondary,
                        )
                }
            }

            if (modeState.showModeSwitcher && loginSite != null) {
                HermesSegmentedControl(
                    options = listOf("Nous", stringResource(R.string.parity_start_password)),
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
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(scheme.surfaceContainerLow, cardShape)
                            .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        stringResource(R.string.parity_start_password_hint),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = {
                            username = it
                            error = null
                        },
                        modifier = Modifier.fillMaxWidth().testTag("login-username"),
                        label = { Text(stringResource(R.string.parity_start_account)) },
                        singleLine = true,
                        enabled = !pending,
                        keyboardOptions =
                            KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Next,
                            ),
                        shape = fieldShape,
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            error = null
                        },
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .testTag("login-password")
                                .then(if (!passwordVisible) Modifier.semantics { password() } else Modifier)
                                .blockSecretCopyCut(active = !passwordVisible),
                        label = { Text(stringResource(R.string.parity_start_password)) },
                        singleLine = true,
                        enabled = !pending,
                        visualTransformation =
                            if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            val visibility =
                                stringResource(
                                    if (passwordVisible) {
                                        R.string.parity_start_password_visible
                                    } else {
                                        R.string.parity_start_password_hidden
                                    },
                                )
                            TextButton(
                                enabled = !pending,
                                onClick = { passwordVisible = !passwordVisible },
                                modifier =
                                    Modifier.semantics {
                                        stateDescription = visibility
                                    },
                            ) {
                                Text(
                                    stringResource(
                                        if (passwordVisible) {
                                            R.string.parity_start_hide_password
                                        } else {
                                            R.string.parity_start_show_password
                                        },
                                    ),
                                )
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
                        shape = fieldShape,
                    )
                }
            }

            MobileReminderCancellationReview(includeExit = true)
            error?.let { message ->
                SettingsNoticeCard(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, tone = HermesBadgeTone.Danger)
            }
            if (loginSite != null &&
                (discoveryError != null || (providers != null && !modeState.supportsPassword && !modeState.supportsNous))
            ) {
                Button(
                    onClick = { retry++ },
                    enabled = retryHint == null,
                    shape = buttonShape,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("login-retry"),
                ) {
                    Text(
                        retryHint ?: stringResource(R.string.parity_action_retry),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else if (loginSite != null && activeTab == LoginAuthTab.PASSWORD) {
                val canSubmit = canSubmitPasswordLogin(target, username, password, pending, modeState)
                if (!pending && !canSubmit && (username.isNotBlank() || password.isNotEmpty())) {
                    Text(
                        stringResource(
                            if (username.isBlank()) {
                                R.string.parity_start_need_account
                            } else {
                                R.string.parity_start_need_password
                            },
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = { startPassword(loginSite) },
                    enabled = canSubmit,
                    shape = buttonShape,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) {
                    if (pending && !reducedMotion) {
                        LoadingIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.onPrimary)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        text =
                            stringResource(
                                if (pending) R.string.parity_start_signing_in else R.string.parity_start_use_password,
                            ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else if (loginSite != null && modeState.supportsNous) {
                Button(
                    onClick = { startNous(loginSite) },
                    enabled = !pending,
                    shape = buttonShape,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) {
                    if (pending && !reducedMotion) {
                        LoadingIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.onPrimary)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        text =
                            stringResource(
                                if (pending) R.string.parity_start_signing_in else R.string.parity_start_use_nous,
                            ),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (pending) {
                TextButton(onClick = ::cancel, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.parity_start_cancel_login))
                }
            }
            if (servers.isNotEmpty()) {
                SettingsSectionHeader(stringResource(R.string.parity_start_saved))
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
                                    confirmed = server.originKey.takeUnless { server.isCleartextHttp }
                                    error = null
                                    password = ""
                                    passwordVisible = false
                                    focus.clearFocus()
                                    if (!server.isCleartextHttp) onSelectServer(server)
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(server.display, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            HermesIconButton(
                                icon = AppIconName.Trash,
                                contentDescription =
                                    stringResource(
                                        R.string.parity_start_remove_from_list,
                                        LocalHermesLocale.current.isolateTitle(server.display),
                                    ),
                                onClick = { removal = server },
                            )
                        }
                    }
                }
            }
            if (!pending) {
                FirstQuestion(questions)
            }
        }
    }
    val termuxSheet = companionTermuxSheet
    if (showTermuxSheet && termuxSheet != null) {
        termuxSheet { showTermuxSheet = false }
    }
    val standaloneSheet = standaloneRuntimeSheet
    if (showStandaloneSheet && standaloneSheet != null) {
        standaloneSheet { showStandaloneSheet = false }
    }
}
