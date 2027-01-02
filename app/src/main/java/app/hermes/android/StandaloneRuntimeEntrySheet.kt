package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun localizedStandaloneStartFailure(
    reason: String,
    resources: Resources,
): String =
    resources.getString(
        when (reason) {
            StandaloneRuntimeStartFailure.REASON_NOT_OPTED_IN -> R.string.standalone_runtime_error_not_opted_in
            StandaloneRuntimeStartFailure.REASON_RUNTIME_NOT_INSTALLED -> R.string.standalone_runtime_error_not_installed
            StandaloneRuntimeStartFailure.REASON_SIGNATURE_UNTRUSTED -> R.string.standalone_runtime_error_signature_untrusted
            StandaloneRuntimeStartFailure.REASON_NO_API_KEY_PROVIDER -> R.string.standalone_runtime_error_no_api_key
            StandaloneRuntimeStartFailure.REASON_OAUTH_ONLY_UNSUPPORTED -> R.string.standalone_runtime_error_oauth_only
            StandaloneRuntimeStartFailure.REASON_CONNECT_FAILED -> R.string.standalone_runtime_error_connect_failed
            StandaloneRuntimeStartFailure.REASON_STALE_SESSION -> R.string.standalone_runtime_error_session_changed
            else -> R.string.standalone_runtime_error_start_failed
        },
    )

private fun standaloneRuntimeStatusRes(status: StandaloneRuntimeStatus): Int =
    when {
        status.active -> R.string.standalone_runtime_status_active
        !status.packageInstalled -> R.string.standalone_runtime_status_missing
        !status.signatureTrusted -> R.string.standalone_runtime_status_untrusted
        !status.optInEnabled -> R.string.standalone_runtime_status_disabled
        else -> R.string.standalone_runtime_status_ready
    }

