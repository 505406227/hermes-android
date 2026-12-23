package app.hermes.android

import androidx.compose.runtime.mutableStateMapOf
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Visual, budget, and CSS curation tokens aligned with Hermes Desktop Comment Mode
 * (`apps/desktop/src/lib/preview-annotate/tokens.ts`).
 */
internal object WebCommentTokens {
    const val ACCENT_BLUE_ARGB: Long = 0xFF2F80EDL
    const val ACCENT_FILL_ARGB: Long = 0x242F80EDL
    const val ACCENT_RING_ARGB: Long = 0x592F80EDL
    const val PILL_BG_ARGB: Long = 0xFF2A2A2AL
    const val PILL_FG_ARGB: Long = 0xFFF4F4F4L
    const val PILL_SEND_ARGB: Long = 0xFF3D3D3DL

    const val MARKER_SIZE_DP: Int = 22
    const val CROP_PAD_CSS_PX: Float = 12f
    const val HTML_BUDGET: Int = 600
    const val MAX_TEXT: Int = 80
    const val MAX_SELECTOR: Int = 180
    const val MAX_DOM_PATH: Int = 240
    const val MAX_CSS_VALUE: Int = 80
    const val GROUP_THRESHOLD: Int = 4

    val CURATED_CSS_KEYS: List<String> =
        listOf(
            "color",
            "background-color",
            "font-size",
            "font-family",
            "font-weight",
            "line-height",
            "letter-spacing",
            "text-align",
            "display",
            "position",
            "width",
            "height",
            "max-width",
            "padding",
            "margin",
            "border",
            "border-radius",
            "box-shadow",
            "opacity",
            "overflow",
            "z-index",
            "transform",
            "flex-direction",
            "gap",
            "grid-template-columns",
            "justify-content",
            "align-items",
        )

    val SEMANTIC_TAGS: Set<String> =
        setOf(
            "a",
            "button",
            "h1",
            "h2",
            "h3",
            "h4",
            "h5",
            "h6",
            "img",
            "input",
            "label",
            "select",
            "textarea",
        )
}

/**
 * Identifies the original server, account, agent/bot profile, and chat session that opened a preview.
 * Prevents cross-session, cross-bot, cross-account, and cross-server leakage.
 */
internal data class WebPreviewProvenance(
    val serverId: String,
    val accountKey: String,
    val botProfile: String,
    val sessionId: String,
    val sourceLabel: String = "",
    val sourcePath: String? = null,
) {
    val profileScopeKey: String
        get() = taskKey(serverId.trimEnd('/'), accountKey, botProfile)

    val sessionScopeKey: String
        get() = taskKey(serverId.trimEnd('/'), accountKey, botProfile, sessionId)

    fun scopeForTab(tabId: String): WebCommentScopeKey =
        WebCommentScopeKey(
            serverId = serverId.trimEnd('/'),
            accountKey = accountKey,
            botProfile = botProfile,
            sessionId = sessionId,
            tabId = tabId,
        )
}

internal data class WebCommentScopeKey(
    val serverId: String,
    val accountKey: String,
    val botProfile: String,
    val sessionId: String,
    val tabId: String,
) {
    val sessionKey: String
        get() = taskKey(serverId.trimEnd('/'), accountKey, botProfile, sessionId)
}

internal enum class WebCommentPinKind {
    ELEMENT,
    AREA,
}

internal enum class WebCommentSelectionTool {
    ELEMENT_TAP,
    BOX_SELECT,
}

internal data class WebCommentRect(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = x + width
    val bottom: Float get() = y + height

    fun normalized(minSize: Float = 8f): WebCommentRect {
        val normX = if (width >= 0f) x else x + width
        val normY = if (height >= 0f) y else y + height
        val normW = kotlin.math.abs(width).coerceAtLeast(minSize)
        val normH = kotlin.math.abs(height).coerceAtLeast(minSize)
        return WebCommentRect(normX, normY, normW, normH)
    }

    fun clampedTo(
        viewportWidth: Float,
        viewportHeight: Float,
        minSize: Float = 8f,
    ): WebCommentRect {
        val base = normalized(minSize)
        val maxW = viewportWidth.coerceAtLeast(minSize)
        val maxH = viewportHeight.coerceAtLeast(minSize)
        val w = base.width.coerceIn(minSize, maxW)
        val h = base.height.coerceIn(minSize, maxH)
        val clampedX = base.x.coerceIn(0f, (maxW - w).coerceAtLeast(0f))
        val clampedY = base.y.coerceIn(0f, (maxH - h).coerceAtLeast(0f))
        return WebCommentRect(clampedX, clampedY, w, h)
    }

    fun padded(
        pad: Float = WebCommentTokens.CROP_PAD_CSS_PX,
        viewportWidth: Float = Float.MAX_VALUE,
        viewportHeight: Float = Float.MAX_VALUE,
    ): WebCommentRect {
        val left = (x - pad).coerceAtLeast(0f)
        val top = (y - pad).coerceAtLeast(0f)
        val rightBound = min(viewportWidth, x + width + pad)
        val bottomBound = min(viewportHeight, y + height + pad)
        return WebCommentRect(
            x = left,
            y = top,
            width = (rightBound - left).coerceAtLeast(1f),
            height = (bottomBound - top).coerceAtLeast(1f),
        )
    }

    fun adjustedByPinchAndDrag(
        panX: Float,
        panY: Float,
        scale: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        minSize: Float = 16f,
    ): WebCommentRect {
        val safeScale = scale.coerceIn(0.4f, 3.0f)
        val centerX = x + width / 2f + panX
        val centerY = y + height / 2f + panY
        val newW = (width * safeScale).coerceIn(minSize, viewportWidth.coerceAtLeast(minSize))
        val newH = (height * safeScale).coerceIn(minSize, viewportHeight.coerceAtLeast(minSize))
        return WebCommentRect(
            x = centerX - newW / 2f,
            y = centerY - newH / 2f,
            width = newW,
            height = newH,
        ).clampedTo(viewportWidth, viewportHeight, minSize)
    }
}

