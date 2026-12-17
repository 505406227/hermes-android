package app.hermes.android

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PhoneLocationPrecision { APPROXIMATE, PRECISE }

internal enum class PhonePromptField { MOBILE_READING, LANGUAGE, TIME, TIME_ZONE, DEVICE_STATE, LOCATION }

internal data class PhoneContextSnapshot(
    val now: ZonedDateTime,
    val language: String? = null,
    val location: PhonePlace? = null,
    val facts: PhoneFacts = PhoneFacts(),
    val model: String? = null,
    val system: String? = null,
    val display: String? = null,
) {
    fun text(field: PhonePromptField, preferences: PhonePrompts = PhonePrompts()): String? =
        when (field) {
            PhonePromptField.MOBILE_READING -> preferences.readingTags
            PhonePromptField.LANGUAGE -> language?.let { phoneTag("language", "locale" to it) }
            PhonePromptField.TIME -> phoneTag("time", "local" to now.toLocalDateTime().withNano(0).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
            PhonePromptField.TIME_ZONE -> phoneTag("timezone", "id" to now.zone.id, "offset" to now.offset.id)
            PhonePromptField.DEVICE_STATE -> facts.tag()
            PhonePromptField.LOCATION -> location?.tag
        }
}

internal fun xmlValue(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\"", "&quot;").replace("'", "&apos;").replace("\r", "&#13;").replace("\n", "&#10;")

internal fun phoneTag(name: String, vararg attributes: Pair<String, Any?>): String =
    attributes.filter { it.second != null }.joinToString("", "<$name", "/>") { (key, value) ->
        " $key=\"${xmlValue(value.toString())}\""
    }

private val legacyTimeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm XXX", Locale.ROOT)
internal const val DESKTOP_PHONE_PROMPT_NOTICE = "此会话只发送你输入的内容。"

internal val workgroupProposalGuide =
    """
    工作群提议适用于新项目开会或现有项目转阶段。私聊和群成员的最终回复可写明项目、阶段目标和需要谁参与，在末尾另附一个顶层 mo-workroom 代码块。块内为 JSON 对象，例如 {"project":"移动端搜索","stage":"requirements","brief":"确定搜索范围和验收条件","members":[],"roles":[]}。用户点击后可编辑议题、选择成员和来源材料，从可入席的已有 Bot 中选人。发出首条群消息后建群。
    stage 取 screening 投前初筛、diligence 投中尽调、decision 投决与交易、portfolio 投后跟踪、requirements 需求对齐、design 实现讨论、development 开发联调、validation 独立验收、operations 发布与运行。members 填可入席的已有 Bot ID，最多 6 位。职责说明写入 brief，roles 可留空数组。解释格式时，示例放在外层 markdown 代码块内。
    按成员现有职责分工，写清可用输入、证据要求、交付标准和交接对象。客户名称和单次任务材料留在议题中。投资和软件项目可以复用红方质询与蓝方举证的同一身份。
    """.trimIndent()

// Native image turns can store the enriched message verbatim. Count the lines so a
// quoted example inside the guide cannot become the boundary of the user's caption.
internal const val PHOTO_CAPTION_TITLE = "【用户消息】"

internal fun PhonePromptPreview.forMessage(withImages: Boolean): String =
    if (withImages && text.isNotBlank()) {
        "<phone-context lines=\"${1 + text.count { it == '\n' }}\">\n$text\n</phone-context>"
    } else {
        text
    }

private val taggedHeader = Regex("""^<phone-context lines="([1-9][0-9]{0,6})">\n""")
private val photoGuideHeader = Regex("""^【手机附加说明 · ([1-9][0-9]{0,6}) 行】\n""")

// Before counted headers, identical stock reading guides could be stored inside image turns.
// Match the complete shipped text only. A custom prompt or a partial match must stay visible.
private val legacyPhotoGuides =
    mapOf(
        2317 to "54652eab3d17bafbe5a676571ea81a8e8c1953ce934de9ae6e71f6bdc1554e9b",
        2238 to "14ab5a5653e9e1d8d656a258bba6aed10d2cdcd19b232cd1094faeadb1ff753a",
        2345 to "e230abfe140e1d345cb6f029218c834c1977c4829772f9e2f171b67692cf4722",
        2567 to "2e9e29200b2b6f741c9ff7376879b92fb0879111bcb4c1f9e4f58dc92a24a88e",
        2495 to "611c68a9cf562eefe377137450b1075138ac8fae0e42246eddee6059cef3532e",
        2186 to "93f3cfa9ca1f6b7b97701177a9d0e7a03667b3fff458b4667b805c0e7213ae6b",
        2064 to "77633e071540b262f5b42a8dfb35c73d6d6e5f2e03ef68e6ab932ed6dcaa531b",
        2115 to "fbfff96c5467b742de47f6e9b93af0b0f56268712c04177812ab076328f5b7a2",
        2096 to "295deff28cd381b86734dc3794f8bfdf337a5a3ff9b3cc3556e48a7257ae0974",
    )

internal fun unmarkedImageCaption(
    text: String,
    guides: Map<Int, String> = legacyPhotoGuides,
): String {
    if (!text.startsWith("Hermes 安卓客户端 · 阅读与交互说明\n")) return text
    for ((length, digest) in guides) {
        if (text.startsWith("\n\n", length) && phoneTextDigest(text.substring(0, length)) == digest) {
            return text.substring(length + 2)
        }
    }
    return text
}

internal fun imageCaption(text: String): String {
    val tagged = taggedHeader.find(text)
    val header = tagged ?: photoGuideHeader.find(text) ?: return unmarkedImageCaption(text)
    var cursor = header.value.length
    repeat(header.groupValues[1].toInt()) {
        val lineEnd = text.indexOf('\n', cursor)
        if (lineEnd < 0) return text
        cursor = lineEnd + 1
    }
    val divider = if (tagged != null) "</phone-context>\n\n" else "\n$PHOTO_CAPTION_TITLE\n\n"
    return if (text.startsWith(divider, cursor)) text.substring(cursor + divider.length) else text
}

internal fun migratePhonePrompts(
    first: String,
    every: String,
): PhonePrompts {
    val readingExample = first.trim() == phonePromptExample.firstTurn
    val timeExample = every.trim() == phonePromptExample.everyTurn
    return PhonePrompts(
        firstTurn = if (readingExample) "" else first,
        everyTurn = if (timeExample) "" else every,
        firstEnabled = first.isNotBlank(),
        everyEnabled = every.isNotBlank(),
        mobileReading = readingExample,
        time = timeExample,
        timeZone = timeExample,
    )
}

internal fun renderPhonePrompt(
    model: PhonePrompts,
    first: Boolean,
    snapshot: PhoneContextSnapshot,
): String = previewPhonePrompt(model, first, snapshot).text

/** Both preview and submission consume this same ordered plan. Titles and exclusions are UI metadata only. */
internal fun previewPhonePrompt(
    model: PhonePrompts,
    first: Boolean,
    snapshot: PhoneContextSnapshot,
): PhonePromptPreview {
    val blocks = model.evaluateBlocks(first, snapshot)
    val useFirst = first && model.firstEnabled
    val firstText =
        model.firstTurn
            .trim()
            .takeIf { useFirst }
            .orEmpty()
    val everyText =
        model.everyTurn
            .trim()
            .takeIf { model.everyEnabled }
            .orEmpty()
    val custom = firstText + "\n" + everyText
    val renderedFields = blocks.filter { it.reason == null }.joinToString("\n") { it.source }
    val rows = mutableListOf<PromptPreviewRow>()

    fun add(
        phase: PromptPhase,
        title: String,
        text: String?,
    ) {
        if (!text.isNullOrBlank()) rows += PromptPreviewRow(phase, title, text)
    }

    fun legacy(text: String) = text.replace("{{时间}}", snapshot.now.format(legacyTimeFormat)).replace("{{时区}}", snapshot.now.zone.id)

    fun field(
        phase: PromptPhase,
        title: String,
        value: PhonePromptField,
    ) {
        val line = snapshot.text(value)
        if (line == null) {
            rows += PromptPreviewRow(phase, title, reason = "字段不可用")
        } else {
            add(phase, title, line)
        }
    }

    if (useFirst) {
        val tags = model.readingTags
        if (model.mobileReading && tags.isNotEmpty() && tags !in custom && phonePromptExample.firstTurn !in custom) {
            add(PromptPhase.First, "手机阅读说明", tags)
        }
        if (model.language && PromptVariable.Language.token !in renderedFields) {
            field(PromptPhase.First, "界面语言", PhonePromptField.LANGUAGE)
        }
        add(PromptPhase.First, "自定义首轮", legacy(firstText))
        rows += blocks.filter { it.phase == PromptPhase.First }
    }
    if (model.everyEnabled) {
        if (model.time && "{{时间}}" !in custom) field(PromptPhase.Every, "时间", PhonePromptField.TIME)
        if (model.timeZone && "{{时区}}" !in custom && PromptVariable.Zone.token !in renderedFields) {
            field(PromptPhase.Every, "时区", PhonePromptField.TIME_ZONE)
        }
        if (model.deviceState) field(PromptPhase.Every, "手机状态", PhonePromptField.DEVICE_STATE)
        if (model.location && PromptVariable.Location.token !in renderedFields) {
            field(PromptPhase.Every, "位置", PhonePromptField.LOCATION)
        }
        add(PromptPhase.Every, "自定义每轮", legacy(everyText))
        rows += blocks.filter { it.phase == PromptPhase.Every }
    }
    val use = snapshot.location?.precision?.takeIf { model.everyEnabled && model.location }
    return PhonePromptPreview(rows, use)
}
