package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val HOST_TERMINAL_META_PREFIX = "\u0000HERMES_TERMINAL_META:"
private const val TERMINAL_TICKET_PREFIX = "hermes-gateway-ticket."
private const val TERMINAL_MAX_TICKET_BYTES: Long = 64L * 1024L
private const val TERMINAL_MAX_SCROLLBACK_LINES = 2000
private const val TERMINAL_MAX_HISTORY = 100
private const val TERMINAL_PERSIST_KEY = "hermes.terminal.sessions.v1"

internal enum class TerminalChannelMode(
    val wsPath: String,
    val label: String,
) {
    HOST_TERMINAL("/api/host-terminal", "宿主机终端"),
    PROFILE_PTY("/api/pty", "Profile PTY"),
    CONSOLE_EXEC("/api/console", "结构化控制台"),
}

internal enum class TerminalConnectionState(
    val label: String,
) {
    IDLE("未连接"),
    CONNECTING("连接中"),
    CONNECTED("已连接"),
    RECONNECTING("断线重连中"),
    DISCONNECTED("已断开"),
    EXITED("进程已退出"),
    EXPIRED("会话已过期"),
    DENIED("权限被拒绝"),
}

internal enum class TerminalThemePreset(
    val label: String,
) {
    DARK("深色经典"),
    LIGHT("浅色纸面"),
    HIGH_CONTRAST("高对比度"),
    FOLLOW_APP("跟随应用主题"),
}

internal enum class TerminalSpecialKey(
    val label: String,
    val wireSequence: String,
) {
    ESC("Esc", "\u001b"),
    TAB("Tab", "\t"),
    UP("↑", "\u001b[A"),
    DOWN("↓", "\u001b[B"),
    LEFT("←", "\u001b[D"),
    RIGHT("→", "\u001b[C"),
    PIPE("|", "|"),
    SLASH("/", "/"),
    BACKSLASH("\\", "\\"),
    TILDE("~", "~"),
    DASH("-", "-"),
    HOME("Home", "\u001b[H"),
    END("End", "\u001b[F"),
    CTRL_C("Ctrl+C", "\u0003"),
    CTRL_D("Ctrl+D", "\u0004"),
    CTRL_L("Ctrl+L", "\u000c"),
    CTRL_Z("Ctrl+Z", "\u001a"),
    ENTER("↵", "\r"),
}

@Immutable
internal data class TerminalTextStyle(
    val fgArgb: Long? = null,
    val bgArgb: Long? = null,
    val bold: Boolean = false,
    val dim: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val inverse: Boolean = false,
    val strikethrough: Boolean = false,
)

@Immutable
internal data class TerminalStyledSpan(
    val text: String,
    val style: TerminalTextStyle,
)

@Immutable
internal data class TerminalStyledLine(
    val lineIndex: Int,
    val spans: List<TerminalStyledSpan>,
) {
    val plainText: String
        get() = spans.joinToString(separator = "") { it.text }
}

@Immutable
internal data class HostTerminalMetadata(
    val terminalId: String,
    val shell: String,
    val cwd: String,
    val reconnected: Boolean,
    val retentionSeconds: Int,
    val truncated: Boolean,
    val closed: Boolean,
)

@Immutable
internal data class ConsoleServerEvent(
    val type: String,
    val status: String? = null,
    val command: String? = null,
    val output: String = "",
    val message: String? = null,
    val profile: String? = null,
)

@Immutable
internal data class ShellExecOutput(
    val stdout: String,
    val stderr: String,
    val code: Int,
)

@Immutable
internal data class TerminalPersistedSession(
    val tabId: String,
    val title: String,
    val mode: TerminalChannelMode,
    val profile: String?,
    val cwd: String,
    val terminalId: String?,
    val commandHistory: List<String>,
)

@Immutable
internal data class TerminalTabSnapshot(
    val tabId: String,
    val title: String,
    val mode: TerminalChannelMode,
    val serverLabel: String,
    val profile: String?,
    val shell: String,
    val cwd: String,
    val terminalId: String?,
    val connectionState: TerminalConnectionState,
    val cols: Int,
    val rows: Int,
    val lines: List<TerminalStyledLine>,
    val commandHistory: List<String>,
    val pendingConfirmCommand: String?,
    val retentionSeconds: Int,
    val lastError: String?,
    val lastCommand: String?,
)

internal fun encodeTerminalResizeEscape(
    cols: Int,
    rows: Int,
): String = "\u001b[RESIZE:${cols.coerceIn(20, 500)};${rows.coerceIn(5, 200)}]"

internal fun encodeTerminalKey(
    input: String,
    ctrlActive: Boolean = false,
    altActive: Boolean = false,
): String {
    if (input.isEmpty()) return ""
    var out = input
    if (ctrlActive && input.length == 1) {
        val ch = input[0].uppercaseChar()
        out =
            when (ch) {
                in 'A'..'Z' -> (ch.code - 'A'.code + 1).toChar().toString()
                '[' -> "\u001b"
                '\\' -> "\u001c"
                ']' -> "\u001d"
                '^' -> "\u001e"
                '_' -> "\u001f"
                else -> input
            }
    }
    return if (altActive && !out.startsWith("\u001b")) "\u001b$out" else out
}

internal fun buildTerminalResizeRpc(
    sessionId: String,
    cols: Int,
): JSONObject =
    JSONObject()
        .put("method", "terminal.resize")
        .put(
            "params",
            JSONObject()
                .put("session_id", sessionId)
                .put("cols", cols.coerceIn(20, 500)),
        )

internal fun buildShellExecRpc(
    command: String,
    profile: String? = null,
    sessionId: String? = null,
): JSONObject {
    val params = JSONObject().put("command", command)
    if (!profile.isNullOrBlank()) params.put("profile", profile.trim())
    if (!sessionId.isNullOrBlank()) params.put("session_id", sessionId.trim())
    return JSONObject()
        .put("method", "shell.exec")
        .put("params", params)
}

