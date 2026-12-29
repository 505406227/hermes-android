package app.hermes.android

import org.json.JSONObject

/** A created private session has no first accepted input yet. Never keep a copy of its old device data here. */
internal data class FirstPhoneInput(
    val scope: String,
    val original: String,
    val attempt: String,
) {
    fun belongsTo(
        account: String,
        profile: String?,
        sid: String?,
    ): Boolean = !profile.isNullOrBlank() && !sid.isNullOrBlank() && scope == scopeOf(account, profile, sid)

    fun encode() = JSONObject().put("scope", scope).put("original", original).put("attempt", attempt)

    fun afterCheckpoint(
        key: String,
        next: NativeCheckpoint,
    ): FirstPhoneInput? = takeUnless { attempt == key && next.admissionId.isNotBlank() }

    companion object {
        private fun scopeOf(
            account: String,
            profile: String,
            sid: String,
        ) = phoneTextDigest("${account.length}:$account:${profileSessionKey(profile, sid)}")

        fun created(
            account: String,
            profile: String,
            sid: String,
            submission: String,
        ) = FirstPhoneInput(scopeOf(account, profile, sid), submission, submission)

        fun decode(value: JSONObject?): FirstPhoneInput? =
            runCatching {
                if (value == null) return null
                FirstPhoneInput(
                    value.getString("scope"),
                    value.getString("original"),
                    value.getString("attempt"),
                ).takeIf {
                    it.scope.isNotBlank() && it.original.isNotBlank() && it.attempt.isNotBlank()
                }
            }.getOrNull()
    }
}

internal class FirstPhoneInputChanged : ApiException("会话已有变化，请核对后再发，原稿已保留", maybeAccepted = false)

internal fun JSONObject.hasInputActivity(): Boolean =
    opt("running") == true ||
        (nativeInteger("message_count") ?: 0L) > 0 ||
        listOf("messages", "pending", "prompts").any { (optJSONArray(it)?.length() ?: 0) > 0 }

internal data class BoundPhoneInput(
    val pending: FirstPhoneInput?,
    val checkpoint: NativeCheckpoint,
)

internal fun NativeCheckpoint.bindPhoneInput(
    account: String,
    profile: String,
    attached: NativeAttachment,
    submission: String,
    created: Boolean,
    previous: FirstPhoneInput?,
    ordinary: PhonePromptPreview?,
    ordinaryPromptFingerprint: String? = null,
): BoundPhoneInput {
    // A potentially submitted turn can only use its original body and submission identity for reconciliation.
    if (hasSubmissionRisk) return BoundPhoneInput(previous?.afterCheckpoint(submission, this), this)
    if (attached.contract != NativeChatContract.SessionAuthority || !created && previous == null) {
        return BoundPhoneInput(null, this)
    }
    val marker =
        previous ?: FirstPhoneInput.created(account, profile, attached.sessionId, submission)
    if (!marker.belongsTo(account, profile, attached.sessionId)) throw FirstPhoneInputChanged()
    val snapshot = attached.snapshot
    // Both pinned gateways return a resume snapshot on create as well. Another device may have sent first.
    if (snapshot.hasInputActivity()) {
        if (ordinary == null) throw FirstPhoneInputChanged()
        return BoundPhoneInput(
            null,
            copy(
                phonePrompt = ordinary.forMessage(attachments.any { it.isImage }),
                phonePromptFingerprint = ordinaryPromptFingerprint,
                phonePromptFirst = false,
                locationUse = ordinary.locationUse,
            ),
        )
    }
    if (snapshot.opt("running") != false ||
        snapshot.nativeInteger("message_count") != 0L ||
        snapshot.optJSONArray("messages")?.length() != 0 ||
        snapshot.optJSONArray("pending")?.length() != 0 ||
        snapshot.optBoolean("messages_omitted")
    ) {
        throw FirstPhoneInputChanged()
    }
    return BoundPhoneInput(marker.copy(attempt = submission), this)
}
