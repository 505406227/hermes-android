package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ReviewDraft(
    val material: String,
    val first: String = "",
    val second: String = "",
    val attachments: List<ComposerAttachment> = emptyList(),
) {
    fun saved(): JSONObject =
        JSONObject()
            .put("material", material)
            .put("first", first)
            .put("second", second)
            .put("files", attachments.toAttachmentJson())
}

internal data class ReviewLane(
    val profile: String,
    val request: String,
    val session: String? = null,
    val submitted: Boolean = false,
    val unavailable: Boolean = false,
    val awaitingReceipt: Boolean = false,
) {
    val submission: String get() = "review-$request"

    // A fresh private session has no copied transcript. Only the answer following the shared question belongs to this review.
    fun comparison(review: IndependentReview) =
        ParallelLane(
            request,
            review.question,
            child = session,
            watermark = 0,
            submitted = submitted || awaitingReceipt,
            fileReferences = review.attachments.count { !it.isImage },
        )

    fun saved(): JSONObject =
        JSONObject()
            .put("profile", profile)
            .put("request", request)
            .put("session", session)
            .put("submitted", submitted)
            .apply {
                if (unavailable) put("unavailable", true)
                if (awaitingReceipt) put("awaiting_receipt", true)
            }
}

internal data class IndependentReview(
    val id: String,
    val question: String,
    val lanes: List<ReviewLane>,
    val attachments: List<ComposerAttachment> = emptyList(),
) {
    fun saved(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("question", question)
            .put(
                "lanes",
                JSONArray(
                    lanes.map {
                        it.saved()
                    },
                ),
            ).put("files", attachments.toAttachmentJson())
}

internal fun newIndependentReview(
    draft: ReviewDraft,
    allowed: List<String>,
): IndependentReview {
    val seats = listOf(draft.first, draft.second)
    require(seats.distinct().size == 2 && seats.all { nativeProfileName.matches(it) && it in allowed }) { "请选择两位不同的可用 Bot" }
    val material = draft.material.trim()
    require((material.isNotEmpty() || draft.attachments.isNotEmpty()) && validWorkgroupText(material, MAX_REVIEW_MATERIAL, false)) {
        "请填写评审材料或选择附件"
    }
    return IndependentReview(
        UUID.randomUUID().toString(),
        if (material.isBlank()) "请独立评审所附文件。" else "请独立评审以下材料。\n\n$material",
        seats.map { ReviewLane(it, UUID.randomUUID().toString()) },
        draft.attachments.toList(),
    )
}

internal const val MAX_REVIEW_MATERIAL = 16000

internal fun readIndependentReviews(raw: String?): List<IndependentReview> =
    if (raw == null) {
        emptyList()
    } else {
        groupObjects(JSONArray(raw)).map { review ->
            IndependentReview(
                review.getString("id"),
                review.getString("question"),
                groupObjects(review.getJSONArray("lanes")).map {
                    ReviewLane(
                        it.getString("profile"),
                        it.getString("request"),
                        it.opt("session") as? String,
                        it.getBoolean("submitted"),
                        it.optBoolean("unavailable"),
                        it.optBoolean("awaiting_receipt"),
                    )
                },
                decodeComposerAttachments(review.optJSONArray("files")),
            )
        }
    }

/**
 * One consent, one conversation. Persist intent before handing the turn to the regular sender.
 * Losing an acknowledgement leaves an inspectable lane, never permission to submit it again.
 */
internal class ReviewDelivery(
    original: ReviewLane,
    private val permitted: (String?) -> Boolean,
    private val sameRoute: () -> Boolean,
    private val persist: (ReviewLane, ReviewLane) -> Unit,
) {
    var lane = original
        private set

    private fun update(next: ReviewLane) {
        persist(lane, next)
        lane = next
    }

    fun arm(): Boolean {
        if (lane.unavailable ||
            lane.submitted ||
            lane.awaitingReceipt ||
            lane.session != null ||
            !permitted(null) ||
            !sameRoute()
        ) {
            return false
        }
        update(lane.copy(awaitingReceipt = true))
        return true
    }

    fun canSend(): Boolean = lane.awaitingReceipt && !lane.unavailable && !lane.submitted && sameRoute() && permitted(lane.session)

    /** The new chat's durable identity must be recorded before any media upload or prompt. */
    fun attach(
        profile: String,
        session: String,
    ) {
        if (profile != lane.profile ||
            session.isBlank() ||
            session.sessionProfile() != null ||
            lane.session?.let { it != session } == true ||
            !canSend() ||
            !permitted(session)
        ) {
            throw ApiException("评审会话已变化。请核对记录。", 409)
        }
        if (lane.session == null) update(lane.copy(session = session))
    }

    fun notStarted() {
        if (lane.awaitingReceipt && lane.session == null && permitted(null)) {
            update(lane.copy(awaitingReceipt = false))
        }
    }

    /** Only a confirmed admission, never a transport return value, marks a question as sent. */
    fun acknowledge(result: Result<Unit>): Boolean {
        val id = lane.session ?: return false
        if (result.isFailure || !lane.awaitingReceipt || !permitted(id)) return false
        update(lane.copy(submitted = true, awaitingReceipt = false))
        return true
    }
}

internal fun reviewSourceKey(location: TaskLocation): String? =
    location.historySessionId?.takeIf { it.isNotBlank() && it.sessionProfile() == null }?.let {
        "private:" + profileSessionKey(location.owner.profile, it)
    }