internal data class WebCommentViewport(
    val width: Float,
    val height: Float,
    val scrollX: Float = 0f,
    val scrollY: Float = 0f,
    val devicePixelRatio: Float = 1f,
) {
    fun toPageRect(viewRect: WebCommentRect): WebCommentRect =
        WebCommentRect(
            x = viewRect.x + scrollX,
            y = viewRect.y + scrollY,
            width = viewRect.width,
            height = viewRect.height,
        )

    fun toViewRect(pageRect: WebCommentRect): WebCommentRect =
        WebCommentRect(
            x = pageRect.x - scrollX,
            y = pageRect.y - scrollY,
            width = pageRect.width,
            height = pageRect.height,
        )
}

internal data class WebCommentCropMetadata(
    val rect: WebCommentRect,
    val paddedRect: WebCommentRect,
    val viewport: WebCommentViewport,
    val cropWidthPx: Int = 0,
    val cropHeightPx: Int = 0,
    val imageMime: String = "image/png",
    val imageBytes: ByteArray? = null,
    val imageFileName: String = "",
) {
    val hasImage: Boolean get() = imageBytes != null && imageBytes.isNotEmpty()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WebCommentCropMetadata) return false
        return rect == other.rect &&
            paddedRect == other.paddedRect &&
            viewport == other.viewport &&
            cropWidthPx == other.cropWidthPx &&
            cropHeightPx == other.cropHeightPx &&
            imageMime == other.imageMime &&
            imageFileName == other.imageFileName &&
            imageBytes.contentEquals(other.imageBytes)
    }

    override fun hashCode(): Int {
        var result = rect.hashCode()
        result = 31 * result + paddedRect.hashCode()
        result = 31 * result + viewport.hashCode()
        result = 31 * result + cropWidthPx
        result = 31 * result + cropHeightPx
        result = 31 * result + imageMime.hashCode()
        result = 31 * result + imageFileName.hashCode()
        result = 31 * result + (imageBytes?.contentHashCode() ?: 0)
        return result
    }
}

internal data class WebElementSnapshot(
    val tag: String,
    val selector: String,
    val domPath: String = "",
    val html: String = "",
    val text: String = "",
    val css: Map<String, String> = emptyMap(),
    val id: String? = null,
    val className: String? = null,
    val role: String? = null,
    val attributes: Map<String, String> = emptyMap(),
    val inputType: String? = null,
    val autocomplete: String? = null,
    val wasPassword: Boolean = false,
)

internal data class WebElementIdentity(
    val tag: String,
    val selector: String,
    val domPath: String,
    val html: String,
    val text: String,
    val css: Map<String, String>,
)

internal data class WebPageContext(
    val url: String,
    val title: String,
    val viewport: WebCommentViewport,
    val origin: String = "",
    val isLocalProject: Boolean = false,
    val provenance: WebPreviewProvenance? = null,
)

