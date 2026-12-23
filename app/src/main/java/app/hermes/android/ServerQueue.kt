package app.hermes.android

import org.json.JSONObject

/** A ref can carry the owner and repeat wire fields. Never let it contradict the reviewed admission. */
internal fun JSONObject.matchesQueueScope(
    parent: String,
    epoch: String,
): Boolean {
    val ref = optJSONObject("ref") ?: return false
    if (!actionSignalsAgree() ||
        ref.opt("session_id") != parent ||
        has("session_id") &&
        opt("session_id") != parent ||
        listOf(this, ref).any { it.has("replay_epoch") && it.opt("replay_epoch") != epoch }
    ) {
        return false
    }
    if (has("profile_id") && ref.has("profile_id") && opt("profile_id") != ref.opt("profile_id")) return false
    if (has("profile") && ref.has("profile") && opt("profile") != ref.opt("profile")) return false
    return listOf(
        "admission_id",
        "input_id",
        "submission_id",
        "sequence",
        "authority_epoch",
        "execution_generation",
        "status",
        "outcome",
        "instance_id",
        "execution_state",
        "revision",
        "queue_held",
        "automation",
    ).all { field -> !ref.has(field) || has(field) && ref.opt(field) == opt(field) }
}

/** profile_id may contain a home path. Use it only as an opaque witness, never as a label. */
internal data class QueueIdentity(
    val profile: String,
    val sequence: Long,
    val authorityEpoch: Long,
    val generation: Long?,
    val automation: Boolean,
) {
    companion object {
        fun read(row: JSONObject): QueueIdentity? {
            val profile = row.optJSONObject("ref")?.nativeText("profile_id")?.takeIf(String::isNotBlank) ?: return null
            val sequence = row.nativeInteger("sequence")?.takeIf { it >= 0 } ?: return null
            val authority = row.nativeInteger("authority_epoch")?.takeIf { it >= 0 } ?: return null
            val generation = row.nativeInteger("execution_generation")?.takeIf { it >= 0 }
            if (row.opt("status") in setOf("started", "unknown") &&
                generation == null ||
                !row.isNull("execution_generation") &&
                generation == null ||
                row.has("automation") &&
                row.opt("automation") !is Boolean
            ) {
                return null
            }
            return QueueIdentity(phoneTextDigest(profile), sequence, authority, generation, row.opt("automation") == true)
        }
    }
}

internal data class ServerQueueRow(
    val id: String,
    val inputId: String,
    val text: String,
    val status: String,
    val transferring: Boolean,
    val canEdit: Boolean,
    val canSteer: Boolean,
    val canCancel: Boolean = status in setOf("queued", "started"),
    val isLostUnknown: Boolean = status == "unknown",
    val identity: QueueIdentity? = null,
) {
    val fingerprint: String?
        get() =
            identity?.let {
                phoneTextDigest(taskKey(id, inputId, text, it.profile, it.sequence.toString(), it.authorityEpoch.toString()))
            }

    val label: String
        get() =
            when {
                transferring -> "转入执行中"
                status == "queued" -> "服务器排队"
                status == "started" -> "执行中"
                status == "unknown" -> "状态待核对（已暂停队列）"
                else -> "待核对"
            }
}

