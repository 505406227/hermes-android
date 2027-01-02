package app.hermes.android

import android.content.Context
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** "user" is a routing instruction, not evidence of the type of device that answered. */
enum class ToolDevice(
    val zh: String,
    val en: String,
    private val ar: String,
    private val mixedZh: String,
    private val mixedEn: String,
    private val mixedAr: String,
) {
    Phone("这台手机", "This phone", "هذا الهاتف", "含手机操作", "Includes this phone", "يشمل هذا الهاتف"),
    User("用户设备", "Your device", "جهازك", "含设备操作", "Includes your device", "يشمل جهازك"),
    ;

    internal fun label(
        context: Context,
        locale: HermesLocale,
        mixed: Boolean = false,
    ): String {
        val resId =
            when (this) {
                Phone -> if (mixed) R.string.sys_misc_tool_device_phone_mixed else R.string.sys_misc_tool_device_phone
                User -> if (mixed) R.string.sys_misc_tool_device_user_mixed else R.string.sys_misc_tool_device_user
            }
        return context.forHermesLocale(locale).resources.getString(resId)
    }

    internal fun label(
        locale: HermesLocale,
        mixed: Boolean = false,
    ): String =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> if (mixed) mixedZh else zh
            HermesLocale.AR -> if (mixed) mixedAr else ar
            else -> if (mixed) mixedEn else en
        }
}

/** Only these built-in tools define device=user. A plugin may use the same argument for something unrelated. */
enum class ToolRoute(
    val wireName: String,
    val device: ToolDevice = ToolDevice.User,
) {
    Terminal("terminal"),
    ReadFile("read_file"),
    WriteFile("write_file"),
    Patch("patch"),
    SearchFiles("search_files"),
    ComputerUse("computer_use"),
    ;

    companion object {
        fun forTool(name: String) = entries.firstOrNull { it.wireName == name }

        fun verified(
            name: String?,
            device: ToolDevice?,
        ) = name?.let(::forTool)?.takeIf { it.device == device }
    }
}

private fun usableArguments(input: Any?): Any? =
    when (input) {
        null, JSONObject.NULL -> null
        is JSONObject -> input.takeIf { it.length() > 0 }
        is String -> input.trim().takeUnless { it.isEmpty() || it == "null" || it == "{}" }
        else -> null
    }

internal fun JSONObject.toolArguments(): Any? =
    usableArguments(opt("args")) ?: usableArguments(opt("args_text"))
        ?: usableArguments(opt("arguments")) ?: usableArguments(opt("input"))

internal fun deviceFromArguments(
    name: String,
    input: Any?,
): ToolDevice? {
    val route = ToolRoute.forTool(name) ?: return null
    val args =
        when (input) {
            is JSONObject -> input
            is String ->
                input
                    .trim()
                    .takeIf { it.startsWith('{') && it.endsWith('}') }
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
            else -> null
        }
    return route.device.takeIf { args?.opt("device") == "user" }
}

internal fun JSONObject.toolDevice(
    name: String = clean("name").ifBlank { clean("tool_name") },
    fromPreview: Boolean = false,
): ToolDevice? {
    if (fromPreview) {
        ToolRoute.forTool(name)?.takeIf { it.name == opt("mo_route") }?.let { return it.device }
    }
    return deviceFromArguments(name, toolArguments())
}

internal fun JSONObject.historyToolDevices(fromPreview: Boolean = false): Map<String, ToolRoute> =
    buildMap {
        val calls = optJSONArray("tool_calls") ?: return@buildMap
        val seen = mutableSetOf<String>()
        for (i in 0 until calls.length()) {
            val call = calls.optJSONObject(i) ?: continue
            val id = call.clean("id").ifBlank { call.clean("call_id") }
            if (id.isBlank()) continue
            if (!seen.add(id)) {
                remove(id)
                continue
            }
            val function = call.optJSONObject("function") ?: call
            val name = function.clean("name")
            val route = ToolRoute.verified(name, function.toolDevice(name, fromPreview)) ?: continue
            put(id, route)
        }
    }

internal data class ToolTarget(
    val id: String,
    val name: String,
    val device: ToolDevice?,
    val row: Long? = null,
    val turn: String? = null,
)

internal fun Part.Tool.target() = ToolTarget(callId, name, device, serverMessageId, deviceTurn)

private const val RECEIPTS = "phone_tool_receipts"
private val receiptRevision = mutableIntStateOf(0)
private const val AMBIGUOUS_RECEIPT = "?"

// The only persistent values are digests. A call id alone can recur on a different device.
internal fun phoneTurn(
    epoch: String,
    admission: String,
    generation: Long?,
): String? =
    if (epoch.isBlank() || admission.isBlank() || generation == null || generation < 0) {
        null
    } else {
        phoneTextDigest("$epoch\u0000$admission\u0000$generation")
    }

private fun PhoneCallScope.proof() = phoneTurn(epoch, run.id, run.generation)