internal data class WebCommentPin(
    val id: String,
    val number: Int,
    val kind: WebCommentPinKind,
    val note: String,
    val rect: WebCommentRect,
    val pageRect: WebCommentRect,
    val identity: WebElementIdentity? = null,
    val crop: WebCommentCropMetadata? = null,
    val pageContext: WebPageContext,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

internal data class WebCommentDraft(
    val kind: WebCommentPinKind,
    val rect: WebCommentRect,
    val pageRect: WebCommentRect,
    val identity: WebElementIdentity? = null,
    val crop: WebCommentCropMetadata? = null,
    val pageContext: WebPageContext,
    val note: String = "",
    val editingPinId: String? = null,
    val draftId: String =
        java.util.UUID
            .randomUUID()
            .toString(),
)

/**
 * Host-side defense-in-depth redactor aligned with Hermes Desktop's `preview-secret.ts` and `identity.ts`.
 * Strips/redacts passwords, hidden inputs, tokens, credentials, tied password echoes, and URL secrets.
 */
internal object WebCommentRedactor {
    private val secretNameRegex =
        Regex(
            "(?i)key|token|secret|password|passwd|pwd|auth|bearer|session|credential|one-time-code|otp|csrf|xsrf|cookie",
        )
    private val secretQueryParamRegex =
        Regex(
            "(?i)^(token|access_token|refresh_token|id_token|key|api_key|apikey|secret|" +
                "password|passwd|pwd|auth|authorization|session|session_id|sid|code|sig|" +
                "signature|jwt|credential|client_secret|x-api-key)$",
        )
    private val inlineSecretRegex =
        Regex(
            """(?is)(?:bearer\s+[A-Za-z0-9._~+/=-]{8,}|""" +
                """(?:sk|pk|rk|ghp|gho|ghu|ghs|xoxb|xoxp|AKIA|AIza)[A-Za-z0-9_-]{10,}|""" +
                """-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----)""",
        )
    private val urlUserInfoRegex = Regex("""(?i)(https?://)([^/\s@]+)@""")
    private val whitespaceRegex = Regex("""\s+""")
    private val htmlTagRegex = Regex("""(?is)<([a-z][a-z0-9:-]*)(\s[^>]*)?(/?)>""")
    private val htmlAttrRegex =
        Regex("""([a-zA-Z_:][a-zA-Z0-9_.:-]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")
    private val secretTextareaRegex =
        Regex("""(?is)(<textarea\b[^>]*>)(.*?)(</textarea\s*>|$)""")
    private val secretSelectRegex =
        Regex("""(?is)(<select\b[^>]*>)(.*?)(</select\s*>|$)""")
    private val dataSecretOpenTagRegex =
        Regex("""(?is)<([a-z][a-z0-9:-]*)\b([^>]*\bdata-secret(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s"'=<>`]+))?[^>]*)>""")

    fun looksSecret(nameOrValue: String): Boolean = nameOrValue.isNotBlank() && secretNameRegex.containsMatchIn(nameOrValue)

    fun isSecretControl(
        tag: String,
        inputType: String? = null,
        name: String? = null,
        id: String? = null,
        autocomplete: String? = null,
        attributes: Map<String, String> = emptyMap(),
        wasPassword: Boolean = false,
    ): Boolean {
        val lowerTag = tag.lowercase()
        val lowerType = (inputType ?: attributes["type"]).orEmpty().lowercase()
        val autoVal = autocomplete ?: attributes["autocomplete"].orEmpty()
        val hasDataSecret = attributes.keys.any { it.equals("data-secret", ignoreCase = true) }
        if (wasPassword ||
            (lowerTag == "input" && (lowerType == "password" || lowerType == "hidden")) ||
            hasDataSecret ||
            looksSecret(autoVal)
        ) {
            return true
        }
        if (lowerTag == "input" || lowerTag == "textarea" || lowerTag == "select") {
            val fieldName = name ?: attributes["name"].orEmpty()
            val fieldId = id ?: attributes["id"].orEmpty()
            if (looksSecret(fieldName) || looksSecret(fieldId)) {
                return true
            }
        }
        return false
    }

    fun redactUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val withoutUserInfo = urlUserInfoRegex.replace(trimmed) { "${it.groupValues[1]}[redacted]@" }
        val qIdx = withoutUserInfo.indexOf('?')
        if (qIdx < 0) return redactInlineCredentials(withoutUserInfo)
        val hashIdx = withoutUserInfo.indexOf('#', qIdx)
        val base = withoutUserInfo.substring(0, qIdx)
        val query = if (hashIdx >= 0) withoutUserInfo.substring(qIdx + 1, hashIdx) else withoutUserInfo.substring(qIdx + 1)
        val fragment = if (hashIdx >= 0) withoutUserInfo.substring(hashIdx) else ""
        val redactedQuery =
            query
                .split('&')
                .joinToString("&") { pair ->
                    val eq = pair.indexOf('=')
                    if (eq < 0) {
                        pair
                    } else {
                        val key = pair.substring(0, eq)
                        val value = pair.substring(eq + 1)
                        if (secretQueryParamRegex.matches(key) || looksSecret(key) || inlineSecretRegex.containsMatchIn(value)) {
                            "$key=[redacted]"
                        } else {
                            pair
                        }
                    }
                }
        val redactedFragment =
            if (fragment.isNotEmpty() && (looksSecret(fragment) || inlineSecretRegex.containsMatchIn(fragment))) {
                "#[redacted]"
            } else {
                fragment
            }
        return redactInlineCredentials("$base?$redactedQuery$redactedFragment")
    }

    fun redactInlineCredentials(text: String): String {
        if (text.isEmpty()) return ""
        val noUserInfo = urlUserInfoRegex.replace(text) { "${it.groupValues[1]}[redacted]@" }
        return inlineSecretRegex.replace(noUserInfo, "[redacted]")
    }

    fun redactText(
        rawText: String,
        isSecretElement: Boolean = false,
        tiedSecrets: List<String> = emptyList(),
    ): String {
        if (isSecretElement) return "[redacted]"
        var cleaned = redactInlineCredentials(rawText)
        val lowered = cleaned.lowercase()
        for (secret in tiedSecrets) {
            val needle = secret.trim()
            if (needle.isNotEmpty() && lowered.contains(needle.lowercase())) {
                cleaned = Regex(Regex.escape(needle), RegexOption.IGNORE_CASE).replace(cleaned, "[redacted]")
            }
        }
        return clip(cleaned, WebCommentTokens.MAX_TEXT)
    }

    fun redactHtmlMarkup(
        rawHtml: String,
        tiedSecrets: List<String> = emptyList(),
        budget: Int = WebCommentTokens.HTML_BUDGET,
        forceSecretControl: Boolean = false,
    ): String {
        if (rawHtml.isBlank()) return ""
        var out =
            secretTextareaRegex.replace(rawHtml) { match ->
                val open = match.groupValues[1]
                val body = match.groupValues[2]
                val close = match.groupValues[3]
                if (forceSecretControl || tagLooksSecret(open, "textarea") || containsTiedSecret(body, tiedSecrets)) {
                    "$open[redacted]$close"
                } else {
                    "$open${redactInlineCredentials(body)}$close"
                }
            }
        out =
            secretSelectRegex.replace(out) { match ->
                val open = match.groupValues[1]
                val close = match.groupValues[3]
                if (forceSecretControl || tagLooksSecret(open, "select")) {
                    "$open$close"
                } else {
                    match.value
                }
            }
        out = redactDataSecretElements(out)
        var tagIndex = 0
        out =
            htmlTagRegex.replace(out) { match ->
                val currentTagIndex = tagIndex++
                val tag = match.groupValues[1]
                val attrsRaw = match.groupValues[2]
                val selfClose = match.groupValues[3]
                if (attrsRaw.isEmpty()) {
                    match.value
                } else {
                    val parsedAttrs = parseAttrs(attrsRaw)
                    val secretControl =
                        (forceSecretControl && currentTagIndex == 0) ||
                            isSecretControl(
                                tag = tag,
                                attributes = parsedAttrs,
                            )
                    val rebuilt =
                        htmlAttrRegex.replace(attrsRaw) { attrMatch ->
                            val attrName = attrMatch.groupValues[1]
                            val dq = attrMatch.groupValues[2]
                            val sq = attrMatch.groupValues[3]
                            val bare = attrMatch.groupValues[4]
                            val hasValue = attrMatch.value.contains('=')
                            if (!hasValue) {
                                attrMatch.value
                            } else {
                                val rawVal = dq.ifEmpty { sq.ifEmpty { bare } }
                                val shouldRedact =
                                    looksSecret(attrName) ||
                                        (secretControl && attrName.equals("value", ignoreCase = true)) ||
                                        containsTiedSecret(rawVal, tiedSecrets) ||
                                        inlineSecretRegex.containsMatchIn(rawVal)
                                if (shouldRedact) {
                                    "$attrName=\"[redacted]\""
                                } else {
                                    attrMatch.value
                                }
                            }
                        }
                    "<$tag$rebuilt$selfClose>"
                }
            }
        if (forceSecretControl) {
            out = redactRootElementInnerText(out)
        }
        out = redactInlineCredentials(out)
        for (secret in tiedSecrets) {
            val needle = secret.trim()
            if (needle.isNotEmpty()) {
                out = Regex(Regex.escape(needle), RegexOption.IGNORE_CASE).replace(out, "[redacted]")
            }
        }
        return clip(out, budget)
    }

    /**
     * Balanced-tag redaction for any element bearing `data-secret` (including arbitrarily nested
     * children and truncated/unclosed markup).
     */
    private fun redactDataSecretElements(html: String): String {
        val sb = StringBuilder(html.length)
        var cursor = 0
        while (cursor < html.length) {
            val match = dataSecretOpenTagRegex.find(html, cursor) ?: break
            val openEnd = match.range.last + 1
            val openTag = match.value
            val tagName = match.groupValues[1]
            sb.append(html, cursor, openEnd)
            if (openTag.endsWith("/>")) {
                cursor = openEnd
                continue
            }
            val tokenRegex =
                Regex("""(?is)<(/?)(${Regex.escape(tagName)})(?:\s[^>]*)?(/?)>""")
            var depth = 1
            var closeStart = -1
            var closeEnd = html.length
            var scan = openEnd
            while (scan < html.length && depth > 0) {
                val tok = tokenRegex.find(html, scan) ?: break
                val isClosing = tok.groupValues[1] == "/"
                val isSelfClosing = tok.groupValues[3] == "/"
                if (isClosing) {
                    depth--
                    if (depth == 0) {
                        closeStart = tok.range.first
                        closeEnd = tok.range.last + 1
                        break
                    }
                } else if (!isSelfClosing) {
                    depth++
                }
                scan = tok.range.last + 1
            }
            sb.append("[redacted]")
            if (closeStart >= 0) {
                sb.append(html, closeStart, closeEnd)
                cursor = closeEnd
            } else {
                // Truncated unclosed data-secret element: redact everything through end of snippet
                cursor = html.length
            }
        }
        if (cursor < html.length) {
            sb.append(html, cursor, html.length)
        }
        return sb.toString()
    }

    private fun redactRootElementInnerText(html: String): String {
        val firstOpen = htmlTagRegex.find(html) ?: return html
        if (firstOpen.value.endsWith("/>")) return html
        val tag = firstOpen.groupValues[1].lowercase()
        if (tag == "input" || tag == "textarea" || tag == "select") return html
        val openEnd = firstOpen.range.last + 1
        val closeTag = Regex("""(?is)</${Regex.escape(tag)}\s*>$""").find(html.trimEnd())
        return if (closeTag != null && closeTag.range.first >= openEnd) {
            html.substring(0, openEnd) + "[redacted]" + html.substring(closeTag.range.first)
        } else {
            html.substring(0, openEnd) + "[redacted]"
        }
    }

    fun compactIdentity(
        snapshot: WebElementSnapshot,
        tiedSecrets: List<String> = emptyList(),
    ): WebElementIdentity {
        val secretControl =
            isSecretControl(
                tag = snapshot.tag,
                inputType = snapshot.inputType,
                name = snapshot.attributes["name"],
                id = snapshot.id,
                autocomplete = snapshot.autocomplete,
                attributes = snapshot.attributes,
                wasPassword = snapshot.wasPassword,
            )
        val curatedCss = LinkedHashMap<String, String>()
        for (key in WebCommentTokens.CURATED_CSS_KEYS) {
            val camelKey =
                key.replace(Regex("-([a-z])")) { it.groupValues[1].uppercase() }
            val raw = snapshot.css[key] ?: snapshot.css[camelKey]
            if (raw.isNullOrBlank() || raw == "normal" || raw == "none" || raw == "auto" || raw == "0px") {
                continue
            }
            curatedCss[key] = clip(raw, WebCommentTokens.MAX_CSS_VALUE)
        }
        val tag = snapshot.tag.ifBlank { "div" }.lowercase()
        val selector = clip(snapshot.selector.ifBlank { tag }, WebCommentTokens.MAX_SELECTOR)
        val domPath = clip(snapshot.domPath.ifBlank { selector }, WebCommentTokens.MAX_DOM_PATH)
        val text = redactText(snapshot.text, isSecretElement = secretControl, tiedSecrets = tiedSecrets)
        val effectiveTied =
            if (secretControl && snapshot.text.isNotBlank()) {
                tiedSecrets + snapshot.text.trim()
            } else {
                tiedSecrets
            }
        val html =
            if (secretControl && snapshot.html.isBlank()) {
                "<$tag value=\"[redacted]\">"
            } else {
                redactHtmlMarkup(
                    rawHtml = snapshot.html,
                    tiedSecrets = effectiveTied,
                    budget = WebCommentTokens.HTML_BUDGET,
                    forceSecretControl = secretControl,
                )
            }
        return WebElementIdentity(
            tag = tag,
            selector = selector,
            domPath = domPath,
            html = html,
            text = text,
            css = curatedCss,
        )
    }

    fun formatIdentityLine(identity: WebElementIdentity): String {
        if (identity.text.isBlank()) {
            return identity.selector.ifBlank { identity.tag }
        }
        val quoted = "\"${identity.text}\""
        return if (identity.tag in WebCommentTokens.SEMANTIC_TAGS) "${identity.tag} $quoted" else quoted
    }

    internal fun clip(
        value: String,
        maxLen: Int,
    ): String {
        val normalized = whitespaceRegex.replace(value, " ").trim()
        if (normalized.length <= maxLen) return normalized
        return normalized.take((maxLen - 1).coerceAtLeast(1)) + "…"
    }

    private fun parseAttrs(attrsRaw: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (m in htmlAttrRegex.findAll(attrsRaw)) {
            val name = m.groupValues[1].lowercase()
            val value = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
            map[name] = value
        }
        return map
    }

    private fun tagLooksSecret(
        openTag: String,
        tag: String,
    ): Boolean {
        val attrsStart = openTag.indexOfFirst { it.isWhitespace() }
        if (attrsStart < 0) return false
        val attrsRaw = openTag.substring(attrsStart, openTag.length - 1)
        return isSecretControl(tag = tag, attributes = parseAttrs(attrsRaw))
    }

    private fun containsTiedSecret(
        value: String,
        tiedSecrets: List<String>,
    ): Boolean {
        if (tiedSecrets.isEmpty() || value.isBlank()) return false
        val lower = value.lowercase()
        return tiedSecrets.any { s -> s.isNotBlank() && lower.contains(s.trim().lowercase()) }
    }
}

/**
 * Immutable numbered pin stack matching Desktop `stack.ts`:
 * - Numbers increment strictly 1..N in add order.
 * - Deleting pin #2 leaves remaining numbers (#1, #3, ...) untouched and never renumbers them.
 * - Flushing pins to the composer clears active pins while keeping `nextNumber` monotonic in this tab session.
 */
internal data class WebCommentStack(
    val nextNumber: Int = 1,
    val pins: List<WebCommentPin> = emptyList(),
) {
    fun addPin(
        draft: WebCommentDraft,
        nowMs: Long = System.currentTimeMillis(),
    ): WebCommentStack {
        val pinNumber = nextNumber
        val pin =
            WebCommentPin(
                id = "comment-$pinNumber",
                number = pinNumber,
                kind = draft.kind,
                note = draft.note.trim(),
                rect = draft.rect,
                pageRect = draft.pageRect,
                identity = draft.identity,
                crop =
                    draft.crop?.copy(
                        imageFileName = draft.crop.imageFileName.ifBlank { "Comment_$pinNumber.png" },
                    ),
                pageContext = draft.pageContext,
                createdAtMs = nowMs,
                updatedAtMs = nowMs,
            )
        return copy(
            nextNumber = pinNumber + 1,
            pins = pins + pin,
        )
    }

    fun updatePin(
        pinId: String,
        note: String,
        rect: WebCommentRect? = null,
        pageRect: WebCommentRect? = null,
        crop: WebCommentCropMetadata? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): WebCommentStack =
        copy(
            pins =
                pins.map { pin ->
                    if (pin.id == pinId) {
                        pin.copy(
                            note = note.trim(),
                            rect = rect ?: pin.rect,
                            pageRect = pageRect ?: pin.pageRect,
                            crop = crop ?: pin.crop,
                            updatedAtMs = nowMs,
                        )
                    } else {
                        pin
                    }
                },
        )

    fun removePin(pinId: String): WebCommentStack = copy(pins = pins.filterNot { it.id == pinId })

    fun clearFlushedPins(): WebCommentStack = copy(pins = emptyList())

    fun reset(): WebCommentStack = WebCommentStack()
}

internal data class WebCommentSessionState(
    val mode: Boolean = false,
    val tool: WebCommentSelectionTool = WebCommentSelectionTool.ELEMENT_TAP,
    val overlayReady: Boolean = false,
    val draft: WebCommentDraft? = null,
    val stack: WebCommentStack = WebCommentStack(),
    val lastHandoff: WebCommentHandoffPayload? = null,
) {
    val pinCount: Int get() = stack.pins.size
}

internal data class WebCommentPackagedItem(
    val number: Int,
    val kind: WebCommentPinKind,
    val identity: WebElementIdentity?,
    val rect: WebCommentRect,
    val viewport: WebCommentViewport,
    val note: String,
    val prompt: String,
    val crop: WebCommentCropMetadata?,
)

internal data class WebCommentGroup(
    val key: String,
    val label: String,
    val items: List<WebCommentPackagedItem>,
)

internal data class WebCommentCropAttachment(
    val pinNumber: Int,
    val fileName: String,
    val mime: String,
    val bytes: ByteArray,
    val rect: WebCommentRect,
    val viewport: WebCommentViewport,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WebCommentCropAttachment) return false
        return pinNumber == other.pinNumber &&
            fileName == other.fileName &&
            mime == other.mime &&
            rect == other.rect &&
            viewport == other.viewport &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = pinNumber
        result = 31 * result + fileName.hashCode()
        result = 31 * result + mime.hashCode()
        result = 31 * result + rect.hashCode()
        result = 31 * result + viewport.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }
}

