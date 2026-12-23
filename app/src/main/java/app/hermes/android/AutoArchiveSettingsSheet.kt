package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Reusable settings panel for Section E — Auto-Archive Policy.
 * Supports presets (1, 3, 7, 14, 30, 90 days), preserves any existing custom server value,
 * enforces pinned-session exemption, previews eligible inactive sessions, and syncs shared config.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutoArchiveSettingsSection(
    uiState: AutoArchiveUiState,
    onUpdate: (enabled: Boolean, inactiveDays: Int) -> Unit,
    modifier: Modifier = Modifier,
    previewSessions: List<DirectorySession> = emptyList(),
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    onRetryRefresh: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val policy = uiState.policy
    val editable =
        !uiState.saving &&
            !uiState.loading &&
            !uiState.readOnly &&
            !uiState.unsupported &&
            uiState.error == null &&
            policy.source == AutoArchiveConfigSource.ServerShared
    val options = remember(policy) { policy.selectableDaysOptions() }
    val preview =
        remember(policy, previewSessions, nowEpochSec) {
            if (previewSessions.isEmpty()) null else policy.previewEligibleSessions(previewSessions, nowEpochSec)
        }
    var customDialogOpen by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SettingsSectionHeader("自动归档")
            val badgeText =
                when {
                    uiState.saving -> "正在同步…"
                    uiState.loading -> "核对中…"
                    uiState.unsupported -> "服务未提供"
                    uiState.readOnly -> "只读"
                    uiState.error != null -> "尚未核对"
                    policy.source == AutoArchiveConfigSource.Default -> "等待读取"
                    policy.source == AutoArchiveConfigSource.ServerShared -> "与桌面端共用"
                    else -> "本地缓存"
                }
            HermesTonalBadge(
                text = badgeText,
                tone =
                    when {
                        uiState.readOnly || uiState.unsupported || uiState.error != null -> HermesBadgeTone.Warning
                        policy.source == AutoArchiveConfigSource.ServerShared -> HermesBadgeTone.Success
                        else -> HermesBadgeTone.Neutral
                    },
                tabular = false,
            )
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ProfileSettingSwitch(
                title = "按不活跃时间自动归档",
                supporting = "服务器会将不活跃的对话移入「已归档」。不会删除记录。",
                checked = policy.enabled,
                enabled = editable,
                onCheckedChange = { checked -> onUpdate(checked, policy.inactiveDays) },
            )

            Text(
                text = "不活跃天数",
                style = MaterialTheme.typography.labelLarge,
                color = scheme.onSurface,
            )

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (days in options) {
                    val isCustom = days !in AUTO_ARCHIVE_PRESET_DAYS
                    HermesFilterChip(
                        label = if (isCustom) "$days 天（自定义）" else "$days 天",
                        selected = policy.inactiveDays == days,
                        enabled = editable,
                        onClick = { onUpdate(policy.enabled, days) },
                    )
                }
                HermesFilterChip(
                    label = "自定义…",
                    selected = false,
                    enabled = editable,
                    onClick = { customDialogOpen = true },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppIcon(AppIconName.Pin, size = 16.dp, tint = scheme.primary)
                Text(
                    text = "已置顶的对话不归档。以下估算只计入已载入的对话，实际范围由服务器决定。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }

            if (preview != null) {
                val summary =
                    buildString {
                        if (preview.eligibleCount > 0) {
                            append("当前有 ${preview.eligibleCount} 个会话已超过 ${policy.inactiveDays} 天未活动")
                        } else {
                            append("当前没有超过 ${policy.inactiveDays} 天未活动的普通会话")
                        }
                        if (preview.pinnedExemptCount > 0) {
                            append(" · ${preview.pinnedExemptCount} 个已置顶")
                        }
                        if (preview.runningExemptCount > 0) {
                            append(" · ${preview.runningExemptCount} 个运行中未计入估算")
                        }
                    }
                SettingsNoticeCard(
                    text = summary,
                    tone = if (policy.enabled && preview.eligibleCount > 0) HermesBadgeTone.Primary else HermesBadgeTone.Neutral,
                )
            }

            if (!uiState.error.isNullOrBlank()) {
                SettingsNoticeCard(text = uiState.error, tone = HermesBadgeTone.Danger)
                if (onRetryRefresh != null && !uiState.loading && !uiState.saving) {
                    TextButton(onClick = onRetryRefresh) {
                        Text("重新读取")
                    }
                }
            }
        }
    }

    if (customDialogOpen && editable) {
        CustomAutoArchiveDaysDialog(
            initialDays = policy.inactiveDays,
            onConfirm = { customDays ->
                customDialogOpen = false
                onUpdate(policy.enabled, customDays)
            },
            onDismiss = { customDialogOpen = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutoArchiveSettingsSheet(
    uiState: AutoArchiveUiState,
    targetLabel: String,
    onUpdate: (enabled: Boolean, inactiveDays: Int) -> Unit,
    onDismiss: () -> Unit,
    previewSessions: List<DirectorySession> = emptyList(),
    nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    onRetryRefresh: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainer,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(targetLabel, style = MaterialTheme.typography.titleMedium)
            AutoArchiveSettingsSection(
                uiState = uiState,
                onUpdate = onUpdate,
                previewSessions = previewSessions,
                nowEpochSec = nowEpochSec,
                onRetryRefresh = onRetryRefresh,
            )
            HermesButton(
                text = if (uiState.saving) "关闭并稍后核对" else "完成",
                style = HermesButtonStyle.Tonal,
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun CustomAutoArchiveDaysDialog(
    initialDays: Int,
    onConfirm: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var input by remember(initialDays) { mutableStateOf(initialDays.toString()) }
    val parsed = input.trim().toIntOrNull()
    val valid = parsed != null && parsed in 1..MAX_CUSTOM_AUTO_ARCHIVE_DAYS

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "自定义自动归档天数",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "输入 1 到 $MAX_CUSTOM_AUTO_ARCHIVE_DAYS 之间的整数。其他客户端也会使用这个设置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { next ->
                        if (next.length <= 4 && next.all(Char::isDigit)) input = next
                    },
                    label = { Text("天数") },
                    suffix = { Text("天") },
                    singleLine = true,
                    isError = input.isNotEmpty() && !valid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("auto-archive-custom-days"),
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
        confirmButton = {
            TextButton(
                enabled = valid,
                onClick = { parsed?.let(onConfirm) },
            ) {
                Text("保存")
            }
        },
    )
}