internal data class ServerQueue(
    val sessionId: String,
    val epoch: String,
    val running: NativeAdmission?,
    val held: Boolean,
    val rows: List<ServerQueueRow>,
    val authorityEpoch: Long? = null,
    val generation: Long? = null,
    val supportsHold: Boolean = false,
    val hidden: Map<String, QueueIdentity?> = emptyMap(),
    val hiddenUnknown: Boolean = false,
) {
    val verified: Boolean
        get() =
            authorityEpoch != null &&
                generation != null &&
                rows.all { it.identity != null && it.inputId.isNotBlank() } &&
                hidden.values.none { it == null } &&
                (rows.map { it.identity?.profile } + hidden.values.map { it?.profile }).distinct().size <= 1

    val lostUnknownRows: List<ServerQueueRow>
        get() = rows.filter { it.isLostUnknown }

    val hasLostUnknownRows: Boolean
        get() = hiddenUnknown || rows.any { it.isLostUnknown }

    /** Upstream rule: a lost `unknown` row or a Stop `hold_queue` parks the FIFO until resolved/resumed. */
    val isPausedOrHeld: Boolean
        get() = held || hasLostUnknownRows

    fun accepts(action: QueueChange): Boolean {
        if (!verified || sessionId != action.sessionId || epoch != action.epoch) return false
        val actual = rows.singleOrNull { it.id == action.row.id } ?: return false
        return actual == action.row &&
            actual.status == "queued" &&
            !actual.transferring &&
            if (action.edit != null) {
                actual.canEdit &&
                    action.edit.admissionId == actual.id &&
                    action.edit.source == actual.fingerprint &&
                    action.edit.text.isNotBlank() &&
                    action.edit.text != actual.text &&
                    action.edit.submissionId.isNotBlank() &&
                    action.edit.compatible(sessionId, epoch)
            } else {
                actual.canSteer && running != null && running == action.running && !isPausedOrHeld
            }
    }

    fun sameAuthority(other: ServerQueue): Boolean =
        sessionId == other.sessionId &&
            epoch == other.epoch &&
            authorityEpoch == other.authorityEpoch &&
            verified &&
            other.verified

    fun canRelease(): Boolean = verified && supportsHold && held && !hasLostUnknownRows && rows.none { it.transferring }

    fun canSettle(row: ServerQueueRow): Boolean {
        val identity = row.identity ?: return false
        if (!verified || rows.singleOrNull { it.id == row.id } != row || row.transferring || identity.automation) return false
        if (row.status == "queued") return row.canCancel && identity.generation == null
        val claim = identity.generation ?: return false
        // A grouped claim is one execution. Never settle an undisclosed member on a user's behalf.
        if (hidden.values.any { it?.generation == claim } ||
            rows.any { it.identity?.generation == claim && (it.identity.automation || it.transferring) }
        ) {
            return false
        }
        return row.isLostUnknown || row.status == "started" && row.canCancel && generation == claim
    }

    fun acceptsResume(request: QueueResumeRequest): Boolean = sessionId == request.sessionId && epoch == request.epoch && canRelease()

    fun acceptsCancel(request: QueueCancelRequest): Boolean {
        if (sessionId != request.sessionId || epoch != request.epoch) return false
        val actual = rows.singleOrNull { it.id == request.admissionId } ?: return false
        return actual.canCancel && canSettle(actual)
    }

    fun acceptsResolveUnknown(request: QueueResolveUnknownRequest): Boolean {
        if (sessionId != request.sessionId || epoch != request.epoch) return false
        val actual = rows.singleOrNull { it.id == request.admissionId } ?: return false
        return actual.isLostUnknown && canSettle(actual) && actual.identity?.generation == request.generation
    }
}