/**
 * Immutable handoff bundle ready to attach to the chat composer.
 * `autoSent` is always `false`: saving or handing off comments NEVER auto-submits a turn.
 */
internal data class WebCommentHandoffPayload(
    val scope: WebCommentScopeKey,
    val promptText: String,
    val attachments: List<WebCommentCropAttachment>,
    val groups: List<WebCommentGroup>,
    val pinCount: Int,
    val pageUrl: String,
    val pageTitle: String,
    val provenance: WebPreviewProvenance?,
    val autoSent: Boolean = false,
)

/**
 * Composer handoff contract for `MainActivity.kt` / `ChatScreen.kt` wiring.
 * Deliberately exposes NO `send()` method: comments enter the draft composer for user review.
 */
internal fun interface WebCommentComposerPorts {
    fun attachToComposerDraft(payload: WebCommentHandoffPayload): Boolean
}

/**
 * Structural DOM-region grouping & prompt packaging matching Desktop `group.ts` and `pack.ts`.
 */
internal object WebCommentPackager {
    private const val SEP = ">"

    fun packagePin(pin: WebCommentPin): WebCommentPackagedItem {
        val targetLine =
            if (pin.identity != null) {
                WebCommentRedactor.formatIdentityLine(pin.identity)
            } else {
                "area on the page (${pin.rect.width.roundToInt()}×${pin.rect.height.roundToInt()}px)"
            }
        val identity = pin.identity
        val stylesLine =
            identity
                ?.css
                ?.entries
                ?.takeIf { it.isNotEmpty() }
                ?.joinToString("; ") { (k, v) -> "$k: $v" }
                ?.let { "Styles: $it" }
                .orEmpty()
        val rectLine =
            "Region: x=${pin.rect.x.roundToInt()}, y=${pin.rect.y.roundToInt()}, " +
                "${pin.rect.width.roundToInt()}×${pin.rect.height.roundToInt()}px " +
                "(viewport ${pin.pageContext.viewport.width.roundToInt()}×${pin.pageContext.viewport.height.roundToInt()}, " +
                "scroll ${pin.pageContext.viewport.scrollX.roundToInt()},${pin.pageContext.viewport.scrollY.roundToInt()})"
        val domPathLine =
            identity
                ?.domPath
                ?.takeIf { it.isNotBlank() && it != identity.selector }
                ?.let { "DOM Path: $it" }
                .orEmpty()
        val cleanNote = WebCommentRedactor.redactInlineCredentials(pin.note.trim())
        val imageLine =
            if (pin.crop?.hasImage == true) {
                "Image ${pin.number} marks the target in blue."
            } else {
                ""
            }
        val prompt =
            listOf(
                "Comment ${pin.number}",
                "Target: $targetLine",
                identity
                    ?.selector
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "Selector: $it" }
                    .orEmpty(),
                domPathLine,
                rectLine,
                identity
                    ?.html
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "HTML: $it" }
                    .orEmpty(),
                stylesLine,
                cleanNote.takeIf { it.isNotBlank() }?.let { "Note: $it" }.orEmpty(),
                imageLine,
            ).filter { it.isNotBlank() }.joinToString("\n")

        return WebCommentPackagedItem(
            number = pin.number,
            kind = pin.kind,
            identity = identity,
            rect = pin.rect,
            viewport = pin.pageContext.viewport,
            note = cleanNote,
            prompt = prompt,
            crop = pin.crop,
        )
    }

    fun packageStack(pins: List<WebCommentPin>): List<WebCommentPackagedItem> = pins.map(::packagePin)

    fun computeSplitDepth(selectors: List<String>): Int {
        val parts = selectors.map(::ancestorPath)
        if (parts.size < 2) {
            return if (parts.firstOrNull()?.isNotEmpty() == true) 1 else 0
        }
        val shortest = parts.minOf { it.size }
        for (depth in 1..shortest) {
            val seen = parts.mapTo(HashSet()) { prefixAt(it, depth) }
            if (seen.size > 1) return depth
        }
        return if (parts.any { it.size > shortest }) shortest + 1 else shortest
    }

    fun groupComments(items: List<WebCommentPackagedItem>): List<WebCommentGroup> {
        val placed = items.filter { !it.identity?.selector.isNullOrBlank() }
        val loose = items.filter { it.identity?.selector.isNullOrBlank() }
        val result = ArrayList<WebCommentGroup>()
        if (placed.isNotEmpty()) {
            val depth = computeSplitDepth(placed.map { it.identity?.selector.orEmpty() })
            val initial = bucket(placed, depth)
            val refined = refine(initial, placed.size)
            result.addAll(flattenNested(refined))
        }
        if (loose.isNotEmpty()) {
            result.add(WebCommentGroup(key = "", label = "", items = loose))
        }
        return result
    }

    fun formatPrompt(
        items: List<WebCommentPackagedItem>,
        pageContext: WebPageContext?,
    ): String {
        if (items.isEmpty()) return ""
        val redactedUrl = pageContext?.url?.let(WebCommentRedactor::redactUrl).orEmpty()
        val where = if (redactedUrl.isNotBlank()) " on $redactedUrl" else ""
        val titleHint =
            pageContext
                ?.title
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { "Page: $it" }
                .orEmpty()
        val sourcePathHint =
            pageContext
                ?.provenance
                ?.sourcePath
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?.let { "Source: $it" }
                .orEmpty()
        val metaLines = listOf(titleHint, sourcePathHint).filter { it.isNotBlank() }
        val count = items.size
        if (count == 1) {
            return buildList {
                add("I left a comment$where in the in-app browser.")
                addAll(metaLines)
                add("")
                add(items.first().prompt)
            }.joinToString("\n")
        }
        val groups = groupComments(items)
        if (count < WebCommentTokens.GROUP_THRESHOLD || groups.size < 2) {
            return buildList {
                add("I left $count comments$where in the in-app browser.")
                addAll(metaLines)
                add("")
                addAll(items.map { it.prompt })
            }.joinToString("\n")
        }
        val sections =
            groups.flatMapIndexed { index, group ->
                val heading = groupHeading(group, index)
                listOf(heading) + group.items.map { it.prompt } + listOf("")
            }
        return buildList {
            add("I left $count comments$where in the in-app browser (grouped into ${groups.size} page regions).")
            addAll(metaLines)
            add("")
            addAll(sections)
        }.joinToString("\n").trimEnd()
    }

    fun buildHandoffPayload(
        scope: WebCommentScopeKey,
        pins: List<WebCommentPin>,
        pageContext: WebPageContext?,
    ): WebCommentHandoffPayload {
        val items = packageStack(pins)
        val groups = groupComments(items)
        val effectiveContext = pageContext ?: pins.lastOrNull()?.pageContext
        val prompt = formatPrompt(items, effectiveContext)
        val attachments =
            items.mapNotNull { item ->
                val crop = item.crop ?: return@mapNotNull null
                val bytes = crop.imageBytes?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                WebCommentCropAttachment(
                    pinNumber = item.number,
                    fileName = crop.imageFileName.ifBlank { "Comment_${item.number}.png" },
                    mime = crop.imageMime.ifBlank { "image/png" },
                    bytes = bytes,
                    rect = item.rect,
                    viewport = item.viewport,
                )
            }
        return WebCommentHandoffPayload(
            scope = scope,
            promptText = prompt,
            attachments = attachments,
            groups = groups,
            pinCount = items.size,
            pageUrl = effectiveContext?.url?.let(WebCommentRedactor::redactUrl).orEmpty(),
            pageTitle = effectiveContext?.title.orEmpty(),
            provenance = effectiveContext?.provenance,
            autoSent = false,
        )
    }

    private fun groupHeading(
        group: WebCommentGroup,
        index: Int,
    ): String {
        val regionName = if (group.label.isNotBlank()) "`${group.label}`" else "Unanchored (dragged areas)"
        val suffix = if (group.items.size == 1) "" else "s"
        return "Group ${index + 1} — $regionName (${group.items.size} comment$suffix)"
    }

    private fun segments(selector: String): List<String> = selector.split(SEP).filter { it.isNotBlank() }

    private fun ancestorPath(selector: String): List<String> {
        val parts = segments(selector)
        return if (parts.size > 1) parts.dropLast(1) else parts
    }

    private fun prefixAt(
        parts: List<String>,
        depth: Int,
    ): String = parts.take(depth).joinToString(SEP)

    private fun labelFor(key: String): String = segments(key).lastOrNull().orEmpty()

    private fun bucket(
        items: List<WebCommentPackagedItem>,
        depth: Int,
    ): List<WebCommentGroup> {
        val byKey = LinkedHashMap<String, MutableList<WebCommentPackagedItem>>()
        for (item in items) {
            val key = prefixAt(ancestorPath(item.identity?.selector.orEmpty()), depth)
            byKey.getOrPut(key) { ArrayList() }.add(item)
        }
        return byKey.entries.map { (key, list) ->
            WebCommentGroup(key = key, label = labelFor(key), items = list)
        }
    }

    private fun refine(
        groups: List<WebCommentGroup>,
        total: Int,
    ): List<WebCommentGroup> {
        val ceiling = max(2, ceil(total / 3.0).toInt())
        var current = groups
        repeat(total) {
            val target = current.firstOrNull { it.items.size > ceiling } ?: return current
            val deeper = computeSplitDepth(target.items.map { it.identity?.selector.orEmpty() })
            val split = bucket(target.items, deeper)
            if (split.size < 2) return current
            current = current.flatMap { g -> if (g === target) split else listOf(g) }
        }
        return current
    }

    private fun flattenNested(groups: List<WebCommentGroup>): List<WebCommentGroup> {
        fun firstNumber(g: WebCommentGroup): Int = g.items.firstOrNull()?.number ?: 0

        fun selectorsOf(g: WebCommentGroup): List<String> = g.items.mapNotNull { it.identity?.selector?.takeIf { s -> s.isNotBlank() } }

        fun owns(
            parent: WebCommentGroup,
            child: WebCommentGroup,
        ): Boolean {
            val parents = selectorsOf(parent)
            val children = selectorsOf(child)
            if (parents.isEmpty() || children.isEmpty()) return false
            return children.all { childSel ->
                parents.any { parentSel -> childSel == parentSel || childSel.startsWith("$parentSel$SEP") }
            }
        }

        val sorted =
            groups.sortedWith(
                compareBy<WebCommentGroup> { g -> selectorsOf(g).minOfOrNull { it.length } ?: Int.MAX_VALUE }
                    .thenBy { firstNumber(it) },
            )
        val kept = ArrayList<MutableGroup>()
        for (group in sorted) {
            val parent =
                kept.firstOrNull { candidate ->
                    candidate.key.isNotEmpty() && owns(candidate.toImmutable(), group)
                }
            if (parent != null) {
                parent.items.addAll(group.items)
                parent.items.sortBy { it.number }
                val newKey = sharedSelectorPrefix(parent.items.mapNotNull { it.identity?.selector })
                parent.key = newKey
                parent.label = labelFor(newKey)
            } else {
                kept.add(MutableGroup(group.key, group.label, group.items.toMutableList()))
            }
        }
        kept.sortBy { it.items.firstOrNull()?.number ?: 0 }
        return kept.map { it.toImmutable() }
    }

    private fun sharedSelectorPrefix(selectors: List<String>): String {
        if (selectors.isEmpty()) return ""
        val parts = selectors.map(::segments)
        val shortest = parts.minOf { it.size }
        val common = ArrayList<String>(shortest)
        for (i in 0 until shortest) {
            val seg = parts[0][i]
            if (parts.any { it[i] != seg }) break
            common.add(seg)
        }
        return common.joinToString(SEP)
    }

    private class MutableGroup(
        var key: String,
        var label: String,
        val items: MutableList<WebCommentPackagedItem>,
    ) {
        fun toImmutable(): WebCommentGroup = WebCommentGroup(key = key, label = label, items = items.toList())
    }
}

