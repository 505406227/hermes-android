package app.hermes.android

import java.text.Normalizer
import java.util.Locale

/** Screen and local image bounds are half-open. Never clamp or scale a requested region. */
internal data class GuideVisualBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val valid: Boolean get() = left >= 0 && top >= 0 && right > left && bottom > top
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun contains(
        x: Int,
        y: Int,
    ) = valid && x in left until right && y in top until bottom

    fun contains(box: GuideVisualBox) =
        valid && box.valid && box.left >= left && box.top >= top && box.right <= right && box.bottom <= bottom

    fun intersects(box: GuideVisualBox) =
        left < box.right && top < box.bottom && right > box.left && bottom > box.top

    fun relativeTo(origin: GuideVisualBox) =
        GuideVisualBox(left - origin.left, top - origin.top, right - origin.left, bottom - origin.top)

    fun intersection(other: GuideVisualBox) =
        GuideVisualBox(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))
}

internal data class GuideVisualGeometry(
    val display: GuideVisualBox,
    val content: GuideVisualBox,
    val window: GuideVisualBox,
    val root: GuideVisualBox,
    val localRoot: GuideVisualBox,
    val rotation: Int,
) {
    fun allows(selection: GuideVisualBox): Boolean {
        if (!display.contains(content) || !display.contains(window) || !root.valid || !localRoot.valid) return false
        if (root.width != localRoot.width || root.height != localRoot.height) return false
        val visible = content.intersection(window).intersection(root)
        return visible.contains(selection) && visible != selection
    }

    /** Accept only a proven 1:1 mapping. A full-size app surface may extend behind system insets. */
    fun crop(
        selection: GuideVisualBox,
        width: Int,
        height: Int,
    ): GuideVisualBox? {
        if (!allows(selection)) return null
        val surface =
            when {
                width == window.width && height == window.height -> window
                width == display.width && height == display.height -> display
                else -> return null
            }
        if (root.relativeTo(surface) != localRoot) return null
        return selection.relativeTo(surface)
    }
}

internal class GuideVisualHit(
    val label: String,
    val bounds: GuideVisualBox,
    val consistent: Boolean = true,
)

/** Word alternatives are actual OCR results, never guesses made from a list of preferred actions. */
internal fun compareVisualReadings(variants: List<Pair<GuideVisualHit, Float>>): GuideVisualHit {
    val groups = variants.groupBy { navigationCaption(it.first.label) ?: it.first.label }
    val group = groups.values.maxBy { votes -> votes.maxOf { it.second } + 0.045f * (votes.size - 1) }
    val best = group.maxBy { it.second }.first
    val consistent = group.size >= 2 && group.size * 2 > variants.size &&
        group.all { it.first.consistent && best.bounds.intersects(it.first.bounds) } && groups.keys.all { mayClickGuideLabel(it) }
    return GuideVisualHit(best.label, best.bounds, consistent)
}

private val navigationLabels =
    setOf(
        "规格", "查看规格", "产品规格", "商品规格", "参数", "规格参数", "商品参数", "产品参数",
        "详情", "查看详情", "商品详情", "图文详情", "图片", "介绍", "评价", "评论",
        "上一页", "下一页", "上页", "下页", "上一张", "下一张", "第一页", "最后一页",
        "目录", "分类", "筛选", "排序", "展开", "展开更多", "收起", "查看更多", "更多", "返回",
        "specifications", "specs", "details", "viewdetails", "previouspage", "nextpage", "reviews",
        "description", "photos", "contents", "expand", "collapse", "showmore", "more", "back",
    )

