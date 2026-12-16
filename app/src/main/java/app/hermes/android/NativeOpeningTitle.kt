package app.hermes.android

private const val OPENING_TITLE_INPUT_CODE_POINTS = 1_000
private const val OPENING_TITLE_CODE_POINTS = 48
private const val OPENING_TITLE_WHITESPACE =
    "\\u0009-\\u000D\\u001C-\\u0020\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000"

private val openingTitleSpaces = Regex("[$OPENING_TITLE_WHITESPACE]+")
private val openingTitleLineBreaks = Regex("\\r\\n|[\\r\\n\\u000B\\u000C\\u001C-\\u001E\\u0085\\u2028\\u2029]")
private val openingContextFooter = Regex("\n--- (?:Context Warnings|Attached Context) ---\n.*", RegexOption.DOT_MATCHES_ALL)
private val openingContextReference =
    Regex(
        """(?<![\p{L}\p{N}_/])@(?:file|folder):""" +
            """(?:(?:`[^`\n]+`|"[^"\n]+"|'[^'\n]+')(?::\p{Nd}+(?:-\p{Nd}+)?)?|[^$OPENING_TITLE_WHITESPACE]+)""",
    )
private val openingControlWrappers =
    listOf(
        "command-message",
        "command-name",
        "command-args",
        "local-command-caveat",
        "local-command-stderr",
        "local-command-stdout",
        "task-notification",
        "system-reminder",
        "ide_opened_file",
        "ide_selection",
    ).map { "<$it>" to "</$it>" }
private val machineOpeningPrefixes =
    listOf(
        "[CONTEXT COMPACTION",
        "[CONTEXT SUMMARY]:",
        "[Runtime note:",
        "[System note:",
        "[SYSTEM]",
        "[System: The active model for this chat has changed to ",
    )

/** Hermes v0.22.4's instant title for a plain-text opener, before a server title arrives. */
internal fun nativeOpeningTitle(text: String): String {
    val submission = officeSubmission(text)
    val opener = (submission?.caption ?: text).trim(Char::isOpeningTitleWhitespace)
    if (submission != null && opener.isEmpty()) return officeAttachmentLabel(submission.refs.first())
    if (opener.isNotEmpty() && opener.withoutUploadTitle().isEmpty()) return "文档"
    if (opener.isEmpty() || machineOpeningPrefixes.any { opener.startsWith(it) }) return ""
    val withoutReferences = openingContextReference.replace(openingContextFooter.replace(opener, ""), "")
    if (withoutReferences.all(Char::isOpeningTitleWhitespace)) return ""

    val titleInput = opener.stripOpeningControlWrappers().takeOpeningCodePoints(OPENING_TITLE_INPUT_CODE_POINTS)
    val line =
        openingTitleLineBreaks
            .splitToSequence(titleInput)
            .map { it.trim(Char::isOpeningTitleWhitespace) }
            .firstOrNull(String::isNotEmpty)
            ?.let { openingTitleSpaces.replace(it, " ") }
            .orEmpty()
    val cut = line.takeOpeningCodePoints(OPENING_TITLE_CODE_POINTS)
    if (cut.length == line.length) return line

    val lastSpace = cut.lastIndexOf(' ')
    val end =
        if (lastSpace >= 0 && cut.codePointCount(0, lastSpace) > OPENING_TITLE_CODE_POINTS / 2) {
            cut.substring(0, lastSpace)
        } else {
            cut
        }
    return end.trimEnd { it in " ,.;:—-" } + "…"
}

private fun String.stripOpeningControlWrappers(): String {
    var remaining = this
    repeat(openingControlWrappers.size * 2) {
        val (open, close) = openingControlWrappers.firstOrNull { remaining.startsWith(it.first, ignoreCase = true) } ?: return remaining
        val end = remaining.indexOf(close, startIndex = open.length, ignoreCase = true)
        if (end < 0) {
            remaining = remaining.substring(open.length).trim(Char::isOpeningTitleWhitespace)
        } else {
            val trailingProse = remaining.substring(end + close.length).trim(Char::isOpeningTitleWhitespace)
            remaining = trailingProse.ifEmpty { remaining.substring(open.length, end).trim(Char::isOpeningTitleWhitespace) }
        }
    }
    return remaining
}

private fun Char.isOpeningTitleWhitespace(): Boolean = this == '\u0085' || isWhitespace()

private fun String.takeOpeningCodePoints(limit: Int): String =
    if (length <= limit || codePointCount(0, length) <= limit) this else substring(0, offsetByCodePoints(0, limit))
