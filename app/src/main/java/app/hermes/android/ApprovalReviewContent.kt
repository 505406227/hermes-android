package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.delay

internal const val APPROVAL_UNSPECIFIED = "未提供"

internal data class ApprovalReviewContext(
    val botName: String? = null,
    val botProfile: String? = null,
    val sessionLabel: String? = null,
    val sessionId: String? = null,
    val contract: NativeChatContract? = null,
    val countdownText: String? = null,
    val accountKey: String? = null,
    val turnId: String? = null,
)

internal val LocalApprovalReviewContext = compositionLocalOf<ApprovalReviewContext?> { null }

internal data class ApprovalJobSelectionKey(
    val accountKey: String,
    val botProfile: String,
    val sessionId: String,
    val turnId: String,
    val approvalId: String,
    val jobsSignature: List<String>,
) {
    internal data class BaseIdentity(
        val accountKey: String,
        val botProfile: String,
        val sessionId: String,
        val turnId: String,
        val approvalId: String,
    )

    internal fun baseIdentity(): BaseIdentity = BaseIdentity(accountKey, botProfile, sessionId, turnId, approvalId)

    companion object {
        fun of(
            context: ApprovalReviewContext?,
            part: Part.Approval,
        ): ApprovalJobSelectionKey? {
            val account = context?.accountKey?.takeIf(String::isNotBlank) ?: return null
            val profile = context.botProfile?.takeIf(String::isNotBlank) ?: return null
            val session = context.sessionId?.takeIf(String::isNotBlank) ?: return null
            val turn = context.turnId?.takeIf(String::isNotBlank) ?: return null
            val approvalId = part.requestId.takeIf(String::isNotBlank) ?: return null
            if (part.jobs.isEmpty()) return null
            if (part.jobs.any { !it.hasVisibleTarget() }) return null
            val indices = part.jobs.mapTo(LinkedHashSet()) { it.index }
            if (indices.size != part.jobs.size) return null
            val signature = part.jobs.map { "${it.index}\u0000${it.name}\u0000${it.summary}" }
            return ApprovalJobSelectionKey(
                accountKey = account,
                botProfile = profile,
                sessionId = session,
                turnId = turn,
                approvalId = approvalId,
                jobsSignature = signature,
            )
        }
    }
}

internal class ApprovalJobSelectionStore {
    private val selections = mutableStateMapOf<ApprovalJobSelectionKey, Set<Int>>()
    private val originalSignatures = mutableMapOf<ApprovalJobSelectionKey.BaseIdentity, List<String>>()

    var unrecoverable: Boolean = false

    fun resolveSelection(
        key: ApprovalJobSelectionKey?,
        jobs: List<ApprovalJobInfo>,
    ): Set<Int> {
        if (key == null || jobs.isEmpty() || unrecoverable) return emptySet()
        val validIndices = jobs.mapTo(LinkedHashSet()) { it.index }
        selections[key]?.let { existing ->
            return existing.filterTo(LinkedHashSet()) { it in validIndices }
        }
        val priorSignature = originalSignatures[key.baseIdentity()]
        if (priorSignature != null && priorSignature != key.jobsSignature) {
            return emptySet()
        }
        return validIndices
    }

    fun seedSelection(
        key: ApprovalJobSelectionKey?,
        jobs: List<ApprovalJobInfo>,
    ) {
        if (key == null || jobs.isEmpty() || unrecoverable) return
        if (key in selections) return
        val base = key.baseIdentity()
        val priorSignature = originalSignatures[base]
        if (priorSignature != null && priorSignature != key.jobsSignature) {
            selections[key] = emptySet()
            return
        }
        originalSignatures[base] = key.jobsSignature
        selections[key] = jobs.mapTo(LinkedHashSet()) { it.index }
    }

    fun updateSelection(
        key: ApprovalJobSelectionKey?,
        jobs: List<ApprovalJobInfo>,
        next: Set<Int>,
    ): Set<Int> {
        if (key == null || jobs.isEmpty() || unrecoverable) return emptySet()
        val validIndices = jobs.mapTo(LinkedHashSet()) { it.index }
        val filtered = next.filterTo(LinkedHashSet()) { it in validIndices }
        selections[key] = filtered
        return filtered
    }

    fun clearSelectionForApproval(approvalId: String) {
        val toRemove = selections.keys.filter { it.approvalId == approvalId }
        toRemove.forEach { selections.remove(it) }
    }

    fun clearAll() {
        selections.clear()
        originalSignatures.clear()
        unrecoverable = false
    }
}

internal val LocalApprovalJobSelectionStore = compositionLocalOf<ApprovalJobSelectionStore?> { null }

internal enum class ApprovalExpansionScope {
    Session,
    Always,
}

internal data class ApprovalExpansionVisibility(
    val showMoreToggle: Boolean,
    val showSession: Boolean,
    val showAlways: Boolean,
)

internal fun resolveApprovalExpansionVisibility(
    enabled: Boolean,
    hasSession: Boolean,
    hasAlways: Boolean,
    progressive: Boolean,
    expanded: Boolean,
): ApprovalExpansionVisibility {
    if (!enabled || (!hasSession && !hasAlways)) {
        return ApprovalExpansionVisibility(
            showMoreToggle = false,
            showSession = false,
            showAlways = false,
        )
    }
    if (progressive && !expanded) {
        return ApprovalExpansionVisibility(
            showMoreToggle = true,
            showSession = false,
            showAlways = false,
        )
    }
    return ApprovalExpansionVisibility(
        showMoreToggle = false,
        showSession = hasSession,
        showAlways = hasAlways,
    )
}

internal data class ApprovalReviewFact(
    val label: String,
    val value: String,
    val monospace: Boolean = false,
    val detail: String? = null,
)

internal data class ApprovalWhyDisplay(
    val shortSummary: String,
    val rawDetail: String?,
)

private val APPROVAL_WHY_LAYER_PREFIXES =
    listOf(
        "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
            "A session approval covers only the chat it was given in." to "当前为人工审批，且暂无匹配授权",
        "之所以询问，是因为审批设为手动，且此聊天或配置文件没有已保存的审批涵盖此项。会话审批只适用于给出它的那个聊天。" to "当前为人工审批，且暂无匹配授权",
        "Asked because smart review could not clear this on its own and no saved approval for this chat or profile covers it. " +
            "A session approval covers only the chat it was given in." to "智能审批未能自动放行，且暂无匹配授权",
        "之所以询问，是因为智能审查无法自行放行，且此聊天或配置文件没有已保存的审批涵盖它。会话审批只适用于给出它的那个聊天。" to "智能审批未能自动放行，且暂无匹配授权",
        "Asked because smart review judged this risky, so only a one-time answer is offered." to "智能审批判定有风险，仅支持单次确认",
        "之所以询问，是因为智能审查判定其有风险，因此只提供一次性回答。" to "智能审批判定有风险，仅支持单次确认",
        "Asked because this kind of command is approved one run at a time, so saved approvals never cover it." to "此类操作每次均需单独确认",
        "之所以询问，是因为此类命令每次运行都需单独审批，已保存的审批永远不会涵盖它。" to "此类操作每次均需单独确认",
    )

private val APPROVAL_WHY_CHAINED_EN =
    Regex(
        """(?:^|\s+)This profile's saved rule `([^`]+)` cannot match it: """ +
            """saved command rules never apply to commands joined with shell operators\.$""",
    )
private val APPROVAL_WHY_CHAINED_ZH =
    Regex(
        """(?:^|\s+)此配置文件已保存的规则 `([^`]+)` 无法匹配：""" +
            """已保存的命令规则从不适用于用 shell 运算符连接的命令。$""",
    )
private val APPROVAL_WHY_NEAR_EN =
    Regex(
        """(?:^|\s+)This profile's saved rule `([^`]+)` """ +
            """does not match this exact command\.$""",
    )
