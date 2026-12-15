package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class SlashCommandId(
    val command: String,
) {
    Btw("/btw"),
    Bg("/bg"),
    Moa("/moa"),
    Goal("/goal"),
    Loop("/loop"),
    Plan("/plan"),
    Refine("/refine"),
    Handoff("/handoff"),
    Compact("/compact"),
    Undo("/undo"),
    Rewind("/rewind"),
    Context("/context"),
    Model("/model"),
    Fast("/fast"),
    New("/new"),
    Stop("/stop"),
}

internal enum class SlashCommandCategory(
    val label: String,
) {
    All("全部"),
    Session("会话控制"),
    Ask("提问方式"),
    Parameters("状态与参数"),
}

internal enum class SlashCommandActionKind(
    val badgeLabel: String,
) {
    NeedsInput("需输内容"),
    Execute("执行"),
    Confirm("确认"),
    Select("选择"),
    View("查看"),
}

@Immutable
internal data class SlashCommandSpec(
    val id: SlashCommandId,
    val command: String,
    val description: String,
    val category: SlashCommandCategory,
    val actionKind: SlashCommandActionKind,
    val keywords: List<String>,
)

/** Locked mobile whitelist for `command.dispatch` workflow commands (Wave 2 red line). */
internal val WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES: Set<String> =
    setOf("goal", "loop", "plan", "refine", "moa")

internal fun isSafeWorkflowDispatchName(name: String): Boolean =
    name.trim().removePrefix("/").lowercase() in WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES

@Immutable
internal data class SlashCommandCapabilities(
    val sessionAuthority: Boolean = false,
    val isRunning: Boolean = false,
    val canSwitchModel: Boolean = false,
    val canSwitchReasoning: Boolean = false,
    val canToggleFast: Boolean = false,
    val canCompact: Boolean = sessionAuthority,
    val canRewind: Boolean = sessionAuthority,
    val canBtw: Boolean = sessionAuthority,
    val canViewContext: Boolean = sessionAuthority,
    val canNewChat: Boolean = true,
    val canBackground: Boolean = false,
    val canMoa: Boolean = false,
    val supportedWorkflowCommands: Set<String> = emptySet(),
    val handoffPlatforms: List<String> = emptyList(),
)

