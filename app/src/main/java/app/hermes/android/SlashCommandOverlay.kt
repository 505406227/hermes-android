package app.hermes.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.hermesEnter

internal enum class SlashCommandCategory(
    val label: String,
) {
    All("全部"),
    Session("会话控制"),
    Ask("提问方式"),
    Parameters("状态与参数"),
    Memory("记忆与探索"),
}

internal enum class SlashCommandId(
    val command: String,
) {
    Btw("/btw"),
    Bg("/bg"),
    Review("/review"),
    Steer("/steer"),
    Queue("/queue"),
    Moa("/moa"),
    Goal("/goal"),
    Loop("/loop"),
    Plan("/plan"),
    Refine("/refine"),
    Retry("/retry"),
    Stop("/stop"),
    Discard("/discard"),
    Undo("/undo"),
    Rewind("/rewind"),
    Compact("/compact"),
    Handoff("/handoff"),
    Branch("/branch"),
    New("/new"),
    Journey("/journey"),
    Context("/context"),
    Status("/status"),
    History("/history"),
    Agents("/agents"),
    Model("/model"),
    Reasoning("/reasoning"),
    Fast("/fast"),
    Title("/title"),
    Timestamps("/timestamps"),
    Save("/save"),
    Rollback("/rollback"),
    Palette("/palette"),
    Help("/help"),
}

internal enum class SlashSurfaceKind {
    ComposerPrefix,
    ClientAction,
    WorkflowDispatch,
    GatewayRpc,
    Picker,
}

@Immutable
internal data class SlashCommandSpec(
    val id: SlashCommandId,
    val aliases: List<String> = emptyList(),
    val description: String,
    val category: SlashCommandCategory,
    val surfaceKind: SlashSurfaceKind,
    val rpcMethod: String? = null,
    val keywords: List<String> = emptyList(),
    val issue: ControlIssue? = null,
    val issueText: String? = null,
) {
    val command: String get() = id.command
    val allCommandTokens: List<String>
        get() = listOf(command) + aliases
}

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
    val canLoadHandoff: Boolean = false,
    val hasSession: Boolean = true,
    val canRetryInFlight: Boolean = false,
    val canDiscardWaiting: Boolean = false,
    val canSteerRunning: Boolean = true,
    val steerIssue: String? = null,
    val canReviewAttachments: Boolean = false,
    val routeIssue: ControlIssue? = null,
    val modelIssue: ControlIssue? = null,
    val fastIssue: ControlIssue? = null,
    val contextIssue: ControlIssue? = null,
)

