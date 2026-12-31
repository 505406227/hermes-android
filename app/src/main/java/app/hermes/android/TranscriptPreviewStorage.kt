package app.hermes.android

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.lang.ref.WeakReference

private const val PAGE_BYTES = 768 * 1024
private const val TOTAL_BYTES = 8 * 1024 * 1024

internal class TranscriptPreviewPass {
    @Volatile var next: TranscriptPreviewCursor? = null
}

internal class TranscriptPreviewCursor(
    val offset: Int,
    val oldestId: Long?,
    val noticeCount: Int,
    val toolBoundary: Boolean = false,
)

internal class TranscriptPreviewRead(
    val storedId: String,
    val offset: Int,
    val pass: TranscriptPreviewPass,
    val follows: Boolean,
)

/** Only a request begun at the next offset of this same latest-page read may extend its preview. */
internal class TranscriptPreviewReads private constructor() {
    private val sessions = LinkedHashMap<String, TranscriptPreviewPass>()

    @Synchronized
    fun begin(
        id: String,
        offset: Int,
    ): TranscriptPreviewRead {
        val pass = if (offset == 0) TranscriptPreviewPass() else sessions[id] ?: TranscriptPreviewPass()
        sessions.remove(id)
        sessions[id] = pass
        if (sessions.size > DIRECTORY_LIMIT) sessions.remove(sessions.keys.first())
        return TranscriptPreviewRead(id, offset, pass, offset == 0 || pass.next?.offset == offset)
    }

    @Synchronized
    fun current(read: TranscriptPreviewRead): Boolean = sessions[read.storedId] === read.pass

    @Synchronized
    fun invalidate(matches: (String) -> Boolean) {
        sessions.keys.removeAll(matches)
    }

    companion object {
        private val stores = mutableMapOf<String, WeakReference<TranscriptPreviewReads>>()

        @Synchronized
        fun forOwner(databasePath: String): TranscriptPreviewReads {
            stores[databasePath]?.get()?.let { return it }
            stores.entries.removeAll { it.value.get() == null }
            return TranscriptPreviewReads().also { stores[databasePath] = WeakReference(it) }
        }
    }
}

/** Retain just the fields used by the history renderer, including ordered tool calls and verified notices. */
internal fun SessionMessage.previewRow(): JSONObject =
    JSONObject().apply {
        put("role", role)
        put("id", serverId)
        put("message_uid", messageUid)
        if (truncated) put("truncated", true)
        replyTo?.let { put("display_metadata", JSONObject().put("reply_to", it.wire())) }
        put("timestamp", timestamp)
        put("tool_name", toolName)
        put("tool_call_id", toolCallId)
        if (role == "tool") {
            val judged =
                when {
                    toolStatus.equals("paused", ignoreCase = true) -> NativeToolOutcome.Paused
                    toolStatus.equals("declined", ignoreCase = true) && toolFailed != true -> NativeToolOutcome.Declined
                    toolStatus.equals("failed", ignoreCase = true) || toolFailed == true -> NativeToolOutcome.Failed
                    toolStatus.equals("completed", ignoreCase = true) && toolFailed != true -> NativeToolOutcome.Completed
                    else -> null
                }
            if (judged != null) {
                put("mo_tool_status", judged.wireStatus)
                put("is_error", judged.countsAsFailed)
            } else if (toolFailed != null) {
                put("is_error", toolFailed)
            }
        }
        ToolRoute.verified(toolName, toolDevice)?.let { put("mo_route", it.name) }
        if (toolDevices.isNotEmpty()) {
            put(
                "tool_calls",
                JSONArray().apply {
                    toolDevices.forEach { (id, route) ->
                        put(JSONObject().put("id", id).put("name", route.wireName).put("mo_route", route.name))
                    }
                },
            )
        } else if (orderedParts.any { it is Part.Interim }) {
            put("mo_interim", true)
        }
        put("reasoning_content", reasoning)
        put("content", if (orderedParts.isEmpty()) content else previewBlocks(orderedParts))
        put("display_kind", displayKind)
        if (structuredSearchText != null && structuredSearchText != (sessionSearchWireText(this) ?: content)) {
            put("public_body", structuredSearchText)
        }
        if (attachmentNames.isNotEmpty()) {
            val storedAttachments =
                JSONArray().apply {
                    attachmentNames.forEachIndexed { index, rawName ->
                        val cleanName = rawName.trim()
                        if (cleanName.isNotEmpty()) {
                            val boundId = attachmentIds.getOrNull(index).orEmpty().trim()
                            put(
                                JSONObject()
                                    .put("name", cleanName)
                                    .put("id", boundId),
                            )
                        }
                    }
                }
            if (storedAttachments.length() > 0) {
                put("mo_attachments", storedAttachments)
            }
        }
        if (hasHiddenOriginalAttachments) {
            put("mo_hidden_original_attachments", true)
            if (role == "user" && displayKind == "steer") put("mo_steer_files_digest", inputFilesDigest)
        }
        delegationNotice?.let { notice ->
            put("display_kind", "async_delegation_complete")
            put("display_text", notice.displayText)
            put(
                "display_metadata",
                JSONObject()
                    .put("delegation_id", notice.delegationId)
                    .put("task_count", notice.taskCount)
                    .put("failed_count", notice.failedCount),
            )
        }
    }

