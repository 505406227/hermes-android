package app.hermes.android

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.graphics.Rect
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import app.hermes.android.designsystem.HermesBubbleState
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/** Full answer text with whitespace trimmed; never truncates long replies. */
internal fun normalizeBubbleReply(raw: String?): String? = raw?.trim()?.ifEmpty { null }

/** Shared single-flight dispatch gate for both inline bubble reply and SessionReplyActivity. */
internal fun canDispatchBubbleReply(
    authorized: Boolean,
    sending: Boolean,
    hasRecovery: Boolean,
    expected: ComposerAction?,
    current: ComposerAction?,
    expectedTurn: LiveTurn?,
    currentTurn: LiveTurn?,
    text: String,
): Boolean =
    authorized &&
        !sending &&
        !hasRecovery &&
        expected != null &&
        expected == current &&
        expectedTurn === currentTurn &&
        text.isNotBlank() &&
        blockedCommandNotice(text) == null

/** Verifies the dispatched approval/clarify matches the exact rendered turn and prompt instance. */
internal fun matchesShownBubblePrompt(
    expectedTurn: LiveTurn?,
    currentTurn: LiveTurn?,
    expectedPrompt: Part?,
    currentPrompt: Part?,
): Boolean = expectedTurn != null && expectedTurn === currentTurn && expectedPrompt != null && expectedPrompt === currentPrompt

private val bidiAndControlRegex =
    Regex(
        "[" +
            "\u034F\u061C\u00AD\u115F\u1160\u17B4\u17B5\u180E\u2800" +
            "\u200B\u200E\u200F\u2028\u2029\u202A-\u202E" +
            "\u2060-\u2064\u2066-\u206F\u3164\uFEFF\uFFA0" +
            "\u0000-\u0008\u000B-\u000D\u000E-\u001F\u007F-\u009F" +
            "]",
    )

private val singleLineBreakRegex = Regex("""[\r\n\t\u000B\u000C\u0085\u2028\u2029]+""")

private val multilineBreakRegex = Regex("""\r\n|[\r\u000B\u000C\u0085\u2028\u2029]""")

private val unicodeSpaceRegex = Regex("""[\u00A0\u1680\u2000-\u200A\u202F\u205F\u3000]""")

private val multiSpaceRegex = Regex("""\s+""")

