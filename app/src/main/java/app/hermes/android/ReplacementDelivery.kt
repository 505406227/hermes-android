package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class ReplacementState {
    var writing by mutableStateOf(false)
    var reading by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
        private set
    var hint by mutableStateOf<String?>(null)

    fun hasRecord(owner: SessionActionOwner): Boolean = owner.prefs.contains(owner.key("replacement"))

    fun read(owner: SessionActionOwner): ReplacementRecord? =
        ReplacementRecord
            .decode(owner.prefs.getString(owner.key("replacement"), null))
            ?.takeIf { it.belongsTo(owner.profile, owner.id) }

    fun save(
        owner: SessionActionOwner,
        record: ReplacementRecord?,
    ): Boolean {
        if (!owner.retainsAccess() ||
            record != null &&
            !record.belongsTo(owner.profile, owner.id)
        ) {
            return false
        }
        val stored =
            owner.prefs
                .edit()
                .putString(
                    owner.key("replacement"),
                    record?.encode(),
                ).commit()
        revision++
        return stored
    }
}

internal class ReplacementReview(
    val turn: LiveTurn,
    val connection: NativeGatewayConnection,
    val request: ReplacementRequest,
    private val location: TaskLocation,
    private val route: Long,
    private val editor: CharSequence,
    private val slot: String,
) {
    fun ownsDraft(actions: NativeComposerActions): Boolean =
        actions.owner.allowed() &&
            actions.state.current === actions.session &&
            actions.access.resolve(location) === actions.session &&
            actions.session.composerSlot == slot &&
            actions.session.composerEditor.text === editor

    fun current(actions: NativeComposerActions): Boolean {
        val session = actions.session
        return actions.supported.targetedReplacement &&
            ownsDraft(actions) &&
            actions.access.routeEpoch == route &&
            actions.access.actionable(location) === session &&
            actions.access.maySubmit(location) &&
            actions.access.canReachTarget(location, "session.resume") &&
            actions.access.canReachTarget(location, "runtime.describe") &&
            actions.access.canReachTarget(location) &&
            actions.owner.allowed() &&
            actions.state.current === session &&
            session.input == request.input &&
            session.input.canReplaceTurn() &&
            session.draftAttachments.isEmpty() &&
            session.sideImageDispatch == null &&
            !session.preparingPhonePrompt &&
            !session.queue.hasSources &&
            session.queue.entries.isEmpty() &&
            !session.queue.paused &&
            session.queue.steering == null &&
            turn.native?.let { !it.queueHeld && !it.steering && !it.replayIncomplete } == true &&
            request.target.matches(session, turn, connection)
    }

    companion object {
        fun capture(actions: NativeComposerActions): ReplacementReview? {
            val session = actions.session
            val turn = session.live ?: return null
            val connection = turn.native?.connection ?: return null
            val target = RunningTarget.capture(session) ?: return null
            return ReplacementReview(
                turn,
                connection,
                ReplacementRequest(target, session.input, Api.newIdempotencyKey()),
                actions.access.locate(session) ?: return null,
                actions.access.routeEpoch,
                session.composerEditor.text,
                session.composerSlot,
            ).takeIf { it.current(actions) }
        }
    }
}

internal fun NativeComposerActions.replaceCurrent(review: ReplacementReview) {
    val tracker = session.replacement
    if (tracker.writing ||
        tracker.reading ||
        tracker.hasRecord(owner) ||
        !review.current(this)
    ) {
        return
    }
    tracker.writing = true
    tracker.hint = null
    state.appScope.launch {
        var submitted = false
        var prepared = false
        try {
            if (!review.current(this@replaceCurrent) || tracker.hasRecord(owner)) return@launch
            val request = review.request
            val record =
                owner.attached(beforeOpen = { review.current(this@replaceCurrent) && !tracker.hasRecord(owner) }) { _, attached ->
                    request.confirmedAgainst(attached)
                }
            if (record == null ||
                !review.current(this@replaceCurrent) ||
                tracker.hasRecord(owner)
            ) {
                session.queueNotice = "原任务、权限或草稿已改变，没有停止或发送"
                return@launch
            }
            prepared = tracker.save(owner, record)
            if (!prepared) {
                session.queueNotice = "无法保存核对记录，尚未提交"
                return@launch
            }
            val reply =
                try {
                    review.connection.submitReplacement(request) {
                        if (submitted ||
                            !review.current(this@replaceCurrent) ||
                            tracker.read(owner) != record
                        ) {
                            throw ApiException("原任务或草稿已变化", 403)
                        }
                        submitted = true
                    }
                } catch (error: Exception) {
                    if (error.definitelyDeclined(NativeWrite.Replacement)) submitted = false
                    throw error
                }
            if (!owner.retainsAccess() || tracker.read(owner) != record) return@launch
            val after = record.withReceipt(reply)
            if (!tracker.save(owner, after)) {
                tracker.hint = "暂时无法保存回执，请先核对"
                return@launch
            }
            if (after.next != ReplacementStatus.Unknown &&
                after.next != ReplacementStatus.Failed &&
                review.ownsDraft(this@replaceCurrent) &&
                session.input == request.input &&
                session.draftAttachments.isEmpty() &&
                !session.queue.hasSources
            ) {
                if (!session.saveComposer(session.queue, "", emptyList())) {
                    tracker.hint =
                        "新消息已接收，草稿未能清除，请勿重发"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = owner.errorMessage(error, submitted)
            if (owner.retainsAccess()) {
                if (submitted) {
                    tracker.hint = "尚未核实新消息及原任务状态，请分别核对。$message"
                } else {
                    session.queueNotice = "没有提交替代消息。$message"
                }
            }
        } finally {
            if (!submitted && prepared) tracker.save(owner, null)
            tracker.writing = false
            if (submitted && owner.allowed()) {
                checkReplacement(manual = false)
                // Let the old turn settle. A history refresh must not take over a successor.
                val idle =
                    withTimeoutOrNull(90_000) {
                        snapshotFlow {
                            state.current !== session ||
                                !owner.retainsAccess() ||
                                session.live == null &&
                                session.runJob == null &&
                                session.nativePending == null
                        }.first { it }
                    }
                if (idle == true && owner.allowed() && state.current === session) {
                    refreshHistory()
                    if (tracker.read(owner)?.unresolved == true) checkReplacement(manual = false)
                }
            }
        }
    }
}

internal fun NativeComposerActions.checkReplacement(manual: Boolean = true) {
    val tracker = session.replacement
    val record = tracker.read(owner) ?: return
    if (tracker.writing || tracker.reading || !owner.allowed()) return
    val location = access.locate(session) ?: return
    val route = access.routeEpoch

    fun current() =
        owner.allowed() &&
            state.current === session &&
            access.resolve(location) === session &&
            access.routeEpoch == route &&
            tracker.read(owner) == record
    tracker.reading = true
    state.appScope.launch {
        try {
            val fresh =
                record.inspect(
                    current = ::current,
                    events = { params -> controller.readStoredEvents(owner.profile, owner.id, params, manual, ::current) },
                    receipt = { id -> controller.readStoredReceipt(owner.profile, owner.id, id, ::current, manual) },
                )
            if (current()) {
                tracker.hint =
                    when {
                        !tracker.save(owner, fresh) -> "核对结果未能保存"
                        fresh.next == ReplacementStatus.Unknown -> "未找到新消息回执，请核对会话，原稿已保留"
                        fresh.old == ReplacementStatus.Unknown -> "尚未查到原任务结果"
                        else -> null
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (current()) tracker.hint = owner.errorMessage(error, false)
        } finally {
            tracker.reading = false
        }
    }
}
