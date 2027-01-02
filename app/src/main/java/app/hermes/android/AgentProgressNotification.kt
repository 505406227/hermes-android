package app.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val ACTION_OPEN_AGENT_PROGRESS: String = "app.hermes.android.OPEN_AGENT_PROGRESS"
internal const val AGENT_PROGRESS_JUMP_URI_SCHEME: String = "hermes-progress"
internal const val AGENT_PROGRESS_JUMP_URI_HOST: String = "jump"
internal const val EXTRA_AGENT_PROGRESS_SERVER_ORIGIN: String = "hermes_ap_server_origin"
internal const val EXTRA_AGENT_PROGRESS_ACCOUNT_ID: String = "hermes_ap_account_id"
internal const val EXTRA_AGENT_PROGRESS_PROFILE_KEY: String = "hermes_ap_profile_key"
internal const val EXTRA_AGENT_PROGRESS_SESSION_KEY: String = "hermes_ap_session_key"
internal const val EXTRA_AGENT_PROGRESS_RUN_KEY: String = "hermes_ap_run_key"
internal const val ACTIVE_RUN_AGGREGATE_KEEP_AWAKE_KEY: String = "active-run-aggregate"
private val ACTIVE_SUBAGENT_STATUSES: Set<String> = setOf("running", "active", "pending")

/**
 * Canonical upstream Live Activity / ongoing agent run stage matching `relay/ledger.py`
 * (`ACTIVITY_STATUSES = {"thinking", "tool", "writing", "waiting", "idle"}`).
 */
internal enum class AgentLiveStage(
    val wireValue: String,
) {
    THINKING("thinking"),
    TOOL("tool"),
    WRITING("writing"),
    WAITING("waiting"),
    IDLE("idle"),
    ;

    val isActive: Boolean
        get() = this != IDLE

    companion object {
        fun fromWire(raw: String?): AgentLiveStage {
            val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return entries.firstOrNull { it.wireValue == norm } ?: THINKING
        }
    }
}

/**
 * Privacy-safe category describing why an ongoing run needs user attention without exposing
 * approval payloads, command arguments, or clarification prompts.
 */
internal enum class AgentAttentionKind {
    NONE,
    APPROVAL,
    CLARIFICATION,
    GENERIC,
}

private val REDUNDANT_ATTENTION_LABELS: Set<String> =
    setOf("待确认", "等待处理", "待处理", "waiting", "pending", "needs attention")

/**
 * Localized, privacy-safe copy for Live Progress notifications, channels, and jump notices.
 */
internal object AgentProgressCopy {
    private fun effectiveLocale(locale: HermesLocale): HermesLocale =
        when (locale) {
            HermesLocale.SYSTEM, HermesLocale.ZH_CN -> HermesLocale.ZH_CN
            HermesLocale.AR -> HermesLocale.AR
            else -> HermesLocale.EN
        }