private val APPROVAL_WHY_NEAR_ZH =
    Regex("""(?:^|\s+)此配置文件已保存的规则 `([^`]+)` 与此命令不完全匹配。$""")
private val APPROVAL_WHY_PARTIAL_EN_SCOPED =
    Regex(
        """^A saved approval already covers (.+?\((?:session approval, this chat only|""" +
            """Always approval, this profile)\)), but not (.+)\.$""",
        RegexOption.DOT_MATCHES_ALL,
    )
private val APPROVAL_WHY_PARTIAL_EN =
    Regex("""^A saved approval already covers (.+?), but not (.+)\.$""", RegexOption.DOT_MATCHES_ALL)
private val APPROVAL_WHY_PARTIAL_ZH_SCOPED =
    Regex(
        """^已保存的审批已涵盖 (.+?\s*[\(（](?:会话审批，仅限此聊天|始终允许审批，此配置文件)[\)）])，但不涵盖 (.+)。$""",
        RegexOption.DOT_MATCHES_ALL,
    )
private val APPROVAL_WHY_PARTIAL_ZH =
    Regex("""^已保存的审批已涵盖 (.+?)，但不涵盖 (.+)。$""", RegexOption.DOT_MATCHES_ALL)

internal fun formatApprovalWhyReason(rawWhy: String?): ApprovalWhyDisplay? {
    val clean =
        rawWhy
            ?.let(::sanitizeApprovalFreeText)
            ?.trimApprovalSpaces()
            ?.takeIf(String::isNotEmpty)
            ?: return null
    val matchSource = clean.replace(Regex("""[\r\n\t]+"""), " ")
    val matchedLayer =
        APPROVAL_WHY_LAYER_PREFIXES.firstOrNull { (prefix, _) ->
            matchSource == prefix || matchSource.startsWith("$prefix ")
        } ?: return ApprovalWhyDisplay(shortSummary = clean, rawDetail = null)
    val parts = mutableListOf(matchedLayer.second)
    var middle = matchSource.removePrefix(matchedLayer.first).trimApprovalSpaces()
    var trailingClause: String? = null
    if (middle.isNotEmpty()) {
        val trailingMatchers =
            listOf(
                APPROVAL_WHY_CHAINED_EN to { rule: String -> "已保存规则 `$rule` 不适用于串联命令" },
                APPROVAL_WHY_CHAINED_ZH to { rule: String -> "已保存规则 `$rule` 不适用于串联命令" },
                APPROVAL_WHY_NEAR_EN to { rule: String -> "已保存规则 `$rule` 未完全匹配" },
                APPROVAL_WHY_NEAR_ZH to { rule: String -> "已保存规则 `$rule` 未完全匹配" },
            )
        for ((regex, render) in trailingMatchers) {
            val hit = regex.find(middle)
            if (hit != null) {
                trailingClause = render(hit.groupValues[1])
                middle = middle.substring(0, hit.range.first).trimApprovalSpaces()
                break
            }
        }
    }
    if (middle.isNotEmpty()) {
        val partialHit =
            APPROVAL_WHY_PARTIAL_EN_SCOPED.find(middle)
                ?: APPROVAL_WHY_PARTIAL_EN.find(middle)
                ?: APPROVAL_WHY_PARTIAL_ZH_SCOPED.find(middle)
                ?: APPROVAL_WHY_PARTIAL_ZH.find(middle)
        if (partialHit != null) {
            parts.add("尚未涵盖：${partialHit.groupValues[2].trimApprovalSpaces()}")
        } else {
            parts.add(middle)
        }
    }
    if (trailingClause != null) {
        parts.add(trailingClause)
    }
    val shortSummary = parts.joinToString("；")
    return ApprovalWhyDisplay(
        shortSummary = shortSummary,
        rawDetail = clean.takeIf { it != shortSummary },
    )
}

internal data class ApprovalDescriptionDisplay(
    val summary: String,
    val rawDetail: String?,
)

private val APPROVAL_COMPUTER_USE_ACTION_QUESTIONS_ZH =
    mapOf(
        "click" to "允许点击屏幕目标吗？",
        "double_click" to "允许双击屏幕目标吗？",
        "right_click" to "允许右键点击屏幕目标吗？",
        "middle_click" to "允许中键点击屏幕目标吗？",
        "move" to "允许移动指针位置吗？",
        "drag" to "允许在屏幕上拖拽吗？",
        "scroll" to "允许滚动当前页面吗？",
        "type" to "允许在当前焦点输入文字吗？",
        "key" to "允许按下系统或键盘按键吗？",
        "set_value" to "允许修改界面控件的值吗？",
        "focus_app" to "允许选定要操作的窗口吗？",
        "bring_to_front" to "允许把应用切到前台吗？",
        "run_steps" to "允许按步骤连续操作屏幕吗？",
        "program" to "允许执行界面操作脚本吗？",
        "host_call" to "允许执行宿主操作吗？",
        "capture" to "允许截取当前画面吗？",
        "wait" to "允许暂停等待片刻吗？",
        "list_apps" to "允许查看已安装应用列表吗？",
        "list_windows" to "允许查看当前窗口列表吗？",
    )

private val APPROVAL_COMPUTER_USE_ACTION_QUESTIONS_EN =
    mapOf(
        "click" to "Allow clicking on screen?",
        "double_click" to "Allow double-clicking on screen?",
        "right_click" to "Allow right-clicking on screen?",
        "middle_click" to "Allow middle-clicking on screen?",
        "move" to "Allow moving the pointer?",
        "drag" to "Allow dragging on screen?",
        "scroll" to "Allow scrolling this page?",
        "type" to "Allow typing into the focused field?",
        "key" to "Allow pressing a key?",
        "set_value" to "Allow changing a control value?",
        "focus_app" to "Allow selecting the target window?",
        "bring_to_front" to "Allow bringing the app to the front?",
        "run_steps" to "Allow running a sequence of screen actions?",
        "program" to "Allow running a UI action script?",
        "host_call" to "Allow running a host action?",
        "capture" to "Allow capturing the current screen?",
        "wait" to "Allow pausing briefly?",
        "list_apps" to "Allow viewing the installed apps list?",
        "list_windows" to "Allow viewing the open windows list?",
    )

private val APPROVAL_DESCRIPTION_WHITESPACE = Regex("""[\r\n\t]+""")
private val APPROVAL_DESCRIPTION_COMPUTER_USE = Regex("""^Allow computer_use to perform `([a-z0-9_]+)`\?$""")
private const val APPROVAL_MCP_PREFIX = "Server '"
private const val APPROVAL_MCP_UNTRUSTED_SEP = "' is configured 'trust: untrusted'. Approve to run '"
private const val APPROVAL_MCP_UNTRUSTED_ONCE_SUFFIX = "' once, or deny to block it."
private const val APPROVAL_MCP_UNTRUSTED_ALL_SUFFIX = "' once, for this session, or always, or deny to block it."
private const val APPROVAL_MCP_SPEND_LIMIT_SEP = "' declares a spend limit per chat. Approve to run '"
private const val APPROVAL_MCP_SPEND_LIMIT_SUFFIX =
    "' once (every further paid call in this chat asks again), or deny to block it."

