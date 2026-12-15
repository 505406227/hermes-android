package app.hermes.android

/** Match the original message. Identical text and the current list position are not identities. */
internal sealed interface ShareAnchor {
    data class Message(
        val row: ReadingRow,
    ) : ShareAnchor

    data class Group(
        val event: String,
    ) : ShareAnchor
}

internal fun List<TranscriptRound>.initialShareKey(anchor: ShareAnchor?): String? {
    if (anchor == null) return null
    var found: String? = null
    for (round in this) {
        for (message in round.messages) {
            val match =
                when (anchor) {
                    is ShareAnchor.Group -> anchor.event.isNotEmpty() && message.groupEvent == anchor.event
                    is ShareAnchor.Message -> message.row?.matches(anchor.row) == true
                }
            if (match) {
                if (found != null) return null
                found = round.key
            }
        }
    }
    return found
}

internal enum class TranscriptFormat(
    val label: String,
    val mime: String,
    val extension: String,
) {
    Text("文本", "text/plain", "txt"),
    Markdown("Markdown", "text/markdown", "md"),
    Picture("长图", "image/png", "png"),
}

internal const val EXCERPT_NAME = "会话摘录"

internal data class ExcerptMessage(
    val key: String,
    val speaker: String,
    val mine: Boolean,
    val body: String,
    val files: List<String>,
    val startsRound: Boolean,
) {
    override fun toString(): String = "ExcerptMessage(redacted)"
}

/** Only public content reaches the writers. A hidden title cannot reappear in a file or a share subject. */
internal class TranscriptExcerpt(
    val title: String?,
    val messages: List<ExcerptMessage>,
) {
    val subject: String get() = title?.take(128)?.trimEndSurrogate() ?: EXCERPT_NAME
    val hasFiles: Boolean get() = messages.any { it.files.isNotEmpty() }

    fun fileName(
        format: TranscriptFormat,
        page: Int? = null,
    ): String {
        val base =
            subject
                .filterNot { it.isISOControl() || it in "\\/:\"*?<>|" }
                .take(64)
                .trimEndSurrogate()
                .trim { it == '.' || it.isWhitespace() }
                .ifBlank { EXCERPT_NAME }
        val suffix = if (page == null) "" else "-" + page.toString().padStart(2, '0')
        return "$base$suffix.${format.extension}"
    }

    fun markdown() =
        buildString {
            if (title != null) append("# ").appendLine(title)
            for (entry in messages) {
                if (entry.startsRound && isNotEmpty()) {
                    appendLine()
                    appendLine("---")
                }
                if (isNotEmpty()) appendLine()
                append("## ").appendLine(entry.speaker)
                appendLine()
                appendLine(transcriptBody(entry.body, entry.files))
            }
        }

    fun plainText() =
        buildString {
            if (title != null) appendLine(title)
            for (entry in messages) {
                if (isNotEmpty()) appendLine()
                appendLine(entry.speaker)
                appendLine(transcriptBody(entry.body, entry.files))
            }
        }
}

private fun String.trimEndSurrogate() = if (lastOrNull()?.isHighSurrogate() == true) dropLast(1) else this

private fun String.oneLine() = lineSequence().joinToString(" ").trim()

internal fun transcriptExcerpt(
    title: String?,
    rounds: List<TranscriptRound>,
    hideNames: Boolean = false,
): TranscriptExcerpt {
    val aliases = mutableMapOf<String, Int>()
    if (hideNames) {
        for (round in rounds) {
            for (entry in round.messages) {
                if (!entry.mine) aliases.getOrPut(entry.speakerKey) { aliases.size + 1 }
            }
        }
    }
    val messages =
        rounds.flatMap { round ->
            round.messages.mapIndexed { index, entry ->
                val speaker =
                    when {
                        !hideNames -> entry.speaker.oneLine().ifBlank { if (entry.mine) "我" else "助手" }
                        entry.mine -> "我"
                        aliases.size <= 1 -> "助手"
                        else -> "助手 ${aliases.getValue(entry.speakerKey)}"
                    }
                ExcerptMessage(entry.key, speaker, entry.mine, entry.body, entry.files, index == 0)
            }
        }
    // Both the room name and the directory title can be generated from the first question.
    val heading =
        title?.oneLine()?.takeUnless {
            hideNames || it.isEmpty() || it == nativeOpeningTitle(messages.firstOrNull()?.body.orEmpty())
        }
    return TranscriptExcerpt(heading, messages)
}