private fun previewBlocks(parts: List<Part>): JSONArray =
    JSONArray().apply {
        for (part in parts) {
            when (part) {
                is Part.Text -> put(JSONObject().put("type", "text").put("text", part.text))
                is Part.Interim -> put(JSONObject().put("type", "text").put("text", part.text))
                is Part.Reasoning -> put(JSONObject().put("type", "thinking").put("thinking", part.text))
                is Part.Tool -> {
                    put(
                        JSONObject()
                            .put("type", "tool_call")
                            .put("id", part.callId)
                            .put("name", part.name)
                            .put("mo_route", ToolRoute.verified(part.name, part.device)?.name),
                    )
                    if (part.result.isNotEmpty() ||
                        part.failed ||
                        toolIsFailed(part) ||
                        part.status.equals("declined", ignoreCase = true) ||
                        part.status.equals("paused", ignoreCase = true)
                    ) {
                        val judged =
                            when {
                                part.status.equals("paused", ignoreCase = true) -> NativeToolOutcome.Paused
                                part.failed || toolIsFailed(part) -> NativeToolOutcome.Failed
                                part.status.equals("declined", ignoreCase = true) -> NativeToolOutcome.Declined
                                else -> NativeToolOutcome.Completed
                            }
                        put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("call_id", part.callId)
                                .put("output", part.result)
                                .put("is_error", judged.countsAsFailed)
                                .put("mo_tool_status", judged.wireStatus),
                        )
                    }
                }
                else -> Unit
            }
        }
    }

private fun SessionMessage.isFinishedReply(): Boolean {
    if (role != "assistant" || truncated || delegationNotice != null) return false
    if (orderedParts.isEmpty()) return content.isNotBlank()
    if (orderedParts.any { it is Part.Error || (it is Part.Reasoning && !it.done) }) return false
    val lastMeaningful =
        orderedParts.indexOfLast { part ->
            when (part) {
                is Part.Text -> part.text.isNotBlank()
                is Part.Tool, is Part.Subagent, is Part.Interim, is Part.Reasoning -> true
                is Part.Approval -> part.resolved == null
                is Part.Clarify -> part.resolved == null
                else -> false
            }
        }
    return lastMeaningful >= 0 && orderedParts[lastMeaningful] is Part.Text
}

private fun SessionMessage.noticeOrInvisible(): Boolean {
    if (delegationNotice != null || role == "hidden") return true
    return when (role) {
        "user" -> content.isBlank() && attachmentNames.isEmpty() && attachmentIds.isEmpty() && !hasHiddenOriginalAttachments
        "assistant" -> reasoning.isBlank() && orderedParts.isEmpty() && content.isBlank()
        "tool" -> false
        else -> true
    }
}

internal fun utf8ByteLength(value: String): Int {
    var bytes = 0
    var i = 0
    val len = value.length
    while (i < len) {
        val ch = value[i]
        when {
            ch.code < 0x80 -> {
                bytes += 1
                i += 1
            }
            ch.code < 0x800 -> {
                bytes += 2
                i += 1
            }
            Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(value[i + 1]) -> {
                bytes += 4
                i += 2
            }
            else -> {
                bytes += 3
                i += 1
            }
        }
    }
    return bytes
}

private fun SessionMessage.inToolBatch() = role == "tool" || (role == "user" && displayKind == "steer")

private fun List<SessionMessage>.toolCursor(
    offset: Int,
    hasMore: Boolean,
): TranscriptPreviewCursor? {
    if (!hasMore) return null
    val first = firstOrNull()?.serverId ?: return null
    val unresolved =
        asSequence().takeWhile(SessionMessage::inToolBatch).any {
            it.role == "tool" && !it.toolCallId.isNullOrBlank() && it.toolDevice == null
        }
    return if (unresolved) TranscriptPreviewCursor(offset, first, 0, toolBoundary = true) else null
}

