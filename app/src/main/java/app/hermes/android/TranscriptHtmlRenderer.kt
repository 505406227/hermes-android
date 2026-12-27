package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val MAX_OFFLINE_DOCUMENT_CHARS = 500_000
private const val MAX_OFFLINE_DOCUMENT_HEIGHT_PX = 3_200
private const val MAX_OFFLINE_DOCUMENT_TILES = 3
private const val OFFLINE_RENDER_CSP =
    "default-src 'none'; script-src 'none'; style-src 'unsafe-inline'; img-src data: blob:; " +
        "font-src data:; media-src 'none'; connect-src 'none'; object-src 'none'; frame-src 'none'; " +
        "worker-src 'none'; base-uri 'none'; form-action 'none'"

internal typealias TranscriptDocumentRasterizer = suspend (format: WebFormat, code: String, widthPx: Int) -> List<Bitmap>

/**
 * Air-gapped offscreen WebView rasterizer for inline HTML/SVG share export.
 * Scripts, file access, storage, mixed content, and every network/subresource request are hard-blocked.
 */
internal suspend fun renderOfflineDocumentBitmap(
    context: Context,
    format: WebFormat,
    code: String,
    widthPx: Int,
    maxHeightPx: Int = MAX_OFFLINE_DOCUMENT_HEIGHT_PX,
): Bitmap? =
    renderOfflineDocumentBitmaps(
        context = context,
        format = format,
        code = code,
        widthPx = widthPx,
        tileHeightPx = maxHeightPx,
        maxTiles = 1,
    ).firstOrNull()