internal fun parseShellExecResult(json: JSONObject): ShellExecOutput =
    ShellExecOutput(
        stdout = (json.opt("stdout") as? String).orEmpty(),
        stderr = (json.opt("stderr") as? String).orEmpty(),
        code = json.nativeInteger("code")?.toInt() ?: 0,
    )

internal fun parseHostTerminalMetadata(frame: String): HostTerminalMetadata? {
    if (!frame.startsWith(HOST_TERMINAL_META_PREFIX)) return null
    val rawJson = frame.removePrefix(HOST_TERMINAL_META_PREFIX)
    return runCatching {
        val obj = StrictJsonReader(rawJson).read() as? JSONObject ?: return null
        HostTerminalMetadata(
            terminalId = (obj.opt("terminalId") as? String).orEmpty(),
            shell = (obj.opt("shell") as? String).orEmpty(),
            cwd = (obj.opt("cwd") as? String).orEmpty(),
            reconnected = obj.optBoolean("reconnected", false),
            retentionSeconds = obj.nativeInteger("retentionSeconds")?.toInt() ?: 900,
            truncated = obj.optBoolean("truncated", false),
            closed = obj.optBoolean("closed", false),
        )
    }.getOrNull()
}

internal fun parseConsoleServerEvent(rawJson: String): ConsoleServerEvent? =
    runCatching {
        val obj = StrictJsonReader(rawJson).read() as? JSONObject ?: return null
        val type = (obj.opt("type") as? String)?.trim()?.lowercase().orEmpty()
        if (type.isEmpty()) return null
        val output =
            (obj.opt("output") as? String)
                ?: (obj.opt("stdout") as? String)
                ?: (obj.opt("text") as? String)
                ?: ""
        ConsoleServerEvent(
            type = type,
            status = (obj.opt("status") as? String)?.trim()?.lowercase(),
            command = (obj.opt("command") as? String)?.trim(),
            output = output,
            message = (obj.opt("message") as? String)?.trim(),
            profile = (obj.opt("profile") as? String)?.trim(),
        )
    }.getOrNull()

internal fun formatTerminalSelectionForAgent(
    selectedText: String,
    cwd: String,
    serverLabel: String,
    mode: TerminalChannelMode,
    lastCommand: String? = null,
): String {
    val cleanSelection = selectedText.trimEnd()
    return buildString {
        appendLine("以下是来自内置终端（$serverLabel · ${mode.label}）的输出片段，请帮我分析或定位问题：")
        if (cwd.isNotBlank()) appendLine("- 工作目录: `$cwd`")
        if (!lastCommand.isNullOrBlank()) appendLine("- 最近命令: `$lastCommand`")
        appendLine()
        appendLine("```text")
        appendLine(cleanSelection)
        appendLine("```")
    }.trim()
}

/**
 * Stateful ANSI/VT100/256-color/24-bit truecolor & OSC 7 CWD terminal scrollback buffer.
 * Preserves partial escape sequences across arbitrarily split WebSocket frames.
 */