/** On an adjacent read, resolve the leading results in place. Never include the older page in the preview. */
private fun SessionSearchDb.completePreviewTools(
    id: String,
    boundary: Long,
    older: List<SessionMessage>,
) {
    val routes = HistoryToolRoutes()
    older.forEach { routes.accept(it) }
    if (!routes.hasPending) return
    val page = readTranscriptPreview(id) ?: return
    if (page.messages.firstOrNull()?.serverId != boundary) return
    val updated = page.messages.toMutableList()
    var changed = false
    for ((index, row) in page.messages.withIndex()) {
        if (!routes.hasPending || !row.inToolBatch()) break
        val bound = routes.accept(row)
        if (bound !== row) {
            updated[index] = bound
            changed = true
        }
    }
    if (changed) saveTranscriptPreview(id, updated, page.hasMore)
}

internal fun SessionSearchDb.recordTranscriptPage(
    read: TranscriptPreviewRead,
    rows: List<SessionMessage>,
    hasMore: Boolean,
    reuseExistingPreview: Boolean = true,
): TranscriptPreviewCursor? {
    val cursor = read.pass.next
    if (!read.follows || (read.offset != 0 && cursor?.offset != read.offset)) return cursor
    val boundary = cursor?.oldestId
    // Pagination can overlap when new rows arrive. A repeated or newer page proves no earlier reply.
    val fresh =
        if (read.offset == 0 || boundary == null) rows else rows.takeWhile { it.serverId == null || it.serverId < boundary }
    if (rows.isNotEmpty() && fresh.isEmpty()) return cursor
    if (read.offset > 0 && cursor?.toolBoundary == true && boundary != null) {
        completePreviewTools(read.storedId, boundary, fresh)
        return null
    }
    val onlyNotices = fresh.any { it.delegationNotice != null } && fresh.all(SessionMessage::noticeOrInvisible)
    val keepReading = onlyNotices && hasMore
    if (read.offset == 0 && !keepReading) {
        saveTranscriptPreview(read.storedId, fresh, hasMore)
        return fresh.toolCursor(rows.size, hasMore)
    }

    val old = if (read.offset == 0 && !reuseExistingPreview) emptyList() else readTranscriptPreview(read.storedId)?.messages.orEmpty()
    val recentNotices = if (read.offset == 0) emptyList() else old.takeLastWhile { it.delegationNotice != null }
    val visible = if (onlyNotices) fresh.filter { it.delegationNotice != null } else fresh
    val head = fresh.firstNotNullOfOrNull { it.serverId }
    val previousReply =
        if (keepReading) {
            old
                .dropLastWhile(SessionMessage::noticeOrInvisible)
                .takeIf {
                    val reply = it.lastOrNull() ?: return@takeIf false
                    reply.isFinishedReply() && (head == null || reply.serverId == null || reply.serverId < head)
                }.orEmpty()
        } else {
            emptyList()
        }
    saveTranscriptPreview(
        read.storedId,
        previousReply + visible + recentNotices,
        hasMore || recentNotices.size < (cursor?.noticeCount ?: 0),
    )
    val next = read.offset + rows.size
    return if (keepReading) {
        TranscriptPreviewCursor(next, head, (cursor?.noticeCount ?: 0) + visible.size)
    } else {
        visible.toolCursor(next, hasMore)
    }
}

