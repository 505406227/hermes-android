package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

internal const val WEB_COMMENT_EXTENSION_ID = "hermes-web-comment@hermes.android"
internal const val WEB_COMMENT_EXTENSION_URI = "resource://android/assets/web-comment-ext/"
internal const val WEB_COMMENT_NATIVE_APP = "hermesWebComment"

internal sealed interface WebCommentBridgeEvent {
    data class Ready(
        val viewport: WebCommentViewport,
        val pageTitle: String,
        val pageUrl: String,
    ) : WebCommentBridgeEvent

    data class ModeAck(
        val enabled: Boolean,
        val viewport: WebCommentViewport,
    ) : WebCommentBridgeEvent

    data class PickElement(
        val rect: WebCommentRect,
        val pageRect: WebCommentRect,
        val identity: WebElementIdentity,
        val viewport: WebCommentViewport,
        val pageTitle: String,
        val pageUrl: String,
        val fromParent: Boolean = false,
    ) : WebCommentBridgeEvent

    data class PickArea(
        val rect: WebCommentRect,
        val pageRect: WebCommentRect,
        val identity: WebElementIdentity?,
        val viewport: WebCommentViewport,
        val pageTitle: String,
        val pageUrl: String,
    ) : WebCommentBridgeEvent

    data class PickMiss(
        val x: Float,
        val y: Float,
        val viewport: WebCommentViewport,
    ) : WebCommentBridgeEvent

    data class Reposition(
        val viewport: WebCommentViewport,
        val pinPositions: Map<Int, Pair<WebCommentRect, WebCommentRect>>,
    ) : WebCommentBridgeEvent

    data class ScrollChanged(
        val viewport: WebCommentViewport,
        val pageTitle: String,
        val pageUrl: String,
    ) : WebCommentBridgeEvent

    data class CaptureReady(
        val requestId: String,
        val viewport: WebCommentViewport,
    ) : WebCommentBridgeEvent
}

internal data class CropPixelBounds(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val highlightLeft: Float,
    val highlightTop: Float,
    val highlightRight: Float,
    val highlightBottom: Float,
)

/**
 * Pure JVM-testable JSON codec and crop-coordinate math for the GeckoView WebExtension bridge.
 */
internal object WebCommentBridgeProtocol {
    fun encodeSetMode(enabled: Boolean): JSONObject =
        JSONObject()
            .put("type", "set-mode")
            .put("enabled", enabled)

    fun encodeSetTool(tool: WebCommentSelectionTool): JSONObject =
        JSONObject()
            .put("type", "set-tool")
            .put("tool", tool.name)

    fun encodeInspectPoint(
        cssX: Float,
        cssY: Float,
    ): JSONObject =
        JSONObject()
            .put("type", "inspect-point")
            .put("x", cssX.toDouble())
            .put("y", cssY.toDouble())

    fun encodeInspectRect(rect: WebCommentRect): JSONObject =
        JSONObject()
            .put("type", "inspect-rect")
            .put("x", rect.x.toDouble())
            .put("y", rect.y.toDouble())
            .put("width", rect.width.toDouble())
            .put("height", rect.height.toDouble())

    fun encodeSelectParent(): JSONObject = JSONObject().put("type", "select-parent")

    fun encodeSyncPins(pins: List<WebCommentPin>): JSONObject {
        val arr = JSONArray()
        for (pin in pins) {
            arr.put(
                JSONObject()
                    .put("number", pin.number)
                    .put("kind", pin.kind.name.lowercase())
                    .put("selector", pin.identity?.selector.orEmpty())
                    .put("rect", encodeRect(pin.rect))
                    .put("pageRect", encodeRect(pin.pageRect)),
            )
        }
        return JSONObject()
            .put("type", "sync-pins")
            .put("pins", arr)
    }

    fun encodeShowDraft(
        rect: WebCommentRect,
        number: Int,
    ): JSONObject =
        JSONObject()
            .put("type", "show-draft")
            .put("rect", encodeRect(rect))
            .put("number", number)

    fun encodeHideDraft(): JSONObject = JSONObject().put("type", "hide-draft")

    fun encodeBeginCapture(requestId: String): JSONObject =
        JSONObject()
            .put("type", "begin-capture")
            .put("requestId", requestId)

    fun encodeEndCapture(): JSONObject = JSONObject().put("type", "end-capture")

