package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.Instant
import java.time.OffsetDateTime

private const val EPOCH_MS_THRESHOLD: Long = 100_000_000_000L

/**
 * Normalizes Hermes timestamps that may arrive as Unix epoch seconds, Unix epoch milliseconds,
 * numeric strings, or ISO-8601 strings into epoch milliseconds.
 */
internal fun normalizeEpochMillis(raw: Any?): Long? =
    when (raw) {
        null, JSONObject.NULL -> null
        is Number -> {
            val v = raw.toDouble()
            if (!v.isFinite() || v <= 0.0) {
                null
            } else {
                val asLong = v.toLong()
                if (asLong >= EPOCH_MS_THRESHOLD) asLong else (v * 1000.0).toLong()
            }
        }
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                null
            } else {
                val numeric = trimmed.toDoubleOrNull()
                if (numeric != null) {
                    normalizeEpochMillis(numeric)
                } else {
                    runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()
                        ?: runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()
                }
            }
        }
        else -> null
    }

internal enum class CommandCenterCategory(
    val label: String,
) {
    APPROVAL("待审批"),
    CLARIFICATION("待澄清"),
    DELIVERY_ERROR("投递异常"),
    ACTIVE_RUN("执行中"),
    SUBAGENT("子代理"),
    BACKGROUND_PROCESS("后台进程"),
    SCHEDULED_RESULT("定时结果"),
    COMPLETED("已完成"),
    FAILED("执行失败"),
    INTERRUPTED("已中断"),
}

internal enum class CommandCenterStage(
    val label: String,
    val tone: HermesBadgeTone,
) {
    RUNNING("执行中", HermesBadgeTone.Primary),
    WAITING_INPUT("等待输入", HermesBadgeTone.Warning),
    UNCONFIRMED("状态待核对", HermesBadgeTone.Warning),
    QUEUED("排队中", HermesBadgeTone.Neutral),
    THINKING("思考中", HermesBadgeTone.Primary),
    TOOL_CALLING("调用工具", HermesBadgeTone.Primary),
    DELEGATING("子代理协作", HermesBadgeTone.Secondary),
    STREAMING("生成回复", HermesBadgeTone.Primary),
    WAITING_APPROVAL("等待审批", HermesBadgeTone.Warning),
    WAITING_CLARIFICATION("等待澄清", HermesBadgeTone.Warning),
    RUNNING_PROCESS("后台运行", HermesBadgeTone.Secondary),
    COMPLETED("已完成", HermesBadgeTone.Success),
    FAILED("失败", HermesBadgeTone.Danger),
    INTERRUPTED("已中断", HermesBadgeTone.Neutral),
    DELIVERY_ERROR("投递失败", HermesBadgeTone.Danger),
}

internal enum class CommandCenterFilter(
    val label: String,
) {
    ALL("全部"),
    ACTIVE("运行中"),
    ATTENTION("待处理"),
    SCHEDULED("定时结果"),
    COMPLETED("已完成"),
    FAILURES("异常"),
}

internal enum class CommandCenterGroupBy(
    val label: String,
) {
    PRIORITY("按优先级"),
    SERVER("按服务器"),
    AGENT("按 Agent"),
}

@Immutable
internal data class CommandCenterSource(
    val serverId: String,
    val serverLabel: String,
    val profile: String,
    val agentLabel: String,
    val sessionId: String? = null,
    val sessionTitle: String = "",
    val roomKey: String? = null,
    val jobId: String? = null,
    val subagentId: String? = null,
    val processId: String? = null,
    val requestId: String? = null,
    val owner: TaskOwner? = null,
    val location: TaskLocation? = null,
    val process: BackgroundProcessEntry? = null,
    val child: SubagentRosterItem? = null,
    val runId: String? = null,
    val prompt: Part? = null,
    val result: TaskResult? = null,
    val schedule: RoutinesInboxItem? = null,
) {
    val breadcrumb: String
        get() =
            listOf(
                serverLabel.ifBlank { serverId },
                agentLabel.ifBlank { "@$profile" },
                sessionTitle.takeIf(String::isNotBlank),
            ).filterNotNull().joinToString(" · ")
}

@Immutable
internal data class CommandCenterItem(
    val id: String,
    val dedupKey: String,
    val source: CommandCenterSource,
    val category: CommandCenterCategory,
    val stage: CommandCenterStage,
    val title: String,
    val subtitle: String = "",
    val detail: String = "",
    val progressFraction: Float? = null,
    val subagentCount: Int = 0,
    val activeSubagentCount: Int = 0,
    val backgroundProcessCount: Int = 0,
    val artifactCount: Int = 0,
    val unread: Boolean = false,
    val expired: Boolean = false,
    val updatedAtEpochMs: Long = 0L,
    val expiresAtEpochMs: Long? = null,
    val canJumpToSource: Boolean = true,
    val canContinue: Boolean = false,
    val canModify: Boolean = false,
    val canStop: Boolean = false,
    val canMarkRead: Boolean = false,
    val canOpenArtifacts: Boolean = false,
    val canApproveOrRespond: Boolean = false,
) {
    val isActive: Boolean
        get() =
            !expired &&
                category in
                setOf(CommandCenterCategory.ACTIVE_RUN, CommandCenterCategory.SUBAGENT, CommandCenterCategory.BACKGROUND_PROCESS) &&
                stage !in
                setOf(
                    CommandCenterStage.COMPLETED,
                    CommandCenterStage.FAILED,
                    CommandCenterStage.INTERRUPTED,
                    CommandCenterStage.UNCONFIRMED,
                )

    val needsAttention: Boolean
        get() =
            !expired &&
                category in setOf(CommandCenterCategory.APPROVAL, CommandCenterCategory.CLARIFICATION, CommandCenterCategory.DELIVERY_ERROR)
}

