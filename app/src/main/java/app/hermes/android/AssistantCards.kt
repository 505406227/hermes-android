package app.hermes.android

import androidx.compose.runtime.staticCompositionLocalOf

internal enum class CalloutKind(
    val code: String,
) {
    Info("info"),
    Tip("tip"),
    Warn("warn"),
    Danger("danger"),
    Success("success"),
}

/** 助手回复里用带标签的围栏代码块写出的卡片。认不出的标签仍按普通代码块显示。 */
internal sealed interface AssistantCard {
    data class Choices(
        val title: String?,
        val options: List<String>,
    ) : AssistantCard

    data class Callout(
        val kind: CalloutKind,
        val title: String?,
        val text: String,
    ) : AssistantCard
}

/** Outcome of submitting or enqueueing a `mo-choices` card option. */
internal enum class ChoiceSelectionOutcome {
    Enqueued,
    Accepted,
    Rejected,
    Uncertain,
}

/** Lifecycle phase for one `mo-choices` card identified by `(session.key, cardKey)`. */
internal sealed interface ChoiceCardPhase {
    data object Idle : ChoiceCardPhase

    data class Waiting(
        val index: Int,
    ) : ChoiceCardPhase

    data class Enqueued(
        val index: Int,
        val entryId: String,
    ) : ChoiceCardPhase

    data class Accepted(
        val index: Int,
    ) : ChoiceCardPhase

    data class Uncertain(
        val index: Int,
        val entryId: String? = null,
    ) : ChoiceCardPhase
}

/** 私聊可以点选回复，群聊和搜索结果里的卡片只读。 */
internal class CardActions(
    val canChoose: Boolean,
    val phaseFor: (cardKey: String) -> ChoiceCardPhase = { ChoiceCardPhase.Idle },
    val onChoose: (
        cardKey: String,
        card: AssistantCard.Choices,
        option: String,
        onSettled: (ChoiceSelectionOutcome) -> Unit,
    ) -> Boolean,
)

/** Stable per-message scope key so identical choice cards in distinct messages never collide. */
internal val LocalAssistantCardScopeKey = staticCompositionLocalOf<String?> { null }

internal val LocalCardActions = staticCompositionLocalOf<CardActions?> { null }

internal const val CARD_CHOICES = "mo-choices"
internal const val CARD_CALLOUT = "mo-callout"

private const val MAX_CHOICES = 6
private const val MAX_CHOICE_CHARS = 80
private val listMarker = Regex("""^(?:[-*•]\s+|\d{1,2}[.)、]\s*)""")

internal fun parseAssistantCard(
    language: String,
    code: String,
): AssistantCard? =
    when (language.lowercase()) {
        CARD_CHOICES -> parseChoicesCard(code)
        CARD_CALLOUT -> parseCalloutCard(code)
        else -> null
    }

private fun parseChoicesCard(code: String): AssistantCard.Choices? {
    var title: String? = null
    val options = mutableListOf<String>()
    for (raw in code.lines()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        if (title == null && options.isEmpty() && (line.startsWith("title=", true) || line.startsWith("标题=") || line.startsWith("标题："))) {
            title = line.drop(line.indexOfAny(charArrayOf('=', '：')) + 1).trim().ifEmpty { null }
            continue
        }
        val option = line.replace(listMarker, "").trim()
        if (option.isNotEmpty() && options.size < MAX_CHOICES) options += option.take(MAX_CHOICE_CHARS)
    }
    return options.takeIf { it.isNotEmpty() }?.let { AssistantCard.Choices(title, it) }
}

private fun parseCalloutCard(code: String): AssistantCard.Callout? {
    var kind = CalloutKind.Info
    var title: String? = null
    val text = mutableListOf<String>()
    for (raw in code.lines()) {
        val line = raw.trim()
        when {
            text.isEmpty() && line.startsWith("kind=", true) -> kind = calloutKind(line.substring(5).trim())
            text.isEmpty() && line.startsWith("title=", true) -> title = line.substring(6).trim().takeIf { it.isNotEmpty() }
            text.isEmpty() && line.isEmpty() -> Unit
            else -> text += raw.trimEnd()
        }
    }
    val body = text.joinToString("\n").trim()
    return body.takeIf { it.isNotEmpty() }?.let { AssistantCard.Callout(kind, title, it) }
}

private fun calloutKind(token: String): CalloutKind =
    when (token.lowercase()) {
        "tip", "hint" -> CalloutKind.Tip
        "warn", "warning", "caution" -> CalloutKind.Warn
        "danger", "error" -> CalloutKind.Danger
        "success", "ok", "done" -> CalloutKind.Success
        else -> CalloutKind.Info
    }