private val SAFE_SLASH_WHITELIST: List<SlashCommandSpec> =
    listOf(
        SlashCommandSpec(
            id = SlashCommandId.Btw,
            command = "/btw",
            description = "旁路提问 · 不写入主对话历史",
            category = SlashCommandCategory.Ask,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("btw", "旁路", "顺便", "插问", "side"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Bg,
            command = "/bg",
            description = "后台任务 · 不阻塞当前对话",
            category = SlashCommandCategory.Ask,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("bg", "background", "后台", "异步"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Moa,
            command = "/moa",
            description = "多模型合成 · 汇聚多模型回答",
            category = SlashCommandCategory.Ask,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("moa", "多模型", "合成", "聚合"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Goal,
            command = "/goal",
            description = "长程目标 · 持续推进直到达成",
            category = SlashCommandCategory.Ask,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("goal", "目标", "长程", "推进"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Loop,
            command = "/loop",
            description = "循环执行 · 按步骤反复校验",
            category = SlashCommandCategory.Ask,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("loop", "循环", "反复", "校验"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Plan,
            command = "/plan",
            description = "先规划 · 先出分步方案再动手",
            category = SlashCommandCategory.Ask,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("plan", "规划", "方案", "计划"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Refine,
            command = "/refine",
            description = "润色迭代 · 基于上文继续打磨",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.NeedsInput,
            keywords = listOf("refine", "润色", "打磨", "迭代"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Handoff,
            command = "/handoff",
            description = "渠道转交 · 转给已配置渠道继续",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.Confirm,
            keywords = listOf("handoff", "转交", "渠道"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Compact,
            command = "/compact",
            description = "压缩上下文 · 总结较早历史释放空间",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.Execute,
            keywords = listOf("compact", "compress", "压缩", "整理", "释放"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Undo,
            command = "/undo",
            description = "撤销上一轮 · 回退最近一次问答",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.Confirm,
            keywords = listOf("undo", "撤销", "撤回", "上一轮"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Rewind,
            command = "/rewind",
            description = "回退到指定节点 · 选择历史消息重来",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.Select,
            keywords = listOf("rewind", "回退", "倒带", "历史", "重来"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Context,
            command = "/context",
            description = "上下文用量 · 查看 Token 拆解与缓存",
            category = SlashCommandCategory.Parameters,
            actionKind = SlashCommandActionKind.View,
            keywords = listOf("context", "token", "上下文", "用量", "缓存", "stats"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Model,
            command = "/model",
            description = "切换会话模型 · 搜索可选模型",
            category = SlashCommandCategory.Parameters,
            actionKind = SlashCommandActionKind.View,
            keywords = listOf("model", "模型", "切换"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Fast,
            command = "/fast",
            description = "极速模式 · 切换快速响应档位",
            category = SlashCommandCategory.Parameters,
            actionKind = SlashCommandActionKind.Execute,
            keywords = listOf("fast", "极速", "快速", "speed", "tier"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.New,
            command = "/new",
            description = "新建会话 · 开启一段全新对话",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.Execute,
            keywords = listOf("new", "新建", "新会话", "清空"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Stop,
            command = "/stop",
            description = "停止生成 · 中止当前回复",
            category = SlashCommandCategory.Session,
            actionKind = SlashCommandActionKind.Execute,
            keywords = listOf("stop", "停止", "中止", "取消"),
        ),
    )

/**
 * Red-line blocked host/admin commands that must NEVER appear in the mobile slash overlay
 * and must be gently rejected if typed directly.
 */
internal val BLOCKED_SLASH_COMMAND_NAMES: Set<String> =
    setOf(
        "shell",
        "sh",
        "bash",
        "cmd",
        "exec",
        "terminal",
        "pty",
        "mcp",
        "skills",
        "skill",
        "memory",
        "config",
        "config-raw",
        "env",
        "yolo",
        "sudo",
        "vault",
        "voice",
        "voice-config",
        "voice_config",
        "tts-lease",
        "stt-lease",
        "elevenlabs",
        "backup",
        "billing",
        "pet",
        "skin",
        "files",
        "fs",
        "providers",
        "credentials",
        "gateway",
        "ops",
        "plugins",
        "reload",
        "doctor",
        "debug",
        "autoprune",
        "blueprint",
        "curator",
        "kanban",
        "approvals",
        "cron",
        "login",
        "pause",
    )

internal fun blockedCommandNotice(input: String): String? {
    val trimmed = input.trimStart()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("!") && trimmed.length > 1 && !trimmed[1].isWhitespace()) {
        return "手机端不支持执行主机终端命令"
    }
    if (trimmed.startsWith("/")) {
        val token = trimmed.substring(1).takeWhile { !it.isWhitespace() }.lowercase()
        if (token in BLOCKED_SLASH_COMMAND_NAMES) {
            return "手机端出于安全红线未开放 /$token 命令"
        }
    }
    return null
}

/**
 * Returns the filter query (without leading `/`) when [input] should open the slash command overlay,
 * or `null` when the overlay should stay hidden (not starting with `/`, multiline, or already past first token).
 */
internal fun extractSlashOverlayQuery(input: String): String? {
    if (!input.startsWith("/") || '\n' in input || '\r' in input) return null
    val afterSlash = input.substring(1)
    if (afterSlash.any { it.isWhitespace() }) return null
    return afterSlash
}

internal fun availableSlashCommands(capabilities: SlashCommandCapabilities): List<SlashCommandSpec> {
    val normalizedWorkflow =
        capabilities.supportedWorkflowCommands
            .map { it.trim().removePrefix("/").lowercase() }
            .filterTo(mutableSetOf()) { it in WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES }
    return SAFE_SLASH_WHITELIST.filter { spec ->
        when (spec.id) {
            SlashCommandId.Btw -> capabilities.sessionAuthority && capabilities.canBtw
            SlashCommandId.Bg -> capabilities.sessionAuthority && capabilities.canBackground
            SlashCommandId.Moa -> capabilities.sessionAuthority && (capabilities.canMoa || "moa" in normalizedWorkflow)
            SlashCommandId.Goal -> capabilities.sessionAuthority && "goal" in normalizedWorkflow
            SlashCommandId.Loop -> capabilities.sessionAuthority && "loop" in normalizedWorkflow
            SlashCommandId.Plan -> capabilities.sessionAuthority && "plan" in normalizedWorkflow
            SlashCommandId.Refine -> capabilities.sessionAuthority && "refine" in normalizedWorkflow
            SlashCommandId.Handoff ->
                capabilities.sessionAuthority &&
                    !capabilities.isRunning &&
                    capabilities.handoffPlatforms.any { it.isNotBlank() }
            SlashCommandId.Compact -> capabilities.sessionAuthority && capabilities.canCompact
            SlashCommandId.Undo -> capabilities.sessionAuthority && capabilities.canRewind
            SlashCommandId.Rewind -> capabilities.sessionAuthority && capabilities.canRewind
            SlashCommandId.Context -> capabilities.sessionAuthority && capabilities.canViewContext
            SlashCommandId.Model -> capabilities.sessionAuthority && capabilities.canSwitchModel
            SlashCommandId.Fast -> capabilities.sessionAuthority && capabilities.canToggleFast
            SlashCommandId.New -> capabilities.canNewChat
            SlashCommandId.Stop -> capabilities.isRunning
        }
    }
}

internal fun filterSlashCommands(
    input: String,
    capabilities: SlashCommandCapabilities,
    category: SlashCommandCategory = SlashCommandCategory.All,
): List<SlashCommandSpec> {
    val query = extractSlashOverlayQuery(input)?.trim()?.lowercase() ?: return emptyList()
    if (query in BLOCKED_SLASH_COMMAND_NAMES) return emptyList()
    val allowed = availableSlashCommands(capabilities)
    val matched =
        if (query.isEmpty()) {
            allowed
        } else {
            allowed.filter { spec ->
                val cmdName = spec.command.removePrefix("/").lowercase()
                cmdName.startsWith(query) ||
                    cmdName.contains(query) ||
                    spec.description.lowercase().contains(query) ||
                    spec.keywords.any { it.lowercase().contains(query) }
            }
        }
    return if (category == SlashCommandCategory.All) {
        matched
    } else {
        matched.filter { it.category == category }
    }
}

@Composable
internal fun SlashCommandOverlay(
    input: String,
    capabilities: SlashCommandCapabilities,
    onSelect: (SlashCommandSpec) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val query = extractSlashOverlayQuery(input) ?: return
    val allMatched = remember(input, capabilities) { filterSlashCommands(input, capabilities, SlashCommandCategory.All) }
    if (allMatched.isEmpty()) return

    var selectedCategory by remember(query) { mutableStateOf(SlashCommandCategory.All) }
    val distinctCategories = remember(allMatched) { allMatched.map { it.category }.distinct() }
    val showCategoryTabs = distinctCategories.size >= 2
    val visibleCommands =
        remember(allMatched, selectedCategory, showCategoryTabs) {
            if (!showCategoryTabs || selectedCategory == SlashCommandCategory.All) {
                allMatched
            } else {
                allMatched.filter { it.category == selectedCategory }
            }
        }

    BackHandler(enabled = true, onBack = onDismiss)

    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .hermesEnter(enabled = true, durationMs = 160, rise = HermesMotion.revealRise),
        shape = RoundedCornerShape(16.dp),
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shadowElevation = 2.dp,
        border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (showCategoryTabs) {
                val tabs = listOf(SlashCommandCategory.All) + distinctCategories
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { tab ->
                        HermesFilterChip(
                            label = tab.label,
                            selected = tab == selectedCategory,
                            onClick = { selectedCategory = tab },
                        )
                    }
                }
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
            }

            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 264.dp),
            ) {
                items(visibleCommands, key = { it.id.name }) { spec ->
                    val highlightedCmd =
                        remember(spec.command, query, scheme) {
                            buildAnnotatedString {
                                val cmd = spec.command
                                val matchIdx = if (query.isNotEmpty()) cmd.lowercase().indexOf(query.lowercase()) else -1
                                if (matchIdx >= 0) {
                                    append(cmd.substring(0, matchIdx))
                                    withStyle(
                                        SpanStyle(
                                            background = scheme.primaryContainer,
                                            color = scheme.onPrimaryContainer,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                    ) {
                                        append(cmd.substring(matchIdx, matchIdx + query.length))
                                    }
                                    append(cmd.substring(matchIdx + query.length))
                                } else {
                                    append(cmd)
                                }
                            }
                        }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button, onClick = { onSelect(spec) })
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "${spec.command}，${spec.description}"
                                }.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = highlightedCmd,
                            style = HermesCodeTextStyle.copy(fontWeight = FontWeight.SemiBold),
                            color = scheme.primary,
                            maxLines = 1,
                        )
                        Text(
                            text = spec.description,
                            style = typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = spec.actionKind.badgeLabel,
                            color = scheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BtwModeComposerBanner(
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .clip(shape)
                .background(scheme.surfaceContainerHigh, shape)
                .padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).heightIn(min = 44.dp).background(scheme.tertiary))
        Text(
            text = "旁路提问 · 不写入主对话历史",
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = scheme.onSurface,
            modifier = Modifier.weight(1f).padding(start = 12.dp),
        )
        HermesButton(
            text = "取消",
            style = HermesButtonStyle.Text,
            onClick = onCancel,
        )
    }
}

@Composable
internal fun HandoffConfirmDialog(
    platforms: List<String>,
    busy: Boolean = false,
    error: String? = null,
    onConfirm: (platform: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val cleanPlatforms = remember(platforms) { platforms.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
    var selectedPlatform by remember(cleanPlatforms) { mutableStateOf(cleanPlatforms.firstOrNull().orEmpty()) }
    val scheme = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "转交当前会话",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "选择已配置的投递渠道继续这段对话：",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = scheme.onSurfaceVariant,
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    cleanPlatforms.forEach { platform ->
                        HermesListRow(
                            title = platform,
                            selected = platform == selectedPlatform,
                            enabled = !busy,
                            onClick = { selectedPlatform = platform },
                            trailingContent =
                                if (platform == selectedPlatform) {
                                    {
                                        AppIcon(
                                            name = AppIconName.Check,
                                            size = 18.dp,
                                            tint = scheme.onPrimaryContainer,
                                        )
                                    }
                                } else {
                                    null
                                },
                        )
                    }
                }
                if (!error.isNullOrBlank()) {
                    SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (busy) "转交中" else "确认转交",
                    style = HermesButtonStyle.Primary,
                    enabled = !busy && selectedPlatform.isNotBlank(),
                    onClick = { onConfirm(selectedPlatform) },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun UndoConfirmDialog(
    busy: Boolean,
    error: String? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "撤销上一轮对话？",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "将从当前会话移除最近一次提问与回答，原提问会为你保留到输入框草稿便于修改。",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                    color = scheme.onSurfaceVariant,
                )
                if (!error.isNullOrBlank()) {
                    SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (busy) "撤销中" else "确认撤销",
                    style = HermesButtonStyle.Danger,
                    enabled = !busy,
                    onClick = onConfirm,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

@Immutable
internal data class RewindCandidateItem(
    val message: ChatMsg,
    val serverId: Long,
    val turnNumber: Int,
    val subsequentTurns: Int,
    val previewText: String,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RewindTargetSheet(
    candidates: List<RewindCandidateItem>,
    busy: Boolean = false,
    error: String? = null,
    onEditAndResend: (RewindCandidateItem) -> Unit,
    onBranchInstead: ((RewindCandidateItem) -> Unit)? = null,
    onPrefillOnly: ((String) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var picked by remember(candidates) { mutableStateOf<RewindCandidateItem?>(null) }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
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
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!error.isNullOrBlank()) {
                SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
            }
            if (candidates.isEmpty()) {
                SettingsNoticeCard(text = "当前会话没有可回退的历史用户消息", tone = HermesBadgeTone.Neutral)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(candidates, key = { it.serverId }) { item ->
                        HermesListRow(
                            title = item.previewText.ifBlank { "（附件消息）" },
                            subtitle =
                                if (item.subsequentTurns > 0) {
                                    "第 #${item.turnNumber} 轮 · 其后包含 ${item.subsequentTurns} 轮对话"
                                } else {
                                    "第 #${item.turnNumber} 轮 · 最近一条提问"
                                },
                            enabled = !busy,
                            onClick = { picked = item },
                            trailingContent = {
                                AppIcon(
                                    name = AppIconName.ChevronRight,
                                    size = 16.dp,
                                    tint = scheme.onSurfaceVariant,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    val chosen = picked
    if (chosen != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) picked = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Text(
                    text = "从第 #${chosen.turnNumber} 轮继续",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = chosen.previewText.take(120),
                        style = typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    HermesButton(
                        text = "编辑重发",
                        style = HermesButtonStyle.Primary,
                        enabled = !busy,
                        onClick = {
                            picked = null
                            onDismiss()
                            onEditAndResend(chosen)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (onBranchInstead != null) {
                        HermesButton(
                            text = "分叉新会话",
                            style = HermesButtonStyle.Tonal,
                            enabled = !busy,
                            onClick = {
                                picked = null
                                onDismiss()
                                onBranchInstead(chosen)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (onPrefillOnly != null) {
                        HermesButton(
                            text = "带入草稿",
                            style = HermesButtonStyle.Text,
                            enabled = !busy,
                            onClick = {
                                picked = null
                                onDismiss()
                                onPrefillOnly(chosen.previewText)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Text,
                    enabled = !busy,
                    onClick = { picked = null },
                )
            },
        )
    }
}

/**
 * Bottom sheet for editing a previously sent user message and resending it via `rewind + submit`.
 * Always pre-fills ONLY the local visible user text (never raw server `target_message`).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun EditUserMessageSheet(
    initialVisibleText: String,
    subsequentTurns: Int,
    busy: Boolean = false,
    error: String? = null,
    onResend: (String) -> Unit,
    onBranchInstead: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(initialVisibleText) { mutableStateOf(initialVisibleText) }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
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
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (subsequentTurns > 0) {
                SettingsNoticeCard(
                    text = "重新发送将移除此消息之后的 $subsequentTurns 轮对话。",
                    tone = HermesBadgeTone.Warning,
                )
            }
            if (!error.isNullOrBlank()) {
                SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 8,
                placeholder = { Text("修改提问内容") },
                shape = RoundedCornerShape(16.dp),
            )
            if (subsequentTurns > 0 && onBranchInstead != null) {
                HermesButton(
                    text = "改为分叉",
                    style = HermesButtonStyle.Text,
                    enabled = !busy,
                    onClick = {
                        onDismiss()
                        onBranchInstead()
                    },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (busy) "发送中" else "重新发送",
                    style = HermesButtonStyle.Primary,
                    enabled = !busy && draft.isNotBlank(),
                    onClick = { onResend(draft.trim()) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
