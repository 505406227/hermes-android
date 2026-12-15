package app.hermes.android

internal data class BranchExcerpt(
    val label: String,
    val sessionId: String,
    val rowId: Long?,
    val text: String,
)

internal fun List<BranchExcerpt>.forCurrentAnswers(answers: List<BranchExcerpt>): List<BranchExcerpt> =
    mapNotNull { picked ->
        val answer = answers.firstOrNull { it.sessionId == picked.sessionId } ?: return@mapNotNull null
        if ((picked.rowId == null || picked.rowId == answer.rowId) && picked.text in answer.text) answer.copy(text = picked.text) else null
    }

internal fun List<BranchExcerpt>.pick(
    answer: BranchExcerpt,
    text: String,
): List<BranchExcerpt> {
    if (text.isBlank() || text !in answer.text) return this
    val whole = answer.text == text
    val kept = filterNot { it.sessionId == answer.sessionId && (whole || it.text == answer.text) }
    return (kept + answer.copy(text = text)).distinct()
}

internal fun List<BranchExcerpt>.toComparisonDraft(): String =
    sortedBy { it.label }.joinToString("\n\n") { part ->
        val row = part.rowId?.let { " · 消息 #$it" }.orEmpty()
        val quote = part.text.lineSequence().joinToString("\n") { "> $it" }
        "${part.label} · 分支 ${part.sessionId}$row\n$quote"
    }