private fun SessionSearchDb.saveTranscriptPreview(
    id: String,
    rows: List<SessionMessage>,
    hasMore: Boolean,
) {
    val latest = ArrayDeque<String>()
    // Resolve before trimming so the retained result survives the loss of an older call row.
    val routes = HistoryToolRoutes()
    val resolved = if (rows.any { it.toolDevices.isNotEmpty() }) rows.map(routes::accept) else rows
    var bytes = 64

    fun prepend(index: Int): Boolean {
        val encoded = resolved[index].previewRow().toString()
        val size = utf8ByteLength(encoded) + 1
        if (bytes + size > PAGE_BYTES) return false
        latest.addFirst(encoded)
        bytes += size
        return true
    }
    // In a long notification tail, reserve room for the completed reply that the reader opens on.
    val lastOrdinary = rows.indexOfLast { !it.noticeOrInvisible() }
    val protectedReply = lastOrdinary in 0 until rows.lastIndex && rows[lastOrdinary].isFinishedReply() && prepend(lastOrdinary)
    if (protectedReply) {
        val reply = latest.removeFirst()
        for (index in rows.lastIndex downTo lastOrdinary + 1) if (!prepend(index)) break
        latest.addFirst(reply)
        for (index in lastOrdinary - 1 downTo 0) if (!prepend(index)) break
    } else {
        for (index in rows.indices.reversed()) if (!prepend(index)) break
    }
    if (latest.isEmpty() && rows.isNotEmpty()) {
        delete("transcript_previews", "stored_id=?", arrayOf(id))
        return
    }
    val hasMoreFlag = hasMore || latest.size < rows.size
    val pageJson =
        buildString(bytes + 64) {
            append("{\"messages\":[")
            var first = true
            for (encoded in latest) {
                if (!first) append(',')
                first = false
                append(encoded)
            }
            append("],\"has_more\":")
            append(hasMoreFlag)
            append(",\"public_bodies\":true}")
        }
    execSQL("INSERT OR REPLACE INTO transcript_previews(stored_id,page,bytes) VALUES(?,?,?)", arrayOf<Any>(id, pageJson, bytes))
    var total = 0L
    rawQuery("SELECT rowid,bytes FROM transcript_previews ORDER BY rowid DESC", null).use { sizes ->
        while (sizes.moveToNext()) {
            total += sizes.getLong(1)
            if (sizes.position >= DIRECTORY_LIMIT || total > TOTAL_BYTES) {
                delete("transcript_previews", "rowid<=?", arrayOf(sizes.getLong(0).toString()))
                break
            }
        }
    }
}

internal fun SessionSearchDb.readTranscriptPreview(id: String): HistoryPage? =
    rawQuery("SELECT page FROM transcript_previews WHERE stored_id=?", arrayOf(id)).use { row ->
        if (!row.moveToFirst()) return@use null
        try {
            val page = JSONObject(row.getString(0))
            val stored = page.getJSONArray("messages")
            val known = page.optBoolean("public_bodies")
            val messages =
                readHistoryRows(stored, fromPreview = true).mapIndexed { index, message ->
                    val rawRow = stored.optJSONObject(index)
                    val text =
                        if (known) {
                            rawRow?.opt("public_body") as? String
                        } else {
                            // Legacy previews flattened provider blocks. The search index kept the public body in the same database.
                            message.sessionSearchBody()?.let { readSearchMessage(id, it.key())?.plainText.orEmpty() }
                        }
                    val storedAttachments = rawRow?.optJSONArray("mo_attachments")
                    val restoredNames: List<String>
                    val restoredIds: List<String>
                    if (storedAttachments != null) {
                        val names = ArrayList<String>(storedAttachments.length())
                        val ids = ArrayList<String>(storedAttachments.length())
                        for (attIndex in 0 until storedAttachments.length()) {
                            val entry = storedAttachments.optJSONObject(attIndex) ?: continue
                            val name = (entry.opt("name") as? String)?.trim().orEmpty()
                            if (name.isEmpty()) continue
                            names.add(name)
                            ids.add((entry.opt("id") as? String)?.trim().orEmpty())
                        }
                        restoredNames = names
                        restoredIds = if (ids.any { it.isNotEmpty() }) ids else emptyList()
                    } else {
                        restoredNames = message.attachmentNames
                        restoredIds = message.attachmentIds
                    }
                    val restoredHidden =
                        if (rawRow != null &&
                            rawRow.has("mo_hidden_original_attachments") &&
                            !rawRow.isNull("mo_hidden_original_attachments")
                        ) {
                            rawRow.optBoolean("mo_hidden_original_attachments", false)
                        } else {
                            message.hasHiddenOriginalAttachments
                        }
                    val hiddenSteer =
                        message.role == "user" &&
                            message.displayKind == "steer" &&
                            (message.hasHiddenOriginalAttachments || restoredHidden)
                    val nextStructured = if (hiddenSteer) message.structuredSearchText else text ?: message.structuredSearchText
                    val nextHidden = restoredHidden || message.hasHiddenOriginalAttachments
                    if (nextStructured === message.structuredSearchText &&
                        restoredNames === message.attachmentNames &&
                        restoredIds === message.attachmentIds &&
                        nextHidden == message.hasHiddenOriginalAttachments
                    ) {
                        message
                    } else {
                        message.copy(
                            structuredSearchText = nextStructured,
                            attachmentNames = restoredNames,
                            attachmentIds = restoredIds,
                            hasHiddenOriginalAttachments = nextHidden,
                        )
                    }
                }
            HistoryPage(messages, page.getBoolean("has_more"))
        } catch (_: JSONException) {
            null
        }
    }