internal suspend fun renderOfflineDocumentBitmaps(
    context: Context,
    format: WebFormat,
    code: String,
    widthPx: Int,
    tileHeightPx: Int = MAX_OFFLINE_DOCUMENT_HEIGHT_PX,
    maxTiles: Int = MAX_OFFLINE_DOCUMENT_TILES,
): List<Bitmap> {
    if (
        (format != WebFormat.HTML && format != WebFormat.SVG) ||
        code.isBlank() ||
        code.length > MAX_OFFLINE_DOCUMENT_CHARS ||
        (format == WebFormat.SVG && code.length > SVG_MAX_CHARS) ||
        widthPx !in 1..2048 ||
        tileHeightPx !in 1..MAX_OFFLINE_DOCUMENT_HEIGHT_PX ||
        maxTiles !in 1..4
    ) {
        return emptyList()
    }
    val html =
        withContext(Dispatchers.Default) {
            offlinePreviewHtml(format, code, scripts = false, metricsNonce = null)
        }
    val htmlBytes = html.toByteArray(Charsets.UTF_8)
    return withContext(Dispatchers.Main) {
        var webView: WebView? = null
        var renderCrashed = false
        val tiles = mutableListOf<Bitmap>()
        try {
            val view =
                try {
                    WebView(context.applicationContext)
                } catch (_: UnsatisfiedLinkError) {
                    return@withContext emptyList()
                } catch (_: Exception) {
                    return@withContext emptyList()
                }
            webView = view
            val loaded = CompletableDeferred<Unit>()
            val crashed = CompletableDeferred<Unit>()
            val initialMainDataAllowed = AtomicBoolean(true)
            var mainFrameError = false
            view.setBackgroundColor(Color.WHITE)
            view.settings.apply {
                javaScriptEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                blockNetworkImage = true
                domStorageEnabled = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                useWideViewPort = false
                loadWithOverviewMode = false
                defaultTextEncodingName = "utf-8"
                setSupportZoom(false)
            }
            view.webViewClient =
                object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse {
                        val reqUrl = request?.url
                        if (
                            request != null &&
                            request.isForMainFrame &&
                            reqUrl?.scheme == "data" &&
                            initialMainDataAllowed.compareAndSet(true, false)
                        ) {
                            return WebResourceResponse(
                                "text/html",
                                "utf-8",
                                200,
                                "OK",
                                mapOf("Content-Security-Policy" to OFFLINE_RENDER_CSP),
                                ByteArrayInputStream(htmlBytes),
                            )
                        }
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            403,
                            "Blocked",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                    }

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): Boolean = true

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            mainFrameError = true
                            loaded.complete(Unit)
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            mainFrameError = true
                            loaded.complete(Unit)
                        }
                    }

                    override fun onPageFinished(
                        view: WebView?,
                        url: String?,
                    ) {
                        initialMainDataAllowed.set(false)
                        loaded.complete(Unit)
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        renderCrashed = true
                        crashed.complete(Unit)
                        loaded.complete(Unit)
                        return true
                    }
                }
            val displayDensity = context.resources.displayMetrics.density
            val density = if (displayDensity > 1f) displayDensity else 1f
            val renderWidthPx =
                if (format == WebFormat.SVG) {
                    widthPx
                } else {
                    val minHtmlWidth = (360f * density).roundToInt()
                    maxOf(widthPx, minHtmlWidth)
                        .coerceAtMost(2048)
                }
            val widthSpec = View.MeasureSpec.makeMeasureSpec(renderWidthPx, View.MeasureSpec.EXACTLY)
            val initialHeight =
                if (format == WebFormat.SVG) {
                    estimateSvgFallbackHeight(code, renderWidthPx, tileHeightPx)
                } else {
                    160
                }
            val initialHeightSpec = View.MeasureSpec.makeMeasureSpec(initialHeight, View.MeasureSpec.EXACTLY)
            view.measure(widthSpec, initialHeightSpec)
            view.layout(0, 0, renderWidthPx, initialHeight)
            view.loadDataWithBaseURL("https://offline.hermes.invalid/", html, "text/html", "utf-8", null)
            withTimeoutOrNull(2_500L) { loaded.await() } ?: return@withContext emptyList()
            if (renderCrashed || mainFrameError) return@withContext emptyList()
            awaitVisualCommit(view, requestId = 1L, timeoutMs = 800L, crashed = crashed)
            if (renderCrashed || mainFrameError) return@withContext emptyList()
            val scale = widthPx.toFloat() / renderWidthPx.toFloat()
            val renderHeight =
                if (format == WebFormat.SVG) {
                    initialHeight
                } else {
                    var attempts = 0
                    while (view.contentHeight <= 0 && attempts < 5 && !renderCrashed && !mainFrameError) {
                        withTimeoutOrNull(60L) { crashed.await() }
                        attempts++
                    }
                    if (renderCrashed || mainFrameError) return@withContext emptyList()
                    val measuredPx = (view.contentHeight * density).roundToInt()
                    if (measuredPx <= 0) return@withContext emptyList()
                    val maxTotalScaledHeight = tileHeightPx * maxTiles
                    val maxRenderHeight =
                        (maxTotalScaledHeight / scale)
                            .roundToInt()
                            .coerceIn(1, 24_000)
                    val height = minOf(measuredPx, maxRenderHeight).coerceAtLeast(1)
                    val heightSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                    view.measure(widthSpec, heightSpec)
                    view.layout(0, 0, renderWidthPx, height)
                    awaitVisualCommit(view, requestId = 2L, timeoutMs = 400L, crashed = crashed)
                    if (renderCrashed || mainFrameError) return@withContext emptyList()
                    height
                }
            val totalScaledHeight =
                (renderHeight * scale)
                    .roundToInt()
                    .coerceIn(1, tileHeightPx * maxTiles)
            val tileCountFloat = ceil(totalScaledHeight.toFloat() / tileHeightPx.toFloat())
            val tileCount =
                tileCountFloat
                    .toInt()
                    .coerceIn(1, maxTiles)
            for (tileIndex in 0 until tileCount) {
                val topScaled = tileIndex * tileHeightPx
                val sliceHeight = (totalScaledHeight - topScaled).coerceIn(1, tileHeightPx)
                val bitmap = createBitmap(widthPx, sliceHeight, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    canvas.drawColor(Color.WHITE)
                    canvas.translate(0f, -topScaled.toFloat())
                    canvas.scale(scale, scale)
                    view.draw(canvas)
                    if (renderCrashed || mainFrameError || crashed.isCompleted) {
                        bitmap.recycle()
                        tiles.forEach(Bitmap::recycle)
                        tiles.clear()
                        return@withContext emptyList()
                    }
                    tiles += bitmap
                } catch (cancelled: CancellationException) {
                    bitmap.recycle()
                    tiles.forEach(Bitmap::recycle)
                    tiles.clear()
                    throw cancelled
                } catch (_: OutOfMemoryError) {
                    bitmap.recycle()
                    tiles.forEach(Bitmap::recycle)
                    tiles.clear()
                    return@withContext emptyList()
                } catch (_: Exception) {
                    bitmap.recycle()
                    tiles.forEach(Bitmap::recycle)
                    tiles.clear()
                    return@withContext emptyList()
                }
            }
            tiles
        } catch (cancelled: CancellationException) {
            tiles.forEach(Bitmap::recycle)
            tiles.clear()
            throw cancelled
        } catch (_: OutOfMemoryError) {
            tiles.forEach(Bitmap::recycle)
            tiles.clear()
            emptyList()
        } catch (_: Exception) {
            tiles.forEach(Bitmap::recycle)
            tiles.clear()
            emptyList()
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                webView?.let { view ->
                    try {
                        if (!renderCrashed) {
                            view.stopLoading()
                            view.loadUrl("about:blank")
                        }
                        view.destroy()
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}

private const val SVG_NUMBER_PATTERN = """[+-]?(?:\d+(?:\.\d+)?|\.\d+)(?:[eE][+-]?\d+)?"""
private val SVG_ROOT_TAG_REGEX = Regex("""(?is)<svg\b([^>]*)>""")
private val SVG_VIEWBOX_REGEX =
    Regex(
        """(?i)(?<![\w:-])viewBox\s*=\s*["']\s*$SVG_NUMBER_PATTERN[\s,]+$SVG_NUMBER_PATTERN""" +
            """[\s,]+($SVG_NUMBER_PATTERN)[\s,]+($SVG_NUMBER_PATTERN)\s*["']""",
    )
private val SVG_WIDTH_ATTR_REGEX = Regex("""(?i)(?<![\w:-])width\s*=\s*["']\s*($SVG_NUMBER_PATTERN)(?:px)?\s*["']""")
private val SVG_HEIGHT_ATTR_REGEX = Regex("""(?i)(?<![\w:-])height\s*=\s*["']\s*($SVG_NUMBER_PATTERN)(?:px)?\s*["']""")

private fun MatchResult.floatGroup(index: Int): Float? = groupValues.getOrNull(index)?.toFloatOrNull()

internal fun estimateSvgFallbackHeight(
    svgCode: String,
    widthPx: Int,
    maxHeightPx: Int,
): Int {
    val cap = minOf(1_720, maxHeightPx).coerceAtLeast(1)
    val defaultH = (widthPx * 0.625f).roundToInt().coerceIn(minOf(240, cap), cap)
    val attrs = SVG_ROOT_TAG_REGEX.find(svgCode)?.groupValues?.get(1) ?: return defaultH
    val viewBox = SVG_VIEWBOX_REGEX.find(attrs)
    val w = viewBox?.floatGroup(1) ?: SVG_WIDTH_ATTR_REGEX.find(attrs)?.floatGroup(1)
    val h = viewBox?.floatGroup(2) ?: SVG_HEIGHT_ATTR_REGEX.find(attrs)?.floatGroup(1)
    if (w == null || h == null || !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f) return defaultH
    val ratio = h / w
    val scaled = widthPx * ratio
    if (!ratio.isFinite() || !scaled.isFinite()) return defaultH
    return scaled.roundToInt().coerceIn(minOf(120, cap), cap)
}

private suspend fun awaitVisualCommit(
    view: WebView,
    requestId: Long,
    timeoutMs: Long,
    crashed: CompletableDeferred<Unit>,
) {
    if (crashed.isCompleted) return
    val committed = CompletableDeferred<Unit>()
    val handle = crashed.invokeOnCompletion { committed.complete(Unit) }
    try {
        try {
            view.postVisualStateCallback(
                requestId,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(id: Long) {
                        committed.complete(Unit)
                    }
                },
            )
        } catch (_: Exception) {
            committed.complete(Unit)
        }
        if (crashed.isCompleted) return
        withTimeoutOrNull(timeoutMs) { committed.await() }
    } finally {
        handle.dispose()
    }
}
