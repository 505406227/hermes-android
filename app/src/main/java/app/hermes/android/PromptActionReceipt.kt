package app.hermes.android

import org.json.JSONObject

/** Checkpoint for a single auxiliary prompt. Never contains the body or a retry instruction. */
internal data class PromptActionReceipt(
    val session: String,
    val epoch: String,
    val sequence: Long,
    val submission: String,
    val original: String = "",
    val admission: String = "",
    val status: ActionStatus = ActionStatus.Unknown,
) {
    val label get() = status.label

    private fun JSONObject.sameSource(profile: String): Boolean =
        matchesActionOwner(profile, session) &&
            actionSignalsAgree() &&
            listOfNotNull(this, optJSONObject("ref")).all {
                (!it.has("profile_name") || it.opt("profile_name") == profile) &&
                    (!it.has("bot_profile") || it.opt("bot_profile") == profile) &&
                    (!it.has("replay_epoch") || it.opt("replay_epoch") == epoch)
            }

    fun withReceipt(
        profile: String,
        attached: NativeAttachment,
        row: JSONObject,
    ): PromptActionReceipt = consume(profile, attached, row, liveRead = false)

    private fun consume(
        profile: String,
        attached: NativeAttachment,
        row: JSONObject,
        liveRead: Boolean,
    ): PromptActionReceipt {
        if (status.terminal ||
            attached.contract != NativeChatContract.SessionAuthority ||
            attached.sessionId != session ||
            attached.snapshot.opt("replay_epoch") != epoch ||
            !attached.snapshot.sameSource(profile) ||
            !row.sameSource(profile) ||
            !attached.acceptsPromptEnvelope(row, profile, submission)
        ) {
            return this
        }
        val id = row.nativeText("admission_id")
        if (id.isBlank() || id == original || admission.isNotBlank() && id != admission) return this
        val state =
            when (row.opt("status")) {
                "admitted", "accepted" -> ActionStatus.Accepted
                "queued" -> ActionStatus.Queued
                "started", "running" -> ActionStatus.Started
                "terminal" ->
                    when (row.opt("outcome")) {
                        "completed", "complete" -> ActionStatus.Completed
                        "steered" -> if (original.isNotBlank()) ActionStatus.Steered else ActionStatus.Ended
                        "interrupted" -> ActionStatus.Stopped
                        "cancelled" -> ActionStatus.Cancelled
                        "refused", "rejected" -> ActionStatus.Refused
                        "failed", "error", "abandoned" -> ActionStatus.Failed
                        else -> ActionStatus.Ended
                    }
                else -> return this
            }
        // An undelivered steer can return to the queue. Only a fresh receipt read on this
        // exact admission can establish that, never an older pending snapshot or replay.
        val returned =
            liveRead &&
                original.isNotBlank() &&
                id == admission &&
                status == ActionStatus.Started &&
                state == ActionStatus.Queued
        return if (!returned &&
            state.ordinal < status.ordinal
        ) {
            this
        } else {
            copy(admission = id, status = state)
        }
    }

    private fun pending(
        profile: String,
        attached: NativeAttachment,
        payload: JSONObject,
    ): PromptActionReceipt {
        if (!payload.sameSource(profile)) return this
        val rows = payload.optJSONArray("pending") ?: return this
        val row =
            (0 until rows.length())
                .mapNotNull(rows::optJSONObject)
                .singleOrNull { it.opt("input_id") == submission || it.opt("submission_id") == submission } ?: return this
        return withReceipt(profile, attached, row)
    }

    fun snapshot(
        profile: String,
        attached: NativeAttachment,
        data: JSONObject,
    ): PromptActionReceipt = if (data.opt("replay_epoch") == epoch) pending(profile, attached, data) else this

    fun replay(
        profile: String,
        attached: NativeAttachment,
        page: JSONObject,
    ): PromptActionReceipt {
        if (status.terminal ||
            !page.sameSource(profile) ||
            page.optBoolean("snapshot_required") ||
            page.optBoolean("truncated") ||
            page.has("replay_epoch") &&
            page.opt("replay_epoch") != epoch
        ) {
            return this
        }
        val events = page.optJSONArray("events") ?: return this
        var result = this
        for (index in 0 until events.length()) {
            val raw = events.optJSONObject(index) ?: return this
            val event = NativeEvent.read(raw)
            if (event.sessionId != session ||
                event.epoch != epoch ||
                event.seq <= sequence ||
                event.type != "session.info"
            ) {
                continue
            }
            if (!raw.sameSource(profile) || !event.payload.sameSource(profile)) return this
            val match = pending(profile, attached, event.payload)
            if (match.admission.isBlank()) continue
            if (result.admission.isNotBlank() && result.admission != match.admission) return this
            if (match.status.ordinal > result.status.ordinal) result = match
        }
        return result
    }

    suspend fun readDetached(
        profile: String,
        readEvents: suspend (JSONObject) -> JSONObject,
        readReceipt: suspend (String) -> JSONObject,
    ): PromptActionReceipt {
        if (status.terminal || !epoch.matches(Regex("[a-f0-9]{32}")) || sequence < 0L) return this
        val origin = NativeAttachment(session, session, JSONObject().put("replay_epoch", epoch))
        val found =
            if (admission.isNotBlank()) {
                this
            } else {
                val params = JSONObject().put("session_id", session).put("replay_epoch", epoch).put("last_sequence", sequence)
                val page = readEvents(params)
                if (page.requireReplayIdentity(profile, session) != epoch) return this
                replay(profile, origin, page)
            }
        if (found.status.terminal || found.admission.isBlank()) return found
        return found.consume(profile, origin, readReceipt(found.admission), liveRead = true)
    }

    suspend fun refresh(
        connection: NativeGatewayConnection,
        attached: NativeAttachment,
        checkOwner: () -> Unit,
    ): PromptActionReceipt {
        if (status.terminal ||
            session != attached.sessionId ||
            attached.snapshot.opt("replay_epoch") != epoch
        ) {
            return this
        }

        fun guard() {
            checkOwner()
            if (connection.subscription != NativeGatewaySubscription(session, epoch)) {
                throw ApiException("会话已变化，请重新核对", 403)
            }
        }
        guard()
        var updated = snapshot(connection.profile, attached, attached.snapshot)
        val params = JSONObject().put("session_id", session)
        if (updated.admission.isBlank() && attached.snapshot.optLong("last_sequence") > sequence) {
            val page =
                connection.call(
                    "session.events.since",
                    JSONObject(params.toString())
                        .put("replay_epoch", epoch)
                        .put("last_sequence", sequence),
                    ::guard,
                )
            updated = updated.replay(connection.profile, attached, page)
        }
        if (updated.admission.isNotBlank() && !updated.status.terminal) {
            try {
                val row =
                    connection.call(
                        "prompt.receipt",
                        params.put("admission_id", updated.admission),
                        ::guard,
                    )
                updated = updated.consume(connection.profile, attached, row, liveRead = true)
            } catch (error: NativeGatewayRpcException) {
                if (error.reason != "not_found") throw error
            }
        }
        guard()
        return updated
    }

    fun json() =
        JSONObject()
            .put("session", session)
            .put("epoch", epoch)
            .put("sequence", sequence)
            .put(
                "submission",
                submission,
            ).put("original", original)
            .put("admission", admission)
            .put("status", status.name)

    companion object {
        fun start(
            attachment: NativeAttachment,
            submission: String,
            original: String = "",
        ): PromptActionReceipt? {
            val epoch = attachment.snapshot.nativeText("replay_epoch")
            val sequence = attachment.snapshot.nativeInteger("last_sequence") ?: return null
            if (attachment.contract != NativeChatContract.SessionAuthority ||
                epoch.isBlank() ||
                sequence < 0 ||
                submission.isBlank() ||
                attachment.sessionId.isBlank()
            ) {
                return null
            }
            return PromptActionReceipt(attachment.sessionId, epoch, sequence, submission, original)
        }

        fun decode(row: JSONObject?): PromptActionReceipt? =
            runCatching {
                if (row == null) return null
                PromptActionReceipt(
                    row.getString("session"),
                    row.getString("epoch"),
                    row.getLong("sequence"),
                    row.getString("submission"),
                    row.getString("original"),
                    row.getString("admission"),
                    ActionStatus.valueOf(row.getString("status")),
                ).takeIf {
                    it.session.isNotBlank() &&
                        it.epoch.isNotBlank() &&
                        it.sequence >= 0 &&
                        it.submission.isNotBlank() &&
                        (
                            it.status == ActionStatus.Unknown &&
                                it.admission.isEmpty() ||
                                it.status != ActionStatus.Unknown &&
                                it.admission.isNotBlank() &&
                                it.admission != it.original
                        )
                }
            }.getOrNull()
    }
}

internal enum class ActionStatus(
    val label: String,
    val terminal: Boolean = false,
) {
    Unknown("提交结果未确认，请刷新核对，勿重复发送"),
    Accepted("已受理，等待执行结果"),
    Queued("已排队，等待执行结果"),
    Started("执行中"),
    Completed("已完成", true),
    Steered("已作为插话转入本轮", true),
    Stopped("已停止", true),
    Cancelled("已取消", true),
    Refused("服务已拒绝执行", true),
    Failed("执行失败", true),
    Ended("已结束，原因未确认", true),
}