@Immutable
internal data class CommandCenterCounts(
    val activeRuns: Int = 0,
    val activeSubagents: Int = 0,
    val backgroundProcesses: Int = 0,
    val pendingApprovals: Int = 0,
    val pendingClarifications: Int = 0,
    val deliveryErrors: Int = 0,
    val failedRuns: Int = 0,
    val unreadScheduled: Int = 0,
    val interruptedRuns: Int = 0,
) {
    val totalIssues: Int get() = failedRuns + interruptedRuns + deliveryErrors
    val totalActive: Int get() = activeRuns + activeSubagents + backgroundProcesses
    val totalAttention: Int get() = pendingApprovals + pendingClarifications + deliveryErrors
}

@Immutable
internal data class CommandCenterSnapshot(
    val items: List<CommandCenterItem> = emptyList(),
    val counts: CommandCenterCounts = CommandCenterCounts(),
    val servers: List<Pair<String, String>> = emptyList(),
    val agents: List<Pair<String, String>> = emptyList(),
    val lastSyncedEpochMs: Long = 0L,
    val errorsByServer: Map<String, String> = emptyMap(),
    val localSlice: CommandCenterServerSlice? = null,
)

internal sealed interface CommandCenterAction {
    val item: CommandCenterItem

    data class JumpToSource(
        override val item: CommandCenterItem,
    ) : CommandCenterAction

    data class ApproveOrRespond(
        override val item: CommandCenterItem,
    ) : CommandCenterAction

    data class ContinueTask(
        override val item: CommandCenterItem,
    ) : CommandCenterAction

    data class ModifyTask(
        override val item: CommandCenterItem,
    ) : CommandCenterAction

    data class StopTask(
        override val item: CommandCenterItem,
    ) : CommandCenterAction

    data class OpenArtifacts(
        override val item: CommandCenterItem,
    ) : CommandCenterAction

    data class MarkRead(
        override val item: CommandCenterItem,
        val read: Boolean,
    ) : CommandCenterAction
}

@Immutable
internal data class CommandCenterRunInput(
    val runId: String,
    val profile: String,
    val agentLabel: String = "",
    val sessionId: String,
    val sessionTitle: String = "",
    val stage: CommandCenterStage,
    val title: String,
    val detail: String = "",
    val progressFraction: Float? = null,
    val subagentCount: Int = 0,
    val activeSubagentCount: Int = 0,
    val backgroundProcessCount: Int = 0,
    val artifactCount: Int = 0,
    val updatedAtEpochMs: Long = 0L,
    val unread: Boolean = false,
    val canContinue: Boolean = false,
    val canModify: Boolean = false,
    val location: TaskLocation? = null,
    val result: TaskResult? = null,
    val canStop: Boolean = true,
)

@Immutable
internal data class CommandCenterApprovalInput(
    val requestId: String,
    val profile: String,
    val agentLabel: String = "",
    val sessionId: String? = null,
    val sessionTitle: String = "",
    val roomKey: String? = null,
    val summary: String,
    val detail: String = "",
    val createdAtEpochMs: Long = 0L,
    val expiresAtEpochMs: Long? = null,
    val location: TaskLocation? = null,
    val prompt: Part? = null,
)

@Immutable
internal data class CommandCenterClarifyInput(
    val requestId: String,
    val profile: String,
    val agentLabel: String = "",
    val sessionId: String? = null,
    val sessionTitle: String = "",
    val question: String,
    val pendingQuestionCount: Int = 1,
    val createdAtEpochMs: Long = 0L,
    val expiresAtEpochMs: Long? = null,
    val location: TaskLocation? = null,
    val prompt: Part? = null,
)

@Immutable
internal data class CommandCenterDeliveryErrorInput(
    val deliveryId: String,
    val profile: String,
    val agentLabel: String = "",
    val sessionId: String? = null,
    val sessionTitle: String = "",
    val channelLabel: String,
    val errorSummary: String,
    val occurredAtEpochMs: Long = 0L,
    val canRetryOrContinue: Boolean = true,
)

@Immutable
internal data class CommandCenterServerSlice(
    val serverId: String,
    val serverLabel: String,
    val allowedProfiles: Set<String>,
    val runs: List<CommandCenterRunInput> = emptyList(),
    val approvals: List<CommandCenterApprovalInput> = emptyList(),
    val clarifications: List<CommandCenterClarifyInput> = emptyList(),
    val subagents: List<SubagentRosterItem> = emptyList(),
    val processes: List<BackgroundProcessEntry> = emptyList(),
    val scheduledResults: List<RoutinesInboxItem> = emptyList(),
    val deliveryErrors: List<CommandCenterDeliveryErrorInput> = emptyList(),
    val agentLabels: Map<String, String> = emptyMap(),
    val serverError: String? = null,
    val owners: Map<String, TaskOwner> = emptyMap(),
    val parentRuns: Map<Pair<String, String>, TaskLocation> = emptyMap(),
    val authoritativeActiveProfiles: Set<String> = emptySet(),
    val authoritativeScheduledProfiles: Set<String> = emptySet(),
    val authoritativeSubagentProfiles: Set<String> = emptySet(),
    val authoritativeProcessProfiles: Set<String> = emptySet(),
    val authoritativeApprovalProfiles: Set<String> = emptySet(),
    val truncatedScheduledProfiles: Set<String> = emptySet(),
    val deniedProfiles: Set<String> = emptySet(),
)

