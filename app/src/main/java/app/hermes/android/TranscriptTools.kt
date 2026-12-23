package app.hermes.android

internal enum class TranscriptTool(
    val label: String,
) {
    Search("查找当前会话"),
    Share("选择对话分享"),
}

internal data class TranscriptRequest(
    val tool: TranscriptTool,
    val origin: ShareAnchor? = null,
    val initialQuery: String = "",
)

internal class TranscriptSharing(
    val allowed: () -> Boolean,
    val photos: TranscriptImageLookup,
    val open: ((ShareAnchor) -> Unit)?,
    val keep: ((ChatMsg, String, UserBubbleAttachment?) -> Unit)? = null,
    val sources: (ExcerptSelection) -> Boolean,
)

/** A user-visible message body with the original speaker and attachment names. */
internal data class TranscriptEntry(
    val key: String,
    val speaker: String,
    val mine: Boolean,
    val text: String,
    val row: ReadingRow? = null,
    val groupEvent: String? = null,
    val thread: String? = null,
    val body: String = text,
    val files: List<String> = emptyList(),
    val speakerKey: String = speaker,
    val sequence: Long? = null,
)

private fun publicFileNames(names: List<String>): List<String> =
    names.mapIndexed { index, name ->
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        safeAttachmentBasename(base) ?: "附件 ${index + 1}"
    }

internal fun transcriptBody(
    body: String,
    files: List<String>,
): String = (listOf(body).filter(String::isNotBlank) + files.map { "附件 · $it" }).joinToString("\n\n")

internal fun SubagentTimelineMessage.readingRow(): ReadingRow {
    val local = message.takeIf { it.serverId == null }
    return ReadingRow(message.role, message.serverId, message.nativeAdmissionId ?: admissionId, message.sentAt, local)
}

internal fun privateTranscript(
    timeline: List<SubagentTimelineMessage>,
    assistant: String,
    sharing: Boolean = false,
): List<TranscriptEntry> {
    val seen = mutableMapOf<String, Int>()
    return timeline.mapNotNull { row ->
        val message = row.message
        val mine = message.role == "user"
        if (!mine && message.role != "assistant") return@mapNotNull null
        val body = if (sharing) message.shareBody() else message.structuredSearchText ?: message.plainText
        val files = publicFileNames(message.attachmentNames)
        val text = transcriptBody(body, files)
        if (text.isBlank()) return@mapNotNull null
        val key = SessionSearchBody(message.role, text, message.serverId, message.sentAt, message.nativeAdmissionId).key()
        val ordinal = seen.getOrDefault(key, 0)
        seen[key] = ordinal + 1
        TranscriptEntry("$key:$ordinal", if (mine) "你" else assistant, mine, text, row.readingRow(), body = body, files = files)
    }
}

internal fun HostedGroupEvent.canShareMessage(): Boolean =
    !notice && !scheduled && !excerptOnly && !silent && kind in setOf("", "message", "message.user", "message.member")

/** Filter the same boundary for the picker, the plain text, Markdown and the image renderer. */
internal fun ChatMsg.shareBody(): String {
    if (role == "user") {
        if (archivedDelegationText(plainText) != null) return ""
        return structuredSearchText ?: plainText
    }
    if (role != "assistant" || !completedReply || nativeFailure != null) return ""
    val lastProcess =
        parts.indexOfLast {
            it is Part.Tool ||
                it is Part.Reasoning ||
                it is Part.Interim ||
                it is Part.Subagent ||
                it is Part.Approval ||
                it is Part.Clarify
        }
    if (lastProcess < 0) return structuredSearchText ?: plainText
    return parts.drop(lastProcess + 1).filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }
}

