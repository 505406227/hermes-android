package app.hermes.android

internal const val CLARIFY_REVIEW_FEEDBACK = "答案有更新，请核对"

/** An explicit skip is a server answer. A missing receipt is still an unanswered question. */
internal data class ClarifyReceipt(
    val answer: List<String>?,
)

internal data class ClarifyDraft(
    val choices: List<String> = emptyList(),
    val text: String = "",
    val skipped: Boolean = false,
    val reviewed: ClarifyReceipt? = null,
) {
    fun answer(): List<String>? {
        if (skipped) return null
        return (choices + listOfNotNull(text.trim().takeIf { it.isNotEmpty() })).ifEmpty { null }
    }

    fun pick(
        choice: String,
        multiple: Boolean,
    ): ClarifyDraft =
        when {
            !multiple -> copy(choices = listOf(choice), text = "", skipped = false)
            choice in choices -> copy(choices = choices - choice, skipped = false)
            else -> copy(choices = choices + choice, skipped = false)
        }

    fun type(
        value: String,
        multiple: Boolean,
    ) = copy(choices = if (multiple) choices else emptyList(), text = value, skipped = false)
}

internal data class ClarifyPage(
    val question: ClarifyQuestion,
    val draft: ClarifyDraft,
    val stored: ClarifyDraft?,
) {
    val changed = stored == null || draft.skipped != stored.skipped || (draft != stored && draft.answer() != stored.reviewed?.answer)
    val conflict = stored != null && changed && draft.reviewed != stored.reviewed
    val incomplete = conflict || (changed && !draft.skipped && draft.answer() == null)
}

internal fun Part.Clarify.pages(drafts: Map<String, ClarifyDraft>): List<ClarifyPage> =
    questions.map { question ->
        val id = question.qid
        val stored = if (id in lockedAnswers) question.fromLocked(lockedAnswers[id]) else null
        val draft = drafts[id] ?: stored ?: ClarifyDraft()
        val known = stored != null && draft.skipped == stored.skipped && draft.answer() == stored.reviewed?.answer
        ClarifyPage(question, if (known) draft.copy(reviewed = stored.reviewed) else draft, stored)
    }

/** Nothing leaves the device until every page was answered, explicitly skipped, or already recorded. */
internal fun Part.Clarify.answers(drafts: Map<String, ClarifyDraft>): Map<String, List<String>?> {
    val pages = pages(drafts)
    if (resolved != null || pages.any { it.incomplete }) return emptyMap()
    return pages.filter { it.changed }.associate { it.question.qid to it.draft.answer() }
}

private fun ClarifyQuestion.fromLocked(values: List<String>?): ClarifyDraft {
    val offered = choices.map(String::clarifyChoiceValue)
    val (selected, typed) = values.orEmpty().partition { it in offered }
    return ClarifyDraft(selected, typed.joinToString(", "), skipped = values == null, reviewed = ClarifyReceipt(values))
}
