package app.hermes.android

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlin.math.abs

private val KEEP_AWAKE_LEASE_OPTIONS_MS: List<Long> =
    listOf(
        15L * 60_000L,
        30L * 60_000L,
        60L * 60_000L,
        2L * 3_600_000L,
    )

private val KEEP_AWAKE_BATTERY_OPTIONS_PERCENT: List<Int> = listOf(15, 20, 30)

internal enum class RemoteHostKeepAwakeNoticeKind {
    LOCAL_PHONE,
    UNSUPPORTED_REMOTE,
    SUPPORTED_REMOTE,
}

internal fun resolveRemoteHostKeepAwakeKind(
    isLocalPhoneServer: Boolean,
    remoteHost: RemoteHostKeepAwakeState,
): RemoteHostKeepAwakeNoticeKind =
    when {
        isLocalPhoneServer -> RemoteHostKeepAwakeNoticeKind.LOCAL_PHONE
        remoteHost.supported -> RemoteHostKeepAwakeNoticeKind.SUPPORTED_REMOTE
        else -> RemoteHostKeepAwakeNoticeKind.UNSUPPORTED_REMOTE
    }

@StringRes
internal fun resolvePhoneKeepAwakeStatusRes(state: PhoneKeepAwakeState): Int =
    when {
        state.cpuWakeLockHeld -> R.string.parity_keep_awake_status_cpu
        state.keepScreenOnFlag -> R.string.parity_keep_awake_status_screen
        state.batteryGuardBlocked -> R.string.parity_keep_awake_status_blocked
        state.policy.mode != PhoneKeepAwakeMode.OFF -> R.string.parity_keep_awake_status_armed
        else -> R.string.parity_keep_awake_status_idle
    }

@StringRes
internal fun keepAwakeReleaseReasonRes(reason: KeepAwakeReleaseReason): Int =
    when (reason) {
        KeepAwakeReleaseReason.USER_DISABLED -> R.string.parity_keep_awake_reason_disabled
        KeepAwakeReleaseReason.RUN_FINISHED_OR_STOPPED -> R.string.parity_keep_awake_reason_finished
        KeepAwakeReleaseReason.REVOKED_OR_SIGNED_OUT -> R.string.parity_keep_awake_reason_revoked
        KeepAwakeReleaseReason.POWER_SAVE_MODE -> R.string.parity_keep_awake_reason_power_save
        KeepAwakeReleaseReason.LOW_BATTERY -> R.string.parity_keep_awake_reason_low_battery
        KeepAwakeReleaseReason.LEASE_EXPIRED -> R.string.parity_keep_awake_reason_expired
    }

