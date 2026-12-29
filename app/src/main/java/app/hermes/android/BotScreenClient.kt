package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.roundToInt

internal const val BOT_SCREEN_CLOSE_CONTROL_TAKEN = 4000
internal const val BOT_SCREEN_CLOSE_DESKTOP_GONE = 4001
internal const val BOT_SCREEN_CLOSE_BAD_TICKET = 4401
internal const val BOT_SCREEN_CLOSE_NOT_ALLOWED = 4403
internal const val BOT_SCREEN_CLOSE_PROTOCOL = 1003

internal const val RFB_KEYSYM_BACKSPACE = 0xFF08
internal const val RFB_KEYSYM_TAB = 0xFF09
internal const val RFB_KEYSYM_RETURN = 0xFF0D
internal const val RFB_KEYSYM_ESCAPE = 0xFF1B
internal const val RFB_KEYSYM_LEFT = 0xFF51
internal const val RFB_KEYSYM_UP = 0xFF52
internal const val RFB_KEYSYM_RIGHT = 0xFF53
internal const val RFB_KEYSYM_DOWN = 0xFF54

internal fun interface BotScreenRpcCaller {
    suspend fun call(
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit,
    ): JSONObject

    companion object {
        fun fromConnection(connection: NativeGatewayConnection): BotScreenRpcCaller =
            BotScreenRpcCaller { method, params, beforeSend ->
                connection.call(method, params, beforeSend)
            }
    }
}

internal class BotScreenGatewaySession(
    private val profile: String,
    private val openConnection: suspend () -> NativeGatewayConnection,
) : BotScreenRpcCaller,
    AutoCloseable {
    private val mutex = Mutex()
    private val access = NativeWorkspaceAccess.ParityTools(profile)
    private val closed = AtomicBoolean(false)
    private val held = AtomicReference<NativeGatewayConnection?>(null)

    @Volatile
    var connectionGeneration: Long = 0L
        private set

    override suspend fun call(
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit,
    ): JSONObject {
        val copy = boundRpcInput(method, params, profile)
        if (!access.allows(method, copy)) throw NativeGatewayRpcException(4003, "permission_denied")
        if (closed.get()) throw CancellationException("BotScreen RPC session closed")
        val connection =
            mutex.withLock {
                if (closed.get()) {
                    held.getAndSet(null)?.close()
                    throw CancellationException("BotScreen RPC session closed")
                }
                val existing = held.get()
                val selected =
                    if (existing != null && !existing.ended.isCompleted) {
                        existing
                    } else {
                        val fresh = openConnection()
                        if (closed.get()) {
                            fresh.close()
                            held.getAndSet(null)?.close()
                            throw CancellationException("BotScreen RPC session closed")
                        }
                        held.set(fresh)
                        connectionGeneration++
                        fresh
                    }
                if (closed.get()) {
                    held.compareAndSet(selected, null)
                    selected.close()
                    throw CancellationException("BotScreen RPC session closed")
                }
                selected
            }
        // Close the window where close() observed tryLock() == false just before mutex unlock.
        if (closed.get()) {
            held.compareAndSet(connection, null)
            connection.close()
            throw CancellationException("BotScreen RPC session closed")
        }
        return connection.call(method, copy, beforeSend)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val toClose =
            if (mutex.tryLock()) {
                try {
                    held.getAndSet(null)
                } finally {
                    mutex.unlock()
                }
            } else {
                // An in-flight call holds mutex and will close the held/fresh connection before returning.
                null
            }
        toClose?.close()
    }
}

internal enum class BotScreenLeaseHolder(
    val wireValue: String,
    val label: String,
) {
    AGENT("agent", "Agent 控制中"),
    HUMAN("human", "人工接管中"),
    ;

    companion object {
        fun fromWire(value: String?): BotScreenLeaseHolder = if (value?.trim()?.lowercase() == "human") HUMAN else AGENT
    }
}

internal enum class BotScreenCloseReason(
    val label: String,
    val shouldDropToWatch: Boolean = false,
    val shouldReobserve: Boolean = false,
) {
    VIEWER_CLOSED("已关闭画面并交还控制权"),
    CONTROL_TAKEN("控制权已被其他观察者接管，已切回观看模式", shouldDropToWatch = true),
    DESKTOP_GONE("Bot Desktop 已停止或不可达", shouldDropToWatch = true),
    TICKET_INVALID_OR_SIGNED_OUT("观察票据已失效或登录已退出", shouldReobserve = true),
    ORIGIN_NOT_ALLOWED("当前连接来源不被允许"),
    PROTOCOL_ERROR("画面流协议异常"),
    LINK_DROPPED("连接中断（若你正持有控制权，系统已保留独占防止误操作）", shouldReobserve = true),
    ;

    companion object {
        fun fromCloseCode(code: Int): BotScreenCloseReason =
            when (code) {
                1000, 1001 -> VIEWER_CLOSED
                BOT_SCREEN_CLOSE_CONTROL_TAKEN -> CONTROL_TAKEN
                BOT_SCREEN_CLOSE_DESKTOP_GONE -> DESKTOP_GONE
                BOT_SCREEN_CLOSE_BAD_TICKET -> TICKET_INVALID_OR_SIGNED_OUT
                BOT_SCREEN_CLOSE_NOT_ALLOWED -> ORIGIN_NOT_ALLOWED
                BOT_SCREEN_CLOSE_PROTOCOL -> PROTOCOL_ERROR
                else -> LINK_DROPPED
            }
    }
}

