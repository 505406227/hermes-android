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
import org.json.JSONObject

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
) {
    fun current(actions: NativeComposerActions): Boolean {
        val session = actions.session
        return actions.supported.targetedReplacement &&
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
            val request = review.request
            val record = owner.attached { _, attached -> request.confirmedAgainst(attached) }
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
                checkReplacement()
                // Let the old turn settle through its normal lifecycle before observing a possible successor.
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
                    followReplacement()
                    if (tracker.read(owner)?.unresolved == true) checkReplacement()
                }
            }
        }
    }
}

internal fun NativeComposerActions.checkReplacement() {
    val tracker = session.replacement
    val record = tracker.read(owner) ?: return
    if (tracker.writing || tracker.reading || !owner.allowed()) return
    tracker.reading = true
    state.appScope.launch {
        try {
            val fresh =
                owner.attached { connection, attached ->
                    if (attached.snapshot.nativeText("replay_epoch") !=
                        record.target.epoch
                    ) {
                        return@attached null
                    }
                    var current = record.pending(attached.snapshot)

                    fun guard() {
                        owner.verify()
                        if (tracker.read(owner) != record ||
                            connection.subscription?.replayEpoch != record.target.epoch
                        ) {
                            throw ApiException("核对记录已变化", 403)
                        }
                    }

                    suspend fun receipt(id: String): JSONObject? =
                        try {
                            connection.call(
                                "prompt.receipt",
                                JSONObject().put("session_id", owner.id).put("admission_id", id),
                                ::guard,
                            )
                        } catch (error: NativeGatewayRpcException) {
                            if (error.reason != "not_found") throw error
                            null
                        }
                    if (!current.old.terminal) {
                        receipt(current.target.admission.id)?.let {
                            current =
                                current.withReceipt(it, original = true)
                        }
                    }
                    if (current.newId == null &&
                        attached.snapshot.optLong("last_sequence") > current.firstSequence
                    ) {
                        val replay =
                            connection.call(
                                "session.events.since",
                                JSONObject()
                                    .put("session_id", owner.id)
                                    .put(
                                        "last_sequence",
                                        current.firstSequence,
                                    ).put("replay_epoch", current.target.epoch),
                                ::guard,
                            )
                        current = current.replay(replay)
                    }
                    if (!current.next.terminal) {
                        current.newId?.let { id ->
                            receipt(id)?.let { current = current.withReceipt(it) }
                        }
                    }
                    guard()
                    current
                }
            if (owner.allowed() && tracker.read(owner) == record) {
                tracker.hint =
                    when {
                        fresh == null -> "无法核实原会话，未重发"
                        !tracker.save(owner, fresh) -> "核对结果未能保存"
                        fresh.next == ReplacementStatus.Unknown -> "未找到新消息回执，请核对会话，原稿已保留"
                        fresh.old == ReplacementStatus.Unknown -> "尚未查到原任务结果"
                        else -> null
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            tracker.hint = owner.errorMessage(error, false)
        } finally {
            tracker.reading = false
        }
    }
}