    fun channelName(locale: HermesLocale): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "任务实时进度"
            HermesLocale.AR -> "التقدم المباشر للمهام"
            else -> "Live task progress"
        }

    fun channelDescription(locale: HermesLocale): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "显示正在运行的 Hermes Agent 阶段、工具调用计数和待处理状态"
            HermesLocale.AR -> "يعرض مراحل Hermes Agent النشطة وعدد استدعاءات الأدوات والحالات التي تنتظر مراجعتك"
            else -> "Shows active Hermes Agent stages, tool call counts, and items needing your attention"
        }

    fun stageLabel(
        stage: AgentLiveStage,
        locale: HermesLocale,
    ): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN ->
                when (stage) {
                    AgentLiveStage.THINKING -> "思考中"
                    AgentLiveStage.TOOL -> "执行工具"
                    AgentLiveStage.WRITING -> "生成回复"
                    AgentLiveStage.WAITING -> "等待处理"
                    AgentLiveStage.IDLE -> "空闲"
                }
            HermesLocale.AR ->
                when (stage) {
                    AgentLiveStage.THINKING -> "يفكّر"
                    AgentLiveStage.TOOL -> "يشغّل الأدوات"
                    AgentLiveStage.WRITING -> "يكتب الرد"
                    AgentLiveStage.WAITING -> "بانتظار الإجراء"
                    AgentLiveStage.IDLE -> "خامل"
                }
            else ->
                when (stage) {
                    AgentLiveStage.THINKING -> "Thinking"
                    AgentLiveStage.TOOL -> "Running tools"
                    AgentLiveStage.WRITING -> "Writing reply"
                    AgentLiveStage.WAITING -> "Waiting"
                    AgentLiveStage.IDLE -> "Idle"
                }
        }

    private fun stageChip(
        stage: AgentLiveStage,
        locale: HermesLocale,
    ): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN ->
                when (stage) {
                    AgentLiveStage.THINKING -> "思考中"
                    AgentLiveStage.TOOL -> "调用工具"
                    AgentLiveStage.WRITING -> "回复中"
                    AgentLiveStage.WAITING -> "待处理"
                    AgentLiveStage.IDLE -> "空闲"
                }
            HermesLocale.AR ->
                when (stage) {
                    AgentLiveStage.THINKING -> "يفكّر"
                    AgentLiveStage.TOOL -> "أدوات"
                    AgentLiveStage.WRITING -> "يكتب"
                    AgentLiveStage.WAITING -> "معلّق"
                    AgentLiveStage.IDLE -> "خامل"
                }
            else ->
                when (stage) {
                    AgentLiveStage.THINKING -> "Thinking"
                    AgentLiveStage.TOOL -> "Running tools"
                    AgentLiveStage.WRITING -> "Writing"
                    AgentLiveStage.WAITING -> "Pending"
                    AgentLiveStage.IDLE -> "Idle"
                }
        }

    fun stopLabel(
        context: Context,
        locale: HermesLocale,
    ): String = context.forHermesLocale(locale).resources.getString(R.string.parity_action_stop)

    fun toolCallsLabel(
        count: Int,
        locale: HermesLocale,
    ): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "已调用 $count 次工具"
            HermesLocale.AR ->
                if (count == 1) "استدعاء أداة واحد" else "$count استدعاءات أدوات"
            else ->
                if (count == 1) "1 tool call" else "$count tool calls"
        }

    fun shortCriticalText(
        attentionCount: Int,
        runningOnlyCount: Int,
        totalToolCalls: Int,
        leadStage: AgentLiveStage,
        leadAttentionKind: AgentAttentionKind,
        locale: HermesLocale,
    ): String {
        val eff = effectiveLocale(locale)
        val raw =
            when {
                attentionCount == 1 ->
                    when (leadAttentionKind) {
                        AgentAttentionKind.APPROVAL ->
                            when (eff) {
                                HermesLocale.ZH_CN -> "1 待确认"
                                HermesLocale.AR -> "1 للتأكيد"
                                else -> "1 to confirm"
                            }
                        AgentAttentionKind.CLARIFICATION ->
                            when (eff) {
                                HermesLocale.ZH_CN -> "1 待回答"
                                HermesLocale.AR -> "سؤال واحد"
                                else -> "1 question"
                            }
                        AgentAttentionKind.GENERIC, AgentAttentionKind.NONE ->
                            when (eff) {
                                HermesLocale.ZH_CN -> "1 待处理"
                                HermesLocale.AR -> "1 معلّق"
                                else -> "1 pending"
                            }
                    }
                attentionCount > 1 ->
                    when (eff) {
                        HermesLocale.ZH_CN -> "$attentionCount 待处理"
                        HermesLocale.AR -> "$attentionCount معلّقة"
                        else -> "$attentionCount pending"
                    }
                totalToolCalls > 0 && leadStage == AgentLiveStage.TOOL ->
                    when (eff) {
                        HermesLocale.ZH_CN -> "工具 ×$totalToolCalls"
                        HermesLocale.AR -> "أدوات ×$totalToolCalls"
                        else -> "Tools ×$totalToolCalls"
                    }
                runningOnlyCount > 1 ->
                    when (eff) {
                        HermesLocale.ZH_CN -> "$runningOnlyCount 运行中"
                        HermesLocale.AR -> "$runningOnlyCount قيد التشغيل"
                        else -> "$runningOnlyCount running"
                    }
                else -> stageChip(leadStage, eff)
            }
        return raw.take(20)
    }

    fun title(
        lead: AgentProgressEntry,
        attentionCount: Int,
        runningOnlyCount: Int,
        locale: HermesLocale,
    ): String {
        val eff = effectiveLocale(locale)
        return when {
            attentionCount == 1 && runningOnlyCount == 0 ->
                when (lead.attentionKind) {
                    AgentAttentionKind.APPROVAL ->
                        when (eff) {
                            HermesLocale.ZH_CN -> "Hermes · 需要你确认"
                            HermesLocale.AR -> "Hermes · بانتظار تأكيدك"
                            else -> "Hermes · Needs your confirmation"
                        }
                    AgentAttentionKind.CLARIFICATION ->
                        when (eff) {
                            HermesLocale.ZH_CN -> "Hermes · 有个问题等你回答"
                            HermesLocale.AR -> "Hermes · سؤال بانتظار إجابتك"
                            else -> "Hermes · Waiting for your answer"
                        }
                    AgentAttentionKind.GENERIC, AgentAttentionKind.NONE ->
                        when (eff) {
                            HermesLocale.ZH_CN -> "Hermes · 需要你处理"
                            HermesLocale.AR -> "Hermes · يتطلب انتباهك"
                            else -> "Hermes · Needs your attention"
                        }
                }
            attentionCount > 0 && runningOnlyCount > 0 ->
                when (eff) {
                    HermesLocale.ZH_CN -> "Hermes · $attentionCount 项待处理 · $runningOnlyCount 个运行中"
                    HermesLocale.AR -> "Hermes · $attentionCount بانتظار الإجراء · $runningOnlyCount قيد التشغيل"
                    else -> {
                        val verb = if (attentionCount == 1) "needs" else "need"
                        "Hermes · $attentionCount $verb attention · $runningOnlyCount running"
                    }
                }
            attentionCount > 1 ->
                when (eff) {
                    HermesLocale.ZH_CN -> "Hermes · $attentionCount 项待处理"
                    HermesLocale.AR -> "Hermes · $attentionCount عناصر بانتظار الإجراء"
                    else -> "Hermes · $attentionCount items need attention"
                }
            runningOnlyCount > 1 ->
                when (eff) {
                    HermesLocale.ZH_CN -> "Hermes · $runningOnlyCount 个任务运行中"
                    HermesLocale.AR -> "Hermes · $runningOnlyCount مهام قيد التشغيل"
                    else -> "Hermes · $runningOnlyCount tasks running"
                }
            else -> {
                val stageText = stageLabel(lead.stage, eff)
                val showBot = !lead.agentLabel.equals("Hermes", ignoreCase = true)
                when (eff) {
                    HermesLocale.ZH_CN ->
                        if (showBot) "Hermes · ${lead.agentLabel} $stageText" else "Hermes · $stageText"
                    else ->
                        if (showBot) "Hermes · ${lead.agentLabel} · $stageText" else "Hermes · $stageText"
                }
            }
        }
    }

    fun text(
        lead: AgentProgressEntry,
        totalEntries: Int,
        attentionCount: Int,
        runningOnlyCount: Int,
        totalToolCalls: Int,
        progressPercent: Int?,
        locale: HermesLocale,
    ): String {
        val eff = effectiveLocale(locale)
        val customAttention =
            lead.attentionLabel
                ?.trim()
                ?.takeIf { it.isNotEmpty() && it.lowercase(Locale.ROOT) !in REDUNDANT_ATTENTION_LABELS }
        val showBot = !lead.agentLabel.equals("Hermes", ignoreCase = true)
        val parts =
            buildList {
                when {
                    attentionCount == 1 && runningOnlyCount == 0 -> {
                        if (showBot) add(lead.agentLabel)
                        if (totalToolCalls > 0) add(toolCallsLabel(totalToolCalls, eff))
                        val cue =
                            customAttention
                                ?: when (lead.attentionKind) {
                                    AgentAttentionKind.CLARIFICATION ->
                                        when (eff) {
                                            HermesLocale.ZH_CN -> "点击回到原会话回答"
                                            HermesLocale.AR -> "انقر للإجابة في المحادثة الأصلية"
                                            else -> "Tap to answer in the original chat"
                                        }
                                    AgentAttentionKind.APPROVAL,
                                    AgentAttentionKind.GENERIC,
                                    AgentAttentionKind.NONE,
                                    ->
                                        when (eff) {
                                            HermesLocale.ZH_CN -> "点击回到原会话处理"
                                            HermesLocale.AR -> "انقر للمراجعة في المحادثة الأصلية"
                                            else -> "Tap to review in the original chat"
                                        }
                                }
                        add(cue)
                    }
                    attentionCount > 0 -> {
                        val leadCue =
                            customAttention?.let { "${lead.agentLabel} · $it" }
                                ?: when (lead.attentionKind) {
                                    AgentAttentionKind.APPROVAL ->
                                        when (eff) {
                                            HermesLocale.ZH_CN -> "${lead.agentLabel} 需要确认"
                                            HermesLocale.AR -> "${lead.agentLabel} بانتظار التأكيد"
                                            else -> "${lead.agentLabel} needs confirmation"
                                        }
                                    AgentAttentionKind.CLARIFICATION ->
                                        when (eff) {
                                            HermesLocale.ZH_CN -> "${lead.agentLabel} 等待回答"
                                            HermesLocale.AR -> "${lead.agentLabel} بانتظار إجابتك"
                                            else -> "${lead.agentLabel} waiting for your answer"
                                        }
                                    AgentAttentionKind.GENERIC, AgentAttentionKind.NONE ->
                                        when (eff) {
                                            HermesLocale.ZH_CN -> "${lead.agentLabel} 需要处理"
                                            HermesLocale.AR -> "${lead.agentLabel} يتطلب انتباهك"
                                            else -> "${lead.agentLabel} needs attention"
                                        }
                                }
                        add(leadCue)
                        if (totalToolCalls > 0) add(toolCallsLabel(totalToolCalls, eff))
                    }
                    else -> {
                        if (runningOnlyCount > 1) add(stageLabel(lead.stage, eff))
                        if (totalToolCalls > 0) {
                            add(toolCallsLabel(totalToolCalls, eff))
                        } else if (runningOnlyCount <= 1 && progressPercent == null) {
                            add(
                                when (eff) {
                                    HermesLocale.ZH_CN -> "点击查看实时进度"
                                    HermesLocale.AR -> "انقر لعرض التقدم المباشر"
                                    else -> "Tap to view live progress"
                                },
                            )
                        }
                        if (progressPercent != null) add("$progressPercent%")
                    }
                }
                if (totalEntries > 1) {
                    add(
                        when (eff) {
                            HermesLocale.ZH_CN -> "共 $totalEntries 个活跃会话"
                            HermesLocale.AR -> "$totalEntries محادثات نشطة"
                            else -> "$totalEntries active chats"
                        },
                    )
                }
            }
        return parts.joinToString(" · ")
    }

    fun staleJumpNoAccount(locale: HermesLocale): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "原任务通知已失效或不属于当前账号。"
            HermesLocale.AR -> "إشعار المهمة الأصلي لم يعد صالحًا أو ينتمي إلى حساب آخر."
            else -> "This task notification is no longer valid or belongs to another account."
        }

    fun staleJumpDenied(locale: HermesLocale): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "原任务通知已失效或无权访问。"
            HermesLocale.AR -> "انتهت صلاحية إشعار المهمة الأصلي أو لم يعد لديك إذن للوصول."
            else -> "This task notification has expired or you no longer have access."
        }

    fun staleJumpFinishEdit(locale: HermesLocale): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "请先完成当前编辑，再打开原对话。"
            HermesLocale.AR -> "أنهِ التعديل الحالي قبل فتح المحادثة الأصلية."
            else -> "Finish your current edit before opening the original chat."
        }

    fun staleJumpOpenFailed(locale: HermesLocale): String =
        when (effectiveLocale(locale)) {
            HermesLocale.ZH_CN -> "未能打开原对话，请刷新列表后重试。"
            HermesLocale.AR -> "تعذّر فتح المحادثة الأصلية. حدّث القائمة وحاول مرة أخرى."
            else -> "Could not open the original chat. Refresh the list and try again."
        }
}

@Immutable
internal data class RelayLiveActivityAgent(
    val sessionKey: String,
    val profileKey: String,
    val startedAtEpochSec: Long,
    val toolCalls: Int,
    val status: AgentLiveStage,
    val attentionNeeded: Boolean,
    val attentionLabel: String? = null,
)

@Immutable
internal data class RelayLiveActivitySnapshot(
    val version: Int,
    val source: String,
    val profileKey: String,
    val seq: Long,
    val updatedEpochSec: Long,
    val expiresEpochSec: Long,
    val ttlSeconds: Int,
    val agents: List<RelayLiveActivityAgent>,
) {
    fun isExpiredAt(nowEpochSec: Long): Boolean = nowEpochSec >= expiresEpochSec
}

@Immutable
internal data class RelayLiveActivityEnvelope(
    val version: Int,
    val serverNowEpochSec: Long,
    val activities: List<RelayLiveActivitySnapshot>,
)

/**
 * Local active run input fed from in-app session / command center state.
 */
@Immutable
internal data class LocalAgentRunProgress(
    val serverOrigin: String,
    val accountId: String,
    val profileKey: String,
    val agentDisplayName: String,
    val sessionKey: String,
    val stage: AgentLiveStage,
    val toolCalls: Int = 0,
    val attentionNeeded: Boolean = false,
    val attentionLabel: String? = null,
    val progressPercent: Int? = null,
    val startedAtEpochSec: Long = 0L,
    val stoppable: Boolean = true,
    val runKey: String? = null,
    val attentionKind: AgentAttentionKind =
        if (attentionNeeded) AgentAttentionKind.GENERIC else AgentAttentionKind.NONE,
)