private fun matchApprovalMcpTemplate(
    matchSource: String,
    sep: String,
    suffix: String,
): Pair<String, String>? {
    if (!matchSource.startsWith(APPROVAL_MCP_PREFIX) || !matchSource.endsWith(suffix)) return null
    val bodyEnd = matchSource.length - suffix.length
    if (bodyEnd <= APPROVAL_MCP_PREFIX.length) return null
    val body = matchSource.substring(APPROVAL_MCP_PREFIX.length, bodyEnd)
    val sepIdx = body.indexOf(sep)
    if (sepIdx <= 0 || body.indexOf(sep, sepIdx + 1) >= 0) return null
    val otherSep =
        if (sep == APPROVAL_MCP_UNTRUSTED_SEP) {
            APPROVAL_MCP_SPEND_LIMIT_SEP
        } else {
            APPROVAL_MCP_UNTRUSTED_SEP
        }
    if (body.contains(otherSep)) return null
    val rawServer = body.substring(0, sepIdx)
    val rawTool = body.substring(sepIdx + sep.length)
    if (rawServer.isEmpty() || rawTool.isEmpty()) return null
    return rawServer to rawTool
}

internal fun formatApprovalDescription(
    rawDescription: String?,
    locale: HermesLocale = HermesLocale.ZH_CN,
): ApprovalDescriptionDisplay {
    val clean =
        sanitizeApprovalFreeText(rawDescription.orEmpty())
            .trimApprovalSpaces()
    if (clean.isEmpty() || clean == APPROVAL_OVERSIZED_PLACEHOLDER) {
        return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
    }
    val matchSource = clean.replace(APPROVAL_DESCRIPTION_WHITESPACE, " ")
    APPROVAL_DESCRIPTION_COMPUTER_USE.matchEntire(matchSource)?.let { hit ->
        val action = hit.groupValues[1]
        val localized =
            when (locale) {
                HermesLocale.EN ->
                    APPROVAL_COMPUTER_USE_ACTION_QUESTIONS_EN[action]
                        ?: "Allow screen control to perform `$action`?"
                HermesLocale.ZH_CN ->
                    APPROVAL_COMPUTER_USE_ACTION_QUESTIONS_ZH[action]
                        ?: "允许屏幕操控执行 `$action` 吗？"
                else -> return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
            }
        return ApprovalDescriptionDisplay(summary = localized, rawDetail = clean.takeIf { it != localized })
    }
    matchApprovalMcpTemplate(
        matchSource,
        APPROVAL_MCP_UNTRUSTED_SEP,
        APPROVAL_MCP_UNTRUSTED_ONCE_SUFFIX,
    )?.let { (rawServer, rawTool) ->
        val server = rawServer.trimApprovalSpaces()
        val tool = rawTool.trimApprovalSpaces()
        if (server.isEmpty() || tool.isEmpty()) {
            return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
        }
        val localized =
            when (locale) {
                HermesLocale.EN -> "Untrusted MCP server '$server'. Allow it to run '$tool' once?"
                HermesLocale.ZH_CN -> "未信任 MCP 服务「$server」。允许它运行「$tool」一次吗？"
                else -> return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
            }
        return ApprovalDescriptionDisplay(summary = localized, rawDetail = clean.takeIf { it != localized })
    }
    matchApprovalMcpTemplate(
        matchSource,
        APPROVAL_MCP_UNTRUSTED_SEP,
        APPROVAL_MCP_UNTRUSTED_ALL_SUFFIX,
    )?.let { (rawServer, rawTool) ->
        val server = rawServer.trimApprovalSpaces()
        val tool = rawTool.trimApprovalSpaces()
        if (server.isEmpty() || tool.isEmpty()) {
            return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
        }
        val localized =
            when (locale) {
                HermesLocale.EN ->
                    "Untrusted MCP server '$server'. Allow it to run '$tool'? (Once, this session, or always)"
                HermesLocale.ZH_CN ->
                    "未信任 MCP 服务「$server」。允许它运行「$tool」吗？（可选一次、本会话或始终允许）"
                else -> return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
            }
        return ApprovalDescriptionDisplay(summary = localized, rawDetail = clean.takeIf { it != localized })
    }
    matchApprovalMcpTemplate(
        matchSource,
        APPROVAL_MCP_SPEND_LIMIT_SEP,
        APPROVAL_MCP_SPEND_LIMIT_SUFFIX,
    )?.let { (rawServer, rawTool) ->
        val server = rawServer.trimApprovalSpaces()
        val tool = rawTool.trimApprovalSpaces()
        if (server.isEmpty() || tool.isEmpty()) {
            return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
        }
        val localized =
            when (locale) {
                HermesLocale.EN ->
                    "MCP server '$server' sets a per-chat spend limit. Allow running '$tool' this time? Later paid calls still ask."
                HermesLocale.ZH_CN ->
                    "MCP 服务「$server」设有会话消费上限。允许本次运行「$tool」吗？后续付费调用仍需确认。"
                else -> return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
            }
        return ApprovalDescriptionDisplay(summary = localized, rawDetail = clean.takeIf { it != localized })
    }
    return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
}

internal data class ApprovalReviewModel(
    val title: String,
    val contextFacts: List<ApprovalReviewFact>,
    val scopeFacts: List<ApprovalReviewFact>,
    val commandText: String,
    val summaryText: String,
    val missingAction: Boolean,
    val summaryRawDetail: String? = null,
)

internal fun extractApprovalRiskDetail(rawRisk: String?): String? {
    val safe =
        rawRisk
            ?.let(::redactApprovalCredentialsAndAddresses)
            ?.trimApprovalSpaces()
            ?.takeIf(String::isNotEmpty)
            ?: return null
    val sepIdx = safe.indexOfAny(charArrayOf(':', '：'))
    if (sepIdx >= 0 && sepIdx < safe.lastIndex) {
        return safe.substring(sepIdx + 1).trimApprovalSpaces().takeIf(String::isNotEmpty)
    }
    val lower = safe.lowercase()
    if (lower in setOf("high", "critical", "medium", "moderate", "low", "warn", "warning", "高", "高风险", "中", "中风险", "低", "低风险")) {
        return null
    }
    return safe
}

internal fun formatApprovalRunsOn(raw: String?): String? {
    val clean = raw?.let(::sanitizeApprovalFreeText)?.trimApprovalSpaces().orEmpty()
    if (clean.isEmpty()) return null
    return if (clean.equals("device", ignoreCase = true)) "你的设备" else clean
}

