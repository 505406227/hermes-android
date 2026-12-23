package app.hermes.android

import androidx.compose.runtime.Immutable

@Immutable
internal data class CronAdvancedOptionsInput(
    val model: String? = null,
    val provider: String? = null,
    val reasoningEffort: String? = null,
    val repeat: Int? = null,
    val catchUp: Boolean? = null,
    val graceMinutes: Int? = null,
    val roomDeliveryTarget: String? = null,
)

@Immutable
internal data class MultiBotCronJobItem(
    val ownerProfile: String,
    val ownerLabel: String,
    val task: ScheduledTask,
)

internal enum class LibraryArtifactKind(
    val label: String,
) {
    TEXT("正文"),
    DIAGRAM("图表"),
    TABLE("表格"),
    LINK("链接"),
    ATTACHMENT("附件"),
    CALENDAR_OR_PROPOSAL("日程/提议"),
}

@Immutable
internal data class SafeLibraryArtifact(
    val id: String,
    val kind: LibraryArtifactKind,
    val title: String,
    val subtitle: String,
    val payloadText: String = "",
    val safeHttpsUrl: String? = null,
    val sessionId: String,
    val profile: String,
    val sessionTitle: String,
    val timestampMs: Long,
    val messageId: Long? = null,
    val group: LibraryGroupSource? = null,
    val previewOnly: Boolean = false,
    val kept: Boolean = false,
    val manual: Boolean = false,
    val picture: LibrarySentPhoto? = null,
    val writeDigest: String? = null,
    // Empty only for the original source. A recreated Bot receives a fresh local identity.
    val indexOwner: String = "",
)

@Immutable
internal data class DailyUsagePoint(
    val dayLabel: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val estimatedCostUsd: Double,
)

@Immutable
internal data class ModelUsageBreakdown(
    val model: String,
    val provider: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val apiCalls: Int,
    val toolCalls: Int,
    val estimatedCostUsd: Double,
)

@Immutable
internal data class AnalyticsDashboardSnapshot(
    val periodDays: Int = 30,
    val totalTokens: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val totalSessions: Int = 0,
    val daily: List<DailyUsagePoint> = emptyList(),
    val models: List<ModelUsageBreakdown> = emptyList(),
    val topTools: List<Pair<String, Int>> = emptyList(),
    val totalApiCalls: Long = models.sumOf { it.apiCalls.toLong() },
    val confirmed: Boolean = true,
    val topSkills: List<Pair<String, Int>> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

@Immutable
internal data class GitHubPrPreview(
    val owner: String,
    val repo: String,
    val number: Int,
    val title: String,
    val state: String,
    val draft: Boolean,
    val headRef: String,
    val baseRef: String,
    val author: String,
    val additions: Int?,
    val deletions: Int?,
    val changedFiles: Int?,
    val bodyExcerpt: String,
    val url: String,
)

@Immutable
internal data class LinearIssuePreview(
    val workspace: String,
    val identifier: String,
    val title: String,
    val stateName: String,
    val stateType: String,
    val stateColor: String,
    val priorityLabel: String,
    val assignee: String?,
    val teamName: String,
    val labels: List<String>,
    val bodyExcerpt: String,
    val url: String,
)
