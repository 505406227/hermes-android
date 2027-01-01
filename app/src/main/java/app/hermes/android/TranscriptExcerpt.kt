package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes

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
    @param:StringRes val labelKey: Int,
    val mime: String,
    val extension: String,
) {
    Text(R.string.parity_share_text, "text/plain", "txt"),
    Markdown(R.string.parity_share_markdown, "text/markdown", "md"),
    Picture(R.string.parity_share_image, "image/png", "png"),
}

internal class TranscriptExcerptStrings(
    val subjectFallback: String,
    val me: String,
    val assistant: String,
    val you: String,
    val alias: (Int) -> String,
    val attachmentLabel: (String) -> String,
    val untitledAttachment: (Int) -> String,
) {
    companion object {
        fun from(resources: Resources): TranscriptExcerptStrings =
            TranscriptExcerptStrings(
                subjectFallback = resources.getString(R.string.parity_share_subject),
                me = resources.getString(R.string.parity_share_me),
                assistant = resources.getString(R.string.parity_share_assistant),
                you = resources.getString(R.string.parity_share_you),
                alias = { resources.getString(R.string.parity_share_alias, it) },
                attachmentLabel = { resources.getString(R.string.parity_share_attachment, it) },
                untitledAttachment = { resources.getString(R.string.transcript_untitled_attachment, it) },
            )
    }
}

internal data class ExcerptMessage(
    val key: String,
    val speaker: String,
    val mine: Boolean,
    val body: String,
    val files: List<String>,
    val startsRound: Boolean,
    val anonymousFileIndices: Set<Int> = emptySet(),
) {
    override fun toString(): String = "ExcerptMessage(redacted)"
}

/** Only public content reaches the writers. A hidden title cannot reappear in a file or a share subject. */
internal class TranscriptExcerpt(
    val title: String?,
    val messages: List<ExcerptMessage>,
    val locale: HermesLocale = HermesLocale.ZH_CN,
    private val strings: TranscriptExcerptStrings,
) {
    private val fallback = strings.subjectFallback
    val subject: String get() = title?.take(128)?.trimEndSurrogate() ?: fallback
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
                .ifBlank { fallback }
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
                appendLine(
                    transcriptBody(
                        entry.body,
                        entry.files,
                        strings.attachmentLabel,
                        entry.anonymousFileIndices,
                        strings.untitledAttachment,
                    ),
                )
            }
        }

    fun plainText() =
        buildString {
            if (title != null) appendLine(title)
            for (entry in messages) {
                if (isNotEmpty()) appendLine()
                appendLine(entry.speaker)
                appendLine(
                    transcriptBody(
                        entry.body,
                        entry.files,
                        strings.attachmentLabel,
                        entry.anonymousFileIndices,
                        strings.untitledAttachment,
                    ),
                )
            }
        }
}

private fun String.trimEndSurrogate() = if (lastOrNull()?.isHighSurrogate() == true) dropLast(1) else this

private fun String.oneLine() = lineSequence().joinToString(" ").trim()

internal fun transcriptExcerpt(
    title: String?,
    rounds: List<TranscriptRound>,
    hideNames: Boolean = false,
    locale: HermesLocale = HermesLocale.ZH_CN,
    strings: TranscriptExcerptStrings,
): TranscriptExcerpt {
    val self = strings.me
    val assistant = strings.assistant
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
                        !hideNames -> entry.shareSpeaker(strings.you).oneLine().ifBlank { if (entry.mine) self else assistant }
                        entry.mine -> self
                        aliases.size <= 1 -> assistant
                        else -> strings.alias(aliases.getValue(entry.speakerKey))
                    }
                ExcerptMessage(
                    entry.key,
                    speaker,
                    entry.mine,
                    entry.body,
                    entry.files,
                    index == 0,
                    entry.anonymousFileIndices,
                )
            }
        }
    // Both the room name and the directory title can be generated from the first question.
    val heading =
        title?.oneLine()?.takeUnless {
            hideNames || it.isEmpty() || it == nativeOpeningTitle(messages.firstOrNull()?.body.orEmpty())
        }
    return TranscriptExcerpt(heading, messages, locale, strings)
}

internal fun TranscriptEntry.shareSpeaker(you: String): String = if (mine && speaker == "你") you else speaker