private fun receiptKey(
    owner: String,
    profile: String,
    sid: String,
    id: String,
    name: String,
    turn: String,
) = phoneTextDigest("$owner\u0000$profile\u0000$sid\u0000$id\u0000$name\u0000$turn")

private fun rowKey(
    owner: String,
    profile: String,
    sid: String,
    row: Long,
) = phoneTextDigest("$owner\u0000$profile\u0000$sid\u0000row\u0000$row")

private class ActiveCall(
    val turn: String,
    var count: Int = 0,
)

private val activeReceipts = mutableMapOf<String, ActiveCall>()

@Synchronized
internal fun phoneReceipts(context: Context): Map<String, String> =
    buildMap {
        for ((key, value) in context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE).all) {
            if (key != "keys" && value is String && value != AMBIGUOUS_RECEIPT) put(key, value)
        }
        activeReceipts.forEach { (key, call) -> put(key, call.turn) }
    }

internal fun Map<String, String>.phoneHandled(
    owner: String,
    profile: String,
    sid: String,
    target: ToolTarget,
): Boolean {
    val turn = target.turn ?: target.row?.takeIf { it > 0 }?.let { get(rowKey(owner, profile, sid, it)) } ?: return false
    return get(receiptKey(owner, profile, sid, target.id, target.name, turn)) == turn
}

@Synchronized
internal fun phoneToolExecution(
    context: Context,
    owner: String,
    profile: String,
    scope: PhoneCallScope,
    call: String,
    name: String,
): (Boolean) -> Unit {
    if (call.isBlank() ||
        scope.session.isBlank() ||
        owner.isBlank() ||
        profile.isBlank() ||
        ToolRoute.forTool(name) == null
    ) {
        return {}
    }
    val turn = scope.proof() ?: return {}
    val key = receiptKey(owner, profile, scope.session, call, name, turn)
    activeReceipts.getOrPut(key) { ActiveCall(turn) }.count++
    receiptRevision.intValue++
    return { completed -> endPhoneTool(context, key, turn, completed) }
}

@Synchronized
private fun endPhoneTool(
    context: Context,
    key: String,
    turn: String,
    completed: Boolean,
) {
    val active = activeReceipts[key] ?: return
    if (--active.count == 0) activeReceipts.remove(key)
    if (completed) saveReceipts(context, listOf(key), turn)
    receiptRevision.intValue++
}

// Only bind history to the row ids returned by the authoritative completion of that turn.
// Without this evidence an old result stays "Your device", even for a known call id.
@Synchronized
internal fun phoneResultRows(
    context: Context,
    owner: String,
    profile: String,
    scope: PhoneCallScope,
    rows: List<Long>,
) {
    if (rows.isEmpty()) return
    val turn = scope.proof() ?: return
    val saved = context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE)
    if (!saved.all.containsValue(turn)) return
    val keys =
        rows
            .asSequence()
            .filter { it > 0 }
            .distinct()
            .take(1024)
            .map { rowKey(owner, profile, scope.session, it) }
            .toList()
    saveReceipts(context, keys, turn)
    receiptRevision.intValue++
}

private fun saveReceipts(
    context: Context,
    added: List<String>,
    turn: String,
) {
    val prefs = context.getSharedPreferences(RECEIPTS, Context.MODE_PRIVATE)
    val keys =
        prefs
            .getString("keys", null)
            .orEmpty()
            .split(' ')
            .filter(String::isNotEmpty)
    val save = prefs.edit()
    val next = (keys - added.toSet()) + added
    for (key in added) {
        val previous = prefs.getString(key, null)
        save.putString(key, if (previous == null || previous == turn) turn else AMBIGUOUS_RECEIPT)
    }
    next.dropLast(2048).forEach { save.remove(it) }
    save.putString("keys", next.takeLast(2048).joinToString(" ")).apply()
}

internal data class ToolCoverage(
    val device: ToolDevice,
    val mixed: Boolean,
)

internal class ToolLocations(
    private val embedded: Boolean = false,
    private val claimed: (ToolTarget) -> Boolean = { false },
) {
    fun resolve(target: ToolTarget): ToolDevice? =
        when {
            target.device != null &&
                ToolRoute.forTool(target.name)?.device == target.device &&
                target.id.isNotBlank() &&
                claimed(target) -> ToolDevice.Phone
            target.device != null -> target.device
            embedded && target.name in embeddedTools -> ToolDevice.Phone
            else -> null
        }

    fun summary(targets: List<ToolTarget>): ToolCoverage? {
        val seen = targets.mapTo(mutableSetOf(), ::resolve)
        val device =
            when {
                ToolDevice.Phone in seen -> ToolDevice.Phone
                ToolDevice.User in seen -> ToolDevice.User
                else -> return null
            }
        return ToolCoverage(device, mixed = seen.size > 1)
    }

    private companion object {
        val embeddedTools =
            setOf(
                "terminal",
                "read_file",
                "write_file",
                "search_files",
                "patch",
                "session_search",
                "memory",
                "skill_view",
                "phone_feed",
                "phone_office",
                "phone_folder",
            )
    }
}

