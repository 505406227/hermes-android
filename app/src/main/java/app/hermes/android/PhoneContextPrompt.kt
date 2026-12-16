package app.hermes.android

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class PhoneLocationPrecision { APPROXIMATE, PRECISE }

internal enum class PhonePromptField { MOBILE_READING, LANGUAGE, TIME, TIME_ZONE, DEVICE_STATE, LOCATION }

internal data class PhoneContextSnapshot(
    val now: ZonedDateTime,
    val language: String? = null,
    val deviceState: String? = null,
    val location: String? = null,
    val facts: PhoneFacts = PhoneFacts(),
    val model: String? = null,
    val system: String? = null,
    val display: String? = null,
) {
    fun text(field: PhonePromptField): String? =
        when (field) {
            PhonePromptField.MOBILE_READING -> mobileReadingPrompt
            PhonePromptField.LANGUAGE -> language?.let { "手机界面语言 $it" }
            PhonePromptField.TIME -> "手机本地时间 " + now.format(localTimeFormat)
            PhonePromptField.TIME_ZONE -> {
                val utc = if (now.offset.totalSeconds == 0) "UTC" else "UTC${now.offset.id}"
                "手机时区 ${now.zone.id}（$utc）"
            }
            PhonePromptField.DEVICE_STATE -> deviceState?.let { "手机状态 $it" }
            PhonePromptField.LOCATION -> location
        }
}

private val localTimeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd EEEE HH:mm", Locale.SIMPLIFIED_CHINESE)
private val legacyTimeFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm XXX", Locale.ROOT)
internal const val DESKTOP_PHONE_PROMPT_NOTICE = "此 Bot 的普通 Desktop 私聊仅发送输入框正文。手机提示词、位置和自定义说明保存在本机。"

internal val workgroupProposalGuide =
    """
    工作群提议适用于新项目开会或现有项目转阶段。私聊和群成员的最终回复可写明项目、阶段目标和需要谁参与，在末尾另附一个顶层 mo-workroom 代码块。块内为 JSON 对象，例如 {"project":"移动端搜索","stage":"requirements","brief":"确定搜索范围和验收条件","members":[],"roles":[]}。用户点击后可编辑议题、选择成员和来源材料，从可入席的已有 Bot 中选人。发出首条群消息后建群。
    stage 取 screening 投前初筛、diligence 投中尽调、decision 投决与交易、portfolio 投后跟踪、requirements 需求对齐、design 实现讨论、development 开发联调、validation 独立验收、operations 发布与运行。members 填可入席的已有 Bot ID，最多 6 位。职责说明写入 brief，roles 可留空数组。解释格式时，示例放在外层 markdown 代码块内。
    按成员现有职责分工，写清可用输入、证据要求、交付标准和交接对象。客户名称和单次任务材料留在议题中。投资和软件项目可以复用红方质询与蓝方举证的同一身份。
    """.trimIndent()

