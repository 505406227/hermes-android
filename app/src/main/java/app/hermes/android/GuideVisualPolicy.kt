package app.hermes.android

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

    fun intersects(box: GuideVisualBox) = left < box.right && top < box.bottom && right > box.left && bottom > box.top

    fun relativeTo(origin: GuideVisualBox) = GuideVisualBox(left - origin.left, top - origin.top, right - origin.left, bottom - origin.top)

    fun intersection(other: GuideVisualBox) =
        GuideVisualBox(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))

    /** Clips a possibly off-screen box (e.g. negative left/top while scrolling) into [bounds]. */
    fun clipTo(bounds: GuideVisualBox): GuideVisualBox? {
        if (right <= left || bottom <= top || !bounds.valid) return null
        return GuideVisualBox(
            maxOf(left, bounds.left),
            maxOf(top, bounds.top),
            minOf(right, bounds.right),
            minOf(bottom, bounds.bottom),
        ).takeIf { it.valid }
    }
}

internal data class GuideVisualGeometry(
    val display: GuideVisualBox,
    val content: GuideVisualBox,
    val window: GuideVisualBox,
    val root: GuideVisualBox,
    val localRoot: GuideVisualBox,
    val rotation: Int,
    val imeBounds: GuideVisualBox? = null,
) {
    val visible: GuideVisualBox
        get() {
            val base = content.intersection(window).intersection(root)
            val ime = imeBounds?.takeIf { it.valid && it.intersects(base) } ?: return base
            // Subtract a docked bottom IME from the captured viewport without blocking screenshots.
            return if (ime.top > base.top && ime.bottom >= base.bottom - 4) {
                base.copy(bottom = ime.top)
            } else {
                base
            }
        }

    fun allows(
        selection: GuideVisualBox,
        viewport: Boolean = false,
    ): Boolean {
        if (!display.contains(content) || !display.contains(window) || !root.valid || !localRoot.valid) return false
        if (root.width != localRoot.width || root.height != localRoot.height) return false
        return visible.contains(selection) && (visible == selection) == viewport
    }

    /** Accept only a proven 1:1 mapping. A full-size app surface may extend behind system insets. */
    fun crop(
        selection: GuideVisualBox,
        width: Int,
        height: Int,
        viewport: Boolean = false,
    ): GuideVisualBox? {
        if (!allows(selection, viewport)) return null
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
    val consistent =
        group.size >= 2 &&
            group.size * 2 > variants.size &&
            group.all { it.first.consistent && best.bounds.intersects(it.first.bounds) } &&
            groups.keys.all { mayClickGuideLabel(it) }
    return GuideVisualHit(best.label, best.bounds, consistent)
}

private val navigationLabels =
    setOf(
        "规格",
        "查看规格",
        "产品规格",
        "商品规格",
        "参数",
        "规格参数",
        "商品参数",
        "产品参数",
        "详情",
        "查看详情",
        "商品详情",
        "图文详情",
        "图片",
        "介绍",
        "评价",
        "评论",
        "上一页",
        "下一页",
        "上页",
        "下页",
        "上一张",
        "下一张",
        "第一页",
        "最后一页",
        "目录",
        "分类",
        "筛选",
        "排序",
        "展开",
        "展开更多",
        "收起",
        "查看更多",
        "更多",
        "返回",
        "specifications",
        "specs",
        "details",
        "viewdetails",
        "previouspage",
        "nextpage",
        "reviews",
        "description",
        "photos",
        "contents",
        "expand",
        "collapse",
        "showmore",
        "more",
        "back",
    )

private fun String.visualLabel(): String = normalizeGuideLabel()

// Only spelling variants of the same navigation command match. Do not use edit distance or
// homophones: a single changed character can turn an innocent label into a submission.
private val navigationVariants =
    mapOf(
        "規格" to "规格",
        "查看規格" to "查看规格",
        "產品規格" to "产品规格",
        "商品規格" to "商品规格",
        "參數" to "参数",
        "規格參數" to "规格参数",
        "商品參數" to "商品参数",
        "產品參數" to "产品参数",
        "詳情" to "详情",
        "查看詳情" to "查看详情",
        "商品詳情" to "商品详情",
        "圖文詳情" to "图文详情",
        "圖片" to "图片",
        "介紹" to "介绍",
        "評價" to "评价",
        "評論" to "评论",
        "上一頁" to "上一页",
        "下一頁" to "下一页",
        "上頁" to "上页",
        "下頁" to "下页",
        "上一張" to "上一张",
        "下一張" to "下一张",
        "第一頁" to "第一页",
        "最後一頁" to "最后一页",
        "目錄" to "目录",
        "分類" to "分类",
        "篩選" to "筛选",
        "展開" to "展开",
        "展開更多" to "展开更多",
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

/** Shared pixel-tile partition boundaries used by both hashing and overlap checks to avoid 1px drift. */
internal fun tileBounds(
    size: Int,
    count: Int,
): IntArray =
    IntArray(count + 1) { index ->
        ((index.toLong() * size) / count).toInt().coerceIn(0, size)
    }

private val visualSplitPrivate =
    Regex(
        """(?i)验证码|驗證碼|认证码|認證碼|一次性代码|一次性代碼|银行卡|銀行卡|信用卡|身份证|身分證|证件号|證件號|助记词|助記詞|""" +
            """交易密码|交易密碼|支付密码|支付密碼|登录密码|登入密碼|登錄密碼|确认支付|確認支付|确认付款|確認付款|立即支付|""" +
            """支付方式|付款方式|付款码|付款碼|收款码|收款碼|银行账号|銀行帳號|实名认证|實名認證|安全验证|安全驗證|护照|護照|""" +
            """账户余额|帳戶餘額|转账|轉帳|轉賬|汇款|匯款|刷脸|刷臉|人脸验证|人臉驗證|人脸|人臉|面容|生物识别|生物識別|指纹|指紋|""" +
            """securitycode|cardnumber|recoveryphrase|seedphrase|onetimepassword|verificationcode|""" +
            """passkey|biometric|faceid|privatekey|secretkey|apikey|checkout|billing|iban|passport""",
    )

private val visualTinySplitPrivate = Regex("""(?i)支付|付款|转账|轉帳|轉賬|汇款|匯款|指纹|指紋|刷脸|刷臉|验证码|驗證碼""")

private val visualEditableSplitPrivate = Regex("""(?i)密码|密碼|password""")

private inline fun hasContiguousShortRunMatch(
    labels: List<String>,
    maxLen: Int,
    match: (String) -> Boolean,
): Boolean {
    val run = StringBuilder()
    var count = 0
    for (label in labels) {
        if (label.length <= maxLen) {
            for (ch in label) {
                if (!ch.isWhitespace()) run.append(ch)
            }
            count++
        } else {
            if (count >= 2 && match(run.toString())) return true
            run.setLength(0)
            count = 0
        }
    }
    return count >= 2 && match(run.toString())
}

/**
 * Checks genuinely protected screens using short labels (length <= 120) and catches sensitive words
 * split across contiguous tiny sibling nodes or OCR fragments without false-positiving on long chat
 * text, 40-char git hashes, ordinary URLs, or distant unrelated short labels separated by prose.
 */
internal fun unsafeVisualText(
    labels: List<String>,
    hasVisibleEditable: Boolean = false,
): Boolean {
    if (isProtectedSensitivePage(labels.asSequence(), hasVisibleEditable)) return true
    val normalizedNonEmpty =
        labels.mapNotNull { raw ->
            raw.visualLabel().trim().takeIf(String::isNotEmpty)
        }
    val shortNormalized = normalizedNonEmpty.filter { it.length <= MAX_PROTECTED_PAGE_LABEL_LENGTH }
    if (isProtectedSensitivePage(shortNormalized.asSequence(), hasVisibleEditable)) return true
    if (
        hasContiguousShortRunMatch(normalizedNonEmpty, maxLen = 8) { joined ->
            visualSplitPrivate.containsMatchIn(joined) ||
                (hasVisibleEditable && visualEditableSplitPrivate.containsMatchIn(joined))
        }
    ) {
        return true
    }
    if (hasContiguousShortRunMatch(normalizedNonEmpty, maxLen = 3, visualTinySplitPrivate::containsMatchIn)) {
        return true
    }
    return false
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
    if (!hit.consistent || !local.contains(hit.bounds) || !mayClickGuideLabel(hit.label) || isSensitiveToggleLabel(hit.label)) {
        return null
    }
    return hit.takeIf { lines.count { word -> word.label.sameGuideLabel(hit.label) } == 1 }
}

/**
 * Allows Android's small, inactive, SystemUI-owned edge-docked Accessibility Floating Button to
 * be ignored strictly during viewport-only reads/screenshots (`takeScreenshotOfWindow` excludes
 * `TYPE_SYSTEM` pixels). Never exempts active/large system windows, overlays from other packages,
 * or small split-screen panes.
 */
internal fun isSafeSamePackageTooltipContent(
    labels: List<String>,
    hasVisibleEditable: Boolean,
): Boolean {
    if (unsafeVisualText(labels, hasVisibleEditable)) return false
    if (labels.any(::isSensitiveInputLabel)) return false
    if (isDestructiveConfirmationDialog(labels.asSequence())) return false
    if (labels.any(::containsForbiddenGuideAction)) return false
    val shortNormalized =
        labels.mapNotNull { raw ->
            val norm = raw.visualLabel().trim()
            norm.takeIf { it.isNotEmpty() && it.length <= MAX_PROTECTED_PAGE_LABEL_LENGTH }
        }
    val shortFragments = shortNormalized.filter { it.length <= 8 }
    if (shortFragments.size >= 2) {
        val joined = shortFragments.joinToString("").filterNot(Char::isWhitespace)
        if (containsForbiddenGuideAction(joined) || isSensitiveInputLabel(joined)) return false
    }
    val tinyFragments = shortNormalized.filter { it.length <= 3 }
    if (tinyFragments.size >= 2) {
        val tinyJoined = tinyFragments.joinToString("").filterNot(Char::isWhitespace)
        if (containsForbiddenGuideAction(tinyJoined) || isSensitiveInputLabel(tinyJoined)) return false
    }
    return true
}

internal fun isWithinTooltipAreaBudget(
    cumulativeArea: Long,
    targetWindow: GuideVisualBox,
): Boolean {
    if (!targetWindow.valid || cumulativeArea <= 0L) return false
    val targetArea = targetWindow.width.toLong() * targetWindow.height.toLong()
    return targetArea > 0L && cumulativeArea * 2L < targetArea
}

internal fun isAllowedSamePackageTooltipPopup(
    isActive: Boolean,
    isFocused: Boolean,
    isInPictureInPictureMode: Boolean,
    popupPackage: String?,
    targetPackage: String,
    popupBounds: GuideVisualBox,
    targetWindow: GuideVisualBox,
): Boolean {
    if (isActive || isFocused || isInPictureInPictureMode) return false
    if (popupPackage.isNullOrBlank() || popupPackage != targetPackage) return false
    if (!popupBounds.valid || !targetWindow.valid) return false
    val popupArea = popupBounds.width.toLong() * popupBounds.height.toLong()
    val targetArea = targetWindow.width.toLong() * targetWindow.height.toLong()
    return popupArea > 0L && targetArea > 0L && popupArea * 2L < targetArea
}

internal fun isAllowedSystemEdgeFloatingButton(
    isActive: Boolean,
    isFocused: Boolean,
    isInPictureInPictureMode: Boolean,
    packageName: String?,
    bounds: GuideVisualBox,
    display: GuideVisualBox,
    density: Float,
    targetWindow: GuideVisualBox = display,
): Boolean {
    if (isActive || isFocused || isInPictureInPictureMode) return false
    if (packageName != "com.android.systemui") return false
    if (!bounds.valid || !display.valid || !targetWindow.valid || density <= 0f) return false
    val maxSide = (72f * density).toInt().coerceAtLeast(1)
    val edgeMargin = (8f * density).toInt().coerceAtLeast(1)
    if (bounds.width > maxSide || bounds.height > maxSide) return false
    if (targetWindow.width < bounds.width * 4) return false
    val nearLeft = bounds.left >= display.left && bounds.left - display.left <= edgeMargin
    val nearRight = bounds.right <= display.right && display.right - bounds.right <= edgeMargin
    return nearLeft || nearRight
}
