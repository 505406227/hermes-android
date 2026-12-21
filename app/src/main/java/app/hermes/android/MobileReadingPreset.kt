package app.hermes.android

/** Built-in client features only. Gateway tools and live grants have their own discovery paths.
 * Keep the persisted enum keys stable. Disabled parts retain the user's edits. */
internal enum class ReadingPart(val label: String, val tags: String) {
    Format(
        "文字和表格",
        """<markdown extensions="tables,strikethrough,task-list" math="latex"/>""",
    ),
    Graphics(
        "网页和图表",
        """<graphics fences="html,svg,mermaid"/>""",
    ),
    Cards(
        "互动卡片",
        """<cards fences="$CARD_CHOICES,$CARD_CALLOUT,ics"/>""",
    ),
    Files(
        "图片、音视频和文件",
        """<attachment_picker accepts="images,audio,video,files"/>""",
    ),
    Device(
        "客户端与设备",
        """<client name="Hermes Android"/>""",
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
