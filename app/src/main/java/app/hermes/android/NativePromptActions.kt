package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun Part.pendingQuestionOrApproval(): Boolean =
    when (this) {
        is Part.Clarify -> resolved == null && !promptExpired()
        is Part.Approval -> resolved == null && !promptExpired()
        else -> false
    }

internal val LocalNativeApprovalWithReason =
    compositionLocalOf<((LiveTurn, Part.Approval, String, String?) -> Unit)?> { null }

internal val LocalNativeApprovalWithInclude =
    compositionLocalOf<((LiveTurn, Part.Approval, String, String?, List<Int>?) -> Unit)?> { null }

internal val LocalPromptGuard = compositionLocalOf<() -> Boolean> { { false } }

/** Start the Desktop timeout only after the actual card is visible in a focused window. */
internal suspend fun LiveTurn.acknowledgeVisibleApproval(
    part: Part.Approval,
    allowed: () -> Boolean,
) {
    val link = native?.connection ?: return
    val attachment = link.subscription ?: return
    if (link.contract != NativeChatContract.PlainDesktop) return
    val id = part.requestId

    fun current() =
        allowed() &&
            !finished &&
            native?.stopping == false &&
            native?.connection === link &&
            link.subscription == attachment &&
            parts.any { it === part } &&
            part.pendingQuestionOrApproval()
    sendDesktopApprovalReceipt(id, link.profile, attachment.sessionId, ::current, link::call)
}