@Composable
internal fun KeepAwakeSettings(
    controller: KeepAwakeController?,
    policyStore: KeepAwakePolicyStore?,
    isLocalPhoneServer: Boolean,
) {
    if (controller == null) return
    val combined by controller.state.collectAsState()
    val phone = combined.phone
    val policy = phone.policy

    fun applyPolicy(next: PhoneKeepAwakePolicy) {
        val safe = next.sanitized()
        policyStore?.save(safe)
        controller.updatePhonePolicy(safe)
    }

    val leaseLabels =
        listOf(
            stringResource(R.string.parity_keep_awake_lease_15m),
            stringResource(R.string.parity_keep_awake_lease_30m),
            stringResource(R.string.parity_keep_awake_lease_60m),
            stringResource(R.string.parity_keep_awake_lease_2h),
        )
    val selectedLeaseMs =
        KEEP_AWAKE_LEASE_OPTIONS_MS.minByOrNull { abs(it - policy.boundedLeaseMs) }
            ?: PhoneKeepAwakePolicy.DEFAULT_MAX_LEASE_MS
    val selectedBatteryPercent =
        KEEP_AWAKE_BATTERY_OPTIONS_PERCENT.minByOrNull { abs(it - policy.minBatteryPercent) }
            ?: PhoneKeepAwakePolicy.DEFAULT_MIN_BATTERY_PERCENT

    SettingsSectionHeader(stringResource(R.string.parity_keep_awake_section))
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.parity_keep_awake_mode_label),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Column(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            KeepAwakeModeRow(
                title = stringResource(R.string.parity_keep_awake_mode_off),
                supporting = null,
                selected = policy.mode == PhoneKeepAwakeMode.OFF,
                onClick = { applyPolicy(policy.copy(mode = PhoneKeepAwakeMode.OFF)) },
            )
            KeepAwakeModeRow(
                title = stringResource(R.string.parity_keep_awake_mode_screen),
                supporting = stringResource(R.string.parity_keep_awake_mode_screen_hint),
                selected = policy.mode == PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE,
                onClick = { applyPolicy(policy.copy(mode = PhoneKeepAwakeMode.SCREEN_WHILE_VISIBLE)) },
            )
            KeepAwakeModeRow(
                title = stringResource(R.string.parity_keep_awake_mode_cpu),
                supporting = stringResource(R.string.parity_keep_awake_mode_cpu_hint),
                selected = policy.mode == PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING,
                onClick = { applyPolicy(policy.copy(mode = PhoneKeepAwakeMode.CPU_PARTIAL_WHILE_RUNNING)) },
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.parity_keep_awake_lease_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            SettingsChoiceLine(
                items = KEEP_AWAKE_LEASE_OPTIONS_MS,
                current = selectedLeaseMs,
                title = { ms -> leaseLabels[KEEP_AWAKE_LEASE_OPTIONS_MS.indexOf(ms)] },
                select = { ms -> applyPolicy(policy.copy(maxLeaseDurationMs = ms)) },
            )
        }

        ProfileSettingSwitch(
            title = stringResource(R.string.parity_keep_awake_power_save_label),
            checked = policy.releaseOnPowerSave,
            onCheckedChange = { checked -> applyPolicy(policy.copy(releaseOnPowerSave = checked)) },
        )

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = stringResource(R.string.parity_keep_awake_battery_label),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            SettingsChoiceLine(
                items = KEEP_AWAKE_BATTERY_OPTIONS_PERCENT,
                current = selectedBatteryPercent,
                title = { percent -> "$percent%" },
                select = { percent -> applyPolicy(policy.copy(minBatteryPercent = percent)) },
            )
            Text(
                text = stringResource(R.string.parity_keep_awake_battery_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        val statusText = stringResource(resolvePhoneKeepAwakeStatusRes(phone))
        val releaseReasonText =
            phone.lastReleaseReason?.let { reason ->
                stringResource(
                    R.string.parity_keep_awake_last_release,
                    stringResource(keepAwakeReleaseReasonRes(reason)),
                )
            }
        val statusSummary =
            buildString {
                append(stringResource(R.string.parity_keep_awake_status_label))
                append(": ")
                append(statusText)
                if (releaseReasonText != null) {
                    append('\n')
                    append(releaseReasonText)
                }
            }
        if (phone.batteryGuardBlocked) {
            SettingsNoticeCard(
                text = statusSummary,
                tone = HermesBadgeTone.Warning,
            )
        } else {
            Text(
                text = statusSummary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    RemoteHostKeepAwakeStatusCard(
        isLocalPhoneServer = isLocalPhoneServer,
        remoteHost = combined.remoteHost,
    )
}

@Composable
private fun KeepAwakeModeRow(
    title: String,
    supporting: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = onClick,
                )
                .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(
            selected = selected,
            onClick = null,
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!supporting.isNullOrBlank()) {
                Text(
                    text = supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RemoteHostKeepAwakeStatusCard(
    isLocalPhoneServer: Boolean,
    remoteHost: RemoteHostKeepAwakeState,
) {
    val kind = resolveRemoteHostKeepAwakeKind(isLocalPhoneServer, remoteHost)
    val body =
        when (kind) {
            RemoteHostKeepAwakeNoticeKind.LOCAL_PHONE ->
                stringResource(R.string.parity_keep_awake_remote_local)
            RemoteHostKeepAwakeNoticeKind.UNSUPPORTED_REMOTE ->
                stringResource(R.string.parity_keep_awake_remote_unsupported)
            RemoteHostKeepAwakeNoticeKind.SUPPORTED_REMOTE ->
                if (remoteHost.active) {
                    stringResource(R.string.parity_keep_awake_remote_supported_active)
                } else {
                    stringResource(R.string.parity_keep_awake_remote_supported_idle)
                }
        }
    val text =
        if (!isLocalPhoneServer && remoteHost.hostLabel.isNotBlank()) {
            stringResource(R.string.parity_keep_awake_remote_host_prefix, remoteHost.hostLabel) + "\n" + body
        } else {
            body
        }
    SettingsSectionHeader(stringResource(R.string.parity_keep_awake_remote_section))
    SettingsNoticeCard(
        text = text,
        tone = HermesBadgeTone.Neutral,
    )
}