@Immutable
internal data class AgentProgressJumpTarget(
    val serverOrigin: String? = null,
    val accountId: String? = null,
    val profileKey: String,
    val sessionKey: String,
    val runKey: String? = null,
)

@Immutable
internal data class AgentProgressJumpRoute(
    val serverOrigin: String,
    val accountId: String,
    val profileKey: String,
    val sessionKey: String,
    val runKey: String? = null,
) {
    /**
     * Opaque SHA-256 hex digest derived from length-prefixed canonical route fields so no raw
     * server URLs, account IDs, profile keys, session keys, or run keys leak into `Intent.data`.
     */
    fun routeHash(): String {
        val digest =
            canonicalProgressRouteDigest(
                serverOrigin = serverOrigin,
                accountId = accountId,
                profileKey = profileKey,
                sessionKey = sessionKey,
                runKey = runKey,
            )
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun toIntentUriString(): String = "$AGENT_PROGRESS_JUMP_URI_SCHEME://$AGENT_PROGRESS_JUMP_URI_HOST/${routeHash()}"

    fun toIntentUri(): Uri = Uri.parse(toIntentUriString())

    /**
     * Deterministic non-zero positive per-route `PendingIntent` request code derived from the
     * canonical route digest.
     */
    fun requestCode(): Int {
        val digest =
            canonicalProgressRouteDigest(
                serverOrigin = serverOrigin,
                accountId = accountId,
                profileKey = profileKey,
                sessionKey = sessionKey,
                runKey = runKey,
            )
        val raw =
            ((digest[0].toInt() and 0xFF) shl 24) or
                ((digest[1].toInt() and 0xFF) shl 16) or
                ((digest[2].toInt() and 0xFF) shl 8) or
                (digest[3].toInt() and 0xFF)
        val masked = raw and 0x7FFF_FFFF
        return if (masked == 0) 1 else masked
    }
}

@Immutable
internal data class LocalSessionProgressCandidate(
    val profileKey: String,
    val agentDisplayName: String,
    val sessionKey: String,
    val runKey: String,
    val startedAtEpochSec: Long,
    val parts: List<Part>,
    val hasOpenApproval: Boolean,
    val hasOpenClarification: Boolean,
    val hostedRoomKey: String? = null,
    val placeholderSid: Boolean = false,
    val previewUnavailable: Boolean = false,
    val stale: Boolean = false,
    val archivedKnown: Boolean = false,
    val sessionDenied: Boolean = false,
    val liveFinished: Boolean = false,
    val ownerAccountId: String = "",
    val ownerServerOrigin: String = "",
    val stoppable: Boolean = false,
)

internal sealed interface AgentProgressJumpValidation {
    data class Valid(
        val route: AgentProgressJumpRoute,
        val targetSessionKey: String,
    ) : AgentProgressJumpValidation

    data class Rejected(
        val reason: String,
    ) : AgentProgressJumpValidation
}

internal fun normalizeProgressOrigin(origin: String?): String = origin?.trim()?.trimEnd('/').orEmpty()

private fun canonicalProgressRouteDigest(
    serverOrigin: String,
    accountId: String,
    profileKey: String,
    sessionKey: String,
    runKey: String?,
): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")

    fun updateField(value: String) {
        val bytes = value.encodeToByteArray()
        digest.update((bytes.size ushr 24).toByte())
        digest.update((bytes.size ushr 16).toByte())
        digest.update((bytes.size ushr 8).toByte())
        digest.update(bytes.size.toByte())
        digest.update(bytes)
    }
    updateField(normalizeProgressOrigin(serverOrigin))
    updateField(accountId.trim())
    updateField(profileKey.trim())
    updateField(sessionKey.trim())
    updateField(runKey?.trim().orEmpty())
    return digest.digest()
}

internal fun filterAuthorizedProgressProfiles(
    profiles: Iterable<String>,
    isDirectoryDenied: (String) -> Boolean,
): Set<String> = profiles.filterTo(mutableSetOf()) { prof -> !isDirectoryDenied(prof) }

internal fun deriveLocalAgentLiveStage(
    parts: List<Part>,
    hasOpenApproval: Boolean,
    hasOpenClarification: Boolean,
): AgentLiveStage =
    when {
        hasOpenApproval || hasOpenClarification -> AgentLiveStage.WAITING
        parts.any { part ->
            (part is Part.Tool && toolIsRunning(part)) ||
                (part is Part.Subagent && part.status.lowercase(Locale.ROOT) in ACTIVE_SUBAGENT_STATUSES)
        } -> AgentLiveStage.TOOL
        (parts.lastOrNull() as? Part.Text)?.text?.isNotEmpty() == true -> AgentLiveStage.WRITING
        else -> AgentLiveStage.THINKING
    }

private val LOCAL_RUN_ORDER: Comparator<LocalAgentRunProgress> =
    compareByDescending<LocalAgentRunProgress> { it.attentionNeeded || it.stage == AgentLiveStage.WAITING }
        .thenBy { if (it.startedAtEpochSec > 0L) it.startedAtEpochSec else Long.MAX_VALUE }
        .thenBy { it.profileKey }
        .thenBy { it.sessionKey }
        .thenBy { it.runKey.orEmpty() }

internal fun buildLocalAgentRunProgressList(
    candidates: List<LocalSessionProgressCandidate>,
    allowedProfiles: Set<String>,
    activeServerOrigin: String,
    activeAccountId: String,
): List<LocalAgentRunProgress> {
    val normOrigin = normalizeProgressOrigin(activeServerOrigin)
    val normAccount = activeAccountId.trim()
    if (normOrigin.isEmpty() || normAccount.isEmpty() || allowedProfiles.isEmpty()) return emptyList()
    return candidates
        .asSequence()
        .filter { candidate ->
            candidate.hostedRoomKey == null &&
                !candidate.placeholderSid &&
                !candidate.previewUnavailable &&
                !candidate.stale &&
                !candidate.archivedKnown &&
                !candidate.sessionDenied &&
                !candidate.liveFinished &&
                candidate.profileKey in allowedProfiles &&
                candidate.ownerAccountId.trim() == normAccount &&
                normalizeProgressOrigin(candidate.ownerServerOrigin) == normOrigin &&
                candidate.sessionKey.isNotBlank() &&
                candidate.runKey.isNotBlank()
        }.map { candidate ->
            val attentionKind =
                when {
                    candidate.hasOpenApproval -> AgentAttentionKind.APPROVAL
                    candidate.hasOpenClarification -> AgentAttentionKind.CLARIFICATION
                    else -> AgentAttentionKind.NONE
                }
            val needsAttention = attentionKind != AgentAttentionKind.NONE
            val stage =
                deriveLocalAgentLiveStage(
                    parts = candidate.parts,
                    hasOpenApproval = candidate.hasOpenApproval,
                    hasOpenClarification = candidate.hasOpenClarification,
                )
            LocalAgentRunProgress(
                serverOrigin = normOrigin,
                accountId = normAccount,
                profileKey = candidate.profileKey,
                agentDisplayName = candidate.agentDisplayName.ifBlank { candidate.profileKey },
                sessionKey = candidate.sessionKey,
                stage = stage,
                toolCalls = candidate.parts.count { it is Part.Tool },
                attentionNeeded = needsAttention,
                attentionLabel = null,
                startedAtEpochSec = candidate.startedAtEpochSec.coerceAtLeast(0L),
                stoppable = candidate.stoppable,
                runKey = candidate.runKey,
                attentionKind = attentionKind,
            )
        }.sortedWith(LOCAL_RUN_ORDER)
        .toList()
}

internal fun collectLocalAgentRunProgress(
    sessions: Iterable<SessionState>,
    allowedProfiles: Set<String>,
    activeServerOrigin: String,
    activeAccountId: String,
    botLabels: Map<String, String>,
    locateSession: (SessionState) -> TaskLocation?,
    isSessionDenied: (SessionState) -> Boolean,
): List<LocalAgentRunProgress> {
    val candidates =
        sessions.distinctBy { it.key }.mapNotNull { session ->
            if (session.hostedRoomKey != null ||
                session.placeholderSid ||
                session.previewUnavailable ||
                session.stale ||
                session.archivedKnown ||
                isSessionDenied(session)
            ) {
                return@mapNotNull null
            }
            val turn = session.live?.takeUnless { it.finished } ?: return@mapNotNull null
            val location = locateSession(session) ?: return@mapNotNull null
            val profileKey = location.owner.profile
            val sessionKey = location.sessionId ?: session.sessionId ?: session.key
            val promptBlocked = session.blocksPromptResponses(turn)
            val now = if (promptBlocked) 0L else System.currentTimeMillis()
            val hasOpenApproval =
                !promptBlocked &&
                    turn.parts.any { it is Part.Approval && it.resolved == null && !it.promptExpired(now) }
            val hasOpenClarification =
                !promptBlocked &&
                    turn.parts.any { it is Part.Clarify && it.resolved == null && !it.promptExpired(now) }
            LocalSessionProgressCandidate(
                profileKey = profileKey,
                agentDisplayName = botLabels[profileKey] ?: profileKey,
                sessionKey = sessionKey,
                runKey = turn.startedAt.toString(),
                startedAtEpochSec = turn.startedAt / 1_000L,
                parts = turn.parts,
                hasOpenApproval = hasOpenApproval,
                hasOpenClarification = hasOpenClarification,
                hostedRoomKey = session.hostedRoomKey,
                placeholderSid = session.placeholderSid,
                previewUnavailable = session.previewUnavailable,
                stale = session.stale,
                archivedKnown = session.archivedKnown,
                sessionDenied = false,
                liveFinished = turn.finished,
                ownerAccountId = location.owner.account,
                ownerServerOrigin = location.owner.server,
                // Notification stop stays disabled until a verified per-run stop receiver exists;
                // users tap the notification to return to the exact session and use in-app stop controls.
                stoppable = false,
            )
        }
    return buildLocalAgentRunProgressList(
        candidates = candidates,
        allowedProfiles = allowedProfiles,
        activeServerOrigin = activeServerOrigin,
        activeAccountId = activeAccountId,
    )
}

