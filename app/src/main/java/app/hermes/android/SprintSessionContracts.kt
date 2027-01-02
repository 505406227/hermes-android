package app.hermes.android

import androidx.compose.runtime.Immutable

@Immutable
internal data class DesensitizedModelProvider(
    val slug: String,
    val name: String,
    val models: List<String>,
    val isCurrent: Boolean = false,
    val authenticated: Boolean = true,
    val efforts: Map<String, List<String>> = emptyMap(),
    val quota: ProviderQuota? = null,
    val aliases: List<String> = emptyList(),
    val reasoningDisabledModels: Set<String> = emptySet(),
)

@Immutable
internal data class ModelCatalogSnapshot(
    val providers: List<DesensitizedModelProvider>,
    val currentProvider: String = "",
    val currentModel: String = "",
    // Resolved by the Bot for its own current provider/model. Never a draft override.
    val defaultReasoningEffort: String? = null,
)

@Immutable
internal data class SessionModelWarning(
    val kind: String,
    val title: String,
    val message: String,
)

internal sealed interface SessionMutationOutcome<out T> {
    data class Applied<T>(
        val value: T,
        val deferred: Boolean = false,
    ) : SessionMutationOutcome<T>

    data class ConfirmationRequired(
        val targetModel: String,
        val targetProvider: String,
        val summary: String,
        val warnings: List<SessionModelWarning>,
        // 本地不透明句柄，真实 SHA-256 token 留在 protocol 层，不进 UI/日志
        val confirmationHandle: String,
    ) : SessionMutationOutcome<Nothing>

    data class Conflict(
        val reason: String,
        val refreshed: Boolean,
    ) : SessionMutationOutcome<Nothing>

    data class UnknownOutcome(
        val reason: String,
    ) : SessionMutationOutcome<Nothing>

    data class Rejected(
        val reason: String,
        val compacted: Boolean = false,
    ) : SessionMutationOutcome<Nothing>

    data object Unavailable : SessionMutationOutcome<Nothing>
}

@Immutable
internal data class SessionParameterState(
    val visible: Boolean = false,
    val scopeLabel: String = "仅当前会话",
    val provider: String = "",
    val model: String = "",
    val canSwitchModel: Boolean = false,
    val reasoningEffort: String? = null,
    val supportedReasoningEfforts: List<String> = emptyList(),
    val canSwitchReasoning: Boolean = false,
    val serviceTier: String? = null,
    val supportedServiceTiers: List<String> = emptyList(),
    val canToggleFast: Boolean = false,
    val promptCacheHitPercent: Int? = null,
    val promptCacheWarmUntilEpochSec: Long? = null,
    val applying: Boolean = false,
    val modelIssue: ControlIssue? = null,
    val reasoningIssue: ControlIssue? = null,
    val fastIssue: ControlIssue? = null,
    val contextIssue: ControlIssue? = null,
)

@Immutable
internal data class ContextCategorySlice(
    val key: String,
    val label: String,
    val tokens: Long,
)

@Immutable
internal data class SessionContextSummary(
    val usedTokens: Long,
    val maxTokens: Long,
    val percent: Int,
    val model: String = "",
    val categories: List<ContextCategorySlice> = emptyList(),
    val cacheReadTokens: Long? = null,
    val cacheWriteTokens: Long? = null,
    val tokensPerSecond: Double? = null,
    val promptCacheWarmUntilEpochSec: Long? = null,
    val usageKnown: Boolean = true,
    val estimated: Boolean = false,
    val liveMetrics: SessionLiveMetrics? = null,
)

@Immutable
internal data class BtwExchange(
    val taskId: String,
    val question: String,
    val answer: String? = null,
    val error: String? = null,
    val pending: Boolean = false,
    val connectionGeneration: Long = 0L,
    val cardId: String = taskId,
)

@Immutable
internal data class SafeWorktreeItem(
    val branch: String,
    // 严禁含路径分隔符或宿主机目录
    val repoShortName: String? = null,
    val subagentId: String? = null,
    val goal: String? = null,
)

@Immutable
internal data class SubagentRosterItem(
    val subagentId: String,
    val sessionId: String,
    val goal: String,
    val status: String,
    val model: String? = null,
    val elapsedMs: Long? = null,
    val worktreeBranch: String? = null,
    val ownerProfile: String? = null,
    val startedAtEpochMs: Long? = null,
    val execution: SubagentExecution? = null,
    val acceptingSteer: Boolean? = null,
)

@Immutable
internal data class TeammateDeliveryWait(
    val deliveryId: String,
    val targetProfile: String,
    val targetHandle: String,
    val state: String,
    val waitingOn: String? = null,
    val sinceEpochSec: Long? = null,
    val canNavigateToTarget: Boolean = false,
)

@Immutable
internal data class RemoteSessionSearchHit(
    val sessionId: String,
    val lineageRootId: String,
    val profile: String,
    val title: String,
    val snippet: String,
    val source: String,
    val archived: Boolean = false,
    val lastActiveAt: Long = 0L,
    val owner: TaskOwner? = null,
) {
    fun current(access: TaskAccess): Boolean =
        owner != null && profile == owner.profile && access.retains(owner, sessionId) && access.retains(owner, lineageRootId)
}

internal data class RemoteSessionResults(
    val hits: List<RemoteSessionSearchHit>,
    val unavailable: Int = 0,
)

@Immutable
internal data class PendingRewindRecovery(
    val sessionId: String,
    val targetMessageId: Long,
    val draftText: String,
    val attachmentIds: List<String>,
    val rewoundConfirmed: Boolean,
    val reason: String,
    val requiresLocalAttachments: Boolean = true,
    val canCheckProgressOnly: Boolean = false,
    val canCopyUnverifiedDraft: Boolean = false,
    val transcriptId: String = sessionId,
    val rewindRequestId: String = "",
    val rewoundNewHeadId: Long? = null,
    val submitSubmissionId: String = "",
    val confirmedAdmissionId: String = "",
    val localFiles: List<ComposerAttachment> = emptyList(),
    val reply: DraftReply? = null,
)
