package app.hermes.android

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.commonmark.node.Node

internal enum class WebFormat(
    val label: String,
    val file: String,
    val mime: String,
) {
    HTML("网页", "网页.html", "text/html"),
    SVG("SVG", "图.svg", "image/svg+xml"),
    PNG("图片", "图片.png", "image/png"),
    JPEG("图片", "图片.jpg", "image/jpeg"),
    WEBP("图片", "图片.webp", "image/webp"),
    GIF("图片", "图片.gif", "image/gif"),
    AVIF("图片", "图片.avif", "image/avif"),
    ;

    val bitmap: Boolean get() = this != HTML && this != SVG

    fun fileBytes(source: String): ByteArray =
        if (bitmap) {
            java.util.Base64
                .getDecoder()
                .decode(source.substringAfter(','))
        } else {
            source.toByteArray()
        }
}

internal fun inlineImageFormat(url: String): WebFormat? {
    if (!url.startsWith("data:image/", true)) return null
    val comma = url.indexOf(',')
    if (comma !in 18..35 || url.length <= comma + 1) return null
    val type =
        WebFormat.entries.firstOrNull {
            it.bitmap && url.substring(0, comma).equals("data:" + it.mime + ";base64", true)
        } ?: return null
    val payload = url.substring(comma + 1)
    if (payload.length % 4 == 1 || ('=' in payload && payload.length % 4 != 0) || !imagePayload.matches(payload)) return null
    return type
}

private val imagePayload = Regex("""[A-Za-z0-9+/]++={0,2}""")
private val rootSvg = Regex("""(?i)^\s*<svg\b[^>]*>""")
private val viewBox = Regex("""(?i)\sviewBox\s*=""")
private val svgWidth = Regex("""(?i)\swidth\s*=\s*['"]\s*(\d+(?:\.\d+)?)(?:px)?\s*['"]""")
private val svgHeight = Regex("""(?i)\sheight\s*=\s*['"]\s*(\d+(?:\.\d+)?)(?:px)?\s*['"]""")

/** Only the preview gets a scalable viewport. Saving or copying preserves the exact model output. */
internal fun scalableSvg(markup: String): String {
    val root = rootSvg.find(markup)?.value ?: return markup
    if (viewBox.containsMatchIn(root)) return markup
    val w = svgWidth.find(root)?.groupValues?.get(1) ?: return markup
    val h = svgHeight.find(root)?.groupValues?.get(1) ?: return markup
    if (listOf(w, h).any { dim -> dim.toFloatOrNull()?.let { it.isFinite() && it > 0 } != true }) return markup
    val offset = root.indexOf('<') + 4
    return markup.substring(0, offset) + " viewBox=\"0 0 $w $h\"" + markup.substring(offset)
}

/** All offsets point into the original text. A typing cursor must never reveal a later part. */
internal class MessageDocument(
    val start: Int,
    val end: Int,
    val format: WebFormat,
    val complete: Boolean,
    private val fence: AssistantCodeFence? = null,
) {
    fun revealed(
        source: String,
        visible: Int,
    ): String {
        val cutoff = visible.coerceIn(start, end)
        return fence?.visibleCode(source, cutoff) ?: source.substring(start, cutoff)
    }
}

private val documentStart =
    Regex(
        """(?im)(?:^ {0,3}|(?<=[：。！？])[ \t]*(?=<svg\b))(<(?:!doctype\s+html\b|html\b|svg\b|body\b|main\b|article\b|section\b|div\b|canvas\b|table\b|figure\b|style\b|head\b|\?xml\b))""",
    )
private val declaredRoot =
    Regex("""(?is)^\s*(?:<\?xml[^>]*>\s*)?<(svg|html|!doctype\s+html|body|main|article|section|div|canvas|table|figure|style|head)\b""")
private val documentTokens =
    Regex(
        """(?is)<!--.*?-->|<!\[CDATA\[.*?]]>|<(script|style|textarea|title)\b[^>]*>.*?</\1\s*>|<(/?)([a-z][\w:-]*)(?:[^'"><]++|'[^']*'|"[^"]*")*+>""",
    )

private fun formatForFence(
    type: String,
    code: String,
): WebFormat? =
    when (type.lowercase().substringBefore(';')) {
        "html", "htm", "text/html", "xhtml", "application/xhtml+xml", "html5" -> WebFormat.HTML
        "svg", "image/svg+xml" -> WebFormat.SVG
        "", "xml", "text/xml" ->
            when (
                val root =
                    declaredRoot
                        .find(code)
                        ?.groupValues
                        ?.get(1)
                        ?.lowercase()
            ) {
                null -> null
                "svg" -> WebFormat.SVG
                else -> WebFormat.HTML.takeIf { type.isBlank() || root == "html" }
            }
        else -> null
    }