@Immutable
internal data class BotScreenLease(
    val holder: BotScreenLeaseHolder = BotScreenLeaseHolder.AGENT,
    val viewerHash: String? = null,
    val since: Double = 0.0,
    val reason: String = "",
    val epoch: Long = 0L,
) {
    val humanHasControl: Boolean
        get() = holder == BotScreenLeaseHolder.HUMAN

    fun isHeldByViewer(viewerId: String?): Boolean {
        val id = viewerId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return holder == BotScreenLeaseHolder.HUMAN && viewerHash != null && viewerHash == botScreenViewerHash(id)
    }

    fun isHeldByAnotherHuman(viewerId: String?): Boolean = holder == BotScreenLeaseHolder.HUMAN && !isHeldByViewer(viewerId)
}

@Immutable
internal data class BotDesktopSandboxSwitch(
    val currentImage: String,
    val targetImage: String,
    val reason: String = "",
)

@Immutable
internal data class BotDesktopStatus(
    val profile: String = "",
    val profileKey: String = "",
    val supported: Boolean = false,
    val installed: Boolean = false,
    val missing: List<String> = emptyList(),
    val running: Boolean = false,
    val pid: Int? = null,
    val display: String? = null,
    val socket: String? = null,
    val geometry: String = "1280x720",
    val installCommand: String? = null,
    val browser: String? = null,
    val blocker: String? = null,
    val memoryAvailableMb: Int? = null,
    val memoryLimitMb: Int? = null,
    val placement: String = "gateway",
    val imageSwitch: BotDesktopSandboxSwitch? = null,
    val lease: BotScreenLease = BotScreenLease(),
) {
    val dimensions: Pair<Int, Int>
        get() = parseGeometryDimensions(geometry)

    val inSandbox: Boolean
        get() = placement.startsWith("terminal:")
}

@Immutable
internal data class BotScreenObserveGrant(
    val ticket: String,
    val path: String,
    val viewerId: String,
    val status: BotDesktopStatus,
) {
    override fun toString(): String =
        "BotScreenObserveGrant(path=$path, running=${status.running}, viewerHash=${botScreenViewerHash(viewerId)})"
}

@Immutable
internal data class BotScreenThumbnail(
    val dataUrl: String?,
    val suppressed: String? = null,
) {
    val suppressedByHumanControl: Boolean
        get() = suppressed == "human_has_control"

    fun decodeImageBytes(): ByteArray? {
        val raw = dataUrl?.trim() ?: return null
        val marker = ";base64,"
        val idx = raw.indexOf(marker)
        if (idx <= 0 || !raw.startsWith("data:image/")) return null
        val encoded = raw.substring(idx + marker.length)
        if (encoded.isEmpty() || encoded.length > 8 * 1024 * 1024) return null
        return runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
    }
}

@Immutable
internal data class BotDesktopInstallStart(
    val started: Boolean,
    val command: String?,
    val profileKey: String,
)

@Immutable
internal data class BotDesktopStopResult(
    val status: BotDesktopStatus,
    val stopped: Boolean,
)

@Immutable
internal data class BotScreenLeaseEvent(
    val profileKey: String,
    val lease: BotScreenLease,
)

@Immutable
internal data class BotScreenInstallLogEvent(
    val profileKey: String,
    val line: String,
)

@Immutable
internal data class BotScreenInstallDoneEvent(
    val profileKey: String,
    val exitCode: Int,
    val status: BotDesktopStatus?,
)

@Immutable
internal data class BotScreenViewportState(
    val scale: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f,
) {
    fun withTransform(
        zoomDelta: Float,
        panX: Float,
        panY: Float,
        viewWidth: Float,
        viewHeight: Float,
    ): BotScreenViewportState {
        val nextScale = (scale * zoomDelta).coerceIn(1f, 4f)
        val maxOffsetX = ((nextScale - 1f) * viewWidth * 0.5f).coerceAtLeast(0f)
        val maxOffsetY = ((nextScale - 1f) * viewHeight * 0.5f).coerceAtLeast(0f)
        return BotScreenViewportState(
            scale = nextScale,
            offsetX = (offsetX + panX).coerceIn(-maxOffsetX, maxOffsetX),
            offsetY = (offsetY + panY).coerceIn(-maxOffsetY, maxOffsetY),
        )
    }

    fun reset(): BotScreenViewportState = BotScreenViewportState()

    fun mapViewPointToRemote(
        viewX: Float,
        viewY: Float,
        viewWidth: Float,
        viewHeight: Float,
        remoteWidth: Int,
        remoteHeight: Int,
    ): Pair<Int, Int>? {
        if (viewWidth <= 0f || viewHeight <= 0f || remoteWidth <= 0 || remoteHeight <= 0) return null
        val fitScale = min(viewWidth / remoteWidth.toFloat(), viewHeight / remoteHeight.toFloat())
        val contentWidth = remoteWidth * fitScale
        val contentHeight = remoteHeight * fitScale
        val unzoomedX = (viewX - viewWidth * 0.5f - offsetX) / scale + viewWidth * 0.5f
        val unzoomedY = (viewY - viewHeight * 0.5f - offsetY) / scale + viewHeight * 0.5f
        val left = (viewWidth - contentWidth) * 0.5f
        val top = (viewHeight - contentHeight) * 0.5f
        if (unzoomedX < left || unzoomedX > left + contentWidth || unzoomedY < top || unzoomedY > top + contentHeight) {
            return null
        }
        val remoteX = ((unzoomedX - left) / fitScale).roundToInt().coerceIn(0, remoteWidth - 1)
        val remoteY = ((unzoomedY - top) / fitScale).roundToInt().coerceIn(0, remoteHeight - 1)
        return remoteX to remoteY
    }
}