    fun encodeRestoreScroll(
        x: Int,
        y: Int,
    ): JSONObject =
        JSONObject()
            .put("type", "restore-scroll")
            .put("x", x.coerceAtLeast(0))
            .put("y", y.coerceAtLeast(0))

    fun encodeQueryScroll(): JSONObject = JSONObject().put("type", "query-scroll")

    fun decodeEvent(json: JSONObject): WebCommentBridgeEvent? {
        val type = json.optString("type").trim()
        val viewport = decodeViewport(json.optJSONObject("viewport"))
        return when (type) {
            "ready" ->
                WebCommentBridgeEvent.Ready(
                    viewport = viewport,
                    pageTitle = json.optString("pageTitle"),
                    pageUrl = WebCommentRedactor.redactUrl(json.optString("pageUrl")),
                )
            "mode-ack" ->
                WebCommentBridgeEvent.ModeAck(
                    enabled = json.optBoolean("enabled", false),
                    viewport = viewport,
                )
            "pick-element" -> {
                val rect = decodeRect(json.optJSONObject("rect")) ?: return null
                val pageRect = decodeRect(json.optJSONObject("pageRect")) ?: viewport.toPageRect(rect)
                val idObj = json.optJSONObject("identity") ?: return null
                val identity = decodeIdentity(idObj)
                WebCommentBridgeEvent.PickElement(
                    rect = rect,
                    pageRect = pageRect,
                    identity = identity,
                    viewport = viewport,
                    pageTitle = json.optString("pageTitle"),
                    pageUrl = WebCommentRedactor.redactUrl(json.optString("pageUrl")),
                    fromParent = json.optBoolean("fromParent", false),
                )
            }
            "pick-area" -> {
                val rect = decodeRect(json.optJSONObject("rect")) ?: return null
                val pageRect = decodeRect(json.optJSONObject("pageRect")) ?: viewport.toPageRect(rect)
                val idObj = json.optJSONObject("identity")
                WebCommentBridgeEvent.PickArea(
                    rect = rect,
                    pageRect = pageRect,
                    identity = idObj?.let(::decodeIdentity),
                    viewport = viewport,
                    pageTitle = json.optString("pageTitle"),
                    pageUrl = WebCommentRedactor.redactUrl(json.optString("pageUrl")),
                )
            }
            "pick-miss" ->
                WebCommentBridgeEvent.PickMiss(
                    x = json.optDouble("x", 0.0).toFloat(),
                    y = json.optDouble("y", 0.0).toFloat(),
                    viewport = viewport,
                )
            "reposition" -> {
                val arr = json.optJSONArray("pins")
                val positions = LinkedHashMap<Int, Pair<WebCommentRect, WebCommentRect>>()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONObject(i) ?: continue
                        val num = row.optInt("number", 0)
                        val r = decodeRect(row.optJSONObject("rect")) ?: continue
                        val pr = decodeRect(row.optJSONObject("pageRect")) ?: viewport.toPageRect(r)
                        if (num > 0) positions[num] = r to pr
                    }
                }
                WebCommentBridgeEvent.Reposition(viewport = viewport, pinPositions = positions)
            }
            "scroll-changed" ->
                WebCommentBridgeEvent.ScrollChanged(
                    viewport = viewport,
                    pageTitle = json.optString("pageTitle"),
                    pageUrl = WebCommentRedactor.redactUrl(json.optString("pageUrl")),
                )
            "capture-ready" ->
                WebCommentBridgeEvent.CaptureReady(
                    requestId = json.optString("requestId"),
                    viewport = viewport,
                )
            else -> null
        }
    }

    /**
     * Converts CSS viewport coordinates into clamped bitmap pixel crop coordinates with padding,
     * plus relative highlight rectangle inside the cropped image.
     */
    fun computeCropBoundsPx(
        rect: WebCommentRect,
        viewport: WebCommentViewport,
        bitmapWidth: Int,
        bitmapHeight: Int,
        padCssPx: Float = WebCommentTokens.CROP_PAD_CSS_PX,
    ): CropPixelBounds? {
        if (bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val scaleX = if (viewport.width > 1f) bitmapWidth / viewport.width else viewport.devicePixelRatio.coerceAtLeast(1f)
        val scaleY = if (viewport.height > 1f) bitmapHeight / viewport.height else scaleX
        val padded =
            rect.padded(
                pad = padCssPx,
                viewportWidth = viewport.width.takeIf { it > 1f } ?: Float.MAX_VALUE,
                viewportHeight = viewport.height.takeIf { it > 1f } ?: Float.MAX_VALUE,
            )
        val left = (padded.x * scaleX).roundToInt().coerceIn(0, (bitmapWidth - 1).coerceAtLeast(0))
        val top = (padded.y * scaleY).roundToInt().coerceIn(0, (bitmapHeight - 1).coerceAtLeast(0))
        val right = (padded.right * scaleX).roundToInt().coerceIn(left + 1, bitmapWidth)
        val bottom = (padded.bottom * scaleY).roundToInt().coerceIn(top + 1, bitmapHeight)
        val cropW = (right - left).coerceAtLeast(1)
        val cropH = (bottom - top).coerceAtLeast(1)
        val hlLeft = ((rect.x * scaleX) - left).coerceIn(0f, cropW.toFloat())
        val hlTop = ((rect.y * scaleY) - top).coerceIn(0f, cropH.toFloat())
        val hlRight = ((rect.right * scaleX) - left).coerceIn(hlLeft, cropW.toFloat())
        val hlBottom = ((rect.bottom * scaleY) - top).coerceIn(hlTop, cropH.toFloat())
        return CropPixelBounds(
            left = left,
            top = top,
            width = cropW,
            height = cropH,
            highlightLeft = hlLeft,
            highlightTop = hlTop,
            highlightRight = hlRight,
            highlightBottom = hlBottom,
        )
    }

    private fun encodeRect(rect: WebCommentRect): JSONObject =
        JSONObject()
            .put("x", rect.x.toDouble())
            .put("y", rect.y.toDouble())
            .put("width", rect.width.toDouble())
            .put("height", rect.height.toDouble())

    private fun decodeRect(obj: JSONObject?): WebCommentRect? {
        if (obj == null) return null
        val x = obj.optDouble("x", Double.NaN)
        val y = obj.optDouble("y", Double.NaN)
        val w = obj.optDouble("width", Double.NaN)
        val h = obj.optDouble("height", Double.NaN)
        if (!x.isFinite() || !y.isFinite() || !w.isFinite() || !h.isFinite()) return null
        return WebCommentRect(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat()).normalized(1f)
    }

    private fun decodeViewport(obj: JSONObject?): WebCommentViewport {
        if (obj == null) return WebCommentViewport(width = 0f, height = 0f)
        return WebCommentViewport(
            width = obj.optDouble("width", 0.0).toFloat().coerceAtLeast(0f),
            height = obj.optDouble("height", 0.0).toFloat().coerceAtLeast(0f),
            scrollX = obj.optDouble("scrollX", 0.0).toFloat().coerceAtLeast(0f),
            scrollY = obj.optDouble("scrollY", 0.0).toFloat().coerceAtLeast(0f),
            devicePixelRatio = obj.optDouble("devicePixelRatio", 1.0).toFloat().coerceAtLeast(0.5f),
        )
    }

    private fun decodeIdentity(obj: JSONObject): WebElementIdentity {
        val cssMap = LinkedHashMap<String, String>()
        val cssObj = obj.optJSONObject("css")
        if (cssObj != null) {
            val keys = cssObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = cssObj.optString(key)
                if (value.isNotBlank()) cssMap[key] = value
            }
        }
        val snapshot =
            WebElementSnapshot(
                tag = obj.optString("tag", "div"),
                selector = obj.optString("selector"),
                domPath = obj.optString("domPath"),
                html = obj.optString("html"),
                text = obj.optString("text"),
                css = cssMap,
                id = obj.optString("id").takeIf { it.isNotBlank() },
                role = obj.optString("role").takeIf { it.isNotBlank() },
                wasPassword = obj.optBoolean("wasPassword", false),
            )
        // Always pass through host-side redactor as defense-in-depth!
        return WebCommentRedactor.compactIdentity(snapshot)
    }
}

