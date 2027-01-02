package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val DETACHED_HOLD_CHECK_WINDOW_MS = 15_000L
private const val INLINE_GOAL_PENDING_CONTINUATION_NOTICE = "请先核对并清除上次继续提示，未恢复目标"
private const val INLINE_GOAL_CHANGED_NOTICE = "目标状态已变化，请刷新后重试"
private const val INLINE_GOAL_UNCONFIRMED_NOTICE = "目标状态未确认，请刷新后重试"
private const val INLINE_GOAL_SAVED_NOTICE = "目标已恢复。请核对下方继续提示，尚未发送"
private const val INLINE_GOAL_SAVE_FAILED_NOTICE = "目标已恢复，未能保存继续提示，尚未发送"
private const val INLINE_GOAL_RESUMED_NO_PROMPT_NOTICE = "目标已恢复，未另行提交消息"

private class PendingContinuationPresent : Exception()

internal typealias InlineGoalAttach =
    suspend (
        write: Boolean,
        block: suspend (NativeGatewayConnection, NativeAttachment) -> InlineGoalActionOutcome,
    ) -> InlineGoalActionOutcome?

internal sealed interface InlineGoalActionOutcome {
    val updated: SessionGoalSnapshot? get() = null
    val notice: String? get() = null

    data class Confirmed(
        override val updated: SessionGoalSnapshot,
        override val notice: String,
        val continuationSaved: Boolean = false,
    ) : InlineGoalActionOutcome

    data class Unconfirmed(
        override val updated: SessionGoalSnapshot?,
        override val notice: String = INLINE_GOAL_UNCONFIRMED_NOTICE,
    ) : InlineGoalActionOutcome

    data class Refused(
        override val notice: String,
    ) : InlineGoalActionOutcome

    data class Failed(
        override val notice: String,
    ) : InlineGoalActionOutcome

    data object Ignored : InlineGoalActionOutcome
}