internal val LocalToolLocations = compositionLocalOf { ToolLocations() }

/** A reused id cannot prove which occurrence the local phone handled. */
internal fun repeatedToolCalls(parts: Sequence<Part.Tool>): Set<Pair<String, String>> {
    val seen = mutableSetOf<Pair<String, String>>()
    return buildSet {
        parts.forEach { tool ->
            if (tool.callId.isNotBlank()) {
                val call = tool.callId to tool.name
                if (!seen.add(call)) add(call)
            }
        }
    }
}

@Composable
internal fun rememberToolLocations(
    account: DashboardAccount?,
    profile: String?,
    stored: String?,
    live: String?,
    history: List<SubagentTimelineMessage>,
    liveParts: List<Part>,
): ToolLocations {
    if (account == null) return remember { ToolLocations() }
    val context = LocalContext.current.applicationContext
    val keys =
        remember(context, receiptRevision.intValue) {
            phoneReceipts(context)
        }
    val liveTools =
        if (keys.isEmpty()) {
            emptyList()
        } else {
            liveParts.mapNotNull {
                if (it is Part.Tool) it.callId to it.name else null
            }
        }
    val repeated =
        remember(history, liveTools, keys.isEmpty()) {
            if (keys.isEmpty()) {
                emptySet()
            } else {
                repeatedToolCalls(
                    (history.asSequence().flatMap { it.message.parts.asSequence() } + liveParts.asSequence())
                        .filterIsInstance<Part.Tool>(),
                )
            }
        }
    return remember(account, profile, stored, live, keys, repeated) {
        val sessions = listOfNotNull(stored, live).filter(String::isNotBlank).distinct()
        val owner = account.storage.identity
        val cache = mutableMapOf<ToolTarget, Boolean>()
        ToolLocations(account.api.phone != null) { target ->
            profile != null &&
                (target.id to target.name) !in repeated &&
                keys.isNotEmpty() &&
                cache.getOrPut(target) {
                    sessions.any { keys.phoneHandled(owner, profile, it, target) }
                }
        }
    }
}

internal fun toolHeaderDescription(
    context: Context,
    locale: HermesLocale,
    name: String,
    target: ToolDevice?,
    state: String,
): String {
    val resources = context.forHermesLocale(locale).resources
    val label = locale.isolateTitle(name)
    return if (target != null) {
        resources.getString(R.string.sys_misc_tool_header_with_device, label, target.label(context, locale), state)
    } else {
        resources.getString(R.string.sys_misc_tool_header_without_device, label, state)
    }
}

internal fun toolHeaderDescription(
    locale: HermesLocale,
    name: String,
    target: ToolDevice?,
    state: String,
): String {
    val label = locale.isolateTitle(name)
    val device = target?.label(locale)
    return when (locale) {
        HermesLocale.ZH_CN, HermesLocale.SYSTEM -> listOfNotNull("工具 $label", device, state).joinToString("，")
        HermesLocale.AR -> listOfNotNull(label, device, state).joinToString("، ")
        else -> listOfNotNull(label, device, state).joinToString(", ")
    }
}

@Composable
internal fun DeviceBadge(
    p: Palette,
    device: ToolDevice?,
    mixed: Boolean = false,
    locale: HermesLocale = LocalHermesLocale.current,
) {
    if (device == null) return
    val text = device.label(LocalContext.current, locale, mixed)
    Box(
        modifier =
            Modifier
                .border(0.8.dp, p.ink2.copy(alpha = 0.32f), CircleShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            // Use the same content width for painting and accessibility's reconstructed paragraph.
            modifier = Modifier.width(IntrinsicSize.Max),
            color = p.ink2,
            style = MaterialTheme.typography.labelSmall,
            softWrap = false,
            maxLines = 1,
        )
    }
}

/** Each item gets a whole line to measure. Wrap a badge intact rather than squeezing it into the title's remainder. */
@Composable
internal fun ToolLabels(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(content = content, modifier = modifier) { items, constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = 6.dp.roundToPx()
        val rowGap = 3.dp.roundToPx()
        val places = items.map { it.measure(free) }
        val xs = IntArray(places.size)
        val ys = IntArray(places.size)
        var top = 0
        var widest = 0
        var first = 0
        while (first < places.size) {
            var end = first
            var width = 0
            var height = 0
            while (end < places.size) {
                val item = places[end]
                val left = if (end == first) 0 else width + gap
                if (end > first && left + item.width > free.maxWidth) break
                xs[end] = left
                width = left + item.width
                height = maxOf(height, item.height)
                end++
            }
            if (first > 0) top += rowGap
            for (i in first until end) ys[i] = top + (height - places[i].height) / 2
            widest = maxOf(widest, width)
            top += height
            first = end
        }
        layout(constraints.constrainWidth(widest), constraints.constrainHeight(top)) {
            places.forEachIndexed { i, item -> item.placeRelative(xs[i], ys[i]) }
        }
    }
}