/** A bare document may span several Markdown paragraphs. Keep nested roots and raw text elements intact. */
private fun rawEnd(
    source: String,
    start: Int,
    root: String,
): Int? {
    var depth = 0
    for (token in documentTokens.findAll(source, start)) {
        val values = token.groupValues
        if (!values[3].equals(root, true)) continue
        if (values[2] == "/") {
            depth--
        } else if (!token.value.endsWith("/>")) {
            depth++
        }
        if (depth == 0) return token.range.last + 1
    }
    return null
}

internal fun messageDocuments(
    source: String,
    parsed: Node? = null,
): List<MessageDocument> {
    if ('<' !in source && "\u0060\u0060\u0060" !in source && "~~~" !in source) return emptyList()
    val fences = assistantCodeFences(source, parsed)
    val documents = mutableListOf<MessageDocument>()
    var position = 0
    var i = 0
    var match = if ('<' in source) documentStart.find(source) else null
    while (position < source.length) {
        val fence = fences.getOrNull(i)
        if (fence != null && fence.start < position) {
            i++
            continue
        }
        if (match != null && match.range.first < position) {
            match = documentStart.find(source, position)
            continue
        }
        if (fence != null && (match == null || fence.start <= match.range.first)) {
            val format = formatForFence(fence.language, fence.visibleCode(source, minOf(fence.bodyStart + 512, fence.endExclusive)))
            if (format != null) documents += MessageDocument(fence.start, fence.endExclusive, format, fence.closed, fence)
            position = fence.endExclusive
            i++
        } else {
            val opening = match ?: break
            val start = opening.groups[1]!!.range.first
            val tag = opening.groupValues[1].drop(1).lowercase()
            var root =
                when {
                    tag.startsWith("!doctype") -> "html"
                    tag == "?xml" -> "svg"
                    tag == "head" -> "body"
                    else -> tag
                }
            if (tag == "?xml" && !source.substring(start, minOf(start + 512, source.length)).contains("<svg", true)) {
                position = opening.range.last + 1
                continue
            }
            if (root == "style") {
                val endStyle = source.indexOf("</style>", start, ignoreCase = true)
                val following =
                    if (endStyle >=
                        0
                    ) {
                        declaredRoot.find(source.substring(endStyle + 8, minOf(endStyle + 520, source.length)))
                    } else {
                        null
                    }
                if (following == null || following.groupValues[1].equals("style", true)) {
                    position = opening.range.last + 1
                    continue
                }
                root = following.groupValues[1].lowercase()
            }
            val close = rawEnd(source, start, root)
            val format = if (root == "svg" && tag != "style") WebFormat.SVG else WebFormat.HTML
            val end = close ?: source.length
            documents += MessageDocument(start, end, format, close != null)
            position = end
        }
    }
    return documents
}

internal fun browserUrl(
    input: String,
    typed: Boolean = false,
): String? {
    val raw = input.trim()
    if (raw.isBlank() || raw.length > 8192 || raw.any { it.isISOControl() || it == '\\' || it.isWhitespace() }) return null
    val value = if (typed && "://" !in raw) "https://$raw" else raw
    if (!value.startsWith("https://", true) && !value.startsWith("http://", true)) return null
    val authority = value.substringAfter("://").takeWhile { it !in "/?#" }
    if (authority.isEmpty() || '@' in authority || '%' in authority) return null
    val url = value.toHttpUrlOrNull() ?: return null
    val host = url.host.trimEnd('.')
    if (host.isEmpty() ||
        host in setOf("localhost", "on-device.hermes.invalid", "::1", "::") ||
        host.endsWith(".localhost") ||
        host.startsWith("127.") ||
        host.startsWith("0.") ||
        host.matches(Regex("""(?i)(?:0x[\da-f]+|\d+)(?:\.(?:0x[\da-f]+|\d+)){0,2}""")) ||
        url.username.isNotEmpty() ||
        url.password.isNotEmpty()
    ) {
        return null
    }
    return url.toString()
}