internal fun buildAgentProgressJumpRoute(target: AgentProgressJumpTarget): AgentProgressJumpRoute? {
    val origin = normalizeProgressOrigin(target.serverOrigin)
    val accountId = target.accountId?.trim().orEmpty()
    val profileKey = target.profileKey.trim()
    val sessionKey = target.sessionKey.trim()
    if (origin.isEmpty() || accountId.isEmpty() || profileKey.isEmpty() || sessionKey.isEmpty()) {
        return null
    }
    val runKey = target.runKey?.trim()?.takeIf(String::isNotEmpty)
    return AgentProgressJumpRoute(
        serverOrigin = origin,
        accountId = accountId,
        profileKey = profileKey,
        sessionKey = sessionKey,
        runKey = runKey,
    )
}

internal fun parseAgentProgressJumpRoute(
    action: String?,
    launchedFromHistory: Boolean,
    serverOrigin: String?,
    accountId: String?,
    profileKey: String?,
    sessionKey: String?,
    runKey: String?,
    dataUri: String? = null,
): AgentProgressJumpRoute? {
    if (action != ACTION_OPEN_AGENT_PROGRESS || launchedFromHistory) return null
    val origin = normalizeProgressOrigin(serverOrigin)
    val trimmedAccount = accountId?.trim().orEmpty()
    val trimmedProfile = profileKey?.trim().orEmpty()
    val trimmedSession = sessionKey?.trim().orEmpty()
    if (origin.isEmpty() || trimmedAccount.isEmpty() || trimmedProfile.isEmpty() || trimmedSession.isEmpty()) {
        return null
    }
    val trimmedRunKey = runKey?.trim()?.takeIf(String::isNotEmpty)
    val route =
        AgentProgressJumpRoute(
            serverOrigin = origin,
            accountId = trimmedAccount,
            profileKey = trimmedProfile,
            sessionKey = trimmedSession,
            runKey = trimmedRunKey,
        )
    if (dataUri != null && dataUri != route.toIntentUriString()) return null
    return route
}

internal fun isAgentProgressLocalRunValid(
    routeRunKey: String?,
    routeSessionKey: String,
    liveRunKey: String?,
    liveFinished: Boolean,
): Boolean {
    if (routeRunKey == null || routeRunKey == routeSessionKey || liveRunKey == null) return true
    return !liveFinished && liveRunKey == routeRunKey
}

internal fun validateAgentProgressJumpRoute(
    route: AgentProgressJumpRoute?,
    activeAccountId: String?,
    activeServerOrigin: String?,
    authorizedProfiles: Set<String>?,
    isSessionValid: (profileKey: String, sessionKey: String, runKey: String?) -> Boolean,
    isExpiredOrDismissed: Boolean = false,
): AgentProgressJumpValidation {
    if (route == null) return AgentProgressJumpValidation.Rejected("missing_route")
    if (isExpiredOrDismissed) return AgentProgressJumpValidation.Rejected("expired_or_dismissed")
    val normActiveAccount = activeAccountId?.trim().orEmpty()
    val normActiveOrigin = normalizeProgressOrigin(activeServerOrigin)
    if (normActiveAccount.isEmpty() || normActiveOrigin.isEmpty()) {
        return AgentProgressJumpValidation.Rejected("no_active_account")
    }
    if (route.accountId != normActiveAccount || route.serverOrigin != normActiveOrigin) {
        return AgentProgressJumpValidation.Rejected("account_or_server_mismatch")
    }
    if (authorizedProfiles == null || route.profileKey !in authorizedProfiles) {
        return AgentProgressJumpValidation.Rejected("unauthorized_bot")
    }
    if (!isSessionValid(route.profileKey, route.sessionKey, route.runKey)) {
        return AgentProgressJumpValidation.Rejected("invalid_or_stale_session")
    }
    return AgentProgressJumpValidation.Valid(route = route, targetSessionKey = route.sessionKey)
}

/**
 * Tracks the currently active notification route and recently dismissed/superseded routes so
 * late taps from stale OS shade entries are rejected safely without mis-opening sessions.
 */
internal class AgentProgressRouteTracker(
    private val maxDismissed: Int = 32,
) {
    private val lock = Any()
    private var activeRoute: AgentProgressJumpRoute? = null
    private val dismissedRoutes = linkedSetOf<AgentProgressJumpRoute>()

    fun onPublished(route: AgentProgressJumpRoute?) {
        synchronized(lock) {
            val prev = activeRoute
            if (prev != null && prev != route) {
                recordDismissedLocked(prev)
            }
            if (route != null) {
                dismissedRoutes.remove(route)
            }
            activeRoute = route
        }
    }

    fun onDismissed() {
        synchronized(lock) {
            activeRoute?.let(::recordDismissedLocked)
            activeRoute = null
        }
    }

    fun isDismissedOrSuperseded(route: AgentProgressJumpRoute): Boolean =
        synchronized(lock) {
            route in dismissedRoutes
        }

    fun currentActiveRoute(): AgentProgressJumpRoute? = synchronized(lock) { activeRoute }

    private fun recordDismissedLocked(route: AgentProgressJumpRoute) {
        dismissedRoutes.remove(route)
        dismissedRoutes.add(route)
        while (dismissedRoutes.size > maxDismissed) {
            val oldest = dismissedRoutes.iterator()
            if (!oldest.hasNext()) break
            oldest.next()
            oldest.remove()
        }
    }
}

internal object AgentProgressJumpIntent {
    fun createIntent(
        context: Context,
        target: AgentProgressJumpTarget,
    ): Intent? = buildAgentProgressJumpRoute(target)?.let { createIntent(context, it) }