internal suspend fun LiveTurn.sendDesktopApprovalReceipt(
    id: String,
    profile: String,
    sessionId: String,
    current: () -> Boolean,
    call: suspend (String, JSONObject, () -> Unit) -> JSONObject,
) {
    if (id.isBlank() || !current() || id in shownDesktopApprovals) return
    try {
        val reply =
            call(
                "approval.received",
                JSONObject().put("session_id", sessionId).put("request_id", id),
            ) {
                // Only reserve the attempt after the physical socket and foreground have both been checked.
                check(current() && shownDesktopApprovals.add(id))
            }
        if (current() &&
            (
                !reply.matchesActionOwner(profile, sessionId) ||
                    !reply.matchesReceiptProfileAliases(profile) ||
                    !reply.actionSignalsAgree() ||
                    reply.opt("acknowledged") != true ||
                    reply.has("ref") &&
                    reply.optJSONObject("ref") == null ||
                    reply.optJSONObject("ref")?.has("ref") == true ||
                    listOfNotNull(reply, reply.optJSONObject("ref")).any {
                        it.has("request_id") &&
                            it.opt("request_id") != id ||
                            it.has("prompt_id") &&
                            it.opt("prompt_id") != id ||
                            it.has("acknowledged") &&
                            it.opt("acknowledged") != true ||
                            it.has("status") &&
                            it.opt("status") !in setOf("ok", "received", "acknowledged") ||
                            it.has("resolved") &&
                            it.opt("resolved") !in setOf(false, 0, 0L) ||
                            it.has("choice") ||
                            it.has("answer") ||
                            it.has("reason")
                    }
            )
        ) {
            promptFeedback[id] = "未确认请求状态。请核对后处理。"
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        if (current()) promptFeedback[id] = "未确认请求状态。请核对后处理。"
    }
}

internal enum class ApprovalSaveRuleStatus(
    val wireValue: String,
) {
    Saved("saved"),
    AlreadyCovered("already_covered"),
    AlreadySaved("already_saved"),
    Pending("pending"),
    Unknown("unknown"),
    NotAllowed("not_allowed"),
    ProfileGone("profile_gone"),
    NotSaved("not_saved"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(raw: String?): ApprovalSaveRuleStatus = byWire[raw?.trim()] ?: Unknown
    }
}

internal data class ApprovalSaveRuleResult(
    val status: ApprovalSaveRuleStatus,
    val patternKeys: List<String> = emptyList(),
)

/** Saves an expired approval card's narrow proposed rule (`approval.save_rule`, Hermes v1.1.1 PlainDesktop only). */
internal suspend fun NativeGatewayConnection.saveApprovalRule(
    sessionId: String,
    requestId: String,
    beforeSend: () -> Unit = {},
): ApprovalSaveRuleResult {
    require(contract == NativeChatContract.PlainDesktop)
    require(sessionId.isNotBlank() && requestId.isNotBlank())
    val reply =
        call(
            "approval.save_rule",
            JSONObject().put("session_id", sessionId).put("request_id", requestId),
            beforeSend,
        )
    val ref = reply.optJSONObject("ref")
    if (!reply.matchesActionOwner(profile, sessionId) ||
        !reply.matchesReceiptProfileAliases(profile) ||
        !reply.actionSignalsAgree() ||
        (reply.has("ref") && (ref?.opt("session_id") != sessionId || ref.has("ref")))
    ) {
        throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
    }
    val rawStatus = reply.opt("status") as? String ?: throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
    for (row in listOfNotNull(reply, ref)) {
        if ((row.has("request_id") && row.opt("request_id") != requestId) ||
            (row.has("prompt_id") && row.opt("prompt_id") != requestId) ||
            (row.has("status") && row.opt("status") != rawStatus)
        ) {
            throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
        }
    }
    val status = ApprovalSaveRuleStatus.fromWire(rawStatus)
    val keys =
        if (!reply.has("pattern_keys") || reply.isNull("pattern_keys")) {
            emptyList()
        } else {
            val rawKeys =
                reply.optJSONArray("pattern_keys")
                    ?: throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
            if (rawKeys.length() > 32) {
                throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
            }
            buildList {
                for (index in 0 until rawKeys.length()) {
                    val entry = rawKeys.opt(index) as? String ?: throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
                    val trimmed = entry.trimApprovalSpaces()
                    if (trimmed.isEmpty() || trimmed.length > 256) {
                        throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
                    }
                    val sanitized =
                        sanitizeApprovalFreeText(trimmed)
                            .trimApprovalSpaces()
                            .takeIf(String::isNotEmpty)
                            ?: throw ApiException("暂时无法确认规则保存结果", maybeAccepted = true)
                    add(sanitized)
                }
            }.distinct()
        }
    return ApprovalSaveRuleResult(status, keys)
}

/** A return to the same screen starts a new visit. Already dispatched receipts use their own ownership check. */
internal class PromptVisit {
    private var identity = Any()

    fun leave() {
        identity = Any()
    }

    fun capture(visible: () -> Boolean): () -> Boolean {
        val start = identity
        return {
            if (identity === start && !visible()) leave()
            identity === start
        }
    }
}

@Composable
internal fun rememberPromptPresentation(
    owner: Any,
    visible: () -> Boolean,
): () -> Boolean {
    // A sheet or drawer can cover this surface without disposing the surrounding composition.
    val shown = visible()
    val current by rememberUpdatedState(visible)
    val visit = remember(owner, shown) { PromptVisit() }
    DisposableEffect(visit) { onDispose(visit::leave) }
    return visit.capture { shown && current() }
}

internal fun answerNativeApproval(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part.Approval,
    choice: String,
    reason: String? = null,
    include: List<Int>? = null,
    isPresented: () -> Boolean = { true },
    allowed: () -> Boolean,
) {
    if (prompt.promptExpired()) {
        turn.expirePrompts()
        return
    }
    val contract = turn.native?.connection?.contract
    if (!prompt.canRespond(choice, contract, include)) return
    if (!reason.isNullOrBlank() && (choice != "deny" || !prompt.offersDenialReason(contract))) return
    if (choice == "deny" && !reason.isNullOrBlank() && reason.trim().denialReasonIssue() != null) return
    submitNativePrompt(
        scope,
        session,
        turn,
        prompt,
        prompt.requestId,
        allowed,
        isPresented,
        send = { connection, sid, generation, beforeSend, _ ->
            connection.respondNativeApproval(sid, generation, prompt, choice, reason, include, beforeSend)
        },
    ) { status ->
        val result =
            when (status) {
                NativePromptStatus.Resolved -> choice
                NativePromptStatus.Expired -> "invalid"
                else -> "已处理"
            }
        turn.resolveApproval(prompt.requestId, result)
    }
}

internal fun answerNativeClarification(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part.Clarify,
    skipAll: Boolean,
    isPresented: () -> Boolean = { true },
    allowed: () -> Boolean,
) = answerNativeClarificationWithDrafts(scope, session, turn, prompt, skipAll, null, isPresented, allowed)

internal fun answerNativeClarificationWithDrafts(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part.Clarify,
    skipAll: Boolean,
    overrideDrafts: Map<String, ClarifyDraft>?,
    isPresented: () -> Boolean = { true },
    allowed: () -> Boolean,
) {
    val id = prompt.requestId
    val answers = prompt.answers(overrideDrafts ?: turn.clarifyDrafts[id].orEmpty())
    if (!skipAll && answers.isEmpty()) return
    val native = turn.native ?: return
    var active = prompt

    fun currentCard() = turn.parts.singleOrNull { it.promptSection() == prompt.promptSection() } === active
    submitNativePrompt(
        scope,
        session,
        turn,
        prompt,
        id,
        allowed = { allowed() && currentCard() },
        isPresented = isPresented,
        send = send@{ connection, sid, generation, beforeSend, ownsReply ->
            val execution = requireNotNull(generation)
            if (prompt.batch) {
                // A lock is editable. Recheck this request before the first write, even on an unbroken connection.
                val snapshot =
                    connection.call(
                        "session.events.since",
                        JSONObject().put("session_id", sid).put("replay_epoch", native.epoch).put("last_sequence", native.sequence),
                    )
                beforeSend()
                val open =
                    connection.recoverClarifications(sid, NativeAdmission(native.admissionId, execution), snapshot)
                        ?: throw ApiException("提交结果待核实", retryable = true)
                val latest = open.singleOrNull { it.requestId == id } ?: return@send NativePromptStatus.Expired
                if (latest != prompt) {
                    turn.showClarification(latest)
                    if (latest.questions == prompt.questions && latest.batch == prompt.batch) {
                        turn.parts
                            .filterIsInstance<Part.Clarify>()
                            .singleOrNull { it.requestId == id }
                            ?.let { active = it }
                    }
                    return@send NativePromptStatus.Review
                }
                connection.bindClarificationBatch(id, sid, execution)
            }
            connection.submitNativeClarification(
                sid,
                execution,
                prompt,
                answers,
                skipAll,
                beforeLock = beforeSend,
            ) { qid, answer ->
                // A confirmed lock belongs to this submission even if its surface has closed.
                if (ownsReply()) {
                    turn.lockClarification(id, qid, answer)
                    active = turn.parts.filterIsInstance<Part.Clarify>().single { it.requestId == id }
                }
            }
        },
    ) { status ->
        val result =
            when {
                status == NativePromptStatus.Expired -> "问题已过期"
                status == NativePromptStatus.AlreadyResolved -> "已处理"
                skipAll -> "已跳过"
                else -> "已回答"
            }
        turn.resolveClarification(id, result)
    }
}

private fun submitNativePrompt(
    scope: CoroutineScope,
    session: SessionState,
    turn: LiveTurn,
    prompt: Part,
    id: String,
    allowed: () -> Boolean,
    isPresented: () -> Boolean,
    send: suspend (NativeGatewayConnection, String, Long?, () -> Unit, () -> Boolean) -> NativePromptStatus,
    settled: (NativePromptStatus) -> Unit,
) {
    val native = turn.native ?: return
    val connection = native.connection ?: return
    val generation = native.generation
    if (!native.canAnswer(prompt)) return
    val attachment = connection.subscription ?: return
    val sid = attachment.sessionId
    val revision = session.accessRevision
    val admission = native.admissionId
    val epoch = native.epoch
    val submit = session.lastCreateKey
    val sessionId = session.sessionId
    val historyId = session.historySessionId
    val profile = session.botProfile
    val token = Any()

    fun stillAttached() =
        allowed() &&
            session.live === turn &&
            turn.native === native &&
            !turn.finished &&
            session.accessRevision == revision &&
            session.lastCreateKey == submit &&
            !session.stale &&
            session.sessionId == sessionId &&
            session.historySessionId == historyId &&
            session.botProfile == profile &&
            (profile == null || connection.profile == profile) &&
            (sessionId == null || sessionId == sid) &&
            (prompt !is Part.Approval || turn.parts.singleOrNull { it.promptSection() == prompt.promptSection() } === prompt) &&
            native.admissionId == admission &&
            native.epoch == epoch &&
            connection.subscription == attachment &&
            native.connection === connection &&
            native.generation == generation

    // The original surface must still be present at the write. A verified reply belongs to
    // the original authorized card even after the user leaves the chat, sheet or bubble.
    fun canAnswer() = !prompt.promptExpired() && !session.blocksPromptResponses(turn) && native.canAnswer(prompt)

    if (!stillAttached() ||
        !isPresented() ||
        !canAnswer() ||
        session.approvalBusy != null ||
        turn.parts.none { it === prompt } ||
        !prompt.pendingQuestionOrApproval() ||
        turn.awaitingClarify[id] === connection
    ) {
        return
    }

    fun ownsReply() =
        turn.replyToken === token &&
            session.approvalBusy == id &&
            stillAttached() &&
            turn.parts.any { it.promptSection() == prompt.promptSection() && it.pendingQuestionOrApproval() }

    fun beforeSend() {
        if (!ownsReply() || !isPresented() || !canAnswer()) throw PromptAbortedBeforeSend()
    }

    turn.replyToken = token
    session.approvalBusy = id
    turn.promptFeedback.remove(id)
    scope.launch {
        try {
            if (!ownsReply() || !isPresented() || !canAnswer()) return@launch
            val status = send(connection, sid, generation, ::beforeSend, ::ownsReply)
            if (!ownsReply()) return@launch
            when (status) {
                NativePromptStatus.Review -> turn.promptFeedback[id] = CLARIFY_REVIEW_FEEDBACK
                NativePromptStatus.Open -> {
                    if (!session.blocksPromptResponses(turn)) turn.promptFeedback[id] = "还有问题待提交"
                }
                NativePromptStatus.AwaitingSettlement -> {
                    turn.awaitingClarify[id] = connection
                    turn.promptFeedback[id] = "已发送，等待确认"
                }
                else -> settled(status)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: PromptAbortedBeforeSend) {
            // The next write was withheld. Keep confirmed locks and the remaining drafts.
            if (prompt is Part.Clarify &&
                !session.blocksPromptResponses(turn) &&
                ownsReply() &&
                turn.parts.none { it === prompt }
            ) {
                turn.promptFeedback[id] = "还有问题待提交"
            }
        } catch (_: Exception) {
            if (ownsReply()) {
                turn.promptFeedback[id] = if (prompt is Part.Clarify) "提交结果待核实" else "决定未确认。请先核对原请求。"
            }
        } finally {
            if (turn.replyToken === token) {
                turn.replyToken = null
                if (session.live === turn && session.approvalBusy == id) session.approvalBusy = null
            }
        }
    }
}

private class PromptAbortedBeforeSend : Exception()