internal class AnsiTerminalBuffer(
    private val maxScrollbackLines: Int = TERMINAL_MAX_SCROLLBACK_LINES,
) {
    private data class StyledChar(
        val ch: Char,
        val style: TerminalTextStyle,
    )

    private val lock = Any()
    private val lines = ArrayDeque<MutableList<StyledChar>>()
    private var cursorRow = 0
    private var cursorCol = 0
    private var currentStyle = TerminalTextStyle()
    private val pendingEscape = StringBuilder()

    @Volatile
    var latestCwd: String? = null
        private set

    @Volatile
    var latestTitle: String? = null
        private set

    init {
        lines.addLast(mutableListOf())
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            lines.addLast(mutableListOf())
            cursorRow = 0
            cursorCol = 0
            pendingEscape.setLength(0)
        }
    }

    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(lock) {
            val input =
                if (pendingEscape.isNotEmpty()) {
                    val combined = pendingEscape.toString() + chunk
                    pendingEscape.setLength(0)
                    combined
                } else {
                    chunk
                }
            var i = 0
            while (i < input.length) {
                val ch = input[i]
                if (ch == '\u001b') {
                    val consumed = consumeEscape(input, i)
                    if (consumed == -1) {
                        // Incomplete sequence at chunk end: save for next chunk.
                        pendingEscape.append(input.substring(i))
                        break
                    }
                    i += consumed
                    continue
                }
                when (ch) {
                    '\r' -> cursorCol = 0
                    '\n' -> newLine()
                    '\b' -> if (cursorCol > 0) cursorCol--
                    '\t' -> {
                        val spaces = 4 - (cursorCol % 4)
                        repeat(spaces) { writeChar(' ') }
                    }
                    '\u0007' -> Unit // BEL
                    else -> if (!ch.isISOControl()) writeChar(ch)
                }
                i++
            }
        }
    }

    fun snapshotLines(): List<TerminalStyledLine> =
        synchronized(lock) {
            lines.mapIndexed { idx, chars ->
                if (chars.isEmpty()) {
                    TerminalStyledLine(idx, emptyList())
                } else {
                    val spans = ArrayList<TerminalStyledSpan>()
                    var runStyle = chars[0].style
                    val sb = StringBuilder()
                    for (cell in chars) {
                        if (cell.style == runStyle) {
                            sb.append(cell.ch)
                        } else {
                            spans.add(TerminalStyledSpan(sb.toString(), runStyle))
                            sb.setLength(0)
                            runStyle = cell.style
                            sb.append(cell.ch)
                        }
                    }
                    if (sb.isNotEmpty()) {
                        spans.add(TerminalStyledSpan(sb.toString(), runStyle))
                    }
                    TerminalStyledLine(idx, spans)
                }
            }
        }

    fun plainTextRange(
        startLine: Int,
        endLineInclusive: Int,
    ): String =
        synchronized(lock) {
            if (lines.isEmpty()) return ""
            val from = startLine.coerceIn(0, lines.lastIndex)
            val to = endLineInclusive.coerceIn(from, lines.lastIndex)
            (from..to).joinToString("\n") { idx ->
                val row = lines[idx]
                CharArray(row.size) { row[it].ch }.concatToString()
            }
        }

    private fun writeChar(ch: Char) {
        ensureRow(cursorRow)
        val row = lines[cursorRow]
        while (row.size < cursorCol) {
            row.add(StyledChar(' ', TerminalTextStyle()))
        }
        val cell = StyledChar(ch, currentStyle)
        if (cursorCol < row.size) {
            row[cursorCol] = cell
        } else {
            row.add(cell)
        }
        cursorCol++
    }

    private fun newLine() {
        cursorRow++
        cursorCol = 0
        ensureRow(cursorRow)
    }

    private fun ensureRow(targetRow: Int) {
        while (lines.size <= targetRow) {
            lines.addLast(mutableListOf())
        }
        while (lines.size > maxScrollbackLines) {
            lines.removeFirst()
            if (cursorRow > 0) cursorRow--
        }
    }

    private fun consumeEscape(
        input: String,
        start: Int,
    ): Int {
        if (start + 1 >= input.length) return -1
        return when (input[start + 1]) {
            '[' -> consumeCsi(input, start)
            ']' -> consumeOsc(input, start)
            '(', ')' -> if (start + 2 < input.length) 3 else -1
            else -> 2
        }
    }

    private fun consumeCsi(
        input: String,
        start: Int,
    ): Int {
        var idx = start + 2
        while (idx < input.length) {
            val c = input[idx]
            if (c.code in 0x40..0x7E) {
                val paramsRaw = input.substring(start + 2, idx)
                handleCsi(c, paramsRaw)
                return (idx - start) + 1
            }
            if (idx - start > 64) return 2
            idx++
        }
        return -1
    }

    private fun consumeOsc(
        input: String,
        start: Int,
    ): Int {
        var idx = start + 2
        while (idx < input.length) {
            val c = input[idx]
            if (c == '\u0007') {
                handleOsc(input.substring(start + 2, idx))
                return (idx - start) + 1
            }
            if (c == '\u001b' && idx + 1 < input.length && input[idx + 1] == '\\') {
                handleOsc(input.substring(start + 2, idx))
                return (idx - start) + 2
            }
            if (idx - start > 1024) return 2
            idx++
        }
        return -1
    }

    private fun handleOsc(payload: String) {
        val sep = payload.indexOf(';')
        if (sep <= 0) return
        val code = payload.substring(0, sep)
        val body = payload.substring(sep + 1).trim()
        when (code) {
            "0", "2" -> if (body.isNotEmpty()) latestTitle = body
            "7" -> {
                val parsed = parseOsc7Path(body)
                if (!parsed.isNullOrBlank()) latestCwd = parsed
            }
        }
    }

    private fun handleCsi(
        finalChar: Char,
        paramsRaw: String,
    ) {
        val cleanParams = paramsRaw.trimStart('?', '>', '!')
        val parts =
            if (cleanParams.isEmpty()) {
                emptyList()
            } else {
                cleanParams.split(';').map { it.toIntOrNull() ?: 0 }
            }
        when (finalChar) {
            'm' -> applySgr(parts.ifEmpty { listOf(0) })
            'J' -> {
                val mode = parts.firstOrNull() ?: 0
                if (mode == 2 || mode == 3) {
                    lines.clear()
                    lines.addLast(mutableListOf())
                    cursorRow = 0
                    cursorCol = 0
                }
            }
            'K' -> {
                ensureRow(cursorRow)
                val row = lines[cursorRow]
                val mode = parts.firstOrNull() ?: 0
                when (mode) {
                    0 -> if (cursorCol < row.size) row.subList(cursorCol, row.size).clear()
                    1 -> {
                        val end = minOf(cursorCol + 1, row.size)
                        for (j in 0 until end) row[j] = StyledChar(' ', TerminalTextStyle())
                    }
                    2 -> row.clear()
                }
            }
            'H', 'f' -> {
                val targetRow = ((parts.getOrNull(0) ?: 1) - 1).coerceAtLeast(0)
                val targetCol = ((parts.getOrNull(1) ?: 1) - 1).coerceAtLeast(0)
                cursorRow = targetRow.coerceAtMost(maxScrollbackLines - 1)
                cursorCol = targetCol
                ensureRow(cursorRow)
            }
            'A' -> cursorRow = (cursorRow - (parts.firstOrNull()?.coerceAtLeast(1) ?: 1)).coerceAtLeast(0)
            'B' -> {
                cursorRow += (parts.firstOrNull()?.coerceAtLeast(1) ?: 1)
                ensureRow(cursorRow)
            }
            'C' -> cursorCol += (parts.firstOrNull()?.coerceAtLeast(1) ?: 1)
            'D' -> cursorCol = (cursorCol - (parts.firstOrNull()?.coerceAtLeast(1) ?: 1)).coerceAtLeast(0)
            'G' -> cursorCol = ((parts.firstOrNull() ?: 1) - 1).coerceAtLeast(0)
        }
    }

    private fun applySgr(codes: List<Int>) {
        var i = 0
        while (i < codes.size) {
            when (val code = codes[i]) {
                0 -> currentStyle = TerminalTextStyle()
                1 -> currentStyle = currentStyle.copy(bold = true)
                2 -> currentStyle = currentStyle.copy(dim = true)
                3 -> currentStyle = currentStyle.copy(italic = true)
                4 -> currentStyle = currentStyle.copy(underline = true)
                7 -> currentStyle = currentStyle.copy(inverse = true)
                9 -> currentStyle = currentStyle.copy(strikethrough = true)
                22 -> currentStyle = currentStyle.copy(bold = false, dim = false)
                23 -> currentStyle = currentStyle.copy(italic = false)
                24 -> currentStyle = currentStyle.copy(underline = false)
                27 -> currentStyle = currentStyle.copy(inverse = false)
                29 -> currentStyle = currentStyle.copy(strikethrough = false)
                in 30..37 -> currentStyle = currentStyle.copy(fgArgb = ANSI_16_COLORS[code - 30])
                39 -> currentStyle = currentStyle.copy(fgArgb = null)
                in 40..47 -> currentStyle = currentStyle.copy(bgArgb = ANSI_16_COLORS[code - 40])
                49 -> currentStyle = currentStyle.copy(bgArgb = null)
                in 90..97 -> currentStyle = currentStyle.copy(fgArgb = ANSI_16_COLORS[code - 90 + 8])
                in 100..107 -> currentStyle = currentStyle.copy(bgArgb = ANSI_16_COLORS[code - 100 + 8])
                38, 48 -> {
                    val isFg = code == 38
                    val mode = codes.getOrNull(i + 1)
                    if (mode == 5 && i + 2 < codes.size) {
                        val color = ansi256ToArgb(codes[i + 2])
                        currentStyle = if (isFg) currentStyle.copy(fgArgb = color) else currentStyle.copy(bgArgb = color)
                        i += 2
                    } else if (mode == 2 && i + 4 < codes.size) {
                        val r = codes[i + 2].coerceIn(0, 255)
                        val g = codes[i + 3].coerceIn(0, 255)
                        val b = codes[i + 4].coerceIn(0, 255)
                        val color = 0xFF000000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()
                        currentStyle = if (isFg) currentStyle.copy(fgArgb = color) else currentStyle.copy(bgArgb = color)
                        i += 4
                    }
                }
            }
            i++
        }
    }
}

