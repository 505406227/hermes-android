package app.hermes.android

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.math.BigDecimal
import java.util.Locale

/** Only the typed call crosses into the accessibility controller. No command text or shell is exposed. */
internal class PhoneComputerCall(
    val name: String,
    val args: JSONObject,
    val mode: String,
    val after: Boolean,
    val request: JSONObject,
    val batchStep: Boolean = false,
    val isPreRead: Boolean = false,
    val inBatch: Boolean = false,
    val deadline: PhoneComputerDeadline? = null,
) {
    override fun toString() = "PhoneComputerCall($name)"
}

internal fun computerFailure(
    code: String,
    message: String,
    detailCode: String = code,
) = JSONObject()
    .put("isError", true)
    .put("ok", false)
    .put("code", code)
    .put("message", message)
    .put("tree_markdown", "$detailCode: $message")

internal sealed interface PhoneComputerParseResult {
    data class Ready(
        val execution: PhoneExecution,
    ) : PhoneComputerParseResult

    data class Rejected(
        val code: String,
        val reason: String,
    ) : PhoneComputerParseResult
}

private val readerActions = setOf("capture", "list_apps", "list_windows", "focus_app")
private val knownUnsupportedActions = setOf("program", "host_call", "resume")
private val allowedRunStepsKeys = setOf("action", "steps", "mode", "capture_after", "delivery_mode")
private val allowedDeliveryModes = setOf("background", "foreground")
private val allowedStepKeys =
    setOf(
        "action",
        "element",
        "coordinate",
        "button",
        "modifiers",
        "from_element",
        "to_element",
        "from_coordinate",
        "to_coordinate",
        "direction",
        "amount",
        "text",
        "keys",
        "value",
        "seconds",
    )
private val indexKeys = setOf("element", "from_element", "to_element")
private const val MAX_BATCH_STEPS = 16
private const val MAX_BATCH_WAIT_SECONDS = 1.5
private val controlActions =
    mapOf(
        "click" to "click",
        "right_click" to "click",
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

private fun isValidWaitSeconds(
    args: JSONObject,
    maxSeconds: Double,
): Boolean {
    if (!args.has("seconds")) return true
    val raw = args.opt("seconds")
    if (raw !is Number) return false
    return if (raw is BigDecimal) {
        raw >= BigDecimal.ZERO && raw <= BigDecimal.valueOf(maxSeconds)
    } else {
        val secs = raw.toDouble()
        secs.isFinite() && java.lang.Double.compare(secs, 0.0) >= 0 && secs <= maxSeconds
    }
}

internal fun requestsRaiseWindow(request: JSONObject): Boolean =
    if (request.has("raise_window")) request.opt("raise_window") == true else request.opt("bring_to_front") == true

internal fun JSONObject.hasDragElements(): Boolean = has("from_element") || has("to_element") || has("from_token") || has("to_token")

internal fun JSONObject.hasDragCoordinates(): Boolean =
    has("from_x") || has("from_y") || has("to_x") || has("to_y") || has("from_coordinate") || has("to_coordinate")

private fun JSONObject.hasBothDragReferences(): Boolean =
    !(opt("from_token") as? String).isNullOrBlank() && !(opt("to_token") as? String).isNullOrBlank()

private fun JSONObject.strictOptionalString(
    key: String,
    default: String,
): String? = if (!has(key)) default else opt(key) as? String

private fun validateCommonArgsReason(
    action: String,
    args: JSONObject,
    isStep: Boolean,
    stepIndex: Int,
): String? {
    if (isStep) {
        if (action !in controlActions && action != "wait") {
            return if (action in knownUnsupportedActions) {
                "Unsupported computer_use action on this phone: $action."
            } else {
                "Invalid run_steps action."
            }
        }
        val keys = args.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k !in allowedStepKeys) return "Invalid run_steps step argument."
            if (stepIndex > 0 && k in indexKeys) return "Element index arguments are allowed only in the first run_steps step."
        }
    }
    if (args.has("mode") && args.opt("mode") !in views) return "Invalid mode for action $action."
    if (!isStep && args.opt("mode") == "vision" && indexKeys.any(args::has)) {
        return "Element index arguments are not allowed in vision mode."
    }
    if (args.has("capture_after") && args.opt("capture_after") !is Boolean) return "Invalid capture_after flag for action $action."
    if (args.has("raise_window") && (action != "focus_app" || args.opt("raise_window") !is Boolean)) {
        return "Invalid raise_window argument for action $action."
    }
    if (args.has("modifiers") && args.optJSONArray("modifiers")?.length() != 0) {
        return "Modifier keys are not supported for action $action."
    }
    if (args.has("delivery_mode") && args.opt("delivery_mode") !in allowedDeliveryModes) {
        return "Invalid delivery_mode for action $action."
    }
    if (!isStep && action == "set_value" && args.has("delivery_mode")) {
        return "delivery_mode is not supported for set_value."
    }
    if (action == "click" && args.strictOptionalString("button", "left") !in allowedButtons) {
        return "Invalid button for click: must be left or right."
    }
    if (action == "right_click" && args.has("button") && args.opt("button") != "right") {
        return "Invalid button for right_click: must be right."
    }
    if (action == "double_click" && args.has("button") && args.opt("button") != "left") {
        return "Invalid button for double_click: must be left."
    }
    if (action == "scroll") {
        if (args.has("direction") && (args.opt("direction") as? String)?.lowercase(Locale.ROOT) !in allowedScrollDirections) {
            return "Invalid scroll direction: must be up, down, left, or right."
        }
        if (args.has("amount")) {
            val amount = args.nativeInteger("amount") ?: return "Invalid scroll amount: must be an integer between 1 and 10."
            if (amount !in 1L..10L) return "Invalid scroll amount: must be an integer between 1 and 10."
        }
    }
    if (action == "wait") {
        if (args.has("app")) return "The app argument is not supported for wait."
        val limit = if (isStep) MAX_BATCH_WAIT_SECONDS else 30.0
        if (!isValidWaitSeconds(args, limit)) return "Invalid wait seconds: must be between 0 and $limit."
    }
    return null
}