internal fun buildApprovalReviewModel(
    part: Part.Approval,
    resolvedDevice: ToolDevice?,
    context: ApprovalReviewContext? = null,
    locale: HermesLocale = HermesLocale.ZH_CN,
): ApprovalReviewModel {
    val normalizedKind = part.kind?.trim()?.lowercase()
    val title =
        when {
            part.edit != null || part.editUnavailable -> "文件修改审批"
            normalizedKind == "access" -> "目录访问审批"
            normalizedKind == "network" -> "网络访问审批"
            normalizedKind == "command" -> "命令执行审批"
            normalizedKind == "schedule" -> "定时任务审批"
            normalizedKind == "schedule_edit" -> "定时任务修改审批"
            else -> "操作审批"
        }

    val contextFacts =
        if (context == null) {
            emptyList()
        } else {
            val bot =
                context.botName?.trim()?.takeIf(String::isNotEmpty)
                    ?: context.botProfile?.trim()?.takeIf(String::isNotEmpty)
                    ?: APPROVAL_UNSPECIFIED
            val sessionDisplay = context.sessionLabel?.trim()?.takeIf(String::isNotEmpty)
            val sessionId = context.sessionId?.trim()?.takeIf(String::isNotEmpty)
            val session = sessionDisplay ?: sessionId ?: APPROVAL_UNSPECIFIED
            listOf(
                ApprovalReviewFact("Bot", redactApprovalCredentialsAndAddresses(bot)),
                ApprovalReviewFact(
                    label = "会话",
                    value = redactApprovalCredentialsAndAddresses(session),
                    monospace = sessionDisplay == null && sessionId != null,
                ),
            )
        }

    val pathOversized = part.path?.trimApprovalSpaces() == APPROVAL_OVERSIZED_PLACEHOLDER
    val hostOversized = part.host?.trimApprovalSpaces() == APPROVAL_OVERSIZED_PLACEHOLDER
    val safePath =
        part.path
            ?.let(::redactApprovalCredentialsAndAddresses)
            ?.trimApprovalSpaces()
            ?.takeIf { it.isNotEmpty() && it != APPROVAL_OVERSIZED_PLACEHOLDER }
    val safeHost =
        part.host
            ?.let(::sanitizeApprovalHost)
            ?.trimApprovalSpaces()
            ?.takeIf { it.isNotEmpty() && it != APPROVAL_OVERSIZED_PLACEHOLDER }
    val commandText =
        if (part.edit == null && !part.editUnavailable) {
            redactApprovalCredentialsAndAddresses(part.command)
                .trimApprovalSpaces()
                .takeIf { it.isNotEmpty() && it != APPROVAL_OVERSIZED_PLACEHOLDER }
                .orEmpty()
        } else {
            ""
        }
    val scopeFacts =
        buildList {
            when {
                part.edit != null -> {
                    val files =
                        part.edit.paths
                            .ifEmpty {
                                part.edit.path
                                    .split(',')
                                    .map(String::trim)
                                    .filter(String::isNotEmpty)
                            }.distinct()
                    add(
                        ApprovalReviewFact(
                            label = "目标文件",
                            value = files.joinToString("、").ifBlank { APPROVAL_UNSPECIFIED },
                            monospace = files.isNotEmpty(),
                        ),
                    )
                }
                part.editUnavailable -> {
                    add(ApprovalReviewFact("目标文件", "未提供（预览不完整）"))
                }
                else -> {
                    if (safePath != null) {
                        add(ApprovalReviewFact("路径", safePath, monospace = true))
                    } else if (pathOversized) {
                        add(ApprovalReviewFact("路径", APPROVAL_OVERSIZED_PLACEHOLDER))
                    } else if (normalizedKind == "access") {
                        add(ApprovalReviewFact("路径", APPROVAL_UNSPECIFIED))
                    }
                    if (safeHost != null) {
                        add(ApprovalReviewFact("目标主机", safeHost, monospace = true))
                    } else if (hostOversized) {
                        add(ApprovalReviewFact("目标主机", APPROVAL_OVERSIZED_PLACEHOLDER))
                    } else if (normalizedKind == "network") {
                        add(ApprovalReviewFact("目标主机", APPROVAL_UNSPECIFIED))
                    }
                    if (safePath == null &&
                        !pathOversized &&
                        safeHost == null &&
                        !hostOversized &&
                        resolvedDevice == null &&
                        commandText.isBlank() &&
                        normalizedKind != "access" &&
                        normalizedKind != "network"
                    ) {
                        add(ApprovalReviewFact("目标", APPROVAL_UNSPECIFIED))
                    }
                }
            }
            formatApprovalRunsOn(part.runsOn)?.let { label ->
                add(ApprovalReviewFact("运行位置", label))
            }
            part.boundary?.let { b ->
                val hostLabel =
                    when (b.host) {
                        "tool_host" -> "工具宿主"
                        "device" -> "用户设备"
                        else -> sanitizeApprovalFreeText(b.host)
                    }
                val availLabel =
                    when (b.availability) {
                        "verified" -> "已核实"
                        "configured" -> "已配置"
                        "unavailable" -> "不可用"
                        else -> "未知"
                    }
                val mountSrc =
                    when (b.mounts.source) {
                        "verified" -> "已核实"
                        "configured" -> "已配置"
                        else -> "未知"
                    }
                val mountLabel =
                    buildString {
                        append(
                            when (b.mounts.scope) {
                                "host" -> "可见宿主目录"
                                "device" -> "可见设备目录"
                                "listed" -> {
                                    val safePaths =
                                        b.mounts.paths.mapNotNull {
                                            sanitizeApprovalFreeText(it).trimApprovalSpaces().takeIf(String::isNotEmpty)?.take(80)
                                        }
                                    if (safePaths.isNotEmpty()) {
                                        val head = safePaths.take(4).joinToString("、")
                                        val more = b.mounts.pathsTruncated
                                        val tail =
                                            if (safePaths.size > 4 || more) {
                                                " 等 ${safePaths.size}${if (more) "+" else ""} 项"
                                            } else {
                                                ""
                                            }
                                        "仅列出路径：$head$tail"
                                    } else if (b.mounts.pathsTruncated) {
                                        "仅列出路径（含更多未显示项）"
                                    } else {
                                        "仅列出路径（0）"
                                    }
                                }
                                else -> "挂载未知"
                            },
                        )
                        if (b.mounts.hostAccess == true) append("（含宿主访问权限）")
                        append("[$mountSrc]")
                    }
                val netSrc =
                    when (b.network.source) {
                        "verified" -> "已核实"
                        "configured" -> "已配置"
                        else -> "未知"
                    }
                val netLabel =
                    when (b.network.policy) {
                        "unrestricted" -> "网络不受限"
                        "on" -> "允许联网"
                        "off" -> "离线"
                        else -> "网络未知"
                    } + "[$netSrc]"
                add(ApprovalReviewFact("执行边界", "$hostLabel · $availLabel · $mountLabel · $netLabel"))
            }
            formatApprovalWhyReason(part.why)?.let { whyDisplay ->
                add(ApprovalReviewFact("触发原因", whyDisplay.shortSummary, detail = whyDisplay.rawDetail))
            }
            part.effect?.let { ef ->
                val act =
                    when (ef.action) {
                        "send" -> "发送"
                        "draft" -> "起草"
                        "delete" -> "删除"
                        else -> sanitizeApprovalFreeText(ef.action)
                    }
                val detail =
                    buildList {
                        add(act)
                        val safeRecips =
                            ef.recipients.mapNotNull {
                                sanitizeApprovalHost(it).trimApprovalSpaces().takeIf(String::isNotEmpty)
                            }
                        if (safeRecips.isNotEmpty()) {
                            val head = safeRecips.take(4).joinToString("、") { it.take(80) }
                            val more = ef.recipientsTruncated
                            val tail =
                                if (safeRecips.size > 4 || more) {
                                    " 等 ${safeRecips.size}${if (more) "+" else ""} 项"
                                } else {
                                    ""
                                }
                            add("对象：$head$tail")
                        } else if (ef.recipientsTruncated) {
                            add("对象：未知（含更多未显示项）")
                        } else {
                            add("对象：未知")
                        }
                        val safeAccount =
                            ef.account
                                ?.let(::sanitizeApprovalHost)
                                ?.trimApprovalSpaces()
                                ?.takeIf(String::isNotEmpty)
                                ?.take(80)
                                ?: "未知"
                        add("账号：$safeAccount")
                        add(
                            when (ef.reversible) {
                                true -> "可撤销"
                                false -> "不可撤销"
                                null -> "是否可撤销：未知"
                            },
                        )
                        val safeUnreadable =
                            ef.unreadable.mapNotNull {
                                sanitizeApprovalFreeText(it).trimApprovalSpaces().takeIf(String::isNotEmpty)
                            }
                        if (safeUnreadable.isNotEmpty()) {
                            val head = safeUnreadable.take(4).joinToString("、") { it.take(80) }
                            val more = ef.unreadableTruncated
                            val tail =
                                if (safeUnreadable.size > 4 || more) {
                                    " 等 ${safeUnreadable.size}${if (more) "+" else ""} 项"
                                } else {
                                    ""
                                }
                            add("未读取：$head$tail")
                        } else if (ef.unreadableTruncated) {
                            add("未读取：含更多未显示项")
                        }
                    }.joinToString(" · ")
                add(ApprovalReviewFact("操作影响", detail))
            }
            when {
                part.jobsUnavailable -> {
                    add(ApprovalReviewFact("关联任务", "不可用（请打开原会话核对）"))
                }
                part.jobs.isNotEmpty() -> {
                    val preview =
                        part.jobs
                            .take(3)
                            .joinToString("、") { job ->
                                val label =
                                    listOf(
                                        sanitizeApprovalFreeText(job.name).trimApprovalSpaces().take(40),
                                        sanitizeApprovalFreeText(job.summary).trimApprovalSpaces().take(60),
                                    ).filter { !it.isApprovalVisuallyBlank() }
                                        .joinToString("：")
                                        .ifBlank { "任务" }
                                "#${job.index} $label"
                            }
                    val more = if (part.jobs.size > 3) " 等共 ${part.jobs.size} 项（需核对全部任务）" else ""
                    add(ApprovalReviewFact("关联任务", "$preview$more"))
                }
            }
            part.ruleProposal?.let { prop ->
                add(ApprovalReviewFact("规则建议", "可在桌面端保存 ${prop.patternKeys.size} 条当前 Bot 匹配规则"))
            }
        }

    val descDisplay =
        if (part.edit == null && !part.editUnavailable) {
            formatApprovalDescription(part.description, locale)
        } else {
            null
        }
    val rawSummary =
        when {
            part.edit != null -> part.safeSummary()
            part.editUnavailable -> ""
            else -> descDisplay?.summary.orEmpty()
        }
    val trimmedSummary = rawSummary.trimApprovalSpaces()
    val summaryRawDetail =
        descDisplay
            ?.rawDetail
            ?.takeIf { trimmedSummary.isNotEmpty() && trimmedSummary != commandText }
    val riskDetail = extractApprovalRiskDetail(part.risk)
    val summaryText =
        buildList {
            if (trimmedSummary.isNotEmpty() && trimmedSummary != commandText) {
                add(trimmedSummary)
            }
            if (riskDetail != null &&
                riskDetail != commandText &&
                none { it.contains(riskDetail, ignoreCase = true) }
            ) {
                add(riskDetail)
            }
        }.joinToString(" · ")

    val missingAction =
        part.edit == null &&
            !part.editUnavailable &&
            !approvalHasConcreteAction(commandText, null, normalizedKind, safePath, safeHost)

    return ApprovalReviewModel(
        title = title,
        contextFacts = contextFacts,
        scopeFacts = scopeFacts,
        commandText = commandText,
        summaryText = summaryText,
        missingAction = missingAction,
        summaryRawDetail = summaryRawDetail,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApprovalReviewHeader(
    p: Palette,
    title: String,
    countdownText: String?,
    target: ToolDevice?,
    sandboxBadges: List<Pair<String, HermesBadgeTone>>,
    headerTrailing: (@Composable () -> Unit)? = null,
    embedded: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HermesIconGlyph(
                        icon = HermesIcon.Shield,
                        contentDescription = null,
                        size = 16.dp,
                        tint = semantic.warning,
                    )
                    Text(
                        text = title,
                        color = scheme.onSurface,
                        style = typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                if (!countdownText.isNullOrBlank()) {
                    Box(
                        modifier =
                            Modifier
                                .clip(CircleShape)
                                .background(
                                    if (embedded) scheme.surfaceContainerLow else scheme.surfaceContainerHigh,
                                    CircleShape,
                                ).padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = countdownText,
                            color = scheme.onSurfaceVariant,
                            style = typography.labelSmall.tabular(),
                        )
                    }
                }
            }
            headerTrailing?.invoke()
        }
        if (target != null || sandboxBadges.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                DeviceBadge(p, target)
                sandboxBadges.forEach { (label, tone) ->
                    HermesTonalBadge(text = label, tone = tone, tabular = false)
                }
            }
        }
    }
}