/**
 * Installs and caches the process-wide built-in GeckoView WebExtension for Comment Mode,
 * enabling private-browsing access so both private web tabs and local preview tabs connect.
 */
internal object WebCommentExtensionManager {
    @Volatile
    private var extension: WebExtension? = null

    @Volatile
    private var installing = false

    private val waiters = CopyOnWriteArrayList<(WebExtension?) -> Unit>()

    fun ensureInstalled(
        runtime: GeckoRuntime,
        onReady: (WebExtension?) -> Unit,
    ) {
        extension?.let {
            onReady(it)
            return
        }
        waiters.add(onReady)
        synchronized(this) {
            extension?.let { ready ->
                flushWaiters(ready)
                return
            }
            if (installing) return
            installing = true
        }
        runtime.webExtensionController
            .ensureBuiltIn(WEB_COMMENT_EXTENSION_URI, WEB_COMMENT_EXTENSION_ID)
            .accept(
                { ext ->
                    if (ext == null) {
                        synchronized(this) { installing = false }
                        flushWaiters(null)
                        return@accept
                    }
                    runtime.webExtensionController
                        .setAllowedInPrivateBrowsing(ext, true)
                        .accept(
                            { allowed ->
                                val resolved = allowed ?: ext
                                extension = resolved
                                synchronized(this) { installing = false }
                                flushWaiters(resolved)
                            },
                            {
                                extension = ext
                                synchronized(this) { installing = false }
                                flushWaiters(ext)
                            },
                        )
                },
                {
                    synchronized(this) { installing = false }
                    flushWaiters(null)
                },
            )
    }

