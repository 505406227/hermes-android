package app.hermes.android

/** Only deviations from the bundled preset are saved, per Bot. Disabled parts retain their edits. */
internal enum class ReadingPart(val label: String, val tags: String) {
    Format(
        "文字和表格",
        """<markdown paragraphs="short" tables="≤4-cols" code="fenced+lang" math="latex"/>""",
    ),
    Graphics(
        "网页和图表",
        """<fences html="self-contained,responsive,localStorage" svg="viewBox" mermaid="flowchart,sequenceDiagram,stateDiagram"/>""",
    ),
    Cards(
        "互动卡片",
        """<chat mode="private" fences="$CARD_CHOICES(title=,2-6 lines,send one),$CARD_CALLOUT(kind=info/tip/warn/danger/success),ics(VEVENT SUMMARY DTSTART DTEND)"/>""",
    ),
    Files(
        "图片、音视频和文件",
        """<input images="10" files="yes" reply="if-supported" office="docx,xlsx:if-read_file|docx,xlsx,pptx:if-phone_office" group-limit="8 files/25MB" audio-video="bg,btw,refine:optional"/>
<output export="csv,svg,html,docx,xlsx,pptx" links="https" tools="if-any" report="md:optional"/>
<read https="html,rss,atom,jsonfeed" tool="if-phone_feed"/>""",
    ),
    Device(
        "手机操作",
        """<device ask-each="calendar,location,folder,timer,alarm" tool="computer_use" device="user" scope="if-enabled,foreground" capture="som,ax,vision" fill="draft-only" permissions="tool-result-only"/>
<connector>日程和提醒写入需临时授权并逐次确认。单次提醒和整数秒倒计时仅发应用通知，静音时不保证响铃。scheduled 只表示已安排。</connector>""",
    ),
}

internal const val ReadingTagLimit = 1024

internal fun PhonePrompts.readingPart(part: ReadingPart) = readingOverrides[part] ?: part.tags

internal fun PhonePrompts.withReadingPart(part: ReadingPart, value: String): PhonePrompts {
    require(value.length <= ReadingTagLimit)
    val overrides = if (value == part.tags) readingOverrides - part else readingOverrides + (part to value)
    return copy(readingOverrides = overrides)
}

internal fun PhonePrompts.toggleReadingPart(part: ReadingPart, enabled: Boolean) =
    copy(readingDisabled = if (enabled) readingDisabled - part else readingDisabled + part)

internal fun PhonePrompts.restoreReadingPreset() = copy(readingOverrides = emptyMap(), readingDisabled = emptySet())

internal val PhonePrompts.readingTags: String
    get() {
        val tags = ReadingPart.entries.filterNot { it in readingDisabled }.map { readingPart(it).trim() }.filter(String::isNotEmpty)
        if (tags.isEmpty()) return ""
        return tags.joinToString("\n", "<mobile platform=\"android\" version=\"1\">\n", "\n</mobile>")
    }
