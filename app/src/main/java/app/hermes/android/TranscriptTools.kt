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
    val anonymousFileIndices: Set<Int> = emptySet(),
)

private data class PublicAttachment(
    val keyToken: String,
    val displayName: String,
    val anonymous: Boolean,
)

private fun publicAttachments(
    names: List<String>,
    untitledAttachment: (Int) -> String,
): List<PublicAttachment> =
    names.mapIndexed { index, name ->
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val safe = safeAttachmentBasename(base)
        if (safe != null) {
            PublicAttachment(keyToken = "name:$safe", displayName = safe, anonymous = false)
        } else {
            PublicAttachment(
                keyToken = "anon:${index + 1}",
                displayName = untitledAttachment(index + 1),
                anonymous = true,
            )
        }
    }

internal fun transcriptBody(
    body: String,
    files: List<String>,
    attachmentLabel: (String) -> String,
    anonymousFileIndices: Set<Int> = emptySet(),
    untitledAttachment: ((Int) -> String)? = null,
): String =
    (
        listOf(body).filter(String::isNotBlank) +
            files.mapIndexed { index, name ->
                if (index in anonymousFileIndices) {
                    untitledAttachment?.invoke(index + 1) ?: name
                } else {
                    attachmentLabel(name)
                }
            }
    ).joinToString("\n\n")

private fun transcriptBody(
    body: String,
    attachments: List<PublicAttachment>,
    attachmentLabel: (String) -> String,
): String =
    (
        listOf(body).filter(String::isNotBlank) +
            attachments.map { if (it.anonymous) it.displayName else attachmentLabel(it.displayName) }
    ).joinToString("\n\n")

/** Locale-independent collision-free encoding so translated attachment labels never change selection keys. */
private fun transcriptSelectionKeyText(
    body: String,
    keyTokens: List<String>,
): String =
    buildString {
        append(keyTokens.size).append(':')
        for (token in keyTokens) {
            append(token.length).append(':').append(token)
        }
        append(body)
    }

internal fun SubagentTimelineMessage.readingRow(): ReadingRow {
    val local = message.takeIf { it.serverId == null }
    return ReadingRow(message.role, message.serverId, message.nativeAdmissionId ?: admissionId, message.sentAt, local)
}

internal fun privateTranscript(
    timeline: List<SubagentTimelineMessage>,
    assistant: String,
    sharing: Boolean = false,
    attachmentLabel: (String) -> String,
    untitledAttachment: (Int) -> String,
): List<TranscriptEntry> {
    val seen = mutableMapOf<String, Int>()
    return timeline.mapNotNull { row ->
        val message = row.message
        val mine = message.role == "user"
        if (!mine && message.role != "assistant") return@mapNotNull null
        val body = if (sharing) message.shareBody() else message.structuredSearchText ?: message.plainText
        val attachments = publicAttachments(message.attachmentNames, untitledAttachment)
        val files = attachments.map { it.displayName }
        val anonymousFileIndices = attachments.mapIndexedNotNull { idx, item -> idx.takeIf { item.anonymous } }.toSet()
        val text = transcriptBody(body, attachments, attachmentLabel)
        if (text.isBlank()) return@mapNotNull null
        val identityText = transcriptSelectionKeyText(body, attachments.map { it.keyToken })
        val key = SessionSearchBody(message.role, identityText, message.serverId, message.sentAt, message.nativeAdmissionId).key()
        val ordinal = seen.getOrDefault(key, 0)
        seen[key] = ordinal + 1
        TranscriptEntry(
            "$key:$ordinal",
            if (mine) "你" else assistant,
            mine,
            text,
            row.readingRow(),
            body = body,
            files = files,
            anonymousFileIndices = anonymousFileIndices,
        )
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
    attachmentLabel: (String) -> String,
    untitledAttachment: (Int) -> String,
): List<TranscriptEntry> =
    events.mapNotNull { event ->
        if (event.notice) return@mapNotNull null
        val body = event.workgroupReply()?.readableText ?: event.text
        val attachments = publicAttachments(event.files.map { it.name }, untitledAttachment)
        val files = attachments.map { it.displayName }
        val anonymousFileIndices = attachments.mapIndexedNotNull { idx, item -> idx.takeIf { item.anonymous } }.toSet()
        val text = transcriptBody(body, attachments, attachmentLabel)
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
            anonymousFileIndices = anonymousFileIndices,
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

/** Only the two-line context above a result is abbreviated. Search and reading use the full message. */
internal fun transcriptQuestionPreview(text: String): String {
    if (text.length <= 2_048) return text
    val end = if (text[2_047].isHighSurrogate() && text[2_048].isLowSurrogate()) 2_047 else 2_048
    return text.substring(0, end) + "…"
}

/** Keep offsets as primitive integers. Only the currently displayed occurrence needs a match object. */
private class TranscriptOffsets(
    val key: String,
    val first: Int,
) {
    private var values = IntArray(4)
    private var count = 0

    fun add(offset: Int) {
        if (count == values.size) values = values.copyOf(count * 2)
        values[count++] = offset
    }

    fun get(index: Int): Int = values[index - first]

    fun indexOf(start: Int): Int {
        val position = values.binarySearch(start, toIndex = count)
        return if (position < 0) -1 else first + position
    }
}

private class TranscriptMatches(
    private val rows: List<TranscriptOffsets>,
    private val width: Int,
    override val size: Int,
) : AbstractList<TranscriptMatch>() {
    override fun get(index: Int): TranscriptMatch {
        if (index !in indices) throw IndexOutOfBoundsException(index.toString())
        val found = rows.binarySearchBy(index) { it.first }
        val row = rows[if (found >= 0) found else -found - 2]
        val start = row.get(index)
        return TranscriptMatch(row.key, start, start + width)
    }

    override fun indexOf(element: TranscriptMatch): Int {
        if (element.end - element.start != width) return -1
        for (row in rows) {
            if (row.key != element.entryKey) continue
            val index = row.indexOf(element.start)
            if (index >= 0) return index
        }
        return -1
    }
}

internal fun findTranscriptMatches(
    entries: List<TranscriptEntry>,
    query: String,
    checkActive: () -> Unit = {},
): List<TranscriptMatch> {
    if (query.isBlank()) return emptyList()
    val rows = mutableListOf<TranscriptOffsets>()
    var count = 0
    for (entry in entries) {
        checkActive()
        val text = entry.text
        var offsets: TranscriptOffsets? = null
        var start = 0
        // Bound work between cancellation checks even when no candidate matches.
        var budget = 16_384
        while (start <= text.length - query.length) {
            if (budget <= 0) {
                checkActive()
                budget = 16_384
            }
            budget -= query.length
            if (text.regionMatches(start, query, 0, query.length, ignoreCase = true)) {
                if (offsets == null) {
                    offsets = TranscriptOffsets(entry.key, count)
                    rows.add(offsets)
                }
                offsets.add(start)
                count++
                start += query.length
            } else {
                start++
            }
        }
    }
    return TranscriptMatches(rows, query.length, count)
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
