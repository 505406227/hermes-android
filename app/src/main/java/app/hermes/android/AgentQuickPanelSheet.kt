package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class AgentQuickStatus(
    val label: String,
    val tone: HermesBadgeTone,
) {
    IDLE("暂无运行记录", HermesBadgeTone.Neutral),
    WORKING("执行中", HermesBadgeTone.Primary),
    WAITING_ATTENTION("待确认", HermesBadgeTone.Warning),
    OFFLINE("离线", HermesBadgeTone.Neutral),
    ERROR("异常", HermesBadgeTone.Danger),
    HIDDEN("已隐藏", HermesBadgeTone.Secondary),
}

@Immutable
internal data class AgentQuickTaskSummary(
    val id: String,
    val title: String,
    val stageLabel: String,
    val needsAttention: Boolean = false,
    val source: CommandCenterItem? = null,
)

@Immutable
internal data class AgentQuickPanelModel(
    val profileId: String,
    val displayName: String,
    val description: String = "",
    val model: String = "",
    val provider: String = "",
    val modelKnown: Boolean = true,
    val status: AgentQuickStatus = AgentQuickStatus.IDLE,
    val accentColor: String? = null,
    val activeTaskCount: Int = 0,
    val pendingAttentionCount: Int = 0,
    val activeSubagentCount: Int = 0,
    val activeTasks: List<AgentQuickTaskSummary> = emptyList(),
    val isDefault: Boolean = profileId == "default",
    val isHidden: Boolean = false,
) {
    val modelDisplay: String
        get() =
            when {
                !modelKnown -> "尚未读取默认模型"
                provider.isNotBlank() && model.isNotBlank() -> "$provider / $model"
                model.isNotBlank() -> model
                else -> "跟随默认模型"
            }
}

internal fun resolveAgentAccentSwatchColor(accent: String?): Color? {
    val clean = normalizeAgentAccentColor(accent) ?: return null
    return when (clean) {
        "mono" -> Color(0xFF6B7280)
        "green" -> Color(0xFF2E9E6B)
        "cyan" -> Color(0xFF0E9AA7)
        "nous" -> Color(0xFF4F6EF7)
        "violet" -> Color(0xFF7C5CFF)
        "pink" -> Color(0xFFD9468F)
        "red" -> Color(0xFFDC4C4C)
        "orange" -> Color(0xFFE67E22)
        else -> {
            val hex = clean.removePrefix("custom:#")
            val rgb = hex.toLongOrNull(16) ?: return null
            Color(0xFF000000L or rgb)
        }
    }
}