    fun createIntent(
        context: Context,
        route: AgentProgressJumpRoute,
    ): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_AGENT_PROGRESS)
            .setData(route.toIntentUri())
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_AGENT_PROGRESS_SERVER_ORIGIN, route.serverOrigin)
            .putExtra(EXTRA_AGENT_PROGRESS_ACCOUNT_ID, route.accountId)
            .putExtra(EXTRA_AGENT_PROGRESS_PROFILE_KEY, route.profileKey)
            .putExtra(EXTRA_AGENT_PROGRESS_SESSION_KEY, route.sessionKey)
            .apply {
                if (route.runKey != null) {
                    putExtra(EXTRA_AGENT_PROGRESS_RUN_KEY, route.runKey)
                }
            }

    fun createPendingIntent(
        context: Context,
        target: AgentProgressJumpTarget,
    ): PendingIntent? {
        val route = buildAgentProgressJumpRoute(target) ?: return null
        return PendingIntent.getActivity(
            context,
            route.requestCode(),
            createIntent(context, route),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun lookupPendingIntent(
        context: Context,
        route: AgentProgressJumpRoute,
    ): PendingIntent? =
        PendingIntent.getActivity(
            context,
            route.requestCode(),
            createIntent(context, route),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )

    fun consume(intent: Intent?): AgentProgressJumpRoute? {
        if (intent?.action != ACTION_OPEN_AGENT_PROGRESS) return null
        val launchedFromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        val dataUri = intent.dataString
        val route =
            if (dataUri == null) {
                null
            } else {
                parseAgentProgressJumpRoute(
                    action = intent.action,
                    launchedFromHistory = launchedFromHistory,
                    serverOrigin = intent.getStringExtra(EXTRA_AGENT_PROGRESS_SERVER_ORIGIN),
                    accountId = intent.getStringExtra(EXTRA_AGENT_PROGRESS_ACCOUNT_ID),
                    profileKey = intent.getStringExtra(EXTRA_AGENT_PROGRESS_PROFILE_KEY),
                    sessionKey = intent.getStringExtra(EXTRA_AGENT_PROGRESS_SESSION_KEY),
                    runKey = intent.getStringExtra(EXTRA_AGENT_PROGRESS_RUN_KEY),
                    dataUri = dataUri,
                )
            }
        // Always strip action, data, and extras so re-delivery, rotation, or account switch never replays it.
        intent.action = null
        intent.data = null
        intent.removeExtra(EXTRA_AGENT_PROGRESS_SERVER_ORIGIN)
        intent.removeExtra(EXTRA_AGENT_PROGRESS_ACCOUNT_ID)
        intent.removeExtra(EXTRA_AGENT_PROGRESS_PROFILE_KEY)
        intent.removeExtra(EXTRA_AGENT_PROGRESS_SESSION_KEY)
        intent.removeExtra(EXTRA_AGENT_PROGRESS_RUN_KEY)
        return route
    }
}

@Immutable
internal data class AgentProgressEntry(
    val profileKey: String,
    val agentLabel: String,
    val sessionKey: String,
    val stage: AgentLiveStage,
    val toolCalls: Int,
    val attentionNeeded: Boolean,
    val attentionLabel: String? = null,
    val progressPercent: Int? = null,
    val fromRelay: Boolean,
    val stoppable: Boolean,
    val serverOrigin: String? = null,
    val accountId: String? = null,
    val runKey: String? = null,
    val startedAtEpochSec: Long = 0L,
    val attentionKind: AgentAttentionKind =
        if (attentionNeeded) AgentAttentionKind.GENERIC else AgentAttentionKind.NONE,
)

@Immutable
internal data class AgentProgressSegmentSpec(
    val stage: AgentLiveStage,
    val length: Int,
    val colorArgb: Int,
)

/**
 * Privacy-safe, framework-independent projection driving both Android 14 (API 34–35) ongoing
 * progress notifications and Android 16 (API 36+) `Notification.ProgressStyle` Live Updates.
 */
@Immutable
internal data class AgentProgressNotificationSpec(
    val title: String,
    val text: String,
    val shortCriticalText: String,
    val activeCount: Int,
    val runningOnlyCount: Int,
    val totalToolCalls: Int,
    val attentionCount: Int,
    val leadStage: AgentLiveStage,
    val progressPercent: Int?,
    val indeterminate: Boolean,
    val segments: List<AgentProgressSegmentSpec>,
    val milestonePoints: List<Int>,
    val jumpTarget: AgentProgressJumpTarget,
    val canStop: Boolean,
    val useApi36ProgressStyle: Boolean,
    val requestPromotedLiveUpdate: Boolean,
    val locale: HermesLocale = HermesLocale.ZH_CN,
    val showProgress: Boolean = progressPercent != null || indeterminate,
)

/**
 * Parses `GET /v1/activity` responses from `relay/server.py` (`relay/ledger.py:325-370`) with
 * strict bounds validation and TTL / monotonic sequence tracking.
 */
internal object RelayLiveActivityParser {
    private const val MAX_AGENTS_PER_SNAPSHOT = 32

    fun parseEnvelope(
        rawJson: String,
        fallbackNowEpochSec: Long = System.currentTimeMillis() / 1_000L,
    ): RelayLiveActivityEnvelope {
        val root = JSONObject(rawJson)
        val version = root.optInt("v", 1)
        val nowSec = root.optLong("now", fallbackNowEpochSec)
        val list = root.optJSONArray("activities") ?: JSONArray()
        val snapshots =
            buildList {
                for (i in 0 until list.length()) {
                    val row = list.optJSONObject(i) ?: continue
                    parseSnapshot(row)?.let(::add)
                }
            }
        return RelayLiveActivityEnvelope(
            version = version,
            serverNowEpochSec = nowSec,
            activities = snapshots,
        )
    }

    private fun parseSnapshot(obj: JSONObject): RelayLiveActivitySnapshot? {
        val source = obj.optString("source").trim()
        val profileKey = obj.optString("profile_key").trim()
        if (source.isEmpty() || profileKey.isEmpty()) return null
        val seq = obj.optLong("seq", -1L)
        val updated = obj.optLong("updated", 0L)
        val expires = obj.optLong("expires", 0L)
        val ttl = obj.optInt("ttl_seconds", 0)
        if (seq < 0L || expires <= 0L || ttl <= 0) return null

        val agentsArray = obj.optJSONArray("agents") ?: JSONArray()
        val limit = minOf(agentsArray.length(), MAX_AGENTS_PER_SNAPSHOT)
        val agents =
            buildList {
                for (index in 0 until limit) {
                    val entry = agentsArray.optJSONObject(index) ?: continue
                    val sessionKey = entry.optString("session_key").trim()
                    if (sessionKey.isEmpty()) continue
                    val entryProfile =
                        entry.optString("profile_key").trim().ifEmpty { profileKey }
                    val startedAt = entry.optLong("started_at", updated)
                    val toolCalls = entry.optInt("tool_calls", 0).coerceAtLeast(0)
                    val status = AgentLiveStage.fromWire(entry.optString("status"))
                    val rawAttention = entry.opt("attention")
                    val (attentionNeeded, attentionLabel) =
                        when (rawAttention) {
                            null, JSONObject.NULL -> false to null
                            is Boolean -> rawAttention to null
                            is String -> {
                                val cleaned = rawAttention.trim().take(64)
                                cleaned.isNotEmpty() to cleaned.ifEmpty { null }
                            }
                            else -> false to null
                        }
                    add(
                        RelayLiveActivityAgent(
                            sessionKey = sessionKey,
                            profileKey = entryProfile,
                            startedAtEpochSec = startedAt,
                            toolCalls = toolCalls,
                            status = status,
                            attentionNeeded = attentionNeeded,
                            attentionLabel = attentionLabel,
                        ),
                    )
                }
            }

        return RelayLiveActivitySnapshot(
            version = obj.optInt("v", 1),
            source = source,
            profileKey = profileKey,
            seq = seq,
            updatedEpochSec = updated,
            expiresEpochSec = expires,
            ttlSeconds = ttl,
            agents = agents,
        )
    }
}

internal sealed interface RelayLiveActivityFetchResult {
    data class Success(
        val envelope: RelayLiveActivityEnvelope,
    ) : RelayLiveActivityFetchResult

    data object Unauthorized : RelayLiveActivityFetchResult

    data object Revoked : RelayLiveActivityFetchResult

    data class Failure(
        val message: String,
    ) : RelayLiveActivityFetchResult
}

/**
 * Hardened `GET /v1/activity` reader matching `relay/server.py` (HTTPS-enforced except loopback
 * test servers, redirects disabled, bounded 32 KiB body read, distinct 401/403 revocation states).
 */
internal class RelayLiveActivityClient(
    baseClient: OkHttpClient = OkHttpClient(),
    private val services: ServiceAvailability = ServiceAvailability(),
) {
    private val http: OkHttpClient =
        baseClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

    suspend fun fetchActivity(
        relayBaseUrl: HttpUrl,
        deviceToken: String,
        deviceId: String? = null,
        installId: String? = null,
        scopeId: String? = null,
        profileKey: String? = null,
    ): RelayLiveActivityFetchResult =
        withContext(Dispatchers.IO) {
            if (!isAllowedRelayUrl(relayBaseUrl)) {
                return@withContext RelayLiveActivityFetchResult.Failure("中继地址必须使用 HTTPS")
            }
            val token = deviceToken.trim()
            if (token.isEmpty()) {
                return@withContext RelayLiveActivityFetchResult.Unauthorized
            }
            val urlBuilder = relayBaseUrl.newBuilder().addPathSegments("v1/activity")
            deviceId?.takeIf(String::isNotBlank)?.let { urlBuilder.addQueryParameter("device", it) }
            installId?.takeIf(String::isNotBlank)?.let { urlBuilder.addQueryParameter("install", it) }
            scopeId?.takeIf(String::isNotBlank)?.let { urlBuilder.addQueryParameter("scope", it) }
            profileKey?.takeIf(String::isNotBlank)?.let { urlBuilder.addQueryParameter("profile_key", it) }

            val request =
                Request
                    .Builder()
                    .url(urlBuilder.build())
                    .header("Authorization", "Bearer $token")
                    .header("Accept", "application/json")
                    .get()
                    .build()

            val target =
                ServiceTarget.phone(
                    ServiceId.RELAY_ACTIVITY,
                    ServiceAction.GET,
                    ServiceScope.of(relayBaseUrl.host, relayBaseUrl.port.toString(), profileKey, scopeId),
                )
            try {
                http.observing(services, target).newCall(request).consumeRead { response ->
                    when (response.code) {
                        401 -> RelayLiveActivityFetchResult.Unauthorized
                        403 -> RelayLiveActivityFetchResult.Revoked
                        in 200..299 -> {
                            val source = response.body.source()
                            if (source.request(MAX_ACTIVITY_BYTES + 1L)) {
                                return@consumeRead RelayLiveActivityFetchResult.Failure("活动状态响应超出安全上限")
                            }
                            val text = source.readUtf8()
                            val envelope = RelayLiveActivityParser.parseEnvelope(text)
                            RelayLiveActivityFetchResult.Success(envelope)
                        }
                        else ->
                            RelayLiveActivityFetchResult.Failure("暂时无法读取中继活动状态（${response.code}）")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                RelayLiveActivityFetchResult.Failure("网络连接中断，未能读取实时活动状态")
            } catch (_: Exception) {
                RelayLiveActivityFetchResult.Failure("无法解析中继活动状态")
            }
        }

    companion object {
        private const val MAX_ACTIVITY_BYTES = 32_768L

        internal fun isAllowedRelayUrl(url: HttpUrl): Boolean {
            if (url.isHttps) return true
            val host = url.host.lowercase(Locale.ROOT)
            return host == "127.0.0.1" || host == "localhost" || host == "::1"
        }
    }
}

/**
 * Merges local active runs and relay Live Activity snapshots with monotonic sequence ordering,
 * expiry eviction, account/profile isolation, and API 34 vs API 36 notification projection.
 */
internal class AgentProgressProjector(
    private val nowEpochSecProvider: () -> Long = { System.currentTimeMillis() / 1_000L },
) {
    private data class ScopedRelaySnapshot(
        val normalizedOrigin: String,
        val accountId: String,
        val snapshot: RelayLiveActivitySnapshot,
    )

    private data class ScopedSessionKey(
        val normalizedOrigin: String,
        val accountId: String,
        val profileKey: String,
        val sessionKey: String,
    )

    private data class ObservedLocalRun(
        val startedAtEpochSec: Long,
        val runKey: String?,
    )

    private data class SuppressedRelayTurn(
        val startedAtEpochSec: Long,
        val recordedAtEpochSec: Long,
    )

    private val lock = Any()
    private val latestRelayByKey = linkedMapOf<String, ScopedRelaySnapshot>()
    private val activeLocalByKey = linkedMapOf<ScopedSessionKey, ObservedLocalRun>()
    private val suppressedRelayByKey = linkedMapOf<ScopedSessionKey, SuppressedRelayTurn>()

    fun ingestRelayEnvelope(
        envelope: RelayLiveActivityEnvelope,
        serverOrigin: String = "",
        accountId: String = "",
        nowEpochSec: Long = maxOf(envelope.serverNowEpochSec, nowEpochSecProvider()),
    ) {
        val normOrigin = normalizeOrigin(serverOrigin)
        val trimmedAccount = accountId.trim()
        synchronized(lock) {
            pruneExpiredLocked(nowEpochSec)
            for (snapshot in envelope.activities) {
                if (snapshot.isExpiredAt(nowEpochSec)) continue
                // Match relay/ledger.py PK (install, profile_key): scoped per (origin, account, profile).
                val key = "$normOrigin\u0000$trimmedAccount\u0000${snapshot.profileKey}"
                val prev = latestRelayByKey[key]?.snapshot
                // Reject stale lower-seq snapshots from the same source; newer source replaces cleanly.
                if (prev != null &&
                    !prev.isExpiredAt(nowEpochSec) &&
                    prev.source == snapshot.source &&
                    snapshot.seq < prev.seq
                ) {
                    continue
                }
                latestRelayByKey[key] = ScopedRelaySnapshot(normOrigin, trimmedAccount, snapshot)
            }
        }
    }

    fun clearRelayState(
        serverOrigin: String? = null,
        accountId: String? = null,
    ) {
        val normOrigin = serverOrigin?.let(::normalizeOrigin)
        val trimmedAccount = accountId?.trim()
        synchronized(lock) {
            if (normOrigin == null && trimmedAccount == null) {
                latestRelayByKey.clear()
                activeLocalByKey.clear()
                suppressedRelayByKey.clear()
                return
            }
            val iterator = latestRelayByKey.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                val originMatch = normOrigin == null || entry.normalizedOrigin == normOrigin
                val accountMatch = trimmedAccount == null || entry.accountId == trimmedAccount
                if (originMatch && accountMatch) iterator.remove()
            }
            val localIterator = activeLocalByKey.keys.iterator()
            while (localIterator.hasNext()) {
                val key = localIterator.next()
                val originMatch = normOrigin == null || key.normalizedOrigin == normOrigin
                val accountMatch = trimmedAccount == null || key.accountId == trimmedAccount
                if (originMatch && accountMatch) localIterator.remove()
            }
            val suppressedIterator = suppressedRelayByKey.keys.iterator()
            while (suppressedIterator.hasNext()) {
                val key = suppressedIterator.next()
                val originMatch = normOrigin == null || key.normalizedOrigin == normOrigin
                val accountMatch = trimmedAccount == null || key.accountId == trimmedAccount
                if (originMatch && accountMatch) suppressedIterator.remove()
            }
        }
    }

    /**
     * @param reportedTotalActiveRunCount Overlapping total active run count reported by an aggregate
     *   source such as `CommandCenterCounts.activeRuns` (not summed with [localRuns]). Values > 1
     *   suppress [AgentProgressNotificationSpec.canStop].
     */
    fun project(
        localRuns: List<LocalAgentRunProgress>,
        allowedProfiles: Set<String>? = null,
        activeServerOrigin: String? = null,
        activeAccountId: String? = null,
        apiLevel: Int = Build.VERSION.SDK_INT,
        enablePromotedLiveUpdates: Boolean = true,
        nowEpochSec: Long = nowEpochSecProvider(),
        reportedTotalActiveRunCount: Int = 0,
        locale: HermesLocale = HermesLocale.ZH_CN,
    ): AgentProgressNotificationSpec? {
        val normOrigin = activeServerOrigin?.let(::normalizeProgressOrigin)
        val normAccount = activeAccountId?.trim()
        val entriesByKey = linkedMapOf<String, AgentProgressEntry>()
        val explicitlyIdleMaxStartedAt = linkedMapOf<ScopedSessionKey, Long>()
        val currentActiveLocalRuns = linkedMapOf<ScopedSessionKey, ObservedLocalRun>()
        val newlyObservedIdle = linkedMapOf<ScopedSessionKey, Long>()

        fun isLocalRunActive(run: LocalAgentRunProgress): Boolean =
            run.stage.isActive ||
                run.attentionNeeded ||
                run.attentionKind != AgentAttentionKind.NONE ||
                run.stage == AgentLiveStage.WAITING

        // Resolve duplicate scopedKey entries deterministically before populating downstream maps:
        // active beats idle regardless of list order; among active entries prefer newer startedAt
        // (later entry on tie); among idle entries retain the highest startedAtEpochSec.
        val resolvedLocalRuns = linkedMapOf<ScopedSessionKey, LocalAgentRunProgress>()
        localRuns
            .filter { run ->
                (allowedProfiles == null || run.profileKey in allowedProfiles) &&
                    (normOrigin == null || normalizeProgressOrigin(run.serverOrigin) == normOrigin) &&
                    (normAccount == null || run.accountId.trim() == normAccount)
            }.forEach { run ->
                val scopedKey =
                    ScopedSessionKey(
                        normalizedOrigin = normalizeOrigin(run.serverOrigin),
                        accountId = run.accountId.trim(),
                        profileKey = run.profileKey,
                        sessionKey = run.sessionKey,
                    )
                val existing = resolvedLocalRuns[scopedKey]
                if (existing == null) {
                    resolvedLocalRuns[scopedKey] = run
                } else {
                    val runActive = isLocalRunActive(run)
                    val existingActive = isLocalRunActive(existing)
                    val runStarted = run.startedAtEpochSec.coerceAtLeast(0L)
                    val existingStarted = existing.startedAtEpochSec.coerceAtLeast(0L)
                    when {
                        runActive && !existingActive -> resolvedLocalRuns[scopedKey] = run
                        !runActive && existingActive -> Unit
                        runActive && runStarted >= existingStarted -> resolvedLocalRuns[scopedKey] = run
                        !runActive && runStarted > existingStarted -> resolvedLocalRuns[scopedKey] = run
                    }
                }
            }

        // 1. Local active runs win over relay snapshots for identical (profileKey, sessionKey);
        // explicitly idle or retired local runs suppress stale relay snapshots for the same or
        // earlier turn until TTL expiry without blocking genuinely newer turns.
        for ((scopedKey, run) in resolvedLocalRuns) {
            val key = "${run.profileKey}\u0000${run.sessionKey}"
            val safeStartedAt = run.startedAtEpochSec.coerceAtLeast(0L)
            val isWaiting =
                run.attentionNeeded ||
                    run.attentionKind != AgentAttentionKind.NONE ||
                    run.stage == AgentLiveStage.WAITING
            if (!run.stage.isActive && !isWaiting) {
                explicitlyIdleMaxStartedAt[scopedKey] = safeStartedAt
                newlyObservedIdle[scopedKey] = safeStartedAt
            } else {
                currentActiveLocalRuns[scopedKey] = ObservedLocalRun(safeStartedAt, run.runKey)
                val resolvedKind =
                    when {
                        run.attentionKind != AgentAttentionKind.NONE -> run.attentionKind
                        isWaiting -> AgentAttentionKind.GENERIC
                        else -> AgentAttentionKind.NONE
                    }
                entriesByKey[key] =
                    AgentProgressEntry(
                        profileKey = run.profileKey,
                        agentLabel = run.agentDisplayName.ifBlank { run.profileKey },
                        sessionKey = run.sessionKey,
                        stage = run.stage,
                        toolCalls = run.toolCalls.coerceAtLeast(0),
                        attentionNeeded = isWaiting,
                        attentionLabel = run.attentionLabel,
                        progressPercent = run.progressPercent?.coerceIn(0, 100),
                        fromRelay = false,
                        stoppable = run.stoppable && run.stage.isActive,
                        serverOrigin = run.serverOrigin,
                        accountId = run.accountId,
                        runKey = run.runKey?.trim()?.takeIf(String::isNotEmpty),
                        startedAtEpochSec = safeStartedAt,
                        attentionKind = resolvedKind,
                    )
            }
        }

        // 2. Merge live non-expired relay snapshots scoped strictly to active server & account.
        val liveRelay =
            synchronized(lock) {
                pruneExpiredLocked(nowEpochSec)
                val activeIterator = activeLocalByKey.entries.iterator()
                while (activeIterator.hasNext()) {
                    val (scopedKey, observed) = activeIterator.next()
                    val inScope =
                        (allowedProfiles == null || scopedKey.profileKey in allowedProfiles) &&
                            (normOrigin == null || scopedKey.normalizedOrigin == normOrigin) &&
                            (normAccount == null || scopedKey.accountId == normAccount)
                    if (inScope && scopedKey !in currentActiveLocalRuns) {
                        activeIterator.remove()
                        recordSuppressedRelayLocked(scopedKey, observed.startedAtEpochSec, nowEpochSec)
                    }
                }
                for ((scopedKey, startedAtEpochSec) in newlyObservedIdle) {
                    val prevObserved = activeLocalByKey.remove(scopedKey)
                    val effectiveStartedAt = maxOf(prevObserved?.startedAtEpochSec ?: 0L, startedAtEpochSec)
                    recordSuppressedRelayLocked(scopedKey, effectiveStartedAt, nowEpochSec)
                }
                for ((scopedKey, observed) in currentActiveLocalRuns) {
                    val prevObserved = activeLocalByKey.remove(scopedKey)
                    val effectiveStartedAt =
                        if (observed.startedAtEpochSec > 0L) {
                            observed.startedAtEpochSec
                        } else if (prevObserved != null && prevObserved.runKey == observed.runKey) {
                            prevObserved.startedAtEpochSec
                        } else {
                            0L
                        }
                    activeLocalByKey[scopedKey] = ObservedLocalRun(effectiveStartedAt, observed.runKey)
                }
                trimLocked(activeLocalByKey, MAX_TRACKED_LOCAL_KEYS)
                latestRelayByKey.values
                    .filter { scoped ->
                        (normOrigin == null || scoped.normalizedOrigin == normOrigin) &&
                            (normAccount == null || scoped.accountId == normAccount)
                    }.map { scoped ->
                        scoped.copy(
                            snapshot =
                                scoped.snapshot.copy(
                                    agents =
                                        scoped.snapshot.agents.filterNot { agent ->
                                            val relayKey =
                                                ScopedSessionKey(
                                                    normalizedOrigin = scoped.normalizedOrigin,
                                                    accountId = scoped.accountId,
                                                    profileKey = agent.profileKey,
                                                    sessionKey = agent.sessionKey,
                                                )
                                            val suppressed = suppressedRelayByKey[relayKey] ?: return@filterNot false
                                            agent.startedAtEpochSec <= suppressed.startedAtEpochSec
                                        },
                                ),
                        )
                    }
            }
        for (scoped in liveRelay) {
            for (agent in scoped.snapshot.agents) {
                val isWaiting = agent.attentionNeeded || agent.status == AgentLiveStage.WAITING
                if (!agent.status.isActive && !isWaiting) continue
                if (allowedProfiles != null && agent.profileKey !in allowedProfiles) continue
                val key = "${agent.profileKey}\u0000${agent.sessionKey}"
                val relayKey =
                    ScopedSessionKey(
                        normalizedOrigin = scoped.normalizedOrigin,
                        accountId = scoped.accountId,
                        profileKey = agent.profileKey,
                        sessionKey = agent.sessionKey,
                    )
                val maxIdleStartedAt = explicitlyIdleMaxStartedAt[relayKey]
                if (key in entriesByKey ||
                    (maxIdleStartedAt != null && (maxIdleStartedAt == 0L || agent.startedAtEpochSec <= maxIdleStartedAt))
                ) {
                    continue
                }
                entriesByKey[key] =
                    AgentProgressEntry(
                        profileKey = agent.profileKey,
                        agentLabel = agent.profileKey,
                        sessionKey = agent.sessionKey,
                        stage = agent.status,
                        toolCalls = agent.toolCalls,
                        attentionNeeded = isWaiting,
                        attentionLabel = agent.attentionLabel,
                        progressPercent = null,
                        fromRelay = true,
                        stoppable = false,
                        serverOrigin = scoped.normalizedOrigin.ifEmpty { activeServerOrigin },
                        accountId = scoped.accountId.ifEmpty { activeAccountId },
                        startedAtEpochSec = agent.startedAtEpochSec.coerceAtLeast(0L),
                        attentionKind = if (isWaiting) AgentAttentionKind.GENERIC else AgentAttentionKind.NONE,
                    )
            }
        }

        val entries = entriesByKey.values.sortedWith(ENTRY_ORDER)
        if (entries.isEmpty()) return null

        val attentionEntries = entries.filter { it.attentionNeeded || it.stage == AgentLiveStage.WAITING }
        val runningOnlyEntries =
            entries.filter { it.stage.isActive && !it.attentionNeeded && it.stage != AgentLiveStage.WAITING }
        val activeEntries = entries.filter { it.stage.isActive }
        val totalToolCalls = entries.sumOf { it.toolCalls }
        val lead = entries.first()

        // Use an explicit numeric percentage ONLY when the lead entry carries one from upstream.
        // Never fabricate milestone percentages and never average progress across unrelated tasks.
        val progressPercent = lead.progressPercent?.coerceIn(0, 100)
        val hasExplicitProgress = progressPercent != null
        val indeterminate = !hasExplicitProgress && lead.stage != AgentLiveStage.WAITING
        val showProgress = hasExplicitProgress || indeterminate

        val shortCriticalText =
            AgentProgressCopy.shortCriticalText(
                attentionCount = attentionEntries.size,
                runningOnlyCount = runningOnlyEntries.size,
                totalToolCalls = totalToolCalls,
                leadStage = lead.stage,
                leadAttentionKind = lead.attentionKind,
                locale = locale,
            )

        // Privacy-safe notification text (never exposes message bodies or secret prompts).
        val title =
            AgentProgressCopy.title(
                lead = lead,
                attentionCount = attentionEntries.size,
                runningOnlyCount = runningOnlyEntries.size,
                locale = locale,
            )
        val text =
            AgentProgressCopy.text(
                lead = lead,
                totalEntries = entries.size,
                attentionCount = attentionEntries.size,
                runningOnlyCount = runningOnlyEntries.size,
                totalToolCalls = totalToolCalls,
                progressPercent = progressPercent,
                locale = locale,
            )

        val useApi36 = apiLevel >= Build.VERSION_CODES.BAKLAVA
        val segments =
            if (hasExplicitProgress) {
                listOf(
                    AgentProgressSegmentSpec(AgentLiveStage.THINKING, 30, COLOR_STAGE_THINKING),
                    AgentProgressSegmentSpec(AgentLiveStage.TOOL, 40, COLOR_STAGE_TOOL),
                    AgentProgressSegmentSpec(AgentLiveStage.WRITING, 30, COLOR_STAGE_WRITING),
                )
            } else {
                emptyList()
            }
        val milestonePoints = if (hasExplicitProgress) listOf(30, 70) else emptyList()

        val totalActiveCount = maxOf(activeEntries.size, entries.size, reportedTotalActiveRunCount)
        val canStopSingleRun = totalActiveCount <= 1 && entries.size == 1 && entries.single().stoppable

        return AgentProgressNotificationSpec(
            title = title,
            text = text,
            shortCriticalText = shortCriticalText,
            activeCount = activeEntries.size,
            runningOnlyCount = runningOnlyEntries.size,
            totalToolCalls = totalToolCalls,
            attentionCount = attentionEntries.size,
            leadStage = lead.stage,
            progressPercent = progressPercent,
            indeterminate = indeterminate,
            segments = segments,
            milestonePoints = milestonePoints,
            jumpTarget =
                AgentProgressJumpTarget(
                    serverOrigin = lead.serverOrigin,
                    accountId = lead.accountId,
                    profileKey = lead.profileKey,
                    sessionKey = lead.sessionKey,
                    runKey = lead.runKey,
                ),
            canStop = canStopSingleRun,
            useApi36ProgressStyle = useApi36,
            requestPromotedLiveUpdate = useApi36 && enablePromotedLiveUpdates,
            locale = locale,
            showProgress = showProgress,
        )
    }

    private fun recordSuppressedRelayLocked(
        key: ScopedSessionKey,
        startedAtEpochSec: Long,
        nowEpochSec: Long,
    ) {
        val safeStartedAt = startedAtEpochSec.coerceAtLeast(0L)
        val previous = suppressedRelayByKey.remove(key)
        val mergedStartedAt = maxOf(previous?.startedAtEpochSec ?: 0L, safeStartedAt)
        suppressedRelayByKey[key] = SuppressedRelayTurn(mergedStartedAt, nowEpochSec)
        trimLocked(suppressedRelayByKey, MAX_SUPPRESSED_RELAY_KEYS)
    }

    private fun <K, V> trimLocked(
        map: LinkedHashMap<K, V>,
        maxEntries: Int,
    ) {
        val iterator = map.entries.iterator()
        while (map.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    private fun pruneExpiredLocked(nowEpochSec: Long) {
        val iterator = latestRelayByKey.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator
                    .next()
                    .value.snapshot
                    .isExpiredAt(nowEpochSec)
            ) {
                iterator.remove()
            }
        }
        val suppressedIterator = suppressedRelayByKey.entries.iterator()
        while (suppressedIterator.hasNext()) {
            val recordedAt = suppressedIterator.next().value.recordedAtEpochSec
            if (nowEpochSec < recordedAt || nowEpochSec - recordedAt >= SUPPRESSED_RELAY_TTL_SEC) {
                suppressedIterator.remove()
            }
        }
    }

    companion object {
        private const val MAX_TRACKED_LOCAL_KEYS = 256
        private const val MAX_SUPPRESSED_RELAY_KEYS = 512
        private const val SUPPRESSED_RELAY_TTL_SEC = 3_600L
        private const val COLOR_STAGE_THINKING = 0xFF2768AA.toInt()
        private const val COLOR_STAGE_TOOL = 0xFFC04D26.toInt()
        private const val COLOR_STAGE_WRITING = 0xFF1F7A54.toInt()

        private val ENTRY_ORDER: Comparator<AgentProgressEntry> =
            compareByDescending<AgentProgressEntry> { it.attentionNeeded || it.stage == AgentLiveStage.WAITING }
                .thenByDescending { it.stage.isActive }
                .thenBy { if (it.startedAtEpochSec > 0L) it.startedAtEpochSec else Long.MAX_VALUE }
                .thenBy { it.profileKey }
                .thenBy { it.sessionKey }
                .thenBy { it.runKey.orEmpty() }

        private fun normalizeOrigin(origin: String): String = normalizeProgressOrigin(origin)
    }
}

/**
 * Publishes or cancels the ongoing Hermes Agent Live Progress notification on Android 14+ (with
 * opt-in Android 16 `Notification.ProgressStyle` Live Updates).
 */
internal class AgentProgressNotificationPublisher(
    context: Context,
    private val notificationsAllowedOverride: (() -> Boolean)? = null,
) {
    private val appContext = context.applicationContext
    private val routeTracker = AgentProgressRouteTracker()
    private val stateLock = Any()
    private var activeJumpRoute: AgentProgressJumpRoute? = null
    private var activeJumpIntent: PendingIntent? = null

    fun isRouteDismissedOrSuperseded(route: AgentProgressJumpRoute): Boolean = routeTracker.isDismissedOrSuperseded(route)

    fun ensureChannel(locale: HermesLocale = HermesLocale.ZH_CN) {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        val channelName = AgentProgressCopy.channelName(locale)
        val channelDescription = AgentProgressCopy.channelDescription(locale)
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null &&
            existing.name?.toString() == channelName &&
            existing.description == channelDescription
        ) {
            return
        }
        val channel =
            NotificationChannel(CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_LOW).apply {
                description = channelDescription
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        manager.createNotificationChannel(channel)
    }

    fun publish(
        spec: AgentProgressNotificationSpec?,
        jumpIntent: PendingIntent? = null,
        stopIntent: PendingIntent? = null,
    ): Boolean {
        if (spec == null) {
            dismiss()
            return false
        }
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return false
        val allowed =
            notificationsAllowedOverride?.invoke() ?: run {
                val postGranted =
                    appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                postGranted && manager.areNotificationsEnabled()
            }
        if (!allowed) {
            dismiss()
            runCatching { jumpIntent?.cancel() }
            return false
        }

        val nextRoute = buildAgentProgressJumpRoute(spec.jumpTarget)
        ensureChannel(spec.locale)
        if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
            dismiss()
            runCatching { jumpIntent?.cancel() }
            return false
        }
        val notification = buildNotification(spec, jumpIntent, stopIntent)
        manager.notify(NOTIFICATION_ID, notification)
        val prevRoute: AgentProgressJumpRoute?
        val supersededIntent: PendingIntent?
        synchronized(stateLock) {
            prevRoute = activeJumpRoute
            val prevIntent = activeJumpIntent
            supersededIntent =
                if (prevIntent != null && (prevRoute != nextRoute || prevIntent != jumpIntent)) {
                    prevIntent
                } else {
                    null
                }
            activeJumpRoute = nextRoute
            activeJumpIntent = jumpIntent
        }
        routeTracker.onPublished(nextRoute)
        supersededIntent?.let { stale ->
            runCatching { stale.cancel() }
        }
        if (prevRoute != null && prevRoute != nextRoute) {
            cancelPendingIntentForRoute(prevRoute)
        }
        return true
    }

    fun dismiss() {
        val routeToCancel: AgentProgressJumpRoute?
        val intentToCancel: PendingIntent?
        synchronized(stateLock) {
            routeToCancel = activeJumpRoute
            intentToCancel = activeJumpIntent
            activeJumpRoute = null
            activeJumpIntent = null
        }
        routeTracker.onDismissed()
        val manager = runCatching { appContext.getSystemService(NotificationManager::class.java) }.getOrNull()
        runCatching {
            manager
                ?.activeNotifications
                ?.firstOrNull { it.id == NOTIFICATION_ID && it.notification.channelId == CHANNEL_ID }
                ?.notification
                ?.contentIntent
                ?.cancel()
        }
        runCatching { manager?.cancel(NOTIFICATION_ID) }
        intentToCancel?.let { pi ->
            runCatching { pi.cancel() }
        }
        routeToCancel?.let(::cancelPendingIntentForRoute)
    }

    private fun cancelPendingIntentForRoute(route: AgentProgressJumpRoute) {
        runCatching {
            AgentProgressJumpIntent.lookupPendingIntent(appContext, route)?.cancel()
        }
    }

    internal fun buildNotification(
        spec: AgentProgressNotificationSpec,
        jumpIntent: PendingIntent?,
        stopIntent: PendingIntent?,
    ): Notification {
        val builder =
            Notification
                .Builder(appContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.hermes_foreground)
                .setContentTitle(spec.title)
                .setContentText(spec.text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setShowWhen(true)

        if (jumpIntent != null) {
            builder.setContentIntent(jumpIntent)
        }
        if (spec.canStop && spec.activeCount <= 1 && stopIntent != null) {
            builder.addAction(
                Notification.Action
                    .Builder(null, AgentProgressCopy.stopLabel(appContext, spec.locale), stopIntent)
                    .build(),
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && spec.useApi36ProgressStyle) {
            applyApi36ProgressStyle(builder, spec)
        } else if (spec.showProgress) {
            if (spec.progressPercent != null) {
                builder.setProgress(100, spec.progressPercent, false)
            } else if (spec.indeterminate) {
                builder.setProgress(0, 0, true)
            }
        }

        return builder.build()
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun applyApi36ProgressStyle(
        builder: Notification.Builder,
        spec: AgentProgressNotificationSpec,
    ) {
        if (spec.showProgress) {
            val style =
                if (spec.progressPercent != null) {
                    Notification
                        .ProgressStyle()
                        .setStyledByProgress(true)
                        .setProgressIndeterminate(false)
                        .setProgress(spec.progressPercent)
                        .apply {
                            spec.segments.forEach { segment ->
                                addProgressSegment(
                                    Notification.ProgressStyle.Segment(segment.length).setColor(segment.colorArgb),
                                )
                            }
                            spec.milestonePoints.forEach { pos ->
                                addProgressPoint(Notification.ProgressStyle.Point(pos))
                            }
                        }
                } else {
                    Notification
                        .ProgressStyle()
                        .setProgressIndeterminate(true)
                }
            builder.setStyle(style)
        }
        builder.setShortCriticalText(spec.shortCriticalText)
        if (spec.requestPromotedLiveUpdate) {
            if (Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                builder.setRequestPromotedOngoing(true)
            }
        }
    }

    companion object {
        internal const val CHANNEL_ID = "hermes_agent_live_progress"
        internal const val NOTIFICATION_ID = 41082
    }
}