private val ANSI_16_COLORS: LongArray =
    longArrayOf(
        0xFF1E1E1EL, // 0 black
        0xFFE06C75L, // 1 red
        0xFF98C379L, // 2 green
        0xFFE5C07BL, // 3 yellow
        0xFF61AFEFL, // 4 blue
        0xFFC678DDL, // 5 magenta
        0xFF56B6C2L, // 6 cyan
        0xFFABB2BFL, // 7 white
        0xFF5C6370L, // 8 bright black
        0xFFFF7B72L, // 9 bright red
        0xFF7EE787L, // 10 bright green
        0xFFFFDF5DL, // 11 bright yellow
        0xFF79C0FFL, // 12 bright blue
        0xFFD2A8FFL, // 13 bright magenta
        0xFF76E3EAL, // 14 bright cyan
        0xFFFFFFFFL, // 15 bright white
    )

internal fun ansi256ToArgb(index: Int): Long {
    val n = index.coerceIn(0, 255)
    if (n < 16) return ANSI_16_COLORS[n]
    if (n >= 232) {
        val gray = 8 + (n - 232) * 10
        return 0xFF000000L or (gray.toLong() shl 16) or (gray.toLong() shl 8) or gray.toLong()
    }
    val offset = n - 16
    val rIdx = offset / 36
    val gIdx = (offset % 36) / 6
    val bIdx = offset % 6
    val steps = intArrayOf(0, 95, 135, 175, 215, 255)
    return 0xFF000000L or
        (steps[rIdx].toLong() shl 16) or
        (steps[gIdx].toLong() shl 8) or
        steps[bIdx].toLong()
}

internal fun parseOsc7Path(uriText: String): String? =
    runCatching {
        if (!uriText.startsWith("file://")) return uriText.takeIf { it.startsWith("/") }
        val uri = URI(uriText)
        val path = uri.rawPath ?: return null
        URLDecoder.decode(path, "UTF-8")
    }.getOrNull()

internal interface TerminalSessionStore {
    fun load(): List<TerminalPersistedSession>

    fun save(sessions: List<TerminalPersistedSession>)
}

internal class SharedPrefsTerminalSessionStore(
    private val prefs: SharedPreferences,
    private val scopeKey: String = "",
) : TerminalSessionStore {
    private val storageKey: String =
        if (scopeKey.isBlank()) TERMINAL_PERSIST_KEY else "$TERMINAL_PERSIST_KEY.$scopeKey"

    override fun load(): List<TerminalPersistedSession> {
        val raw = prefs.getString(storageKey, null) ?: return emptyList()
        return parsePersistedTerminalSessions(raw)
    }

    override fun save(sessions: List<TerminalPersistedSession>) {
        prefs.edit().putString(storageKey, encodePersistedTerminalSessions(sessions)).apply()
    }
}

internal fun encodePersistedTerminalSessions(sessions: List<TerminalPersistedSession>): String {
    val arr = JSONArray()
    sessions.take(16).forEach { s ->
        arr.put(
            JSONObject()
                .put("tabId", s.tabId)
                .put("title", s.title)
                .put("mode", s.mode.name)
                .put("profile", s.profile ?: JSONObject.NULL)
                .put("cwd", s.cwd)
                .put("terminalId", s.terminalId ?: JSONObject.NULL)
                .put("commandHistory", JSONArray(s.commandHistory.takeLast(TERMINAL_MAX_HISTORY))),
        )
    }
    return arr.toString()
}

