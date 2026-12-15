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
) {
    val submission: String get() = "review-$request"

    // A fresh private session has no copied transcript. Only the answer following the shared question belongs to this review.
    fun comparison(review: IndependentReview) =
        ParallelLane(
            request,
            review.question,
            child = session,
            watermark = 0,
            submitted = submitted,
            fileReferences = review.attachments.count { !it.isImage },
        )

    fun saved(): JSONObject =
        JSONObject()
            .put("profile", profile)
            .put("request", request)
            .put("session", session)
            .put("submitted", submitted)
            .apply { if (unavailable) put("unavailable", true) }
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
        "请根据你的岗位独立评审以下材料，说明意见、依据和需要核实的问题。\n\n" + material.ifBlank { "请评审所附文件。" },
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
                    )
                },
                decodeComposerAttachments(review.optJSONArray("files")),
            )
        }
    }

internal suspend fun prepareReviewSession(
    gateway: NativeGateway,
    lane: ReviewLane,
    auth: Long,
): String {
    val connection = gateway.open(auth)
    try {
        return attachNative(connection, null, lane.request).resumeSessionId
    } finally {
        connection.close()
    }
}