internal object CommandCenterAggregator {
    fun aggregate(
        slices: List<CommandCenterServerSlice>,
        nowEpochMs: Long = System.currentTimeMillis(),
        markedReadIds: Set<String> = emptySet(),
        markedUnreadIds: Set<String> = emptySet(),
    ): CommandCenterSnapshot {
        val byDedup = LinkedHashMap<String, CommandCenterItem>()
        val servers = LinkedHashMap<String, String>()
        val agents = LinkedHashMap<String, String>()
        val errorsByServer = LinkedHashMap<String, String>()
        val attentionSessions = HashSet<Triple<String, String, String>>()

        fun putDeduped(candidate: CommandCenterItem) {
            val existing = byDedup[candidate.dedupKey]
            if (existing == null || shouldReplace(existing, candidate)) {
                byDedup[candidate.dedupKey] = candidate
            }
        }

        for (slice in slices) {
            servers[slice.serverId] = slice.serverLabel.ifBlank { slice.serverId }
            slice.serverError?.takeIf(String::isNotBlank)?.let { errorsByServer[slice.serverId] = sanitizeFreeTextHostPaths(it) }

            fun allowed(profile: String): Boolean =
                profile.isNotBlank() &&
                    profile in slice.allowedProfiles &&
                    (
                        slice.owners.isEmpty() ||
                            slice.owners[profile]?.let {
                                it.profile == profile && it.server.trimEnd('/') == slice.serverId.trimEnd('/')
                            } == true
                    )

            fun itemId(
                kind: String,
                profile: String,
                sid: String?,
                entity: String?,
                room: String? = null,
            ): String = taskKey(kind, slice.serverId, slice.owners[profile]?.account, profile, sid, room, entity)

            fun labelFor(
                profile: String,
                explicit: String = "",
            ): String {
                val resolved = explicit.ifBlank { slice.agentLabels[profile].orEmpty() }.ifBlank { profile }
                agents[taskProfileKey(slice.serverId, profile)] =
                    listOf(resolved, slice.serverLabel).filter { it.isNotBlank() }.joinToString(" · ")
                return resolved
            }

            // 1. Approvals
            for (approval in slice.approvals) {
                if (!allowed(approval.profile)) continue
                val expired = approval.expiresAtEpochMs != null && approval.expiresAtEpochMs <= nowEpochMs
                if (!expired && !approval.sessionId.isNullOrBlank()) {
                    attentionSessions.add(Triple(slice.serverId, approval.profile, approval.sessionId))
                }
                val id = itemId("approval", approval.profile, approval.sessionId, approval.requestId, approval.roomKey)
                val dedup = id
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = approval.profile,
                                owner = slice.owners[approval.profile],
                                location = approval.location,
                                prompt = approval.prompt,
                                agentLabel = labelFor(approval.profile, approval.agentLabel),
                                sessionId = approval.sessionId,
                                sessionTitle = approval.sessionTitle,
                                roomKey = approval.roomKey,
                                requestId = approval.requestId,
                            ),
                        category = CommandCenterCategory.APPROVAL,
                        stage = CommandCenterStage.WAITING_APPROVAL,
                        title = sanitizeFreeTextHostPaths(approval.summary).ifBlank { "待审批操作" },
                        subtitle = if (expired) "审批请求已过期" else "等待确认执行",
                        detail = sanitizeFreeTextHostPaths(approval.detail),
                        unread = !expired && id !in markedReadIds,
                        expired = expired,
                        updatedAtEpochMs = approval.createdAtEpochMs,
                        expiresAtEpochMs = approval.expiresAtEpochMs,
                        canJumpToSource =
                            !approval.sessionId.isNullOrBlank() || approval.location != null || !approval.roomKey.isNullOrBlank(),
                        canApproveOrRespond = !expired && (slice.owners.isEmpty() || approval.prompt != null),
                    ),
                )
            }

            // 2. Clarifications
            for (clarify in slice.clarifications) {
                if (!allowed(clarify.profile)) continue
                val expired = clarify.expiresAtEpochMs != null && clarify.expiresAtEpochMs <= nowEpochMs
                if (!expired && !clarify.sessionId.isNullOrBlank()) {
                    attentionSessions.add(Triple(slice.serverId, clarify.profile, clarify.sessionId))
                }
                val id = itemId("clarify", clarify.profile, clarify.sessionId, clarify.requestId)
                val dedup = id
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = clarify.profile,
                                owner = slice.owners[clarify.profile],
                                location = clarify.location,
                                prompt = clarify.prompt,
                                agentLabel = labelFor(clarify.profile, clarify.agentLabel),
                                sessionId = clarify.sessionId,
                                sessionTitle = clarify.sessionTitle,
                                requestId = clarify.requestId,
                            ),
                        category = CommandCenterCategory.CLARIFICATION,
                        stage = CommandCenterStage.WAITING_CLARIFICATION,
                        title = sanitizeFreeTextHostPaths(clarify.question).ifBlank { "Agent 需要你补充信息" },
                        subtitle =
                            when {
                                expired -> "追问已过期"
                                clarify.pendingQuestionCount > 1 -> "共 ${clarify.pendingQuestionCount} 项待回答问题"
                                else -> "等待回复澄清"
                            },
                        unread = !expired && id !in markedReadIds,
                        expired = expired,
                        updatedAtEpochMs = clarify.createdAtEpochMs,
                        expiresAtEpochMs = clarify.expiresAtEpochMs,
                        canJumpToSource = !clarify.sessionId.isNullOrBlank() || clarify.location != null,
                        canApproveOrRespond = !expired && (slice.owners.isEmpty() || clarify.prompt != null),
                    ),
                )
            }

            // 3. Delivery Errors
            for (err in slice.deliveryErrors) {
                if (!allowed(err.profile)) continue
                val id = itemId("delivery-err", err.profile, err.sessionId, err.deliveryId)
                val dedup = id
                val unread = if (id in markedReadIds) false else true
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = err.profile,
                                owner = slice.owners[err.profile],
                                agentLabel = labelFor(err.profile, err.agentLabel),
                                sessionId = err.sessionId,
                                sessionTitle = err.sessionTitle,
                            ),
                        category = CommandCenterCategory.DELIVERY_ERROR,
                        stage = CommandCenterStage.DELIVERY_ERROR,
                        title = "${err.channelLabel} 投递异常",
                        subtitle = sanitizeFreeTextHostPaths(err.errorSummary),
                        unread = unread,
                        updatedAtEpochMs = err.occurredAtEpochMs,
                        canJumpToSource = err.sessionId != null,
                        canContinue = err.canRetryOrContinue,
                        canMarkRead = true,
                    ),
                )
            }

            // 4. Runs (Active / Waiting Input / Completed / Failed / Interrupted)
            for (run in slice.runs) {
                if (!allowed(run.profile)) continue
                val sessionAttentionKey = Triple(slice.serverId, run.profile, run.sessionId)
                if (run.stage == CommandCenterStage.WAITING_INPUT) {
                    if (run.sessionId.isNotBlank() && sessionAttentionKey in attentionSessions) continue
                    val id = itemId("run", run.profile, run.sessionId, run.runId)
                    val dedup =
                        if (run.sessionId.isNotBlank()) {
                            itemId("waiting", run.profile, run.sessionId, null)
                        } else {
                            id
                        }
                    if (run.sessionId.isNotBlank()) attentionSessions.add(sessionAttentionKey)
                    putDeduped(
                        CommandCenterItem(
                            id = id,
                            dedupKey = dedup,
                            source =
                                CommandCenterSource(
                                    serverId = slice.serverId,
                                    serverLabel = slice.serverLabel,
                                    profile = run.profile,
                                    owner = slice.owners[run.profile],
                                    location = run.location,
                                    result = run.result,
                                    runId = run.runId,
                                    agentLabel = labelFor(run.profile, run.agentLabel),
                                    sessionId = run.sessionId,
                                    sessionTitle = run.sessionTitle,
                                ),
                            category = CommandCenterCategory.CLARIFICATION,
                            stage = CommandCenterStage.WAITING_INPUT,
                            title = sanitizeFreeTextHostPaths(run.title).ifBlank { run.sessionTitle.ifBlank { "会话任务" } },
                            subtitle = "等待确认或补充信息",
                            detail = sanitizeFreeTextHostPaths(run.detail),
                            subagentCount = run.subagentCount.coerceAtLeast(0),
                            activeSubagentCount = run.activeSubagentCount.coerceAtLeast(0),
                            backgroundProcessCount = run.backgroundProcessCount.coerceAtLeast(0),
                            artifactCount = run.artifactCount.coerceAtLeast(0),
                            unread = id !in markedReadIds,
                            updatedAtEpochMs = run.updatedAtEpochMs,
                            canJumpToSource = run.sessionId.isNotBlank() || run.location != null,
                            canContinue = false,
                            canModify = false,
                            canStop = false,
                            canMarkRead = false,
                            canOpenArtifacts = run.artifactCount > 0,
                            canApproveOrRespond = false,
                        ),
                    )
                    continue
                }
                val category =
                    when (run.stage) {
                        CommandCenterStage.COMPLETED -> CommandCenterCategory.COMPLETED
                        CommandCenterStage.FAILED -> CommandCenterCategory.FAILED
                        CommandCenterStage.INTERRUPTED -> CommandCenterCategory.INTERRUPTED
                        CommandCenterStage.WAITING_APPROVAL -> CommandCenterCategory.APPROVAL
                        CommandCenterStage.WAITING_CLARIFICATION -> CommandCenterCategory.CLARIFICATION
                        CommandCenterStage.DELIVERY_ERROR -> CommandCenterCategory.DELIVERY_ERROR
                        else -> CommandCenterCategory.ACTIVE_RUN
                    }
                if (run.sessionId.isNotBlank() &&
                    category in setOf(CommandCenterCategory.APPROVAL, CommandCenterCategory.CLARIFICATION)
                ) {
                    attentionSessions.add(sessionAttentionKey)
                }
                val active = category == CommandCenterCategory.ACTIVE_RUN && run.stage != CommandCenterStage.UNCONFIRMED
                val hasTarget = run.sessionId.isNotBlank() || run.location != null
                val id = itemId("run", run.profile, run.sessionId, run.runId)
                val dedup =
                    if (active && run.sessionId.isNotBlank()) {
                        itemId("active-run", run.profile, run.sessionId, null)
                    } else {
                        id
                    }
                val unread =
                    when {
                        id in markedReadIds -> false
                        id in markedUnreadIds -> true
                        else -> run.unread
                    }
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = run.profile,
                                owner = slice.owners[run.profile],
                                location = run.location,
                                result = run.result,
                                runId = run.runId,
                                agentLabel = labelFor(run.profile, run.agentLabel),
                                sessionId = run.sessionId,
                                sessionTitle = run.sessionTitle,
                            ),
                        category = category,
                        stage = run.stage,
                        title = sanitizeFreeTextHostPaths(run.title).ifBlank { run.sessionTitle.ifBlank { "会话任务" } },
                        subtitle = run.stage.label,
                        detail = sanitizeFreeTextHostPaths(run.detail),
                        progressFraction = run.progressFraction?.coerceIn(0f, 1f),
                        subagentCount = run.subagentCount.coerceAtLeast(0),
                        activeSubagentCount = run.activeSubagentCount.coerceAtLeast(0),
                        backgroundProcessCount = run.backgroundProcessCount.coerceAtLeast(0),
                        artifactCount = run.artifactCount.coerceAtLeast(0),
                        unread = unread,
                        updatedAtEpochMs = run.updatedAtEpochMs,
                        canJumpToSource = hasTarget,
                        canContinue =
                            !active &&
                                run.stage != CommandCenterStage.UNCONFIRMED &&
                                hasTarget &&
                                (
                                    run.canContinue ||
                                        category in
                                        setOf(
                                            CommandCenterCategory.COMPLETED,
                                            CommandCenterCategory.FAILED,
                                            CommandCenterCategory.INTERRUPTED,
                                        )
                                ),
                        canModify = active && run.location != null || run.canModify,
                        canStop = active && run.canStop && hasTarget,
                        canMarkRead =
                            !active &&
                                run.stage != CommandCenterStage.UNCONFIRMED &&
                                category !in setOf(CommandCenterCategory.APPROVAL, CommandCenterCategory.CLARIFICATION),
                        canOpenArtifacts = run.artifactCount > 0,
                    ),
                )
            }

            // 5. Subagents (fail closed: never misattribute unmapped subagents to another Agent)
            for (sub in slice.subagents) {
                val profile = sub.ownerProfile ?: continue
                if (!allowed(profile)) continue
                val state = subStateOf(sub.status) ?: continue
                val stage =
                    when (state) {
                        SubState.RUNNING -> CommandCenterStage.DELEGATING
                        SubState.QUEUED -> CommandCenterStage.QUEUED
                        SubState.FAILED -> CommandCenterStage.FAILED
                        SubState.INTERRUPTED -> CommandCenterStage.INTERRUPTED
                        SubState.DONE -> CommandCenterStage.COMPLETED
                    }
                val category =
                    when (state) {
                        SubState.RUNNING, SubState.QUEUED -> CommandCenterCategory.SUBAGENT
                        SubState.FAILED -> CommandCenterCategory.FAILED
                        SubState.INTERRUPTED -> CommandCenterCategory.INTERRUPTED
                        SubState.DONE -> CommandCenterCategory.COMPLETED
                    }
                val active = state == SubState.RUNNING || state == SubState.QUEUED
                val id = itemId("subagent", profile, sub.sessionId, sub.subagentId)
                val dedup = id
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = profile,
                                owner = slice.owners[profile],
                                agentLabel = labelFor(profile),
                                sessionId = sub.sessionId,
                                subagentId = sub.subagentId,
                                child = sub,
                                location = slice.parentRuns[profile to sub.sessionId],
                            ),
                        category = category,
                        stage = stage,
                        title = sanitizeFreeTextHostPaths(sub.goal).ifBlank { "子代理 ${sub.subagentId}" },
                        subtitle =
                            listOfNotNull(
                                state.label,
                                "缺少执行信息，无法中断。".takeIf { active && !sub.controlEligible },
                                sub.model?.takeIf(String::isNotBlank),
                                sub.worktreeBranch?.takeIf(String::isNotBlank)?.let(::sanitizeWorktreeBranch),
                            ).joinToString(" · "),
                        activeSubagentCount = if (active) 1 else 0,
                        subagentCount = 1,
                        updatedAtEpochMs = sub.startedAtEpochMs ?: sub.elapsedMs?.let { nowEpochMs - it.coerceAtLeast(0L) } ?: 0L,
                        canJumpToSource = sub.sessionId.isNotBlank(),
                        canModify = active,
                        canStop = active && sub.controlEligible,
                    ),
                )
            }

            // 6. Background processes (fail closed: never misattribute unmapped processes to another Agent)
            for (proc in slice.processes) {
                val profile = proc.ownerProfile ?: continue
                if (!allowed(profile)) continue
                val id = itemId("process", profile, proc.sessionId, proc.processId)
                val dedup = id
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = profile,
                                owner = slice.owners[profile],
                                agentLabel = labelFor(profile),
                                sessionId = proc.sessionId,
                                processId = proc.processId,
                                process = proc,
                                location = slice.parentRuns[profile to proc.sessionId],
                            ),
                        category = if (proc.isExited) CommandCenterCategory.COMPLETED else CommandCenterCategory.BACKGROUND_PROCESS,
                        stage =
                            when {
                                proc.isRunning -> CommandCenterStage.RUNNING_PROCESS
                                proc.isExited -> CommandCenterStage.COMPLETED
                                else -> CommandCenterStage.UNCONFIRMED
                            },
                        title = proc.command.ifBlank { "后台进程 ${proc.processId}" },
                        subtitle =
                            listOfNotNull(
                                proc.stateLabel,
                                proc.cwdShortName,
                            ).joinToString(" · "),
                        detail = proc.outputPreview,
                        backgroundProcessCount = if (proc.isRunning) 1 else 0,
                        updatedAtEpochMs =
                            proc.startedEpochMs ?: proc.uptimeSeconds?.let {
                                nowEpochMs - it.coerceAtLeast(
                                    0,
                                ) * 1000L
                            } ?: 0L,
                        canJumpToSource = proc.sessionId.isNotBlank(),
                        canStop = proc.canStop,
                    ),
                )
            }

            // 7. Scheduled / Routine results (`inbox.list`)
            for (rawInbox in deduplicateRoutinesInboxItems(slice.scheduledResults)) {
                val inbox = rawInbox
                if (!allowed(inbox.profile)) continue
                if (inbox.running && Triple(slice.serverId, inbox.profile, inbox.sessionId) in attentionSessions) {
                    continue
                }
                val id = itemId("scheduled", inbox.profile, inbox.sessionId, taskKey(inbox.jobId, inbox.deliveredAtEpochSec.toString()))
                val dedup =
                    if (inbox.running) {
                        itemId("active-run", inbox.profile, inbox.sessionId, null)
                    } else {
                        itemId("scheduled-session", inbox.profile, inbox.sessionId, null)
                    }
                val unread =
                    if (inbox.running) {
                        false
                    } else {
                        when {
                            id in markedReadIds -> false
                            id in markedUnreadIds -> true
                            else -> inbox.unread
                        }
                    }
                val hasSession = inbox.sessionId.isNotBlank()
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = inbox.profile,
                                owner = slice.owners[inbox.profile],
                                agentLabel = labelFor(inbox.profile),
                                sessionId = inbox.sessionId,
                                sessionTitle = inbox.jobName,
                                schedule = inbox,
                                jobId = inbox.jobId.takeIf(String::isNotBlank),
                            ),
                        category = if (inbox.running) CommandCenterCategory.ACTIVE_RUN else CommandCenterCategory.SCHEDULED_RESULT,
                        stage = if (inbox.running) CommandCenterStage.RUNNING else CommandCenterStage.COMPLETED,
                        title = inbox.jobName.ifBlank { "定时任务" },
                        subtitle =
                            if (inbox.running) {
                                "定时任务执行中"
                            } else if (unread) {
                                "未读定时结果"
                            } else {
                                "定时结果"
                            },
                        detail = sanitizeFreeTextHostPaths(inbox.preview),
                        unread = unread,
                        updatedAtEpochMs = inbox.deliveredAtEpochSec * 1000L,
                        canJumpToSource = hasSession,
                        // Mirror RoutinesInboxClient invariant: never continue or mark read a still-running cron session.
                        canContinue = !inbox.running && hasSession,
                        canMarkRead = !inbox.running && hasSession,
                    ),
                )
            }
        }

        val sorted =
            byDedup.values.sortedWith(
                compareBy<CommandCenterItem>(
                    { itemPriorityTier(it) },
                    { -it.updatedAtEpochMs },
                    { it.id },
                ),
            )
        val counts = countsFor(sorted)
        return CommandCenterSnapshot(
            items = sorted,
            counts = counts,
            servers = servers.entries.map { it.key to it.value },
            agents = agents.entries.map { it.key to it.value },
            lastSyncedEpochMs = nowEpochMs,
            errorsByServer = errorsByServer,
        )
    }

    fun countsFor(items: List<CommandCenterItem>): CommandCenterCounts =
        CommandCenterCounts(
            activeRuns = items.count { it.isActive && it.category == CommandCenterCategory.ACTIVE_RUN },
            activeSubagents = items.count { it.isActive && it.category == CommandCenterCategory.SUBAGENT },
            backgroundProcesses = items.count { it.isActive && it.category == CommandCenterCategory.BACKGROUND_PROCESS },
            pendingApprovals = items.count { !it.expired && it.category == CommandCenterCategory.APPROVAL },
            pendingClarifications = items.count { !it.expired && it.category == CommandCenterCategory.CLARIFICATION },
            deliveryErrors = items.count { !it.expired && it.category == CommandCenterCategory.DELIVERY_ERROR },
            failedRuns = items.count { it.category == CommandCenterCategory.FAILED },
            interruptedRuns = items.count { it.category == CommandCenterCategory.INTERRUPTED },
            unreadScheduled = items.count { it.category == CommandCenterCategory.SCHEDULED_RESULT && it.unread },
        )

    private fun shouldReplace(
        existing: CommandCenterItem,
        candidate: CommandCenterItem,
    ): Boolean {
        val existingLive = existing.source.location != null
        val candidateLive = candidate.source.location != null
        if (existingLive != candidateLive) return candidateLive
        val existingPrompt = existing.source.prompt != null
        val candidatePrompt = candidate.source.prompt != null
        if (existingPrompt != candidatePrompt) return candidatePrompt
        if (existing.category == CommandCenterCategory.ACTIVE_RUN && candidate.category == CommandCenterCategory.ACTIVE_RUN) {
            val existingSpecificStage = existing.stage != CommandCenterStage.RUNNING
            val candidateSpecificStage = candidate.stage != CommandCenterStage.RUNNING
            if (existingSpecificStage != candidateSpecificStage) return candidateSpecificStage
            if (existing.source.schedule == null && candidate.source.schedule != null) return true
            if (existing.source.schedule != null && candidate.source.schedule == null) return false
        }
        if (candidate.updatedAtEpochMs > existing.updatedAtEpochMs) return true
        if (candidate.updatedAtEpochMs == existing.updatedAtEpochMs) {
            val candidateRichness =
                candidate.detail.length +
                    (if (candidate.progressFraction != null) 10 else 0) +
                    candidate.artifactCount +
                    (if (candidate.source.schedule != null) 4 else 0)
            val existingRichness =
                existing.detail.length +
                    (if (existing.progressFraction != null) 10 else 0) +
                    existing.artifactCount +
                    (if (existing.source.schedule != null) 4 else 0)
            return candidateRichness > existingRichness
        }
        return false
    }

    private fun itemPriorityTier(item: CommandCenterItem): Int =
        when {
            item.needsAttention -> 0
            item.isActive -> 1
            item.category == CommandCenterCategory.FAILED || item.stage == CommandCenterStage.UNCONFIRMED -> 2
            item.unread -> 3
            item.expired -> 5
            else -> 4
        }

    fun filterItems(
        snapshot: CommandCenterSnapshot,
        filter: CommandCenterFilter = CommandCenterFilter.ALL,
        serverId: String? = null,
        profile: String? = null,
        query: String = "",
    ): List<CommandCenterItem> {
        val needle = query.trim()
        return snapshot.items.filter { item ->
            val matchesFilter =
                when (filter) {
                    CommandCenterFilter.ALL -> true
                    CommandCenterFilter.ACTIVE -> item.isActive
                    CommandCenterFilter.ATTENTION -> item.needsAttention
                    CommandCenterFilter.SCHEDULED -> item.category == CommandCenterCategory.SCHEDULED_RESULT
                    CommandCenterFilter.COMPLETED -> item.category == CommandCenterCategory.COMPLETED
                    CommandCenterFilter.FAILURES ->
                        item.category in
                            setOf(CommandCenterCategory.FAILED, CommandCenterCategory.INTERRUPTED, CommandCenterCategory.DELIVERY_ERROR)
                }
            val matchesServer = serverId.isNullOrBlank() || item.source.serverId == serverId
            val matchesProfile = profile.isNullOrBlank() || taskProfileKey(item.source.serverId, item.source.profile) == profile
            val matchesQuery =
                needle.isEmpty() ||
                    item.title.contains(needle, ignoreCase = true) ||
                    item.subtitle.contains(needle, ignoreCase = true) ||
                    item.detail.contains(needle, ignoreCase = true) ||
                    item.source.breadcrumb.contains(needle, ignoreCase = true)
            matchesFilter && matchesServer && matchesProfile && matchesQuery
        }
    }

    fun groupItems(
        items: List<CommandCenterItem>,
        groupBy: CommandCenterGroupBy,
    ): List<Pair<String, List<CommandCenterItem>>> =
        when (groupBy) {
            CommandCenterGroupBy.PRIORITY -> {
                val buckets = LinkedHashMap<String, MutableList<CommandCenterItem>>()
                for (item in items) {
                    val header =
                        when {
                            item.needsAttention -> "需要你处理"
                            item.isActive -> "正在执行"
                            item.stage == CommandCenterStage.UNCONFIRMED -> "状态待核对"
                            item.category in setOf(CommandCenterCategory.FAILED, CommandCenterCategory.INTERRUPTED) -> "失败与中断"
                            item.category == CommandCenterCategory.SCHEDULED_RESULT -> "定时任务结果"
                            else -> "近期完成"
                        }
                    buckets.getOrPut(header) { mutableListOf() }.add(item)
                }
                buckets.entries.map { it.key to it.value }
            }
            CommandCenterGroupBy.SERVER ->
                items.groupBy { it.source.serverId }.map { (server, group) ->
                    group
                        .first()
                        .source.serverLabel
                        .ifBlank { server } to group
                }
            CommandCenterGroupBy.AGENT ->
                items.groupBy { it.source.serverId to it.source.profile }.values.map { group ->
                    val source = group.first().source
                    listOf(source.agentLabel.ifBlank { "@" + source.profile }, source.serverLabel.ifBlank { source.serverId })
                        .joinToString(" · ") to group
                }
        }
}

