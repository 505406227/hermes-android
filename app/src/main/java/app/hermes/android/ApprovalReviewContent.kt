package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular

internal const val APPROVAL_UNSPECIFIED = "未提供"

internal data class ApprovalReviewContext(
    val botName: String? = null,
    val botProfile: String? = null,
    val sessionLabel: String? = null,
    val sessionId: String? = null,
    val contract: NativeChatContract? = null,
    val countdownText: String? = null,
)

internal val LocalApprovalReviewContext = compositionLocalOf<ApprovalReviewContext?> { null }

internal enum class ApprovalExpansionScope {
    Session,
    Always,
}

internal data class ApprovalReviewFact(
    val label: String,
    val value: String,
    val monospace: Boolean = false,
)

internal data class ApprovalReviewModel(
    val title: String,
    val contextFacts: List<ApprovalReviewFact>,
    val scopeFacts: List<ApprovalReviewFact>,
    val commandText: String,
    val summaryText: String,
    val missingAction: Boolean,
)

internal fun buildApprovalReviewModel(
    part: Part.Approval,
    resolvedDevice: ToolDevice?,
    context: ApprovalReviewContext? = null,
): ApprovalReviewModel {
    val normalizedKind = part.kind?.trim()?.lowercase()
    val title =
        when {
            part.edit != null || part.editUnavailable -> "文件修改审批"
            normalizedKind == "access" -> "目录访问审批"
            normalizedKind == "network" -> "网络访问审批"
            normalizedKind == "command" -> "命令执行审批"
            else -> "操作审批"
        }

    val contextFacts =
        if (context == null) {
            emptyList()
        } else {
            val bot =
                context.botName?.trim()?.takeIf(String::isNotEmpty)
                    ?: context.botProfile?.trim()?.takeIf(String::isNotEmpty)
                    ?: APPROVAL_UNSPECIFIED
            val sessionDisplay = context.sessionLabel?.trim()?.takeIf(String::isNotEmpty)
            val sessionId = context.sessionId?.trim()?.takeIf(String::isNotEmpty)
            val session = sessionDisplay ?: sessionId ?: APPROVAL_UNSPECIFIED
            listOf(
                ApprovalReviewFact("Bot", redactApprovalCredentials(bot)),
                ApprovalReviewFact(
                    label = "会话",
                    value = redactApprovalCredentials(session),
                    monospace = sessionDisplay == null && sessionId != null,
                ),
            )
        }

    val safePath =
        part.path
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let(::redactApprovalCredentials)
    val safeHost =
        part.host
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let(::sanitizeApprovalHost)
    val scopeFacts =
        buildList {
            when {
                part.edit != null -> {
                    val files =
                        part.edit.paths
                            .ifEmpty {
                                part.edit.path
                                    .split(',')
                                    .map(String::trim)
                                    .filter(String::isNotEmpty)
                            }.distinct()
                    add(
                        ApprovalReviewFact(
                            label = "目标文件",
                            value = files.joinToString("、").ifBlank { APPROVAL_UNSPECIFIED },
                            monospace = files.isNotEmpty(),
                        ),
                    )
                }
                part.editUnavailable -> {
                    add(ApprovalReviewFact("目标文件", "未提供（预览不完整）"))
                }
                else -> {
                    if (safePath != null) {
                        add(ApprovalReviewFact("路径", safePath, monospace = true))
                    } else if (normalizedKind == "access") {
                        add(ApprovalReviewFact("路径", APPROVAL_UNSPECIFIED))
                    }
                    if (safeHost != null) {
                        add(ApprovalReviewFact("目标主机", safeHost, monospace = true))
                    } else if (normalizedKind == "network") {
                        add(ApprovalReviewFact("目标主机", APPROVAL_UNSPECIFIED))
                    }
                    if (safePath == null &&
                        safeHost == null &&
                        resolvedDevice == null &&
                        normalizedKind != "access" &&
                        normalizedKind != "network"
                    ) {
                        add(ApprovalReviewFact("目标", APPROVAL_UNSPECIFIED))
                    }
                }
            }
        }

    val commandText =
        if (part.edit == null && !part.editUnavailable && part.command.isNotBlank()) {
            redactApprovalCredentials(part.command)
        } else {
            ""
        }

    val rawSummary =
        when {
            part.edit != null -> part.safeSummary()
            part.editUnavailable -> ""
            else -> redactApprovalCredentials(part.description)
        }
    val summaryText =
        if (rawSummary.isNotBlank() && rawSummary.trim() != commandText.trim()) {
            rawSummary
        } else {
            ""
        }

    val missingAction =
        part.edit == null &&
            !part.editUnavailable &&
            commandText.isBlank() &&
            safePath == null &&
            safeHost == null

    return ApprovalReviewModel(
        title = title,
        contextFacts = contextFacts,
        scopeFacts = scopeFacts,
        commandText = commandText,
        summaryText = summaryText,
        missingAction = missingAction,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApprovalReviewHeader(
    p: Palette,
    title: String,
    countdownText: String?,
    target: ToolDevice?,
    sandboxBadges: List<Pair<String, HermesBadgeTone>>,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesIconGlyph(
                    icon = HermesIcon.Shield,
                    contentDescription = null,
                    size = 16.dp,
                    tint = semantic.warning,
                )
                Text(
                    text = title,
                    color = scheme.onSurface,
                    style = typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            if (!countdownText.isNullOrBlank()) {
                Box(
                    modifier =
                        Modifier
                            .clip(CircleShape)
                            .background(scheme.surfaceContainerHigh, CircleShape)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = countdownText,
                        color = scheme.onSurfaceVariant,
                        style = typography.labelSmall.tabular(),
                    )
                }
            }
        }
        if (target != null || sandboxBadges.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                DeviceBadge(p, target)
                sandboxBadges.forEach { (label, tone) ->
                    HermesTonalBadge(text = label, tone = tone, tabular = false)
                }
            }
        }
    }
}

