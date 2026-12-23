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

internal const val REWIND_HISTORY_CHANGED = "对话已变化。请刷新并重新选择消息。"

/** A rewrite always refers to the physical transcript the user reviewed, including the last visible row. */
internal class ReviewedRewrite(
    private val session: SessionState,
    private val profile: String,
    private val expected: TranscriptFingerprint?,
    val target: ChatMsg,
    private val permitted: () -> Boolean,
) {
    private val sid = session.sessionId
    private val transcript = session.historySessionId
    private val history = session.historyEpoch
    private val slot = session.composerSlot
    private val access = session.accessRevision
    private val turn = session.live
    private val rows = session.messages
    private val head = rows.lastOrNull { it.serverId != null }

    fun current(): Boolean =
        permitted() &&
            session.botProfile == profile &&
            sid != null &&
            session.sessionId == sid &&
            transcript == session.historySessionId &&
            history == session.historyEpoch &&
            slot == session.composerSlot &&
            access == session.accessRevision &&
            turn === session.live &&
            turn?.finished != false &&
            !session.directoryViewOnly &&
            !session.previewUnavailable &&
            !session.stale &&
            !session.showingPreview &&
            session.forkPreview.isEmpty() &&
            session.historyRequest == null &&
            !session.replaceHistoryOnNextFetch &&
            expected == session.appliedHistory &&
            session.messages === rows &&
            rows.singleOrNull { it.serverId == target.serverId }?.sameRewriteSource(target) == true

    fun matches(attached: NativeAttachment) = current() && sid == attached.sessionId && transcript == attached.storedSessionId

    fun requireCurrent() {
        if (!current()) throw ApiException(REWIND_HISTORY_CHANGED)
    }

    fun matchesLatest(latest: List<ChatMsg>): Boolean {
        val reviewed = head ?: return false
        val last = latest.lastOrNull { it.serverId != null } ?: return false
        if (reviewed.serverId != last.serverId ||
            reviewed.role != last.role ||
            reviewed.messageUid != null &&
            reviewed.messageUid != last.messageUid
        ) {
            return false
        }
        val id = target.serverId ?: return false
        val recent = latest.filter { it.serverId == id }
        val remote = recent.singleOrNull() ?: return false
        return remote.sameRewriteSource(target) &&
            (target.inputFilesDigest == null || target.inputFilesDigest == remote.inputFilesDigest)
    }
}

internal fun ChatMsg.recoverableForRewind(
    files: List<ComposerAttachment>,
    ready: Boolean,
): Boolean =
    ready &&
        isRewindableUserRow(this) &&
        files.map { it.id } == attachmentIds &&
        (plainText.isNotBlank() || files.isNotEmpty())

/** Persist before the destructive operation. A later edit cancels the write instead of replacing the new draft. */
internal fun SessionState.stageUndoDraft(
    original: ChatMsg,
    files: List<ComposerAttachment>,
    reply: DraftReply?,
    store: ComposerDraftStore,
    profile: String,
): Boolean {
    if (boundDraftSlot(store, profile) == null ||
        composerEditor.text.isNotEmpty() ||
        draftAttachments.isNotEmpty() ||
        queue.hasSources ||
        queue.entries.isNotEmpty() ||
        queue.steering != null ||
        holdingQueue ||
        rewrite != null ||
        rewriteText != null ||
        workflow.writing ||
        replacement.writing ||
        sideImageDispatch != null ||
        !original.recoverableForRewind(files, ready = true) ||
        original.rewriteReply(this) != reply
    ) {
        return false
    }
    return saveComposer(queue.copy(draftReply = reply), original.plainText, files)
}

// Returns only the observation (missing / visible / unknown), never a mutation verdict.
internal suspend fun checkRewindRowVisibility(
    target: Long,
    read: suspend (offset: Int) -> SessionMessagesOutcome,
): Boolean? {
    if (target <= 0L) return null
    var offset = 0
    val seen = mutableSetOf<Long>()
    repeat(10) {
        when (val page = read(offset)) {
            SessionMessagesOutcome.Unauthorized -> throw ApiException("请重新登录。", 401)
            is SessionMessagesOutcome.Failure -> {
                if (page.httpCode == 403 || page.httpCode == 404) {
                    throw ApiException(page.message.ifBlank { "当前账号无权访问该会话" }, page.httpCode)
                }
                return null
            }
            is SessionMessagesOutcome.Success -> {
                if (page.messages.any { it.serverId == target }) return false
                if (page.messages.any { row -> row.serverId?.let { it <= 0L || !seen.add(it) } != false }) return null
                if (!page.hasMore) return true
                if (page.messages.isEmpty()) return null
                offset += page.messages.size
            }
        }
    }
    return null
}

internal fun SessionMessagesOutcome.Success.provesRewindHead(
    history: String,
    target: Long,
    head: Long?,
): Boolean {
    if (target <= 0L || history.isBlank()) return false
    if (head == null) return messages.isEmpty() && !hasMore
    if (head <= 0L || head == target) return false
    val observed = messages.singleOrNull() ?: return false
    if (observed.serverId != head) return false
    return head < target || observed.role == "hidden" && observed.hiddenHandoffSession == history
}