/** Matches `bots/desktop/lease.py::public_view` SHA-256 12-hex-char prefix. */
internal fun botScreenViewerHash(viewerId: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(viewerId.encodeToByteArray())
    return digest.joinToString("") { "%02x".format(it) }.take(12)
}

internal fun parseGeometryDimensions(geometry: String?): Pair<Int, Int> {
    val clean = geometry?.trim()?.lowercase().orEmpty()
    val match = Regex("""^(\d{2,5})x(\d{2,5})""").find(clean) ?: return 1280 to 720
    val w = match.groupValues[1].toIntOrNull()?.coerceIn(320, 7680) ?: 1280
    val h = match.groupValues[2].toIntOrNull()?.coerceIn(240, 4320) ?: 720
    return w to h
}

/** RFB 3.8 PointerEvent (message-type 5): [type:u8, buttonMask:u8, x:u16be, y:u16be]. */
internal fun encodeRfbPointerEvent(
    buttonMask: Int,
    x: Int,
    y: Int,
): ByteString {
    val cx = x.coerceIn(0, 65_535)
    val cy = y.coerceIn(0, 65_535)
    val bytes =
        byteArrayOf(
            5,
            (buttonMask and 0xFF).toByte(),
            ((cx ushr 8) and 0xFF).toByte(),
            (cx and 0xFF).toByte(),
            ((cy ushr 8) and 0xFF).toByte(),
            (cy and 0xFF).toByte(),
        )
    return bytes.toByteString()
}

/** RFB 3.8 KeyEvent (message-type 4): [type:u8, down:u8, pad:u16, keysym:u32be]. */
internal fun encodeRfbKeyEvent(
    down: Boolean,
    keysym: Int,
): ByteString {
    val bytes =
        byteArrayOf(
            4,
            if (down) 1 else 0,
            0,
            0,
            ((keysym ushr 24) and 0xFF).toByte(),
            ((keysym ushr 16) and 0xFF).toByte(),
            ((keysym ushr 8) and 0xFF).toByte(),
            (keysym and 0xFF).toByte(),
        )
    return bytes.toByteString()
}

internal const val RFB_ENCODING_RAW = 0
internal const val RFB_ENCODING_COPY_RECT = 1
internal const val RFB_ENCODING_DESKTOP_SIZE = -223

private const val MAX_RFB_DIMENSION = 4096
private const val MAX_RFB_PIXELS = 8 * 1024 * 1024
internal const val MAX_RFB_BUFFER_BYTES = MAX_RFB_PIXELS * 4 + 64 * 1024
private const val MAX_RFB_SKIP_BYTES = 4 * 1024 * 1024

internal data class RfbFramebufferSnapshot(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray,
)

internal sealed interface RfbProtocolOutput {
    data class HandshakeReady(
        val width: Int,
        val height: Int,
        val desktopName: String,
    ) : RfbProtocolOutput

    data class FrameUpdated(
        val snapshot: RfbFramebufferSnapshot,
    ) : RfbProtocolOutput

    data class ProtocolError(
        val reason: String,
    ) : RfbProtocolOutput
}

internal fun encodeRfbSetPixelFormat32Bgra(): ByteString =
    byteArrayOf(
        0,
        0,
        0,
        0, // type=0 + 3 pad
        32, // bits-per-pixel
        24, // depth
        0, // big-endian = false
        1, // true-colour = true
        0,
        255.toByte(), // red-max = 255
        0,
        255.toByte(), // green-max = 255
        0,
        255.toByte(), // blue-max = 255
        16, // red-shift
        8, // green-shift
        0, // blue-shift
        0,
        0,
        0, // padding
    ).toByteString()

internal fun encodeRfbSetEncodings(
    encodings: IntArray = intArrayOf(RFB_ENCODING_RAW, RFB_ENCODING_COPY_RECT, RFB_ENCODING_DESKTOP_SIZE),
): ByteString {
    val bytes = ByteArray(4 + encodings.size * 4)
    bytes[0] = 2
    bytes[2] = ((encodings.size ushr 8) and 0xFF).toByte()
    bytes[3] = (encodings.size and 0xFF).toByte()
    var offset = 4
    for (enc in encodings) {
        bytes[offset] = ((enc ushr 24) and 0xFF).toByte()
        bytes[offset + 1] = ((enc ushr 16) and 0xFF).toByte()
        bytes[offset + 2] = ((enc ushr 8) and 0xFF).toByte()
        bytes[offset + 3] = (enc and 0xFF).toByte()
        offset += 4
    }
    return bytes.toByteString()
}

internal fun encodeRfbFramebufferUpdateRequest(
    incremental: Boolean,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
): ByteString {
    val cx = x.coerceIn(0, 65_535)
    val cy = y.coerceIn(0, 65_535)
    val cw = width.coerceIn(0, 65_535)
    val ch = height.coerceIn(0, 65_535)
    return byteArrayOf(
        3,
        if (incremental) 1 else 0,
        ((cx ushr 8) and 0xFF).toByte(),
        (cx and 0xFF).toByte(),
        ((cy ushr 8) and 0xFF).toByte(),
        (cy and 0xFF).toByte(),
        ((cw ushr 8) and 0xFF).toByte(),
        (cw and 0xFF).toByte(),
        ((ch ushr 8) and 0xFF).toByte(),
        (ch and 0xFF).toByte(),
    ).toByteString()
}

/**
 * Pure-Kotlin stateful RFB 3.8 client stream parser & framebuffer decoder (`Raw`, `CopyRect`, `DesktopSize`).
 * Handles arbitrary WebSocket chunk boundaries and matches `bots/desktop/rfb_filter.py` (`SecurityTypes None`).
 */