@Composable
internal fun ApprovalFactList(
    facts: List<ApprovalReviewFact>,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    if (facts.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stackVertically = LocalDensity.current.fontScale >= 1.25f || compact

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        facts.forEach { fact ->
            val valueStyle = if (fact.monospace) HermesCodeTextStyle else typography.bodySmall
            val valueColor =
                if (fact.value == APPROVAL_UNSPECIFIED || fact.value.startsWith("未提供")) {
                    scheme.onSurfaceVariant
                } else {
                    scheme.onSurface
                }
            if (stackVertically || fact.monospace) {
                Column(
                    modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        text = fact.label,
                        color = scheme.onSurfaceVariant,
                        style = typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = fact.value,
                        color = valueColor,
                        style = valueStyle,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = "${fact.label}：",
                        color = scheme.onSurfaceVariant,
                        style = typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = fact.value,
                        color = valueColor,
                        style = valueStyle,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ApprovalCommandPreview(
    label: String,
    command: String,
    compact: Boolean,
    testTag: String,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val longCommand = command.length > 140 || command.count { it == '\n' } >= 4
    var expanded by remember(command) { mutableStateOf(false) }
    val cmdShape = RoundedCornerShape(12.dp)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                color = scheme.onSurfaceVariant,
                style = typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (longCommand) {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.heightIn(min = HandTarget),
                ) {
                    Text(
                        text = if (expanded) "收起" else "展开完整内容",
                        style = typography.labelMedium,
                    )
                }
            }
        }
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (expanded) {
                            Modifier
                        } else {
                            Modifier
                                .heightIn(max = if (compact) 116.dp else 156.dp)
                                .verticalScroll(rememberScrollState())
                        },
                    ).clip(cmdShape)
                    .background(scheme.surfaceContainerHigh, cmdShape)
                    .padding(if (compact) 8.dp else 10.dp)
                    .testTag(testTag),
        ) {
            Text(
                text = command,
                color = scheme.onSurface,
                style = HermesCodeTextStyle,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun ApprovalDecisionButtons(
    hasDeny: Boolean,
    hasOnce: Boolean,
    hasSession: Boolean,
    hasAlways: Boolean,
    enabled: Boolean,
    denyEnabled: Boolean,
    onDeny: () -> Unit,
    onOnce: () -> Unit,
    onExpand: (ApprovalExpansionScope) -> Unit,
) {
    val semantic = LocalHermesSemanticColors.current
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale

    if (hasDeny || hasOnce) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackButtons = fontScale >= 1.8f || (fontScale >= 1.45f && maxWidth < 260.dp)
            if (stackButtons) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (hasDeny) {
                        HermesButton(
                            text = "拒绝",
                            style = HermesButtonStyle.Tonal,
                            enabled = enabled && denyEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDeny()
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                    if (hasOnce) {
                        HermesButton(
                            text = "允许一次",
                            style = HermesButtonStyle.Primary,
                            enabled = enabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onOnce()
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasDeny) {
                        HermesButton(
                            text = "拒绝",
                            style = HermesButtonStyle.Tonal,
                            enabled = enabled && denyEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDeny()
                            },
                            modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                    if (hasOnce) {
                        HermesButton(
                            text = "允许一次",
                            style = HermesButtonStyle.Primary,
                            enabled = enabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onOnce()
                            },
                            modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                }
            }
        }
    }

    if ((hasSession || hasAlways) && enabled) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (hasSession) {
                TextButton(
                    onClick = { onExpand(ApprovalExpansionScope.Session) },
                    modifier = Modifier.heightIn(min = HandTarget),
                ) {
                    Text("本会话允许同类操作…")
                }
            }
            if (hasAlways) {
                TextButton(
                    onClick = { onExpand(ApprovalExpansionScope.Always) },
                    modifier = Modifier.heightIn(min = HandTarget),
                ) {
                    Text("始终允许…", color = semantic.danger)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ApprovalExpansionConfirmPanel(
    scope: ApprovalExpansionScope,
    part: Part.Approval,
    model: ApprovalReviewModel,
    compact: Boolean,
    enabled: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    BackHandler(enabled = true, onBack = onCancel)
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale
    val isPermanent = scope == ApprovalExpansionScope.Always
    val panelShape = RoundedCornerShape(14.dp)
    val containerColor = if (isPermanent) semantic.dangerContainer else semantic.warningContainer
    val onContainerColor = if (isPermanent) semantic.onDangerContainer else semantic.onWarningContainer
    val accentBorder = if (isPermanent) semantic.danger else semantic.warning

    val affectedFacts =
        remember(scope, part, model) {
            buildList {
                add(
                    ApprovalReviewFact(
                        label = "授权范围",
                        value = if (isPermanent) "所有后续会话（永久规则）" else "当前会话同类操作",
                    ),
                )
                addAll(model.contextFacts)
                part.toolName?.takeIf(String::isNotBlank)?.let {
                    add(ApprovalReviewFact("工具", redactApprovalCredentials(it), monospace = true))
                }
                part.access?.takeIf(String::isNotBlank)?.let { access ->
                    val label =
                        when (access.lowercase()) {
                            "read" -> "只读"
                            "read_write" -> "读写"
                            else -> access
                        }
                    add(ApprovalReviewFact("权限", label))
                }
                part.risk?.takeIf(String::isNotBlank)?.let {
                    add(ApprovalReviewFact("风险", redactApprovalCredentials(it)))
                }
                addAll(model.scopeFacts)
            }
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(panelShape)
                .background(containerColor, panelShape)
                .border(1.dp, accentBorder.copy(alpha = 0.7f), panelShape)
                .padding(if (compact) 10.dp else 12.dp)
                .testTag(if (isPermanent) "approval-confirm-always" else "approval-confirm-session"),
        verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp),
    ) {
        Text(
            text = if (isPermanent) "高风险：确认永久允许此规则" else "确认本会话允许同类操作",
            color = onContainerColor,
            style = typography.titleSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text =
                if (isPermanent) {
                    "确认后将保存永久规则，Hermes 在后续所有会话中执行同类操作都将不再逐次询问，直到你在审批设置中手动撤销。"
                } else {
                    "允许后，Hermes 在本会话中执行同类操作时将不再询问。设备操作按动作和前台或后台执行方式区分，可能涉及本会话中的其他设备。"
                },
            color = onContainerColor,
            style = typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(12.dp))
                    .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "本次扩大授权将影响以下内容",
                color = scheme.onSurfaceVariant,
                style = typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            ApprovalFactList(facts = affectedFacts, compact = compact)
            if (model.commandText.isNotBlank()) {
                ApprovalCommandPreview(
                    label = "完整操作（请核对末尾）",
                    command = model.commandText,
                    compact = compact,
                    testTag = "approval-confirm-command",
                )
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackButtons = fontScale >= 1.75f || (fontScale >= 1.4f && maxWidth < 260.dp)
            val confirmLabel = if (isPermanent) "确认始终允许" else "本会话允许"
            val confirmStyle = if (isPermanent) HermesButtonStyle.Danger else HermesButtonStyle.Primary
            val triggerConfirm = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onConfirm()
            }
            if (stackButtons) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        style = HermesButtonStyle.Tonal,
                        enabled = true,
                        onClick = onCancel,
                        modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                        maxLines = Int.MAX_VALUE,
                    )
                    HermesButton(
                        text = confirmLabel,
                        style = confirmStyle,
                        enabled = enabled,
                        onClick = triggerConfirm,
                        modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                        maxLines = Int.MAX_VALUE,
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesButton(
                        text = "取消",
                        style = HermesButtonStyle.Tonal,
                        enabled = true,
                        onClick = onCancel,
                        modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                        maxLines = Int.MAX_VALUE,
                    )
                    HermesButton(
                        text = confirmLabel,
                        style = confirmStyle,
                        enabled = enabled,
                        onClick = triggerConfirm,
                        modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                        maxLines = Int.MAX_VALUE,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ApprovalStatusText(
    text: String,
    isError: Boolean = false,
) {
    val semantic = LocalHermesSemanticColors.current
    Text(
        text = text,
        color = if (isError) semantic.danger else semantic.warning,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}
