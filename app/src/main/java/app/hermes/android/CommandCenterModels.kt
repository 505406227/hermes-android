package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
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
                category in setOf(CommandCenterCategory.ACTIVE_RUN, CommandCenterCategory.SUBAGENT, CommandCenterCategory.BACKGROUND_PROCESS) &&
                stage !in setOf(CommandCenterStage.COMPLETED, CommandCenterStage.FAILED, CommandCenterStage.INTERRUPTED)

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
) {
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
    val subagentProfiles: Map<String, String> = emptyMap(),
    val processes: List<BackgroundProcessEntry> = emptyList(),
    val processProfiles: Map<String, String> = emptyMap(),
    val scheduledResults: List<RoutinesInboxItem> = emptyList(),
    val deliveryErrors: List<CommandCenterDeliveryErrorInput> = emptyList(),
    val agentLabels: Map<String, String> = emptyMap(),
    val serverError: String? = null,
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

        fun putDeduped(candidate: CommandCenterItem) {
            val existing = byDedup[candidate.dedupKey]
            if (existing == null || shouldReplace(existing, candidate)) {
                byDedup[candidate.dedupKey] = candidate
            }
        }

        for (slice in slices) {
            servers[slice.serverId] = slice.serverLabel.ifBlank { slice.serverId }
            slice.serverError?.takeIf(String::isNotBlank)?.let { errorsByServer[slice.serverId] = sanitizeFreeTextHostPaths(it) }

            fun allowed(profile: String): Boolean = profile.isNotBlank() && profile in slice.allowedProfiles

            fun labelFor(
                profile: String,
                explicit: String = "",
            ): String {
                val resolved = explicit.ifBlank { slice.agentLabels[profile].orEmpty() }.ifBlank { profile }
                agents[profile] = resolved
                return resolved
            }

            // 1. Approvals
            for (approval in slice.approvals) {
                if (!allowed(approval.profile)) continue
                val expired = approval.expiresAtEpochMs != null && approval.expiresAtEpochMs <= nowEpochMs
                val id = "approval:${slice.serverId}:${approval.profile}:${approval.requestId}"
                val dedup = "approval:${slice.serverId}:${approval.profile}:${approval.requestId}"
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = approval.profile,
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
                        canJumpToSource = true,
                        canApproveOrRespond = !expired,
                    ),
                )
            }

            // 2. Clarifications
            for (clarify in slice.clarifications) {
                if (!allowed(clarify.profile)) continue
                val expired = clarify.expiresAtEpochMs != null && clarify.expiresAtEpochMs <= nowEpochMs
                val id = "clarify:${slice.serverId}:${clarify.profile}:${clarify.requestId}"
                val dedup = "clarify:${slice.serverId}:${clarify.profile}:${clarify.requestId}"
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = clarify.profile,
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
                        canJumpToSource = true,
                        canApproveOrRespond = !expired,
                    ),
                )
            }

            // 3. Delivery Errors
            for (err in slice.deliveryErrors) {
                if (!allowed(err.profile)) continue
                val id = "delivery-err:${slice.serverId}:${err.profile}:${err.deliveryId}"
                val dedup = "delivery-err:${slice.serverId}:${err.profile}:${err.deliveryId}"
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

            // 4. Runs (Active / Completed / Failed / Interrupted)
            for (run in slice.runs) {
                if (!allowed(run.profile)) continue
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
                val active = category == CommandCenterCategory.ACTIVE_RUN
                val id = "run:${slice.serverId}:${run.profile}:${run.runId}"
                val dedup = "run:${slice.serverId}:${run.profile}:${run.sessionId}:${run.runId}"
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
                        canJumpToSource = true,
                        canContinue = !active && (run.canContinue || category in setOf(CommandCenterCategory.COMPLETED, CommandCenterCategory.FAILED, CommandCenterCategory.INTERRUPTED)),
                        canModify = active || run.canModify,
                        canStop = active,
                        canMarkRead = !active,
                        canOpenArtifacts = run.artifactCount > 0,
                    ),
                )
            }

            // 5. Subagents (fail closed: never misattribute unmapped subagents to another Agent)
            for (sub in slice.subagents) {
                val profile = slice.subagentProfiles[sub.subagentId] ?: continue
                if (!allowed(profile)) continue
                val state = subStateOf(sub.status)
                val stage =
                    when (state) {
                        SubState.RUNNING -> CommandCenterStage.DELEGATING
                        SubState.QUEUED -> CommandCenterStage.QUEUED
                        SubState.FAILED -> CommandCenterStage.FAILED
                        SubState.INTERRUPTED -> CommandCenterStage.INTERRUPTED
                        else -> CommandCenterStage.COMPLETED
                    }
                val category =
                    when (state) {
                        SubState.RUNNING, SubState.QUEUED -> CommandCenterCategory.SUBAGENT
                        SubState.FAILED -> CommandCenterCategory.FAILED
                        SubState.INTERRUPTED -> CommandCenterCategory.INTERRUPTED
                        else -> CommandCenterCategory.COMPLETED
                    }
                val active = state == SubState.RUNNING || state == SubState.QUEUED
                val id = "subagent:${slice.serverId}:$profile:${sub.subagentId}"
                val dedup = "subagent:${slice.serverId}:$profile:${sub.subagentId}"
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = profile,
                                agentLabel = labelFor(profile),
                                sessionId = sub.sessionId,
                                subagentId = sub.subagentId,
                            ),
                        category = category,
                        stage = stage,
                        title = sanitizeFreeTextHostPaths(sub.goal).ifBlank { "子代理 ${sub.subagentId}" },
                        subtitle =
                            listOfNotNull(
                                state.label,
                                sub.model?.takeIf(String::isNotBlank),
                                sub.worktreeBranch?.takeIf(String::isNotBlank)?.let(::sanitizeWorktreeBranch),
                            ).joinToString(" · "),
                        activeSubagentCount = if (active) 1 else 0,
                        subagentCount = 1,
                        updatedAtEpochMs = nowEpochMs - (sub.elapsedMs ?: 0L).coerceAtLeast(0L),
                        canJumpToSource = sub.sessionId.isNotBlank(),
                        canModify = active,
                        canStop = active,
                    ),
                )
            }

            // 6. Background processes (fail closed: never misattribute unmapped processes to another Agent)
            for (proc in slice.processes) {
                val profile = slice.processProfiles[proc.processId] ?: continue
                if (!allowed(profile)) continue
                val id = "process:${slice.serverId}:$profile:${proc.processId}"
                val dedup = "process:${slice.serverId}:$profile:${proc.processId}"
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = profile,
                                agentLabel = labelFor(profile),
                                sessionId = proc.sessionId,
                                processId = proc.processId,
                            ),
                        category = if (proc.isRunning) CommandCenterCategory.BACKGROUND_PROCESS else CommandCenterCategory.COMPLETED,
                        stage = if (proc.isRunning) CommandCenterStage.RUNNING_PROCESS else CommandCenterStage.COMPLETED,
                        title = proc.command.ifBlank { "后台进程 ${proc.processId}" },
                        subtitle =
                            listOfNotNull(
                                if (proc.isRunning) "后台运行中" else "已结束${proc.exitCode?.let { " (exit $it)" }.orEmpty()}",
                                proc.cwdShortName,
                            ).joinToString(" · "),
                        detail = proc.outputPreview,
                        backgroundProcessCount = if (proc.isRunning) 1 else 0,
                        updatedAtEpochMs = nowEpochMs - (proc.uptimeSeconds?.toLong() ?: 0L).coerceAtLeast(0L) * 1000L,
                        canJumpToSource = proc.sessionId.isNotBlank(),
                        canStop = proc.isRunning,
                    ),
                )
            }

            // 7. Scheduled / Routine results (`inbox.list`)
            for (inbox in slice.scheduledResults) {
                if (!allowed(inbox.profile)) continue
                val id = "scheduled:${slice.serverId}:${inbox.profile}:${inbox.sessionId}"
                val dedup = "scheduled:${slice.serverId}:${inbox.profile}:${inbox.sessionId}"
                val unread =
                    when {
                        id in markedReadIds -> false
                        id in markedUnreadIds -> true
                        else -> inbox.unread
                    }
                putDeduped(
                    CommandCenterItem(
                        id = id,
                        dedupKey = dedup,
                        source =
                            CommandCenterSource(
                                serverId = slice.serverId,
                                serverLabel = slice.serverLabel,
                                profile = inbox.profile,
                                agentLabel = labelFor(inbox.profile),
                                sessionId = inbox.sessionId,
                                sessionTitle = inbox.jobName,
                                jobId = inbox.jobId.takeIf(String::isNotBlank),
                            ),
                        category = if (inbox.running) CommandCenterCategory.ACTIVE_RUN else CommandCenterCategory.SCHEDULED_RESULT,
                        stage = if (inbox.running) CommandCenterStage.STREAMING else CommandCenterStage.COMPLETED,
                        title = inbox.jobName.ifBlank { "定时任务" },
                        subtitle = if (inbox.running) "定时任务执行中" else if (unread) "未读定时结果" else "定时结果",
                        detail = sanitizeFreeTextHostPaths(inbox.preview),
                        unread = unread,
                        updatedAtEpochMs = inbox.deliveredAtEpochSec * 1000L,
                        canJumpToSource = true,
                        // Mirror RoutinesInboxClient invariant: never allow continuing a still-running cron session.
                        canContinue = !inbox.running,
                        canMarkRead = true,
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
        val counts =
            CommandCenterCounts(
                activeRuns = sorted.count { it.isActive && it.category == CommandCenterCategory.ACTIVE_RUN },
                activeSubagents = sorted.count { it.isActive && it.category == CommandCenterCategory.SUBAGENT },
                backgroundProcesses = sorted.count { it.isActive && it.category == CommandCenterCategory.BACKGROUND_PROCESS },
                pendingApprovals = sorted.count { !it.expired && it.category == CommandCenterCategory.APPROVAL },
                pendingClarifications = sorted.count { !it.expired && it.category == CommandCenterCategory.CLARIFICATION },
                deliveryErrors = sorted.count { !it.expired && it.category == CommandCenterCategory.DELIVERY_ERROR },
                failedRuns = sorted.count { it.category == CommandCenterCategory.FAILED },
                unreadScheduled = sorted.count { it.category == CommandCenterCategory.SCHEDULED_RESULT && it.unread },
            )
        return CommandCenterSnapshot(
            items = sorted,
            counts = counts,
            servers = servers.entries.map { it.key to it.value },
            agents = agents.entries.map { it.key to it.value },
            lastSyncedEpochMs = nowEpochMs,
            errorsByServer = errorsByServer,
        )
    }

    private fun shouldReplace(
        existing: CommandCenterItem,
        candidate: CommandCenterItem,
    ): Boolean {
        if (candidate.updatedAtEpochMs > existing.updatedAtEpochMs) return true
        if (candidate.updatedAtEpochMs == existing.updatedAtEpochMs) {
            val candidateRichness = candidate.detail.length + (if (candidate.progressFraction != null) 10 else 0) + candidate.artifactCount
            val existingRichness = existing.detail.length + (if (existing.progressFraction != null) 10 else 0) + existing.artifactCount
            return candidateRichness > existingRichness
        }
        return false
    }

    private fun itemPriorityTier(item: CommandCenterItem): Int =
        when {
            item.needsAttention -> 0
            item.isActive -> 1
            item.category == CommandCenterCategory.FAILED -> 2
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
                        item.category in setOf(CommandCenterCategory.FAILED, CommandCenterCategory.INTERRUPTED, CommandCenterCategory.DELIVERY_ERROR)
                }
            val matchesServer = serverId.isNullOrBlank() || item.source.serverId == serverId
            val matchesProfile = profile.isNullOrBlank() || item.source.profile == profile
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
                            item.category in setOf(CommandCenterCategory.FAILED, CommandCenterCategory.INTERRUPTED) -> "失败与中断"
                            item.category == CommandCenterCategory.SCHEDULED_RESULT -> "定时任务结果"
                            else -> "近期完成"
                        }
                    buckets.getOrPut(header) { mutableListOf() }.add(item)
                }
                buckets.entries.map { it.key to it.value }
            }
            CommandCenterGroupBy.SERVER ->
                items.groupBy { it.source.serverLabel.ifBlank { it.source.serverId } }.entries.map { it.key to it.value }
            CommandCenterGroupBy.AGENT ->
                items.groupBy { it.source.agentLabel.ifBlank { "@${it.source.profile}" } }.entries.map { it.key to it.value }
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
        val subagentProfiles = HashMap<String, String>()
        val processes = mutableListOf<BackgroundProcessEntry>()
        val processProfiles = HashMap<String, String>()
        val scheduled = mutableListOf<RoutinesInboxItem>()
        val errors = mutableListOf<String>()

        for (profile in allowedProfiles) {
            if (authGeneration(serverId) != startGen) {
                return CommandCenterServerSlice(serverId, serverLabel, emptySet(), serverError = "登录状态已变化")
            }
            // 1. Scheduled inbox items
            try {
                val res = rpc(serverId, profile, "inbox.list", JSONObject().put("limit", 50))
                val rows = res.optJSONArray("items") ?: JSONArray()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val sid = (row.opt("session_id") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    scheduled.add(
                        RoutinesInboxItem(
                            sessionId = sid,
                            profile = profile,
                            jobId = (row.opt("job_id") as? String).orEmpty(),
                            jobName = (row.opt("job_name") as? String).orEmpty().ifBlank { "定时任务" },
                            deliveredAtEpochSec = sanitizeInboxEpochSec(row.opt("delivered_at")),
                            preview = (row.opt("preview") as? String).orEmpty(),
                            unread = row.opt("unread") as? Boolean ?: false,
                            running = row.opt("running") as? Boolean ?: false,
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                if (!isUnsupportedMethod(ex)) errors.add("$profile 收件箱读取失败")
            }

            // 2. Subagent roster
            try {
                val res = rpc(serverId, profile, "subagent.roster", JSONObject().put("profile", profile))
                val rows = res.optJSONArray("subagents") ?: res.optJSONArray("items") ?: JSONArray()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val subId = (row.opt("subagent_id") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    subagents.add(
                        SubagentRosterItem(
                            subagentId = subId,
                            sessionId = (row.opt("session_id") as? String).orEmpty(),
                            goal = (row.opt("goal") as? String).orEmpty(),
                            status = (row.opt("status") as? String).orEmpty().ifBlank { "running" },
                            model = (row.opt("model") as? String)?.takeIf(String::isNotBlank),
                            elapsedMs = (row.opt("elapsed_ms") as? Number)?.toLong(),
                            worktreeBranch = (row.opt("worktree_branch") as? String)?.takeIf(String::isNotBlank),
                        ),
                    )
                    subagentProfiles[subId] = profile
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                if (!isUnsupportedMethod(ex)) errors.add("$profile 子代理读取失败")
            }

            // 3. Pending approvals
            try {
                val res = rpc(serverId, profile, "approval.pending", JSONObject().put("profile", profile))
                val rows = res.optJSONArray("approvals") ?: res.optJSONArray("items") ?: JSONArray()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val reqId = (row.opt("request_id") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    approvals.add(
                        CommandCenterApprovalInput(
                            requestId = reqId,
                            profile = profile,
                            sessionId = (row.opt("session_id") as? String)?.takeIf(String::isNotBlank),
                            sessionTitle = (row.opt("session_title") as? String).orEmpty(),
                            summary = (row.opt("summary") as? String) ?: (row.opt("command") as? String) ?: "待审批操作",
                            detail = (row.opt("detail") as? String).orEmpty(),
                            createdAtEpochMs = normalizeEpochMillis(row.opt("created_at")) ?: 0L,
                            expiresAtEpochMs = normalizeEpochMillis(row.opt("expires_at")),
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                if (!isUnsupportedMethod(ex)) errors.add("$profile 待审批读取失败")
            }

            // 4. Background processes for active sessions
            val processClient = SubagentControlClient { targetProfile, method, params ->
                rpc(serverId, targetProfile, method, params)
            }
            for (sid in activeSessionIdsByProfile[profile].orEmpty().distinct()) {
                try {
                    val list = processClient.listProcesses(profile, sid)
                    for (proc in list) {
                        processes.add(proc)
                        processProfiles[proc.processId] = profile
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (ex: Exception) {
                    if (!isUnsupportedMethod(ex)) errors.add("$profile 后台进程读取失败")
                }
            }
        }

        if (authGeneration(serverId) != startGen) {
            return CommandCenterServerSlice(serverId, serverLabel, emptySet(), serverError = "登录状态已变化")
        }
        return CommandCenterServerSlice(
            serverId = serverId,
            serverLabel = serverLabel,
            allowedProfiles = allowedProfiles,
            approvals = approvals,
            subagents = subagents,
            subagentProfiles = subagentProfiles,
            processes = processes,
            processProfiles = processProfiles,
            scheduledResults = scheduled,
            agentLabels = agentLabels,
            serverError = errors.distinct().takeIf { it.isNotEmpty() }?.joinToString("；"),
        )
    }

    private fun isUnsupportedMethod(error: Exception): Boolean =
        error is NativeGatewayRpcException && (error.code == -32601 || error.reason == "unknown_method")
}