internal class RfbClientProtocol {
    private enum class Stage {
        VERSION,
        SECURITY_TYPES,
        SECURITY_RESULT,
        SERVER_INIT,
        RUNNING,
        FAILED,
    }

    private var stage = Stage.VERSION
    private var buf = ByteArray(0)
    private var readPos = 0
    private var writePos = 0

    @Volatile
    var handshakeComplete: Boolean = false
        private set
    var width: Int = 0
        private set
    var height: Int = 0
        private set
    private var pixels = IntArray(0)
    private var pendingRects = 0
    private var dirtySinceUpdateStart = false
    private var resizedSinceUpdateStart = false

    private val available: Int
        get() = writePos - readPos

    fun feed(
        chunk: ByteArray,
        sendOutbound: (ByteString) -> Unit,
    ): List<RfbProtocolOutput> {
        if (stage == Stage.FAILED || chunk.isEmpty()) return emptyList()
        val events = mutableListOf<RfbProtocolOutput>()
        if (!append(chunk)) {
            fail("RFB 接收缓冲区超出上限", events)
            return events
        }
        while (stage != Stage.FAILED) {
            val progressed =
                when (stage) {
                    Stage.VERSION -> parseVersion(sendOutbound, events)
                    Stage.SECURITY_TYPES -> parseSecurityTypes(sendOutbound, events)
                    Stage.SECURITY_RESULT -> parseSecurityResult(sendOutbound, events)
                    Stage.SERVER_INIT -> parseServerInit(sendOutbound, events)
                    Stage.RUNNING -> parseServerMessage(sendOutbound, events)
                    Stage.FAILED -> false
                }
            if (!progressed) break
        }
        compact()
        return events
    }

    private fun parseVersion(
        sendOutbound: (ByteString) -> Unit,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        if (available < 12) return false
        val banner = String(buf, readPos, 12, Charsets.US_ASCII)
        readPos += 12
        if (!banner.startsWith("RFB ") || !banner.endsWith("\n")) {
            return fail("无效的 RFB 协议版本头", events)
        }
        sendOutbound("RFB 003.008\n".encodeToByteArray().toByteString())
        stage = Stage.SECURITY_TYPES
        return true
    }

    private fun parseSecurityTypes(
        sendOutbound: (ByteString) -> Unit,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        if (available < 1) return false
        val count = u8(readPos)
        if (count == 0) {
            if (available < 5) return false
            val reasonLen = s32(readPos + 1).coerceIn(0, 4096)
            if (available < 5 + reasonLen) return false
            val reason = String(buf, readPos + 5, reasonLen, Charsets.UTF_8)
            readPos += 5 + reasonLen
            return fail("服务端拒绝 RFB 连接：$reason", events)
        }
        if (available < 1 + count) return false
        var supportsNone = false
        for (i in 0 until count) {
            if (u8(readPos + 1 + i) == 1) supportsNone = true
        }
        readPos += 1 + count
        if (!supportsNone) {
            return fail("服务端未启用无密码隧道认证（SecurityType None）", events)
        }
        sendOutbound(byteArrayOf(1).toByteString())
        stage = Stage.SECURITY_RESULT
        return true
    }

    private fun parseSecurityResult(
        sendOutbound: (ByteString) -> Unit,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        if (available < 4) return false
        val status = s32(readPos)
        if (status != 0) {
            if (available < 8) return false
            val reasonLen = s32(readPos + 4).coerceIn(0, 4096)
            if (available < 8 + reasonLen) return false
            val reason = String(buf, readPos + 8, reasonLen, Charsets.UTF_8)
            readPos += 8 + reasonLen
            return fail("RFB 握手认证失败：$reason", events)
        }
        readPos += 4
        // ClientInit: shared-flag = 1 so other watchers / agent never disconnect.
        sendOutbound(byteArrayOf(1).toByteString())
        stage = Stage.SERVER_INIT
        return true
    }

    private fun parseServerInit(
        sendOutbound: (ByteString) -> Unit,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        if (available < 24) return false
        val w = u16(readPos)
        val h = u16(readPos + 2)
        val nameLen = s32(readPos + 20)
        if (nameLen < 0 || nameLen > 65_536) return fail("RFB 桌面名称长度异常", events)
        if (available < 24 + nameLen) return false
        val desktopName = String(buf, readPos + 24, nameLen, Charsets.UTF_8)
        readPos += 24 + nameLen
        if (!allocateFramebuffer(w, h)) return fail("RFB 桌面分辨率超出支持范围（${w}x$h）", events)
        handshakeComplete = true
        stage = Stage.RUNNING
        sendOutbound(encodeRfbSetPixelFormat32Bgra())
        sendOutbound(encodeRfbSetEncodings())
        sendOutbound(encodeRfbFramebufferUpdateRequest(incremental = false, x = 0, y = 0, width = width, height = height))
        events += RfbProtocolOutput.HandshakeReady(width = width, height = height, desktopName = desktopName)
        return true
    }

