package app.hermes.android

import org.json.JSONObject

internal fun String.canReplaceTurn(): Boolean = isNotBlank() && trimStart().first() !in setOf('/', '!') && '\u0000' !in this

internal data class ReplacementRequest(
    val target: RunningTarget,
    val input: String,
    val submissionId: String,
) {
    fun params(): JSONObject =
        JSONObject()
            .put("session_id", target.sessionId)
            .put("text", input.trim())
            .put("submission_id", submissionId)
            .put("interrupt_admission_id", target.admission.id)

    fun confirmedAgainst(attached: NativeAttachment): ReplacementRecord? {
        val snapshot = attached.snapshot
        if (!params().validReplacementSubmit() ||
            attached.contract != NativeChatContract.SessionAuthority ||
            target.sessionId != attached.sessionId ||
            !snapshot.matchesActionOwner(target.profile, target.sessionId) ||
            !snapshot.actionSignalsAgree() ||
            target.epoch != snapshot.nativeText("replay_epoch") ||
            target.epoch.isBlank() ||
            attached.queueHeld ||
            snapshot.activeAdmission(target.sessionId) != target.admission
        ) {
            return null
        }
        val sequence = snapshot.nativeInteger("last_sequence")?.takeIf { it >= 0 } ?: return null
        return ReplacementRecord(target, sequence, submissionId, phoneTextDigest(input))
    }
}

internal fun JSONObject.validReplacementSubmit(): Boolean =
    length() == 4 &&
        nativeText("session_id").isNotBlank() &&
        nativeText("text").canReplaceTurn() &&
        nativeText("submission_id").isNotBlank() &&
        nativeText("interrupt_admission_id").isNotBlank() &&
        opt("submission_id") != opt("interrupt_admission_id")

internal enum class ReplacementStatus(
    val label: String,
    val terminal: Boolean = false,
) {
    Unknown("待核对"),
    Queued("已排队"),
    Accepted("已接收"),
    Started("执行中"),
    Completed("已完成", true),
    Stopped("已停止", true),
    Failed("未成功", true),
    Ended("已结束，原因未确认", true),
}

/** A checkpoint can only be reconciled with owner receipts. It contains no resubmittable body. */
internal data class ReplacementRecord(
    val target: RunningTarget,
    val firstSequence: Long,
    val submissionId: String,
    val draftDigest: String,
    val newId: String? = null,
    val next: ReplacementStatus = ReplacementStatus.Unknown,
    val old: ReplacementStatus = ReplacementStatus.Unknown,
) {
    val unresolved get() = next == ReplacementStatus.Unknown || !old.terminal

    fun belongsTo(
        profile: String,
        sessionId: String,
    ) = target.profile == profile && target.sessionId == sessionId

    fun replay(snapshot: JSONObject): ReplacementRecord {
        if (newId != null || snapshot.opt("replay_epoch") != target.epoch) return this
        val query =
            DetachedPrompt(
                target.profile,
                target.sessionId,
                submissionId,
                NativeCheckpoint(target.epoch, firstSequence, maybeAccepted = true),
            )
        val found = query.findAdmission(snapshot) ?: return this
        if (found == target.admission.id) return this
        // A pending event can identify an admission. Confirm its current state independently.
        return copy(newId = found)
    }

    suspend fun inspect(
        current: () -> Boolean,
        events: suspend (JSONObject) -> JSONObject,
        receipt: suspend (String) -> JSONObject,
    ): ReplacementRecord {
        fun guard() {
            if (!current()) throw NativeTurnUnconfirmed()
        }

        suspend fun fetch(id: String): JSONObject? {
            guard()
            return try {
                receipt(id).also { guard() }
            } catch (error: NativeGatewayRpcException) {
                if (error.reason != "not_found") throw error
                null
            }
        }

        var result = this
        if (!old.terminal) {
            fetch(target.admission.id)?.let { result = result.withReceipt(it, original = true) }
        }
        if (result.newId == null) {
            guard()
            val query =
                DetachedPrompt(
                    target.profile,
                    target.sessionId,
                    submissionId,
                    NativeCheckpoint(target.epoch, firstSequence, maybeAccepted = true),
                )
            val page = events(query.replayParams())
            guard()
            result = result.replay(page)
        }
        if (!result.next.terminal) {
            result.newId?.let { id -> fetch(id)?.let { result = result.withReceipt(it) } }
        }
        guard()
        return result
    }

    fun withReceipt(
        value: JSONObject,
        original: Boolean = false,
    ): ReplacementRecord {
        val witness = NativeAttachment(target.sessionId, target.sessionId, JSONObject())
        if (!witness.acceptsPromptEnvelope(value, target.profile, if (original) "" else submissionId) ||
            listOfNotNull(value, value.optJSONObject("ref")).any {
                it.has("replay_epoch") &&
                    it.opt("replay_epoch") != target.epoch ||
                    it.has("interrupt_admission_id") &&
                    it.opt("interrupt_admission_id") != target.admission.id
            }
        ) {
            return this
        }
        val id = value.nativeText("admission_id").takeIf(String::isNotBlank) ?: return this
        if (original) {
            if (id != target.admission.id ||
                value.nativeInteger("execution_generation") != target.admission.generation ||
                old.terminal
            ) {
                return this
            }
        } else if (id == target.admission.id ||
            newId != null &&
            id != newId ||
            next.terminal
        ) {
            return this
        }
        val status =
            when (value.opt("status")) {
                "queued" -> ReplacementStatus.Queued
                "accepted" -> ReplacementStatus.Accepted
                "started" -> ReplacementStatus.Started
                "terminal" ->
                    when (nativeOutcome(value.nativeText("outcome"))) {
                        "completed" -> ReplacementStatus.Completed
                        "cancelled", "interrupted" -> ReplacementStatus.Stopped
                        "failed" -> ReplacementStatus.Failed
                        else -> ReplacementStatus.Ended
                    }
                else -> return this
            }
        return if (original) copy(old = status) else copy(newId = id, next = status)
    }

    fun encode(): String =
        JSONObject()
            .put("profile", target.profile)
            .put("session", target.sessionId)
            .put(
                "epoch",
                target.epoch,
            ).put("admission", target.admission.id)
            .put("generation", target.admission.generation)
            .put(
                "sequence",
                firstSequence,
            ).put("submission", submissionId)
            .put("digest", draftDigest)
            .put("newId", newId)
            .put("next", next.name)
            .put("old", old.name)
            .toString()

    companion object {
        fun decode(raw: String?): ReplacementRecord? =
            runCatching {
                val json = JSONObject(raw ?: return null)
                val target =
                    RunningTarget(
                        json.getString("profile"),
                        json.getString("session"),
                        json.getString("epoch"),
                        NativeAdmission(json.getString("admission"), json.getLong("generation")),
                    )
                ReplacementRecord(
                    target,
                    json.getLong("sequence"),
                    json.getString("submission"),
                    json.getString("digest"),
                    json.nativeText("newId").ifBlank {
                        null
                    },
                    ReplacementStatus.valueOf(json.getString("next")),
                    ReplacementStatus.valueOf(json.getString("old")),
                ).takeIf {
                    target.sessionId.isNotBlank() &&
                        target.epoch.isNotBlank() &&
                        target.admission.id.isNotBlank() &&
                        target.admission.generation >= 0 &&
                        it.submissionId.isNotBlank() &&
                        it.firstSequence >= 0 &&
                        it.newId != target.admission.id &&
                        (it.next == ReplacementStatus.Unknown || it.newId != null)
                }
            }.getOrNull()
    }
}