/**
 * Reusable long-press avatar trigger: tap selects or opens chat, long-press opens [AgentQuickPanelSheet].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AgentAvatarLongPressTarget(
    profileId: String,
    size: Dp,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    bitmap: Bitmap? = null,
    working: Boolean = false,
    accentColor: String? = null,
    contentDescription: String? = null,
) {
    val resolvedDescription = contentDescription ?: LocalHermesLocale.current.mobileGrantLabels.openPartnerQuickActions
    val ringColor = resolveAgentAccentSwatchColor(accentColor)
    Box(
        modifier =
            modifier
                .clip(CircleShape)
                .then(
                    if (ringColor != null) {
                        Modifier.border(width = 2.dp, color = ringColor, shape = CircleShape).padding(2.dp)
                    } else {
                        Modifier
                    },
                ).combinedClickable(
                    role = Role.Button,
                    onClickLabel = resolvedDescription,
                    onLongClickLabel = resolvedDescription,
                    onClick = onClick,
                    onLongClick = onLongPress,
                ),
        contentAlignment = Alignment.Center,
    ) {
        BotAvatar(
            botKey = profileId,
            size = size,
            bitmap = bitmap,
            working = working,
            contentDescription = contentDescription,
        )
    }
}

/** Never look up the current conversation to resolve a menu target. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentQuickPanelSheet(
    owner: TaskOwner?,
    actions: AgentQuickPanelNavigationActions,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var notice by remember(owner) { mutableStateOf<String?>(null) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        val model = owner?.let(actions::model)
        if (owner == null || model == null) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsNoticeCard(CHANGED_ROUTE_OWNER, tone = HermesBadgeTone.Warning)
                HermesButton("关闭", onDismiss)
            }
            return@ModalBottomSheet
        }

        fun open(action: AgentPanelAction) {
            val issue = actions.open(owner, action)
            if (issue == null) onDismiss() else notice = issue
        }

        fun bind(action: AgentPanelAction?): (() -> Unit)? = action?.let { entry -> { open(entry) } }
        notice?.let { issue -> SettingsNoticeCard(issue, tone = HermesBadgeTone.Warning) }
        AgentQuickPanelContent(
            model = model,
            avatarBitmap = actions.avatarFor(owner),
            onNewChat = bind(actions.onNewChat),
            onSwitchModel = bind(actions.onSwitchModel),
            onModelPreferences = bind(actions.onModelPreferences),
            onSessionModel = bind(actions.onSessionModel),
            onOpenTasks = bind(actions.onOpenTasks),
            onOpenSchedule = bind(actions.onOpenSchedule),
            onOpenTask = actions.onOpenTask?.let { action -> { task -> open { actor -> action(actor, task) } } },
            onOpenMemory = bind(actions.onOpenMemory),
            onOpenCapabilities = bind(actions.onOpenCapabilities),
            onOpenStats = bind(actions.onOpenStats),
            onOpenSettings = bind(actions.onOpenSettings),
            onOpenPersona = bind(actions.onOpenPersona),
            onManageBot = bind(actions.onManageBot),
            onExport = bind(actions.onExport),
            onImport = bind(actions.onImport),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentQuickPanelContent(
    model: AgentQuickPanelModel,
    modifier: Modifier = Modifier,
    avatarBitmap: Bitmap? = null,
    onNewChat: (() -> Unit)? = null,
    onSwitchModel: (() -> Unit)? = null,
    onOpenTasks: (() -> Unit)? = null,
    onOpenTask: ((AgentQuickTaskSummary) -> Unit)? = null,
    onOpenMemory: (() -> Unit)? = null,
    onOpenCapabilities: (() -> Unit)? = null,
    onOpenStats: (() -> Unit)? = null,
    onOpenSchedule: (() -> Unit)? = null,
    onModelPreferences: (() -> Unit)? = null,
    onSessionModel: (() -> Unit)? = null,
    onOpenPersona: (() -> Unit)? = null,
    onManageBot: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onImport: (() -> Unit)? = null,
    onOpenSettings: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val accent = resolveAgentAccentSwatchColor(model.accentColor)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("agent-quick-panel"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(scheme.surfaceContainerLow)
                    .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .then(
                            if (accent != null) {
                                Modifier.border(2.dp, accent, CircleShape).padding(2.dp)
                            } else {
                                Modifier
                            },
                        ),
            ) {
                BotAvatar(
                    botKey = model.profileId,
                    size = 48.dp,
                    bitmap = avatarBitmap,
                    working = model.status == AgentQuickStatus.WORKING,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = model.displayName.ifBlank { model.profileId },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (model.isDefault) HermesTonalBadge(text = "默认", tone = HermesBadgeTone.Neutral)
                    if (model.isHidden && model.status != AgentQuickStatus.HIDDEN) {
                        HermesTonalBadge(text = "已隐藏", tone = HermesBadgeTone.Secondary)
                    }
                    HermesTonalBadge(
                        text = model.status.label,
                        tone = model.status.tone,
                        tabular = false,
                    )
                }
                Text(
                    text = "@${model.profileId} · ${model.modelDisplay}",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                if (model.description.isNotBlank()) {
                    Text(
                        text = model.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Primary quick actions row: New Chat + Switch Model
        if (onNewChat != null || onSwitchModel != null) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onNewChat != null) {
                    HermesButton(
                        text = "新建对话",
                        onClick = onNewChat,
                        leadingIcon = AppIconName.NewChat,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.testTag("quick-panel-new-chat"),
                        maxLines = 2,
                    )
                }
                if (onSwitchModel != null) {
                    HermesButton(
                        text = "默认模型",
                        onClick = onSwitchModel,
                        leadingIcon = AppIconName.Sparkle,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.testTag("quick-panel-switch-model"),
                        maxLines = 2,
                    )
                }
            }
        }

        // Active tasks snapshot for this Agent
        if (model.activeTaskCount > 0 || model.pendingAttentionCount > 0 || model.activeTasks.isNotEmpty()) {
            SettingsSectionHeader("当前任务")
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(scheme.surfaceContainerLow)
                        .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (model.activeTaskCount > 0) {
                        HermesTonalBadge(text = "运行中 ${model.activeTaskCount}", tone = HermesBadgeTone.Primary)
                    }
                    if (model.activeSubagentCount > 0) {
                        HermesTonalBadge(text = "子代理 ${model.activeSubagentCount}", tone = HermesBadgeTone.Secondary)
                    }
                    if (model.pendingAttentionCount > 0) {
                        HermesTonalBadge(text = "待处理 ${model.pendingAttentionCount}", tone = HermesBadgeTone.Warning)
                    }
                }
                model.activeTasks.take(3).forEach { task ->
                    HermesListRow(
                        title = task.title,
                        subtitle = task.stageLabel,
                        icon = if (task.needsAttention) AppIconName.Shield else AppIconName.Bolt,
                        trailingContent =
                            if (onOpenTask != null) {
                                { AppIcon(AppIconName.ChevronRight, size = 16.dp) }
                            } else {
                                null
                            },
                        onClick = onOpenTask?.let { open -> { open(task) } },
                    )
                }
            }
        }

        // Navigation entries
        data class QuickEntry(
            val title: String,
            val subtitle: String?,
            val icon: AppIconName,
            val badge: Int = 0,
            val onClick: () -> Unit,
        )
        val entries =
            buildList {
                onOpenTasks?.let {
                    add(
                        QuickEntry(
                            title = "全部任务",
                            subtitle =
                                if (model.activeTaskCount + model.pendingAttentionCount > 0) {
                                    "${model.activeTaskCount} 运行中 · ${model.pendingAttentionCount} 待确认"
                                } else {
                                    "查看此 Bot 的活动和结果"
                                },
                            icon = AppIconName.Inbox,
                            badge = model.pendingAttentionCount,
                            onClick = it,
                        ),
                    )
                }
                onSessionModel?.let { add(QuickEntry("本次对话模型", "只切换当前对话", AppIconName.Comment, onClick = it)) }
                onOpenSchedule?.let { add(QuickEntry("定时任务", null, AppIconName.Cron, onClick = it)) }
                onOpenPersona?.let { add(QuickEntry("角色设定", null, AppIconName.Edit, onClick = it)) }
                onOpenMemory?.let { add(QuickEntry("记忆与用户画像", null, AppIconName.Doc, onClick = it)) }
                onOpenCapabilities?.let { add(QuickEntry("技能与工具", "技能、MCP 与插件", AppIconName.Tool, onClick = it)) }
                onModelPreferences?.let { add(QuickEntry("模型偏好", "推理、速度与辅助模型", AppIconName.Sparkle, onClick = it)) }
                onOpenStats?.let { add(QuickEntry("用量统计", null, AppIconName.Analytics, onClick = it)) }
                onOpenSettings?.let { add(QuickEntry("Bot 资料", null, AppIconName.Robot, onClick = it)) }
                onManageBot?.let { add(QuickEntry("管理 Bot", "名称、配色、隐藏与删除", AppIconName.Settings, onClick = it)) }
                onExport?.let { add(QuickEntry("导出此 Bot", null, AppIconName.Share, onClick = it)) }
                onImport?.let { add(QuickEntry("导入 Bot", null, AppIconName.Download, onClick = it)) }
            }
        if (entries.isNotEmpty()) {
            SettingsSectionHeader("快捷管理")
            SettingsSegmentedGroup {
                entries.forEachIndexed { index, entry ->
                    HermesListRow(
                        title = entry.title,
                        subtitle = entry.subtitle,
                        icon = entry.icon,
                        modifier = Modifier.hermesSegmentedCard(index, entries.size),
                        trailingContent = {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (entry.badge > 0) HermesCountBadge(entry.badge, urgent = true)
                                AppIcon(AppIconName.ChevronRight, size = 16.dp)
                            }
                        },
                        onClick = entry.onClick,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
