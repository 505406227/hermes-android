package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Resources
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun localizedTermuxRejection(
    reason: TermuxEndpointRejection,
    resources: Resources,
): String =
    resources.getString(
        when (reason) {
            TermuxEndpointRejection.EMPTY -> R.string.termux_companion_error_empty
            TermuxEndpointRejection.INVALID_URL -> R.string.termux_companion_error_invalid_url
            TermuxEndpointRejection.UNSUPPORTED_SCHEME -> R.string.termux_companion_error_scheme
            TermuxEndpointRejection.NON_LOOPBACK_HOST -> R.string.termux_companion_error_host
            TermuxEndpointRejection.INVALID_PORT -> R.string.termux_companion_error_port
            TermuxEndpointRejection.CREDENTIALS_IN_URL -> R.string.termux_companion_error_credentials
            TermuxEndpointRejection.QUERY_OR_FRAGMENT -> R.string.termux_companion_error_query
            TermuxEndpointRejection.NON_ROOT_PATH -> R.string.termux_companion_error_path
            TermuxEndpointRejection.MISSING_EXPLICIT_AUTH -> R.string.termux_companion_error_auth
        },
    )

private fun localizedTermuxLaunchResult(
    result: TermuxRunCommandDispatchResult,
    resources: Resources,
): Pair<String, HermesBadgeTone> =
    when (result) {
        is TermuxRunCommandDispatchResult.Dispatched ->
            resources.getString(
                R.string.termux_launch_result_dispatched,
                formatTermuxGatewayCommand(result.action),
            ) to HermesBadgeTone.Success
        is TermuxRunCommandDispatchResult.Denied ->
            resources.getString(R.string.termux_launch_result_denied, result.reason.name) to HermesBadgeTone.Danger
        is TermuxRunCommandDispatchResult.InvalidEndpoint ->
            localizedTermuxRejection(result.reason, resources) to HermesBadgeTone.Danger
        TermuxRunCommandDispatchResult.TermuxNotInstalled ->
            resources.getString(R.string.termux_launch_result_termux_missing) to HermesBadgeTone.Warning
        TermuxRunCommandDispatchResult.PermissionRequired ->
            resources.getString(R.string.termux_launch_result_perm_required) to HermesBadgeTone.Warning
        is TermuxRunCommandDispatchResult.ExternalAppsOrBackgroundBlocked ->
            resources.getString(R.string.termux_launch_result_blocked) to HermesBadgeTone.Danger
    }