@Composable
internal fun StandaloneRuntimeSettingsRow(
    dashboard: DashboardSessions,
    index: Int = 2,
    count: Int = 4,
) {
    val launcher = StandaloneRuntimeLaunchers.current() ?: return
    val context = LocalContext.current
    var open by rememberSaveable { mutableStateOf(false) }
    var status by remember { mutableStateOf(launcher.status(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        status = launcher.status(context)
    }
    val statusText = stringResource(standaloneRuntimeStatusRes(status))
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = count)
                .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        HermesListRow(
            title = stringResource(R.string.standalone_runtime_entry_title),
            subtitle = "$statusText · ${stringResource(R.string.standalone_runtime_entry_subtitle)}",
            icon = AppIconName.Shield,
            modifier = Modifier.testTag("settings-standalone-runtime"),
            trailingContent = {
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 16.dp,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
            onClick = {
                status = launcher.status(context)
                open = true
            },
        )
    }
    if (open) {
        StandaloneRuntimeEntrySheet(
            dashboard = dashboard,
            launcher = launcher,
            onDismiss = {
                open = false
                status = launcher.status(context)
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StandaloneRuntimeEntrySheet(
    dashboard: DashboardSessions,
    launcher: StandaloneRuntimeLauncher,
    onDismiss: () -> Unit,
    alreadyInProviderSetup: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalHermesLocale.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(launcher.status(context)) }
    var busy by remember { mutableStateOf(false) }
    var phase by remember { mutableStateOf<PhoneStartupPhase?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val isStandaloneDashboardActive =
        dashboard.account
            ?.api
            ?.phone
            ?.binding
            ?.isStandaloneRuntime == true

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        status = launcher.status(context)
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState =
            rememberModalBottomSheetState(
                skipPartiallyExpanded = true,
                confirmValueChange = { !busy },
            ),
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
                text = stringResource(R.string.standalone_runtime_entry_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
            Text(
                text = stringResource(R.string.standalone_runtime_entry_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.standalone_runtime_opt_in_label),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f).padding(end = 12.dp),
                )
                Switch(
                    checked = status.optInEnabled,
                    enabled = !busy,
                    onCheckedChange = { checked ->
                        if (!checked && isStandaloneDashboardActive) {
                            dashboard.leavePhone(false)
                        }
                        launcher.setOptIn(context, checked)
                        errorText = null
                        status = launcher.status(context)
                    },
                    modifier = Modifier.testTag("standalone-runtime-opt-in-switch"),
                )
            }
            Text(
                text = stringResource(R.string.standalone_runtime_opt_in_hint),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
            SettingsNoticeCard(
                text = stringResource(R.string.standalone_runtime_isolation_notice),
                modifier = Modifier.testTag("standalone-runtime-isolation-notice"),
                tone = HermesBadgeTone.Neutral,
            )
            val (pkgText, pkgTone) =
                when {
                    !status.packageInstalled ->
                        stringResource(R.string.standalone_runtime_pkg_missing) to HermesBadgeTone.Warning
                    !status.signatureTrusted ->
                        stringResource(R.string.standalone_runtime_pkg_untrusted) to HermesBadgeTone.Danger
                    else ->
                        stringResource(R.string.standalone_runtime_pkg_trusted) to HermesBadgeTone.Success
                }
            SettingsNoticeCard(
                text = pkgText,
                modifier = Modifier.testTag("standalone-runtime-pkg-status"),
                tone = pkgTone,
            )
            val (providerText, providerTone) =
                when {
                    status.hasApiKeyProvider ->
                        stringResource(R.string.standalone_runtime_provider_ready) to HermesBadgeTone.Success
                    status.oauthOnlyProviders ->
                        stringResource(R.string.standalone_runtime_provider_oauth_only) to HermesBadgeTone.Warning
                    else ->
                        stringResource(R.string.standalone_runtime_provider_missing) to HermesBadgeTone.Warning
                }
            SettingsNoticeCard(
                text = providerText,
                modifier = Modifier.testTag("standalone-runtime-provider-status"),
                tone = providerTone,
            )
            errorText?.let { msg ->
                SettingsNoticeCard(
                    text = msg,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    tone = HermesBadgeTone.Danger,
                )
            }
            HermesButton(
                text =
                    if (busy) {
                        phase?.label(locale) ?: stringResource(R.string.standalone_runtime_starting)
                    } else {
                        stringResource(R.string.standalone_runtime_start_btn)
                    },
                enabled =
                    !busy &&
                        status.optInEnabled &&
                        status.packageInstalled &&
                        status.signatureTrusted &&
                        status.hasApiKeyProvider &&
                        !status.active,
                modifier = Modifier.fillMaxWidth().testTag("standalone-runtime-start-btn"),
                onClick = {
                    busy = true
                    phase = null
                    errorText = null
                    val capturedSource = dashboard.account
                    val capturedAccountGen = dashboard.currentAccountGeneration()
                    val capturedOptInGen = launcher.currentOptInGeneration()
                    scope.launch {
                        var entered = false
                        var openedAccess: PhoneAccess? = null
                        try {
                            val access =
                                launcher.startAndOpenAccess(
                                    context = context,
                                    expectedOptInGeneration = capturedOptInGen,
                                ) { nextPhase ->
                                    phase = nextPhase
                                }
                            openedAccess = access
                            phase = PhoneStartupPhase.VERIFY
                            val currentStatus = launcher.status(context)
                            if (dashboard.account !== capturedSource ||
                                dashboard.currentAccountGeneration() != capturedAccountGen ||
                                !currentStatus.optInEnabled ||
                                launcher.currentOptInGeneration() != capturedOptInGen
                            ) {
                                throw StandaloneRuntimeStartFailure(StandaloneRuntimeStartFailure.REASON_STALE_SESSION)
                            }
                            dashboard.enterPhone(
                                access = access,
                                source = capturedSource,
                                expectedAccountGeneration = capturedAccountGen,
                                stillAuthorized = {
                                    launcher.status(context).optInEnabled &&
                                        launcher.currentOptInGeneration() == capturedOptInGen
                                },
                            )
                            entered = true
                            status = launcher.status(context)
                            onDismiss()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: StandaloneRuntimeStartFailure) {
                            errorText = localizedStandaloneStartFailure(failure.reason, resources)
                            status = launcher.status(context)
                        } catch (issue: GatewayIssue) {
                            errorText =
                                resources.getString(
                                    if (issue.reason == "changed") {
                                        R.string.standalone_runtime_error_session_changed
                                    } else {
                                        R.string.standalone_runtime_error_start_failed
                                    },
                                )
                            status = launcher.status(context)
                        } catch (_: Exception) {
                            errorText = resources.getString(R.string.standalone_runtime_error_start_failed)
                            status = launcher.status(context)
                        } finally {
                            if (!entered && openedAccess != null) {
                                launcher.stopSessionForAccess(context, openedAccess)
                            }
                            phase = null
                            busy = false
                        }
                    }
                },
            )
            if (status.active || isStandaloneDashboardActive) {
                HermesButton(
                    text = stringResource(R.string.standalone_runtime_stop_btn),
                    style = HermesButtonStyle.Danger,
                    destructive = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("standalone-runtime-stop-btn"),
                    onClick = {
                        if (isStandaloneDashboardActive) {
                            dashboard.leavePhone(false)
                        }
                        launcher.stopActive(context)
                        errorText = null
                        status = launcher.status(context)
                    },
                )
            }
            if (!status.hasApiKeyProvider) {
                HermesButton(
                    text = stringResource(R.string.standalone_runtime_open_provider_setup),
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("standalone-runtime-provider-setup-btn"),
                    onClick = {
                        onDismiss()
                        if (!alreadyInProviderSetup) {
                            dashboard.showPhone()
                        }
                    },
                )
            }
            Text(
                text = stringResource(R.string.standalone_runtime_tech_details),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.testTag("standalone-runtime-tech-details"),
            )
        }
    }
}
