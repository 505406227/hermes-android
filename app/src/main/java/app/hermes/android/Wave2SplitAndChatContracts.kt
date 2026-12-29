package app.hermes.android

import androidx.compose.runtime.Immutable

internal enum class WindowWidthTier {
    COMPACT,
    MEDIUM,
    EXPANDED,
}

internal enum class SplitSecondaryPane(
    val label: String,
) {
    KANBAN("看板"),
    SUBAGENT("会话任务"),
    CRON("定时任务"),
    ROUTINES_INBOX("收件箱"),
    LIBRARY("成果"),
    ANALYTICS("统计"),
}

@Immutable
internal data class MoaReferenceOutput(
    val index: Int,
    val label: String,
    val text: String,
)

@Immutable
internal data class MoaTurnProgress(
    val active: Boolean = false,
    val phase: String = "",
    val aggregator: String = "",
    val refsDone: Int = 0,
    val refsTotal: Int = 0,
    val references: List<MoaReferenceOutput> = emptyList(),
)

internal enum class ModelCatalogSort(
    val label: String,
) {
    DEFAULT("默认"),
    FAVORITES_FIRST("收藏优先"),
    NAME_ASC("名称排序"),
    PROVIDER("按服务商"),
}

@Immutable
internal data class BackgroundTaskItem(
    val taskId: String,
    val prompt: String,
    val text: String? = null,
    val error: String? = null,
    val pending: Boolean = true,
)

internal sealed interface SafeWorkflowDispatchResult {
    data object Unconfirmed : SafeWorkflowDispatchResult

    data class SendTurn(
        val apiText: String,
        val displayText: String,
        val goalResume: String? = null,
    ) : SafeWorkflowDispatchResult

    data class OutputNotice(
        val text: String,
    ) : SafeWorkflowDispatchResult

    data class Rejected(
        val reason: String,
    ) : SafeWorkflowDispatchResult

    data object Unavailable : SafeWorkflowDispatchResult
}

@Immutable
internal data class SessionHandoffStatus(
    val platform: String,
    val state: String,
    val homeName: String? = null,
    val error: String? = null,
)

@Immutable
internal data class MessageReactionItem(
    val emoji: String,
    val author: String,
    val atEpochSec: Long? = null,
)

internal enum class ListeningTtsEngineMode(
    val wire: String,
    val label: String,
) {
    LOCAL_OFFLINE("local_offline", "本机离线语音（默认）"),
    LOCAL_ONLINE_FALLBACK("local_online_fallback", "离线优先，缺包时允许系统在线语音"),
    SERVER_TTS("server_tts", "服务端语音合成（需联网）"),
}

internal sealed interface VoiceTranscribeResult {
    data class Transcript(
        val text: String,
        val truncated: Boolean = false,
    ) : VoiceTranscribeResult

    data class Failed(
        val reason: String,
        val keepTempForRetry: Boolean = true,
        val unsupported: Boolean = false,
    ) : VoiceTranscribeResult
}