private fun isCheckInvisibleCodePoint(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT.toInt() ||
        cp == 0x2065 ||
        cp in 0xFE00..0xFE0F ||
        cp in 0xE0000..0xE007F ||
        cp in 0xE0100..0xE01EF

private fun stripCheckInvisibleCodePoints(raw: String): String {
    var i = 0
    var found = false
    while (i < raw.length) {
        val cp = raw.codePointAt(i)
        if (isCheckInvisibleCodePoint(cp)) {
            found = true
            break
        }
        i += Character.charCount(cp)
    }
    if (!found) return raw
    return buildString(raw.length) {
        var idx = 0
        while (idx < raw.length) {
            val cp = raw.codePointAt(idx)
            val step = Character.charCount(cp)
            if (!isCheckInvisibleCodePoint(cp)) append(raw, idx, idx + step)
            idx += step
        }
    }
}

private fun trimBubbleSpaces(raw: String): String = raw.trim { it.isWhitespace() || Character.isSpaceChar(it) }

internal fun sanitizeBubbleApprovalText(raw: String): String = raw.replace(multilineBreakRegex, "\n").replace(bidiAndControlRegex, "")

internal fun normalizeBubbleCheckText(raw: String): String =
    stripCheckInvisibleCodePoints(sanitizeBubbleApprovalText(raw)).replace(unicodeSpaceRegex, " ")

internal fun isBubbleVisuallyBlank(raw: String): Boolean = normalizeBubbleCheckText(raw).isBlank()

internal fun isConcreteApprovalTarget(value: String): Boolean {
    val normalized = trimBubbleSpaces(normalizeBubbleCheckText(value))
    if (normalized.isEmpty()) return false
    return hasConcreteApprovalText(normalized)
}

private fun sanitizeSingleLineMeta(raw: String): String = trimBubbleSpaces(normalizeBubbleCheckText(raw.replace(singleLineBreakRegex, " ")))

private fun sanitizeAndRedactMeta(raw: String): String = sanitizeSingleLineMeta(redactApprovalCredentialsAndAddresses(raw))

private fun sanitizeAndRedactMetaStructured(raw: String): RedactedText {
    val redacted = redactApprovalCredentialsAndAddressesStructured(raw)
    return RedactedText(
        value = sanitizeSingleLineMeta(redacted.value),
        hasConcreteContent = redacted.hasConcreteContent,
    )
}

private fun sanitizeAndRedactMultilineStructured(raw: String): RedactedText {
    val redacted = redactApprovalCredentialsAndAddressesStructured(raw)
    return RedactedText(
        value = trimBubbleSpaces(sanitizeBubbleApprovalText(redacted.value)),
        hasConcreteContent = redacted.hasConcreteContent,
    )
}

private fun sanitizeAndRedactHostStructured(raw: String): RedactedText {
    val redacted = sanitizeApprovalHostStructured(raw)
    val value = sanitizeSingleLineMeta(redacted.value)
    if (isBubbleVisuallyBlank(value)) return RedactedText("", hasConcreteContent = false)
    return RedactedText(value = value, hasConcreteContent = redacted.hasConcreteContent)
}

private fun approvalHasOversizedField(prompt: Part.Approval): Boolean =
    listOf(prompt.path, prompt.host, prompt.access, prompt.risk, prompt.toolName, prompt.runsOn, prompt.why)
        .any { it == APPROVAL_OVERSIZED_PLACEHOLDER } ||
        prompt.boundary
            ?.mounts
            ?.paths
            ?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
        prompt.effect?.account == APPROVAL_OVERSIZED_PLACEHOLDER ||
        prompt.effect?.recipients?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
        prompt.effect?.unreadable?.any { it == APPROVAL_OVERSIZED_PLACEHOLDER } == true ||
        prompt.jobs.any { it.name == APPROVAL_OVERSIZED_PLACEHOLDER || it.summary == APPROVAL_OVERSIZED_PLACEHOLDER }

private fun sanitizeBubbleMountPaths(paths: List<String>): List<String> =
    paths.mapNotNull {
        sanitizeSingleLineMeta(sanitizeApprovalFreeText(it)).takeIf { s -> !isBubbleVisuallyBlank(s) }
    }

internal fun approvalRequiresFullReview(prompt: Part.Approval): Boolean =
    prompt.edit != null ||
        prompt.editUnavailable ||
        prompt.jobs.isNotEmpty() ||
        prompt.jobsUnavailable ||
        prompt.boundary?.mounts?.hostAccess == true ||
        prompt.boundary?.mounts?.scope == "host" ||
        prompt.boundary?.mounts?.scope == "device" ||
        prompt.boundary?.mounts?.scope == "unknown" ||
        prompt.boundary?.mounts?.let { mounts ->
            mounts.scope == "listed" &&
                (
                    mounts.pathsTruncated ||
                        sanitizeBubbleMountPaths(mounts.paths).let { safe -> safe.size > 2 || safe.any { it.length > 60 } }
                )
        } == true ||
        prompt.boundary?.availability == "unavailable" ||
        prompt.boundary?.availability == "unknown" ||
        prompt.boundary?.network?.policy == "unrestricted" ||
        prompt.boundary?.network?.policy == "unknown" ||
        prompt.effect != null ||
        approvalHasOversizedField(prompt)

internal fun approvalHasIdentifyingTarget(prompt: Part.Approval): Boolean {
    if (approvalRequiresFullReview(prompt)) return false
    val cleanCommand = sanitizeAndRedactMultilineStructured(prompt.command)
    val cleanPath = prompt.path?.let(::sanitizeAndRedactMetaStructured)
    val cleanHost = prompt.host?.let(::sanitizeAndRedactHostStructured)
    return cleanCommand.hasConcreteContent ||
        cleanPath?.hasConcreteContent == true ||
        cleanHost?.hasConcreteContent == true
}

internal fun buildBubbleDirectApproval(
    prompt: Part.Approval,
    contract: NativeChatContract?,
    canAnswer: Boolean = true,
    resources: Resources,
    locale: HermesLocale = HermesLocale.ZH_CN,
): BubbleDirectApproval {
    val copy = approvalUiCopy(resources)
    val isEdit = prompt.edit != null || prompt.editUnavailable
    val requiresFullReview = approvalRequiresFullReview(prompt)
    val cleanToolName = prompt.toolName?.let(::sanitizeAndRedactMeta).orEmpty()
    val redactedCommand = sanitizeAndRedactMultilineStructured(prompt.command)
    val cleanCommand = redactedCommand.value
    val redactedPath = prompt.path?.let(::sanitizeAndRedactMetaStructured)
    val cleanPath = redactedPath?.value.orEmpty()
    val cleanAccess = prompt.access?.let(::sanitizeAndRedactMeta).orEmpty()
    val redactedHost = prompt.host?.let(::sanitizeAndRedactHostStructured)
    val cleanHost = redactedHost?.value.orEmpty()
    val cleanRisk = prompt.risk?.let(::sanitizeAndRedactMeta).orEmpty()
    val cleanDevice =
        prompt.device
            ?.label(resources)
            ?.let(::sanitizeAndRedactMeta)
            ?.takeIf { !isBubbleVisuallyBlank(it) }
    val cleanDescription =
        trimBubbleSpaces(
            sanitizeBubbleApprovalText(
                formatApprovalDescription(prompt.description, resources).summary,
            ),
        )
    val cleanRunsOn =
        formatApprovalRunsOn(prompt.runsOn, resources)
            ?.let(::sanitizeSingleLineMeta)
            .orEmpty()
    val cleanWhy =
        prompt.why
            ?.let(::sanitizeApprovalFreeText)
            ?.let(::sanitizeSingleLineMeta)
            .orEmpty()
    val boundaryLine =
        prompt.boundary?.let { b ->
            val hostLabel =
                when (b.host) {
                    "tool_host" -> copy.boundaryToolHost
                    "device" -> copy.boundaryDevice
                    else -> sanitizeSingleLineMeta(sanitizeApprovalFreeText(b.host))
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
                                val safePaths = sanitizeBubbleMountPaths(b.mounts.paths).map { it.take(60) }
                                if (safePaths.isNotEmpty()) {
                                    val head = safePaths.take(2).joinToString(copy.listSep)
                                    val more = b.mounts.pathsTruncated
                                    val tail =
                                        if (safePaths.size > 2 || more) {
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
            "$hostLabel · $availLabel · $mountLabel · $netLabel"
        }
    val effectLine =
        prompt.effect?.let { ef ->
            val act =
                when (ef.action) {
                    "send" -> copy.effectSend
                    "draft" -> copy.effectDraft
                    "delete" -> copy.effectDelete
                    else -> sanitizeSingleLineMeta(sanitizeApprovalFreeText(ef.action))
                }
            val detail =
                buildList {
                    add(act)
                    val safeRecips =
                        ef.recipients.mapNotNull {
                            sanitizeAndRedactHostStructured(it).value.takeIf { s -> !isBubbleVisuallyBlank(s) }
                        }
                    if (safeRecips.isNotEmpty()) {
                        val head = safeRecips.take(2).joinToString(copy.listSep) { it.take(60) }
                        val more = ef.recipientsTruncated
                        val tail =
                            if (safeRecips.size > 2 || more) {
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
                    val accountText =
                        ef.account
                            ?.let(::sanitizeAndRedactHostStructured)
                            ?.value
                            ?.takeIf { it.isNotEmpty() }
                            ?.take(60)
                            ?: copy.unknown
                    add(copy.effectAccount(accountText))
                    add(
                        when (ef.reversible) {
                            true -> copy.effectReversible
                            false -> copy.effectIrreversible
                            null -> copy.effectReversibleUnknown
                        },
                    )
                    val safeUnreadable =
                        ef.unreadable.mapNotNull {
                            sanitizeSingleLineMeta(sanitizeApprovalFreeText(it)).takeIf { s -> !isBubbleVisuallyBlank(s) }
                        }
                    if (safeUnreadable.isNotEmpty()) {
                        val head = safeUnreadable.take(2).joinToString(copy.listSep) { it.take(60) }
                        val more = ef.unreadableTruncated
                        val tail =
                            if (safeUnreadable.size > 2 || more) {
                                copy.andMoreCount(safeUnreadable.size, more)
                            } else {
                                ""
                            }
                        add(copy.effectUnreadable("$head$tail"))
                    } else if (ef.unreadableTruncated) {
                        add(copy.effectUnreadableTruncated)
                    }
                }.joinToString(" · ")
            detail
        }
    val jobsLine =
        when {
            prompt.jobsUnavailable -> copy.jobsUnavailable
            prompt.jobs.isNotEmpty() -> {
                val head =
                    prompt.jobs
                        .take(2)
                        .joinToString(copy.listSep) { job ->
                            val label =
                                listOf(
                                    sanitizeSingleLineMeta(sanitizeApprovalFreeText(job.name)).take(32),
                                    sanitizeSingleLineMeta(sanitizeApprovalFreeText(job.summary)).take(48),
                                ).filter(String::isNotBlank)
                                    .joinToString(copy.colon)
                                    .ifBlank { copy.jobFallbackName }
                            "#${job.index} $label"
                        }
                val tail = if (prompt.jobs.size > 2) copy.jobsMoreBubble(prompt.jobs.size) else ""
                "$head$tail"
            }
            else -> null
        }
    val ruleProposalLine = prompt.ruleProposal?.let { copy.ruleProposal(it.patternKeys.size) }
    val sep = copy.kvSep
    val lines =
        buildList {
            if (isEdit) {
                add(sanitizeAndRedactMeta(buildEditApprovalSafeSummary(prompt.edit, prompt.editUnavailable, resources)))
                cleanDevice?.let { add("${copy.bubbleDeviceLabel}$sep$it") }
                if (cleanRisk.isNotEmpty()) add("${copy.riskLabel}$sep$cleanRisk")
            } else {
                if (cleanToolName.isNotEmpty() && cleanToolName != cleanCommand.trim()) {
                    add("${copy.toolLabel}$sep$cleanToolName")
                }
                if (!isBubbleVisuallyBlank(cleanCommand)) {
                    add("${copy.bubbleCommandLabel}$sep${cleanCommand.replace("\n", "\n  ")}")
                }
                if (cleanPath.isNotEmpty()) add("${copy.pathLabel}$sep$cleanPath")
                if (cleanAccess.isNotEmpty()) add("${copy.accessLabel}$sep$cleanAccess")
                if (cleanHost.isNotEmpty()) add("${copy.bubbleHostLabel}$sep$cleanHost")
                cleanDevice?.let { add("${copy.bubbleDeviceLabel}$sep$it") }
                if (cleanRisk.isNotEmpty()) add("${copy.riskLabel}$sep$cleanRisk")
                if (!isBubbleVisuallyBlank(cleanDescription) && cleanDescription.trim() != cleanCommand.trim()) {
                    add("${copy.bubbleDescriptionLabel}$sep${cleanDescription.replace("\n", "\n  ")}")
                }
            }
            if (cleanRunsOn.isNotEmpty()) add("${copy.runsOnLabel}$sep$cleanRunsOn")
            boundaryLine?.let { add("${copy.executionBoundaryLabel}$sep$it") }
            if (cleanWhy.isNotEmpty()) {
                val formatted = formatApprovalWhyReason(cleanWhy, resources)
                if (formatted != null) {
                    add("${copy.whyLabel}$sep${formatted.shortSummary}")
                }
            }
            effectLine?.let { add("${copy.impactLabel}$sep$it") }
            jobsLine?.let { add("${copy.relatedJobsLabel}$sep$it") }
            ruleProposalLine?.let { add("${copy.ruleSuggestionLabel}$sep$it") }
        }
    val hasTargetContext =
        !isEdit &&
            (
                redactedCommand.hasConcreteContent ||
                    redactedPath?.hasConcreteContent == true ||
                    redactedHost?.hasConcreteContent == true
            )
    val sanitizedSummary = lines.joinToString("\n").trim()
    val finalSummary = sanitizedSummary.ifEmpty { copy.bubbleFallbackConfirm }
    val canRespondNow = canAnswer && contract != null
    val canInline =
        canRespondNow &&
            !requiresFullReview &&
            hasTargetContext &&
            !isBubbleVisuallyBlank(sanitizedSummary) &&
            "once" in prompt.choices &&
            prompt.canRespond("once", contract)
    val canDeny = canRespondNow && "deny" in prompt.choices && prompt.canRespond("deny", contract)
    return BubbleDirectApproval(
        requestId = prompt.requestId,
        summary = finalSummary,
        canApproveInline = canInline,
        allowChoice = "once",
        canDenyInline = canDeny,
        isEditPreview = isEdit,
        locale = locale,
    )
}

internal fun buildBubbleDirectClarify(prompt: Part.Clarify): BubbleDirectClarify? {
    if (prompt.batch || prompt.questions.size != 1) return null
    val q = prompt.questions.single()
    if (q.multiSelect || q.choices.isEmpty()) return null
    // Fail closed if any choice is blank/invisible-only so we never silently alter the option set.
    if (q.choices.any(::isBubbleVisuallyBlank)) return null
    val displayOptions = mutableListOf<String>()
    val collisionKeys = mutableSetOf<String>()
    val displayKeys = mutableSetOf<String>()
    for (raw in q.choices) {
        val normalized = sanitizeSingleLineMeta(raw)
        val rawRecommended = raw.trim { it <= ' ' }.endsWith(CLARIFY_RECOMMENDED_LABEL)
        val normalizedRecommended = normalized.endsWith(CLARIFY_RECOMMENDED_LABEL)
        if (normalizedRecommended != rawRecommended) return null
        val value = trimBubbleSpaces(normalized.clarifyChoiceValue())
        val collisionKey = value.replace(unicodeSpaceRegex, " ").replace(multiSpaceRegex, " ").trim()
        val displayLabel = if (normalizedRecommended) "$value（推荐）" else value
        val displayKey = displayLabel.replace(unicodeSpaceRegex, " ").replace(multiSpaceRegex, " ").trim()
        if (isBubbleVisuallyBlank(value) ||
            collisionKey.isEmpty() ||
            !collisionKeys.add(collisionKey) ||
            !displayKeys.add(displayKey)
        ) {
            return null
        }
        displayOptions += displayLabel
    }
    return BubbleDirectClarify(
        requestId = prompt.requestId,
        questionId = q.qid,
        question = sanitizeSingleLineMeta(q.question).takeIf { !isBubbleVisuallyBlank(it) } ?: "请选择一项",
        options = displayOptions,
        rawOptions = q.choices,
    )
}

internal data class BubblePausedScopeResolution(
    val scopeLabel: String?,
    val allowDirectControls: Boolean,
)

internal fun resolveBubblePausedScope(
    guideProfile: String?,
    guideDisplayName: String?,
    currentChatProfile: String?,
    guideAccountIdentity: String?,
    currentAccountIdentity: String?,
    guideOriginLabel: String?,
): BubblePausedScopeResolution {
    val targetProfile = guideProfile?.trim()?.takeIf(String::isNotEmpty)
    val chatProfile = currentChatProfile?.trim()?.takeIf(String::isNotEmpty)
    val guideAccount = guideAccountIdentity?.trim()?.takeIf(String::isNotEmpty)
    val currentAccount = currentAccountIdentity?.trim()?.takeIf(String::isNotEmpty)
    val origin = guideOriginLabel?.trim()?.takeIf(String::isNotEmpty)
    val scopeLabel =
        resolvePausedBarScopeLabel(
            guideProfile = guideProfile,
            guideDisplayName = guideDisplayName,
            currentChatProfile = currentChatProfile,
            guideAccountIdentity = guideAccountIdentity,
            currentAccountIdentity = currentAccountIdentity,
            guideOriginLabel = guideOriginLabel,
        )
    val accountMatches = guideAccount != null && currentAccount != null && guideAccount == currentAccount
    val botMatches = targetProfile != null && chatProfile != null && targetProfile == chatProfile
    val sameTarget = accountMatches && botMatches
    val crossTargetIdentifiable =
        !sameTarget &&
            scopeLabel != null &&
            (accountMatches || origin != null)
    return BubblePausedScopeResolution(
        scopeLabel = scopeLabel,
        allowDirectControls = sameTarget || crossTargetIdentifiable,
    )
}

internal data class ClarifyNoticeState(
    val notice: String?,
    val isError: Boolean,
)

internal fun resolveClarifyBubbleNotice(
    awaiting: Boolean,
    awaitingUnverified: Boolean,
    promptFeedback: String?,
    draftFailure: String?,
): ClarifyNoticeState {
    val clarifyNotice = if (awaitingUnverified) "提交结果待核实" else promptFeedback
    val shown = clarifyNotice ?: draftFailure
    val isError = !((awaiting || awaitingUnverified) && clarifyNotice != null)
    return ClarifyNoticeState(shown, isError)
}

internal fun resolveBubbleEmissionState(
    busy: Boolean,
    answer: String?,
    draftFailure: String?,
    hasRecoveryDraft: Boolean,
    pausedControl: BubblePhoneControlPaused?,
    appearance: HermesThemePackSpec,
    actionLabel: String?,
    actionEnabled: Boolean,
): BubblePresentation =
    when {
        pausedControl != null && answer == null ->
            BubblePresentation(
                text = "${pausedControl.heading}\n${pausedControl.reasonLabel}",
                state = HermesBubbleState.Reading,
                appearance = appearance,
                actionLabel = actionLabel,
                actionEnabled = actionEnabled,
                statusNotice = draftFailure,
                statusNoticeIsError = true,
                hasRecoveryDraft = hasRecoveryDraft,
                pausedControl = pausedControl,
            )
        pausedControl != null -> {
            val pauseSummary = "${pausedControl.heading} · ${pausedControl.reasonLabel}"
            val combinedNotice = if (draftFailure.isNullOrBlank()) pauseSummary else "$pauseSummary\n$draftFailure"
            BubblePresentation(
                text = answer.orEmpty(),
                state = if (busy) HermesBubbleState.Streaming else HermesBubbleState.Reading,
                appearance = appearance,
                actionLabel = actionLabel,
                actionEnabled = actionEnabled,
                statusNotice = combinedNotice,
                statusNoticeIsError = !draftFailure.isNullOrBlank(),
                hasRecoveryDraft = hasRecoveryDraft,
                pausedControl = pausedControl,
            )
        }
        busy && answer == null ->
            BubblePresentation(
                text = "",
                state = HermesBubbleState.Thinking,
                appearance = appearance,
                actionLabel = actionLabel,
                actionEnabled = actionEnabled,
                statusNotice = draftFailure,
                hasRecoveryDraft = hasRecoveryDraft,
            )
        else ->
            BubblePresentation(
                text = answer.orEmpty(),
                state = if (busy) HermesBubbleState.Streaming else HermesBubbleState.Reading,
                appearance = appearance,
                actionLabel = actionLabel,
                actionEnabled = actionEnabled,
                statusNotice = draftFailure,
                hasRecoveryDraft = hasRecoveryDraft,
            )
    }

internal fun hasActiveBubblePendingConfirmation(
    session: SessionState,
    turn: LiveTurn? = session.live,
): Boolean =
    turn != null &&
        !turn.finished &&
        !session.blocksPromptResponses(turn) &&
        turn.parts.any { it.pendingQuestionOrApproval() }

internal fun mergePausedAndPromptNotice(
    pausedControl: BubblePhoneControlPaused?,
    existingNotice: String?,
    existingIsError: Boolean,
): Pair<String?, Boolean> {
    if (pausedControl == null) return existingNotice to existingIsError
    val pauseSummary = "${pausedControl.heading} · ${pausedControl.reasonLabel}"
    return if (existingNotice.isNullOrBlank()) {
        pauseSummary to false
    } else {
        "$pauseSummary\n$existingNotice" to existingIsError
    }
}

internal fun buildBubbleEmission(
    busy: Boolean,
    answer: String?,
    currentAction: ComposerAction?,
    currentTurn: LiveTurn?,
    prompt: Part?,
    sendText: String?,
    sendEnabled: Boolean,
    promptFeedback: String?,
    awaiting: Boolean,
    awaitingUnverified: Boolean,
    promptBusy: Boolean,
    stopPending: Boolean,
    stopNotice: String?,
    contract: NativeChatContract?,
    canAnswerPrompt: Boolean,
    draftFailure: String?,
    hasRecoveryDraft: Boolean,
    locale: HermesLocale,
    appearance: HermesThemePackSpec,
    pausedControl: BubblePhoneControlPaused?,
    pausedToken: Any?,
    pausedEpoch: Long,
    resources: Resources,
): BubbleEmission {
    val allowPausedActions = pausedControl?.allowDirectControls == true
    val pausedActionId = if (allowPausedActions && pausedControl != null) pausedControl.actionId else 0L
    val resolvedPausedToken = if (allowPausedActions) pausedToken else null
    val resolvedPausedEpoch = if (allowPausedActions) pausedEpoch else 0L
    val turnActive = currentTurn != null && !currentTurn.finished
    val canAnswer = turnActive && !stopPending && canAnswerPrompt
    return when {
        prompt is Part.Approval && turnActive -> {
            val direct =
                buildBubbleDirectApproval(
                    prompt,
                    contract,
                    canAnswer = canAnswer,
                    resources = resources,
                    locale = locale,
                )
            val (notice, noticeIsError) =
                mergePausedAndPromptNotice(
                    pausedControl = pausedControl,
                    existingNotice = promptFeedback ?: draftFailure ?: stopNotice,
                    existingIsError = true,
                )
            BubbleEmission(
                presentation =
                    BubblePresentation(
                        text = direct.summary,
                        state = HermesBubbleState.Approval,
                        appearance = appearance,
                        actionLabel = sendText,
                        actionEnabled = sendEnabled,
                        statusNotice = notice,
                        statusNoticeIsError = noticeIsError,
                        hasRecoveryDraft = hasRecoveryDraft,
                        directApproval = direct,
                        pausedControl = pausedControl,
                        promptBusy = promptBusy,
                    ),
                action = currentAction,
                turn = currentTurn,
                approval = prompt,
                clarify = null,
                pausedActionId = pausedActionId,
                pausedToken = resolvedPausedToken,
                pausedEpoch = resolvedPausedEpoch,
            )
        }
        prompt is Part.Clarify && turnActive -> {
            val direct = if (canAnswer) buildBubbleDirectClarify(prompt) else null
            val text =
                direct?.question
                    ?: prompt.questions
                        .firstOrNull()
                        ?.question
                        ?.let(::sanitizeSingleLineMeta)
                        ?.takeIf { !isBubbleVisuallyBlank(it) }
                    ?: "请选择"
            val clarifyNoticeState =
                resolveClarifyBubbleNotice(
                    awaiting = awaiting,
                    awaitingUnverified = awaitingUnverified,
                    promptFeedback = promptFeedback,
                    draftFailure = draftFailure,
                )
            val (notice, noticeIsError) =
                mergePausedAndPromptNotice(
                    pausedControl = pausedControl,
                    existingNotice = clarifyNoticeState.notice ?: stopNotice,
                    existingIsError =
                        if (clarifyNoticeState.notice != null) {
                            clarifyNoticeState.isError
                        } else {
                            false
                        },
                )
            BubbleEmission(
                presentation =
                    BubblePresentation(
                        text = text,
                        state = HermesBubbleState.Clarify,
                        appearance = appearance,
                        actionLabel = sendText,
                        actionEnabled = sendEnabled,
                        statusNotice = notice,
                        statusNoticeIsError = noticeIsError,
                        hasRecoveryDraft = hasRecoveryDraft,
                        directClarify = direct,
                        pausedControl = pausedControl,
                        promptBusy = promptBusy,
                    ),
                action = currentAction,
                turn = currentTurn,
                approval = null,
                clarify = if (direct != null) prompt else null,
                pausedActionId = pausedActionId,
                pausedToken = resolvedPausedToken,
                pausedEpoch = resolvedPausedEpoch,
            )
        }
        else ->
            BubbleEmission(
                presentation =
                    resolveBubbleEmissionState(
                        busy = busy,
                        answer = answer,
                        draftFailure = draftFailure,
                        hasRecoveryDraft = hasRecoveryDraft,
                        pausedControl = pausedControl,
                        appearance = appearance,
                        actionLabel = sendText,
                        actionEnabled = sendEnabled,
                    ),
                action = currentAction,
                turn = currentTurn,
                approval = null,
                clarify = null,
                pausedActionId = pausedActionId,
                pausedToken = resolvedPausedToken,
                pausedEpoch = resolvedPausedEpoch,
            )
    }
}

private data class RawPausedGuideState(
    val token: Any,
    val epoch: Long,
    val heading: String,
    val reasonLabel: String,
    val resumeLabel: String,
    val stopLabel: String,
    val allowDirectControls: Boolean,
)

private data class BubbleSnapshot(
    val busy: Boolean,
    val answer: String?,
    val currentAction: ComposerAction?,
    val currentTurn: LiveTurn?,
    val prompt: Part?,
    val sendText: String?,
    val sendEnabled: Boolean,
    val promptFeedback: String?,
    val awaiting: Boolean,
    val awaitingUnverified: Boolean,
    val promptBusy: Boolean,
    val stopPending: Boolean,
    val stopNotice: String?,
    val contract: NativeChatContract?,
    val canAnswerPrompt: Boolean,
    val draftFailure: String?,
    val hasRecoveryDraft: Boolean,
    val locale: HermesLocale,
    val appearance: HermesThemePackSpec,
    val paused: RawPausedGuideState?,
)

internal class BubbleEmission(
    val presentation: BubblePresentation,
    val action: ComposerAction?,
    val turn: LiveTurn?,
    val approval: Part.Approval?,
    val clarify: Part.Clarify?,
    val pausedActionId: Long = 0L,
    val pausedToken: Any? = null,
    val pausedEpoch: Long = 0L,
)

/** The original ChatState owns sending, receipt reconciliation, recovery and the reply stream. */
internal class SessionBubbleHost(
    private val activity: MainActivity,
    private val state: ChatState,
    val target: BubbleTarget,
    private val allowed: (SessionState) -> Boolean,
    private val deliver: suspend (SessionState, String) -> Boolean,
    private val visit: (SessionState) -> Unit,
    private val preference: () -> RunningInput = { RunningInput.Queue },
) {
    val draft = BubbleDraft()
    val session get() = target.session
    val action get() = session.bubbleAction(preference())
    val appearance get() = activity.visibleAppearance()
    val pendingConfirmation get() = hasActiveBubblePendingConfirmation(session)
    val canUseInlineReply: Boolean
        get() = overlay?.canInlineReply == true && overlay?.isAccessibilityOverlay == false
    private val auth = state.authGeneration
    private val app = activity.applicationContext
    private val screenLock = app.getSystemService(KeyguardManager::class.java)
    private val appOps by lazy { app.getSystemService(AppOpsManager::class.java) }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var opListener: AppOpsManager.OnOpChangedListener? = null
    private var overlay: GuideBubble? = null
    private var watcher: Job? = null
    private var localeWatcher: Job? = null
    private var bubbleLocale by mutableStateOf(activity.localeManager.effectiveLocale.value)
    private var registered = false
    private var editor by mutableStateOf<String?>(null)
    private val promptVisit = PromptVisit()
    private var shownInlineAction: ComposerAction? = null
    private var shownInlineTurn: LiveTurn? = null
    private var shownPromptTurn: LiveTurn? = null
    private var shownApproval: Part.Approval? = null
    private var shownClarify: Part.Clarify? = null
    private var shownPausedActionId = 0L
    private var shownPausedToken: Any? = null
    private var shownPausedEpoch: Long = 0L
    private var nextPauseActionId = 0L
    private var assignedPauseToken: Any? = null
    private var assignedPauseEpoch = 0L
    private var assignedPauseActionId = 0L
    private val lockReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context?,
                intent: Intent?,
            ) = close()
        }

    fun isAvailable(): Boolean = available()

    private fun retainsTarget(): Boolean {
        if (!state.logged || state.authGeneration != auth) return false
        val candidate = state.sessions[session.key] ?: state.composer.takeIf { it === session }
        return target.matches(candidate) && allowed(session)
    }

    private fun available(): Boolean = canPresent() && retainsTarget()

    private fun promptPresentation() =
        promptVisit.capture { current === this && editor == null && overlay?.inlineEditorOpen == false && canPresent() }

    private fun canPresent(): Boolean {
        if (activity.isDestroyed ||
            activity.isFinishing ||
            screenLock.isDeviceLocked ||
            screenLock.isKeyguardLocked
        ) {
            return false
        }
        val activeOverlay = overlay
        if (activeOverlay != null) {
            if (!activeOverlay.isAccessibilityOverlay && !Settings.canDrawOverlays(app)) return false
            if (activeOverlay.isAccessibilityOverlay && PhoneAssistService.active == null) return false
        }
        return true
    }

    fun attach() {
        if (!available()) return
        current?.close()
        state.bubbleDraftFor(session)?.let(draft::bind)
        current = this
        val context = PhoneAssistService.active ?: app
        val inlineAllowed = context !is android.accessibilityservice.AccessibilityService
        val view =
            GuideBubble(
                context = context,
                close = ::close,
                write = { edit(autoVoice = false) },
                appearance = appearance,
                inlineReplySupported = inlineAllowed,
                openSession = ::openFromBubble,
                onInlineSend = { text, onResult ->
                    submitInlineReply(text, shownInlineAction, shownInlineTurn, onResult)
                },
                draftText = { draft.text },
                onDraftChange = { next ->
                    if (current === this@SessionBubbleHost && available() && draft.recovery == null && !draft.sending) {
                        draft.text = next
                    }
                },
                hasRecoveryDraft = { draft.recovery != null },
                onRequestVoiceSheet = { edit(autoVoice = true) },
                onApproveChoice = ::answerApprovalFromBubble,
                onClarifyOption = ::answerClarifyFromBubble,
                onResumePhoneControl = ::resumePhoneControlFromBubble,
                onStopPhoneControl = ::stopPhoneControlFromBubble,
                canOpenInlineReply = { editor == null },
                onInlineEditorOpened = promptVisit::leave,
            )
        overlay = view
        if (runCatching {
                app.registerReceiver(
                    lockReceiver,
                    IntentFilter(Intent.ACTION_SCREEN_OFF),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                registered = true
                view.show()
            }.getOrDefault(false).not()
        ) {
            close()
            PhoneAssist.notice(activity, "请允许 Hermes 显示悬浮窗")
            return
        }
        if (!view.isAccessibilityOverlay) {
            val listener =
                AppOpsManager.OnOpChangedListener { op, packageName ->
                    if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW && packageName == app.packageName) {
                        mainHandler.post {
                            promptVisit.leave()
                            if (current === this@SessionBubbleHost && !available()) close()
                        }
                    }
                }
            runCatching {
                appOps?.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, app.packageName, listener)
                opListener = listener
            }
            if (!available()) {
                close()
                return
            }
        }
        if (current === this) visibleSessionKey = session.key
        localeWatcher?.cancel()
        bubbleLocale = activity.localeManager.effectiveLocale.value
        localeWatcher =
            state.appScope.launch {
                activity.localeManager.effectiveLocale.collect { next ->
                    bubbleLocale = next
                }
            }
        watcher =
            state.appScope.launch {
                try {
                    snapshotFlow {
                        if (current !== this@SessionBubbleHost || !available()) {
                            null
                        } else {
                            val currentTurn = session.live
                            val busy =
                                currentTurn?.finished == false ||
                                    draft.sending ||
                                    !session.queue.paused &&
                                    session.queue.entries.any { it.fromBubble }
                            val prompt =
                                if (currentTurn != null && !currentTurn.finished) {
                                    currentTurn.parts.lastOrNull { it.pendingQuestionOrApproval() }
                                } else {
                                    null
                                }
                            val answer = normalizeBubbleReply(session.bubbleAnswer())
                            val currentAction = action
                            val sendText =
                                currentAction?.let {
                                    if (draft.text.isLongBubbleText()) "${it.label}全文" else it.label
                                }
                            val sendEnabled = currentAction != null && !draft.sending && draft.recovery == null
                            val promptRequestId =
                                when (prompt) {
                                    is Part.Approval -> prompt.requestId
                                    is Part.Clarify -> prompt.requestId
                                    else -> null
                                }
                            val promptFeedback =
                                promptRequestId
                                    ?.let { currentTurn?.promptFeedback?.get(it) }
                                    ?.takeIf(String::isNotBlank)
                            val nativeStream = currentTurn?.native
                            val conn = nativeStream?.connection
                            val awaitingEntry = promptRequestId?.let { currentTurn?.awaitingClarify?.get(it) }
                            val awaiting =
                                promptRequestId != null &&
                                    prompt is Part.Clarify &&
                                    conn != null &&
                                    awaitingEntry === conn
                            val awaitingUnverified =
                                promptRequestId != null &&
                                    prompt is Part.Clarify &&
                                    awaitingEntry != null &&
                                    !awaiting
                            val promptBusy = promptRequestId != null && (session.approvalBusy != null || awaiting)
                            val stopPending = currentTurn != null && session.blocksPromptResponses(currentTurn)
                            val stopNotice = if (stopPending) session.feedback.pendingStop()?.text else null
                            val canAnswerPrompt =
                                conn != null &&
                                    nativeStream != null &&
                                    currentTurn != null &&
                                    !currentTurn.finished &&
                                    !stopPending &&
                                    when (prompt) {
                                        is Part.Approval -> nativeStream.canAnswer(prompt)
                                        is Part.Clarify -> nativeStream.canAnswer(prompt)
                                        else -> false
                                    }
                            val assistService = PhoneAssistService.active
                            val guideToken = assistService?.activeGuideToken
                            val guideEpoch = assistService?.guidePauseEpoch ?: 0L
                            val rawPaused =
                                if (assistService != null &&
                                    assistService.guiding &&
                                    assistService.guidePaused &&
                                    guideToken != null
                                ) {
                                    val localized = app.forHermesLocale(bubbleLocale).resources
                                    val guideSource = assistService.activeGuideSource
                                    val guideApi = guideSource?.account?.api
                                    val guideOriginLabel =
                                        when {
                                            guideApi == null -> null
                                            guideApi.phone != null -> localized.getString(R.string.parity_top_this_phone)
                                            else -> sanitizeGuideOriginLabel(guideApi.origin.toString())
                                        }
                                    val scopeResolution =
                                        resolveBubblePausedScope(
                                            guideProfile = guideSource?.profile,
                                            guideDisplayName = guideSource?.displayName,
                                            currentChatProfile = session.botProfile,
                                            guideAccountIdentity =
                                                guideSource
                                                    ?.account
                                                    ?.storage
                                                    ?.identity,
                                            currentAccountIdentity =
                                                activity.dashboard.account
                                                    ?.storage
                                                    ?.identity,
                                            guideOriginLabel = guideOriginLabel,
                                        )
                                    val reason = assistService.guidePauseReason ?: GuidePauseReason.Manual
                                    val heading =
                                        if (scopeResolution.scopeLabel != null) {
                                            localized.getString(
                                                R.string.parity_phone_control_paused_banner,
                                                scopeResolution.scopeLabel,
                                            )
                                        } else {
                                            localized.getString(R.string.parity_phone_control_paused_title)
                                        }
                                    RawPausedGuideState(
                                        token = guideToken,
                                        epoch = guideEpoch,
                                        heading = heading,
                                        reasonLabel = localized.getString(reason.labelResId),
                                        resumeLabel = localized.getString(R.string.parity_phone_control_resume),
                                        stopLabel = localized.getString(R.string.parity_phone_control_stop),
                                        allowDirectControls = scopeResolution.allowDirectControls,
                                    )
                                } else {
                                    null
                                }
                            BubbleSnapshot(
                                busy = busy,
                                answer = answer,
                                currentAction = currentAction,
                                currentTurn = currentTurn,
                                prompt = prompt,
                                sendText = sendText,
                                sendEnabled = sendEnabled,
                                promptFeedback = promptFeedback,
                                awaiting = awaiting,
                                awaitingUnverified = awaitingUnverified,
                                promptBusy = promptBusy,
                                stopPending = stopPending,
                                stopNotice = stopNotice,
                                contract = conn?.contract,
                                canAnswerPrompt = canAnswerPrompt,
                                draftFailure = draft.failure,
                                hasRecoveryDraft = draft.recovery != null,
                                locale = bubbleLocale,
                                appearance = appearance,
                                paused = rawPaused,
                            )
                        }
                    }.collect { snap ->
                        if (snap == null) {
                            close()
                        } else {
                            val pausedActionId = resolvePauseActionId(snap.paused)
                            val pausedControl =
                                snap.paused?.let { raw ->
                                    BubblePhoneControlPaused(
                                        heading = raw.heading,
                                        reasonLabel = raw.reasonLabel,
                                        resumeLabel = raw.resumeLabel,
                                        stopLabel = raw.stopLabel,
                                        actionId = pausedActionId,
                                        allowDirectControls = raw.allowDirectControls,
                                    )
                                }
                            val emitted =
                                buildBubbleEmission(
                                    busy = snap.busy,
                                    answer = snap.answer,
                                    currentAction = snap.currentAction,
                                    currentTurn = snap.currentTurn,
                                    prompt = snap.prompt,
                                    sendText = snap.sendText,
                                    sendEnabled = snap.sendEnabled,
                                    promptFeedback = snap.promptFeedback,
                                    awaiting = snap.awaiting,
                                    awaitingUnverified = snap.awaitingUnverified,
                                    promptBusy = snap.promptBusy,
                                    stopPending = snap.stopPending,
                                    stopNotice = snap.stopNotice,
                                    contract = snap.contract,
                                    canAnswerPrompt = snap.canAnswerPrompt,
                                    draftFailure = snap.draftFailure,
                                    hasRecoveryDraft = snap.hasRecoveryDraft,
                                    locale = snap.locale,
                                    appearance = snap.appearance,
                                    pausedControl = pausedControl,
                                    pausedToken = snap.paused?.token,
                                    pausedEpoch = snap.paused?.epoch ?: 0L,
                                    resources = app.forHermesLocale(snap.locale).resources,
                                )
                            // Clear prior prompt refs before update() so a thrown update never leaves stale targets.
                            shownInlineAction = null
                            shownInlineTurn = null
                            shownPromptTurn = null
                            shownApproval = null
                            shownClarify = null
                            shownPausedActionId = 0L
                            shownPausedToken = null
                            shownPausedEpoch = 0L
                            view.update(emitted.presentation)
                            shownInlineAction = emitted.action
                            shownInlineTurn = emitted.turn
                            shownPromptTurn = emitted.turn
                            shownApproval = emitted.approval
                            shownClarify = emitted.clarify
                            shownPausedActionId = emitted.pausedActionId
                            shownPausedToken = emitted.pausedToken
                            shownPausedEpoch = emitted.pausedEpoch
                        }
                    }
                } finally {
                    close()
                }
            }
    }

    private fun edit(autoVoice: Boolean = false) {
        if (!available()) return close()
        if (current !== this) return
        if (editor != null) {
            openFromBubble()
            return
        }
        overlay?.releaseFocus()
        val ticket = UUID.randomUUID().toString()
        promptVisit.leave()
        editor = ticket
        runCatching {
            app.startActivity(
                Intent(app, SessionReplyActivity::class.java)
                    .putExtra(PHONE_ASSIST_TOKEN, ticket)
                    .putExtra(EXTRA_BUBBLE_AUTO_VOICE, autoVoice)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }.onFailure { editor = null }
    }

    private fun resolvePauseActionId(paused: RawPausedGuideState?): Long {
        if (paused == null) {
            assignedPauseToken = null
            assignedPauseEpoch = 0L
            assignedPauseActionId = 0L
            return 0L
        }
        if (assignedPauseToken !== paused.token || assignedPauseEpoch != paused.epoch) {
            assignedPauseToken = paused.token
            assignedPauseEpoch = paused.epoch
            assignedPauseActionId = ++nextPauseActionId
        }
        return assignedPauseActionId
    }

    private fun answerApprovalFromBubble(
        requestId: String,
        choice: String,
    ) {
        if (current !== this || !available()) return close()
        if (editor != null) {
            openFromBubble()
            return
        }
        if (choice != "once" && choice != "deny") return
        val turn = session.live ?: return
        val native = turn.native
        val prompt =
            turn.parts
                .filterIsInstance<Part.Approval>()
                .lastOrNull { it.requestId == requestId && it.pendingQuestionOrApproval() } ?: return
        if (turn.finished ||
            native == null ||
            native.connection == null ||
            session.blocksPromptResponses(turn) ||
            !native.canAnswer(prompt)
        ) {
            openFromBubble()
            return
        }
        if (!matchesShownBubblePrompt(shownPromptTurn, turn, shownApproval, prompt)) {
            openFromBubble()
            return
        }
        if (choice != "deny" && (approvalRequiresFullReview(prompt) || !approvalHasIdentifyingTarget(prompt))) {
            openFromBubble()
            return
        }
        answerNativeApproval(
            scope = state.appScope,
            session = session,
            turn = turn,
            prompt = prompt,
            choice = choice,
            isPresented = promptPresentation(),
            allowed = ::retainsTarget,
        )
    }

    private fun answerClarifyFromBubble(
        requestId: String,
        questionId: String,
        option: String,
    ) {
        if (current !== this || !available()) return close()
        if (editor != null) {
            openFromBubble()
            return
        }
        val turn = session.live ?: return
        val native = turn.native ?: return
        val prompt =
            turn.parts
                .filterIsInstance<Part.Clarify>()
                .lastOrNull { it.requestId == requestId && it.pendingQuestionOrApproval() } ?: return
        if (turn.finished || native.connection == null || session.blocksPromptResponses(turn) || !native.canAnswer(prompt)) {
            openFromBubble()
            return
        }
        if (prompt.batch || prompt.questions.size != 1) return
        if (!matchesShownBubblePrompt(shownPromptTurn, turn, shownClarify, prompt)) {
            openFromBubble()
            return
        }
        val question = prompt.questions.single()
        if (question.qid != questionId || question.multiSelect || option !in question.choices) return
        val conn = native.connection
        if (session.approvalBusy != null || !native.canAnswer(prompt) || (conn != null && turn.awaitingClarify[requestId] === conn)) return
        answerNativeClarificationWithDrafts(
            scope = state.appScope,
            session = session,
            turn = turn,
            prompt = prompt,
            skipAll = false,
            overrideDrafts = mapOf(questionId to ClarifyDraft(choices = listOf(option))),
            isPresented = promptPresentation(),
            allowed = ::retainsTarget,
        )
    }

    fun dismiss(id: String?) {
        if (editor == id) editor = null
    }

    fun openConversation(id: String?) {
        if (editing(id) !== this || !available()) return
        dismiss(id)
        visit(session)
        activity.startActivity(
            Intent(activity, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
    }

    private fun openFromBubble() {
        if (current !== this || !available()) return close()
        promptVisit.leave()
        val prevEditor = editor
        shownApproval = null
        shownClarify = null
        overlay?.releaseFocus()
        visit(session)
        runCatching {
            activity.startActivity(
                Intent(activity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }.onSuccess { dismiss(prevEditor) }
    }

    fun send(
        id: String?,
        expected: ComposerAction?,
        turn: LiveTurn?,
    ) {
        submitDraft(
            expected = expected,
            turn = turn,
            stillAuthorized = { editing(id) === this },
            onFinished = { accepted, _ ->
                if (accepted) dismiss(id)
            },
        )
    }

    /** Sends an inline bubble reply through the same single-flight, draft-preserving path as SessionReplyActivity. */
    fun submitInlineReply(
        text: String,
        expected: ComposerAction? = shownInlineAction ?: action,
        turn: LiveTurn? = shownInlineTurn ?: session.live,
        onResult: (accepted: Boolean, error: String?) -> Unit = { _, _ -> },
    ) {
        if (!canDispatchBubbleReply(
                authorized = current === this && editor == null && available(),
                sending = draft.sending,
                hasRecovery = draft.recovery != null,
                expected = expected,
                current = action,
                expectedTurn = turn,
                currentTurn = session.live,
                text = text,
            )
        ) {
            onResult(false, blockedCommandNotice(text) ?: draft.failure ?: "当前无法发送，请打开回复面板核对")
            return
        }
        if (draft.text != text) {
            draft.text = text
        }
        submitDraft(
            expected = expected,
            turn = turn,
            stillAuthorized = { current === this && editor == null },
            onFinished = onResult,
        )
    }

    private fun submitDraft(
        expected: ComposerAction?,
        turn: LiveTurn?,
        stillAuthorized: () -> Boolean,
        onFinished: (accepted: Boolean, error: String?) -> Unit,
    ) {
        val valid =
            canDispatchBubbleReply(
                authorized = stillAuthorized() && available(),
                sending = draft.sending,
                hasRecovery = draft.recovery != null,
                expected = expected,
                current = action,
                expectedTurn = turn,
                currentTurn = session.live,
                text = draft.text,
            )
        if (!valid) {
            onFinished(false, draft.failure ?: blockedCommandNotice(draft.text) ?: "当前状态已变化，请核对后再发送")
            return
        }
        state.appScope.launch {
            val accepted =
                draft.send { text ->
                    try {
                        stillAuthorized() &&
                            available() &&
                            expected == action &&
                            session.live === turn &&
                            deliver(session, text)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        false
                    }
                }
            if (accepted && available()) {
                val problem = draft.failure
                if (problem == null) {
                    session.feedback.resolve(SessionIssue.DraftStore, "bubble")
                } else {
                    session.feedback.report(SessionIssue.DraftStore, problem, "bubble")
                }
            }
            onFinished(accepted, draft.failure)
        }
    }

    private fun resumePhoneControlFromBubble(actionId: Long) {
        if (current !== this || !available()) return close()
        if (actionId == 0L || actionId != shownPausedActionId) return
        val token = shownPausedToken ?: return
        PhoneAssistService.active?.resumeGuide(token, shownPausedEpoch)
    }

    private fun stopPhoneControlFromBubble(actionId: Long) {
        if (current !== this || !available()) return close()
        if (actionId == 0L || actionId != shownPausedActionId) return
        val token = shownPausedToken ?: return
        PhoneAssistService.active?.finishSession(token)
    }

    fun close() {
        promptVisit.leave()
        if (current === this) {
            visibleSessionKey = null
            current = null
        }
        editor = null
        shownInlineAction = null
        shownInlineTurn = null
        shownPromptTurn = null
        shownApproval = null
        shownClarify = null
        shownPausedActionId = 0L
        shownPausedToken = null
        shownPausedEpoch = 0L
        assignedPauseToken = null
        assignedPauseEpoch = 0L
        assignedPauseActionId = 0L
        opListener?.let { listener ->
            opListener = null
            runCatching { appOps?.stopWatchingMode(listener) }
        }
        if (registered) {
            registered = false
            runCatching { app.unregisterReceiver(lockReceiver) }
        }
        overlay?.let {
            overlay = null
            it.close()
        }
        watcher?.cancel()
        watcher = null
        localeWatcher?.cancel()
        localeWatcher = null
    }

    companion object {
        var current by mutableStateOf<SessionBubbleHost?>(null)
            private set

        var visibleSessionKey by mutableStateOf<String?>(null)
            private set

        fun editing(id: String?) = current?.takeIf { id != null && it.editor == id && it.isAvailable() }

        fun dismissEditor(id: String?) {
            current?.dismiss(id)
        }

        fun closeIfAccessibilityOverlay() {
            current?.takeIf { it.overlay?.isAccessibilityOverlay == true }?.close()
        }

        fun covers(bounds: Rect) = current?.overlay?.covers(bounds) == true

        fun detach(state: ChatState) = current?.takeIf { it.state === state }?.close()
    }
}

internal fun bubbleTargetRememberKey(
    session: SessionState,
    authGeneration: Int,
): Triple<SessionState, String?, Int> = Triple(session, session.botProfile, authGeneration)

@Composable
internal fun rememberBubbleAction(
    activity: MainActivity,
    state: ChatState,
    session: SessionState,
    allowed: (SessionState) -> Boolean,
    send: suspend (SessionState, String) -> Boolean,
    visit: (SessionState) -> Unit,
    preference: () -> RunningInput = { RunningInput.Queue },
): (() -> Unit)? {
    val authorized by rememberUpdatedState(allowed)
    val deliver by rememberUpdatedState(send)
    val navigate by rememberUpdatedState(visit)
    val policy by rememberUpdatedState(preference)
    val captured = remember(bubbleTargetRememberKey(session, state.authGeneration)) { BubbleTarget(session) }

    fun show() {
        if (!captured.matches(session) || !authorized(session)) return
        SessionBubbleHost(
            activity,
            state,
            captured,
            { authorized(it) },
            { s, text -> deliver(s, text) },
            { navigate(it) },
            { policy() },
        ).attach()
    }
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (Settings.canDrawOverlays(activity)) show()
        }
    if (!captured.matches(session) || !allowed(session)) return null
    return {
        val open = SessionBubbleHost.current
        when {
            open?.session === session -> open.close()
            PhoneAssistService.active != null || Settings.canDrawOverlays(activity) -> show()
            else ->
                runCatching {
                    request.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + activity.packageName)))
                }.onFailure { PhoneAssist.notice(activity, "请在系统设置中允许悬浮窗") }
        }
    }
}