/**
 * Compose-observable store isolating Comment Mode sessions strictly per
 * `(serverId, accountKey, botProfile, sessionId, tabId)`.
 * Saving or handing off annotations NEVER auto-sends a chat message.
 */
internal class WebCommentSessionStore(
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val states = mutableStateMapOf<WebCommentScopeKey, WebCommentSessionState>()

    fun stateFor(scope: WebCommentScopeKey): WebCommentSessionState = states[scope] ?: WebCommentSessionState()

    fun pinCount(scope: WebCommentScopeKey): Int = stateFor(scope).pinCount

    fun beginCommentMode(scope: WebCommentScopeKey): WebCommentSessionState = update(scope) { it.copy(mode = true) }

    fun endCommentMode(scope: WebCommentScopeKey): WebCommentSessionState =
        update(scope) { it.copy(mode = false, draft = null, overlayReady = false) }

    fun setOverlayReady(
        scope: WebCommentScopeKey,
        ready: Boolean,
    ): WebCommentSessionState = update(scope) { it.copy(overlayReady = ready) }

    fun setSelectionTool(
        scope: WebCommentScopeKey,
        tool: WebCommentSelectionTool,
    ): WebCommentSessionState = update(scope) { it.copy(tool = tool) }

    fun startDraft(
        scope: WebCommentScopeKey,
        draft: WebCommentDraft,
    ): WebCommentSessionState = update(scope) { it.copy(mode = true, draft = draft) }

    /**
     * Updates the selected DOM target (e.g. expanding to parent element) while preserving
     * any in-progress note and [WebCommentDraft.editingPinId] when editing an existing pin.
     */
    fun replaceDraftTarget(
        scope: WebCommentScopeKey,
        kind: WebCommentPinKind,
        rect: WebCommentRect,
        pageRect: WebCommentRect,
        identity: WebElementIdentity?,
        pageContext: WebPageContext,
    ): WebCommentSessionState =
        update(scope) { state ->
            val existing = state.draft
            val nextDraft =
                if (existing != null) {
                    existing.copy(
                        kind = kind,
                        rect = rect,
                        pageRect = pageRect,
                        identity = identity,
                        crop = null,
                        pageContext = pageContext,
                        draftId =
                            java.util.UUID
                                .randomUUID()
                                .toString(),
                    )
                } else {
                    WebCommentDraft(
                        kind = kind,
                        rect = rect,
                        pageRect = pageRect,
                        identity = identity,
                        pageContext = pageContext,
                    )
                }
            state.copy(mode = true, draft = nextDraft)
        }

    fun cancelDraft(scope: WebCommentScopeKey): WebCommentSessionState = update(scope) { it.copy(draft = null) }

    fun updateDraftNote(
        scope: WebCommentScopeKey,
        note: String,
    ): WebCommentSessionState =
        update(scope) { state ->
            val current = state.draft ?: return@update state
            state.copy(draft = current.copy(note = note))
        }

    fun adjustDraftRect(
        scope: WebCommentScopeKey,
        rect: WebCommentRect,
        pageRect: WebCommentRect,
        crop: WebCommentCropMetadata? = null,
    ): WebCommentSessionState =
        update(scope) { state ->
            val current = state.draft ?: return@update state
            state.copy(
                draft =
                    current.copy(
                        rect = rect,
                        pageRect = pageRect,
                        crop =
                            if (crop != null) {
                                crop
                            } else if (current.rect == rect) {
                                current.crop
                            } else {
                                null
                            },
                    ),
            )
        }

    /**
     * Attaches an asynchronously captured screenshot crop ONLY if the active draft still
     * matches [expectedDraftId] and [expectedRect], preventing stale captures from overwriting
     * user pinch/drag range adjustments or newer element selections.
     */
    fun attachDraftCropIfMatching(
        scope: WebCommentScopeKey,
        expectedDraftId: String,
        expectedRect: WebCommentRect,
        crop: WebCommentCropMetadata,
    ): Boolean {
        val current = stateFor(scope)
        val draft = current.draft ?: return false
        if (draft.draftId != expectedDraftId || draft.rect != expectedRect) return false
        states[scope] = current.copy(draft = draft.copy(crop = crop))
        return true
    }

    /**
     * Saves the active draft as a new numbered pin (or updates an existing pin when editing).
     * NEVER sends a message or clears other pins.
     */
    fun saveDraft(
        scope: WebCommentScopeKey,
        noteOverride: String? = null,
        cropOverride: WebCommentCropMetadata? = null,
    ): WebCommentPin? {
        val current = stateFor(scope)
        val draft = current.draft ?: return null
        val finalNote = (noteOverride ?: draft.note).trim()
        val finalCrop = cropOverride ?: draft.crop
        val now = clock()
        val editId = draft.editingPinId
        val nextStack =
            if (editId != null) {
                current.stack.updatePin(
                    pinId = editId,
                    note = finalNote,
                    rect = draft.rect,
                    pageRect = draft.pageRect,
                    crop = finalCrop,
                    nowMs = now,
                )
            } else {
                current.stack.addPin(
                    draft = draft.copy(note = finalNote, crop = finalCrop),
                    nowMs = now,
                )
            }
        states[scope] = current.copy(draft = null, stack = nextStack)
        return if (editId != null) {
            nextStack.pins.firstOrNull { it.id == editId }
        } else {
            nextStack.pins.lastOrNull()
        }
    }

    fun beginEditPin(
        scope: WebCommentScopeKey,
        pinId: String,
    ): WebCommentSessionState =
        update(scope) { state ->
            val pin = state.stack.pins.firstOrNull { it.id == pinId } ?: return@update state
            state.copy(
                mode = true,
                draft =
                    WebCommentDraft(
                        kind = pin.kind,
                        rect = pin.rect,
                        pageRect = pin.pageRect,
                        identity = pin.identity,
                        crop = pin.crop,
                        pageContext = pin.pageContext,
                        note = pin.note,
                        editingPinId = pin.id,
                    ),
            )
        }

    fun updatePinNote(
        scope: WebCommentScopeKey,
        pinId: String,
        note: String,
    ): WebCommentSessionState =
        update(scope) { state ->
            state.copy(stack = state.stack.updatePin(pinId = pinId, note = note, nowMs = clock()))
        }

    fun updatePinPositions(
        scope: WebCommentScopeKey,
        positionsByNumber: Map<Int, Pair<WebCommentRect, WebCommentRect>>,
    ): WebCommentSessionState =
        update(scope) { state ->
            if (positionsByNumber.isEmpty() || state.stack.pins.isEmpty()) return@update state
            val updatedPins =
                state.stack.pins.map { pin ->
                    val pos = positionsByNumber[pin.number] ?: return@map pin
                    pin.copy(rect = pos.first, pageRect = pos.second)
                }
            state.copy(stack = state.stack.copy(pins = updatedPins))
        }

    /**
     * Deletes a single pin while strictly preserving the numbering of all remaining pins.
     */
    fun deletePin(
        scope: WebCommentScopeKey,
        pinId: String,
    ): WebCommentSessionState =
        update(scope) { state ->
            val nextDraft = state.draft?.takeUnless { it.editingPinId == pinId }
            state.copy(draft = nextDraft, stack = state.stack.removePin(pinId))
        }

    /**
     * Packages all active pins into a grouped, redacted composer payload.
     * Does NOT send or mutate pins until `handoffToComposer` confirms attachment.
     */
    fun prepareComposerHandoff(
        scope: WebCommentScopeKey,
        pageContext: WebPageContext? = null,
    ): WebCommentHandoffPayload? {
        val state = stateFor(scope)
        if (state.stack.pins.isEmpty()) return null
        return WebCommentPackager.buildHandoffPayload(
            scope = scope,
            pins = state.stack.pins,
            pageContext = pageContext,
        )
    }

    /**
     * Hands off grouped annotations + crop screenshots into the composer draft via [ports].
     * NEVER auto-sends. On accepted handoff, clears flushed pins while preserving monotonic `nextNumber`.
     */
    fun handoffToComposer(
        scope: WebCommentScopeKey,
        ports: WebCommentComposerPorts,
        pageContext: WebPageContext? = null,
        clearAfterAccept: Boolean = true,
    ): WebCommentHandoffPayload? {
        val payload = prepareComposerHandoff(scope, pageContext) ?: return null
        val accepted = ports.attachToComposerDraft(payload)
        if (!accepted) return null
        update(scope) { state ->
            state.copy(
                draft = null,
                stack = if (clearAfterAccept) state.stack.clearFlushedPins() else state.stack,
                lastHandoff = payload,
            )
        }
        return payload
    }

    fun clearScope(scope: WebCommentScopeKey) {
        states.remove(scope)
    }

    fun clearSession(provenance: WebPreviewProvenance) {
        val prefix = provenance.sessionScopeKey
        val matching = states.keys.filter { it.sessionKey == prefix }
        for (key in matching) {
            states.remove(key)
        }
    }

    fun activeScopes(): Set<WebCommentScopeKey> = states.keys.toSet()

    private fun update(
        scope: WebCommentScopeKey,
        transform: (WebCommentSessionState) -> WebCommentSessionState,
    ): WebCommentSessionState {
        val next = transform(stateFor(scope))
        states[scope] = next
        return next
    }
}
