package app.hermes.android

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal

/** Only the typed call crosses into the accessibility controller. No command text or shell is exposed. */
internal class PhoneComputerCall(
    val name: String,
    val args: JSONObject,
    val mode: String,
    val after: Boolean,
    val request: JSONObject,
) {
    override fun toString() = "PhoneComputerCall($name)"
}

internal fun computerFailure(
    code: String,
    message: String,
) = JSONObject()
    .put("isError", true)
    .put("ok", false)
    .put("code", code)
    .put("message", message)

private val readerActions = setOf("capture", "list_apps", "list_windows", "focus_app")
private val controlActions =
    mapOf(
        "click" to "click",
        "right_click" to "right_click",
        "double_click" to "double_click",
        "scroll" to "scroll",
        "drag" to "drag",
        "type" to "type_text",
        "set_value" to "set_value",
        "key" to "press_key",
    )
private val allowedButtons = setOf("left", "right")
private val allowedScrollDirections = setOf("up", "down", "left", "right")
private val allowedKeys = setOf("back", "escape", "esc", "home", "recents", "overview", "enter", "return")
private val views = setOf("som", "vision", "ax")
private val socket = Regex("/tmp/hcua-[0-9a-f]{10}[.]sock")
private val sessionId = Regex("hermes-[0-9a-f]{12}")

private fun computerObject(text: String): JSONObject? =
    runCatching {
        val parser = JSONTokener(text)
        (parser.nextValue() as? JSONObject)?.takeIf { parser.nextClean() == '\u0000' }
    }.getOrNull()

internal fun phoneComputerExecution(
    detail: String,
    valid: () -> Boolean,
    perform: suspend (PhoneComputerCall) -> JSONObject,
): PhoneExecution? {
    if (detail.length !in 2..16000) return null
    val args = computerObject(detail) ?: return null
    val action = args.opt("action") as? String ?: return null
    if (action !in readerActions && action !in controlActions && action != "wait") return null
    if (args.has("mode") && args.opt("mode") !in views) return null
    if (args.has("capture_after") && args.opt("capture_after") !is Boolean) return null
    if (args.has("modifiers") && args.optJSONArray("modifiers")?.length() != 0) return null
    if (action == "click" && args.optString("button", "left") !in allowedButtons) return null
    if (action == "wait") {
        if (args.has("app")) return null
        if (args.has("seconds")) {
            val raw = args.opt("seconds")
            if (raw !is Number) return null
            if (raw is BigDecimal) {
                if (raw < BigDecimal.ZERO || raw > BigDecimal.valueOf(30)) return null
            } else {
                val secs = raw.toDouble()
                if (!secs.isFinite() || java.lang.Double.compare(secs, 0.0) < 0 || secs > 30.0) return null
            }
        }
    }
    return PhoneComputerProtocol(action, args, valid, perform)
}

private fun driverTools(): String {
    val tools = JSONArray()
    for (name in listOf("list_windows", "list_apps", "start_session", "end_session", "get_window_state", "bring_to_front") +
        controlActions.values) {
        val fields = JSONObject()
        if (name in setOf("click", "right_click", "double_click", "scroll", "set_value")) {
            fields.put("element_index", JSONObject().put("type", "integer"))
            fields.put("element_token", JSONObject().put("type", "string"))
        }
        if (name == "scroll") {
            fields.put("direction", JSONObject().put("enum", JSONArray(allowedScrollDirections.toList())))
            fields.put("amount", JSONObject().put("type", "integer"))
        }
        if (name == "drag") {
            fields.put("from_element", JSONObject().put("type", "integer"))
            fields.put("from_token", JSONObject().put("type", "string"))
            fields.put("to_element", JSONObject().put("type", "integer"))
            fields.put("to_token", JSONObject().put("type", "string"))
            fields.put("from_x", JSONObject().put("type", "integer"))
            fields.put("from_y", JSONObject().put("type", "integer"))
            fields.put("to_x", JSONObject().put("type", "integer"))
            fields.put("to_y", JSONObject().put("type", "integer"))
        }
        if (name == "press_key") {
            fields.put("key", JSONObject().put("enum", JSONArray(allowedKeys.toList())))
        }
        if (name == "get_window_state") fields.put("tree_format", JSONObject().put("enum", JSONArray().put("elements")))
        tools.put(JSONObject().put("name", name).put("inputSchema", JSONObject().put("properties", fields)))
    }
    return JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", 2)
        .put("result", JSONObject().put("tools", tools))
        .toString()
}

