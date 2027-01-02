package app.hermes.android

import android.content.Context
import android.content.res.Resources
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
import androidx.compose.runtime.retain.RetainObserver
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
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

internal class ApprovalJobSelectionStore : RetainObserver {
    private val selections = mutableStateMapOf<ApprovalJobSelectionKey, Set<Int>>()
    private val originalSignatures = mutableMapOf<ApprovalJobSelectionKey.BaseIdentity, List<String>>()

    var unrecoverable: Boolean = false
    var defaultUnchecked: Boolean = false

    override fun onRetained() {}

    override fun onEnteredComposition() {}

    override fun onExitedComposition() {}

    override fun onRetired() {
        clearAll()
    }

    override fun onUnused() {
        clearAll()
    }

    fun resolveSelection(
        key: ApprovalJobSelectionKey?,
        jobs: List<ApprovalJobInfo>,
    ): Set<Int> {
        if (key == null || jobs.isEmpty() || unrecoverable) return emptySet()
        val validIndices = jobs.mapTo(LinkedHashSet()) { it.index }
        selections[key]?.let { existing ->
            return existing.filterTo(LinkedHashSet()) { it in validIndices }
        }
        if (defaultUnchecked) return emptySet()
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
        selections[key] = if (defaultUnchecked) emptySet() else jobs.mapTo(LinkedHashSet()) { it.index }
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
        defaultUnchecked = false
    }
}

private val ApprovalRestoreMarkerSaver =
    Saver<Boolean, Boolean>(
        save = { true },
        restore = { true },
    )