    private fun flushWaiters(ext: WebExtension?) {
        val pending = ArrayList(waiters)
        waiters.clear()
        for (cb in pending) {
            cb(ext)
        }
    }
}

/**
 * Per-GeckoSession bidirectional bridge to `assets/web-comment-ext/content.js`.
 * Strictly bound to a single [GeckoSession]; never leaks events across tabs or sessions.
 */
internal class WebCommentSessionBridge(
    private val onEvent: (WebCommentBridgeEvent) -> Unit,
) : WebExtension.MessageDelegate,
    WebExtension.PortDelegate {
    private var boundSession: GeckoSession? = null
    private var boundExtension: WebExtension? = null
    private var port: WebExtension.Port? = null
    private val pendingCommands = CopyOnWriteArrayList<JSONObject>()
    private val captureWaiters = ConcurrentHashMap<String, CompletableDeferred<WebCommentViewport>>()
    private var disposed = false

    var lastViewport: WebCommentViewport = WebCommentViewport(0f, 0f)
        private set

    fun attachToSession(
        runtime: GeckoRuntime,
        session: GeckoSession,
    ) {
        if (disposed) return
        if (boundSession === session && boundExtension != null) return
        boundSession = session
        WebCommentExtensionManager.ensureInstalled(runtime) { ext ->
            if (disposed || ext == null || boundSession !== session) return@ensureInstalled
            boundExtension = ext
            session.webExtensionController.setMessageDelegate(ext, this, WEB_COMMENT_NATIVE_APP)
        }
    }

    fun detach() {
        disposed = true
        port?.disconnect()
        port = null
        boundExtension?.let { ext ->
            boundSession?.webExtensionController?.setMessageDelegate(ext, null, WEB_COMMENT_NATIVE_APP)
        }
        boundSession = null
        boundExtension = null
        pendingCommands.clear()
        for (waiter in captureWaiters.values) {
            waiter.cancel()
        }
        captureWaiters.clear()
    }

    fun setCommentMode(enabled: Boolean) {
        sendCommand(WebCommentBridgeProtocol.encodeSetMode(enabled))
    }

    fun setTool(tool: WebCommentSelectionTool) {
        sendCommand(WebCommentBridgeProtocol.encodeSetTool(tool))
    }

    fun inspectPoint(
        cssX: Float,
        cssY: Float,
    ) {
        sendCommand(WebCommentBridgeProtocol.encodeInspectPoint(cssX, cssY))
    }

    fun inspectRect(rect: WebCommentRect) {
        sendCommand(WebCommentBridgeProtocol.encodeInspectRect(rect))
    }

    fun selectParent() {
        sendCommand(WebCommentBridgeProtocol.encodeSelectParent())
    }

    fun syncPins(pins: List<WebCommentPin>) {
        sendCommand(WebCommentBridgeProtocol.encodeSyncPins(pins))
    }

    fun showDraft(
        rect: WebCommentRect,
        number: Int,
    ) {
        sendCommand(WebCommentBridgeProtocol.encodeShowDraft(rect, number))
    }

    fun hideDraft() {
        sendCommand(WebCommentBridgeProtocol.encodeHideDraft())
    }

    fun restoreScroll(
        x: Int,
        y: Int,
    ) {
        sendCommand(WebCommentBridgeProtocol.encodeRestoreScroll(x, y))
    }

    fun queryScroll() {
        sendCommand(WebCommentBridgeProtocol.encodeQueryScroll())
    }

    /**
     * Captures a cropped PNG screenshot of [rect] from [geckoView], dressing the in-page
     * overlay cleanly (hiding neighboring markers for 2 paint frames) and drawing a fallback
     * blue outline + marker badge if the guest overlay isn't connected.
     */
    suspend fun captureElementCrop(
        geckoView: GeckoView?,
        rect: WebCommentRect,
        pinNumber: Int,
        fallbackViewport: WebCommentViewport = lastViewport,
    ): WebCommentCropMetadata {
        val vp = if (fallbackViewport.width > 1f) fallbackViewport else lastViewport
        val padded =
            rect.padded(
                pad = WebCommentTokens.CROP_PAD_CSS_PX,
                viewportWidth = vp.width.takeIf { it > 1f } ?: Float.MAX_VALUE,
                viewportHeight = vp.height.takeIf { it > 1f } ?: Float.MAX_VALUE,
            )
        if (geckoView == null || disposed || !geckoView.isAttachedToWindow) {
            return WebCommentCropMetadata(
                rect = rect,
                paddedRect = padded,
                viewport = vp,
                imageFileName = "Comment_$pinNumber.png",
            )
        }
        val requestId = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<WebCommentViewport>()
        var dressedInPage = false
        if (port != null) {
            captureWaiters[requestId] = waiter
            sendCommand(WebCommentBridgeProtocol.encodeShowDraft(rect, pinNumber))
            sendCommand(WebCommentBridgeProtocol.encodeBeginCapture(requestId))
            val readyVp = withTimeoutOrNull(450L) { waiter.await() }
            captureWaiters.remove(requestId)
            dressedInPage = readyVp != null
        }
        val capturedBitmap =
            try {
                val frame = CompletableDeferred<Bitmap?>()
                geckoView.capturePixels().accept({ frame.complete(it) }, { frame.complete(null) })
                withTimeoutOrNull(1200L) { frame.await() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } finally {
                if (port != null) {
                    sendCommand(WebCommentBridgeProtocol.encodeEndCapture())
                }
            }
        if (capturedBitmap == null) {
            return WebCommentCropMetadata(
                rect = rect,
                paddedRect = padded,
                viewport = vp,
                imageFileName = "Comment_$pinNumber.png",
            )
        }
        val effectiveVp =
            if (vp.width > 1f && vp.height > 1f) {
                vp
            } else {
                WebCommentViewport(
                    width = geckoView.width.toFloat().coerceAtLeast(1f),
                    height = geckoView.height.toFloat().coerceAtLeast(1f),
                )
            }
        return withContext(Dispatchers.Default) {
            try {
                cropBitmapForComment(
                    fullBitmap = capturedBitmap,
                    rect = rect,
                    viewport = effectiveVp,
                    pinNumber = pinNumber,
                    drawBlueOverlay = !dressedInPage,
                )
            } finally {
                if (!capturedBitmap.isRecycled) capturedBitmap.recycle()
            }
        }
    }

    override fun onConnect(port: WebExtension.Port) {
        if (disposed) {
            port.disconnect()
            return
        }
        this.port = port
        port.setDelegate(this)
        val queued = ArrayList(pendingCommands)
        pendingCommands.clear()
        for (cmd in queued) {
            try {
                port.postMessage(cmd)
            } catch (_: Exception) {
            }
        }
    }

    override fun onPortMessage(
        message: Any,
        port: WebExtension.Port,
    ) {
        if (disposed) return
        val json = message as? JSONObject ?: return
        handleIncomingJson(json)
    }

    override fun onDisconnect(port: WebExtension.Port) {
        if (this.port === port) {
            this.port = null
        }
    }

    override fun onMessage(
        nativeApp: String,
        message: Any,
        sender: WebExtension.MessageSender,
    ): GeckoResult<Any>? {
        if (disposed || nativeApp != WEB_COMMENT_NATIVE_APP) return null
        val json = message as? JSONObject ?: return null
        handleIncomingJson(json)
        return GeckoResult.fromValue(JSONObject().put("ok", true))
    }

    private fun handleIncomingJson(json: JSONObject) {
        val event = WebCommentBridgeProtocol.decodeEvent(json) ?: return
        when (event) {
            is WebCommentBridgeEvent.Ready -> lastViewport = event.viewport
            is WebCommentBridgeEvent.ModeAck -> lastViewport = event.viewport
            is WebCommentBridgeEvent.PickElement -> lastViewport = event.viewport
            is WebCommentBridgeEvent.PickArea -> lastViewport = event.viewport
            is WebCommentBridgeEvent.PickMiss -> lastViewport = event.viewport
            is WebCommentBridgeEvent.Reposition -> lastViewport = event.viewport
            is WebCommentBridgeEvent.ScrollChanged -> lastViewport = event.viewport
            is WebCommentBridgeEvent.CaptureReady -> {
                lastViewport = event.viewport
                captureWaiters.remove(event.requestId)?.complete(event.viewport)
            }
        }
        onEvent(event)
    }

    private fun sendCommand(command: JSONObject) {
        if (disposed) return
        val activePort = port
        if (activePort != null) {
            try {
                activePort.postMessage(command)
                return
            } catch (_: Exception) {
                this.port = null
            }
        }
        if (pendingCommands.size > 32) {
            pendingCommands.removeAt(0)
        }
        pendingCommands.add(command)
    }
}

internal fun cropBitmapForComment(
    fullBitmap: Bitmap,
    rect: WebCommentRect,
    viewport: WebCommentViewport,
    pinNumber: Int,
    drawBlueOverlay: Boolean,
): WebCommentCropMetadata {
    val padded =
        rect.padded(
            pad = WebCommentTokens.CROP_PAD_CSS_PX,
            viewportWidth = viewport.width.takeIf { it > 1f } ?: Float.MAX_VALUE,
            viewportHeight = viewport.height.takeIf { it > 1f } ?: Float.MAX_VALUE,
        )
    val bounds =
        WebCommentBridgeProtocol.computeCropBoundsPx(
            rect = rect,
            viewport = viewport,
            bitmapWidth = fullBitmap.width,
            bitmapHeight = fullBitmap.height,
        ) ?: return WebCommentCropMetadata(
            rect = rect,
            paddedRect = padded,
            viewport = viewport,
            imageFileName = "Comment_$pinNumber.png",
        )
    val rawCrop = Bitmap.createBitmap(fullBitmap, bounds.left, bounds.top, bounds.width, bounds.height)
    val mutable = rawCrop.copy(Bitmap.Config.ARGB_8888, true)
    if (mutable !== rawCrop) rawCrop.recycle()
    try {
        if (drawBlueOverlay) {
            val canvas = Canvas(mutable)
            val strokePx = (2f * viewport.devicePixelRatio).coerceIn(2f, 8f)
            val fillPaint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = WebCommentTokens.ACCENT_FILL_ARGB.toInt()
                }
            val borderPaint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = strokePx
                    color = WebCommentTokens.ACCENT_BLUE_ARGB.toInt()
                }
            val box = RectF(bounds.highlightLeft, bounds.highlightTop, bounds.highlightRight, bounds.highlightBottom)
            canvas.drawRoundRect(box, 6f, 6f, fillPaint)
            canvas.drawRoundRect(box, 6f, 6f, borderPaint)

            val radius = (11f * viewport.devicePixelRatio).coerceIn(12f, 28f)
            val cx = bounds.highlightLeft.coerceIn(radius, (mutable.width - radius).coerceAtLeast(radius))
            val cy = bounds.highlightTop.coerceIn(radius, (mutable.height - radius).coerceAtLeast(radius))
            val badgeFill =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = WebCommentTokens.ACCENT_BLUE_ARGB.toInt()
                }
            val badgeBorder =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = (2f * viewport.devicePixelRatio).coerceIn(2f, 5f)
                    color = Color.WHITE
                }
            val textPaint =
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textAlign = Paint.Align.CENTER
                    textSize = radius * 1.05f
                    isFakeBoldText = true
                }
            canvas.drawCircle(cx, cy, radius, badgeFill)
            canvas.drawCircle(cx, cy, radius, badgeBorder)
            val textY = cy - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(pinNumber.toString(), cx, textY, textPaint)
        }
        val out = ByteArrayOutputStream()
        mutable.compress(Bitmap.CompressFormat.PNG, 92, out)
        val bytes = out.toByteArray()
        return WebCommentCropMetadata(
            rect = rect,
            paddedRect = padded,
            viewport = viewport,
            cropWidthPx = mutable.width,
            cropHeightPx = mutable.height,
            imageMime = "image/png",
            imageBytes = bytes,
            imageFileName = "Comment_$pinNumber.png",
        )
    } finally {
        if (!mutable.isRecycled) mutable.recycle()
    }
}