/**
 * Hermes 1.0.4 through 1.0.8 route the driver's JSON through a device.exec POSIX envelope.
 * Treat the envelope as inert data. There is no filesystem, eval, subprocess or terminal fallback here.
 * The high-level authorization and the driver call must agree before one mutation is admitted.
 */
private class PhoneComputerProtocol(
    private val action: String,
    private val request: JSONObject,
    private val valid: () -> Boolean,
    private val perform: suspend (PhoneComputerCall) -> JSONObject,
) : PhoneExecution {
    private val lock = Mutex()

    @Volatile private var closed = false
    private var acted = false
    private var captured = false
    private var driver: String? = null
    private var discovered = false

    override suspend fun execute(
        command: String,
        cwd: String?,
        input: String?,
        seconds: Int,
    ): JSONObject =
        lock.withLock {
            if (!valid() || closed) throw SecurityException()
            if (command.length > 96_000 || input != null && input.length > 4096) return@withLock refused()
            val line =
                command
                    .lineSequence()
                    .firstOrNull { it.startsWith("eval '") }
                    ?.removePrefix("eval '")
                    ?.replace("'\\''", "'")
            if (line == null) {
                // The upstream DeviceEnvironment initializes its working directory before discovery.
                return@withLock if (command.startsWith("umask 077\n__hermes_snap_tmp=$(mktemp /tmp/hermes-snap-") &&
                    command.contains("__HERMES_CWD_") &&
                    input == null
                ) {
                    ok("")
                } else {
                    refused()
                }
            }
            if (line.startsWith("cua-driver mcp --socket ") &&
                socket.matches(line.substringAfter(" --socket ")) &&
                input?.contains("\"tools/list\"") == true
            ) {
                return@withLock ok(driverTools())
            }
            if (input != null || !line.startsWith("touch ")) return@withLock refused()
            val path = line.removePrefix("touch ").substringBefore(".alive; ")
            if (!socket.matches(path)) return@withLock refused()
            val prefix = "touch $path.alive; cua-driver "
            if (line.startsWith(prefix + "status --socket $path >/dev/null 2>&1 || ")) return@withLock ok("")
            if (!line.startsWith(prefix + "call ") || !line.endsWith(" --socket $path")) return@withLock refused()
            val call = line.removePrefix(prefix + "call ").removeSuffix(" --socket $path")
            val name = call.substringBefore(" ")
            val encoded = call.substringAfter(" ", "")
            if (encoded.length < 4 || !encoded.startsWith("'{") || !encoded.endsWith("}'")) return@withLock refused()
            val payload = encoded.drop(1).dropLast(1).replace("'\"'\"'", "'")
            if ("'" in encoded.drop(1).dropLast(1).replace("'\"'\"'", "")) return@withLock refused()
            val params = computerObject(payload) ?: return@withLock refused()
            val id = params.opt("session") as? String ?: return@withLock refused()
            if (!sessionId.matches(id) || driver?.let { it != id } == true) return@withLock refused()
            driver = id
            when (name) {
                "start_session", "end_session", "set_config" -> return@withLock ok("""{"ok":true}""")
                "get_config" -> return@withLock ok("""{"capture_scope":"window"}""")
                "list_apps", "list_windows" -> {
                    if (action == "wait" || discovered && name == "list_windows" || action !in readerActions) {
                        return@withLock refused()
                    }
                    if (name == "list_windows") discovered = true
                    if (name == "list_apps" && action != "list_apps" && request.optString("app").isBlank()) return@withLock refused()
                }
                "get_window_state", "get_desktop_state" -> {
                    val allowed = action == "capture" || acted && request.opt("capture_after") == true
                    if (!allowed || captured) return@withLock refused()
                    captured = true
                }
                else -> {
                    if (acted || !matches(name, params)) return@withLock refused()
                    acted = true
                }
            }
            val mode = if (name == "get_desktop_state") "vision" else request.optString("mode", "som")
            val result = perform(PhoneComputerCall(name, params, mode, acted && captured, request))
            if (!valid() || closed) throw SecurityException()
            val data = result.toString()
            if (data.length > 1_048_576 || data.toByteArray().size > 1_048_576) return@withLock refused()
            ok(data)
        }

    private fun matches(
        name: String,
        params: JSONObject,
    ): Boolean {
        if (name == "bring_to_front") return action == "focus_app" && request.opt("bring_to_front") == true
        if (name != controlActions[action] || params.has("modifier")) return false
        if (params.has("modifiers")) {
            val mods = params.optJSONArray("modifiers")
            if (mods == null || mods.length() > 0) return false
        }
        if (name != "drag") {
            if (request.has("element") && request.nativeInteger("element") == null) return false
            if (params.has("element_index") && params.nativeInteger("element_index") == null) return false
            if (params.nativeInteger("element_index") != request.nativeInteger("element")) return false
            val xy = request.optJSONArray("coordinate")
            if (params.has("x") || params.has("y")) {
                if (xy == null || xy.length() != 2 || xy.opt(0) != params.opt("x") || xy.opt(1) != params.opt("y")) return false
            }
        }
        return when (name) {
            "click" -> {
                val button = params.optString("button", "left")
                button in allowedButtons &&
                    button == request.optString("button", "left") &&
                    (
                        params.nativeInteger("element_index") != null ||
                            params.nativeInteger("x") != null &&
                            params.nativeInteger("y") != null
                    )
            }
            "right_click", "double_click" ->
                params.nativeInteger("element_index") != null ||
                    params.nativeInteger("x") != null &&
                    params.nativeInteger("y") != null
            "scroll" -> {
                val direction = params.optString("direction", "down").lowercase()
                val reqDirection = request.optString("direction", "down").lowercase()
                val reqAmount = if (request.has("amount")) request.nativeInteger("amount") else null
                val amountOk =
                    when {
                        reqAmount != null ->
                            params.has("amount") &&
                                params.nativeInteger("amount") == reqAmount &&
                                reqAmount in 1L..10L
                        request.has("amount") -> false
                        else -> !params.has("amount") || params.nativeInteger("amount") == 1L
                    }
                direction == reqDirection && direction in allowedScrollDirections && amountOk
            }
            "drag" -> matchesDrag(params)
            "type_text" -> params.opt("text") is String && params.opt("text") == request.opt("text")
            "set_value" -> params.opt("value") is String && params.opt("value") == request.opt("value")
            "press_key" -> {
                val key = params.optString("key").lowercase()
                key.equals(request.optString("keys"), ignoreCase = true) && key in allowedKeys
            }
            else -> false
        }
    }

    private fun matchesDrag(params: JSONObject): Boolean {
        val fromEl = params.nativeInteger("from_element")
        val toEl = params.nativeInteger("to_element")
        val hasElements = params.has("from_element") || params.has("to_element")
        val hasReqElements = request.has("from_element") || request.has("to_element")
        if (hasReqElements && !hasElements) return false
        val fromX = params.nativeInteger("from_x")
        val fromY = params.nativeInteger("from_y")
        val toX = params.nativeInteger("to_x")
        val toY = params.nativeInteger("to_y")
        val hasAnyCoordKey =
            params.has("from_x") || params.has("from_y") || params.has("to_x") || params.has("to_y")
        // Reject mixed element + coordinate drag payloads so validated and executed targets cannot diverge.
        if (hasElements && hasAnyCoordKey) return false
        if (hasElements) {
            if (fromEl == null || toEl == null) return false
            if (fromEl != request.nativeInteger("from_element") || toEl != request.nativeInteger("to_element")) return false
        }
        if (hasAnyCoordKey) {
            if (fromX == null || fromY == null || toX == null || toY == null) return false
            val fromCoord = request.optJSONArray("from_coordinate")
            val toCoord = request.optJSONArray("to_coordinate")
            val fromOk =
                if (fromCoord != null) {
                    fromCoord.length() == 2 && fromCoord.opt(0) == params.opt("from_x") && fromCoord.opt(1) == params.opt("from_y")
                } else {
                    fromX == request.nativeInteger("from_x") && fromY == request.nativeInteger("from_y")
                }
            val toOk =
                if (toCoord != null) {
                    toCoord.length() == 2 && toCoord.opt(0) == params.opt("to_x") && toCoord.opt(1) == params.opt("to_y")
                } else {
                    toX == request.nativeInteger("to_x") && toY == request.nativeInteger("to_y")
                }
            if (!fromOk || !toOk) return false
        }
        return hasElements || hasAnyCoordKey
    }

    private fun refused() =
        deviceOutput(
            computerFailure("unavailable", "This phone cannot perform this request.").toString(),
            1,
            false,
        )

    private fun ok(data: String) = deviceOutput(data, 0, false)

    override suspend fun dispose() {
        closed = true
    }
}