    private fun parseServerMessage(
        sendOutbound: (ByteString) -> Unit,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        if (pendingRects > 0) return parseNextRectangle(sendOutbound, events)
        if (available < 1) return false
        return when (val type = u8(readPos)) {
            0 -> {
                if (available < 4) return false
                val rects = u16(readPos + 2)
                readPos += 4
                pendingRects = rects
                dirtySinceUpdateStart = false
                resizedSinceUpdateStart = false
                if (pendingRects == 0) {
                    sendOutbound(encodeRfbFramebufferUpdateRequest(incremental = true, x = 0, y = 0, width = width, height = height))
                }
                true
            }
            1 -> {
                if (available < 6) return false
                val numColors = u16(readPos + 4)
                val total = 6 + numColors * 6
                if (available < total) return false
                readPos += total
                true
            }
            2 -> {
                readPos += 1
                true
            }
            3 -> {
                if (available < 8) return false
                val length = s32(readPos + 4)
                if (length < 0 || length > MAX_RFB_SKIP_BYTES) return fail("服务端剪贴板消息过大", events)
                if (available < 8 + length) return false
                readPos += 8 + length
                true
            }
            248 -> {
                if (available < 9) return false
                val flags = s32(readPos + 4)
                val len = u8(readPos + 8)
                if (available < 9 + len) return false
                val payload = buf.copyOfRange(readPos + 9, readPos + 9 + len)
                readPos += 9 + len
                if ((flags and Int.MIN_VALUE) != 0) {
                    val replyFlags = flags and Int.MAX_VALUE
                    val reply = ByteArray(9 + len)
                    reply[0] = 248.toByte()
                    reply[4] = ((replyFlags ushr 24) and 0xFF).toByte()
                    reply[5] = ((replyFlags ushr 16) and 0xFF).toByte()
                    reply[6] = ((replyFlags ushr 8) and 0xFF).toByte()
                    reply[7] = (replyFlags and 0xFF).toByte()
                    reply[8] = len.toByte()
                    System.arraycopy(payload, 0, reply, 9, len)
                    sendOutbound(reply.toByteString())
                }
                true
            }
            else -> fail("不支持的 RFB 服务端消息类型 $type", events)
        }
    }

    private fun parseNextRectangle(
        sendOutbound: (ByteString) -> Unit,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        if (available < 12) return false
        val rx = u16(readPos)
        val ry = u16(readPos + 2)
        val rw = u16(readPos + 4)
        val rh = u16(readPos + 6)
        val encoding = s32(readPos + 8)
        when (encoding) {
            RFB_ENCODING_DESKTOP_SIZE -> {
                readPos += 12
                if (!allocateFramebuffer(rw, rh)) return fail("RFB 桌面尺寸调整异常（${rw}x$rh）", events)
                dirtySinceUpdateStart = true
                resizedSinceUpdateStart = true
            }
            RFB_ENCODING_RAW -> {
                val pixelCount = rw.toLong() * rh.toLong()
                if (pixelCount > MAX_RFB_PIXELS) return fail("RFB Raw 矩形尺寸异常", events)
                val byteCount = (pixelCount * 4L).toInt()
                if (available < 12 + byteCount) return false
                var src = readPos + 12
                for (row in 0 until rh) {
                    val dstY = ry + row
                    if (dstY in 0 until height) {
                        val rowBase = dstY * width
                        for (col in 0 until rw) {
                            val dstX = rx + col
                            if (dstX in 0 until width) {
                                val b = buf[src].toInt() and 0xFF
                                val g = buf[src + 1].toInt() and 0xFF
                                val r = buf[src + 2].toInt() and 0xFF
                                pixels[rowBase + dstX] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                            }
                            src += 4
                        }
                    } else {
                        src += rw * 4
                    }
                }
                readPos += 12 + byteCount
                dirtySinceUpdateStart = true
            }
            RFB_ENCODING_COPY_RECT -> {
                if (available < 16) return false
                val srcX = u16(readPos + 12)
                val srcY = u16(readPos + 14)
                readPos += 16
                if (rw > 0 && rh > 0 && rw.toLong() * rh.toLong() <= MAX_RFB_PIXELS) {
                    val temp = IntArray(rw * rh)
                    for (row in 0 until rh) {
                        val sy = srcY + row
                        if (sy in 0 until height) {
                            val srcBase = sy * width
                            val tmpBase = row * rw
                            for (col in 0 until rw) {
                                val sx = srcX + col
                                if (sx in 0 until width) temp[tmpBase + col] = pixels[srcBase + sx]
                            }
                        }
                    }
                    for (row in 0 until rh) {
                        val dy = ry + row
                        if (dy in 0 until height) {
                            val dstBase = dy * width
                            val tmpBase = row * rw
                            for (col in 0 until rw) {
                                val dx = rx + col
                                if (dx in 0 until width) pixels[dstBase + dx] = temp[tmpBase + col]
                            }
                        }
                    }
                    dirtySinceUpdateStart = true
                }
            }
            else -> return fail("不支持的 RFB 帧编码 $encoding", events)
        }
        pendingRects--
        if (pendingRects == 0) {
            if (dirtySinceUpdateStart && width > 0 && height > 0) {
                events += RfbProtocolOutput.FrameUpdated(RfbFramebufferSnapshot(width, height, pixels.copyOf()))
            }
            sendOutbound(
                encodeRfbFramebufferUpdateRequest(
                    incremental = !resizedSinceUpdateStart,
                    x = 0,
                    y = 0,
                    width = width,
                    height = height,
                ),
            )
            resizedSinceUpdateStart = false
        }
        return true
    }

    private fun allocateFramebuffer(
        w: Int,
        h: Int,
    ): Boolean {
        if (w !in 1..MAX_RFB_DIMENSION || h !in 1..MAX_RFB_DIMENSION) return false
        if (w.toLong() * h.toLong() > MAX_RFB_PIXELS) return false
        width = w
        height = h
        pixels = IntArray(w * h) { 0xFF101318.toInt() }
        return true
    }