internal fun parsePhoneComputerExecution(
    detail: String,
    valid: () -> Boolean,
    perform: suspend (PhoneComputerCall) -> JSONObject,
): PhoneComputerParseResult {
    fun denied() = PhoneComputerParseResult.Rejected(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, PHONE_OUTCOME_EXPLICIT_DENIED_REASON)

    fun invalid(reason: String) = PhoneComputerParseResult.Rejected(PHONE_OUTCOME_INVALID_CODE, reason)
    if (detail.length !in 2..16000) return denied()
    val args = computerObject(detail) ?: return denied()
    val action = args.opt("action") as? String ?: return denied()
    if (action in knownUnsupportedActions) {
        return invalid("Unsupported computer_use action on this phone: $action.")
    }
    if (action == "run_steps") {
        val topKeys = args.keys()
        while (topKeys.hasNext()) {
            val k = topKeys.next()
            if (k !in allowedRunStepsKeys) return invalid("Invalid run_steps argument.")
        }
        if (args.has("mode") && args.opt("mode") !in views) return invalid("Invalid mode for run_steps.")
        if (args.has("capture_after") && args.opt("capture_after") !is Boolean) return invalid("Invalid capture_after flag for run_steps.")
        if (args.has("delivery_mode") && args.opt("delivery_mode") !in allowedDeliveryModes) {
            return invalid("Invalid delivery_mode for run_steps.")
        }
        val batchDeliveryMode = args.opt("delivery_mode") as? String
        val steps = args.optJSONArray("steps") ?: return invalid("run_steps requires a steps array.")
        if (steps.length() !in 1..MAX_BATCH_STEPS) return invalid("run_steps requires between 1 and $MAX_BATCH_STEPS steps.")
        val expectedSteps = mutableListOf<JSONObject>()
        for (i in 0 until steps.length()) {
            val stepObj = steps.optJSONObject(i) ?: return invalid("Invalid run_steps step at index $i.")
            val stepAction = stepObj.opt("action") as? String ?: return invalid("Missing action in run_steps step $i.")
            validateCommonArgsReason(stepAction, stepObj, isStep = true, stepIndex = i)?.let {
                return invalid("Step $i: $it")
            }
            if (args.opt("mode") == "vision" && indexKeys.any(stepObj::has)) {
                return invalid("Step $i: element index arguments are not allowed in vision mode.")
            }
            if (stepAction != "wait") {
                expectedSteps +=
                    if (batchDeliveryMode != null && stepAction != "set_value") {
                        JSONObject(stepObj.toString()).put("delivery_mode", batchDeliveryMode)
                    } else {
                        stepObj
                    }
            }
        }
        if (expectedSteps.isEmpty() && args.opt("capture_after") == true) {
            return invalid("run_steps capture_after requires at least one non-wait step.")
        }
        if (args.opt("mode") == "vision" && expectedSteps.any { step -> indexKeys.any(step::has) }) {
            return invalid("Element index arguments are not allowed in vision mode.")
        }
        return PhoneComputerParseResult.Ready(PhoneComputerProtocol(action, args, expectedSteps, valid, perform))
    }
    if (action !in readerActions && action !in controlActions && action != "wait") return denied()
    validateCommonArgsReason(action, args, isStep = false, stepIndex = 0)?.let { return invalid(it) }
    val expectedSteps = if (action in controlActions) listOf(args) else emptyList()
    return PhoneComputerParseResult.Ready(PhoneComputerProtocol(action, args, expectedSteps, valid, perform))
}