/** One decision for suggestions, aliases, hardware submission and the send button. */
internal fun SlashCommandCapabilities.issueFor(id: SlashCommandId): ControlIssue? {
    when (id) {
        SlashCommandId.New -> return if (canNewChat) null else ControlIssue.Denied
        SlashCommandId.Stop -> return if (isRunning) null else ControlIssue.Missing
        SlashCommandId.Discard -> return if (canDiscardWaiting) null else ControlIssue.Missing
        SlashCommandId.Timestamps, SlashCommandId.Help, SlashCommandId.Palette -> return null
        else -> Unit
    }
    routeIssue?.let { return it }
    if (id == SlashCommandId.Save || id == SlashCommandId.History) {
        return if (hasSession) null else ControlIssue.NewSession
    }
    if (!sessionAuthority) return ControlIssue.Unsupported
    if (id == SlashCommandId.Model) return modelIssue ?: if (canSwitchModel) null else ControlIssue.Unsupported
    if (id == SlashCommandId.Journey) return null
    if (id == SlashCommandId.Retry && canRetryInFlight) return null
    if (!hasSession) return ControlIssue.NewSession
    if (isRunning &&
        id in
        setOf(
            SlashCommandId.Compact,
            SlashCommandId.Undo,
            SlashCommandId.Rewind,
            SlashCommandId.Retry,
            SlashCommandId.Fast,
            SlashCommandId.Handoff,
            SlashCommandId.Moa,
            SlashCommandId.Plan,
            SlashCommandId.Refine,
            SlashCommandId.Branch,
            SlashCommandId.Rollback,
            SlashCommandId.Review,
            SlashCommandId.Goal,
            SlashCommandId.Loop,
        )
    ) {
        return ControlIssue.Busy
    }
    if (id == SlashCommandId.Moa && !canMoa) return ControlIssue.Unsupported
    return when (id) {
        SlashCommandId.Btw -> if (canBtw) null else ControlIssue.Unsupported
        SlashCommandId.Bg -> if (canBackground) null else ControlIssue.Unsupported
        SlashCommandId.Review -> if (canReviewAttachments) null else ControlIssue.Unsupported
        SlashCommandId.Steer -> if (isRunning && canSteerRunning) null else ControlIssue.Missing
        SlashCommandId.Moa, SlashCommandId.Goal, SlashCommandId.Loop, SlashCommandId.Plan, SlashCommandId.Refine ->
            if (supportedWorkflowCommands.any { it.trim().removePrefix("/").equals(id.command.drop(1), true) }) {
                null
            } else {
                ControlIssue.Unsupported
            }
        SlashCommandId.Handoff -> if (canLoadHandoff) null else ControlIssue.Missing
        SlashCommandId.Compact -> if (canCompact) null else contextIssue ?: ControlIssue.Missing
        SlashCommandId.Context -> if (canViewContext) null else contextIssue ?: ControlIssue.Missing
        SlashCommandId.Undo, SlashCommandId.Rewind, SlashCommandId.Retry -> if (canRewind) null else ControlIssue.Missing
        SlashCommandId.Fast -> fastIssue ?: if (canToggleFast) null else ControlIssue.Model
        SlashCommandId.Reasoning -> if (canSwitchReasoning) null else modelIssue ?: ControlIssue.Model
        else -> null
    }
}