/** Only displayable pending input is public. A hidden/foreign row is never a candidate, even with controls. */
internal fun NativeAttachment.serverQueue(): ServerQueue? {
    if (contract != NativeChatContract.SessionAuthority) return null
    val source = snapshot.optJSONArray("pending") ?: return null
    val epoch = snapshot.nativeText("replay_epoch").takeIf(String::isNotBlank) ?: return null
    val active = snapshot.activeAdmission(sessionId)
    if (snapshot.has("session_id") && snapshot.opt("session_id") != sessionId || snapshot.hasReceiptError()) return null
    val ids = mutableSetOf<String>()
    val hidden = mutableMapOf<String, QueueIdentity?>()
    var hiddenUnknown = false
    val rows =
        buildList {
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: return null
                if (!item.matchesQueueScope(sessionId, epoch)) return null
                val id = item.nativeText("admission_id")
                if (id.isBlank() || !ids.add(id)) return null
                val inputId = item.nativeText("input_id")
                val status = item.nativeText("status")
                if (status !in setOf("queued", "started", "unknown")) return null
                val identity = QueueIdentity.read(item)
                if (item.nativeText("display_kind") == "hidden") {
                    hidden[id] = identity
                    if (status == "unknown") hiddenUnknown = true
                    continue
                }
                if (item.has("steering") && item.opt("steering") !is Boolean) return null
                val transferring = item.opt("steering") == true
                val text = item.nativeText("text")
                val offered = item.optJSONArray("controls")

                fun offered(name: String): Boolean = offered != null && (0 until offered.length()).any { offered.opt(it) == name }
                val editable =
                    status == "queued" &&
                        !transferring &&
                        !item.optBoolean("automation") &&
                        inputId.isNotBlank() &&
                        text.isNotBlank()
                add(
                    ServerQueueRow(
                        id = id,
                        inputId = inputId,
                        text = text,
                        status = status,
                        transferring = transferring,
                        canEdit = editable && offered("replace"),
                        canSteer = editable && offered("steer") && active != null && !queueHeld,
                        canCancel = status in setOf("queued", "started") && !transferring && !item.optBoolean("automation"),
                        isLostUnknown = status == "unknown",
                        identity = identity,
                    ),
                )
            }
        }
    return ServerQueue(
        sessionId,
        epoch,
        active,
        queueHeld,
        rows,
        snapshot.nativeInteger("authority_epoch")?.takeIf { it >= 0 },
        snapshot.nativeInteger("execution_generation")?.takeIf { it >= 0 },
        supportsHoldQueue,
        hidden.toMap(),
        hiddenUnknown,
    )
}

/** Persist the replacement identity *before* writing. Only another explicit confirmation can retry the same edit. */
internal data class ServerQueueEdit(
    val admissionId: String,
    val text: String,
    val submissionId: String,
    val attempted: Boolean = false,
    val receipt: PromptActionReceipt? = null,
    val epoch: String = "",
    val source: String? = null,
) {
    fun compatible(
        session: String,
        epoch: String,
    ): Boolean =
        (this.epoch.isBlank() || this.epoch == epoch) &&
            (
                receipt?.let {
                    it.session == session &&
                        it.epoch == epoch &&
                        it.submission == submissionId &&
                        it.original == admissionId &&
                        it.status == ActionStatus.Unknown
                } ?: !attempted
            )

    fun encode(): String =
        JSONObject()
            .put("row", admissionId)
            .put("text", text)
            .put(
                "id",
                submissionId,
            ).put("attempted", attempted)
            .put("receipt", receipt?.json())
            .put("epoch", epoch)
            .put("source", source)
            .toString()

    companion object {
        fun decode(raw: String?): ServerQueueEdit? =
            runCatching {
                val json = JSONObject(raw ?: return null)
                ServerQueueEdit(
                    json.getString("row"),
                    json.getString("text"),
                    json.getString("id"),
                    json.getBoolean("attempted") || json.has("receipt"),
                    PromptActionReceipt.decode(json.optJSONObject("receipt")),
                    json.nativeText("epoch"),
                    json.nativeText("source").takeIf(String::isNotBlank),
                ).takeIf { it.admissionId.isNotBlank() && it.submissionId.isNotBlank() }
            }.getOrNull()
    }
}