internal fun phoneComputerExecution(
    detail: String,
    valid: () -> Boolean,
    perform: suspend (PhoneComputerCall) -> JSONObject,
): PhoneExecution? = (parsePhoneComputerExecution(detail, valid, perform) as? PhoneComputerParseResult.Ready)?.execution

private fun driverTools(): String {
    val tools = JSONArray()
    for (name in listOf("list_windows", "list_apps", "start_session", "end_session", "get_window_state", "bring_to_front") +
        controlActions.values.distinct()) {
        val fields = JSONObject()
        if (name in setOf("click", "double_click", "scroll", "set_value")) {
            fields.put("element_index", JSONObject().put("type", "integer"))
            fields.put("element_token", JSONObject().put("type", "string"))
        }
        if (name == "click") {
            fields.put("button", JSONObject().put("enum", JSONArray(allowedButtons.toList())))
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
        if (name == "type_text") {
            fields.put("literal", JSONObject().put("type", "boolean"))
        }
        if (name == "get_window_state") {
            fields.put("tree_format", JSONObject().put("enum", JSONArray().put("elements")))
            fields.put("include_screenshot", JSONObject().put("type", "boolean"))
        }
        if (name in controlActions.values && name != "set_value") {
            fields.put("delivery_mode", JSONObject().put("enum", JSONArray(allowedDeliveryModes.toList())))
        }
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
    private val expectedSteps: List<JSONObject>,
    private val valid: () -> Boolean,
    private val perform: suspend (PhoneComputerCall) -> JSONObject,
) : PhoneExecution {
    private val lock = Mutex()

    @Volatile private var closed = false

    @Volatile private var timedOut = false
    private var stepCursor = 0
    private var lastPreReadStep = -1
    private var batchStopped = false
    private var interruptedBatch: String? = null
    private var captured = false
    private var driver: String? = null
    private var listWindowsCount = 0
    private var broughtToFront = false

    // Each native device.exec has its own budget. Publish a timeout before releasing this
    // tool grant's lock, including when encoding the result crosses the deadline.
    private suspend fun withCommandLock(
        deadline: PhoneComputerDeadline,
        command: suspend (PhoneComputerDeadline) -> JSONObject,
    ): JSONObject {
        var acquired = false
        try {
            val result =
                withTimeoutOrNull(deadline.remainingMs()) {
                    lock.lock()
                    acquired = true
                    command(deadline)
                }
            currentCoroutineContext().ensureActive()
            if (!valid() || closed) throw SecurityException()
            if (result != null && deadline.remainingMs() > 0L) return result
            timedOut = true
            val error = deadline.failure()
            if (action == "run_steps") error.put("batch_stopped", true)
            return ok(error.toString())
        } finally {
            if (acquired) lock.unlock()
        }
    }

    override suspend fun execute(
        command: String,
        cwd: String?,
        input: String?,
        seconds: Int,
    ): JSONObject =
        withCommandLock(currentCoroutineContext()[PhoneComputerDeadline] ?: PhoneComputerDeadline(seconds)) { deadline ->
            if (!valid() || closed) throw SecurityException()
            if (deadline.remainingMs() == 0L) return@withCommandLock refused()
            if (command.length > 96_000 || input != null && input.length > 4096) return@withCommandLock refused()
            val line =
                command
                    .lineSequence()
                    .firstOrNull { it.startsWith("eval '") }
                    ?.removePrefix("eval '")
                    ?.replace("'\\''", "'")
            if (line == null) {
                // The upstream DeviceEnvironment initializes its working directory before discovery.
                return@withCommandLock if (command.startsWith("umask 077\n__hermes_snap_tmp=$(mktemp /tmp/hermes-snap-") &&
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
                return@withCommandLock ok(driverTools())
            }
            if (input == null && line.startsWith("cua-driver stop --socket ")) {
                val rest = line.removePrefix("cua-driver stop --socket ")
                val stopPath = rest.substringBefore(" ")
                val validStop =
                    socket.matches(stopPath) &&
                        (
                            rest == stopPath ||
                                rest == "$stopPath >/dev/null 2>&1; rm -f $stopPath.alive '$stopPath.log'"
                        )
                return@withCommandLock if (validStop) ok("") else refused()
            }
            if (input != null || !line.startsWith("touch ")) return@withCommandLock refused()
            val path = line.removePrefix("touch ").substringBefore(".alive; ")
            if (!socket.matches(path)) return@withCommandLock refused()
            val prefix = "touch $path.alive; cua-driver "
            if (line.startsWith(prefix + "status --socket $path >/dev/null 2>&1 || ")) return@withCommandLock ok("")
            if (!line.startsWith(prefix + "call ") || !line.endsWith(" --socket $path")) return@withCommandLock refused()
            val call = line.removePrefix(prefix + "call ").removeSuffix(" --socket $path")
            val name = call.substringBefore(" ")
            if (timedOut && name != "end_session") return@withCommandLock refused()
            val encoded = call.substringAfter(" ", "")
            if (encoded.length < 4 || !encoded.startsWith("'{") || !encoded.endsWith("}'")) return@withCommandLock refused()
            val payload = encoded.drop(1).dropLast(1).replace("'\"'\"'", "'")
            if ("'" in encoded.drop(1).dropLast(1).replace("'\"'\"'", "")) return@withCommandLock refused()
            val params = computerObject(payload) ?: return@withCommandLock refused()
            if (name != "bring_to_front" || params.has("session")) {
                val id = params.opt("session") as? String ?: return@withCommandLock refused()
                if (!sessionId.matches(id) || driver?.let { it != id } == true) return@withCommandLock refused()
                driver = id
            }
            if (name in controlActions.values || name == "get_window_state" || name == "get_desktop_state") {
                interruptedBatch?.let { return@withCommandLock ok(it) }
            }
            val matchedStep: JSONObject
            var isPreReadCall = false
            when (name) {
                "start_session", "end_session", "set_config" -> return@withCommandLock ok("""{"ok":true}""")
                "get_config" -> return@withCommandLock ok("""{"capture_scope":"window"}""")
                "list_apps", "list_windows" -> {
                    if (
                        action == "wait" ||
                        action == "run_steps" ||
                        (listWindowsCount >= 2 && name == "list_windows") ||
                        action !in readerActions
                    ) {
                        return@withCommandLock refused()
                    }
                    if (name == "list_windows") listWindowsCount++
                    if (name == "list_apps" && action != "list_apps" && request.optString("app").isBlank()) return@withCommandLock refused()
                    matchedStep = request
                }
                "get_window_state", "get_desktop_state" -> {
                    val isCapture =
                        (name != "get_desktop_state" || request.optString("mode", "som") == "vision") &&
                            (
                                action == "capture" ||
                                    (
                                        request.opt("capture_after") == true &&
                                            (
                                                (action != "run_steps" && stepCursor > 0) ||
                                                    (
                                                        action == "run_steps" &&
                                                            (stepCursor == expectedSteps.size || batchStopped && stepCursor > 0)
                                                    )
                                            )
                                    )
                            )
                    val isPreRead =
                        name == "get_window_state" &&
                            (action in controlActions || action == "run_steps") &&
                            !batchStopped &&
                            stepCursor < expectedSteps.size &&
                            lastPreReadStep != stepCursor &&
                            supportsPreRead(expectedSteps[stepCursor])
                    if (isCapture && !captured) {
                        captured = true
                        matchedStep = request
                    } else if (isPreRead) {
                        lastPreReadStep = stepCursor
                        isPreReadCall = true
                        matchedStep = expectedSteps[stepCursor]
                    } else {
                        return@withCommandLock refused()
                    }
                }
                else -> {
                    if (name == "bring_to_front") {
                        if (
                            stepCursor == 0 &&
                            action == "focus_app" &&
                            requestsRaiseWindow(request)
                        ) {
                            matchedStep = request
                            stepCursor = expectedSteps.size + 1
                            broughtToFront = true
                        } else if (
                            !batchStopped &&
                            stepCursor == 0 &&
                            lastPreReadStep < 0 &&
                            action in controlActions &&
                            request.opt("bring_to_front") == true &&
                            request.opt("delivery_mode") == "foreground" &&
                            !broughtToFront
                        ) {
                            matchedStep = request
                            broughtToFront = true
                        } else {
                            if (action == "run_steps" || lastPreReadStep >= 0) batchStopped = true
                            return@withCommandLock refused()
                        }
                    } else {
                        if (batchStopped || stepCursor >= expectedSteps.size) return@withCommandLock refused()
                        val expected = expectedSteps[stepCursor]
                        if (!matchesStep(expected, name, params)) {
                            if (action == "run_steps" || lastPreReadStep == stepCursor) batchStopped = true
                            return@withCommandLock refused()
                        }
                        matchedStep = expected
                        stepCursor++
                    }
                }
            }
            // A pair of indices alone cannot identify two elements in the current view.
            // Consume the matched step, but do not read the screen, perform a gesture or continue the batch.
            if (name == "drag" && params.hasDragElements() && !params.hasBothDragReferences()) {
                batchStopped = true
                val failure = computerFailure("stale_element", "The driver did not supply both drag references.")
                return@withCommandLock ok(failure.toString())
            }
            val mutating = name !in setOf("list_apps", "list_windows", "get_window_state", "get_desktop_state")
            val sealsSubsequentWrites =
                isPreReadCall || (name == "bring_to_front" && action in controlActions) || (action == "run_steps" && mutating)
            val isFollowUp = action == "run_steps" && mutating && stepCursor > 1
            val mode =
                when {
                    name == "get_desktop_state" -> "vision"
                    else -> request.optString("mode", "som")
                }
            var stepSucceeded = false
            val result =
                try {
                    perform(
                        PhoneComputerCall(
                            name,
                            params,
                            mode,
                            !isPreReadCall && stepCursor > 0 && captured,
                            matchedStep,
                            batchStep = isFollowUp,
                            isPreRead = isPreReadCall,
                            inBatch = action == "run_steps",
                            deadline = deadline,
                        ),
                    ).also {
                        val effect = it.opt("effect") as? String
                        stepSucceeded =
                            !it.optBoolean("isError") &&
                            it.opt("ok") != false &&
                            effect != "suspected_noop" &&
                            effect != "unverifiable"
                    }
                } finally {
                    if (sealsSubsequentWrites && !stepSucceeded) batchStopped = true
                }
            if (!valid() || closed) throw SecurityException()
            val data = result.toString()
            if (data.length > 1_048_576 || data.toByteArray().size > 1_048_576) {
                if (sealsSubsequentWrites) batchStopped = true
                return@withCommandLock refused()
            }
            if (action == "run_steps" && result.opt("batch_stopped") == true && result.opt("code") == "paused_by_user") {
                interruptedBatch = data
            }
            ok(data)
        }

    private fun supportsPreRead(step: JSONObject): Boolean =
        when (step.opt("action") as? String) {
            "set_value" -> step.nativeInteger("element") != null
            "click", "right_click", "double_click", "scroll" ->
                step.strictOptionalString("delivery_mode", "background") == "foreground" &&
                    step.nativeInteger("element") != null
            "drag" ->
                step.strictOptionalString("delivery_mode", "background") == "foreground" &&
                    step.nativeInteger("from_element") != null &&
                    step.nativeInteger("to_element") != null
            else -> false
        }

    private fun matchesStep(
        targetReq: JSONObject,
        name: String,
        params: JSONObject,
    ): Boolean {
        val targetAction = targetReq.opt("action") as? String ?: return false
        if (name != controlActions[targetAction] || params.has("modifier")) return false
        if (params.has("modifiers")) {
            val mods = params.optJSONArray("modifiers")
            if (mods == null || mods.length() > 0) return false
        }
        if (name == "set_value") {
            if (params.has("delivery_mode")) return false
        } else {
            val reqDelivery = targetReq.strictOptionalString("delivery_mode", "background") ?: return false
            val paramDelivery = params.strictOptionalString("delivery_mode", "background") ?: return false
            if (reqDelivery !in allowedDeliveryModes || paramDelivery !in allowedDeliveryModes || reqDelivery != paramDelivery) {
                return false
            }
        }
        if (name != "drag") {
            if (targetReq.has("element") && targetReq.nativeInteger("element") == null) return false
            if (params.has("element_index") && params.nativeInteger("element_index") == null) return false
            if (params.nativeInteger("element_index") != targetReq.nativeInteger("element")) return false
            val xy = targetReq.optJSONArray("coordinate")
            if (params.has("x") || params.has("y")) {
                if (xy == null || xy.length() != 2 || xy.opt(0) != params.opt("x") || xy.opt(1) != params.opt("y")) return false
            }
        }
        return when (name) {
            "click" -> {
                val button = params.strictOptionalString("button", "left") ?: return false
                val reqButton =
                    if (targetAction == "right_click") {
                        "right"
                    } else {
                        targetReq.strictOptionalString("button", "left") ?: return false
                    }
                button in allowedButtons &&
                    button == reqButton &&
                    (
                        params.nativeInteger("element_index") != null ||
                            params.nativeInteger("x") != null &&
                            params.nativeInteger("y") != null
                    )
            }
            "double_click" -> {
                val button = params.strictOptionalString("button", "left") ?: return false
                button == "left" &&
                    (
                        params.nativeInteger("element_index") != null ||
                            params.nativeInteger("x") != null &&
                            params.nativeInteger("y") != null
                    )
            }
            "scroll" -> {
                val direction = params.strictOptionalString("direction", "down")?.lowercase(Locale.ROOT) ?: return false
                val reqDirection = targetReq.strictOptionalString("direction", "down")?.lowercase(Locale.ROOT) ?: return false
                val reqAmount = if (targetReq.has("amount")) targetReq.nativeInteger("amount") else null
                val amountOk =
                    when {
                        reqAmount != null ->
                            params.has("amount") &&
                                params.nativeInteger("amount") == reqAmount &&
                                reqAmount in 1L..10L
                        targetReq.has("amount") -> false
                        else -> !params.has("amount") || params.nativeInteger("amount") in setOf(1L, 3L)
                    }
                direction == reqDirection && direction in allowedScrollDirections && amountOk
            }
            "drag" -> matchesDrag(targetReq, params)
            "type_text" -> params.opt("text") is String && params.opt("text") == targetReq.opt("text")
            "set_value" -> params.opt("value") is String && params.opt("value") == targetReq.opt("value")
            "press_key" -> {
                val key = params.optString("key").lowercase(Locale.ROOT)
                key.equals(targetReq.optString("keys"), ignoreCase = true) && key in allowedKeys
            }
            else -> false
        }
    }

    private fun matchesDrag(
        targetReq: JSONObject,
        params: JSONObject,
    ): Boolean {
        val fromEl = params.nativeInteger("from_element")
        val toEl = params.nativeInteger("to_element")
        val hasElements = params.hasDragElements()
        if (targetReq.hasDragElements() != hasElements) return false
        val fromX = params.nativeInteger("from_x")
        val fromY = params.nativeInteger("from_y")
        val toX = params.nativeInteger("to_x")
        val toY = params.nativeInteger("to_y")
        val hasAnyCoordKey = params.hasDragCoordinates()
        // Reject mixed element + coordinate drag payloads so validated and executed targets cannot diverge.
        if (hasElements && (hasAnyCoordKey || targetReq.hasDragCoordinates())) return false
        if (hasElements) {
            if (fromEl == null || toEl == null) return false
            if (fromEl != targetReq.nativeInteger("from_element") || toEl != targetReq.nativeInteger("to_element")) return false
        }
        if (hasAnyCoordKey) {
            if (fromX == null || fromY == null || toX == null || toY == null) return false
            val fromCoord = targetReq.optJSONArray("from_coordinate")
            val toCoord = targetReq.optJSONArray("to_coordinate")
            val fromOk =
                if (fromCoord != null) {
                    fromCoord.length() == 2 && fromCoord.opt(0) == params.opt("from_x") && fromCoord.opt(1) == params.opt("from_y")
                } else {
                    fromX == targetReq.nativeInteger("from_x") && fromY == targetReq.nativeInteger("from_y")
                }
            val toOk =
                if (toCoord != null) {
                    toCoord.length() == 2 && toCoord.opt(0) == params.opt("to_x") && toCoord.opt(1) == params.opt("to_y")
                } else {
                    toX == targetReq.nativeInteger("to_x") && toY == targetReq.nativeInteger("to_y")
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