internal fun groupTranscript(
    room: HostedGroupRoom,
    events: List<HostedGroupEvent>,
): List<TranscriptEntry> =
    events.mapNotNull { event ->
        if (event.notice) return@mapNotNull null
        val body = event.workgroupReply()?.readableText ?: event.text
        val files = publicFileNames(event.files.map { it.name })
        val text = transcriptBody(body, files)
        if (text.isBlank()) return@mapNotNull null
        val author = event.author.ifBlank { room.members.find { it.id == event.memberId }?.label ?: event.memberId }
        TranscriptEntry(
            event.id,
            if (event.mine) "你" else author.ifBlank { "Bot" },
            event.mine,
            text,
            groupEvent = event.id,
            thread = event.threadId.takeIf(String::isNotBlank),
            body = body,
            files = files,
            sequence = event.seq,
            speakerKey = event.memberId.ifBlank { author },
        )
    }

internal data class TranscriptMatch(
    val entryKey: String,
    val start: Int,
    val end: Int,
)

/** Limit a single Android text layout even when an excerpt is a multi-megabyte log. */
internal fun transcriptTextRanges(text: String): List<IntRange> =
    buildList {
        var start = 0
        while (start < text.length) {
            val limit = start + minOf(2_048, text.length - start)
            var end = start
            var lineEnd = start
            var lines = 0
            while (end < limit && lines < 80) {
                if (text[end++] == '\n') {
                    lineEnd = end
                    lines++
                }
            }
            if (end < text.length) {
                if (lineEnd - start >= 1_024) end = lineEnd
                if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            }
            add(start until end)
            start = end
        }
    }

internal fun findTranscriptMatches(
    entries: List<TranscriptEntry>,
    query: String,
): List<TranscriptMatch> {
    if (query.isBlank()) return emptyList()
    return buildList {
        for (entry in entries) {
            var from = 0
            while (from < entry.text.length) {
                val start = entry.text.indexOf(query, from, ignoreCase = true)
                if (start < 0) break
                from = start + query.length
                add(TranscriptMatch(entry.key, start, from))
            }
        }
    }
}

internal data class TranscriptRound(
    val messages: List<TranscriptEntry>,
) {
    val key: String get() = messages.first().key
}

internal fun transcriptRounds(entries: List<TranscriptEntry>): List<TranscriptRound> {
    val rounds = mutableListOf<MutableList<TranscriptEntry>>()
    val threads = mutableMapOf<String, MutableList<TranscriptEntry>>()
    for (entry in entries) {
        val thread = entry.thread
        val previous = if (thread == null) rounds.lastOrNull() else threads[thread]
        val round =
            if (entry.mine || previous == null) {
                mutableListOf<TranscriptEntry>().also {
                    rounds.add(it)
                    if (thread != null) threads[thread] = it
                }
            } else {
                previous
            }
        round.add(entry)
    }
    return rounds.map(::TranscriptRound)
}

/** Recheck the exact selected rows. New unrelated events must not invalidate a reviewed excerpt. */
internal fun ExcerptSelection.samePrivateSources(
    original: List<ChatMsg>,
    current: List<ChatMsg>,
): Boolean {
    if (current === original) return true
    val oldRows = original.groupBy { it.serverId }
    val newRows = current.groupBy { it.serverId }
    return rounds.all { round ->
        round.messages.all { item ->
            val row = item.row ?: return false
            val old = oldRows[row.server]?.singleOrNull { row.server != null || it === row.local } ?: return false
            val next = newRows[row.server]?.singleOrNull { row.server != null || it === row.local } ?: return false
            old == next && old.role == row.role
        }
    }
}

internal fun ExcerptSelection.sameGroupSources(
    original: List<HostedGroupEvent>,
    current: List<HostedGroupEvent>,
): Boolean {
    if (current === original) return true
    val oldRows = original.groupBy { it.id }
    val newRows = current.groupBy { it.id }
    return rounds.all { round ->
        round.messages.all { item ->
            val id = item.groupEvent ?: return false
            val old = oldRows[id]?.singleOrNull() ?: return false
            old.seq == item.sequence && old == newRows[id]?.singleOrNull()
        }
    }
}
