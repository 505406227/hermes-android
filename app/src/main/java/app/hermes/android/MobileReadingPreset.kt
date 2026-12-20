package app.hermes.android

/** Only deviations from the bundled preset are saved, per Bot. Disabled parts retain their edits. */
internal enum class ReadingPart(val label: String, val tags: String) {
    Format(
        "文字和表格",
        """<markdown paragraphs="short" tables="≤4-cols" code="fenced+lang" math="latex"/>""",
    ),
    Graphics(
        "网页和图表",
        """<preview fences="html,svg,mermaid" html="self-contained,responsive" storage="localStorage" svg="viewBox" mermaid="flowchart,sequenceDiagram,stateDiagram"/>""",
    ),
    Cards(
        "互动卡片",
        """<chat mode="private">
<choices fence="$CARD_CHOICES" lines="2-6" header="title=" send="one"/>
<callout fence="$CARD_CALLOUT" header="kind=" kinds="info,tip,warn,danger,success"/>
<calendar fence="ics" event="VEVENT" fields="SUMMARY,DTSTART,DTEND"/>
</chat>""",
    ),
    Files(
        "图片和文件",
        """<input images="10" files="yes" reply="if-supported" office="docx,xlsx,pptx:if-phone_office" group-limit="8 files/25MB"/>
<output export="csv,svg,html,docx,xlsx,pptx" links="https" tools="if-any" report="md:optional"/>
<read url="https" formats="html,rss,atom,jsonfeed" tool="if-phone_feed"/>""",
    ),
    Device(
        "手机操作",
        """<device ask-each="calendar,location,folder,timer,alarm" tool="computer_use" device="user" scope="if-enabled,foreground" capture="som,ax,vision" fill="draft-only" permissions="tool-result-only"/>""",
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