internal data class QueueChange(
    val sessionId: String,
    val epoch: String,
    val row: ServerQueueRow,
    val running: NativeAdmission?,
    val edit: ServerQueueEdit?,
) {
    val method: String get() = if (edit == null) "prompt.steer_queued" else "prompt.replace_queued"

    fun params(): JSONObject =
        JSONObject().put("session_id", sessionId).put("admission_id", row.id).apply {
            // The gateway preserves any reply_to and clarification settings on the original row.
            edit?.let { put("submission_id", it.submissionId).put("text", it.text) }
        }

    fun acknowledged(reply: JSONObject): Boolean {
        if (reply.has("error") ||
            !reply.matchesQueueScope(sessionId, epoch)
        ) {
            return false
        }
        val expected = row.identity ?: return false
        val actual = QueueIdentity.read(reply) ?: return false
        if (actual.profile != expected.profile) return false
        val id = reply.nativeText("admission_id")
        val status = reply.nativeText("status")
        return if (edit != null) {
            id.isNotBlank() &&
                id != row.id &&
                status in setOf("queued", "started", "terminal") &&
                actual.sequence > expected.sequence &&
                reply.matchesExpectedSubmissionId("input_id", edit.submissionId) &&
                reply.matchesExpectedSubmissionId("submission_id", edit.submissionId)
        } else {
            id == row.id &&
                actual.sequence == expected.sequence &&
                running != null &&
                reply.nativeInteger("execution_generation") == running.generation &&
                (status == "started" || status == "terminal" && reply.opt("outcome") == "steered")
        }
    }
}

/**
 * Releases a durable server-side queue hold (`prompt.resume_queue`, `gateway/session_queue_hold.py:226`)
 * created when an explicit Stop carried `hold_queue = true`.
 */
internal data class QueueResumeRequest(
    val sessionId: String,
    val epoch: String,
) {
    init {
        require(sessionId.isNotBlank()) { "会话编号不能为空" }
    }

    val method: String get() = "prompt.resume_queue"

    fun params(): JSONObject = JSONObject().put("session_id", sessionId)

    fun acknowledged(reply: JSONObject): Boolean {
        if (reply.has("error") || !reply.matchesQueueScope(sessionId, epoch)) return false
        return reply.nativeText("instance_id").isNotBlank() &&
            reply.nativeInteger("revision")?.let { it >= 0 } == true &&
            reply.opt("execution_state") in setOf("idle", "running", "waiting", "terminal") &&
            (!reply.has("queue_held") || reply.opt("queue_held") == false)
    }
}

/**
 * Cancels a queued or started server admission (`prompt.cancel`, `discard-lost-prompt.ts:50`).
 */
internal data class QueueCancelRequest(
    val sessionId: String,
    val epoch: String,
    val admissionId: String,
) {
    init {
        require(sessionId.isNotBlank() && admissionId.isNotBlank()) { "会话与排队条目编号不能为空" }
    }

    val method: String get() = "prompt.cancel"

    fun params(): JSONObject =
        JSONObject()
            .put("session_id", sessionId)
            .put("admission_id", admissionId)

    fun acknowledged(reply: JSONObject): Boolean {
        if (reply.has("error") || !reply.matchesQueueScope(sessionId, epoch)) return false
        return reply.opt("admission_id") == admissionId &&
            reply.opt("status") in setOf("started", "terminal")
    }
}

/**
 * Resolves a lost execution. The owner may settle a captured result or mark the claim interrupted.
 * Other members of the same claim settle with it and the server may start the next queued input.
 */
internal data class QueueResolveUnknownRequest(
    val sessionId: String,
    val epoch: String,
    val admissionId: String,
    val generation: Long,
) {
    init {
        require(sessionId.isNotBlank() && admissionId.isNotBlank() && generation >= 0) { "缺少原任务的执行信息" }
    }

    val method: String get() = "prompt.resolve_unknown"

    fun params(): JSONObject =
        JSONObject()
            .put("session_id", sessionId)
            .put("admission_id", admissionId)
            .put("execution_generation", generation)

    fun acknowledged(reply: JSONObject): Boolean {
        if (reply.has("error") || !reply.matchesQueueScope(sessionId, epoch)) return false
        return reply.opt("admission_id") == admissionId &&
            reply.nativeInteger("execution_generation") == generation &&
            reply.opt("status") == "terminal" &&
            reply.opt("outcome") in setOf("completed", "interrupted")
    }
}
