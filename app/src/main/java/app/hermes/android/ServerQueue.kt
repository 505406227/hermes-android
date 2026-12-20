package app.hermes.android

import org.json.JSONObject

internal data class ServerQueueRow(
    val id: String,
    val inputId: String,
    val text: String,
    val status: String,
    val transferring: Boolean,
    val canEdit: Boolean,
    val canSteer: Boolean,
) {
    val label: String
        get() =
            when {
                transferring -> "转入执行中"
                status == "queued" -> "服务器排队"
                status == "started" -> "执行中"
                else -> "待核对"
            }
}

internal data class ServerQueue(
    val sessionId: String,
    val epoch: String,
    val running: NativeAdmission?,
    val held: Boolean,
    val rows: List<ServerQueueRow>,
) {
    fun accepts(action: QueueChange): Boolean {
        if (sessionId != action.sessionId || epoch != action.epoch) return false
        val actual = rows.singleOrNull { it.id == action.row.id } ?: return false
        return actual == action.row &&
            actual.status == "queued" &&
            !actual.transferring &&
            if (action.edit != null) {
                actual.canEdit &&
                    action.edit.admissionId == actual.id &&
                    action.edit.text.isNotBlank() &&
                    action.edit.text != actual.text &&
                    action.edit.submissionId.isNotBlank() &&
                    action.edit.compatible(sessionId, epoch)
            } else {
                actual.canSteer && running != null && running == action.running && !held
            }
    }
}

/** Only displayable pending input is public. A hidden/foreign row is never a candidate, even with controls. */
internal fun NativeAttachment.serverQueue(): ServerQueue? {
    if (contract != NativeChatContract.SessionAuthority) return null
    val source = snapshot.optJSONArray("pending") ?: return null
    val epoch = snapshot.nativeText("replay_epoch").takeIf(String::isNotBlank) ?: return null
    val active = snapshot.activeAdmission(sessionId)
    val ids = mutableSetOf<String>()
    val rows =
        buildList {
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: return null
                if (item.optJSONObject("ref")?.opt("session_id") != sessionId) return null
                val id = item.nativeText("admission_id")
                if (id.isBlank() || !ids.add(id)) return null
                if (item.nativeText("display_kind") == "hidden") continue
                val inputId = item.nativeText("input_id")
                val status = item.nativeText("status")
                if (status !in setOf("queued", "started", "unknown")) continue
                val transferring = item.optBoolean("steering")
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
                        id,
                        inputId,
                        text,
                        status,
                        transferring,
                        canEdit = editable && offered("replace"),
                        canSteer = editable && offered("steer") && active != null && !queueHeld,
                    ),
                )
            }
        }
    return ServerQueue(sessionId, epoch, active, queueHeld, rows)
}

/** Persist the replacement identity *before* writing. Only another explicit confirmation can retry the same edit. */
internal data class ServerQueueEdit(
    val admissionId: String,
    val text: String,
    val submissionId: String,
    val attempted: Boolean = false,
    val receipt: PromptActionReceipt? = null,
    val epoch: String = "",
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
            reply.hasReceiptError() ||
            reply.optJSONObject("ref")?.opt("session_id") != sessionId
        ) {
            return false
        }
        val id = reply.nativeText("admission_id")
        val status = reply.nativeText("status")
        return if (edit != null) {
            id.isNotBlank() &&
                id != row.id &&
                status in setOf("queued", "started", "terminal", "accepted") &&
                reply.matchesExpectedSubmissionId("input_id", edit.submissionId) &&
                reply.matchesExpectedSubmissionId("submission_id", edit.submissionId)
        } else {
            id == row.id &&
                running != null &&
                reply.nativeInteger("execution_generation") == running.generation &&
                (status == "started" || status == "terminal" && reply.opt("outcome") == "steered")
        }
    }
}