@Composable
internal fun rememberRetainedApprovalJobSelectionStore(scopeKey: String): ApprovalJobSelectionStore {
    val restored = rememberSaveable(scopeKey, saver = ApprovalRestoreMarkerSaver) { false }
    return retain(scopeKey) {
        ApprovalJobSelectionStore().apply {
            defaultUnchecked = restored
        }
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

internal data class ApprovalUiCopy(
    val unspecified: String,
    val unspecifiedIncomplete: String,
    val titleEdit: String,
    val titleAccess: String,
    val titleNetwork: String,
    val titleCommand: String,
    val titleSchedule: String,
    val titleScheduleEdit: String,
    val titleAction: String,
    val botLabel: String,
    val sessionLabel: String,
    val targetFilesLabel: String,
    val pathLabel: String,
    val targetHostLabel: String,
    val targetLabel: String,
    val runsOnLabel: String,
    val executionBoundaryLabel: String,
    val whyLabel: String,
    val impactLabel: String,
    val relatedJobsLabel: String,
    val ruleSuggestionLabel: String,
    val toolLabel: String,
    val accessLabel: String,
    val riskLabel: String,
    val bubbleDeviceLabel: String,
    val bubbleCommandLabel: String,
    val bubbleHostLabel: String,
    val bubbleDescriptionLabel: String,
    val bubbleFallbackConfirm: String,
    val colon: String,
    val kvSep: String,
    val listSep: String,
    val whyJoiner: String,
    val unknown: String,
    val sourceVerified: String,
    val sourceConfigured: String,
    val availabilityUnavailable: String,
    val boundaryToolHost: String,
    val boundaryDevice: String,
    val mountsHost: String,
    val mountsDevice: String,
    val mountsListedTruncated: String,
    val mountsListedEmpty: String,
    val mountsUnknown: String,
    val hostAccessSuffix: String,
    val networkUnrestricted: String,
    val networkOn: String,
    val networkOff: String,
    val networkUnknown: String,
    val effectSend: String,
    val effectDraft: String,
    val effectDelete: String,
    val effectRecipientsTruncated: String,
    val effectRecipientsUnknown: String,
    val effectReversible: String,
    val effectIrreversible: String,
    val effectReversibleUnknown: String,
    val effectUnreadableTruncated: String,
    val jobsUnavailable: String,
    val jobFallbackName: String,
    val runsOnDevice: String,
    val viewOriginal: String,
    val hideOriginal: String,
    val expandFullAction: String,
    val collapseFullAction: String,
    val deny: String,
    val allowOnce: String,
    val addDenialReason: String,
    val moreOptions: String,
    val allowForSession: String,
    val alwaysAllow: String,
    val cancel: String,
    val confirmAlwaysAllow: String,
    val confirmHeadingAlways: String,
    val confirmHeadingSession: String,
    val confirmImpactAlways: String,
    val confirmImpactSession: String,
    val confirmDetailsHeader: String,
    val confirmScopeLabel: String,
    val confirmScopeAlways: String,
    val confirmScopeSession: String,
    val confirmCommandLabel: String,
    val accessReadOnly: String,
    val accessReadWrite: String,
    val selectAll: String,
    val clearAll: String,
    val untitledJob: String,
    val editUnavailable: String,
    val pendingActionLabel: String,
    val missingActionText: String,
    val statusSubmitting: String,
    val statusExpired: String,
    val statusJobsUnavailable: String,
    val statusBlankTargetJob: String,
    val statusJobsChecklistUnsupported: String,
    val statusJobsNoneSelected: String,
    val statusUnavailable: String,
    val statusBlocked: String,
    val statusExpansionBlocked: String,
    private val resources: Resources,
) {
    fun mountsListed(
        head: String,
        tail: String,
    ): String = resources.getString(R.string.approval_mounts_listed, head, tail)

    fun andMoreCount(
        count: Int,
        more: Boolean,
    ): String = resources.getString(R.string.approval_more_count_with_base, "", "$count${if (more) "+" else ""}")

    fun effectRecipients(text: String): String = resources.getString(R.string.approval_effect_recipients, text)

    fun effectAccount(text: String): String = resources.getString(R.string.approval_effect_account, text)

    fun effectUnreadable(text: String): String = resources.getString(R.string.approval_effect_unreadable, text)

    fun jobsMore(count: Int): String = resources.getQuantityString(R.plurals.approval_jobs_more_with_base, count, "", count)

    fun jobsMoreBubble(count: Int): String = resources.getQuantityString(R.plurals.approval_jobs_more_bubble_with_base, count, "", count)

    fun ruleProposal(count: Int): String = resources.getQuantityString(R.plurals.approval_rule_proposal, count, count)

    fun allowSelected(count: Int): String = resources.getString(R.string.approval_allow_selected, count)

    fun jobsChecklistHeader(
        selected: Int,
        total: Int,
    ): String = resources.getString(R.string.approval_jobs_checklist_header, selected, total)

    companion object {
        fun fromResources(resources: Resources): ApprovalUiCopy =
            ApprovalUiCopy(
                unspecified = resources.getString(R.string.approval_unspecified),
                unspecifiedIncomplete = resources.getString(R.string.approval_unspecified_incomplete),
                titleEdit = resources.getString(R.string.approval_title_edit),
                titleAccess = resources.getString(R.string.approval_title_access),
                titleNetwork = resources.getString(R.string.approval_title_network),
                titleCommand = resources.getString(R.string.approval_title_command),
                titleSchedule = resources.getString(R.string.approval_title_schedule),
                titleScheduleEdit = resources.getString(R.string.approval_title_schedule_edit),
                titleAction = resources.getString(R.string.approval_title_action),
                botLabel = resources.getString(R.string.approval_label_bot),
                sessionLabel = resources.getString(R.string.approval_label_session),
                targetFilesLabel = resources.getString(R.string.approval_label_target_files),
                pathLabel = resources.getString(R.string.approval_label_path),
                targetHostLabel = resources.getString(R.string.approval_label_target_host),
                targetLabel = resources.getString(R.string.approval_label_target),
                runsOnLabel = resources.getString(R.string.approval_label_runs_on),
                executionBoundaryLabel = resources.getString(R.string.approval_label_execution_boundary),
                whyLabel = resources.getString(R.string.approval_label_why),
                impactLabel = resources.getString(R.string.approval_label_impact),
                relatedJobsLabel = resources.getString(R.string.approval_label_related_jobs),
                ruleSuggestionLabel = resources.getString(R.string.approval_label_rule_suggestion),
                toolLabel = resources.getString(R.string.approval_label_tool),
                accessLabel = resources.getString(R.string.approval_label_access),
                riskLabel = resources.getString(R.string.approval_label_risk),
                bubbleDeviceLabel = resources.getString(R.string.approval_bubble_label_device),
                bubbleCommandLabel = resources.getString(R.string.approval_bubble_label_command),
                bubbleHostLabel = resources.getString(R.string.approval_bubble_label_host),
                bubbleDescriptionLabel = resources.getString(R.string.approval_bubble_label_description),
                bubbleFallbackConfirm = resources.getString(R.string.approval_bubble_fallback_confirm),
                colon = resources.getString(R.string.approval_colon),
                kvSep = resources.getString(R.string.approval_kv_pair, "", ""),
                listSep = resources.getString(R.string.approval_list_join, "", ""),
                whyJoiner = resources.getString(R.string.approval_why_join, "", ""),
                unknown = resources.getString(R.string.approval_unknown),
                sourceVerified = resources.getString(R.string.approval_source_verified),
                sourceConfigured = resources.getString(R.string.approval_source_configured),
                availabilityUnavailable = resources.getString(R.string.approval_availability_unavailable),
                boundaryToolHost = resources.getString(R.string.approval_boundary_tool_host),
                boundaryDevice = resources.getString(R.string.approval_boundary_device),
                mountsHost = resources.getString(R.string.approval_mounts_host),
                mountsDevice = resources.getString(R.string.approval_mounts_device),
                mountsListedTruncated = resources.getString(R.string.approval_mounts_listed_truncated),
                mountsListedEmpty = resources.getString(R.string.approval_mounts_listed_empty),
                mountsUnknown = resources.getString(R.string.approval_mounts_unknown),
                hostAccessSuffix = resources.getString(R.string.approval_host_access_with_base, ""),
                networkUnrestricted = resources.getString(R.string.approval_network_unrestricted),
                networkOn = resources.getString(R.string.approval_network_on),
                networkOff = resources.getString(R.string.approval_network_off),
                networkUnknown = resources.getString(R.string.approval_network_unknown),
                effectSend = resources.getString(R.string.approval_effect_send),
                effectDraft = resources.getString(R.string.approval_effect_draft),
                effectDelete = resources.getString(R.string.approval_effect_delete),
                effectRecipientsTruncated = resources.getString(R.string.approval_effect_recipients_truncated),
                effectRecipientsUnknown = resources.getString(R.string.approval_effect_recipients_unknown),
                effectReversible = resources.getString(R.string.approval_effect_reversible),
                effectIrreversible = resources.getString(R.string.approval_effect_irreversible),
                effectReversibleUnknown = resources.getString(R.string.approval_effect_reversible_unknown),
                effectUnreadableTruncated = resources.getString(R.string.approval_effect_unreadable_truncated),
                jobsUnavailable = resources.getString(R.string.approval_jobs_unavailable),
                jobFallbackName = resources.getString(R.string.approval_job_fallback_name),
                runsOnDevice = resources.getString(R.string.approval_runs_on_device),
                viewOriginal = resources.getString(R.string.approval_view_original),
                hideOriginal = resources.getString(R.string.approval_hide_original),
                expandFullAction = resources.getString(R.string.approval_expand_full_action),
                collapseFullAction = resources.getString(R.string.approval_collapse_full_action),
                deny = resources.getString(R.string.approval_deny),
                allowOnce = resources.getString(R.string.approval_allow_once),
                addDenialReason = resources.getString(R.string.approval_add_denial_reason),
                moreOptions = resources.getString(R.string.approval_more_options),
                allowForSession = resources.getString(R.string.approval_allow_for_session),
                alwaysAllow = resources.getString(R.string.approval_always_allow),
                cancel = resources.getString(R.string.approval_cancel),
                confirmAlwaysAllow = resources.getString(R.string.approval_confirm_always_allow),
                confirmHeadingAlways = resources.getString(R.string.approval_confirm_heading_always),
                confirmHeadingSession = resources.getString(R.string.approval_confirm_heading_session),
                confirmImpactAlways = resources.getString(R.string.approval_confirm_impact_always),
                confirmImpactSession = resources.getString(R.string.approval_confirm_impact_session),
                confirmDetailsHeader = resources.getString(R.string.approval_confirm_details_header),
                confirmScopeLabel = resources.getString(R.string.approval_confirm_scope_label),
                confirmScopeAlways = resources.getString(R.string.approval_confirm_scope_always),
                confirmScopeSession = resources.getString(R.string.approval_confirm_scope_session),
                confirmCommandLabel = resources.getString(R.string.approval_confirm_command_label),
                accessReadOnly = resources.getString(R.string.approval_access_read_only),
                accessReadWrite = resources.getString(R.string.approval_access_read_write),
                selectAll = resources.getString(R.string.approval_select_all),
                clearAll = resources.getString(R.string.approval_clear_all),
                untitledJob = resources.getString(R.string.approval_untitled_job),
                editUnavailable = resources.getString(R.string.approval_edit_unavailable),
                pendingActionLabel = resources.getString(R.string.approval_pending_action_label),
                missingActionText = resources.getString(R.string.approval_missing_action_text),
                statusSubmitting = resources.getString(R.string.approval_status_submitting),
                statusExpired = resources.getString(R.string.approval_status_expired),
                statusJobsUnavailable = resources.getString(R.string.approval_status_jobs_unavailable),
                statusBlankTargetJob = resources.getString(R.string.approval_status_blank_target_job),
                statusJobsChecklistUnsupported = resources.getString(R.string.approval_status_jobs_checklist_unsupported),
                statusJobsNoneSelected = resources.getString(R.string.approval_status_jobs_none_selected),
                statusUnavailable = resources.getString(R.string.approval_status_unavailable),
                statusBlocked = resources.getString(R.string.approval_status_blocked),
                statusExpansionBlocked = resources.getString(R.string.approval_status_expansion_blocked),
                resources = resources,
            )
    }
}

internal fun approvalUiCopy(resources: Resources): ApprovalUiCopy = ApprovalUiCopy.fromResources(resources)

internal fun approvalUiCopy(
    context: Context,
    locale: HermesLocale,
): ApprovalUiCopy = approvalUiCopy(context.forHermesLocale(locale).resources)

@Composable
private fun rememberLocalizedApprovalResources(locale: HermesLocale = LocalHermesLocale.current): Resources {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, locale, configuration) {
        context.forHermesLocale(locale).resources
    }
}

@Composable
private fun rememberApprovalUiCopy(locale: HermesLocale = LocalHermesLocale.current): ApprovalUiCopy {
    val resources = rememberLocalizedApprovalResources(locale)
    return remember(resources) { approvalUiCopy(resources) }
}

internal data class ApprovalWhyDisplay(
    val shortSummary: String,
    val rawDetail: String?,
)

private enum class ApprovalWhyLayer {
    Manual,
    SmartUnclear,
    SmartRisky,
    OneRun,
}

private data class ApprovalWhyTemplates(
    val layerText: (ApprovalWhyLayer) -> String,
    val chainedRule: (String) -> String,
    val nearRule: (String) -> String,
    val notCovered: (String) -> String,
    val join: (String, String) -> String,
) {
    companion object {
        fun fromResources(resources: Resources): ApprovalWhyTemplates =
            ApprovalWhyTemplates(
                layerText = { layer ->
                    val resId =
                        when (layer) {
                            ApprovalWhyLayer.Manual -> R.string.approval_why_layer_manual
                            ApprovalWhyLayer.SmartUnclear -> R.string.approval_why_layer_smart_unclear
                            ApprovalWhyLayer.SmartRisky -> R.string.approval_why_layer_smart_risky
                            ApprovalWhyLayer.OneRun -> R.string.approval_why_layer_one_run
                        }
                    resources.getString(resId)
                },
                chainedRule = { rule -> resources.getString(R.string.approval_why_chained_rule, rule) },
                nearRule = { rule -> resources.getString(R.string.approval_why_near_rule, rule) },
                notCovered = { uncovered -> resources.getString(R.string.approval_why_not_covered, uncovered) },
                join = { acc, part -> resources.getString(R.string.approval_why_join, acc, part) },
            )
    }
}

private val APPROVAL_WHY_LAYER_PREFIXES =
    listOf(
        "Asked because approvals are set to Manual and no saved approval for this chat or profile covers this. " +
            "A session approval covers only the chat it was given in." to ApprovalWhyLayer.Manual,
        "之所以询问，是因为审批设为手动，且此聊天或配置文件没有已保存的审批涵盖此项。会话审批只适用于给出它的那个聊天。" to
            ApprovalWhyLayer.Manual,
        "Asked because smart review could not clear this on its own and no saved approval for this chat or profile covers it. " +
            "A session approval covers only the chat it was given in." to ApprovalWhyLayer.SmartUnclear,
        "之所以询问，是因为智能审查无法自行放行，且此聊天或配置文件没有已保存的审批涵盖它。会话审批只适用于给出它的那个聊天。" to
            ApprovalWhyLayer.SmartUnclear,
        "Asked because smart review judged this risky, so only a one-time answer is offered." to
            ApprovalWhyLayer.SmartRisky,
        "之所以询问，是因为智能审查判定其有风险，因此只提供一次性回答。" to ApprovalWhyLayer.SmartRisky,
        "Asked because this kind of command is approved one run at a time, so saved approvals never cover it." to
            ApprovalWhyLayer.OneRun,
        "之所以询问，是因为此类命令每次运行都需单独审批，已保存的审批永远不会涵盖它。" to ApprovalWhyLayer.OneRun,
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

private fun formatApprovalWhyReasonCore(
    rawWhy: String?,
    templates: ApprovalWhyTemplates,
): ApprovalWhyDisplay? {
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
    val parts = mutableListOf(templates.layerText(matchedLayer.second))
    var middle = matchSource.removePrefix(matchedLayer.first).trimApprovalSpaces()
    var trailingClause: String? = null
    if (middle.isNotEmpty()) {
        val trailingMatchers =
            listOf(
                APPROVAL_WHY_CHAINED_EN to templates.chainedRule,
                APPROVAL_WHY_CHAINED_ZH to templates.chainedRule,
                APPROVAL_WHY_NEAR_EN to templates.nearRule,
                APPROVAL_WHY_NEAR_ZH to templates.nearRule,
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
            val uncovered = partialHit.groupValues[2].trimApprovalSpaces()
            parts.add(templates.notCovered(uncovered))
        } else {
            parts.add(middle)
        }
    }
    if (trailingClause != null) {
        parts.add(trailingClause)
    }
    val shortSummary = parts.reduce(templates.join)
    return ApprovalWhyDisplay(
        shortSummary = shortSummary,
        rawDetail = clean.takeIf { it != shortSummary },
    )
}

internal fun formatApprovalWhyReason(
    rawWhy: String?,
    resources: Resources,
): ApprovalWhyDisplay? = formatApprovalWhyReasonCore(rawWhy, ApprovalWhyTemplates.fromResources(resources))

internal fun formatApprovalWhyReason(
    rawWhy: String?,
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): ApprovalWhyDisplay? = formatApprovalWhyReason(rawWhy, context.forHermesLocale(locale).resources)

internal data class ApprovalDescriptionDisplay(
    val summary: String,
    val rawDetail: String?,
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

private val APPROVAL_COMPUTER_USE_ACTION_RES_IDS =
    mapOf(
        "click" to R.string.approval_cua_click,
        "double_click" to R.string.approval_cua_double_click,
        "right_click" to R.string.approval_cua_right_click,
        "middle_click" to R.string.approval_cua_middle_click,
        "move" to R.string.approval_cua_move,
        "drag" to R.string.approval_cua_drag,
        "scroll" to R.string.approval_cua_scroll,
        "type" to R.string.approval_cua_type,
        "key" to R.string.approval_cua_key,
        "set_value" to R.string.approval_cua_set_value,
        "focus_app" to R.string.approval_cua_focus_app,
        "bring_to_front" to R.string.approval_cua_bring_to_front,
        "run_steps" to R.string.approval_cua_run_steps,
        "program" to R.string.approval_cua_program,
        "host_call" to R.string.approval_cua_host_call,
        "capture" to R.string.approval_cua_capture,
        "wait" to R.string.approval_cua_wait,
        "list_apps" to R.string.approval_cua_list_apps,
        "list_windows" to R.string.approval_cua_list_windows,
    )

private data class ApprovalDescriptionTemplates(
    val computerUseAction: (String) -> String,
    val mcpUntrustedOnce: (String, String) -> String,
    val mcpUntrustedAll: (String, String) -> String,
    val mcpSpendLimit: (String, String) -> String,
) {
    companion object {
        fun fromResources(resources: Resources): ApprovalDescriptionTemplates =
            ApprovalDescriptionTemplates(
                computerUseAction = { action ->
                    val resId = APPROVAL_COMPUTER_USE_ACTION_RES_IDS[action]
                    if (resId != null) {
                        resources.getString(resId)
                    } else {
                        resources.getString(R.string.approval_cua_generic, action)
                    }
                },
                mcpUntrustedOnce = { server, tool ->
                    resources.getString(R.string.approval_mcp_untrusted_once, server, tool)
                },
                mcpUntrustedAll = { server, tool ->
                    resources.getString(R.string.approval_mcp_untrusted_all, server, tool)
                },
                mcpSpendLimit = { server, tool ->
                    resources.getString(R.string.approval_mcp_spend_limit, server, tool)
                },
            )
    }
}

private fun formatApprovalDescriptionCore(
    rawDescription: String?,
    templates: ApprovalDescriptionTemplates,
): ApprovalDescriptionDisplay {
    val clean =
        sanitizeApprovalFreeText(rawDescription.orEmpty())
            .trimApprovalSpaces()
    if (clean.isEmpty() || clean == APPROVAL_OVERSIZED_PLACEHOLDER) {
        return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
    }
    val matchSource = clean.replace(APPROVAL_DESCRIPTION_WHITESPACE, " ")
    APPROVAL_DESCRIPTION_COMPUTER_USE.matchEntire(matchSource)?.let { hit ->
        val localized = templates.computerUseAction(hit.groupValues[1])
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
        val localized = templates.mcpUntrustedOnce(server, tool)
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
        val localized = templates.mcpUntrustedAll(server, tool)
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
        val localized = templates.mcpSpendLimit(server, tool)
        return ApprovalDescriptionDisplay(summary = localized, rawDetail = clean.takeIf { it != localized })
    }
    return ApprovalDescriptionDisplay(summary = clean, rawDetail = null)
}

internal fun formatApprovalDescription(
    rawDescription: String?,
    resources: Resources,
): ApprovalDescriptionDisplay = formatApprovalDescriptionCore(rawDescription, ApprovalDescriptionTemplates.fromResources(resources))

internal fun formatApprovalDescription(
    rawDescription: String?,
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): ApprovalDescriptionDisplay = formatApprovalDescription(rawDescription, context.forHermesLocale(locale).resources)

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

internal fun formatApprovalRunsOn(
    raw: String?,
    resources: Resources,
): String? {
    val clean = raw?.let(::sanitizeApprovalFreeText)?.trimApprovalSpaces().orEmpty()
    if (clean.isEmpty()) return null
    return if (clean.equals("device", ignoreCase = true)) resources.getString(R.string.approval_runs_on_device) else clean
}

internal fun formatApprovalRunsOn(
    raw: String?,
    context: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String? = formatApprovalRunsOn(raw, context.forHermesLocale(locale).resources)

internal fun buildApprovalReviewModel(
    part: Part.Approval,
    resolvedDevice: ToolDevice?,
    context: ApprovalReviewContext? = null,
    resources: Resources,
): ApprovalReviewModel =
    buildApprovalReviewModelCore(
        part = part,
        resolvedDevice = resolvedDevice,
        context = context,
        copy = approvalUiCopy(resources),
        formatRunsOn = { raw -> formatApprovalRunsOn(raw, resources) },
        formatWhy = { raw -> formatApprovalWhyReason(raw, resources) },
        formatDescription = { raw -> formatApprovalDescription(raw, resources) },
        editSafeSummary = { p -> p.safeSummary(resources) },
    )

internal fun buildApprovalReviewModel(
    part: Part.Approval,
    resolvedDevice: ToolDevice?,
    context: ApprovalReviewContext? = null,
    androidContext: Context,
    locale: HermesLocale = HermesLocale.ZH_CN,
): ApprovalReviewModel = buildApprovalReviewModel(part, resolvedDevice, context, androidContext.forHermesLocale(locale).resources)

private fun buildApprovalReviewModelCore(
    part: Part.Approval,
    resolvedDevice: ToolDevice?,
    context: ApprovalReviewContext?,
    copy: ApprovalUiCopy,
    formatRunsOn: (String?) -> String?,
    formatWhy: (String?) -> ApprovalWhyDisplay?,
    formatDescription: (String?) -> ApprovalDescriptionDisplay,
    editSafeSummary: (Part.Approval) -> String,
): ApprovalReviewModel {
    val normalizedKind = part.kind?.trim()?.lowercase()
    val title =
        when {
            part.edit != null || part.editUnavailable -> copy.titleEdit
            normalizedKind == "access" -> copy.titleAccess
            normalizedKind == "network" -> copy.titleNetwork
            normalizedKind == "command" -> copy.titleCommand
            normalizedKind == "schedule" -> copy.titleSchedule
            normalizedKind == "schedule_edit" -> copy.titleScheduleEdit
            else -> copy.titleAction
        }

    val contextFacts =
        if (context == null) {
            emptyList()
        } else {
            val bot =
                context.botName?.trim()?.takeIf(String::isNotEmpty)
                    ?: context.botProfile?.trim()?.takeIf(String::isNotEmpty)
                    ?: copy.unspecified
            val sessionDisplay = context.sessionLabel?.trim()?.takeIf(String::isNotEmpty)
            val sessionId = context.sessionId?.trim()?.takeIf(String::isNotEmpty)
            val session = sessionDisplay ?: sessionId ?: copy.unspecified
            listOf(
                ApprovalReviewFact(copy.botLabel, redactApprovalCredentialsAndAddresses(bot)),
                ApprovalReviewFact(
                    label = copy.sessionLabel,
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
                            label = copy.targetFilesLabel,
                            value = files.joinToString(copy.listSep).ifBlank { copy.unspecified },
                            monospace = files.isNotEmpty(),
                        ),
                    )
                }
                part.editUnavailable -> {
                    add(ApprovalReviewFact(copy.targetFilesLabel, copy.unspecifiedIncomplete))
                }
                else -> {
                    if (safePath != null) {
                        add(ApprovalReviewFact(copy.pathLabel, safePath, monospace = true))
                    } else if (pathOversized) {
                        add(ApprovalReviewFact(copy.pathLabel, APPROVAL_OVERSIZED_PLACEHOLDER))
                    } else if (normalizedKind == "access") {
                        add(ApprovalReviewFact(copy.pathLabel, copy.unspecified))
                    }
                    if (safeHost != null) {
                        add(ApprovalReviewFact(copy.targetHostLabel, safeHost, monospace = true))
                    } else if (hostOversized) {
                        add(ApprovalReviewFact(copy.targetHostLabel, APPROVAL_OVERSIZED_PLACEHOLDER))
                    } else if (normalizedKind == "network") {
                        add(ApprovalReviewFact(copy.targetHostLabel, copy.unspecified))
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
                        add(ApprovalReviewFact(copy.targetLabel, copy.unspecified))
                    }
                }
            }
            formatRunsOn(part.runsOn)?.let { label ->
                add(ApprovalReviewFact(copy.runsOnLabel, label))
            }
            part.boundary?.let { b ->
                val hostLabel =
                    when (b.host) {
                        "tool_host" -> copy.boundaryToolHost
                        "device" -> copy.boundaryDevice
                        else -> sanitizeApprovalFreeText(b.host)
                    }
                val availLabel =
                    when (b.availability) {
                        "verified" -> copy.sourceVerified
                        "configured" -> copy.sourceConfigured
                        "unavailable" -> copy.availabilityUnavailable
                        else -> copy.unknown
                    }
                val mountSrc =
                    when (b.mounts.source) {
                        "verified" -> copy.sourceVerified
                        "configured" -> copy.sourceConfigured
                        else -> copy.unknown
                    }
                val mountLabel =
                    buildString {
                        append(
                            when (b.mounts.scope) {
                                "host" -> copy.mountsHost
                                "device" -> copy.mountsDevice
                                "listed" -> {
                                    val safePaths =
                                        b.mounts.paths.mapNotNull {
                                            sanitizeApprovalFreeText(it).trimApprovalSpaces().takeIf(String::isNotEmpty)?.take(80)
                                        }
                                    if (safePaths.isNotEmpty()) {
                                        val head = safePaths.take(4).joinToString(copy.listSep)
                                        val more = b.mounts.pathsTruncated
                                        val tail =
                                            if (safePaths.size > 4 || more) {
                                                copy.andMoreCount(safePaths.size, more)
                                            } else {
                                                ""
                                            }
                                        copy.mountsListed(head, tail)
                                    } else if (b.mounts.pathsTruncated) {
                                        copy.mountsListedTruncated
                                    } else {
                                        copy.mountsListedEmpty
                                    }
                                }
                                else -> copy.mountsUnknown
                            },
                        )
                        if (b.mounts.hostAccess == true) append(copy.hostAccessSuffix)
                        append("[$mountSrc]")
                    }
                val netSrc =
                    when (b.network.source) {
                        "verified" -> copy.sourceVerified
                        "configured" -> copy.sourceConfigured
                        else -> copy.unknown
                    }
                val netLabel =
                    when (b.network.policy) {
                        "unrestricted" -> copy.networkUnrestricted
                        "on" -> copy.networkOn
                        "off" -> copy.networkOff
                        else -> copy.networkUnknown
                    } + "[$netSrc]"
                add(ApprovalReviewFact(copy.executionBoundaryLabel, "$hostLabel · $availLabel · $mountLabel · $netLabel"))
            }
            formatWhy(part.why)?.let { whyDisplay ->
                add(ApprovalReviewFact(copy.whyLabel, whyDisplay.shortSummary, detail = whyDisplay.rawDetail))
            }
            part.effect?.let { ef ->
                val act =
                    when (ef.action) {
                        "send" -> copy.effectSend
                        "draft" -> copy.effectDraft
                        "delete" -> copy.effectDelete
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
                            val head = safeRecips.take(4).joinToString(copy.listSep) { it.take(80) }
                            val more = ef.recipientsTruncated
                            val tail =
                                if (safeRecips.size > 4 || more) {
                                    copy.andMoreCount(safeRecips.size, more)
                                } else {
                                    ""
                                }
                            add(copy.effectRecipients("$head$tail"))
                        } else if (ef.recipientsTruncated) {
                            add(copy.effectRecipientsTruncated)
                        } else {
                            add(copy.effectRecipientsUnknown)
                        }
                        val safeAccount =
                            ef.account
                                ?.let(::sanitizeApprovalHost)
                                ?.trimApprovalSpaces()
                                ?.takeIf(String::isNotEmpty)
                                ?.take(80)
                                ?: copy.unknown
                        add(copy.effectAccount(safeAccount))
                        add(
                            when (ef.reversible) {
                                true -> copy.effectReversible
                                false -> copy.effectIrreversible
                                null -> copy.effectReversibleUnknown
                            },
                        )
                        val safeUnreadable =
                            ef.unreadable.mapNotNull {
                                sanitizeApprovalFreeText(it).trimApprovalSpaces().takeIf(String::isNotEmpty)
                            }
                        if (safeUnreadable.isNotEmpty()) {
                            val head = safeUnreadable.take(4).joinToString(copy.listSep) { it.take(80) }
                            val more = ef.unreadableTruncated
                            val tail =
                                if (safeUnreadable.size > 4 || more) {
                                    copy.andMoreCount(safeUnreadable.size, more)
                                } else {
                                    ""
                                }
                            add(copy.effectUnreadable("$head$tail"))
                        } else if (ef.unreadableTruncated) {
                            add(copy.effectUnreadableTruncated)
                        }
                    }.joinToString(" · ")
                add(ApprovalReviewFact(copy.impactLabel, detail))
            }
            when {
                part.jobsUnavailable -> {
                    add(ApprovalReviewFact(copy.relatedJobsLabel, copy.jobsUnavailable))
                }
                part.jobs.isNotEmpty() -> {
                    val preview =
                        part.jobs
                            .take(3)
                            .joinToString(copy.listSep) { job ->
                                val label =
                                    listOf(
                                        sanitizeApprovalFreeText(job.name).trimApprovalSpaces().take(40),
                                        sanitizeApprovalFreeText(job.summary).trimApprovalSpaces().take(60),
                                    ).filter { !it.isApprovalVisuallyBlank() }
                                        .joinToString(copy.colon)
                                        .ifBlank { copy.jobFallbackName }
                                "#${job.index} $label"
                            }
                    val more = if (part.jobs.size > 3) copy.jobsMore(part.jobs.size) else ""
                    add(ApprovalReviewFact(copy.relatedJobsLabel, "$preview$more"))
                }
            }
            part.ruleProposal?.let { prop ->
                add(ApprovalReviewFact(copy.ruleSuggestionLabel, copy.ruleProposal(prop.patternKeys.size)))
            }
        }

    val descDisplay =
        if (part.edit == null && !part.editUnavailable) {
            formatDescription(part.description)
        } else {
            null
        }
    val rawSummary =
        when {
            part.edit != null -> editSafeSummary(part)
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
            val locale = LocalHermesLocale.current
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                DeviceBadge(p, target, locale = locale)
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
    val copy = rememberApprovalUiCopy()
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
                    text = if (showDetail) copy.hideOriginal else copy.viewOriginal,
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
    val copy = rememberApprovalUiCopy()
    val stackVertically = LocalDensity.current.fontScale >= 1.25f || compact

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        facts.forEach { fact ->
            val valueStyle = if (fact.monospace) HermesCodeTextStyle else typography.bodySmall
            val valueColor =
                if (fact.value == copy.unspecified ||
                    fact.value == copy.unspecifiedIncomplete ||
                    fact.value == APPROVAL_UNSPECIFIED ||
                    fact.value.startsWith("$APPROVAL_UNSPECIFIED（")
                ) {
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
                            text = "${fact.label}${copy.colon}",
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
                            text = if (showDetail) copy.hideOriginal else copy.viewOriginal,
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
            val copy = rememberApprovalUiCopy()
            HermesButton(
                text = if (expanded) copy.collapseFullAction else copy.expandFullAction,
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
    onceLabel: String = rememberApprovalUiCopy().allowOnce,
    onceEnabled: Boolean = true,
    onDeny: () -> Unit,
    onOnce: () -> Unit,
) {
    val semantic = LocalHermesSemanticColors.current
    val haptic = LocalHapticFeedback.current
    val fontScale = LocalDensity.current.fontScale
    val copy = rememberApprovalUiCopy()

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
                            text = copy.deny,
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
                            text = copy.deny,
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
    val copy = rememberApprovalUiCopy()
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (showReasonToggle) {
            HermesButton(
                text = copy.addDenialReason,
                style = HermesButtonStyle.Text,
                onClick = onShowReason,
            )
        }
        if (expansionVisibility.showMoreToggle) {
            HermesButton(
                text = copy.moreOptions,
                style = HermesButtonStyle.Text,
                modifier = Modifier.testTag("approval-more-options"),
                onClick = onShowLongerOptions,
            )
        }
        if (expansionVisibility.showSession) {
            HermesButton(
                text = copy.allowForSession,
                style = HermesButtonStyle.Text,
                onClick = { onExpandScope(ApprovalExpansionScope.Session) },
            )
        }
        if (expansionVisibility.showAlways) {
            HermesButton(
                text = copy.alwaysAllow,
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
    val copy = rememberApprovalUiCopy()
    val isPermanent = scope == ApprovalExpansionScope.Always
    val panelShape = RoundedCornerShape(16.dp)
    val containerColor = if (isPermanent) semantic.dangerContainer else semantic.warningContainer
    val onContainerColor = if (isPermanent) semantic.onDangerContainer else semantic.onWarningContainer
    val accentBorder = if (isPermanent) semantic.danger else semantic.warning

    val scopeFact =
        remember(isPermanent, copy) {
            ApprovalReviewFact(
                label = copy.confirmScopeLabel,
                value = if (isPermanent) copy.confirmScopeAlways else copy.confirmScopeSession,
            )
        }
    val secondaryFacts =
        remember(part, model, copy) {
            buildList {
                addAll(model.contextFacts)
                part.toolName?.takeIf(String::isNotBlank)?.let {
                    add(ApprovalReviewFact(copy.toolLabel, redactApprovalCredentials(it), monospace = true))
                }
                part.access?.takeIf(String::isNotBlank)?.let { access ->
                    val label =
                        when (access.lowercase()) {
                            "read" -> copy.accessReadOnly
                            "read_write" -> copy.accessReadWrite
                            else -> redactApprovalCredentials(access)
                        }
                    add(ApprovalReviewFact(copy.accessLabel, label))
                }
                part.risk?.takeIf(String::isNotBlank)?.let {
                    add(ApprovalReviewFact(copy.riskLabel, redactApprovalCredentials(it)))
                }
                addAll(model.scopeFacts)
            }
        }
    val headingText = if (isPermanent) copy.confirmHeadingAlways else copy.confirmHeadingSession
    val impactText = if (isPermanent) copy.confirmImpactAlways else copy.confirmImpactSession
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
                text = copy.confirmDetailsHeader,
                color = scheme.onSurfaceVariant,
                style = typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
            )
            ApprovalFactList(facts = listOf(scopeFact), compact = compact)
            if (model.commandText.isNotBlank()) {
                ApprovalCommandPreview(
                    label = copy.confirmCommandLabel,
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
        val confirmLabel = if (isPermanent) copy.confirmAlwaysAllow else copy.allowForSession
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
                    text = copy.cancel,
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
                    text = copy.cancel,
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
    val copy = rememberApprovalUiCopy()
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
                text = copy.jobsChecklistHeader(selectedCount, jobs.size),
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
                Text(copy.selectAll)
            }
            TextButton(
                enabled = enabled && selectedCount > 0,
                onClick = onClearAll,
                modifier = Modifier.testTag("approval-jobs-clear-all"),
            ) {
                Text(copy.clearAll)
            }
        }
        jobs.forEach { job ->
            val checked = job.index in selectedIndices
            val cleanName =
                sanitizeApprovalFreeText(job.name)
                    .trimApprovalSpaces()
                    .ifBlank { copy.untitledJob }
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
    val locale = LocalHermesLocale.current
    val localizedResources = rememberLocalizedApprovalResources(locale)
    val copy = remember(localizedResources) { approvalUiCopy(localizedResources) }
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
                text = formatResolvedApprovalDividerText(resolved, locale),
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
    val reviewModel =
        remember(part, target, reviewContext, localizedResources) {
            buildApprovalReviewModel(part, target, reviewContext, localizedResources)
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
    val onceLabel = if (showJobsChecklist) copy.allowSelected(validInclude.size) else copy.allowOnce
    val hasDeny = "deny" in part.choices
    val canExpand = part.canExpandScope() && !editBlocked && part.edit == null
    val hasSession = allowSession && canExpand && "session" in part.choices
    val hasAlways = allowPermanent && part.allowPermanent && canExpand && "always" in part.choices
    val enabled = available && !busy && !blocked && !expired
    var showReasonInput by remember(part) { mutableStateOf(false) }
    var denialReason by remember(part) { mutableStateOf("") }
    val denialIssue = remember(denialReason, locale) { denialReason.trim().denialReasonIssue(locale) }
    var confirming by remember(part, enabled, hasSession, hasAlways, progressiveLongerApproval) {
        mutableStateOf<ApprovalExpansionScope?>(null)
    }
    var longerOptionsExpanded by remember(part, enabled, hasSession, hasAlways, progressiveLongerApproval) {
        mutableStateOf(false)
    }
    val sandboxBadges = remember(part, locale) { formatApprovalSandboxBadges(part, locale) }

    fun submitDecision(
        choice: String,
        reason: String? = null,
    ) {
        if (!enabled || expired) return
        keyboard?.hide()
        val cleanReason = if (choice == "deny") reason.checkedDenialReason(locale) else null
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
                    text = copy.editUnavailable,
                    color = semantic.danger,
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            }
            reviewModel.commandText.isNotBlank() -> {
                ApprovalCommandPreview(
                    label = copy.pendingActionLabel,
                    command = reviewModel.commandText,
                    compact = compact,
                    testTag = "approval-command-preview",
                    embedded = true,
                )
            }
            reviewModel.missingAction -> {
                Text(
                    text = copy.missingActionText,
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
        val factsToDisplay = if (showJobsChecklist) rawFacts.filterNot { it.label == copy.relatedJobsLabel } else rawFacts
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
                busy -> copy.statusSubmitting
                expired -> copy.statusExpired
                part.jobsUnavailable -> copy.statusJobsUnavailable
                hasBlankTargetJob -> copy.statusBlankTargetJob
                hasJobs && onSubmitWithInclude == null -> copy.statusJobsChecklistUnsupported
                showJobsChecklist && validInclude.isEmpty() -> copy.statusJobsNoneSelected
                !feedback.isNullOrBlank() -> feedback
                !available -> copy.statusUnavailable
                blocked -> copy.statusBlocked
                !canExpand && ("session" in part.choices || "always" in part.choices) && part.edit == null && !part.editUnavailable ->
                    copy.statusExpansionBlocked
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
                locale = locale,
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