internal fun parsePersistedTerminalSessions(raw: String): List<TerminalPersistedSession> =
    runCatching {
        val arr = StrictJsonReader(raw).read() as? JSONArray ?: return emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tabId = (obj.opt("tabId") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val modeName = (obj.opt("mode") as? String)?.trim().orEmpty()
                val mode = TerminalChannelMode.entries.firstOrNull { it.name == modeName } ?: TerminalChannelMode.HOST_TERMINAL
                val historyArr = obj.optJSONArray("commandHistory")
                val history =
                    buildList {
                        if (historyArr != null) {
                            for (j in 0 until historyArr.length()) {
                                val cmd = (historyArr.opt(j) as? String)?.trim()
                                if (!cmd.isNullOrEmpty()) add(cmd)
                            }
                        }
                    }
                add(
                    TerminalPersistedSession(
                        tabId = tabId,
                        title = (obj.opt("title") as? String)?.trim().orEmpty().ifEmpty { mode.label },
                        mode = mode,
                        profile = (obj.opt("profile") as? String)?.trim()?.takeIf { it.isNotEmpty() },
                        cwd = (obj.opt("cwd") as? String).orEmpty(),
                        terminalId = (obj.opt("terminalId") as? String)?.trim()?.takeIf { it.isNotEmpty() },
                        commandHistory = history,
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

/**
 * Multi-session WebSocket terminal client supporting:
 * - `WS /api/host-terminal` (reattachable host shell with `\0HERMES_TERMINAL_META:` & 15m retention)
 * - `WS /api/pty` (profile PTY with keep-alive `?attach=` & `\x1b[RESIZE:cols;rows]`)
 * - `WS /api/console` (structured JSON console exec with `confirm_required` & `cancel`)
 */
internal class TerminalClient(
    private val origin: HttpUrl,
    private val httpClient: OkHttpClient,
    private val wsClient: OkHttpClient =
        httpClient
            .newBuilder()
            .pingInterval(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build(),
    private val serverLabel: String = "远端主机",
    private val useWsTicket: Boolean = true,
    private val store: TerminalSessionStore? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val services: ServiceAvailability? = null,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val ticketHttp =
        httpClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    private data class LiveSession(
        val tabId: String,
        var title: String,
        val mode: TerminalChannelMode,
        val profile: String?,
        var shell: String = "",
        var cwd: String = "",
        var terminalId: String? = null,
        var connectionState: TerminalConnectionState = TerminalConnectionState.IDLE,
        var cols: Int = 80,
        var rows: Int = 24,
        val buffer: AnsiTerminalBuffer = AnsiTerminalBuffer(),
        val commandHistory: MutableList<String> = mutableListOf(),
        var pendingConfirmCommand: String? = null,
        var retentionSeconds: Int = 900,
        var lastError: String? = null,
        var lastCommand: String? = null,
        var socket: WebSocket? = null,
        var connectGeneration: Long = 0L,
        var reconnectJob: Job? = null,
        var reconnectAttempts: Int = 0,
        var intentionalClose: Boolean = false,
    )

    private val lock = Any()
    private val sessions = LinkedHashMap<String, LiveSession>()
    private val mutableTabs = MutableStateFlow<List<TerminalTabSnapshot>>(emptyList())
    private val mutableActiveTabId = MutableStateFlow<String?>(null)

    val tabs: StateFlow<List<TerminalTabSnapshot>> = mutableTabs.asStateFlow()
    val activeTabId: StateFlow<String?> = mutableActiveTabId.asStateFlow()

    fun restorePersistedSessions(): List<TerminalTabSnapshot> {
        val persisted = store?.load().orEmpty()
        synchronized(lock) {
            persisted.forEach { item ->
                if (item.tabId !in sessions) {
                    sessions[item.tabId] =
                        LiveSession(
                            tabId = item.tabId,
                            title = item.title,
                            mode = item.mode,
                            profile = item.profile,
                            cwd = item.cwd,
                            terminalId = item.terminalId,
                            commandHistory = item.commandHistory.toMutableList(),
                        )
                }
            }
            if (mutableActiveTabId.value == null) {
                mutableActiveTabId.value = sessions.keys.firstOrNull()
            }
        }
        publishState()
        return tabs.value
    }

    fun openTab(
        mode: TerminalChannelMode = TerminalChannelMode.HOST_TERMINAL,
        profile: String? = null,
        cwd: String = "",
        title: String? = null,
        cols: Int = 80,
        rows: Int = 24,
        connectImmediately: Boolean = true,
    ): String {
        val tabId = "term-${UUID.randomUUID().toString().take(8)}"
        synchronized(lock) {
            val session =
                LiveSession(
                    tabId = tabId,
                    title = title?.trim()?.takeIf { it.isNotEmpty() } ?: "${mode.label} ${sessions.size + 1}",
                    mode = mode,
                    profile = profile?.trim()?.takeIf { it.isNotEmpty() },
                    cwd = cwd.trim(),
                    terminalId = if (mode == TerminalChannelMode.PROFILE_PTY) UUID.randomUUID().toString().replace("-", "") else null,
                    cols = cols.coerceIn(20, 500),
                    rows = rows.coerceIn(5, 200),
                )
            sessions[tabId] = session
            mutableActiveTabId.value = tabId
        }
        persistAndPublish()
        if (connectImmediately) {
            connectTab(tabId)
        }
        return tabId
    }

    fun selectTab(tabId: String) {
        synchronized(lock) {
            if (tabId in sessions) mutableActiveTabId.value = tabId
        }
    }

    private fun channel(
        session: LiveSession,
        closing: Boolean = false,
    ): ServiceTarget? =
        services?.let {
            ServiceTarget(
                ServiceId.HERMES_WS_TERMINAL,
                if (closing) ServiceAction.WRITE else ServiceAction.CONNECT,
                it.instancePath,
                ServiceScope.of(session.mode.name, session.tabId),
                session.profile?.let { name -> ServiceScope.of(name) },
            )
        }

    fun connectTab(tabId: String) {
        val session = synchronized(lock) { sessions[tabId] } ?: return
        val gen =
            synchronized(lock) {
                session.intentionalClose = false
                session.connectGeneration++
                session.reconnectJob?.cancel()
                session.socket?.cancel()
                session.socket = null
                session.connectionState = TerminalConnectionState.CONNECTING
                session.lastError = null
                session.connectGeneration
            }
        publishState()

        scope.launch {
            try {
                val target = channel(session)
                if (target != null) services?.requireRead(target, manual = true)
                val url = buildSocketUrl(session, closing = false)
                val req = buildUpgradeRequest(url)
                synchronized(lock) {
                    if (session.intentionalClose || session.connectGeneration != gen) return@launch
                }
                val listener = createListener(session, gen)
                val ws = wsClient.openObservedSocket(services, target, req, listener)
                synchronized(lock) {
                    if (session.intentionalClose || session.connectGeneration != gen) {
                        ws.close(1000, "closed")
                    } else if (session.socket == null) {
                        session.socket = ws
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                val httpCode = (err as? ApiException)?.httpCode ?: 0
                synchronized(lock) {
                    if (session.connectGeneration != gen) return@synchronized
                    session.connectionState =
                        if (httpCode == 401 || httpCode == 403) {
                            TerminalConnectionState.DENIED
                        } else {
                            TerminalConnectionState.DISCONNECTED
                        }
                    session.lastError = err.message ?: "无法建立终端连接"
                }
                publishState()
            }
        }
    }

    fun sendInput(
        tabId: String,
        text: String,
        recordCommand: Boolean = false,
    ): Boolean {
        val session = synchronized(lock) { sessions[tabId] } ?: return false
        val ws = synchronized(lock) { session.socket } ?: return false
        val trimmedCmd = text.trim()
        if (recordCommand && trimmedCmd.isNotEmpty()) {
            synchronized(lock) {
                session.lastCommand = trimmedCmd
                if (session.commandHistory.lastOrNull() != trimmedCmd) {
                    session.commandHistory.add(trimmedCmd)
                    if (session.commandHistory.size > TERMINAL_MAX_HISTORY) {
                        session.commandHistory.removeAt(0)
                    }
                }
            }
            persistAndPublish()
        }
        return when (session.mode) {
            TerminalChannelMode.CONSOLE_EXEC -> {
                val frame = JSONObject().put("type", "input").put("line", trimmedCmd).toString()
                ws.send(frame)
            }
            TerminalChannelMode.HOST_TERMINAL,
            TerminalChannelMode.PROFILE_PTY,
            -> ws.send(text)
        }
    }

    fun confirmConsoleCommand(
        tabId: String,
        command: String? = null,
    ): Boolean {
        val session = synchronized(lock) { sessions[tabId] } ?: return false
        if (session.mode != TerminalChannelMode.CONSOLE_EXEC) return false
        val ws = synchronized(lock) { session.socket } ?: return false
        val target = command ?: synchronized(lock) { session.pendingConfirmCommand } ?: return false
        synchronized(lock) { session.pendingConfirmCommand = null }
        publishState()
        return ws.send(JSONObject().put("type", "confirm").put("command", target).toString())
    }

    fun cancelConsoleCommand(tabId: String): Boolean {
        val session = synchronized(lock) { sessions[tabId] } ?: return false
        if (session.mode != TerminalChannelMode.CONSOLE_EXEC) return false
        val ws = synchronized(lock) { session.socket } ?: return false
        synchronized(lock) { session.pendingConfirmCommand = null }
        publishState()
        return ws.send(JSONObject().put("type", "cancel").toString())
    }

    fun resize(
        tabId: String,
        cols: Int,
        rows: Int,
    ): Boolean {
        val session = synchronized(lock) { sessions[tabId] } ?: return false
        val safeCols = cols.coerceIn(20, 500)
        val safeRows = rows.coerceIn(5, 200)
        val ws =
            synchronized(lock) {
                session.cols = safeCols
                session.rows = safeRows
                session.socket
            }
        publishState()
        if (ws == null || session.mode == TerminalChannelMode.CONSOLE_EXEC) return false
        return ws.send(encodeTerminalResizeEscape(safeCols, safeRows))
    }

    fun clearBuffer(tabId: String) {
        val session = synchronized(lock) { sessions[tabId] } ?: return
        session.buffer.clear()
        publishState()
    }

    fun closeTab(
        tabId: String,
        terminateRemote: Boolean = true,
    ) {
        val removed =
            synchronized(lock) {
                val session = sessions.remove(tabId) ?: return
                session.intentionalClose = true
                session.reconnectJob?.cancel()
                session.socket?.close(1000, "tab closed")
                session.socket = null
                if (mutableActiveTabId.value == tabId) {
                    mutableActiveTabId.value = sessions.keys.firstOrNull()
                }
                session
            }
        persistAndPublish()
        if (terminateRemote && removed.mode == TerminalChannelMode.HOST_TERMINAL && !removed.terminalId.isNullOrBlank()) {
            scope.launch {
                runCatching {
                    val closeUrl = buildSocketUrl(removed, closing = true)
                    val req = buildUpgradeRequest(closeUrl)
                    var closeSocket: WebSocket? = null
                    closeSocket =
                        wsClient.openObservedSocket(
                            services,
                            channel(removed, closing = true),
                            req,
                            object : WebSocketListener() {
                                override fun onOpen(
                                    webSocket: WebSocket,
                                    response: Response,
                                ) {
                                    // Server closes with 1000 after sending closed metadata; guard with fallback timer.
                                    scope.launch {
                                        delay(3_000L)
                                        webSocket.close(1000, "close timeout")
                                    }
                                }

                                override fun onMessage(
                                    webSocket: WebSocket,
                                    text: String,
                                ) {
                                    if (parseHostTerminalMetadata(text)?.closed == true) {
                                        webSocket.close(1000, "ack")
                                    }
                                }
                            },
                        )
                    if (closeSocket == null) Unit
                }
            }
        }
    }

    fun closeAll() {
        val all =
            synchronized(lock) {
                val copy = sessions.values.toList()
                copy.forEach {
                    it.intentionalClose = true
                    it.reconnectJob?.cancel()
                    it.socket?.close(1000, "client shutdown")
                    it.socket = null
                }
                sessions.clear()
                mutableActiveTabId.value = null
                copy
            }
        if (all.isNotEmpty()) publishState()
    }

    fun extractSelectionText(
        tabId: String,
        startLine: Int,
        endLineInclusive: Int,
    ): String {
        val session = synchronized(lock) { sessions[tabId] } ?: return ""
        return session.buffer.plainTextRange(startLine, endLineInclusive)
    }

    internal fun buildSocketUrl(
        tabId: String,
        closing: Boolean = false,
    ): HttpUrl {
        val session = synchronized(lock) { sessions[tabId] } ?: error("unknown tab $tabId")
        return buildSocketUrl(session, closing)
    }

    private fun buildSocketUrl(
        session: LiveSession,
        closing: Boolean,
    ): HttpUrl {
        val builder = requireNotNull(origin.resolve(session.mode.wsPath)).newBuilder()
        if (!session.profile.isNullOrBlank()) {
            builder.addQueryParameter("profile", session.profile)
        }
        when (session.mode) {
            TerminalChannelMode.HOST_TERMINAL -> {
                if (!session.terminalId.isNullOrBlank()) {
                    builder.addQueryParameter("attach", session.terminalId)
                } else {
                    if (session.cwd.isNotBlank()) builder.addQueryParameter("cwd", session.cwd)
                    builder.addQueryParameter("cols", session.cols.toString())
                    builder.addQueryParameter("rows", session.rows.toString())
                }
                if (closing) builder.addQueryParameter("action", "close")
            }
            TerminalChannelMode.PROFILE_PTY -> {
                if (!session.terminalId.isNullOrBlank()) {
                    builder.addQueryParameter("attach", session.terminalId)
                }
                if (session.cwd.isNotBlank()) {
                    builder.addQueryParameter("cwd", session.cwd)
                }
            }
            TerminalChannelMode.CONSOLE_EXEC -> Unit
        }
        return builder.build()
    }

    private suspend fun buildUpgradeRequest(url: HttpUrl): Request {
        val builder = Request.Builder().url(url)
        if (useWsTicket) {
            val ticket = mintWsTicket()
            builder.header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, $TERMINAL_TICKET_PREFIX$ticket")
        }
        return builder.build()
    }

    private suspend fun mintWsTicket(): String {
        services?.let { it.requireRead(it.rest("/api/auth/ws-ticket", "POST"), manual = true) }
        val ticketUrl = requireNotNull(origin.resolve("/api/auth/ws-ticket"))
        val request =
            Request
                .Builder()
                .url(ticketUrl)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .post(OneShotRequestBody())
                .build()
        return suspendCancellableCoroutine { continuation ->
            val call = ticketHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        continuation.resumeWith(Result.failure(ApiException("无法获取终端认证票据", retryable = true)))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { resp ->
                                    if (!resp.isSuccessful) {
                                        throw ApiException(httpMessage(resp.code), httpCode = resp.code)
                                    }
                                    val source = resp.body.source()
                                    val tooLarge =
                                        resp.body.contentLength() > TERMINAL_MAX_TICKET_BYTES ||
                                            source.request(TERMINAL_MAX_TICKET_BYTES + 1)
                                    if (tooLarge) {
                                        throw ApiException("终端票据响应超出大小上限", 502)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    val obj = StrictJsonReader(raw).read() as? JSONObject
                                    val ticket = (obj?.opt("ticket") as? String)?.trim().orEmpty()
                                    if (ticket.isEmpty()) throw ApiException("终端票据格式无效", 502)
                                    ticket
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private fun createListener(
        session: LiveSession,
        gen: Long,
    ): WebSocketListener =
        object : WebSocketListener() {
            private val ended = AtomicBoolean(false)

            override fun onOpen(
                webSocket: WebSocket,
                response: Response,
            ) {
                val accepted =
                    synchronized(lock) {
                        if (session.intentionalClose || session.connectGeneration != gen) {
                            false
                        } else {
                            session.socket = webSocket
                            session.connectionState = TerminalConnectionState.CONNECTED
                            session.reconnectAttempts = 0
                            session.lastError = null
                            true
                        }
                    }
                if (!accepted) {
                    webSocket.close(1000, "superseded")
                    return
                }
                if (session.mode != TerminalChannelMode.CONSOLE_EXEC) {
                    webSocket.send(encodeTerminalResizeEscape(session.cols, session.rows))
                }
                publishState()
            }

            override fun onMessage(
                webSocket: WebSocket,
                text: String,
            ) {
                if (text.isEmpty()) return
                when (session.mode) {
                    TerminalChannelMode.HOST_TERMINAL -> {
                        val meta = parseHostTerminalMetadata(text)
                        if (meta != null) {
                            synchronized(lock) {
                                if (meta.terminalId.isNotEmpty()) session.terminalId = meta.terminalId
                                if (meta.shell.isNotEmpty()) session.shell = meta.shell
                                if (meta.cwd.isNotEmpty()) session.cwd = meta.cwd
                                session.retentionSeconds = meta.retentionSeconds
                                if (meta.closed) {
                                    session.connectionState = TerminalConnectionState.EXITED
                                    session.terminalId = null
                                }
                            }
                            persistAndPublish()
                            return
                        }
                        appendOutput(session, text)
                    }
                    TerminalChannelMode.PROFILE_PTY -> {
                        if (text.startsWith("{") && text.contains("\"type\"")) {
                            val resumeEvent = runCatching { StrictJsonReader(text).read() as? JSONObject }.getOrNull()
                            if (resumeEvent?.opt("type") == "resume") {
                                publishState()
                                return
                            }
                        }
                        appendOutput(session, text)
                    }
                    TerminalChannelMode.CONSOLE_EXEC -> handleConsoleFrame(session, text)
                }
            }

            override fun onMessage(
                webSocket: WebSocket,
                bytes: ByteString,
            ) {
                if (bytes.size == 0) return // empty liveness probe frame from server
                appendOutput(session, bytes.utf8())
            }

            override fun onClosing(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                webSocket.close(code, reason)
                if (ended.compareAndSet(false, true)) {
                    handleSocketEnd(session, webSocket, gen, code, reason)
                }
            }

            override fun onClosed(
                webSocket: WebSocket,
                code: Int,
                reason: String,
            ) {
                if (ended.compareAndSet(false, true)) {
                    handleSocketEnd(session, webSocket, gen, code, reason)
                }
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?,
            ) {
                if (!ended.compareAndSet(false, true)) return
                val httpCode = response?.code ?: 0
                val msg = if (httpCode > 0) httpMessage(httpCode) else (t.message ?: "连接中断")
                val mappedClose = if (httpCode == 401 || httpCode == 403) 4403 else 1006
                handleSocketEnd(session, webSocket, gen, closeCode = mappedClose, reason = msg)
            }
        }

    private fun appendOutput(
        session: LiveSession,
        text: String,
    ) {
        session.buffer.append(text)
        val oscCwd = session.buffer.latestCwd
        val oscTitle = session.buffer.latestTitle
        var persistedChanged = false
        synchronized(lock) {
            if (!oscCwd.isNullOrBlank() && oscCwd != session.cwd) {
                session.cwd = oscCwd
                persistedChanged = true
            }
            if (!oscTitle.isNullOrBlank()) {
                session.title = oscTitle.take(40)
            }
        }
        if (persistedChanged) persistAndPublish() else publishState()
    }

    private fun handleConsoleFrame(
        session: LiveSession,
        raw: String,
    ) {
        val evt = parseConsoleServerEvent(raw) ?: return
        synchronized(lock) {
            when (evt.type) {
                "ready" -> {
                    session.connectionState = TerminalConnectionState.CONNECTED
                    session.buffer.append("\u001b[32m[Console ready: ${evt.profile ?: session.profile ?: "current"}]\u001b[0m\r\n")
                }
                "output" -> {
                    if (evt.output.isNotEmpty()) {
                        session.buffer.append(evt.output)
                        if (!evt.output.endsWith("\n")) session.buffer.append("\r\n")
                    }
                }
                "complete" -> {
                    if (evt.output.isNotEmpty()) {
                        session.buffer.append(evt.output)
                        if (!evt.output.endsWith("\n")) session.buffer.append("\r\n")
                    }
                    if (evt.status == "confirm_required" && !evt.command.isNullOrBlank()) {
                        session.pendingConfirmCommand = evt.command
                        session.buffer.append("\u001b[33m[需要确认命令]: ${evt.command}\u001b[0m\r\n")
                    } else {
                        session.pendingConfirmCommand = null
                    }
                }
                "error" -> {
                    val msg = evt.message ?: "控制台执行出错"
                    session.lastError = msg
                    session.buffer.append("\u001b[31m$msg\u001b[0m\r\n")
                }
            }
        }
        publishState()
    }

    private fun handleSocketEnd(
        session: LiveSession,
        webSocket: WebSocket,
        gen: Long,
        closeCode: Int,
        reason: String,
    ) {
        var shouldScheduleReconnect = false
        var shouldPersist = false
        var delayMs = 1000L
        synchronized(lock) {
            if (session.connectGeneration != gen) return
            if (session.socket === webSocket) session.socket = null
            if (session.intentionalClose) return
            when (closeCode) {
                4403 -> {
                    session.connectionState = TerminalConnectionState.DENIED
                    session.lastError = reason.ifBlank { "没有访问该终端的权限" }
                }
                4410 -> {
                    session.connectionState = TerminalConnectionState.EXPIRED
                    session.terminalId = null
                    session.lastError = reason.ifBlank { "终端会话已过期，请新建终端" }
                    shouldPersist = true
                }
                1000, 4409 -> {
                    session.connectionState = TerminalConnectionState.EXITED
                    session.terminalId = null
                    session.lastError = reason.ifBlank { null }
                    shouldPersist = true
                }
                1013 -> {
                    session.connectionState = TerminalConnectionState.DISCONNECTED
                    session.lastError = reason.ifBlank { "终端会话数量已达上限" }
                }
                else -> {
                    if (session.reconnectAttempts < 3 && !session.terminalId.isNullOrBlank()) {
                        session.reconnectAttempts++
                        delayMs = 1000L * (1L shl (session.reconnectAttempts - 1))
                        session.connectionState = TerminalConnectionState.RECONNECTING
                        session.lastError = "连接断开，正在第 ${session.reconnectAttempts} 次自动重连…"
                        shouldScheduleReconnect = true
                    } else {
                        session.connectionState = TerminalConnectionState.DISCONNECTED
                        session.lastError = reason.ifBlank { "终端连接已断开" }
                    }
                }
            }
        }
        if (shouldPersist) persistAndPublish() else publishState()
        if (shouldScheduleReconnect) {
            val job =
                scope.launch {
                    delay(delayMs)
                    val target = channel(session)
                    if (target != null) services?.awaitRead(target)
                    // Reattach only to the retained terminal. Never start a new shell, replay
                    // buffered input or repeat a close command because a connection recovered.
                    synchronized(lock) {
                        if (session.intentionalClose ||
                            session.connectGeneration != gen ||
                            session.terminalId.isNullOrBlank() ||
                            sessions[session.tabId] !== session
                        ) {
                            return@launch
                        }
                    }
                    connectTab(session.tabId)
                }
            synchronized(lock) { session.reconnectJob = job }
        }
    }

    private fun persistAndPublish() {
        val persisted =
            synchronized(lock) {
                sessions.values.map { s ->
                    TerminalPersistedSession(
                        tabId = s.tabId,
                        title = s.title,
                        mode = s.mode,
                        profile = s.profile,
                        cwd = s.cwd,
                        terminalId = s.terminalId,
                        commandHistory = s.commandHistory.toList(),
                    )
                }
            }
        store?.save(persisted)
        publishState()
    }

    private fun publishState() {
        val snapshots =
            synchronized(lock) {
                sessions.values.map { s ->
                    TerminalTabSnapshot(
                        tabId = s.tabId,
                        title = s.title,
                        mode = s.mode,
                        serverLabel = serverLabel,
                        profile = s.profile,
                        shell = s.shell,
                        cwd = s.cwd,
                        terminalId = s.terminalId,
                        connectionState = s.connectionState,
                        cols = s.cols,
                        rows = s.rows,
                        lines = s.buffer.snapshotLines(),
                        commandHistory = s.commandHistory.toList(),
                        pendingConfirmCommand = s.pendingConfirmCommand,
                        retentionSeconds = s.retentionSeconds,
                        lastError = s.lastError,
                        lastCommand = s.lastCommand,
                    )
                }
            }
        mutableTabs.update { snapshots }
    }
}
