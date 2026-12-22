package app.hermes.android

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
    Memory("记忆与探索"),
}

@Immutable
internal data class SlashCommandSpec(
    val id: SlashCommandId,
    val command: String,
    val description: String,
    val category: SlashCommandCategory,
    val keywords: List<String>,
    val issue: ControlIssue? = null,
    val aliases: List<String> = emptyList(),
)

/**
 * Full upstream Hermes 1.0.8 slash command taxonomy (`desktop-slash-commands.ts` /
 * `desktop-slash-registry.json`) for Section E & Section N parity.
 * Kept alongside [SlashCommandId] so existing [ChatScreen] switches remain binary-compatible
 * until top-level wiring upgrades to [UpstreamSlashCommandOverlay].
 */
internal enum class UpstreamSlashCommandId(
    val command: String,
) {
    Btw("/btw"),
    Bg("/bg"),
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

internal enum class UpstreamSlashSurfaceKind {
    ComposerPrefix,
    ClientAction,
    WorkflowDispatch,
    GatewayRpc,
    Picker,
}

@Immutable
internal data class UpstreamSlashCommandSpec(
    val id: UpstreamSlashCommandId,
    val command: String,
    val aliases: List<String> = emptyList(),
    val description: String,
    val category: SlashCommandCategory,
    val surfaceKind: UpstreamSlashSurfaceKind,
    val rpcMethod: String? = null,
    val keywords: List<String> = emptyList(),
    val legacyId: SlashCommandId? = null,
    val issue: ControlIssue? = null,
) {
    val allCommandTokens: List<String>
        get() = listOf(command) + aliases
}

@Immutable
internal data class UpstreamSlashCapabilities(
    val legacy: SlashCommandCapabilities,
    val canRetryLastTurn: Boolean = legacy.canRewind,
    val canDiscardDraftOrQueue: Boolean = true,
    val canSteerRunning: Boolean = legacy.sessionAuthority && legacy.hasSession && legacy.isRunning,
    val canQueueNextTurn: Boolean = legacy.sessionAuthority && legacy.hasSession,
    val canBranchSession: Boolean = legacy.sessionAuthority && legacy.hasSession,
    val canOpenMemoryGraph: Boolean = legacy.sessionAuthority,
    val canInspectStatus: Boolean = legacy.sessionAuthority && legacy.hasSession,
    val canInspectAgents: Boolean = legacy.sessionAuthority,
    val canExportTranscript: Boolean = legacy.hasSession,
    val canRollbackCheckpoint: Boolean = legacy.sessionAuthority && legacy.hasSession,
    val canOpenPalette: Boolean = true,
) {
    fun issueFor(id: UpstreamSlashCommandId): ControlIssue? {
        if (id == UpstreamSlashCommandId.New) return if (legacy.canNewChat) null else ControlIssue.Denied
        if (id == UpstreamSlashCommandId.Stop) return if (legacy.isRunning) null else ControlIssue.Missing
        if (id == UpstreamSlashCommandId.Discard) return if (canDiscardDraftOrQueue) null else ControlIssue.Missing
        if (id == UpstreamSlashCommandId.Palette || id == UpstreamSlashCommandId.Help) {
            return if (canOpenPalette) null else ControlIssue.Missing
        }
        if (id == UpstreamSlashCommandId.Timestamps) return null
        legacy.routeIssue?.let { return it }
        if (!legacy.sessionAuthority) {
            return when (id) {
                UpstreamSlashCommandId.Save -> if (canExportTranscript) null else ControlIssue.NewSession
                UpstreamSlashCommandId.History -> if (legacy.hasSession) null else ControlIssue.NewSession
                else -> ControlIssue.Unsupported
            }
        }
        return when (id) {
            UpstreamSlashCommandId.Btw -> legacy.issueFor(SlashCommandId.Btw)
            UpstreamSlashCommandId.Bg -> legacy.issueFor(SlashCommandId.Bg)
            UpstreamSlashCommandId.Moa -> legacy.issueFor(SlashCommandId.Moa)
            UpstreamSlashCommandId.Goal -> legacy.issueFor(SlashCommandId.Goal)
            UpstreamSlashCommandId.Loop -> legacy.issueFor(SlashCommandId.Loop)
            UpstreamSlashCommandId.Plan -> legacy.issueFor(SlashCommandId.Plan)
            UpstreamSlashCommandId.Refine -> legacy.issueFor(SlashCommandId.Refine)
            UpstreamSlashCommandId.Handoff -> legacy.issueFor(SlashCommandId.Handoff)
            UpstreamSlashCommandId.Compact -> legacy.issueFor(SlashCommandId.Compact)
            UpstreamSlashCommandId.Undo -> legacy.issueFor(SlashCommandId.Undo)
            UpstreamSlashCommandId.Rewind -> legacy.issueFor(SlashCommandId.Rewind)
            UpstreamSlashCommandId.Context -> legacy.issueFor(SlashCommandId.Context)
            UpstreamSlashCommandId.Model -> legacy.issueFor(SlashCommandId.Model)
            UpstreamSlashCommandId.Fast -> legacy.issueFor(SlashCommandId.Fast)
            UpstreamSlashCommandId.Reasoning ->
                if (legacy.canSwitchReasoning) null else legacy.modelIssue ?: ControlIssue.Model
            UpstreamSlashCommandId.Retry ->
                when {
                    !legacy.hasSession -> ControlIssue.NewSession
                    legacy.isRunning -> ControlIssue.Busy
                    !canRetryLastTurn -> ControlIssue.Missing
                    else -> null
                }
            UpstreamSlashCommandId.Steer ->
                when {
                    !legacy.hasSession -> ControlIssue.NewSession
                    !legacy.isRunning -> ControlIssue.Missing
                    !canSteerRunning -> ControlIssue.Unsupported
                    else -> null
                }
            UpstreamSlashCommandId.Queue ->
                when {
                    !legacy.hasSession -> ControlIssue.NewSession
                    !canQueueNextTurn -> ControlIssue.Unsupported
                    else -> null
                }
            UpstreamSlashCommandId.Branch ->
                when {
                    !legacy.hasSession -> ControlIssue.NewSession
                    legacy.isRunning -> ControlIssue.Busy
                    !canBranchSession -> ControlIssue.Unsupported
                    else -> null
                }
            UpstreamSlashCommandId.Journey ->
                if (canOpenMemoryGraph) null else ControlIssue.Unsupported
            UpstreamSlashCommandId.Status ->
                when {
                    !legacy.hasSession -> ControlIssue.NewSession
                    !canInspectStatus -> ControlIssue.Unsupported
                    else -> null
                }
            UpstreamSlashCommandId.History ->
                if (legacy.hasSession) null else ControlIssue.NewSession
            UpstreamSlashCommandId.Agents ->
                if (canInspectAgents) null else ControlIssue.Unsupported
            UpstreamSlashCommandId.Title ->
                if (legacy.hasSession) null else ControlIssue.NewSession
            UpstreamSlashCommandId.Save ->
                if (canExportTranscript) null else ControlIssue.NewSession
            UpstreamSlashCommandId.Rollback ->
                when {
                    !legacy.hasSession -> ControlIssue.NewSession
                    legacy.isRunning -> ControlIssue.Busy
                    !canRollbackCheckpoint -> ControlIssue.Unsupported
                    else -> null
                }
            UpstreamSlashCommandId.New,
            UpstreamSlashCommandId.Stop,
            UpstreamSlashCommandId.Discard,
            UpstreamSlashCommandId.Timestamps,
            UpstreamSlashCommandId.Palette,
            UpstreamSlashCommandId.Help,
            -> null
        }
    }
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
    val handoffPlatforms: List<String> = emptyList(),
    val hasSession: Boolean = true,
    val routeIssue: ControlIssue? = null,
    val modelIssue: ControlIssue? = null,
    val fastIssue: ControlIssue? = null,
    val contextIssue: ControlIssue? = null,
)

private val SAFE_SLASH_WHITELIST: List<SlashCommandSpec> =
    listOf(
        SlashCommandSpec(
            id = SlashCommandId.Btw,
            command = "/btw",
            description = "临时提问 · 不保存到对话",
            category = SlashCommandCategory.Ask,
            keywords = listOf("btw", "旁路", "顺便", "插问", "side"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Bg,
            command = "/bg",
            description = "在后台执行",
            category = SlashCommandCategory.Ask,
            keywords = listOf("bg", "background", "后台", "异步"),
            aliases = listOf("/background"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Moa,
            command = "/moa",
            description = "综合多个模型的回答",
            category = SlashCommandCategory.Ask,
            keywords = listOf("moa", "多模型", "合成", "聚合"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Goal,
            command = "/goal",
            description = "设定长期目标",
            category = SlashCommandCategory.Ask,
            keywords = listOf("goal", "目标", "长程", "推进"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Loop,
            command = "/loop",
            description = "循环执行",
            category = SlashCommandCategory.Ask,
            keywords = listOf("loop", "循环", "反复", "校验"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Plan,
            command = "/plan",
            description = "先制定计划",
            category = SlashCommandCategory.Ask,
            keywords = listOf("plan", "规划", "方案", "计划"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Refine,
            command = "/refine",
            description = "复盘对话，可能更新服务器记忆和技能",
            category = SlashCommandCategory.Session,
            keywords = listOf("refine", "复盘", "记忆", "技能"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Handoff,
            command = "/handoff",
            description = "转交会话",
            category = SlashCommandCategory.Session,
            keywords = listOf("handoff", "转交", "渠道"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Compact,
            command = "/compact",
            description = "压缩上下文",
            category = SlashCommandCategory.Session,
            keywords = listOf("compact", "compress", "压缩", "整理", "释放"),
            aliases = listOf("/compress"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Undo,
            command = "/undo",
            description = "撤销上一轮",
            category = SlashCommandCategory.Session,
            keywords = listOf("undo", "撤销", "撤回", "上一轮"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Rewind,
            command = "/rewind",
            description = "从某一轮重新开始",
            category = SlashCommandCategory.Session,
            keywords = listOf("rewind", "回退", "倒带", "历史", "重来"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Context,
            command = "/context",
            description = "上下文用量",
            category = SlashCommandCategory.Parameters,
            keywords = listOf("context", "ctx", "token", "上下文", "用量", "缓存", "stats"),
            aliases = listOf("/ctx"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Model,
            command = "/model",
            description = "切换模型",
            category = SlashCommandCategory.Parameters,
            keywords = listOf("model", "模型", "切换"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Fast,
            command = "/fast",
            description = "切换极速模式",
            category = SlashCommandCategory.Parameters,
            keywords = listOf("fast", "极速", "快速", "speed", "tier"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.New,
            command = "/new",
            description = "新建会话",
            category = SlashCommandCategory.Session,
            keywords = listOf("new", "reset", "clear", "新建", "新会话", "清空"),
            aliases = listOf("/reset", "/clear"),
        ),
        SlashCommandSpec(
            id = SlashCommandId.Stop,
            command = "/stop",
            description = "停止回复",
            category = SlashCommandCategory.Session,
            keywords = listOf("stop", "停止", "中止", "取消"),
        ),
    )

internal val UPSTREAM_SLASH_CATALOG: List<UpstreamSlashCommandSpec> =
    listOf(
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Btw,
            command = "/btw",
            description = "临时提问 · 不保存到对话",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.ComposerPrefix,
            rpcMethod = "prompt.btw",
            keywords = listOf("btw", "旁路", "顺便", "插问", "side"),
            legacyId = SlashCommandId.Btw,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Bg,
            command = "/bg",
            aliases = listOf("/background"),
            description = "在后台执行任务",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.ComposerPrefix,
            rpcMethod = "prompt.background",
            keywords = listOf("bg", "background", "后台", "异步"),
            legacyId = SlashCommandId.Bg,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Steer,
            command = "/steer",
            aliases = listOf("/s"),
            description = "在当前工具调用后插话引导",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.ComposerPrefix,
            rpcMethod = "session.steer",
            keywords = listOf("steer", "s", "插话", "引导", "纠偏"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Queue,
            command = "/queue",
            aliases = listOf("/q"),
            description = "加入下一轮待发队列",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.ComposerPrefix,
            keywords = listOf("queue", "q", "排队", "队列"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Moa,
            command = "/moa",
            description = "综合多个模型的回答",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("moa", "多模型", "合成", "聚合"),
            legacyId = SlashCommandId.Moa,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Goal,
            command = "/goal",
            description = "设定长期目标",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("goal", "目标", "长程", "推进"),
            legacyId = SlashCommandId.Goal,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Loop,
            command = "/loop",
            description = "循环执行与校验",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("loop", "循环", "反复", "校验"),
            legacyId = SlashCommandId.Loop,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Plan,
            command = "/plan",
            description = "先制定执行计划",
            category = SlashCommandCategory.Ask,
            surfaceKind = UpstreamSlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("plan", "规划", "方案", "计划"),
            legacyId = SlashCommandId.Plan,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Refine,
            command = "/refine",
            description = "复盘对话并提炼记忆与技能",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.WorkflowDispatch,
            rpcMethod = "command.dispatch",
            keywords = listOf("refine", "复盘", "记忆", "技能"),
            legacyId = SlashCommandId.Refine,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Retry,
            command = "/retry",
            description = "重新发送上一条提问",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("retry", "重试", "重发", "重新生成"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Stop,
            command = "/stop",
            description = "停止当前回复与后台子任务",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "session.interrupt",
            keywords = listOf("stop", "停止", "中止", "取消"),
            legacyId = SlashCommandId.Stop,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Discard,
            command = "/discard",
            description = "丢弃当前草稿、引用与待发输入",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("discard", "丢弃", "清空草稿", "放弃"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Undo,
            command = "/undo",
            description = "撤销上一轮问答",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "session.mutate",
            keywords = listOf("undo", "撤销", "撤回", "上一轮"),
            legacyId = SlashCommandId.Undo,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Rewind,
            command = "/rewind",
            description = "从历史某一轮重新开始",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "session.mutate",
            keywords = listOf("rewind", "回退", "倒带", "历史", "重来"),
            legacyId = SlashCommandId.Rewind,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Compact,
            command = "/compact",
            aliases = listOf("/compress"),
            description = "压缩上下文",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "session.compress",
            keywords = listOf("compact", "compress", "压缩", "整理", "释放"),
            legacyId = SlashCommandId.Compact,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Handoff,
            command = "/handoff",
            description = "转交会话到其他渠道",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "handoff.request",
            keywords = listOf("handoff", "转交", "渠道"),
            legacyId = SlashCommandId.Handoff,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Branch,
            command = "/branch",
            aliases = listOf("/fork"),
            description = "从当前消息创建新分支会话",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "session.mutate",
            keywords = listOf("branch", "fork", "分支", "派生"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.New,
            command = "/new",
            aliases = listOf("/reset", "/clear"),
            description = "新建会话",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("new", "reset", "clear", "新建", "新会话"),
            legacyId = SlashCommandId.New,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Journey,
            command = "/journey",
            aliases = listOf("/learning", "/memory-graph"),
            description = "打开记忆星图、学习记录与成长轨迹",
            category = SlashCommandCategory.Memory,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("journey", "learning", "memory-graph", "starmap", "星图", "记忆图谱", "成长", "学习"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Context,
            command = "/context",
            aliases = listOf("/ctx"),
            description = "查看上下文 Token 用量明细",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.GatewayRpc,
            rpcMethod = "session.context_breakdown",
            keywords = listOf("context", "ctx", "token", "上下文", "用量", "缓存", "stats"),
            legacyId = SlashCommandId.Context,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Status,
            command = "/status",
            description = "查看当前会话状态",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.GatewayRpc,
            rpcMethod = "session.status",
            keywords = listOf("status", "状态", "运行状态"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.History,
            command = "/history",
            description = "查看会话提问时间轴与历史",
            category = SlashCommandCategory.Memory,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("history", "历史", "时间轴", "timeline"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Agents,
            command = "/agents",
            aliases = listOf("/tasks"),
            description = "查看活跃子代理与后台任务",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.GatewayRpc,
            rpcMethod = "subagent.roster",
            keywords = listOf("agents", "tasks", "子代理", "子任务", "后台任务"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Model,
            command = "/model",
            description = "切换当前模型",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.Picker,
            keywords = listOf("model", "模型", "切换"),
            legacyId = SlashCommandId.Model,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Reasoning,
            command = "/reasoning",
            description = "调整思考强度或展开状态",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("reasoning", "思考", "推理", "深度"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Fast,
            command = "/fast",
            description = "切换极速模式",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("fast", "极速", "快速", "speed", "tier"),
            legacyId = SlashCommandId.Fast,
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Title,
            command = "/title",
            description = "重命名当前会话标题",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("title", "标题", "重命名"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Timestamps,
            command = "/timestamps",
            aliases = listOf("/ts"),
            description = "切换消息时间戳显示",
            category = SlashCommandCategory.Parameters,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("timestamps", "ts", "时间", "时间戳"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Save,
            command = "/save",
            description = "导出当前对话记录（md/html/json）",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            rpcMethod = "session.export",
            keywords = listOf("save", "export", "保存", "导出"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Rollback,
            command = "/rollback",
            description = "查看或恢复文件检查点",
            category = SlashCommandCategory.Session,
            surfaceKind = UpstreamSlashSurfaceKind.GatewayRpc,
            rpcMethod = "rollback.list",
            keywords = listOf("rollback", "checkpoint", "检查点", "回滚"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Palette,
            command = "/palette",
            description = "打开全局搜索与命令面板",
            category = SlashCommandCategory.Memory,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
            keywords = listOf("palette", "search", "命令面板", "全局搜索"),
        ),
        UpstreamSlashCommandSpec(
            id = UpstreamSlashCommandId.Help,
            command = "/help",
            description = "查看可用斜杠指令",
            category = SlashCommandCategory.Memory,
            surfaceKind = UpstreamSlashSurfaceKind.ClientAction,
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

internal fun SlashCommandCapabilities.issueFor(id: SlashCommandId): ControlIssue? {
    if (id == SlashCommandId.New) return if (canNewChat) null else ControlIssue.Denied
    if (id == SlashCommandId.Stop) return if (isRunning) null else ControlIssue.Missing
    routeIssue?.let { return it }
    if (!sessionAuthority) return ControlIssue.Unsupported
    if (id == SlashCommandId.Model) return modelIssue ?: if (canSwitchModel) null else ControlIssue.Unsupported
    if (!hasSession) return ControlIssue.NewSession
    if (isRunning &&
        id in
        setOf(
            SlashCommandId.Compact,
            SlashCommandId.Undo,
            SlashCommandId.Rewind,
            SlashCommandId.Fast,
            SlashCommandId.Handoff,
            SlashCommandId.Moa,
            SlashCommandId.Plan,
            SlashCommandId.Refine,
        )
    ) {
        return ControlIssue.Busy
    }

    fun workflow() =
        isSafeWorkflowDispatchName(id.command) &&
            supportedWorkflowCommands.any { it.trim().removePrefix("/").equals(id.command.removePrefix("/"), ignoreCase = true) }
    return when (id) {
        SlashCommandId.Btw -> if (canBtw) null else ControlIssue.Unsupported
        SlashCommandId.Bg -> if (canBackground) null else ControlIssue.Unsupported
        SlashCommandId.Moa -> if (canMoa || workflow()) null else ControlIssue.Unsupported
        SlashCommandId.Goal, SlashCommandId.Loop, SlashCommandId.Plan, SlashCommandId.Refine ->
            if (workflow()) null else ControlIssue.Unsupported
        SlashCommandId.Handoff -> if (handoffPlatforms.any { it.isNotBlank() }) null else ControlIssue.Missing
        SlashCommandId.Compact -> if (canCompact) null else contextIssue ?: ControlIssue.Missing
        SlashCommandId.Context -> if (canViewContext) null else contextIssue ?: ControlIssue.Missing
        SlashCommandId.Undo, SlashCommandId.Rewind -> if (canRewind) null else ControlIssue.Missing
        SlashCommandId.Fast -> fastIssue ?: if (canToggleFast) null else ControlIssue.Model
        SlashCommandId.Model, SlashCommandId.New, SlashCommandId.Stop -> null
    }
}

internal fun availableSlashCommands(capabilities: SlashCommandCapabilities): List<SlashCommandSpec> =
    SAFE_SLASH_WHITELIST.filter { capabilities.issueFor(it.id) == null }

/** Only an exact public command (or its official alias) is a shortcut. Arbitrary prose and paths stay ordinary text. */
internal fun typedSlashCommand(
    input: String,
    capabilities: SlashCommandCapabilities,
): SlashCommandSpec? {
    val trimmed = input.trimStart()
    if (!trimmed.startsWith('/')) return null
    val token = trimmed.takeWhile { !it.isWhitespace() }
    val spec =
        SAFE_SLASH_WHITELIST.firstOrNull { item ->
            token.equals(item.command, ignoreCase = true) ||
                item.aliases.any { alias -> token.equals(alias, ignoreCase = true) }
        } ?: return null
    return spec.copy(issue = capabilities.issueFor(spec.id))
}

internal fun filterSlashCommands(
    input: String,
    capabilities: SlashCommandCapabilities,
    category: SlashCommandCategory = SlashCommandCategory.All,
): List<SlashCommandSpec> {
    val query = extractSlashOverlayQuery(input)?.trim()?.lowercase() ?: return emptyList()
    if (query in BLOCKED_SLASH_COMMAND_NAMES) return emptyList()
    val allowed =
        SAFE_SLASH_WHITELIST
            .map { spec -> spec.copy(issue = capabilities.issueFor(spec.id)) }
            .sortedBy { it.issue != null }
    val matched =
        if (query.isEmpty()) {
            allowed
        } else {
            allowed.filter { spec ->
                val cmdName = spec.command.removePrefix("/").lowercase()
                cmdName.startsWith(query) ||
                    cmdName.contains(query) ||
                    spec.aliases.any { alias -> alias.removePrefix("/").lowercase().contains(query) } ||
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

internal fun availableUpstreamSlashCommands(capabilities: UpstreamSlashCapabilities): List<UpstreamSlashCommandSpec> =
    UPSTREAM_SLASH_CATALOG.filter { capabilities.issueFor(it.id) == null }

internal fun typedUpstreamSlashCommand(
    input: String,
    capabilities: UpstreamSlashCapabilities,
): UpstreamSlashCommandSpec? {
    val trimmed = input.trimStart()
    if (!trimmed.startsWith('/')) return null
    val token = trimmed.takeWhile { !it.isWhitespace() }
    val bare = token.removePrefix("/").lowercase()
    if (bare in BLOCKED_SLASH_COMMAND_NAMES) return null
    val spec =
        UPSTREAM_SLASH_CATALOG.firstOrNull { item ->
            item.allCommandTokens.any { candidate -> token.equals(candidate, ignoreCase = true) }
        } ?: return null
    return spec.copy(issue = capabilities.issueFor(spec.id))
}

internal fun filterUpstreamSlashCommands(
    input: String,
    capabilities: UpstreamSlashCapabilities,
    category: SlashCommandCategory = SlashCommandCategory.All,
): List<UpstreamSlashCommandSpec> {
    val query = extractSlashOverlayQuery(input)?.trim()?.lowercase() ?: return emptyList()
    if (query in BLOCKED_SLASH_COMMAND_NAMES) return emptyList()
    val allowed =
        UPSTREAM_SLASH_CATALOG
            .map { spec -> spec.copy(issue = capabilities.issueFor(spec.id)) }
            .sortedBy { it.issue != null }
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
internal fun UpstreamSlashCommandOverlay(
    input: String,
    capabilities: UpstreamSlashCapabilities,
    onSelect: (UpstreamSlashCommandSpec) -> Unit,
    modifier: Modifier = Modifier,
) {
    val query = extractSlashOverlayQuery(input) ?: return
    val allMatched = remember(input, capabilities) { filterUpstreamSlashCommands(input, capabilities, SlashCommandCategory.All) }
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
                modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
            ) {
                items(visibleCommands, key = { it.id.name }) { spec ->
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
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(enabled = spec.issue == null, role = Role.Button, onClick = { onSelect(spec) })
                                .semantics {
                                    role = Role.Button
                                    contentDescription =
                                        listOfNotNull(displayCommand, spec.description, spec.issue?.reason).joinToString("，")
                                }.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column {
                            Text(
                                text = displayCommand,
                                style = HermesCodeTextStyle.copy(fontWeight = FontWeight.SemiBold),
                                color = if (spec.issue == null) scheme.primary else scheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            if (aliasHint.isNotEmpty()) {
                                Text(
                                    text = aliasHint,
                                    style = typography.labelSmall,
                                    color = scheme.onSurfaceVariant.copy(alpha = 0.72f),
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            text = spec.issue?.let { "${spec.description} · ${it.reason}" } ?: spec.description,
                            style = typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = if (spec.issue == null) 1 else 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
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
    val showCategoryTabs = distinctCategories.size >= 2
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
                                .clickable(enabled = spec.issue == null, role = Role.Button, onClick = { onSelect(spec) })
                                .semantics {
                                    role = Role.Button
                                    contentDescription = listOfNotNull(spec.command, spec.description, spec.issue?.reason).joinToString("，")
                                }.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = highlightedCmd,
                            style = HermesCodeTextStyle.copy(fontWeight = FontWeight.SemiBold),
                            color = if (spec.issue == null) scheme.primary else scheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        Text(
                            text = spec.issue?.let { "${spec.description} · ${it.reason}" } ?: spec.description,
                            style = typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = if (spec.issue == null) 1 else 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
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
            text = "临时提问 · 不保存到对话",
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
                    text = "移除上一轮问答，原问题会回到输入框。",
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
            shape = RoundedCornerShape(28.dp),
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Text(
                    text = "从第 ${chosen.turnNumber} 轮继续",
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