/**
 * Loads live cross-server/cross-agent command-center slices via Hermes JSON-RPC (`inbox.list`,
 * `subagent.roster`, `process.list`, `approval.pending`), guarding against auth generation drift
 * so stale or revoked responses never overwrite fresh state.
 */
internal class CommandCenterGatewayLoader(
    private val rpc: suspend (serverId: String, profile: String, method: String, params: JSONObject) -> JSONObject,
    private val authGeneration: (serverId: String) -> Long = { 0L },
    private val allowed: (profile: String, sessionId: String?) -> Boolean = { _, _ -> true },
) {
    suspend fun loadServerSlice(
        serverId: String,
        serverLabel: String,
        allowedProfiles: Set<String>,
        activeSessionIdsByProfile: Map<String, List<String>> = emptyMap(),
        agentLabels: Map<String, String> = emptyMap(),
    ): CommandCenterServerSlice {
        val startGen = authGeneration(serverId)
        val approvals = mutableListOf<CommandCenterApprovalInput>()
        val subagents = mutableListOf<SubagentRosterItem>()
        val processes = mutableListOf<BackgroundProcessEntry>()
        val scheduled = mutableListOf<RoutinesInboxItem>()
        val runs = mutableListOf<CommandCenterRunInput>()
        val errors = linkedSetOf<String>()
        val authoritativeActiveProfiles = linkedSetOf<String>()
        val authoritativeScheduledProfiles = linkedSetOf<String>()
        val authoritativeSubagentProfiles = linkedSetOf<String>()
        val authoritativeProcessProfiles = linkedSetOf<String>()
        val authoritativeApprovalProfiles = linkedSetOf<String>()
        val truncatedScheduledProfiles = linkedSetOf<String>()
        val deniedProfiles = linkedSetOf<String>()

        fun stale() = authGeneration(serverId) != startGen || allowedProfiles.any { !allowed(it, null) }

        fun invalidated() = CommandCenterServerSlice(serverId, serverLabel, emptySet(), serverError = "登录状态已变化")
        for (profile in allowedProfiles) {
            if (stale()) return invalidated()
            var profileMismatch = false

            suspend fun read(
                label: String,
                block: suspend () -> Unit,
            ): Pair<Boolean, Boolean> {
                if (stale()) return false to false
                return try {
                    block()
                    true to false
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val wrongProfile =
                        error is NativeGatewayRpcException &&
                            error.reason in setOf("profile_mismatch", "profile_not_found")
                    val denied =
                        wrongProfile ||
                            (error is NativeGatewayRpcException && (error.code == 4003 || error.reason == "permission_denied")) ||
                            (error is ApiException && error.httpCode == 403)
                    if (wrongProfile) profileMismatch = true
                    val reason =
                        when {
                            isUnsupportedMethod(error) -> "服务器不支持"
                            denied -> "无权读取"
                            error is java.net.UnknownHostException -> "找不到服务器地址"
                            error is java.net.SocketTimeoutException -> "连接超时"
                            else -> "未能更新"
                        }
                    errors.add("@$profile $label · $reason")
                    false to denied
                }
            }

            fun JSONObject.checked(sid: String? = null): JSONObject {
                require(!hasReceiptError() && (!has("profile") || opt("profile") == profile))
                if (sid != null) require(matchesActionOwner(profile, sid))
                return this
            }
            val active = linkedSetOf<String>()
            val waiting = linkedSetOf<String>()
            active.addAll(activeSessionIdsByProfile[profile].orEmpty().filter { allowed(profile, it) && it.isNotBlank() })
            // The owner exposes sessions beyond the current page of the phone's directory.
            val (activeListOk, activeListDenied) =
                read("运行状态") {
                    val result = rpc(serverId, profile, "session.active_list", JSONObject()).checked()
                    val states = readActivitySnapshot(result, false).states
                    val rows = result.getJSONArray("sessions")
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i).checked()
                        val sid = row.getString("id")
                        if (!allowed(profile, sid)) continue
                        val stage =
                            when (states[sid]) {
                                NativeSessionActivity.Starting -> CommandCenterStage.QUEUED
                                NativeSessionActivity.Working -> CommandCenterStage.RUNNING
                                NativeSessionActivity.Waiting -> {
                                    waiting += sid
                                    CommandCenterStage.WAITING_INPUT
                                }
                                else -> continue
                            }
                        active += sid
                        val title = row.nativeText("title").ifBlank { "会话任务" }
                        runs +=
                            CommandCenterRunInput(
                                runId = "live:$sid",
                                profile = profile,
                                sessionId = sid,
                                title = title,
                                sessionTitle = title,
                                stage = stage,
                                updatedAtEpochMs = normalizeEpochMillis(row.opt("last_active")) ?: 0L,
                                canStop = false,
                            )
                    }
                }
            if (activeListDenied) runs.removeAll { it.profile == profile }
            if (activeListOk || activeListDenied) authoritativeActiveProfiles += profile
            var inboxTruncated = false
            val (inboxOk, inboxDenied) =
                read("定时结果") {
                    // gateway/session_inbox.py v1.0.8 caps this endpoint at 200 without a cursor.
                    val result = rpc(serverId, profile, "inbox.list", JSONObject().put("limit", 200)).checked()
                    val rows = result.getJSONArray("items")
                    if (rows.length() >= 200) {
                        inboxTruncated = true
                        errors += "@$profile 仅显示服务器返回的最近 200 条定时结果"
                    }
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i).checked()
                        val item = parseRoutinesInboxItem(profile, row) ?: throw NativeTurnUnconfirmed()
                        if (!allowed(profile, item.sessionId)) continue
                        scheduled += item
                        if (item.running) active += item.sessionId
                    }
                }
            if (inboxDenied) {
                scheduled.removeAll { it.profile == profile }
                authoritativeScheduledProfiles += profile
            } else if (inboxOk) {
                if (inboxTruncated) {
                    truncatedScheduledProfiles += profile
                } else {
                    authoritativeScheduledProfiles += profile
                }
            }
            val (subagentsOk, subagentsDenied) =
                read("子代理") {
                    val result = rpc(serverId, profile, "subagent.roster", JSONObject()).checked()
                    val rows = result.optJSONArray("sessions")
                    for (i in 0 until (rows?.length() ?: 0)) {
                        val row = requireNotNull(rows).getJSONObject(i).checked()
                        val sid = row.nativeText("session_id")
                        if (sid.isNotBlank() && allowed(profile, sid) && row.optInt("background") > 0) active += sid
                    }
                    // Some gateways project top-level tasks. Their parent is still required.
                    val flat = result.optJSONArray("subagents") ?: result.optJSONArray("items")
                    val projected = if (rows == null && flat != null) JSONObject().put("tasks", flat) else result
                    require(rows != null || projected.optJSONArray("tasks") != null)
                    for (task in projectSubagentRoster(projected, null, profile)) {
                        if (!allowed(profile, task.sessionId)) continue
                        subagents += task.copy(ownerProfile = profile)
                        active += task.sessionId
                    }
                }
            if (subagentsDenied) subagents.removeAll { it.ownerProfile == profile }
            if (subagentsOk || subagentsDenied) authoritativeSubagentProfiles += profile
            val client = SubagentControlClient { bot, method, params -> rpc(serverId, bot, method, params) }
            var allApprovalsOk = activeListOk
            var anyApprovalDenied = false
            var allProcessesOk = activeListOk && subagentsOk
            var anyProcessDenied = false
            for (sid in active) {
                if (stale()) return invalidated()
                if (!allowed(profile, sid)) continue
                if (sid in waiting || runs.none { it.profile == profile && it.sessionId == sid }) {
                    val (ok, denied) =
                        read("待审批") {
                            val result = rpc(serverId, profile, "approval.pending", JSONObject().put("session_id", sid)).checked(sid)
                            val rows = result.getJSONArray("approvals")
                            for (i in 0 until rows.length()) {
                                val row = rows.getJSONObject(i).checked(sid)
                                val request = row.nativeText("request_id")
                                require(request.isNotBlank() && request == request.trim())
                                approvals +=
                                    CommandCenterApprovalInput(
                                        requestId = request,
                                        profile = profile,
                                        sessionId = sid,
                                        sessionTitle = row.nativeText("session_title"),
                                        summary = row.nativeText("summary").ifBlank { row.nativeText("command").ifBlank { "待审批操作" } },
                                        detail = row.nativeText("detail").ifBlank { row.nativeText("description") },
                                        createdAtEpochMs = normalizeEpochMillis(row.opt("created_at")) ?: 0L,
                                        expiresAtEpochMs = normalizeEpochMillis(row.opt("expires_at")),
                                    )
                            }
                        }
                    if (!ok) allApprovalsOk = false
                    if (denied) anyApprovalDenied = true
                }
                if (!allowed(profile, sid)) continue
                val (procOk, procDenied) = read("后台进程") { processes += client.listProcesses(profile, sid) }
                if (!procOk) allProcessesOk = false
                if (procDenied) anyProcessDenied = true
            }
            if (anyApprovalDenied) approvals.removeAll { it.profile == profile }
            if (allApprovalsOk || anyApprovalDenied) authoritativeApprovalProfiles += profile
            if (anyProcessDenied) processes.removeAll { it.ownerProfile == profile }
            if (allProcessesOk || anyProcessDenied) authoritativeProcessProfiles += profile
            if (profileMismatch || (activeListDenied && inboxDenied)) {
                deniedProfiles += profile
            }
        }
        if (stale()) return invalidated()
        val dedupedScheduled =
            deduplicateRoutinesInboxItems(
                scheduled.filter {
                    it.profile !in deniedProfiles &&
                        allowed(it.profile, it.sessionId)
                },
            )
        val runningScheduledIds = dedupedScheduled.filter { it.running }.mapTo(mutableSetOf()) { it.profile to it.sessionId }
        return CommandCenterServerSlice(
            serverId = serverId,
            serverLabel = serverLabel,
            allowedProfiles = allowedProfiles - deniedProfiles,
            runs =
                runs.filter { run ->
                    run.profile !in deniedProfiles &&
                        allowed(run.profile, run.sessionId) &&
                        !(run.stage == CommandCenterStage.RUNNING && (run.profile to run.sessionId) in runningScheduledIds)
                },
            approvals = approvals.filter { it.profile !in deniedProfiles && allowed(it.profile, it.sessionId) },
            subagents =
                subagents
                    .filter { requireNotNull(it.ownerProfile) !in deniedProfiles && allowed(requireNotNull(it.ownerProfile), it.sessionId) }
                    .distinctBy { Triple(it.ownerProfile, it.sessionId, it.subagentId) },
            processes =
                processes
                    .filter { requireNotNull(it.ownerProfile) !in deniedProfiles && allowed(requireNotNull(it.ownerProfile), it.sessionId) }
                    .distinctBy { Triple(it.ownerProfile, it.sessionId, it.processId) },
            scheduledResults = dedupedScheduled,
            agentLabels = agentLabels,
            serverError = errors.takeIf { it.isNotEmpty() }?.joinToString("；"),
            authoritativeActiveProfiles = authoritativeActiveProfiles - deniedProfiles,
            authoritativeScheduledProfiles = authoritativeScheduledProfiles - deniedProfiles,
            authoritativeSubagentProfiles = authoritativeSubagentProfiles - deniedProfiles,
            authoritativeProcessProfiles = authoritativeProcessProfiles - deniedProfiles,
            authoritativeApprovalProfiles = authoritativeApprovalProfiles - deniedProfiles,
            truncatedScheduledProfiles = truncatedScheduledProfiles - deniedProfiles,
            deniedProfiles = deniedProfiles,
        )
    }

    private fun isUnsupportedMethod(error: Exception): Boolean =
        error is NativeGatewayRpcException && (error.code == -32601 || error.reason == "unknown_method")
}