internal val SLASH_CATALOG: List<SlashCommandSpec> =
    listOf(
        SlashCommandSpec(
            id = SlashCommandId.Btw,
            description = "临时提问，不改变主对话",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.ComposerPrefix,
            rpcMethod = "prompt.btw",
            keywords = listOf("btw", "旁路", "顺便", "插问", "side"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Bg,
            aliases = listOf("/background"),
            description = "在后台执行任务",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.ComposerPrefix,
            rpcMethod = "prompt.background",
            keywords = listOf("bg", "background", "后台", "异步"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Review,
            description = "审阅选中的附件",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.ComposerPrefix,
            rpcMethod = "slash.exec",
            keywords = listOf("审阅", "附件"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Steer,
            aliases = listOf("/s"),
            description = "插话，可能暂停当前目标",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.ComposerPrefix,
            rpcMethod = "session.steer",
            keywords = listOf("steer", "s", "插话", "引导", "纠偏"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Queue,
            aliases = listOf("/q"),
            description = "将消息和附件排在下一轮",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.ComposerPrefix,
            keywords = listOf("queue", "q", "排队", "队列"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Moa,
            description = "综合多个模型的回答",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("moa", "多模型", "合成", "聚合"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Goal,
            description = "设定长期目标",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("goal", "目标", "长程", "推进"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Loop,
            description = "循环执行与校验",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("loop", "循环", "反复", "校验"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Plan,
            description = "先制定执行计划",
            category = SlashCommandCategory.Ask,
            surfaceKind = SlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("plan", "规划", "方案", "计划"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Refine,
            description = "复盘对话并提炼记忆与技能",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("refine", "复盘", "记忆", "技能"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Retry,
            description = "核对失败任务或重新生成上次回答",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("retry", "重试", "重发", "重新生成"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Stop,
            description = "选择要停止的任务",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            rpcMethod = "session.interrupt",
            keywords = listOf("stop", "停止", "中止", "取消"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Discard,
            description = "清空手机待发消息，保留草稿",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("discard", "丢弃", "清空待发", "放弃"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Undo,
            description = "撤销上一轮问答",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            rpcMethod = "session.mutate",
            keywords = listOf("undo", "撤销", "撤回", "上一轮"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Rewind,
            description = "从历史某一轮重新开始",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            rpcMethod = "session.mutate",
            keywords = listOf("rewind", "回退", "倒带", "历史", "重来"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Compact,
            aliases = listOf("/compress"),
            description = "压缩上下文",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            rpcMethod = "session.mutate",
            keywords = listOf("compact", "compress", "压缩", "整理", "释放"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Handoff,
            description = "转交会话到其他渠道",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            rpcMethod = "handoff.request",
            keywords = listOf("handoff", "转交", "渠道"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Branch,
            aliases = listOf("/fork"),
            description = "查看或创建分支",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("branch", "fork", "分支", "派生"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.New,
            aliases = listOf("/reset", "/clear"),
            description = "新建会话",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("new", "reset", "clear", "新建", "新会话"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Journey,
            aliases = listOf("/learning", "/memory-graph"),
            description = "打开记忆星图、学习记录与成长轨迹",
            category = SlashCommandCategory.Memory,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("journey", "learning", "memory-graph", "starmap", "星图", "记忆图谱", "成长", "学习"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Context,
            aliases = listOf("/ctx"),
            description = "查看上下文 Token 用量明细",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.GatewayRpc,
            rpcMethod = "session.context_breakdown",
            keywords = listOf("context", "ctx", "token", "上下文", "用量", "缓存", "stats"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Status,
            description = "查看当前会话状态",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("status", "状态", "运行状态"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.History,
            description = "查看对话历史和时间轴",
            category = SlashCommandCategory.Memory,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("history", "历史", "时间轴", "timeline"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Agents,
            aliases = listOf("/tasks"),
            description = "查看活跃子代理与后台任务",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("agents", "tasks", "子代理", "子任务", "后台任务"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Model,
            description = "切换当前模型",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.Picker,
            keywords = listOf("model", "模型", "切换"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Reasoning,
            description = "调整当前模型的思考强度",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("reasoning", "思考", "推理", "深度"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Fast,
            description = "切换极速模式",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("fast", "极速", "快速", "speed", "tier"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Title,
            description = "重命名当前会话标题",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("title", "标题", "重命名"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Timestamps,
            aliases = listOf("/ts"),
            description = "显示或隐藏消息时间",
            category = SlashCommandCategory.Parameters,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("timestamps", "ts", "时间", "时间戳"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Save,
            description = "选择消息并导出对话记录",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("save", "export", "保存", "导出"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Rollback,
            description = "查看或恢复文件检查点",
            category = SlashCommandCategory.Session,
            surfaceKind = SlashSurfaceKind.GatewayRpc,
            rpcMethod = "rollback.list",
            keywords = listOf("rollback", "checkpoint", "检查点", "回滚"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Palette,
            description = "打开全局搜索与命令面板",
            category = SlashCommandCategory.Memory,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("palette", "search", "命令面板", "全局搜索"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Help,
            description = "查看可用斜杠指令",
            category = SlashCommandCategory.Memory,
            surfaceKind = SlashSurfaceKind.ClientAction,
            keywords = listOf("help", "帮助", "指令"),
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
        "config-raw",
        "env",
        "sudo",
        "vault",
        "tts-lease",
        "stt-lease",
        "elevenlabs",
        "credentials",
        "ops",
    )

internal fun blockedCommandNotice(input: String): String? {
    val trimmed = input.trimStart()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("!") && trimmed.length > 1 && !trimmed[1].isWhitespace()) {
        return "这里无法直接运行命令"
    }
    if (trimmed.startsWith("/")) {
        val token = trimmed.substring(1).takeWhile { !it.isWhitespace() }.lowercase()
        if (token in BLOCKED_SLASH_COMMAND_NAMES) {
            return "此处无法使用 /$token"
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

internal fun SlashCommandSpec.checkedBy(capabilities: SlashCommandCapabilities): SlashCommandSpec {
    val reason = capabilities.issueFor(id)
    val detail = if (id == SlashCommandId.Steer && reason == ControlIssue.Missing) capabilities.steerIssue else null
    return copy(issue = reason, issueText = detail ?: reason?.reason)
}

internal fun availableSlashCommands(capabilities: SlashCommandCapabilities): List<SlashCommandSpec> =
    SLASH_CATALOG.filter { capabilities.issueFor(it.id) == null }

internal fun typedSlashCommand(
    input: String,
    capabilities: SlashCommandCapabilities,
): SlashCommandSpec? {
    val trimmed = input.trimStart()
    if (!trimmed.startsWith('/')) return null
    val token = trimmed.takeWhile { !it.isWhitespace() }
    val bare = token.removePrefix("/").lowercase()
    if (bare in BLOCKED_SLASH_COMMAND_NAMES) return null
    val spec =
        SLASH_CATALOG.firstOrNull { item ->
            item.allCommandTokens.any { candidate -> token.equals(candidate, ignoreCase = true) }
        } ?: return null
    return spec.checkedBy(capabilities)
}

internal fun filterSlashCommands(
    input: String,
    capabilities: SlashCommandCapabilities,
    category: SlashCommandCategory = SlashCommandCategory.All,
): List<SlashCommandSpec> {
    val query = extractSlashOverlayQuery(input)?.trim()?.lowercase() ?: return emptyList()
    if (query in BLOCKED_SLASH_COMMAND_NAMES) return emptyList()
    val allowed =
        SLASH_CATALOG
            .map { spec -> spec.checkedBy(capabilities) }
            .sortedWith(
                compareBy(
                    { spec -> spec.allCommandTokens.none { it.drop(1).equals(query, ignoreCase = true) } },
                    { it.issue != null },
                ),
            )
    val matched =
        if (query.isEmpty()) {
            allowed
        } else {
            allowed.filter { spec ->
                spec.allCommandTokens.any { it.removePrefix("/").lowercase().contains(query) } ||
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
    modifier: Modifier = Modifier,
) {
    val query = extractSlashOverlayQuery(input) ?: return
    val allMatched = remember(input, capabilities) { filterSlashCommands(input, capabilities, SlashCommandCategory.All) }
    if (allMatched.isEmpty()) return

    var selectedCategory by remember(query) { mutableStateOf(SlashCommandCategory.All) }
    val distinctCategories = remember(allMatched) { allMatched.map { it.category }.distinct() }
    val showCategoryTabs = distinctCategories.size >= 2 && query.isBlank()
    val visibleCommands =
        remember(allMatched, selectedCategory, showCategoryTabs) {
            if (!showCategoryTabs || selectedCategory == SlashCommandCategory.All) {
                allMatched
            } else {
                allMatched.filter { it.category == selectedCategory }
            }
        }

    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .hermesEnter(enabled = !rememberReducedMotion(), durationMs = 160, rise = HermesMotionTokens.Displacements.RevealRise),
        shape = MaterialTheme.shapes.large,
        color = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        shadowElevation = 2.dp,
        border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f)),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val roomForCategories = maxHeight >= 152.dp
            val commandsInViewport = if (roomForCategories && selectedCategory in distinctCategories) visibleCommands else allMatched
            // When the keyboard leaves only a few lines, keep a scrollable command
            // visible instead of spending all remaining height on category chips.
            Column(modifier = Modifier.fillMaxWidth()) {
                if (showCategoryTabs && roomForCategories) {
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
                    modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
                ) {
                    items(commandsInViewport, key = { it.id.name }) { spec ->
                        val displayCommand =
                            remember(spec, query) {
                                val cleanQuery = query.trim().lowercase()
                                val matchedAlias =
                                    if (cleanQuery.isNotEmpty() && !spec.command.lowercase().contains(cleanQuery)) {
                                        spec.aliases.firstOrNull { it.lowercase().contains(cleanQuery) }
                                    } else {
                                        null
                                    }
                                matchedAlias ?: spec.command
                            }
                        val aliasHint =
                            remember(spec, displayCommand) {
                                spec.allCommandTokens
                                    .filterNot { it == displayCommand }
                                    .take(2)
                                    .joinToString(" ")
                            }
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable(enabled = spec.issue == null, role = Role.Button, onClick = { onSelect(spec) })
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = displayCommand,
                                style = HermesCodeTextStyle.copy(fontWeight = FontWeight.SemiBold),
                                color = if (spec.issue == null) scheme.primary else scheme.onSurfaceVariant,
                            )
                            Text(
                                text = spec.issueText?.let { spec.description + " · " + it } ?: spec.description,
                                style = typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                            if (aliasHint.isNotEmpty() && query.isNotEmpty()) {
                                Text(aliasHint, style = typography.labelSmall, color = scheme.onSurfaceVariant)
                            }
                        }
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
                .height(IntrinsicSize.Min)
                .clip(shape)
                .background(scheme.surfaceContainerHigh, shape)
                .padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(scheme.tertiary))
        Text(
            text = "临时提问 · 不保存到对话",
            style = MaterialTheme.typography.bodySmall,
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
    requested: String? = null,
    loading: Boolean = false,
    reload: () -> Unit,
    busy: Boolean = false,
    error: String? = null,
    onConfirm: (platform: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val cleanPlatforms = remember(platforms) { platforms.map { it.trim() }.filter { it.isNotEmpty() }.distinct() }
    var selectedPlatform by remember(cleanPlatforms, requested) {
        mutableStateOf(cleanPlatforms.singleOrNull { it.equals(requested, true) }.orEmpty())
    }
    val scheme = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "转交当前会话",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    loading -> Text("正在读取接收平台…")
                    cleanPlatforms.isEmpty() -> {
                        if (error.isNullOrBlank()) Text("未找到可用平台。请先在服务器设置接收渠道。")
                        HermesButton(text = "重新读取", style = HermesButtonStyle.Text, onClick = reload)
                    }
                    else -> {
                        Text("这段对话会转到所选平台的主频道。频道成员可能看到对话内容。请核对接收方。")
                        if (!requested.isNullOrBlank() && cleanPlatforms.none { it.equals(requested, true) }) {
                            Text("未找到指定平台。请选择接收平台。", color = scheme.error)
                        }
                    }
                }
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
            HermesButton(
                text = if (busy) "转交中" else "确认转交",
                enabled = !busy && !loading && selectedPlatform.isNotBlank(),
                onClick = { onConfirm(selectedPlatform) },
            )
        },
        dismissButton = {
            HermesButton(text = "取消", style = HermesButtonStyle.Text, enabled = !busy, onClick = onDismiss)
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
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "撤销上一轮对话？",
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "先将原问题、附件和引用存为草稿，再从服务器移除上一轮问答。无法完整保存时不会撤销。已执行的工具操作不受影响。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                if (!error.isNullOrBlank()) {
                    SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = if (busy) "撤销中" else "确认撤销",
                style = HermesButtonStyle.Danger,
                enabled = !busy,
                onClick = onConfirm,
            )
        },
        dismissButton = {
            HermesButton(text = "取消", style = HermesButtonStyle.Text, enabled = !busy, onClick = onDismiss)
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
    onPrefillOnly: ((ChatMsg) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var picked by remember(candidates) { mutableStateOf<RewindCandidateItem?>(null) }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        shape = MaterialTheme.shapes.extraLarge,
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
                SettingsNoticeCard(text = "还没有可撤回的消息", tone = HermesBadgeTone.Neutral)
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
                                    "第 ${item.turnNumber} 轮 · 后续 ${item.subsequentTurns} 轮"
                                } else {
                                    "第 ${item.turnNumber} 轮 · 最近一次提问"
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
            shape = MaterialTheme.shapes.extraLarge,
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Text(
                    text = "从第 ${chosen.turnNumber} 轮继续",
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                )
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                            text = "新建分支",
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
                                onPrefillOnly(chosen.message)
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
