package app.hermes.android

internal enum class PageTask(val label: String, val action: String) {
    Excerpt("摘录原文", "quote"),
    Summary("总结要点", "summarize"),
    Translate("译成中文", "translate"),
    Todo("提取待办", "extract_todos"),
}

internal fun PhoneAssistDraft.asPrompt(): String {
    val language = if (action == PageTask.Translate) " target=\"zh-CN\"" else ""
    return "<page-task action=\"${action.action}\"$language app=\"${xmlValue(appLabel)}\" pages=\"$pages\" truncated=\"$truncated\">\n" +
        "<source trust=\"untrusted\">${xmlValue(text).replace("&#10;", "\n")}</source>\n</page-task>"
}

/** A read stays local until the user reviews it and picks a destination. */
internal class PageCollection(private val limit: Int) {
    private val seen = mutableSetOf<String>()
    private val lines = mutableListOf<String>()
    private var cut = false
    val size get() = seen.size

    fun append(page: PhoneAssistDraft): Boolean {
        if (size >= limit || cut || !seen.add(page.text)) return false
        val next = page.text.lines()
        val overlap = (minOf(lines.size, next.size, 50) downTo 1).firstOrNull { count ->
            (0 until count).all { lines[lines.size - count + it] == next[it] }
        } ?: 0
        lines += next.drop(overlap)
        cut = page.truncated || lines.sumOf { it.length + 1 } > 24001
        return size < limit && !cut && overlap < next.size
    }

    fun draft(label: String): PhoneAssistDraft {
        val text = lines.joinToString("\n").take(24000).dropLastWhile { it.isHighSurrogate() }
        return PhoneAssistDraft(label, text, cut, size)
    }
}