@Composable
internal fun ApprovalSummarySection(
    summaryText: String,
    rawDetail: String?,
    resetKey: Any? = null,
) {
    if (summaryText.isBlank()) return
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    var showDetail by remember(resetKey, rawDetail) { mutableStateOf(false) }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = summaryText,
            color = scheme.onSurfaceVariant,
            fontSize = 12.sp,
            lineHeight = 18.sp,
        )
        if (rawDetail != null) {
            TextButton(
                onClick = { showDetail = !showDetail },
                modifier =
                    Modifier
                        .heightIn(min = HandTarget)
                        .testTag("approval-summary-detail-toggle"),
            ) {
                Text(
                    text = if (showDetail) "收起原样" else "查看原样",
                    style = typography.labelSmall,
                )
            }
            if (showDetail) {
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(scheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
                            .padding(8.dp)
                            .testTag("approval-summary-detail-raw"),
                ) {
                    Text(
                        text = rawDetail,
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ApprovalFactList(
    facts: List<ApprovalReviewFact>,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    if (facts.isEmpty()) return
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val stackVertically = LocalDensity.current.fontScale >= 1.25f || compact

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        facts.forEach { fact ->
            val valueStyle = if (fact.monospace) HermesCodeTextStyle else typography.bodySmall
            val valueColor =
                if (fact.value == APPROVAL_UNSPECIFIED || fact.value.startsWith("未提供")) {
                    scheme.onSurfaceVariant
                } else {
                    scheme.onSurface
                }
            val rawDetail = fact.detail
            var showDetail by remember(rawDetail) { mutableStateOf(false) }
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (stackVertically || fact.monospace) {
                    Column(
                        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        Text(
                            text = fact.label,
                            color = scheme.onSurfaceVariant,
                            style = typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = fact.value,
                            color = valueColor,
                            style = valueStyle,
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Text(
                            text = "${fact.label}：",
                            color = scheme.onSurfaceVariant,
                            style = typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = fact.value,
                            color = valueColor,
                            style = valueStyle,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (rawDetail != null) {
                    TextButton(
                        onClick = { showDetail = !showDetail },
                        modifier =
                            Modifier
                                .heightIn(min = HandTarget)
                                .testTag("approval-fact-detail-toggle-${fact.label}"),
                    ) {
                        Text(
                            text = if (showDetail) "收起原样" else "查看原样",
                            style = typography.labelSmall,
                        )
                    }
                    if (showDetail) {
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(scheme.surfaceContainerHigh, RoundedCornerShape(8.dp))
                                    .padding(8.dp)
                                    .testTag("approval-fact-detail-raw-${fact.label}"),
                        ) {
                            Text(
                                text = rawDetail,
                                color = scheme.onSurfaceVariant,
                                style = typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ApprovalCommandPreview(
    label: String,
    command: String,
    compact: Boolean,
    testTag: String,
    embedded: Boolean = false,
    scrollInternally: Boolean = true,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val longCommand = scrollInternally && (command.length > 140 || command.count { it == '\n' } >= 4)
    var expanded by remember(command) { mutableStateOf(false) }
    val cmdShape = RoundedCornerShape(12.dp)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            color = scheme.onSurfaceVariant,
            style = typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(
                        if (!scrollInternally || expanded) {
                            Modifier
                        } else {
                            Modifier
                                .heightIn(max = if (compact) 116.dp else 156.dp)
                                .verticalScroll(rememberScrollState())
                        },
                    ).clip(cmdShape)
                    .background(
                        if (embedded) scheme.surfaceContainerLow else scheme.surfaceContainerHigh,
                        cmdShape,
                    ).padding(if (compact) 8.dp else 10.dp)
                    .testTag(testTag),
        ) {
            Text(
                text = command,
                color = scheme.onSurface,
                style = HermesCodeTextStyle,
            )
        }
        if (longCommand) {
            HermesButton(
                text = if (expanded) "收起" else "展开完整内容",
                style = HermesButtonStyle.Text,
                onClick = { expanded = !expanded },
                modifier = Modifier.align(Alignment.Start),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ApprovalDecisionButtons(
    hasDeny: Boolean,
    hasOnce: Boolean,
    enabled: Boolean,
    denyEnabled: Boolean,
    onceLabel: String = "允许一次",
    onceEnabled: Boolean = true,
    onDeny: () -> Unit,
    onOnce: () -> Unit,
) {
    val semantic = LocalHermesSemanticColors.current
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale

    if (hasDeny || hasOnce) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stackButtons = fontScale >= 1.8f || (fontScale >= 1.45f && maxWidth < 260.dp)
            if (stackButtons) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (hasDeny) {
                        HermesButton(
                            text = "拒绝",
                            style = HermesButtonStyle.Tonal,
                            enabled = enabled && denyEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDeny()
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                    if (hasOnce) {
                        HermesButton(
                            text = onceLabel,
                            style = HermesButtonStyle.Primary,
                            enabled = enabled && onceEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onOnce()
                            },
                            modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasDeny) {
                        HermesButton(
                            text = "拒绝",
                            style = HermesButtonStyle.Tonal,
                            enabled = enabled && denyEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onDeny()
                            },
                            modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                    if (hasOnce) {
                        HermesButton(
                            text = onceLabel,
                            style = HermesButtonStyle.Primary,
                            enabled = enabled && onceEnabled,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onOnce()
                            },
                            modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApprovalSecondaryActionsRow(
    showReasonToggle: Boolean,
    expansionVisibility: ApprovalExpansionVisibility,
    onShowReason: () -> Unit,
    onShowLongerOptions: () -> Unit,
    onExpandScope: (ApprovalExpansionScope) -> Unit,
) {
    if (!showReasonToggle &&
        !expansionVisibility.showMoreToggle &&
        !expansionVisibility.showSession &&
        !expansionVisibility.showAlways
    ) {
        return
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (showReasonToggle) {
            HermesButton(
                text = "附带拒绝原因",
                style = HermesButtonStyle.Text,
                onClick = onShowReason,
            )
        }
        if (expansionVisibility.showMoreToggle) {
            HermesButton(
                text = "更多授权选项",
                style = HermesButtonStyle.Text,
                modifier = Modifier.testTag("approval-more-options"),
                onClick = onShowLongerOptions,
            )
        }
        if (expansionVisibility.showSession) {
            HermesButton(
                text = "本会话允许",
                style = HermesButtonStyle.Text,
                onClick = { onExpandScope(ApprovalExpansionScope.Session) },
            )
        }
        if (expansionVisibility.showAlways) {
            HermesButton(
                text = "始终允许",
                style = HermesButtonStyle.Text,
                destructive = true,
                onClick = { onExpandScope(ApprovalExpansionScope.Always) },
            )
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ApprovalExpansionConfirmPanel(
    scope: ApprovalExpansionScope,
    part: Part.Approval,
    model: ApprovalReviewModel,
    compact: Boolean,
    enabled: Boolean,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    maxPanelHeight: Dp = Dp.Unspecified,
) {
    SelfAppControlGuard.ProtectScreen()
    BackHandler(enabled = true, onBack = onCancel)
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale
    val isPermanent = scope == ApprovalExpansionScope.Always
    val panelShape = RoundedCornerShape(16.dp)
    val containerColor = if (isPermanent) semantic.dangerContainer else semantic.warningContainer
    val onContainerColor = if (isPermanent) semantic.onDangerContainer else semantic.onWarningContainer
    val accentBorder = if (isPermanent) semantic.danger else semantic.warning

    val scopeFact =
        remember(isPermanent) {
            ApprovalReviewFact(
                label = "授权范围",
                value = if (isPermanent) "当前 Bot 的后续同类操作" else "当前会话同类操作",
            )
        }
    val secondaryFacts =
        remember(part, model) {
            buildList {
                addAll(model.contextFacts)
                part.toolName?.takeIf(String::isNotBlank)?.let {
                    add(ApprovalReviewFact("工具", redactApprovalCredentials(it), monospace = true))
                }
                part.access?.takeIf(String::isNotBlank)?.let { access ->
                    val label =
                        when (access.lowercase()) {
                            "read" -> "只读"
                            "read_write" -> "读写"
                            else -> access
                        }
                    add(ApprovalReviewFact("权限", label))
                }
                part.risk?.takeIf(String::isNotBlank)?.let {
                    add(ApprovalReviewFact("风险", redactApprovalCredentials(it)))
                }
                addAll(model.scopeFacts)
            }
        }
    val headingText = if (isPermanent) "高风险：确认始终允许同类操作" else "确认本会话允许同类操作"
    val impactText =
        if (isPermanent) {
            "当前 Bot 以后执行同类操作可能不再询问，也可能涉及其他应用；" +
                "规则未能保存时，本次运行期间仍可能生效。" +
                "切回人工审批会保留规则。撤销需在该 Bot 的 Hermes 配置里移除。"
        } else {
            "允许后，Hermes 在本会话中执行同类操作时将不再询问。设备操作按动作和前台或后台执行方式区分，可能涉及本会话中的其他设备。"
        }
    val spacing = if (compact) 8.dp else 10.dp

    @Composable
    fun DetailsCard(
        scrollInternally: Boolean,
        modifier: Modifier = Modifier,
    ) {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(12.dp))
                    .then(
                        if (scrollInternally) {
                            Modifier
                                .heightIn(max = if (compact) 140.dp else 196.dp)
                                .verticalScroll(rememberScrollState())
                        } else {
                            Modifier
                        },
                    ).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "本次扩大授权将影响以下内容",
                color = scheme.onSurfaceVariant,
                style = typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            ApprovalFactList(facts = listOf(scopeFact), compact = compact)
            if (model.commandText.isNotBlank()) {
                ApprovalCommandPreview(
                    label = "完整操作（请核对末尾）",
                    command = model.commandText,
                    compact = compact,
                    testTag = "approval-confirm-command",
                    scrollInternally = false,
                )
            }
            if (secondaryFacts.isNotEmpty()) {
                ApprovalFactList(facts = secondaryFacts, compact = compact)
            }
        }
    }

    @Composable
    fun ActionButtons(stackButtons: Boolean) {
        val confirmLabel = if (isPermanent) "确认始终允许" else "本会话允许"
        val confirmStyle = if (isPermanent) HermesButtonStyle.Danger else HermesButtonStyle.Primary
        val triggerConfirm = {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            onConfirm()
        }
        if (stackButtons) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = true,
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                    maxLines = Int.MAX_VALUE,
                )
                HermesButton(
                    text = confirmLabel,
                    style = confirmStyle,
                    enabled = enabled,
                    onClick = triggerConfirm,
                    modifier = Modifier.fillMaxWidth().heightIn(min = HandTarget),
                    maxLines = Int.MAX_VALUE,
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = true,
                    onClick = onCancel,
                    modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                    maxLines = Int.MAX_VALUE,
                )
                HermesButton(
                    text = confirmLabel,
                    style = confirmStyle,
                    enabled = enabled,
                    onClick = triggerConfirm,
                    modifier = Modifier.weight(1f).heightIn(min = HandTarget),
                    maxLines = Int.MAX_VALUE,
                )
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val horizontalPad = if (compact) 24.dp else 32.dp
        val innerWidth = (maxWidth - horizontalPad).coerceAtLeast(0.dp)
        val effectiveScale = fontScale.coerceAtLeast(1f)
        val stackButtons = fontScale >= 1.75f || (fontScale >= 1.3f && innerWidth < 292.dp)
        val boundedMaxHeight: Dp? =
            when {
                maxPanelHeight != Dp.Unspecified && maxHeight != Dp.Infinity -> minOf(maxPanelHeight, maxHeight)
                maxPanelHeight != Dp.Unspecified -> maxPanelHeight
                maxHeight != Dp.Infinity -> maxHeight
                else -> null
            }
        // Only pin the button bar when enough font-scaled height remains for heading, scope and command text.
        val minPinnedHeight =
            if (stackButtons) {
                112.dp + 128.dp * effectiveScale
            } else {
                92.dp + 72.dp * effectiveScale
            }
        val pinButtons = boundedMaxHeight != null && boundedMaxHeight >= minPinnedHeight
        val panelModifier =
            Modifier
                .fillMaxWidth()
                .then(if (boundedMaxHeight != null) Modifier.heightIn(max = boundedMaxHeight) else Modifier)
                .clip(panelShape)
                .background(containerColor, panelShape)
                .border(1.5.dp, accentBorder, panelShape)
                .padding(if (compact) 12.dp else 16.dp)
                .testTag(if (isPermanent) "approval-confirm-always" else "approval-confirm-session")
        if (pinButtons) {
            Column(
                modifier = panelModifier,
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    Text(
                        text = headingText,
                        color = onContainerColor,
                        style = typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = impactText,
                        color = onContainerColor,
                        style = typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    DetailsCard(scrollInternally = false)
                }
                HorizontalDivider(color = accentBorder.copy(alpha = 0.25f))
                ActionButtons(stackButtons = stackButtons)
            }
        } else {
            val fallbackScroll =
                if (boundedMaxHeight != null) Modifier.verticalScroll(rememberScrollState()) else Modifier
            Column(
                modifier = panelModifier.then(fallbackScroll),
                verticalArrangement = Arrangement.spacedBy(spacing),
            ) {
                Text(
                    text = headingText,
                    color = onContainerColor,
                    style = typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = impactText,
                    color = onContainerColor,
                    style = typography.bodySmall,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                DetailsCard(scrollInternally = boundedMaxHeight == null)
                ActionButtons(stackButtons = stackButtons)
            }
        }
    }
}

internal fun ApprovalJobInfo.hasVisibleTarget(): Boolean {
    val cleanName = sanitizeApprovalFreeText(name).trimApprovalSpaces()
    val cleanSummary = sanitizeApprovalFreeText(summary).trimApprovalSpaces()
    return !cleanName.isApprovalVisuallyBlank() || !cleanSummary.isApprovalVisuallyBlank()
}

@Composable
internal fun rememberSelectedApprovalJobIndices(part: Part.Approval): MutableState<Set<Int>> {
    val context = LocalApprovalReviewContext.current
    val store = LocalApprovalJobSelectionStore.current
    val key = remember(context, part) { ApprovalJobSelectionKey.of(context, part) }
    if (store != null && key != null) {
        SideEffect { store.seedSelection(key, part.jobs) }
        return remember(store, key, part.jobs) {
            object : MutableState<Set<Int>> {
                override var value: Set<Int>
                    get() = store.resolveSelection(key, part.jobs)
                    set(next) {
                        store.updateSelection(key, part.jobs, next)
                    }

                override fun component1(): Set<Int> = value

                override fun component2(): (Set<Int>) -> Unit = { value = it }
            }
        }
    }
    val jobsKey = remember(part.jobs) { part.jobs.map { "${it.index}\u0000${it.name}\u0000${it.summary}" } }
    return remember(part.requestId, jobsKey) { mutableStateOf(emptySet()) }
}

@Composable
internal fun ApprovalJobsChecklist(
    jobs: List<ApprovalJobInfo>,
    selectedIndices: Set<Int>,
    enabled: Boolean,
    onToggle: (Int) -> Unit,
    onSelectAll: () -> Unit,
    onClearAll: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val selectedCount = jobs.count { it.index in selectedIndices }
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(scheme.surfaceContainer, shape)
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .testTag("approval-jobs-checklist"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "定时任务（已选 $selectedCount / ${jobs.size}）",
                style = MaterialTheme.typography.labelMedium.tabular(),
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                enabled = enabled && selectedCount < jobs.size,
                onClick = onSelectAll,
                modifier = Modifier.testTag("approval-jobs-select-all"),
            ) {
                Text("全选")
            }
            TextButton(
                enabled = enabled && selectedCount > 0,
                onClick = onClearAll,
                modifier = Modifier.testTag("approval-jobs-clear-all"),
            ) {
                Text("全不选")
            }
        }
        jobs.forEach { job ->
            val checked = job.index in selectedIndices
            val cleanName =
                sanitizeApprovalFreeText(job.name)
                    .trimApprovalSpaces()
                    .ifBlank { "未命名任务" }
            val cleanSummary =
                sanitizeApprovalFreeText(job.summary)
                    .trimApprovalSpaces()
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = HandTarget)
                        .clip(RoundedCornerShape(8.dp))
                        .toggleable(
                            value = checked,
                            enabled = enabled,
                            role = Role.Checkbox,
                            onValueChange = { onToggle(job.index) },
                        ).padding(horizontal = 4.dp, vertical = 4.dp)
                        .testTag("approval-job-${job.index}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = checked,
                    onCheckedChange = null,
                    enabled = enabled,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "#${job.index}",
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            fontFamily = FontFamily.Monospace,
                            color = scheme.primary,
                        )
                        Text(
                            text = cleanName,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                        )
                    }
                    if (cleanSummary.isNotEmpty()) {
                        Text(
                            text = cleanSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ApprovalStatusText(
    text: String,
    isError: Boolean = false,
) {
    val semantic = LocalHermesSemanticColors.current
    Text(
        text = text,
        color = if (isError) semantic.danger else semantic.warning,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * Embedded approval review panel rendered directly on the morphed bottom composer matte surface
 * (single focal surface, zero double box, optional top-right minimize pill).
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ApprovalMorphContent(
    p: Palette,
    part: Part.Approval,
    busy: Boolean,
    available: Boolean = true,
    blocked: Boolean = false,
    feedback: String? = null,
    compact: Boolean = false,
    allowSession: Boolean = false,
    allowPermanent: Boolean = part.allowPermanent,
    onSubmitWithReason: ((choice: String, reason: String?) -> Unit)? = null,
    onSubmitWithInclude: ((choice: String, reason: String?, include: List<Int>?) -> Unit)? = null,
    showSessionContext: Boolean = false,
    headerTrailing: (@Composable () -> Unit)? = null,
    progressiveLongerApproval: Boolean = false,
    maxPanelHeight: Dp = Dp.Unspecified,
    onSubmit: (choice: String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val keyboard = LocalSoftwareKeyboardController.current
    val resolved = part.resolved
    if (resolved == null) {
        SelfAppControlGuard.ProtectScreen()
    }

    if (resolved != null) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = scheme.outlineVariant.copy(alpha = 0.65f),
            )
            Text(
                text = formatResolvedApprovalDividerText(resolved),
                color = scheme.onSurfaceVariant,
                fontSize = 11.sp,
                lineHeight = 14.sp,
            )
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = scheme.outlineVariant.copy(alpha = 0.65f),
            )
        }
        return
    }

    val deadline = part.expiresAt
    val expired by produceState(initialValue = part.promptExpired(), part, deadline) {
        if (deadline == null) {
            value = false
            return@produceState
        }
        val remaining = deadline - System.currentTimeMillis()
        if (remaining <= 0L) {
            value = true
            return@produceState
        }
        value = false
        delay(remaining)
        value = true
    }

    val locations = LocalToolLocations.current
    val target = part.toolName?.let { locations.resolve(ToolTarget("", it, part.device)) }
    val reviewContext = LocalApprovalReviewContext.current
    val locale = LocalHermesLocale.current
    val reviewModel =
        remember(part, target, reviewContext, locale) {
            buildApprovalReviewModel(part, target, reviewContext, locale = locale)
        }
    val editPreviewState = if (part.edit != null) rememberAsyncUnifiedDiffPreview(part.edit) else null
    val editDiffUnsafe =
        part.edit != null &&
            (editPreviewState !is EditDiffPreviewState.Ready || !editPreviewState.preview.safeToApprove)
    val editBlocked = part.editUnavailable || editDiffUnsafe
    val hasJobs = part.jobs.isNotEmpty()
    val hasBlankTargetJob = part.jobs.any { !it.hasVisibleTarget() }
    val showJobsChecklist = hasJobs && !part.jobsUnavailable && !hasBlankTargetJob && onSubmitWithInclude != null
    var selectedJobIndices by rememberSelectedApprovalJobIndices(part)
    val validInclude =
        remember(part.jobs, selectedJobIndices) {
            part.jobs
                .map { it.index }
                .filter { it in selectedJobIndices }
                .sorted()
        }
    val hasOnce =
        !editBlocked &&
            !part.jobsUnavailable &&
            !hasBlankTargetJob &&
            (!hasJobs || onSubmitWithInclude != null) &&
            !reviewModel.missingAction &&
            "once" in part.choices
    val onceEnabled = !hasJobs || validInclude.isNotEmpty()
    val onceLabel = if (showJobsChecklist) "允许所选 (${validInclude.size})" else "允许一次"
    val hasDeny = "deny" in part.choices
    val canExpand = part.canExpandScope() && !editBlocked && part.edit == null
    val hasSession = allowSession && canExpand && "session" in part.choices
    val hasAlways = allowPermanent && part.allowPermanent && canExpand && "always" in part.choices
    val enabled = available && !busy && !blocked && !expired
    var showReasonInput by remember(part) { mutableStateOf(false) }
    var denialReason by remember(part) { mutableStateOf("") }
    val denialIssue = remember(denialReason) { denialReason.trim().denialReasonIssue() }
    var confirming by remember(part, enabled, hasSession, hasAlways, progressiveLongerApproval) {
        mutableStateOf<ApprovalExpansionScope?>(null)
    }
    var longerOptionsExpanded by remember(part, enabled, hasSession, hasAlways, progressiveLongerApproval) {
        mutableStateOf(false)
    }
    val sandboxBadges = remember(part) { formatApprovalSandboxBadges(part) }

    fun submitDecision(
        choice: String,
        reason: String? = null,
    ) {
        if (!enabled || expired) return
        keyboard?.hide()
        val cleanReason = if (choice == "deny") reason.checkedDenialReason() else null
        if (hasJobs && choice != "deny") {
            if (onSubmitWithInclude != null && !hasBlankTargetJob && validInclude.isNotEmpty()) {
                onSubmitWithInclude(choice, null, validInclude)
            }
            return
        }
        if (onSubmitWithReason != null) {
            onSubmitWithReason(choice, cleanReason)
        } else if (onSubmitWithInclude != null) {
            onSubmitWithInclude(choice, cleanReason, null)
        } else {
            onSubmit(choice)
        }
    }

    val activeConfirmation = confirming
    if (activeConfirmation != null && enabled) {
        ApprovalExpansionConfirmPanel(
            scope = activeConfirmation,
            part = part,
            model = reviewModel,
            compact = compact,
            enabled = enabled,
            onCancel = { confirming = null },
            onConfirm = {
                confirming = null
                submitDecision(if (activeConfirmation == ApprovalExpansionScope.Always) "always" else "session")
            },
            maxPanelHeight = maxPanelHeight,
        )
        return
    }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag("approval-card"),
        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
    ) {
        ApprovalReviewHeader(
            p = p,
            title = reviewModel.title,
            countdownText = if (expired) null else reviewContext?.countdownText,
            target = target,
            sandboxBadges = sandboxBadges,
            headerTrailing = headerTrailing,
            embedded = true,
        )

        when {
            part.edit != null -> EditApprovalPreview(p, part.edit, previewState = editPreviewState)
            part.editUnavailable -> {
                Text(
                    text = "修改内容显示不全",
                    color = semantic.danger,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            }
            reviewModel.commandText.isNotBlank() -> {
                ApprovalCommandPreview(
                    label = "待执行操作",
                    command = reviewModel.commandText,
                    compact = compact,
                    testTag = "approval-command-preview",
                    embedded = true,
                )
            }
            reviewModel.missingAction -> {
                Text(
                    text = "操作内容：$APPROVAL_UNSPECIFIED",
                    color = semantic.warning,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        val rawFacts =
            if (showSessionContext) {
                reviewModel.contextFacts + reviewModel.scopeFacts
            } else {
                reviewModel.scopeFacts
            }
        val factsToDisplay = if (showJobsChecklist) rawFacts.filterNot { it.label == "关联任务" } else rawFacts
        ApprovalFactList(facts = factsToDisplay, compact = compact)

        if (showJobsChecklist) {
            ApprovalJobsChecklist(
                jobs = part.jobs,
                selectedIndices = selectedJobIndices,
                enabled = enabled,
                onToggle = { index ->
                    selectedJobIndices =
                        if (index in selectedJobIndices) {
                            selectedJobIndices - index
                        } else {
                            selectedJobIndices + index
                        }
                },
                onSelectAll = { selectedJobIndices = part.jobs.mapTo(LinkedHashSet()) { it.index } },
                onClearAll = { selectedJobIndices = emptySet() },
            )
        }

        ApprovalSummarySection(
            summaryText = reviewModel.summaryText,
            rawDetail = reviewModel.summaryRawDetail,
            resetKey = part.requestId,
        )

        val statusNote =
            when {
                busy -> "提交中…"
                expired -> "审批已超时，无法再提交。"
                part.jobsUnavailable -> "任务清单数据不完整或校验失败，为防误放行已禁止批准，请点击「拒绝」或重新发起。"
                hasBlankTargetJob -> "任务清单中存在缺少名称或说明的记录，为防误放行已禁止批准，请点击「拒绝」或重新发起。"
                hasJobs && onSubmitWithInclude == null -> "当前入口暂不支持逐项勾选，请打开原会话处理或点击「拒绝」。"
                showJobsChecklist && validInclude.isEmpty() -> "未勾选任何任务。请至少勾选一项，或点击「拒绝」全部放弃。"
                !feedback.isNullOrBlank() -> feedback
                !available -> "暂时无法提交。请核对原会话和连接。"
                blocked -> "请先核对上一项操作。"
                !canExpand && ("session" in part.choices || "always" in part.choices) && part.edit == null && !part.editUnavailable ->
                    "动作或目标未核实，不允许扩大授权范围。"
                else -> null
            }
        if (statusNote != null) {
            ApprovalStatusText(text = statusNote, isError = expired)
        }

        val canOfferReason = hasDeny && enabled && onSubmitWithReason != null
        if (canOfferReason && showReasonInput) {
            DenialReasonInput(
                value = denialReason,
                issue = denialIssue,
                enabled = enabled,
            ) { denialReason = it }
        }

        ApprovalDecisionButtons(
            hasDeny = hasDeny,
            hasOnce = hasOnce,
            enabled = enabled,
            denyEnabled = denialIssue == null,
            onceLabel = onceLabel,
            onceEnabled = onceEnabled,
            onDeny = { submitDecision("deny", denialReason) },
            onOnce = { submitDecision("once") },
        )

        val showReasonToggle = canOfferReason && !showReasonInput
        val expansionVisibility =
            resolveApprovalExpansionVisibility(
                enabled = enabled,
                hasSession = hasSession,
                hasAlways = hasAlways,
                progressive = progressiveLongerApproval,
                expanded = longerOptionsExpanded,
            )
        ApprovalSecondaryActionsRow(
            showReasonToggle = showReasonToggle,
            expansionVisibility = expansionVisibility,
            onShowReason = { showReasonInput = true },
            onShowLongerOptions = { longerOptionsExpanded = true },
            onExpandScope = { scope ->
                keyboard?.hide()
                confirming = scope
            },
        )
    }
}