internal suspend fun executeInlineGoalAction(
    owner: SessionActionOwner,
    before: SessionGoalSnapshot,
    action: GoalAction,
    features: HermesFeatures,
    expectedRoute: Long = owner.controlRoute,
    readGoal: suspend (Boolean) -> SessionGoalSnapshot? = { manual -> owner.readGoal(manual) },
    attach: InlineGoalAttach = { write, block -> owner.attached(write = write, block = block) },
): InlineGoalActionOutcome {
    if (!owner.allowed()) return InlineGoalActionOutcome.Ignored
    if (owner.controlRoute != expectedRoute) {
        return InlineGoalActionOutcome.Refused(INLINE_GOAL_CHANGED_NOTICE)
    }
    if (action == GoalAction.Edit) {
        return InlineGoalActionOutcome.Refused("请在目标详情中修改目标")
    }
    val nextKey = owner.key("goal-next")
    if (action == GoalAction.Resume && owner.prefs.contains(nextKey)) {
        return InlineGoalActionOutcome.Refused(INLINE_GOAL_PENDING_CONTINUATION_NOTICE)
    }
    val change = GoalChange(before = before, action = action)
    if (!before.accepts(change, features)) {
        return InlineGoalActionOutcome.Refused(INLINE_GOAL_CHANGED_NOTICE)
    }
    val route = expectedRoute
    var submitted = false
    var replied = false
    try {
        val result =
            attach(true) attached@{ connection, attached ->
                owner.verify()
                if (route != owner.controlRoute) throw NativeTurnUnconfirmed()
                val attachedEpoch = attached.snapshot.nativeText("replay_epoch")
                if (attachedEpoch.isBlank() || attachedEpoch != before.epoch) {
                    return@attached InlineGoalActionOutcome.Refused(INLINE_GOAL_CHANGED_NOTICE)
                }
                val currentReply =
                    connection.call("session.control.read", JSONObject().put("session_id", owner.id)) {
                        owner.verify()
                        if (route != owner.controlRoute) throw NativeTurnUnconfirmed()
                    }
                owner.verify()
                if (route != owner.controlRoute) throw NativeTurnUnconfirmed()
                val current =
                    currentReply.checkedGoal(owner.profile, owner.id, attachedEpoch)
                        ?: return@attached InlineGoalActionOutcome.Refused(INLINE_GOAL_CHANGED_NOTICE)
                if (action == GoalAction.Resume && owner.prefs.contains(nextKey)) {
                    return@attached InlineGoalActionOutcome.Refused(INLINE_GOAL_PENDING_CONTINUATION_NOTICE)
                }
                if (!current.accepts(change, features)) {
                    return@attached InlineGoalActionOutcome.Refused(INLINE_GOAL_CHANGED_NOTICE)
                }
                val reply =
                    connection.call("session.control", change.params(owner.id)) {
                        owner.verify()
                        if (route != owner.controlRoute || !current.accepts(change, features)) {
                            throw ApiException("服务状态已变化", 403)
                        }
                        if (action == GoalAction.Resume && owner.prefs.contains(nextKey)) {
                            throw PendingContinuationPresent()
                        }
                        submitted = true
                    }
                replied = true
                owner.verify()
                if (route != owner.controlRoute) throw NativeTurnUnconfirmed()
                val after = reply.checkedGoal(owner.profile, owner.id, attachedEpoch)
                if (after == null || !change.acknowledged(after)) {
                    return@attached InlineGoalActionOutcome.Unconfirmed(updated = after)
                }
                when (action) {
                    GoalAction.Pause ->
                        InlineGoalActionOutcome.Confirmed(
                            updated = after,
                            notice = "目标已暂停",
                        )
                    GoalAction.Resume -> {
                        val generated = GoalContinuation.from(reply, after)
                        when {
                            generated == null ->
                                InlineGoalActionOutcome.Confirmed(
                                    updated = after,
                                    notice = INLINE_GOAL_RESUMED_NO_PROMPT_NOTICE,
                                )
                            !owner.retainsAccess() -> InlineGoalActionOutcome.Ignored
                            owner.prefs.contains(nextKey) ->
                                InlineGoalActionOutcome.Confirmed(
                                    updated = after,
                                    notice = INLINE_GOAL_SAVE_FAILED_NOTICE,
                                    continuationSaved = false,
                                )
                            else -> {
                                val saved =
                                    owner.saveGoalContinuationIfCurrent(
                                        expectedRaw = null,
                                        expectedPresent = false,
                                        value = generated.encode(),
                                    )
                                InlineGoalActionOutcome.Confirmed(
                                    updated = after,
                                    notice =
                                        if (saved) {
                                            INLINE_GOAL_SAVED_NOTICE
                                        } else {
                                            INLINE_GOAL_SAVE_FAILED_NOTICE
                                        },
                                    continuationSaved = saved,
                                )
                            }
                        }
                    }
                    GoalAction.Edit -> InlineGoalActionOutcome.Refused("请在目标详情中修改目标")
                }
            }
        return when {
            result != null -> result
            !owner.allowed() -> InlineGoalActionOutcome.Ignored
            else -> InlineGoalActionOutcome.Refused("当前服务未提供完整目标状态")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: PendingContinuationPresent) {
        return if (owner.allowed()) {
            InlineGoalActionOutcome.Refused(INLINE_GOAL_PENDING_CONTINUATION_NOTICE)
        } else {
            InlineGoalActionOutcome.Ignored
        }
    } catch (error: Exception) {
        if (submitted && !replied && error.definitelyDeclined(NativeWrite.Goal)) {
            submitted = false
        }
        val message = owner.errorMessage(error, submitted)
        if (error is ApiException && error.httpCode == 401) {
            return if (submitted) {
                InlineGoalActionOutcome.Unconfirmed(updated = null, notice = message)
            } else {
                InlineGoalActionOutcome.Failed(message)
            }
        }
        if (!owner.allowed()) return InlineGoalActionOutcome.Ignored
        if (submitted) {
            var reconciled: SessionGoalSnapshot? = null
            if (owner.allowed() && route == owner.controlRoute) {
                try {
                    val current = readGoal(false)
                    owner.verify()
                    if (route == owner.controlRoute) reconciled = current
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (readError: Exception) {
                    if (readError is ApiException && readError.httpCode == 401) {
                        val authMessage = owner.errorMessage(readError, submitted = true)
                        return InlineGoalActionOutcome.Unconfirmed(updated = null, notice = authMessage)
                    }
                    reconciled = null
                }
            }
            return InlineGoalActionOutcome.Unconfirmed(updated = reconciled, notice = message)
        }
        return InlineGoalActionOutcome.Failed(message)
    }
}

@Immutable
internal data class ServerQueueControls(
    val held: Boolean = false,
    val count: Int = 0,
    val unconfirmed: Boolean = false,
    val resuming: Boolean = false,
    val error: String? = null,
    val onResume: (() -> Unit)? = null,
    val rows: List<ServerQueueRow> = emptyList(),
    val onDiscardLost: ((ServerQueueRow) -> Unit)? = null,
    val onCancelRow: ((ServerQueueRow) -> Unit)? = null,
)

@Immutable
internal data class DetachedHoldControls(
    val hold: InlineDetachedHold? = null,
    val onRecheck: (() -> Unit)? = null,
    val onInspect: (() -> Unit)? = null,
    val onKeepPaused: (() -> Unit)? = null,
)

@Immutable
internal data class GoalStripControls(
    val snapshot: SessionGoalSnapshot? = null,
    val busy: Boolean = false,
    val onPause: (() -> Unit)? = null,
    val onResume: (() -> Unit)? = null,
    val onDismiss: (() -> Unit)? = null,
    val continuationOwner: SessionActionOwner? = null,
    val onFollowContinuation: (() -> Unit)? = null,
)

@Stable
internal class ChatInlineGoalQueueOwner(
    val owner: SessionActionOwner?,
    initialQueueReview: QueueReview?,
    initialHeld: Boolean,
    internal var scope: CoroutineScope,
    internal var featuresProvider: () -> HermesFeatures,
    internal var inspectDetachedProgressProvider: () -> Unit,
    internal var onFollowGoalTurnProvider: () -> Unit = {},
    private val attachAction: InlineGoalAttach? = null,
    private val readGoalAction: (suspend (SessionActionOwner, Boolean) -> SessionGoalSnapshot?)? = null,
    initialServerQueueUnconfirmed: Boolean = false,
    initialServerQueueResuming: Boolean = false,
    initialServerQueueError: String? = null,
    private val liveQueueReview: (() -> QueueReview?)? = null,
    private val liveServerQueueHeld: (() -> Boolean)? = null,
    private val liveServerQueueUnconfirmed: (() -> Boolean)? = null,
    private val liveServerQueueResuming: (() -> Boolean)? = null,
    private val liveServerQueueError: (() -> String?)? = null,
) {
    private var backingQueueReview: QueueReview? by mutableStateOf(initialQueueReview)
    internal var queueReview: QueueReview?
        get() = liveQueueReview?.invoke() ?: backingQueueReview
        set(value) {
            backingQueueReview = value
        }
    private var backingServerQueueHeld: Boolean by mutableStateOf(initialHeld)
    var serverQueueHeld: Boolean
        get() = liveServerQueueHeld?.invoke() ?: backingServerQueueHeld
        internal set(value) {
            backingServerQueueHeld = value
        }
    private var backingServerQueueUnconfirmed: Boolean by mutableStateOf(initialServerQueueUnconfirmed)
    var serverQueueUnconfirmed: Boolean
        get() = liveServerQueueUnconfirmed?.invoke() ?: backingServerQueueUnconfirmed
        internal set(value) {
            backingServerQueueUnconfirmed = value
        }
    private var backingServerQueueResuming: Boolean by mutableStateOf(initialServerQueueResuming)
    var serverQueueResuming: Boolean
        get() = liveServerQueueResuming?.invoke() ?: backingServerQueueResuming
        internal set(value) {
            backingServerQueueResuming = value
        }
    private var backingServerQueueError: String? by mutableStateOf(initialServerQueueError)
    var serverQueueError: String?
        get() = liveServerQueueError?.invoke() ?: backingServerQueueError
        internal set(value) {
            backingServerQueueError = value
        }
    var goalSnapshot: SessionGoalSnapshot? by mutableStateOf(null)
        private set
    var goalDismissedRev: String? by mutableStateOf(null)
        private set
    var goalBusy: Boolean by mutableStateOf(false)
        private set
    var detachedHold: InlineDetachedHold? by mutableStateOf(null)
        private set
    var refreshTick: Int by mutableIntStateOf(0)
        private set
    var consumedRefreshTick: Int by mutableIntStateOf(0)
        private set
    private var goalOpGeneration: Long = 0L
    private var passiveReadSeq: Long = 0L

    val visibleGoal: SessionGoalSnapshot?
        get() = goalSnapshot?.takeIf { it.goal != null && it.revision != goalDismissedRev }

    val serverQueueRows: List<ServerQueueRow>
        get() = queueReview?.snapshot?.rows.orEmpty()

    val serverQueueCount: Int
        get() = queueReview?.snapshot?.rows?.size ?: 0

    val canMutateQueue: Boolean
        get() = queueReview?.writable == true

    val onFollowGoalTurn: () -> Unit
        get() {
            val lockedOwner = owner ?: return {}
            val lockedRoute = lockedOwner.controlRoute
            return {
                if (owner === lockedOwner &&
                    lockedOwner.allowed() &&
                    lockedOwner.controlRoute == lockedRoute
                ) {
                    onFollowGoalTurnProvider()
                }
            }
        }

    fun queueControlsSlice(): ChatQueueControlsSlice =
        ChatQueueControlsSlice(
            serverQueue =
                serverQueueControls(
                    unconfirmed = serverQueueUnconfirmed,
                    resuming = serverQueueResuming,
                    error = serverQueueError,
                ),
            detachedHold = detachedHoldControls(),
            goalStrip = goalStripControls(),
        )

    fun serverQueueControls(
        unconfirmed: Boolean,
        resuming: Boolean,
        error: String?,
    ): ServerQueueControls =
        ServerQueueControls(
            held = serverQueueHeld,
            count = serverQueueCount,
            unconfirmed = unconfirmed,
            resuming = resuming,
            error = error,
            onResume = onResumeServerQueue,
            rows = serverQueueRows,
            onDiscardLost = onDiscardLost,
            onCancelRow = onCancelServerRow,
        )

    fun detachedHoldControls(): DetachedHoldControls =
        DetachedHoldControls(
            hold = detachedHold,
            onRecheck = onRecheckDetachedHold,
            onInspect = onInspectDetachedProgress,
            onKeepPaused = onKeepDetachedPaused,
        )

    fun goalStripControls(): GoalStripControls =
        GoalStripControls(
            snapshot = visibleGoal,
            busy = goalBusy,
            onPause = onPauseGoal,
            onResume = onResumeGoal,
            onDismiss = onDismissGoal,
            continuationOwner = owner,
            onFollowContinuation = onFollowGoalTurn,
        )

    val onDiscardLost: ((ServerQueueRow) -> Unit)?
        get() {
            val lockedOwner = owner
            val lockedReview = queueReview ?: return null
            val lockedSnapshot = lockedReview.snapshot ?: return null
            if (!lockedReview.writable) return null
            val lockedRoute = lockedOwner?.controlRoute
            return { row ->
                runQueueDecision(
                    targetRow = row,
                    expectedOwner = lockedOwner,
                    expectedReview = lockedReview,
                    expectedSnapshot = lockedSnapshot,
                    expectedRoute = lockedRoute,
                )
            }
        }

    val onCancelServerRow: ((ServerQueueRow) -> Unit)?
        get() {
            val lockedOwner = owner
            val lockedReview = queueReview ?: return null
            val lockedSnapshot = lockedReview.snapshot ?: return null
            if (!lockedReview.writable) return null
            val lockedRoute = lockedOwner?.controlRoute
            return { row ->
                runQueueDecision(
                    targetRow = row,
                    expectedOwner = lockedOwner,
                    expectedReview = lockedReview,
                    expectedSnapshot = lockedSnapshot,
                    expectedRoute = lockedRoute,
                )
            }
        }

    val onRecheckDetachedHold: (() -> Unit)?
        get() {
            val lockedOwner = owner ?: return null
            val lockedRoute = lockedOwner.controlRoute
            return {
                if (owner === lockedOwner &&
                    lockedOwner.allowed() &&
                    lockedOwner.controlRoute == lockedRoute
                ) {
                    recheckDetachedHold()
                }
            }
        }

    val onInspectDetachedProgress: (() -> Unit)?
        get() {
            val lockedOwner = owner ?: return null
            val lockedRoute = lockedOwner.controlRoute
            return {
                if (owner === lockedOwner &&
                    lockedOwner.allowed() &&
                    lockedOwner.controlRoute == lockedRoute
                ) {
                    inspectDetachedProgressProvider()
                }
            }
        }

    val onKeepDetachedPaused: (() -> Unit)?
        get() {
            val lockedHold = detachedHold ?: return null
            val lockedOwner = owner ?: return null
            val lockedRoute = lockedOwner.controlRoute
            return {
                if (owner === lockedOwner &&
                    lockedOwner.allowed() &&
                    lockedOwner.controlRoute == lockedRoute &&
                    detachedHold == lockedHold
                ) {
                    keepDetachedPaused()
                }
            }
        }

    val onPauseGoal: (() -> Unit)?
        get() {
            val lockedOwner = owner ?: return null
            val lockedSnapshot = visibleGoal?.takeIf { it.goal?.status == "active" } ?: return null
            val lockedRoute = lockedOwner.controlRoute
            return { runGoalAction(GoalAction.Pause, lockedOwner, lockedSnapshot, lockedRoute) }
        }

    val onResumeGoal: (() -> Unit)?
        get() {
            val lockedOwner = owner ?: return null
            val lockedSnapshot = visibleGoal?.takeIf { it.goal?.status == "paused" } ?: return null
            val lockedRoute = lockedOwner.controlRoute
            return { runGoalAction(GoalAction.Resume, lockedOwner, lockedSnapshot, lockedRoute) }
        }

    val onDismissGoal: (() -> Unit)?
        get() {
            val lockedOwner = owner
            val lockedSnapshot = visibleGoal ?: return null
            val lockedRoute = lockedOwner?.controlRoute
            return { dismissGoal(lockedOwner, lockedSnapshot, lockedRoute) }
        }

    val onResumeServerQueue: (() -> Unit)?
        get() {
            if (!serverQueueHeld) return null
            val lockedOwner = owner
            val lockedReview = queueReview ?: return null
            val lockedSnapshot = lockedReview.snapshot
            val lockedWritable = lockedReview.writable
            val lockedRoute = lockedOwner?.controlRoute
            return {
                resumeServerQueue(
                    expectedOwner = lockedOwner,
                    expectedReview = lockedReview,
                    expectedSnapshot = lockedSnapshot,
                    expectedWritable = lockedWritable,
                    expectedRoute = lockedRoute,
                )
            }
        }

    internal fun updateGoalSnapshot(snapshot: SessionGoalSnapshot?) {
        goalSnapshot = snapshot
    }

    internal fun beginPassiveGoalRead(): Pair<Long, Long> {
        passiveReadSeq++
        return passiveReadSeq to goalOpGeneration
    }

    internal fun applyPassiveGoalRead(
        expectedOwner: SessionActionOwner,
        expectedRoute: Long,
        readSeq: Long,
        opGen: Long,
        snapshot: SessionGoalSnapshot?,
    ) {
        if (owner === expectedOwner &&
            expectedOwner.allowed() &&
            expectedOwner.controlRoute == expectedRoute &&
            passiveReadSeq == readSeq &&
            goalOpGeneration == opGen &&
            !goalBusy
        ) {
            goalSnapshot = snapshot
        }
    }

    internal fun markRefreshConsumed(tick: Int) {
        consumedRefreshTick = tick
    }

    internal fun syncDetachedHold(
        active: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (!active) {
            detachedHold = null
        } else if (detachedHold == null) {
            detachedHold =
                InlineDetachedHold(
                    checkDeadlineAtMs = nowMs + DETACHED_HOLD_CHECK_WINDOW_MS,
                    firstDetectedAtMs = nowMs,
                )
        }
    }

    fun runGoalAction(
        action: GoalAction,
        expectedOwner: SessionActionOwner? = owner,
        expectedSnapshot: SessionGoalSnapshot? = visibleGoal,
        expectedRoute: Long? = expectedOwner?.controlRoute,
    ) {
        val lockedOwner = owner ?: return
        val lockedBefore = visibleGoal ?: return
        if (lockedOwner !== expectedOwner ||
            expectedSnapshot == null ||
            lockedBefore != expectedSnapshot ||
            expectedRoute == null ||
            lockedOwner.controlRoute != expectedRoute
        ) {
            return
        }
        val lockedFeatures = featuresProvider()
        if (goalBusy || !lockedOwner.allowed() || lockedBefore.goal == null) return
        val opGen = ++goalOpGeneration
        goalBusy = true
        scope.launch {
            try {
                val attach: InlineGoalAttach =
                    attachAction ?: { write, block -> lockedOwner.attached(write = write, block = block) }
                val readGoal: suspend (Boolean) -> SessionGoalSnapshot? =
                    readGoalAction?.let { fn -> { manual -> fn(lockedOwner, manual) } }
                        ?: { manual -> lockedOwner.readGoal(manual) }
                val outcome =
                    executeInlineGoalAction(
                        owner = lockedOwner,
                        before = lockedBefore,
                        action = action,
                        features = lockedFeatures,
                        expectedRoute = expectedRoute,
                        readGoal = readGoal,
                        attach = attach,
                    )
                if (owner === lockedOwner &&
                    lockedOwner.allowed() &&
                    lockedOwner.controlRoute == expectedRoute &&
                    goalOpGeneration == opGen
                ) {
                    when (outcome) {
                        is InlineGoalActionOutcome.Confirmed -> {
                            goalSnapshot = outcome.updated
                            lockedOwner.session.queueNotice = outcome.notice
                            if (outcome.continuationSaved) {
                                lockedOwner.session.workflow.openGoal = true
                            }
                        }
                        is InlineGoalActionOutcome.Unconfirmed -> {
                            val change = GoalChange(before = lockedBefore, action = action)
                            goalSnapshot = outcome.updated?.takeIf { change.acknowledged(it) }
                            lockedOwner.session.queueNotice = outcome.notice
                        }
                        else -> {
                            outcome.updated?.let { goalSnapshot = it }
                            outcome.notice?.let { lockedOwner.session.queueNotice = it }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (goalOpGeneration == opGen) goalOpGeneration++
                goalBusy = false
            }
        }
    }

    fun runQueueDecision(
        targetRow: ServerQueueRow?,
        expectedOwner: SessionActionOwner? = owner,
        expectedReview: QueueReview? = queueReview,
        expectedSnapshot: ServerQueue? = expectedReview?.snapshot,
        expectedRoute: Long? = expectedOwner?.controlRoute,
    ) {
        val review = queueReview ?: return
        val queue = review.snapshot ?: return
        if (owner !== expectedOwner ||
            expectedOwner?.controlRoute != expectedRoute ||
            review !== expectedReview ||
            !review.writable ||
            queue != expectedSnapshot ||
            review.busy
        ) {
            return
        }
        val lockedOwner = owner
        scope.launch {
            val receipt = review.submit(QueueDecision(queue = queue, row = targetRow))
            if (lockedOwner?.allowed() != true) return@launch
            if (receipt !is TaskReceipt.Completed) {
                lockedOwner.session.queueNotice = receipt.message
            } else {
                refreshTick++
            }
        }
    }

    fun recheckDetachedHold() {
        if (owner == null) return
        val now = System.currentTimeMillis()
        detachedHold =
            detachedHold?.copy(
                checkDeadlineAtMs = now + DETACHED_HOLD_CHECK_WINDOW_MS,
                rechecking = true,
            )
        refreshTick++
    }

    fun keepDetachedPaused() {
        detachedHold = null
    }

    fun dismissGoal(
        expectedOwner: SessionActionOwner? = owner,
        expectedSnapshot: SessionGoalSnapshot? = visibleGoal,
        expectedRoute: Long? = expectedOwner?.controlRoute,
    ) {
        if (owner !== expectedOwner || expectedOwner?.allowed() != true || expectedOwner.controlRoute != expectedRoute) return
        val shown = visibleGoal ?: return
        if (expectedSnapshot == null || shown != expectedSnapshot) return
        goalDismissedRev = shown.revision
    }

    fun resumeServerQueue(
        expectedOwner: SessionActionOwner? = owner,
        expectedReview: QueueReview? = queueReview,
        expectedSnapshot: ServerQueue? = expectedReview?.snapshot,
        expectedWritable: Boolean = expectedReview?.writable == true,
        expectedRoute: Long? = expectedOwner?.controlRoute,
    ) {
        val review = queueReview ?: return
        if (!serverQueueHeld ||
            owner !== expectedOwner ||
            expectedOwner?.allowed() != true ||
            expectedOwner.controlRoute != expectedRoute ||
            review !== expectedReview ||
            review.snapshot != expectedSnapshot
        ) {
            return
        }
        if (!expectedWritable) {
            refreshTick++
            return
        }
        val lockedSnapshot = expectedSnapshot ?: return
        if (!review.writable) return
        runQueueDecision(
            targetRow = null,
            expectedOwner = expectedOwner,
            expectedReview = expectedReview,
            expectedSnapshot = lockedSnapshot,
            expectedRoute = expectedRoute,
        )
    }
}

@Composable
internal fun rememberChatInlineGoalQueueOwner(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    features: HermesFeatures,
    onInspectDetachedProgress: () -> Unit,
    onFollowGoalTurn: () -> Unit = {},
    scope: CoroutineScope = port.scope,
): ChatInlineGoalQueueOwner {
    val lockedTarget = target
    val session = lockedTarget.session
    val activeChatProfile = lockedTarget.profile
    val authGeneration = lockedTarget.capturedAuth
    val isPrivateAuthority = lockedTarget.isPrivateAuthority
    val latestFeatures by rememberUpdatedState(features)
    val latestOnInspectDetachedProgress by rememberUpdatedState(onInspectDetachedProgress)
    val latestOnFollowGoalTurn by rememberUpdatedState(onFollowGoalTurn)
    val latestGroups by rememberUpdatedState(port.groups)
    val inlineOwner =
        remember(
            port,
            port.sprint,
            port.prefs,
            port.historyLoader,
            session,
            activeChatProfile,
            authGeneration,
            isPrivateAuthority,
            session.sessionId,
            session.placeholderSid,
            lockedTarget.sessionBotProfile,
            lockedTarget.composerSlot,
            lockedTarget.roomSlot,
            lockedTarget.room?.key,
            lockedTarget.accessRevision,
            port.sprint.captureSessionEpoch(session.key),
            activeChatProfile?.let(port.sprint::captureProfileEpoch),
        ) {
            if (isPrivateAuthority &&
                activeChatProfile != null &&
                !session.sessionId.isNullOrBlank() &&
                !session.placeholderSid &&
                !session.previewUnavailable &&
                !session.directoryViewOnly
            ) {
                val lockedProfile = activeChatProfile
                SessionActionOwner(
                    controller = port.sprint,
                    session = session,
                    profile = lockedProfile,
                    auth = authGeneration,
                    prefs = port.prefs,
                    onUnauthorized = port::onUnauthorized,
                    current = {
                        lockedTarget.isLockedTargetCurrent(latestGroups) &&
                            lockedTarget.isCurrentUnforked(requirePrivateRoom = true) &&
                            lockedTarget.canChatNow(lockedProfile) &&
                            isPrivateAuthorityContract(port.chatContracts[lockedProfile])
                    },
                )
            } else {
                null
            }
        }
    val inlineQueueReview =
        remember(inlineOwner, port.taskAccess) {
            inlineOwner?.let { QueueReview(it, port.sprint, port.taskAccess) }
        }
    val inlineHeld = isPrivateAuthority && port.sprint.serverQueueHeld[session.key] == true
    val inlineUnconfirmed = isPrivateAuthority && port.sprint.serverQueueUnconfirmed[session.key] == true
    val inlineResuming = isPrivateAuthority && port.sprint.serverQueueResuming[session.key] == true
    val inlineError = if (isPrivateAuthority) port.sprint.serverQueueError[session.key] else null
    val latestQueueReview by rememberUpdatedState(inlineQueueReview)
    val latestHeld by rememberUpdatedState(inlineHeld)
    val latestUnconfirmed by rememberUpdatedState(inlineUnconfirmed)
    val latestResuming by rememberUpdatedState(inlineResuming)
    val latestError by rememberUpdatedState(inlineError)
    val holder =
        remember(inlineOwner, session.key, isPrivateAuthority, scope) {
            ChatInlineGoalQueueOwner(
                owner = inlineOwner,
                initialQueueReview = inlineQueueReview,
                initialHeld = inlineHeld,
                scope = scope,
                featuresProvider = { latestFeatures },
                inspectDetachedProgressProvider = { latestOnInspectDetachedProgress() },
                onFollowGoalTurnProvider = { latestOnFollowGoalTurn() },
                initialServerQueueUnconfirmed = inlineUnconfirmed,
                initialServerQueueResuming = inlineResuming,
                initialServerQueueError = inlineError,
                liveQueueReview = { latestQueueReview },
                liveServerQueueHeld = { latestHeld },
                liveServerQueueUnconfirmed = { latestUnconfirmed },
                liveServerQueueResuming = { latestResuming },
                liveServerQueueError = { latestError },
            )
        }

    LaunchedEffect(inlineOwner, inlineHeld, session.historyEpoch) {
        val owner = inlineOwner ?: return@LaunchedEffect
        if (!owner.allowed()) return@LaunchedEffect
        val lockedRoute = owner.controlRoute
        val (readSeq, opGen) = holder.beginPassiveGoalRead()
        try {
            val goal = owner.readGoal(manual = false)
            holder.applyPassiveGoalRead(owner, lockedRoute, readSeq, opGen, goal)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Leave existing goal snapshot untouched on background read failure.
        }
    }
    LaunchedEffect(inlineOwner, inlineQueueReview, holder.refreshTick) {
        val owner = inlineOwner ?: return@LaunchedEffect
        val review = inlineQueueReview ?: return@LaunchedEffect
        val explicit = holder.refreshTick > holder.consumedRefreshTick
        if (port.observationCoordinator.inlineQueueFetchMode(
                holder.refreshTick,
                explicitUserAction = explicit,
            ) != InlineQueueFetchMode.ExplicitUserRefresh
        ) {
            return@LaunchedEffect
        }
        // Consume once before suspending so held/historyEpoch updates never re-trigger resume.
        holder.markRefreshConsumed(holder.refreshTick)
        if (!owner.allowed()) return@LaunchedEffect
        review.beginRead(writing = false)
        try {
            val fresh =
                owner.attached(write = false) { _, attached ->
                    attached.serverQueue()
                }
            if (fresh != null && owner.allowed()) review.observe(fresh)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Leave existing hold state untouched; user may retry explicitly.
        } finally {
            review.endRead()
        }
    }
    LaunchedEffect(inlineHeld, inlineOwner) {
        holder.syncDetachedHold(active = inlineHeld && inlineOwner != null)
    }
    return holder
}