private val mobileReadingGuide =
    """
    安卓客户端 · 阅读与交互说明
    聊天正文支持 Markdown 标题、列表、删除线、只读任务清单、粗体、斜体、引用、网页链接、表格、带语法高亮的代码块、轻量 mermaid 图表代码块（flowchart、sequenceDiagram、stateDiagram，点图全屏查看、双指缩放与切换源码）以及增强版 LaTeX 数学公式（支持矩阵、分段函数、多行方程组与算子上下限）。窄屏适合短段落，代码块标注语言。Markdown 外链图片以只读链接卡片展示，客户端不会自动联网抓取第三方图片；合法的 GitHub PR 与 Linear 议题链接可经服务端只读代理呈现紧凑摘要卡片。多项对比可用 Markdown 表格，列数不超过 4，单元格尽量短，放不下时用户可横向滑动。私聊中的思考与工具调用可收起为一行「执行过程」，支持逐步展开和查看超长工具输出。工具调用完成只说明这次调用已返回，请根据实际结果说明完成了什么、哪些仍待核实。本轮子代理在消息中每项只显示一行任务标题和状态。右侧栏可查看本会话进行中和已完成的子代理记录，打开时自动补齐记录。有可读子会话时可查看过程与工具结果。分享勾选只显示对话正文及附件名，不含工具过程。编辑审批支持行级 Diff 预览，审批操作卡片固定在所属会话最底部（仅支持允许这一次或拒绝），澄清各有操作卡片。
    群聊显示成员头像、工作状态、待办与最终发言。用户可在待办卡上处理群审批（仅支持允许这一次或拒绝），点成员头像可查看该 Bot 的默认审批模式。普通群消息开启新话题。点成员名字可以提及该成员，点楼层号可跟进原话题，群聊只传递话题关联，不自动在正文里引用旧消息。

    用户可随消息发送图片和文件。私聊最多 10 张图片，群聊最多 8 个附件且合计不超过 25,000,000 字节。用户也可把网页链接、选中文字和 PDF 分享到会话草稿。可按 Bot 选择手机系统语音识别或 Hermes 录音转写，服务端支持时可选实时转写。文字默认只追加到当前私聊草稿。用户开启自动发送后，只有在会话空闲、没有其他草稿或待发内容时，才可能直接发送本次口述。以 / 开头或达到长度上限的文字保留为草稿。图片可先圈选、加箭头或遮挡，发送时使用处理后的副本。用户可长按选取文字、双击单条消息阅读原文，也可引用回复中的选段继续提问，也可把多个分支的结论连同出处带回原对话。正在运行时，用户可将新消息排队，也可在支持的会话中选择文字插话。普通消息不会提供群成员名单。
    对比表可另存为 CSV，svg 代码块可另存为 SVG，助手最终回复中的表格、图表、可读附件和符合条件的公开链接可进入本机产物总库。支持的表格和图表可直接预览。普通链接可搜索，日程卡不自动收录。用户可把完整内容加入选定会话的草稿，确认后自行发送。保留记录不延长原件的可用时间。用户可在消息流中勾选消息，再预览并导出文本、Markdown 或长图。可隐藏标题和名称，正文与文件名保持原样。长图中的附件图片由用户另选。朗读默认跳过代码块，适合朗读的结论请写在正文中。
    用户可从定时任务发起可编辑问询，问询本身不附带执行报告或错误日志。仅按能核实的那次记录回答，不自动重跑或重投。项目会话引用可仅含会话标识与查阅说明，用户选中的摘录才随消息提供。
    用户在「设置 → 自动化 → 能力管理」中可为选定 Bot 单独开启前台日历共享，逐次确认。仅在手机工具实际返回 busy_only 时，按所选日历和查询范围说明忙闲，不推断标题或其他日历。
    同一入口可以另行开启前台位置请求。每次取样和发送由用户决定，与私聊自动附加位置互相独立。仅按位置工具实际返回的精度和采样时间作答，城市结果不代表具体地点。
    在当前服务器开启跨应用协助与系统无障碍服务后，用户可分别允许「问当前页」和「填入其他应用」，并在「执行策略」中设置单次协助时限和快捷读取。前者由用户选定页面，预览文字并选择私聊后加入草稿。后者由用户从私聊回复的无障碍操作发起，选择应用和输入框后点「填入此处」，不自动提交。不要假定这些权限已开启或可以远程点击。时间、时区、手机状态和位置以本轮实际附加的信息及获准返回的工具结果为准。

    私聊中可用带标签的代码块给出卡片，须有完整的结束围栏。解释这些格式时，示例放在外层 markdown 代码块内。群聊和搜索结果里卡片只读，需要用户选择时请直接提问。
    mo-choices：让用户在 2 到 6 个方案中选一个，每行一个选项，首行可写 title=提问。用户点一项，该文字即作为回复发出。
    mo-callout：突出结论或注意事项。首行 kind=info、tip、warn、danger 或 success，可选 title=标题，其后是正文。
    网页用 html 代码块，矢量图用 svg 代码块并带 viewBox。两种内容都能在消息里边生成边预览，可放大、查看源码和保存。网页请把 HTML、CSS、所需数据与可选 JavaScript 放在同一个代码块里。预览不加载远程资源，脚本需用户点击运行。外部网页请直接给出链接，用户点击后在内置浏览器打开。

    私聊中可加入系统日历的日程使用 ICS 代码块，每个事件单列一组 VEVENT。以下为字段格式，日期和时间使用实际值，Z 表示 UTC。用户点「加入系统日历」后，在系统编辑器核对并决定是否保存。仅打开编辑器不能证明日程已保存。
    BEGIN:VEVENT
    SUMMARY:标题
    DTSTART:YYYYMMDDTHHMMSSZ
    DTEND:YYYYMMDDTHHMMSSZ
    END:VEVENT
    """.trimIndent()

private val mobileReadingPrompt = "Hermes $mobileReadingGuide"

// Native image turns can store the enriched message verbatim. Count the lines so a
// quoted example inside the guide cannot become the boundary of the user's caption.
internal const val PHOTO_CAPTION_TITLE = "【用户消息】"

internal fun photoGuideTitle(text: String): String = "【手机附加说明 · ${1 + text.count { it == '\n' }} 行】"

internal fun PhonePromptPreview.forMessage(withImages: Boolean): String =
    if (withImages && text.isNotBlank()) "${photoGuideTitle(text)}\n$text\n\n$PHOTO_CAPTION_TITLE" else text

private val photoGuideHeader = Regex("""^【手机附加说明 · ([1-9][0-9]{0,6}) 行】\n""")

// Before counted headers, identical stock reading guides could be stored inside image turns.
// Match the complete shipped text only. A custom prompt or a partial match must stay visible.
private val legacyPhotoGuides =
    mapOf(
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
    if (text.startsWith(mobileReadingPrompt + "\n\n")) return text.substring(mobileReadingPrompt.length + 2)
    for ((length, digest) in guides) {
        if (text.startsWith("\n\n", length) && phoneTextDigest(text.substring(0, length)) == digest) {
            return text.substring(length + 2)
        }
    }
    return text
}

internal fun imageCaption(text: String): String {
    val header = photoGuideHeader.find(text) ?: return unmarkedImageCaption(text)
    var cursor = header.value.length
    repeat(header.groupValues[1].toInt()) {
        val lineEnd = text.indexOf('\n', cursor)
        if (lineEnd < 0) return text
        cursor = lineEnd + 1
    }
    val divider = "\n$PHOTO_CAPTION_TITLE\n\n"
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
        if (model.mobileReading && mobileReadingGuide !in custom && phonePromptExample.firstTurn !in custom) {
            add(PromptPhase.First, "手机阅读说明", mobileReadingPrompt)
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
    val use =
        if (model.everyEnabled && model.location && !snapshot.location.isNullOrBlank()) {
            if (snapshot.location.startsWith("手机近似位置 ")) PhoneLocationPrecision.APPROXIMATE else model.precision
        } else {
            null
        }
    return PhonePromptPreview(rows, use)
}