    private fun fail(
        reason: String,
        events: MutableList<RfbProtocolOutput>,
    ): Boolean {
        stage = Stage.FAILED
        events += RfbProtocolOutput.ProtocolError(reason)
        return false
    }

    private fun append(chunk: ByteArray): Boolean {
        val needed = writePos.toLong() + chunk.size.toLong()
        if (needed > buf.size.toLong()) {
            compact(force = true)
            val afterCompact = writePos.toLong() + chunk.size.toLong()
            if (afterCompact > MAX_RFB_BUFFER_BYTES.toLong()) return false
            if (afterCompact > buf.size.toLong()) {
                val nextSize = min(MAX_RFB_BUFFER_BYTES.toLong(), maxOf(afterCompact, buf.size.toLong() * 2L, 4096L)).toInt()
                buf = buf.copyOf(nextSize)
            }
        }
        System.arraycopy(chunk, 0, buf, writePos, chunk.size)
        writePos += chunk.size
        return true
    }

    private fun compact(force: Boolean = false) {
        if (readPos == 0) return
        val rem = writePos - readPos
        if (rem == 0) {
            readPos = 0
            writePos = 0
        } else if (force || readPos >= 4096) {
            System.arraycopy(buf, readPos, buf, 0, rem)
            readPos = 0
            writePos = rem
        }
    }

    private fun u8(offset: Int): Int = buf[offset].toInt() and 0xFF

    private fun u16(offset: Int): Int = (u8(offset) shl 8) or u8(offset + 1)

    private fun s32(offset: Int): Int = (u8(offset) shl 24) or (u8(offset + 1) shl 16) or (u8(offset + 2) shl 8) or u8(offset + 3)
}

internal interface BotScreenStreamCallbacks {
    fun onConnected() {}

    fun onHandshakeReady(
        width: Int,
        height: Int,
        desktopName: String,
    ) {}

    fun onFramebuffer(snapshot: RfbFramebufferSnapshot) {}

    fun onRfbFrame(bytes: ByteString) {}

    fun onClosed(
        code: Int,
        reason: BotScreenCloseReason,
        detail: String,
    ) {}

    fun onFailure(message: String) {}
}

/**
 * Live binary RFB WebSocket handle to `/api/display/ws?display_ticket=...`.
 * Runs RFB 3.8 handshake & Raw/CopyRect decoding, and gates client pointer/key writes strictly on
 * `handshakeComplete && canSendInput()` (matching server-side `RfbClientFilter`).
 */
internal class BotScreenStreamSession(
    socket: WebSocket? = null,
    private val canSendInput: () -> Boolean,
    private val protocol: RfbClientProtocol = RfbClientProtocol(),
) : AutoCloseable {
    private val socketRef = AtomicReference<WebSocket?>(socket)
    private val closed = AtomicBoolean(false)

    val isOpen: Boolean
        get() = !closed.get()

    val isHandshakeComplete: Boolean
        get() = protocol.handshakeComplete

    internal fun attachSocket(socket: WebSocket) {
        if (socketRef.compareAndSet(null, socket) && closed.get()) {
            socket.close(1000, "viewer-closed")
        }
    }

    internal fun handleServerBytes(
        bytes: ByteString,
        callbacks: BotScreenStreamCallbacks,
    ) {
        if (closed.get()) return
        val outputs =
            synchronized(protocol) {
                protocol.feed(bytes.toByteArray()) { outbound ->
                    if (!closed.get()) socketRef.get()?.send(outbound)
                }
            }
        for (output in outputs) {
            when (output) {
                is RfbProtocolOutput.HandshakeReady ->
                    callbacks.onHandshakeReady(output.width, output.height, output.desktopName)
                is RfbProtocolOutput.FrameUpdated ->
                    callbacks.onFramebuffer(output.snapshot)
                is RfbProtocolOutput.ProtocolError -> {
                    markClosed()
                    socketRef.get()?.close(BOT_SCREEN_CLOSE_PROTOCOL, output.reason.take(80))
                    callbacks.onFailure(output.reason)
                }
            }
        }
    }

    fun sendPointer(
        buttonMask: Int,
        x: Int,
        y: Int,
    ): Boolean {
        if (closed.get() || !protocol.handshakeComplete || !canSendInput()) return false
        return socketRef.get()?.send(encodeRfbPointerEvent(buttonMask, x, y)) == true
    }

    fun sendKey(
        keysym: Int,
        down: Boolean,
    ): Boolean {
        if (closed.get() || !protocol.handshakeComplete || !canSendInput()) return false
        return socketRef.get()?.send(encodeRfbKeyEvent(down, keysym)) == true
    }

    fun sendKeyTap(keysym: Int): Boolean {
        if (closed.get() || !protocol.handshakeComplete || !canSendInput()) return false
        val ws = socketRef.get() ?: return false
        return ws.send(encodeRfbKeyEvent(down = true, keysym = keysym)) &&
            ws.send(encodeRfbKeyEvent(down = false, keysym = keysym))
    }

    fun sendRawRfb(bytes: ByteString): Boolean {
        if (closed.get()) return false
        return socketRef.get()?.send(bytes) == true
    }

    internal fun markClosed() {
        closed.set(true)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            socketRef.get()?.close(1000, "viewer-closed")
        }
    }
}

/**
 * Full Bot Desktop ("Bot Screen") client implementing upstream `tui_gateway/methods_display.py`
 * and `hermes_cli/web_routers/display.py`:
 * - `display.{status,start,stop,install,observe,thumbnail,lease.acquire,lease.release,switchSandboxImage}`
 * - `WS /api/display/ws?display_ticket=...` binary RFB stream with lease-gated input & exact close codes.
 */