// The title callback carries only the layout dimensions. It gives a page no access to Android.
// Use the actual visible width, including on rotation. A fixed-width two-page spread gets
// a wider CSS viewport, while fluid layouts keep the device width and their own breakpoints.
private const val documentSizing = """
(() => {
    const viewport = document.querySelector('meta[name=viewport]');
    let scheduled = false, last = '', fixed = 0, savedTitle = '', previous = null;
    function measure() {
        scheduled = false;
        const body = document.body, root = document.documentElement;
        if (!body || !root.clientWidth) return;
        const width = Math.ceil(Math.max(root.scrollWidth, body.scrollWidth));
        if (width > root.clientWidth + 3 && width > fixed && width <= 10000) {
            fixed = width;
            viewport.content = 'width=' + fixed;
            return schedule();
        }
        const view = root.clientHeight;
        const height = Math.ceil(Math.max(body.getBoundingClientRect().bottom + scrollY,
            body.scrollHeight, root.scrollHeight > view + 1 ? root.scrollHeight : 0));
        // A 100vh panel plus a footer grows with its own parent. Once the parent
        // honored a measurement, let the browser scroll the viewport-dependent remainder.
        const prior = previous;
        if (prior && prior.width === root.clientWidth && view === prior.view && height === prior.height) return;
        previous = {width: root.clientWidth, view, height};
        if (prior && prior.width === root.clientWidth && prior.height > prior.view &&
            view > prior.view && height > view && height - prior.height >= (view - prior.view) * 0.8) return;
        const report = 'hermes-size:' + root.clientWidth + ':' + Math.max(1, height);
        if (report !== last) {
            last = report;
            if (!document.title.startsWith('hermes-size:')) savedTitle = document.title;
            document.title = report;
            setTimeout(() => { if (document.title === report) document.title = savedTitle; }, 80);
        }
    }
    function schedule() {
        if (!scheduled) { scheduled = true; requestAnimationFrame(measure); }
    }
    function reset() {
        fixed = 0;
        previous = null;
        viewport.content = 'width=device-width,initial-scale=1';
        schedule();
    }
    addEventListener('DOMContentLoaded', () => {
        for (const meta of document.querySelectorAll('meta[name=viewport i]')) {
            if (meta !== viewport) meta.remove();
        }
        const observer = new ResizeObserver(schedule);
        observer.observe(document.body);
        observer.observe(document.documentElement);
        addEventListener('resize', () => {
            if (fixed && innerWidth > fixed + 2) reset();
            else schedule();
        });
        addEventListener('orientationchange', reset);
        addEventListener('load', schedule);
        reset();
    }, {once: true});
})();
"""

internal fun offlinePreviewHtml(
    format: WebFormat,
    source: String,
    scripts: Boolean,
    metricsNonce: String? = null,
): String {
    val script =
        when {
            scripts && format == WebFormat.HTML -> "'unsafe-inline'"
            format == WebFormat.HTML && metricsNonce != null -> "'nonce-$metricsNonce'"
            else -> "'none'"
        }
    val policy =
        "default-src 'none'; script-src $script; style-src 'unsafe-inline'; img-src data: blob:; " +
            "font-src data:; media-src data: blob:; connect-src 'none'; object-src 'none'; frame-src 'none'; " +
            "worker-src 'none'; base-uri 'none'; form-action 'none'"
    val css =
        if (format.bitmap) {
            "html,body{margin:0;height:100%}img{width:100%;height:100%;object-fit:contain;display:block}"
        } else if (format == WebFormat.SVG) {
            "html,body{margin:0;width:100%;height:100%;overflow:hidden}body>svg{display:block;width:100%;height:100%}"
        } else {
            "body{display:flow-root;margin:0;overflow-wrap:anywhere}img,video,canvas,svg{max-width:100%}html{overflow:auto}"
        }
    val clean = source.trimStart('\uFEFF').replaceFirst(Regex("""(?is)^\s*(?:<\?xml.*?\?>\s*)?(?:<!doctype[^>]*>\s*)?"""), "")
    val input =
        when {
            format.bitmap -> {
                require(inlineImageFormat(source) == format)
                "<img src=\"$source\">"
            }
            format == WebFormat.SVG -> scalableSvg(clean)
            else -> clean
        }
    val sizing =
        if (format == WebFormat.HTML && metricsNonce != null) {
            require(metricsNonce.matches(Regex("[a-f0-9-]{36}")))
            """<script nonce="$metricsNonce">$documentSizing</script>"""
        } else {
            ""
        }
    return "<!doctype html><meta charset=utf-8><meta http-equiv=\"Content-Security-Policy\" content=\"$policy\">" +
        "<meta name=\"referrer\" content=\"no-referrer\"><meta http-equiv=\"x-dns-prefetch-control\" content=\"off\">" +
        "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>$css</style>$sizing$input"
}