private fun String.visualLabel(): String =
    Normalizer
        .normalize(this, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .filterNot { Character.getType(it) == Character.FORMAT.toInt() }

// Only spelling variants of the same navigation command match. Do not use edit distance or
// homophones: a single changed character can turn an innocent label into a submission.
private val navigationVariants = mapOf(
    "規格" to "规格", "查看規格" to "查看规格", "產品規格" to "产品规格", "商品規格" to "商品规格",
    "參數" to "参数", "規格參數" to "规格参数", "商品參數" to "商品参数", "產品參數" to "产品参数",
    "詳情" to "详情", "查看詳情" to "查看详情", "商品詳情" to "商品详情", "圖文詳情" to "图文详情",
    "圖片" to "图片", "介紹" to "介绍", "評價" to "评价", "評論" to "评论",
    "上一頁" to "上一页", "下一頁" to "下一页", "上頁" to "上页", "下頁" to "下页",
    "上一張" to "上一张", "下一張" to "下一张", "第一頁" to "第一页", "最後一頁" to "最后一页",
    "目錄" to "目录", "分類" to "分类", "篩選" to "筛选", "展開" to "展开", "展開更多" to "展开更多",
)

private fun navigationCaption(label: String): String? {
    val normalized = label.visualLabel().filterNot(Char::isWhitespace)
    return (navigationVariants[normalized] ?: normalized).takeIf { it in navigationLabels && mayClickGuideLabel(it) }
}

internal fun safeVisualNavigation(label: String): Boolean = navigationCaption(label) != null

internal fun String.sameGuideLabel(other: String?): Boolean {
    if (other == null) return false
    if (trim().equals(other.trim(), ignoreCase = true)) return true
    val name = navigationCaption(this) ?: return false
    return name == navigationCaption(other)
}

private val visualPrivate =
    Regex(
        """(?i)密码|验证码|认证码|登录|登入|支付|付款|转账|收款|刷脸|指纹|银行卡|身份证|安全验证|密保|钱包|助记词|""" +
            """密碼|驗證碼|認證碼|登錄|轉賬|轉帳|銀行卡|身分證|身份證|安全驗證|錢包|助記詞|""" +
            """sign\s*in|log\s*in|authenticat|bank\s*account|checkout|payment|card\s*number|security\s*code|passkey""",
    )

/** Also check labels split between sibling nodes or separate OCR lines. */
internal fun unsafeVisualText(labels: List<String>): Boolean {
    if (privateGuidePage(labels.asSequence())) return true
    val values = labels.map { it.visualLabel() }
    if (privateGuidePage(values.asSequence())) return true
    val joined = values.joinToString("").filterNot(Char::isWhitespace)
    return visualPrivate.containsMatchIn(joined) || joined.contains("一次性代码")
}

internal fun visualTapTarget(
    selection: GuideVisualBox,
    x: Int,
    y: Int,
    lines: List<GuideVisualHit>,
): GuideVisualHit? {
    if (!selection.valid || x !in 0 until selection.width || y !in 0 until selection.height) return null
    val local = GuideVisualBox(0, 0, selection.width, selection.height)
    val hit = lines.singleOrNull { it.bounds.contains(x, y) } ?: return null
    if (!hit.consistent || !local.contains(hit.bounds) || !safeVisualNavigation(hit.label)) return null
    return hit.takeIf { lines.count { word -> word.label.sameGuideLabel(hit.label) } == 1 }
}

/** A new selection, a lost window or a submitted attempt invalidates a previous action permanently. */
internal class GuideVisualTickets {
    class Ticket {
        internal var attempted = false
    }

    private var latest: Ticket? = null

    fun start(): Ticket = Ticket().also { latest = it }

    fun current(ticket: Ticket): Boolean = latest === ticket

    fun invalidate(ticket: Ticket) {
        if (current(ticket)) latest = null
    }

    fun take(
        ticket: Ticket,
        explicit: Boolean,
        grant: GuideGrant?,
        expected: GuideWindow,
        now: GuideWindow?,
    ): Boolean {
        if (!current(ticket) || ticket.attempted) return false
        ticket.attempted = true
        return explicit && expected == now && grant?.allowsStep(expected.pkg, PhoneStep.Open) == true
    }
}
