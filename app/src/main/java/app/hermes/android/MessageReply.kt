package app.hermes.android

import org.json.JSONObject

/** Only the four upstream fields go over the wire. The containing account's draft store binds profile and session. */
@ConsistentCopyVisibility
data class MessageReply internal constructor(
    val author: String,
    val excerpt: String,
    val rowId: Long?,
    val messageId: String?,
) {
    internal val valid: Boolean get() =
        author in setOf("assistant", "user") &&
            excerpt.isNotBlank() &&
            excerpt == excerpt.trim() &&
            excerpt.codePointCount(0, excerpt.length) <= MAX_REPLY_EXCERPT &&
            (rowId == null || rowId > 0) &&
            (
                messageId == null ||
                    messageId.isNotBlank() &&
                    messageId.codePointCount(0, messageId.length) <= 256
            ) &&
            (rowId != null || messageId != null)

    internal fun wire(): JSONObject =
        JSONObject()
            .put("author", author)
            .put("excerpt", excerpt)
            .put("row_id", rowId)
            .put("message_id", messageId)

    override fun toString() = "MessageReply"
}

internal const val MAX_REPLY_EXCERPT = 2000

internal data class DraftReply(
    val profile: String,
    val sessionId: String,
    val message: MessageReply,
) {
    val excerpt get() = message.excerpt

    fun matches(
        bot: String?,
        id: String?,
    ): Boolean =
        nativeProfileName.matches(profile) &&
            sessionId.isNotBlank() &&
            profile == bot &&
            sessionId == id &&
            message.valid

    override fun toString() = "DraftReply"
}

internal fun JSONObject.replyQuote(): MessageReply? {
    if (keys().asSequence().any {
            it !in setOf("author", "excerpt", "row_id", "message_id")
        }
    ) {
        return null
    }
    val rowId = if (has("row_id")) nativeInteger("row_id") ?: return null else null
    val messageId = if (has("message_id")) opt("message_id") as? String ?: return null else null
    return MessageReply(nativeText("author"), nativeText("excerpt"), rowId, messageId).takeIf {
        it.valid
    }
}

internal fun JSONObject.historyReply(): MessageReply? =
    recoverableHistoryReply()?.takeIf {
        it.valid
    }

/** Never rewrite a damaged structured quote as an ordinary user turn. */
internal fun JSONObject.recoverableHistoryReply(): MessageReply? {
    val raw = opt("display_metadata")
    val metadata =
        when (raw) {
            is JSONObject -> raw
            is String ->
                runCatching { JSONObject(raw) }.getOrNull()
                    ?: return if ("reply_to" in raw) invalidDraftReply.message else null
            else -> return null
        }
    if (!metadata.has("reply_to") || metadata.isNull("reply_to")) return null
    return metadata.optJSONObject("reply_to")?.replyQuote() ?: invalidDraftReply.message
}

internal fun JSONObject.writeReply(reply: DraftReply?) {
    if (reply == null) return
    put("hasReply", true)
    put(
        "reply",
        JSONObject()
            .put(
                "profile",
                reply.profile,
            ).put("session", reply.sessionId)
            .put("message", reply.message.wire()),
    )
}

internal val invalidDraftReply = DraftReply("", "", MessageReply("", "引用已损坏，请移除后重选", null, null))

/** Preserve a corrupt marker as a blocker instead of silently sending just the body. */
internal fun JSONObject.readReply(): DraftReply? {
    if (!has("reply") && !has("hasReply")) return null
    val container = optJSONObject("reply") ?: return invalidDraftReply
    val message = container.optJSONObject("message")?.replyQuote() ?: return invalidDraftReply
    return DraftReply(container.nativeText("profile"), container.nativeText("session"), message)
        .takeIf { opt("hasReply") == true && it.matches(it.profile, it.sessionId) }
        ?: invalidDraftReply
}

internal fun ChatMsg.selectedReply(selected: String): MessageReply? {
    val id = serverId?.takeIf { it > 0L } ?: return null
    val value = selected.trim()
    if (value.isBlank() || value !in plainText || role !in setOf("assistant", "user")) return null
    val counted = value.codePointCount(0, value.length)
    val excerpt =
        if (counted <=
            MAX_REPLY_EXCERPT
        ) {
            value
        } else {
            value.substring(0, value.offsetByCodePoints(0, MAX_REPLY_EXCERPT))
        }
    return MessageReply(role, excerpt.trimEnd(), id, messageUid).takeIf { it.valid }
}

/** A structured quote can only become ordinary text after the owner explicitly chooses that action. */
internal fun SessionState.convertReplyToText(expected: DraftReply): Boolean {
    if (previewUnavailable ||
        directoryViewOnly ||
        hostedRoomKey != null ||
        queue.draftReply != expected ||
        !expected.matches(botProfile, sessionId)
    ) {
        return false
    }
    return saveComposer(queue.copy(draftReply = null), quotedPassage(expected.excerpt) + input)
}

internal val ComposerQueue.hasSources: Boolean get() = draftReferences != null || draftReply != null
internal val QueuedPrompt.hasSources: Boolean get() = references != null || reply != null

internal fun ComposerQueue.clearSources() = copy(draftReferences = null, draftReply = null)
