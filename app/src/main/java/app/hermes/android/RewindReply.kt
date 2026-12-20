package app.hermes.android

internal const val REWIND_REPLY_UNAVAILABLE = "无法核实原消息引用，未继续回退或发送。请先载入原文并核对当前服务"

/** Bind the quote to its original physical session before any asynchronous work starts. */
internal fun ChatMsg.rewriteReply(owner: SessionState): DraftReply? =
    replyTo?.let { DraftReply(owner.botProfile.orEmpty(), owner.sessionId.orEmpty(), it) }

internal fun DraftReply.belongsToRewind(
    key: SessionWriteKey,
    targetId: Long,
): Boolean =
    matches(key.profile, key.physicalSessionId) &&
        targetId > 0L &&
        (message.rowId == null || message.rowId < targetId)

/**
 * The source must survive the cut. A uid-only quote needs a unique resolved row.
 * For a paged-out row, the server read also checks Bot, physical session and row id.
 */
internal suspend fun DraftReply.verifyBeforeRewind(
    key: SessionWriteKey,
    targetId: Long,
    rows: List<ChatMsg>,
    current: () -> Boolean,
    expand: suspend (Long) -> SessionMessage?,
): Boolean {
    if (!belongsToRewind(key, targetId) || !current()) return false
    val quote = message
    val candidates =
        rows.filter {
            if (quote.rowId != null) it.serverId == quote.rowId else it.messageUid == quote.messageId
        }
    if (candidates.size > 1) return false
    val loaded = candidates.singleOrNull()
    val id = quote.rowId ?: loaded?.serverId ?: return false
    if (id <= 0 || id >= targetId) return false
    if (loaded != null) {
        if (loaded.role != quote.author ||
            quote.messageId != null &&
            loaded.messageUid != null &&
            loaded.messageUid != quote.messageId
        ) {
            return false
        }
        if (quote.excerpt in loaded.plainText &&
            (quote.messageId == null || loaded.messageUid == quote.messageId)
        ) {
            return current()
        }
    }
    val source = expand(id) ?: return false
    return current() &&
        source.serverId == id &&
        source.role == quote.author &&
        (quote.messageId == null || source.messageUid == quote.messageId) &&
        quote.excerpt in (source.structuredSearchText ?: source.content)
}