@Composable
internal fun CompanionTermuxSettingsRow(
    dashboard: DashboardSessions,
    loginTabs: LoginTabs,
    index: Int = 1,
    count: Int = 3,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val statusText =
        stringResource(
            when {
                dashboard.isCompanionTermuxConnected -> R.string.termux_companion_status_connected
                dashboard.companionTermux.enabled -> R.string.termux_companion_status_enabled
                else -> R.string.termux_companion_status_disabled
            },
        )
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = count)
                .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        HermesListRow(
            title = stringResource(R.string.termux_companion_entry_title),
            subtitle = "$statusText · ${stringResource(R.string.termux_companion_entry_subtitle)}",
            icon = AppIconName.Terminal,
            modifier = Modifier.testTag("settings-companion-termux"),
            trailingContent = {
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 16.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            onClick = { open = true },
        )
    }
    if (open) {
        CompanionTermuxEntrySheet(
            dashboard = dashboard,
            loginTabs = loginTabs,
            onDismiss = { open = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionTermuxEntrySheet(
    dashboard: DashboardSessions,
    loginTabs: LoginTabs,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val resources = LocalResources.current
    val saved = dashboard.companionTermux
    var address by rememberSaveable { mutableStateOf(saved.endpointUrl?.removeSuffix("/").orEmpty()) }
    var authConfirmed by rememberSaveable { mutableStateOf(saved.explicitAuthConfirmed) }
    var clearCredOnStop by rememberSaveable { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var statusError by remember { mutableStateOf<String?>(null) }
    var providers by remember(address, authConfirmed) { mutableStateOf<List<DashboardAuthProviderOption>?>(null) }
    var username by remember(address) { mutableStateOf("") }
    var password by remember(address) { mutableStateOf("") }
    var passwordVisible by remember(address) { mutableStateOf(false) }
    val savedCredentialPresent =
        remember(address, dashboard.credentialRevision) {
            dashboard.hasCompanionTermuxCredential(address)
        }
    val currentValidation =
        validateTermuxLoopbackEndpoint(
            rawUrl = address,
            hasExplicitEndpointAuth = authConfirmed,
            authConfiguredForOrigin = authConfirmed,
        )
    val isCleartextLoopback =
        (currentValidation as? TermuxEndpointValidation.Accepted)?.origin?.isHttps == false
    val passwordProvider = providers?.let(::resolvePasswordAuthProvider)
    val supportsNous = providers?.any { it.name == "nous" } == true
    val isConnected = dashboard.isCompanionTermuxConnected

    ProtectSetupSecrets(password.isNotEmpty())
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { passwordVisible = false }

    val fieldShape = RoundedCornerShape(14.dp)

    fun validateCurrent(requireStoredCredential: Boolean): TermuxEndpointValidation =
        validateTermuxLoopbackEndpoint(
            rawUrl = address,
            hasExplicitEndpointAuth = authConfirmed,
            authConfiguredForOrigin = if (requireStoredCredential) savedCredentialPresent else authConfirmed,
        )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = scheme.surface,
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .imePadding()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.termux_companion_entry_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
            Text(
                text = stringResource(R.string.termux_companion_auth_confirm_hint),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = address,
                onValueChange = {
                    address = it
                    statusError = null
                },
                modifier = Modifier.fillMaxWidth().testTag("termux-endpoint-input"),
                label = { Text(stringResource(R.string.termux_companion_address_label)) },
                placeholder = { Text(stringResource(R.string.termux_companion_address_hint)) },
                singleLine = true,
                enabled = !busy && !checking,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                shape = fieldShape,
            )
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.termux_companion_auth_confirm_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Switch(
                    checked = authConfirmed,
                    enabled = !busy && !checking,
                    onCheckedChange = {
                        authConfirmed = it
                        statusError = null
                    },
                    modifier = Modifier.testTag("termux-auth-confirm-switch"),
                )
            }
            if (savedCredentialPresent) {
                SettingsNoticeCard(
                    text = stringResource(R.string.termux_companion_saved_credential),
                    tone = HermesBadgeTone.Success,
                )
            }
            (statusError ?: dashboard.companionTermuxError)?.let { msg ->
                SettingsNoticeCard(
                    text = msg,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    tone = HermesBadgeTone.Danger,
                )
            }
            if (savedCredentialPresent) {
                HermesButton(
                    text = stringResource(R.string.termux_companion_connect),
                    enabled = !busy && !checking,
                    modifier = Modifier.fillMaxWidth().testTag("termux-connect-btn"),
                    onClick = {
                        focus.clearFocus()
                        val outcome =
                            dashboard.connectCompanionTermux(
                                rawUrl = address,
                                hasExplicitEndpointAuth = authConfirmed,
                                authConfiguredForOrigin = savedCredentialPresent,
                            )
                        if (outcome is TermuxEndpointValidation.Accepted && dashboard.account != null) {
                            statusError = null
                            onDismiss()
                        } else if (outcome is TermuxEndpointValidation.Accepted) {
                            statusError = dashboard.companionTermuxError ?: dashboard.error
                        } else if (outcome is TermuxEndpointValidation.Rejected) {
                            statusError = localizedTermuxRejection(outcome.reason, resources)
                        }
                    },
                )
            }
            HermesButton(
                text =
                    stringResource(
                        if (checking) R.string.termux_companion_checking else R.string.termux_companion_check_methods,
                    ),
                style = HermesButtonStyle.Tonal,
                enabled = !busy && !checking,
                modifier = Modifier.fillMaxWidth().testTag("termux-check-auth-btn"),
                onClick = {
                    focus.clearFocus()
                    val validation = validateCurrent(requireStoredCredential = false)
                    if (validation is TermuxEndpointValidation.Rejected) {
                        statusError = localizedTermuxRejection(validation.reason, resources)
                        return@HermesButton
                    }
                    checking = true
                    statusError = null
                    scope.launch {
                        try {
                            val result =
                                dashboard.fetchCompanionTermuxAuthProviders(
                                    rawUrl = address,
                                    hasExplicitEndpointAuth = authConfirmed,
                                )
                            result
                                .onSuccess { list ->
                                    providers = list
                                    if (list.isEmpty()) {
                                        statusError = resources.getString(R.string.termux_companion_no_providers)
                                    }
                                }.onFailure { err ->
                                    statusError =
                                        err.message
                                            ?: resources.getString(R.string.termux_companion_no_providers)
                                }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } finally {
                            checking = false
                        }
                    }
                },
            )
            if (supportsNous && !isCleartextLoopback) {
                HermesButton(
                    text = stringResource(R.string.termux_companion_sign_in_nous),
                    enabled = !busy && !checking,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        focus.clearFocus()
                        busy = true
                        statusError = null
                        scope.launch {
                            try {
                                val failure =
                                    dashboard.signInCompanionTermuxWithNous(
                                        rawUrl = address,
                                        browser = loginTabs,
                                        hasExplicitEndpointAuth = authConfirmed,
                                    )
                                if (failure == null) {
                                    onDismiss()
                                } else {
                                    statusError = failure
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            } else if (supportsNous && isCleartextLoopback) {
                SettingsNoticeCard(
                    text = stringResource(R.string.termux_companion_nous_https_required),
                    tone = HermesBadgeTone.Warning,
                )
            }
            if (passwordProvider != null) {
                OutlinedTextField(
                    value = username,
                    onValueChange = {
                        username = it
                        statusError = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.termux_companion_username)) },
                    singleLine = true,
                    enabled = !busy,
                    shape = fieldShape,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        statusError = null
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .then(if (!passwordVisible) Modifier.semantics { password() } else Modifier)
                            .blockSecretCopyCut(active = !passwordVisible),
                    label = { Text(stringResource(R.string.termux_companion_password)) },
                    singleLine = true,
                    enabled = !busy,
                    visualTransformation =
                        if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(
                            enabled = !busy,
                            onClick = { passwordVisible = !passwordVisible },
                        ) {
                            Text(
                                stringResource(
                                    if (passwordVisible) {
                                        R.string.termux_companion_hide_password
                                    } else {
                                        R.string.termux_companion_show_password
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
                    shape = fieldShape,
                )
                HermesButton(
                    text = stringResource(R.string.termux_companion_sign_in_password),
                    enabled = !busy && username.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        focus.clearFocus()
                        val secretChars = password.toCharArray()
                        password = ""
                        passwordVisible = false
                        busy = true
                        statusError = null
                        scope.launch {
                            try {
                                val failure =
                                    dashboard.signInCompanionTermuxWithPassword(
                                        rawUrl = address,
                                        provider = passwordProvider.name,
                                        username = username.trim(),
                                        password = secretChars,
                                        hasExplicitEndpointAuth = authConfirmed,
                                    )
                                if (failure == null) {
                                    onDismiss()
                                } else {
                                    statusError = failure
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } finally {
                                secretChars.fill('\u0000')
                                busy = false
                            }
                        }
                    },
                )
            }
            CompanionTermuxLaunchSection(
                dashboard = dashboard,
                address = address,
                enabled = !busy && !checking,
                onStatusError = { statusError = it },
            )
            if (isConnected || saved.enabled || savedCredentialPresent) {
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
                Text(
                    text = stringResource(R.string.termux_companion_service_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = clearCredOnStop,
                        enabled = !busy,
                        onCheckedChange = { clearCredOnStop = it },
                    )
                    Text(
                        text = stringResource(R.string.termux_companion_clear_cred_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isConnected) {
                        HermesButton(
                            text = stringResource(R.string.termux_companion_disconnect),
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            modifier = Modifier.weight(1f).testTag("termux-disconnect-btn"),
                            onClick = {
                                dashboard.disconnectCompanionTermux(clearCredentials = clearCredOnStop)
                                val err = dashboard.companionTermuxError
                                if (err == null) {
                                    statusError = null
                                    onDismiss()
                                } else {
                                    statusError = err
                                }
                            },
                        )
                    }
                    HermesButton(
                        text = stringResource(R.string.termux_companion_disable),
                        style = HermesButtonStyle.Danger,
                        destructive = true,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).testTag("termux-disable-btn"),
                        onClick = {
                            val enteredOrigin =
                                (
                                    validateTermuxLoopbackEndpoint(
                                        rawUrl = address,
                                        hasExplicitEndpointAuth = true,
                                        authConfiguredForOrigin = true,
                                    ) as? TermuxEndpointValidation.Accepted
                                )?.origin
                            dashboard.disableCompanionTermux(
                                clearCredentials = clearCredOnStop,
                                targetOrigin = if (!isConnected && savedCredentialPresent) enteredOrigin else null,
                            )
                            val err = dashboard.companionTermuxError
                            if (err == null) {
                                statusError = null
                                onDismiss()
                            } else {
                                statusError = err
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun CompanionTermuxLaunchSection(
    dashboard: DashboardSessions,
    address: String,
    enabled: Boolean,
    onStatusError: (String?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val resources = LocalResources.current
    val focus = LocalFocusManager.current
    val optIn = dashboard.companionTermux.launchManagementOptIn
    var capability by remember { mutableStateOf(inspectTermuxRunCommandCapability(context)) }
    var pendingConfirmAction by
        remember(address, optIn, dashboard.isCompanionTermuxConnected) {
            mutableStateOf<TermuxGatewayAction?>(null)
        }
    var pendingConfirmOrigin by
        remember(address, optIn, dashboard.isCompanionTermuxConnected) {
            mutableStateOf<String?>(null)
        }
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            capability = inspectTermuxRunCommandCapability(context)
        }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (optIn) {
            capability = inspectTermuxRunCommandCapability(context)
        }
    }

    fun validatedLoopbackOrigin(): TermuxEndpointValidation.Accepted? {
        val checked =
            validateTermuxLoopbackEndpoint(
                rawUrl = address,
                hasExplicitEndpointAuth = true,
                authConfiguredForOrigin = true,
            )
        return when (checked) {
            is TermuxEndpointValidation.Accepted -> checked
            is TermuxEndpointValidation.Rejected -> {
                onStatusError(localizedTermuxRejection(checked.reason, resources))
                null
            }
        }
    }

    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
    Text(
        text = stringResource(R.string.termux_launch_section_title),
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = scheme.onSurface,
    )
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.termux_launch_opt_in_label),
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Switch(
            checked = optIn,
            enabled = enabled,
            onCheckedChange = { checked ->
                if (checked) {
                    capability = inspectTermuxRunCommandCapability(context)
                }
                pendingConfirmAction = null
                pendingConfirmOrigin = null
                dashboard.setCompanionTermuxLaunchOptIn(checked)
            },
            modifier = Modifier.testTag("termux-launch-opt-in-switch"),
        )
    }
    Text(
        text = stringResource(R.string.termux_launch_opt_in_hint),
        style = MaterialTheme.typography.bodySmall,
        color = scheme.onSurfaceVariant,
    )
    if (!optIn) return

    SettingsNoticeCard(
        text =
            stringResource(
                if (capability.termuxInstalled) {
                    R.string.termux_launch_termux_installed
                } else {
                    R.string.termux_launch_termux_missing
                },
            ),
        modifier = Modifier.testTag("termux-launch-install-status"),
        tone = if (capability.termuxInstalled) HermesBadgeTone.Success else HermesBadgeTone.Warning,
    )
    SettingsNoticeCard(
        text =
            stringResource(
                if (capability.hasRunCommandPermission) {
                    R.string.termux_launch_perm_granted
                } else {
                    R.string.termux_launch_perm_missing
                },
            ),
        modifier = Modifier.testTag("termux-launch-permission-status"),
        tone = if (capability.hasRunCommandPermission) HermesBadgeTone.Success else HermesBadgeTone.Warning,
    )
    if (!capability.hasRunCommandPermission) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HermesButton(
                text = stringResource(R.string.termux_launch_request_perm),
                enabled = enabled,
                maxLines = 2,
                centerWrappedLabel = true,
                modifier = Modifier.weight(1f).testTag("termux-launch-request-permission-btn"),
                onClick = {
                    focus.clearFocus()
                    permissionLauncher.launch(TERMUX_RUN_COMMAND_PERMISSION)
                },
            )
            HermesButton(
                text = stringResource(R.string.termux_launch_open_app_settings),
                style = HermesButtonStyle.Tonal,
                enabled = enabled,
                maxLines = 2,
                centerWrappedLabel = true,
                modifier = Modifier.weight(1f).testTag("termux-launch-app-settings-btn"),
                onClick = {
                    try {
                        context.startActivity(
                            buildAppDetailsSettingsIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (_: ActivityNotFoundException) {
                        onStatusError(resources.getString(R.string.termux_launch_settings_unavailable))
                    } catch (_: SecurityException) {
                        onStatusError(resources.getString(R.string.termux_launch_settings_unavailable))
                    }
                },
            )
        }
    }
    Text(
        text = stringResource(R.string.termux_launch_props_note),
        style = MaterialTheme.typography.bodySmall,
        color = scheme.onSurfaceVariant,
    )
    HermesButton(
        text = stringResource(R.string.termux_launch_action_status),
        style = HermesButtonStyle.Tonal,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("termux-launch-status-btn"),
        onClick = {
            focus.clearFocus()
            val accepted = validatedLoopbackOrigin() ?: return@HermesButton
            onStatusError(null)
            pendingConfirmAction = null
            pendingConfirmOrigin = null
            capability = inspectTermuxRunCommandCapability(context)
            dashboard.runCompanionTermuxGatewayAction(
                action = TermuxGatewayAction.CHECK_STATUS,
                rawUrl = accepted.origin.toString(),
            )
        },
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HermesButton(
            text = stringResource(R.string.termux_launch_action_start),
            enabled = enabled,
            maxLines = 2,
            centerWrappedLabel = true,
            modifier = Modifier.weight(1f).testTag("termux-launch-start-btn"),
            onClick = {
                focus.clearFocus()
                val accepted = validatedLoopbackOrigin() ?: return@HermesButton
                onStatusError(null)
                pendingConfirmAction = TermuxGatewayAction.START_GATEWAY
                pendingConfirmOrigin = accepted.origin.toString()
            },
        )
        HermesButton(
            text = stringResource(R.string.termux_launch_action_stop),
            style = HermesButtonStyle.Danger,
            destructive = true,
            enabled = enabled,
            maxLines = 2,
            centerWrappedLabel = true,
            modifier = Modifier.weight(1f).testTag("termux-launch-stop-btn"),
            onClick = {
                focus.clearFocus()
                val accepted = validatedLoopbackOrigin() ?: return@HermesButton
                onStatusError(null)
                pendingConfirmAction = TermuxGatewayAction.STOP_GATEWAY
                pendingConfirmOrigin = accepted.origin.toString()
            },
        )
    }
    val confirmAction = pendingConfirmAction
    val confirmOriginRaw = pendingConfirmOrigin
    if (confirmAction != null && confirmOriginRaw != null) {
        val confirmAccepted =
            validateTermuxLoopbackEndpoint(
                rawUrl = confirmOriginRaw,
                hasExplicitEndpointAuth = true,
                authConfiguredForOrigin = true,
            ) as? TermuxEndpointValidation.Accepted
        if (confirmAccepted != null) {
            val scope = dashboard.termuxLaunchScope(confirmAccepted.origin.toString())
            val targetHostPort = "${confirmAccepted.origin.host}:${confirmAccepted.origin.port}"
            val commandText = formatTermuxGatewayCommand(confirmAction)
            val isStop = confirmAction == TermuxGatewayAction.STOP_GATEWAY
            val shape = RoundedCornerShape(14.dp)
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(scheme.surfaceContainerHigh, shape)
                        .padding(12.dp)
                        .testTag("termux-launch-confirm-card"),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text =
                        stringResource(
                            if (isStop) {
                                R.string.termux_launch_confirm_stop_title
                            } else {
                                R.string.termux_launch_confirm_start_title
                            },
                        ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                Text(
                    text =
                        stringResource(
                            R.string.termux_launch_confirm_details,
                            targetHostPort,
                            commandText,
                            scope.userId,
                            scope.botScope,
                            scope.deviceId,
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurface,
                )
                Text(
                    text =
                        stringResource(
                            if (isStop) {
                                R.string.termux_launch_confirm_stop_impact
                            } else {
                                R.string.termux_launch_confirm_start_impact
                            },
                        ),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = stringResource(R.string.termux_launch_confirm_cancel),
                        style = HermesButtonStyle.Tonal,
                        enabled = enabled,
                        maxLines = 2,
                        centerWrappedLabel = true,
                        modifier = Modifier.weight(1f).testTag("termux-launch-confirm-cancel-btn"),
                        onClick = {
                            pendingConfirmAction = null
                            pendingConfirmOrigin = null
                        },
                    )
                    HermesButton(
                        text = stringResource(R.string.termux_launch_confirm_proceed),
                        style = if (isStop) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                        destructive = isStop,
                        enabled = enabled,
                        maxLines = 2,
                        centerWrappedLabel = true,
                        modifier = Modifier.weight(1f).testTag("termux-launch-confirm-btn"),
                        onClick = {
                            val latest = validatedLoopbackOrigin()
                            if (latest == null || latest.origin.toString() != confirmOriginRaw) {
                                pendingConfirmAction = null
                                pendingConfirmOrigin = null
                                onStatusError(resources.getString(R.string.termux_launch_scope_mismatch_origin))
                                return@HermesButton
                            }
                            pendingConfirmAction = null
                            pendingConfirmOrigin = null
                            capability = inspectTermuxRunCommandCapability(context)
                            dashboard.runCompanionTermuxGatewayAction(
                                action = confirmAction,
                                rawUrl = latest.origin.toString(),
                            )
                        },
                    )
                }
            }
        }
    }
    dashboard.companionTermuxLaunchResult?.let { result ->
        val (message, tone) = localizedTermuxLaunchResult(result, resources)
        SettingsNoticeCard(
            text = message,
            modifier =
                Modifier
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("termux-launch-result-notice"),
            tone = tone,
        )
    }
}