internal class BotScreenClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val rpc: BotScreenRpcCaller,
    private val profile: String? = null,
    private val services: ServiceAvailability? = null,
    wsClient: OkHttpClient? = null,
    private val onCloseRpc: (() -> Unit)? = null,
    private val rpcGenerationProvider: () -> Long = {
        (rpc as? BotScreenGatewaySession)?.connectionGeneration ?: 0L
    },
) : AutoCloseable {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "localhost", "::1", "[::1]")
        require((origin.isHttps || loopback) && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val wsClient: OkHttpClient =
        wsClient ?: authenticatedClient
            .newBuilder()
            .apply {
                interceptors().clear()
                networkInterceptors().clear()
            }.authenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

    val rpcConnectionGeneration: Long
        get() = rpcGenerationProvider()

    fun displayStreamTarget(): ServiceTarget? =
        services?.let {
            ServiceTarget(
                ServiceId.HERMES_WS_DISPLAY,
                ServiceAction.STREAM,
                it.instancePath,
                profile = profile?.let { name -> ServiceScope.of(name) },
            )
        }

    fun requireStreamReady() {
        val target = displayStreamTarget() ?: return
        services?.requireRead(target, manual = true)
    }

    override fun close() {
        if (onCloseRpc != null) {
            onCloseRpc.invoke()
        } else {
            (rpc as? AutoCloseable)?.close()
        }
    }

    private fun profileParams(): JSONObject =
        JSONObject().apply {
            profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
        }

    suspend fun fetchStatus(beforeSend: () -> Unit = {}): BotDesktopStatus =
        parseBotDesktopStatus(rpc.call("display.status", profileParams(), beforeSend))

    suspend fun startDesktop(beforeSend: () -> Unit = {}): BotDesktopStatus =
        parseBotDesktopStatus(rpc.call("display.start", profileParams(), beforeSend))

    suspend fun stopDesktop(
        force: Boolean = false,
        beforeSend: () -> Unit = {},
    ): BotDesktopStopResult {
        val params = profileParams().put("force", force)
        val raw = rpc.call("display.stop", params, beforeSend)
        return BotDesktopStopResult(
            status = parseBotDesktopStatus(raw),
            stopped = raw.optBoolean("stopped", true),
        )
    }

    suspend fun installDesktop(beforeSend: () -> Unit = {}): BotDesktopInstallStart {
        val raw = rpc.call("display.install", profileParams(), beforeSend)
        return BotDesktopInstallStart(
            started = raw.optBoolean("started", false),
            command = raw.optBotStringOrNull("command"),
            profileKey = raw.optString("profile_key"),
        )
    }

    suspend fun observe(
        viewerId: String? = null,
        beforeSend: () -> Unit = {},
    ): BotScreenObserveGrant {
        val params =
            profileParams().apply {
                viewerId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("viewer_id", it) }
            }
        val raw = rpc.call("display.observe", params, beforeSend)
        val ticket = raw.optBotStringOrNull("ticket") ?: throw ApiException("服务端未返回观察票据", 502)
        val mintedViewerId = raw.optBotStringOrNull("viewer_id") ?: throw ApiException("服务端未返回观察者标识", 502)
        val rawPath = raw.optBotStringOrNull("path") ?: "/api/display/ws"
        require(rawPath.startsWith("/") && !rawPath.startsWith("//") && rawPath.none(Char::isISOControl)) {
            "观察通道路径无效"
        }
        return BotScreenObserveGrant(
            ticket = ticket,
            path = rawPath,
            viewerId = mintedViewerId,
            status = parseBotDesktopStatus(raw),
        )
    }

    suspend fun fetchThumbnail(beforeSend: () -> Unit = {}): BotScreenThumbnail {
        val raw = rpc.call("display.thumbnail", profileParams(), beforeSend)
        return BotScreenThumbnail(
            dataUrl = raw.optBotStringOrNull("data_url"),
            suppressed = raw.optBotStringOrNull("suppressed"),
        )
    }

    suspend fun acquireLease(
        viewerId: String,
        reason: String = "mobile-takeover",
        beforeSend: () -> Unit = {},
    ): BotScreenLease {
        val trimmed = viewerId.trim()
        require(trimmed.isNotEmpty() && trimmed.none(Char::isISOControl)) { "缺少有效的观察者标识，请先调用 display.observe" }
        val params =
            profileParams()
                .put("viewer_id", trimmed)
                .put("reason", reason.trim().take(200))
        val raw = rpc.call("display.lease.acquire", params, beforeSend)
        return parseBotScreenLease(raw.optJSONObject("lease"))
    }

    suspend fun releaseLease(
        viewerId: String? = null,
        force: Boolean = false,
        beforeSend: () -> Unit = {},
    ): BotScreenLease {
        val params =
            profileParams().apply {
                viewerId?.trim()?.takeIf { it.isNotEmpty() }?.let { put("viewer_id", it) }
                if (force) put("force", true)
            }
        val raw = rpc.call("display.lease.release", params, beforeSend)
        return parseBotScreenLease(raw.optJSONObject("lease"))
    }

    suspend fun switchSandboxImage(
        approve: Boolean,
        beforeSend: () -> Unit = {},
    ): BotDesktopStatus {
        val params = profileParams().put("approve", approve)
        return parseBotDesktopStatus(rpc.call("display.switchSandboxImage", params, beforeSend))
    }

    internal fun buildDisplayWebSocketUrl(grant: BotScreenObserveGrant): HttpUrl {
        val resolved = requireNotNull(origin.resolve(grant.path))
        require(resolved.host == origin.host && resolved.port == origin.port) { "观察通道不允许跨站跳转" }
        return resolved
            .newBuilder()
            .setQueryParameter("display_ticket", grant.ticket)
            .build()
    }

    fun openStream(
        grant: BotScreenObserveGrant,
        canSendInput: () -> Boolean,
        callbacks: BotScreenStreamCallbacks,
    ): BotScreenStreamSession {
        val target = displayStreamTarget()
        requireStreamReady()
        val wsUrl = buildDisplayWebSocketUrl(grant)
        val request =
            Request
                .Builder()
                .url(wsUrl)
                .header("Origin", origin.toString().removeSuffix("/"))
                .build()
        val session = BotScreenStreamSession(canSendInput = canSendInput)
        val closeNotified = AtomicBoolean(false)
        val socket =
            wsClient.openObservedSocket(
                services,
                target,
                request,
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        session.attachSocket(webSocket)
                        callbacks.onConnected()
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        bytes: ByteString,
                    ) {
                        session.attachSocket(webSocket)
                        callbacks.onRfbFrame(bytes)
                        session.handleServerBytes(bytes, callbacks)
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        // RFB is strictly binary; ignore unexpected text frames.
                    }

                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        session.markClosed()
                        webSocket.close(code, reason)
                        if (closeNotified.compareAndSet(false, true)) {
                            callbacks.onClosed(code, BotScreenCloseReason.fromCloseCode(code), reason)
                        }
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        session.markClosed()
                        if (closeNotified.compareAndSet(false, true)) {
                            callbacks.onClosed(code, BotScreenCloseReason.fromCloseCode(code), reason)
                        }
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        session.markClosed()
                        if (!closeNotified.compareAndSet(false, true)) return
                        val code = response?.code
                        val message =
                            if (code != null) {
                                "画面连接中断（HTTP $code）"
                            } else {
                                "画面连接中断，请重连"
                            }
                        callbacks.onFailure(message)
                    }
                },
            )
        session.attachSocket(socket)
        return session
    }
}

internal fun parseBotScreenLease(json: JSONObject?): BotScreenLease {
    if (json == null) return BotScreenLease()
    return BotScreenLease(
        holder = BotScreenLeaseHolder.fromWire(json.optString("holder")),
        viewerHash = json.optBotStringOrNull("viewer_hash"),
        since = json.optDouble("since", 0.0).takeIf(Double::isFinite) ?: 0.0,
        reason = json.optString("reason"),
        epoch = json.optLong("epoch", 0L),
    )
}

internal fun parseBotDesktopStatus(json: JSONObject): BotDesktopStatus {
    val missingArray = json.optJSONArray("missing")
    val missing =
        buildList {
            if (missingArray != null) {
                for (index in 0 until missingArray.length()) {
                    missingArray
                        .optString(index)
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let(::add)
                }
            }
        }
    val switchObj = json.optJSONObject("image_switch")
    val imageSwitch =
        switchObj?.let {
            BotDesktopSandboxSwitch(
                currentImage = it.optString("current_image").ifBlank { it.optString("current") },
                targetImage = it.optString("target_image").ifBlank { it.optString("target") },
                reason = it.optString("reason"),
            )
        }
    return BotDesktopStatus(
        profile = json.optString("profile"),
        profileKey = json.optString("profile_key"),
        supported = json.optBoolean("supported", false),
        installed = json.optBoolean("installed", false),
        missing = missing,
        running = json.optBoolean("running", false),
        pid = if (json.isNull("pid") || !json.has("pid")) null else (json.opt("pid") as? Number)?.toInt(),
        display = json.optBotStringOrNull("display"),
        socket = json.optBotStringOrNull("socket"),
        geometry = json.optString("geometry").ifBlank { "1280x720" },
        installCommand = json.optBotStringOrNull("install_command"),
        browser = json.optBotStringOrNull("browser"),
        blocker = json.optBotStringOrNull("blocker"),
        memoryAvailableMb =
            if (json.isNull("memory_available_mb") || !json.has("memory_available_mb")) {
                null
            } else {
                (json.opt("memory_available_mb") as? Number)?.toInt()
            },
        memoryLimitMb =
            if (json.isNull("memory_limit_mb") || !json.has("memory_limit_mb")) {
                null
            } else {
                (json.opt("memory_limit_mb") as? Number)?.toInt()
            },
        placement = json.optString("placement").ifBlank { "gateway" },
        imageSwitch = imageSwitch,
        lease = parseBotScreenLease(json.optJSONObject("lease")),
    )
}

internal fun parseBotScreenLeaseEvent(payload: JSONObject): BotScreenLeaseEvent =
    BotScreenLeaseEvent(
        profileKey = payload.optString("profile_key"),
        lease = parseBotScreenLease(payload.optJSONObject("lease")),
    )

internal fun parseBotScreenInstallLogEvent(payload: JSONObject): BotScreenInstallLogEvent =
    BotScreenInstallLogEvent(
        profileKey = payload.optString("profile_key"),
        line = payload.optString("line"),
    )

internal fun parseBotScreenInstallDoneEvent(payload: JSONObject): BotScreenInstallDoneEvent =
    BotScreenInstallDoneEvent(
        profileKey = payload.optString("profile_key"),
        exitCode = payload.optInt("code", -1),
        status = payload.optJSONObject("status")?.let(::parseBotDesktopStatus),
    )

private fun JSONObject.optBotStringOrNull(key: String): String? {
    if (isNull(key)) return null
    return optString(key).trim().takeIf { it.isNotEmpty() }
}
