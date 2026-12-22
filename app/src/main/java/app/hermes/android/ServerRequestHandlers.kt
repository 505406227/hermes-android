package app.hermes.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal const val SERVER_REQUEST_NOT_SHOWN_CODE = 4404
internal const val SERVER_REQUEST_DECLINED_CODE = 4403
private const val MAX_PENDING_SERVER_REQUESTS = 32
private const val MAX_SERVER_REQUEST_TEXT_LEN = 2000

internal val INTERACTIVE_SERVER_REQUEST_METHODS: Set<String> =
    setOf(
        "sudo",
        "secret",
        "vault.unlock_prompt",
        "vault.save_login",
        "vault.code",
        "connection.request",
        "setup_beat",
        "theme.pick",
        "tour",
        "tip.show",
        "voice.live.grant",
        "display.install.sudo",
    )

internal data class ServerRequestOption(
    val id: String,
    val label: String,
    val description: String = "",
)

internal data class ServerTourStep(
    val title: String,
    val text: String,
    val surface: String? = null,
)

/**
 * Typed representation of interactive server-initiated JSON-RPC requests routed from
 * [NativeGatewaySocket]. Never retains or prints user secrets in [toString].
 */
internal sealed interface ServerRequestPrompt {
    val requestId: Any
    val requestIdKey: String
    val method: String
    val profile: String
    val accountIdentity: String?
    val connectionGeneration: Long
    val sessionId: String?
    val receivedAtMs: Long
    val expiresAtMs: Long?

    data class Sudo(
        override val requestId: Any,
        override val requestIdKey: String,
        override val method: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val command: String,
        val profileKey: String? = null,
        val isDisplayInstall: Boolean = false,
    ) : ServerRequestPrompt {
        override fun toString(): String = "ServerRequestPrompt.Sudo(id=$requestIdKey, displayInstall=$isDisplayInstall)"
    }

    data class Secret(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val envVar: String,
        val promptText: String,
        val description: String = "",
    ) : ServerRequestPrompt {
        override val method: String = "secret"

        override fun toString(): String = "ServerRequestPrompt.Secret(id=$requestIdKey, envVar=$envVar)"
    }

    data class VaultUnlock(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val backend: String,
        val displayName: String,
    ) : ServerRequestPrompt {
        override val method: String = "vault.unlock_prompt"

        override fun toString(): String = "ServerRequestPrompt.VaultUnlock(id=$requestIdKey, backend=$backend)"
    }

    data class VaultSaveLogin(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val origin: String,
        val site: String,
    ) : ServerRequestPrompt {
        override val method: String = "vault.save_login"

        override fun toString(): String = "ServerRequestPrompt.VaultSaveLogin(id=$requestIdKey, site=$site)"
    }

    data class VaultCode(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val site: String?,
        val hint: String?,
    ) : ServerRequestPrompt {
        override val method: String = "vault.code"

        override fun toString(): String = "ServerRequestPrompt.VaultCode(id=$requestIdKey, site=$site)"
    }

    data class ConnectionRequest(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val connectorId: String,
        val connectorName: String,
        val provider: String,
        val scopes: List<String>,
        val reason: String,
    ) : ServerRequestPrompt {
        override val method: String = "connection.request"

        override fun toString(): String = "ServerRequestPrompt.ConnectionRequest(id=$requestIdKey, connector=$connectorId)"
    }

    data class SetupBeat(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val beat: String,
        val question: String,
        val options: List<ServerRequestOption>,
        val allowFreeText: Boolean,
    ) : ServerRequestPrompt {
        override val method: String = "setup_beat"
    }

    data class ThemePick(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val currentTheme: String?,
        val currentAccent: String?,
        val options: List<ServerRequestOption>,
        val accents: List<String>,
    ) : ServerRequestPrompt {
        override val method: String = "theme.pick"
    }

    data class Tour(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val action: String,
        val title: String,
        val text: String,
        val steps: List<ServerTourStep>,
        val initialStepIndex: Int,
    ) : ServerRequestPrompt {
        override val method: String = "tour"
    }

    data class TipShow(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val tipId: String,
        val title: String,
        val body: String,
        val actionLabel: String?,
        val dismissLabel: String,
    ) : ServerRequestPrompt {
        override val method: String = "tip.show"
    }

    data class VoiceLiveGrant(
        override val requestId: Any,
        override val requestIdKey: String,
        override val profile: String,
        override val accountIdentity: String?,
        override val connectionGeneration: Long,
        override val sessionId: String?,
        override val receivedAtMs: Long,
        override val expiresAtMs: Long?,
        val engine: String,
        val reason: String,
        val capabilities: List<String>,
    ) : ServerRequestPrompt {
        override val method: String = "voice.live.grant"
    }
}

internal sealed interface ServerRequestReply {
    data class Result(
        val payload: JSONObject,
    ) : ServerRequestReply {
        override fun toString(): String = "ServerRequestReply.Result(redacted)"
    }

    data class Error(
        val code: Int,
        val message: String,
        val reason: String? = null,
        val method: String? = null,
    ) : ServerRequestReply

    companion object {
        fun value(value: String): Result = Result(JSONObject().put("value", value))

        fun cancelledValue(): Result = value("")

        fun saveLogin(
            identifier: String,
            password: String,
        ): Result =
            value(
                JSONObject()
                    .put("identifier", identifier)
                    .put("password", password)
                    .toString(),
            )

        fun connectionDecision(
            approved: Boolean,
            reason: String? = null,
        ): Result =
            Result(
                JSONObject()
                    .put("approved", approved)
                    .put("value", if (approved) "allow" else "")
                    .apply {
                        val cleanReason = reason?.trim()?.take(500)
                        if (!approved && !cleanReason.isNullOrEmpty()) put("reason", cleanReason)
                    },
            )

        fun setupBeatAnswer(
            selectedId: String? = null,
            said: String? = null,
            skipped: Boolean = false,
        ): Result =
            Result(
                JSONObject().apply {
                    val cleanSaid = said?.trim()?.takeIf(String::isNotEmpty)
                    val cleanSelected = selectedId?.trim()?.takeIf(String::isNotEmpty)
                    if (skipped) {
                        put("answer", JSONObject.NULL)
                        put("wrote_instead", false)
                    } else if (cleanSaid != null) {
                        put("said", cleanSaid)
                        put("wrote_instead", true)
                    } else if (cleanSelected != null) {
                        put("answer", JSONObject().put("id", cleanSelected).put("selected", cleanSelected))
                        put("wrote_instead", false)
                    } else {
                        put("answer", JSONObject.NULL)
                        put("wrote_instead", false)
                    }
                },
            )

        fun themePick(
            theme: String?,
            accent: String?,
            cancelled: Boolean = false,
        ): Result =
            Result(
                JSONObject().apply {
                    if (cancelled || (theme.isNullOrBlank() && accent.isNullOrBlank())) {
                        put("picked", JSONObject.NULL)
                        put("cancelled", true)
                    } else {
                        val values =
                            JSONObject().apply {
                                if (!theme.isNullOrBlank()) put("theme", theme)
                                if (!accent.isNullOrBlank()) put("accent", accent)
                            }
                        put("picked", values)
                        put("cancelled", false)
                    }
                },
            )

        fun voiceLiveGrant(granted: Boolean): Result =
            Result(
                JSONObject()
                    .put("granted", granted)
                    .put("approved", granted)
                    .put("value", if (granted) "granted" else ""),
            )

        fun notShown(
            method: String? = null,
            message: String = "Server request cannot be shown on this client",
        ): Error = Error(SERVER_REQUEST_NOT_SHOWN_CODE, message, reason = "not_shown", method = method)
    }
}

/**
 * Extracts a JSON-RPC 2.0 request `id` (String or Number). Returns `null` for notifications
 * (frames without `id` or with null/malformed `id`).
 */
internal fun extractJsonRpcRequestId(frame: JSONObject): Any? {
    if (!frame.has("id") || frame.isNull("id")) return null
    return when (val raw = frame.opt("id")) {
        is String ->
            raw.takeIf { it.isNotEmpty() && it.length <= 128 && it.none(Char::isISOControl) }
        is Int -> raw.toLong()
        is Long -> raw
        is Number -> {
            val d = raw.toDouble()
            if (d.isFinite() && d % 1.0 == 0.0) d.toLong() else null
        }
        else -> null
    }
}

internal fun jsonRpcRequestIdKey(id: Any): String =
    when (id) {
        is String -> "s:$id"
        is Number -> "n:${id.toLong()}"
        else -> "u:$id"
    }

internal fun buildJsonRpcResultFrame(
    id: Any,
    result: JSONObject,
): JSONObject =
    JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("result", result)

internal fun buildJsonRpcNotShownErrorFrame(
    id: Any,
    method: String? = null,
    message: String = "Server request not shown on Android client",
): JSONObject = buildJsonRpcErrorFrame(id, SERVER_REQUEST_NOT_SHOWN_CODE, message, reason = "not_shown", method = method)

internal fun buildJsonRpcErrorFrame(
    id: Any,
    code: Int,
    message: String,
    reason: String? = null,
    method: String? = null,
): JSONObject {
    val error = JSONObject().put("code", code).put("message", message)
    if (!reason.isNullOrBlank() || !method.isNullOrBlank()) {
        val data = JSONObject()
        if (!reason.isNullOrBlank()) data.put("reason", reason)
        if (!method.isNullOrBlank()) data.put("method", method)
        error.put("data", data)
    }
    return JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("error", error)
}

internal fun parseServerRequestPrompt(
    method: String,
    requestId: Any,
    params: JSONObject,
    profile: String,
    accountIdentity: String?,
    connectionGeneration: Long,
    nowMs: Long = System.currentTimeMillis(),
): ServerRequestPrompt? {
    if (method !in INTERACTIVE_SERVER_REQUEST_METHODS) return null
    val declaredProfile = (params.opt("profile") as? String)?.trim()?.takeIf(String::isNotEmpty)
    if (declaredProfile != null && declaredProfile != profile) return null
    val key = jsonRpcRequestIdKey(requestId)
    val sessionId = (params.opt("session_id") as? String)?.trim()?.takeIf(String::isNotEmpty)
    val expiresAtMs = parseRequestDeadlineMs(params, nowMs)

    fun text(
        vararg keys: String,
        fallback: String = "",
    ): String {
        for (k in keys) {
            val v = (params.opt(k) as? String)?.trim()
            if (!v.isNullOrEmpty()) return v.take(MAX_SERVER_REQUEST_TEXT_LEN)
        }
        return fallback
    }

    return when (method) {
        "sudo" ->
            ServerRequestPrompt.Sudo(
                requestId = requestId,
                requestIdKey = key,
                method = method,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                command = sanitizeFreeTextHostPaths(text("command", "prompt", "reason", fallback = "需要管理员权限执行命令")),
                isDisplayInstall = false,
            )
        "display.install.sudo" ->
            ServerRequestPrompt.Sudo(
                requestId = requestId,
                requestIdKey = key,
                method = method,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                command = text("command", "reason", fallback = "安装 Bot 虚拟桌面组件需要管理员密码"),
                profileKey = text("profile_key").ifBlank { null },
                isDisplayInstall = true,
            )
        "secret" -> {
            val envVar = text("env_var", "name", "key", fallback = "SECRET")
            val promptText = text("prompt", "label", fallback = "请输入 $envVar")
            val metaDesc = (params.optJSONObject("metadata")?.opt("description") as? String)?.trim().orEmpty()
            ServerRequestPrompt.Secret(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                envVar = envVar,
                promptText = promptText,
                description = text("description", fallback = metaDesc),
            )
        }
        "vault.unlock_prompt" ->
            ServerRequestPrompt.VaultUnlock(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                backend = text("backend", fallback = "local"),
                displayName = text("display_name", "vault_name", "name", fallback = "密码保管库"),
            )
        "vault.save_login" -> {
            val origin = text("origin", "url")
            val site = text("site", "host", "title", fallback = origin)
            if (site.isBlank()) return null
            ServerRequestPrompt.VaultSaveLogin(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                origin = origin.ifBlank { site },
                site = site,
            )
        }
        "vault.code" ->
            ServerRequestPrompt.VaultCode(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                site = text("site", "origin").ifBlank { null },
                hint = text("hint", "prompt").ifBlank { null },
            )
        "connection.request" -> {
            val connectorId = text("connector_id", "connector", "id", fallback = "connector")
            val connectorName = text("connector_name", "name", "display_name", fallback = connectorId)
            val provider = text("provider", fallback = connectorName)
            val scopes = parseStringList(params.optJSONArray("scopes"))
            val reason = text("reason", "message", "description", fallback = "请求连接外部服务 $connectorName")
            ServerRequestPrompt.ConnectionRequest(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                connectorId = connectorId,
                connectorName = connectorName,
                provider = provider,
                scopes = scopes,
                reason = reason,
            )
        }
        "setup_beat" -> {
            val beat = text("beat", fallback = "setup")
            val card = params.optJSONObject("card") ?: JSONObject()
            val question =
                text("question")
                    .ifBlank { (card.opt("title") as? String)?.trim().orEmpty() }
                    .ifBlank { (card.opt("prompt") as? String)?.trim().orEmpty() }
                    .ifBlank { "完成初始化步骤：$beat" }
            val options = parseServerRequestOptions(card.optJSONArray("options") ?: params.optJSONArray("options"))
            val allowFreeText = beat.equals("name", ignoreCase = true) || options.isEmpty()
            ServerRequestPrompt.SetupBeat(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                beat = beat,
                question = question,
                options = options,
                allowFreeText = allowFreeText,
            )
        }
        "theme.pick" -> {
            val picker = params.optJSONObject("picker") ?: params
            val themes =
                parseServerRequestOptions(picker.optJSONArray("themes") ?: picker.optJSONArray("options"))
                    .ifEmpty {
                        listOf("nous", "github", "catppuccin", "everforest", "solarized", "midnight", "ember", "slate")
                            .map { ServerRequestOption(it, it) }
                    }
            val accents =
                parseStringList(picker.optJSONArray("accents"))
                    .ifEmpty { listOf("mono", "green", "cyan", "nous", "violet", "pink", "red", "orange") }
            ServerRequestPrompt.ThemePick(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                currentTheme = (picker.opt("current_theme") as? String)?.trim()?.takeIf(String::isNotEmpty),
                currentAccent = (picker.opt("current_accent") as? String)?.trim()?.takeIf(String::isNotEmpty),
                options = themes,
                accents = accents,
            )
        }
        "tour" -> {
            val action = text("action", fallback = "show")
            val title = text("title", fallback = "功能引导")
            val bodyText = text("text", "description")
            val rawSteps = params.optJSONArray("steps")
            val steps =
                buildList {
                    if (rawSteps != null) {
                        for (i in 0 until minOf(rawSteps.length(), 20)) {
                            val obj = rawSteps.optJSONObject(i) ?: continue
                            val stTitle = (obj.opt("title") as? String)?.trim().orEmpty().ifBlank { "步骤 ${i + 1}" }
                            val stText = (obj.opt("text") as? String)?.trim().orEmpty()
                            val surface = (obj.opt("surface") as? String)?.trim()?.takeIf(String::isNotEmpty)
                            add(ServerTourStep(stTitle, stText, surface))
                        }
                    }
                }
            val stepIndex = (params.opt("step_index") as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
            ServerRequestPrompt.Tour(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                action = action,
                title = title,
                text = bodyText,
                steps = steps,
                initialStepIndex = stepIndex,
            )
        }
        "tip.show" ->
            ServerRequestPrompt.TipShow(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                tipId = text("tip_id", "id", fallback = key),
                title = text("title", fallback = "使用提示"),
                body = text("body", "text", "message"),
                actionLabel = text("action_label").ifBlank { null },
                dismissLabel = text("dismiss_label", fallback = "知道了"),
            )
        "voice.live.grant" ->
            ServerRequestPrompt.VoiceLiveGrant(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                engine = text("engine", "mode", fallback = "auto"),
                reason = text("reason", "message", fallback = "Hermes 请求开启全双工实时语音会话"),
                capabilities = parseStringList(params.optJSONArray("capabilities")),
            )
        else -> null
    }
}

private fun parseRequestDeadlineMs(
    params: JSONObject,
    nowMs: Long,
): Long? {
    val timeoutSec = (params.opt("timeout_seconds") as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
    if (timeoutSec != null) return nowMs + (timeoutSec * 1000.0).toLong().coerceAtMost(300_000L)
    val expiresAt = (params.opt("expires_at") as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
    if (expiresAt != null) {
        return if (expiresAt < 10_000_000_000.0) (expiresAt * 1000.0).toLong() else expiresAt.toLong()
    }
    return null
}

private fun parseStringList(array: JSONArray?): List<String> {
    if (array == null) return emptyList()
    return buildList {
        for (i in 0 until minOf(array.length(), 32)) {
            val s = (array.opt(i) as? String)?.trim()
            if (!s.isNullOrEmpty()) add(s.take(128))
        }
    }
}

private fun parseServerRequestOptions(array: JSONArray?): List<ServerRequestOption> {
    if (array == null) return emptyList()
    return buildList {
        for (i in 0 until minOf(array.length(), 32)) {
            when (val item = array.opt(i)) {
                is String -> {
                    val clean = item.trim()
                    if (clean.isNotEmpty()) add(ServerRequestOption(clean, clean))
                }
                is JSONObject -> {
                    val id =
                        ((item.opt("id") as? String) ?: (item.opt("value") as? String) ?: (item.opt("name") as? String))
                            ?.trim()
                            .orEmpty()
                    val label = ((item.opt("label") as? String) ?: (item.opt("title") as? String) ?: id).trim()
                    val desc = (item.opt("description") as? String)?.trim().orEmpty()
                    if (id.isNotEmpty()) add(ServerRequestOption(id, label.ifBlank { id }, desc))
                }
            }
        }
    }
}

/**
 * Reactive router for server-initiated WebSocket JSON-RPC requests.
 *
 * Guarantees:
 * - No server-initiated request carrying a JSON-RPC `id` is ever silently dropped.
 * - Interactive prompts are queued for user action ONLY when an interactive UI host is attached
 *   and the prompt is valid for the socket's `(accountIdentity, profile)`.
 * - Any unsupported method, malformed request, profile mismatch, queue overflow, or request
 *   arriving while no interactive UI is attached receives an immediate JSON-RPC error `4404`
 *   (`NOT_SHOWN_CODE`) so the Hermes backend never hangs for 120-300s.
 */
internal class ServerRequestRouter(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class PendingEntry(
        val prompt: ServerRequestPrompt,
        val sendFrame: (JSONObject) -> Boolean,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, PendingEntry>()
    private var uiAttached: Boolean = false
    private val mutablePending = MutableStateFlow<List<ServerRequestPrompt>>(emptyList())
    val pendingRequests: StateFlow<List<ServerRequestPrompt>> = mutablePending.asStateFlow()

    val isUiAttached: Boolean get() = synchronized(lock) { uiAttached }

    fun setUiAttached(attached: Boolean) {
        val dropped =
            synchronized(lock) {
                uiAttached = attached
                if (!attached) {
                    val list = entries.values.toList()
                    entries.clear()
                    publishLocked()
                    list
                } else {
                    emptyList()
                }
            }
        // Fail fast any queued prompts when UI detaches so backend never waits 120-300s.
        dropped.forEach { entry ->
            entry.sendFrame(
                buildJsonRpcNotShownErrorFrame(
                    id = entry.prompt.requestId,
                    method = entry.prompt.method,
                    message = "Interactive UI detached before user responded",
                ),
            )
        }
    }

    /**
     * Dispatches an incoming server-initiated JSON-RPC request frame.
     * Always either queues the prompt for explicit user reply OR sends an immediate `4404` error.
     * Returns `true` if queued for interactive UI, `false` if immediately rejected with `4404`.
     */
    fun dispatch(
        method: String,
        requestId: Any,
        params: JSONObject?,
        profile: String,
        accountIdentity: String?,
        connectionGeneration: Long,
        sendFrame: (JSONObject) -> Boolean,
    ): Boolean {
        val nowMs = clock()
        val expiredBeforeDispatch = synchronized(lock) { pruneExpiredLocked(nowMs) }
        sendExpiredErrors(expiredBeforeDispatch)

        val cleanParams = params ?: JSONObject()
        val prompt =
            parseServerRequestPrompt(
                method = method,
                requestId = requestId,
                params = cleanParams,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                nowMs = nowMs,
            )
        if (prompt == null) {
            sendFrame(buildJsonRpcNotShownErrorFrame(requestId, method = method))
            return false
        }
        val expiresAt = prompt.expiresAtMs
        if (expiresAt != null && nowMs >= expiresAt) {
            sendFrame(
                buildJsonRpcNotShownErrorFrame(
                    id = requestId,
                    method = method,
                    message = "Server request already expired",
                ),
            )
            return false
        }
        val compositeKey = compositeKey(profile, connectionGeneration, prompt.requestIdKey)
        val accepted =
            synchronized(lock) {
                if (!uiAttached || entries.size >= MAX_PENDING_SERVER_REQUESTS) {
                    false
                } else {
                    entries[compositeKey] = PendingEntry(prompt, sendFrame)
                    publishLocked()
                    true
                }
            }
        if (!accepted) {
            sendFrame(
                buildJsonRpcNotShownErrorFrame(
                    id = requestId,
                    method = method,
                    message = if (!uiAttached) "No interactive UI attached" else "Too many pending server requests",
                ),
            )
        }
        return accepted
    }

    fun pruneExpired(): Int {
        val nowMs = clock()
        val expired = synchronized(lock) { pruneExpiredLocked(nowMs) }
        sendExpiredErrors(expired)
        return expired.size
    }

    fun respond(
        prompt: ServerRequestPrompt,
        reply: ServerRequestReply,
    ): Boolean {
        val nowMs = clock()
        val key = compositeKey(prompt.profile, prompt.connectionGeneration, prompt.requestIdKey)
        val (expired, entry) =
            synchronized(lock) {
                val pruned = pruneExpiredLocked(nowMs)
                val removed = entries.remove(key)
                if (removed != null) publishLocked()
                pruned to removed
            }
        sendExpiredErrors(expired)
        if (entry == null) return false
        val frame =
            when (reply) {
                is ServerRequestReply.Result -> buildJsonRpcResultFrame(entry.prompt.requestId, reply.payload)
                is ServerRequestReply.Error ->
                    buildJsonRpcErrorFrame(
                        id = entry.prompt.requestId,
                        code = reply.code,
                        message = reply.message,
                        reason = reply.reason,
                        method = reply.method ?: entry.prompt.method,
                    )
            }
        return entry.sendFrame(frame)
    }

    private fun pruneExpiredLocked(nowMs: Long): List<PendingEntry> {
        val expiredEntries =
            entries.entries.filter { (_, entry) ->
                val deadline = entry.prompt.expiresAtMs
                deadline != null && nowMs >= deadline
            }
        if (expiredEntries.isEmpty()) return emptyList()
        expiredEntries.forEach { entries.remove(it.key) }
        publishLocked()
        return expiredEntries.map { it.value }
    }

    private fun sendExpiredErrors(expired: List<PendingEntry>) {
        expired.forEach { entry ->
            entry.sendFrame(
                buildJsonRpcNotShownErrorFrame(
                    id = entry.prompt.requestId,
                    method = entry.prompt.method,
                    message = "Server request expired",
                ),
            )
        }
    }

    fun cancelRequest(
        profile: String,
        connectionGeneration: Long,
        rawRequestId: String,
    ) {
        val idKey = "s:$rawRequestId"
        val key = compositeKey(profile, connectionGeneration, idKey)
        synchronized(lock) {
            val removed = entries.remove(key) != null
            if (!removed) {
                val numericKey = rawRequestId.toLongOrNull()?.let { compositeKey(profile, connectionGeneration, "n:$it") }
                if (numericKey != null && entries.remove(numericKey) != null) publishLocked()
            } else {
                publishLocked()
            }
        }
    }

    fun onSocketClosed(
        profile: String,
        connectionGeneration: Long,
    ) {
        synchronized(lock) {
            val changed =
                entries.entries.removeAll { (_, entry) ->
                    entry.prompt.profile == profile && entry.prompt.connectionGeneration == connectionGeneration
                }
            if (changed) publishLocked()
        }
    }

    fun revokeProfile(profile: String) {
        val revoked =
            synchronized(lock) {
                val matched = entries.entries.filter { it.value.prompt.profile == profile }
                matched.forEach { entries.remove(it.key) }
                if (matched.isNotEmpty()) publishLocked()
                matched.map { it.value }
            }
        revoked.forEach { entry ->
            entry.sendFrame(
                buildJsonRpcNotShownErrorFrame(
                    id = entry.prompt.requestId,
                    method = entry.prompt.method,
                    message = "Bot profile revoked",
                ),
            )
        }
    }

    fun clearForAccountBoundary() {
        val cleared =
            synchronized(lock) {
                val all = entries.values.toList()
                entries.clear()
                publishLocked()
                all
            }
        cleared.forEach { entry ->
            entry.sendFrame(
                buildJsonRpcNotShownErrorFrame(
                    id = entry.prompt.requestId,
                    method = entry.prompt.method,
                    message = "Account session changed",
                ),
            )
        }
    }

    private fun publishLocked() {
        mutablePending.value = entries.values.map { it.prompt }
    }

    private fun compositeKey(
        profile: String,
        connectionGeneration: Long,
        requestIdKey: String,
    ): String = "$profile:$connectionGeneration:$requestIdKey"
}

/**
 * Lightweight process-local bridge allowing `MainActivity` to bind a [ServerRequestRouter]
 * for the active authenticated account without changing [NativeGateway] constructor signatures.
 * Remains unbound (`null`) in headless/unit-test environments unless explicitly registered.
 */
internal object ServerRequestBridge {
    private val lock = Any()
    private var activeAccount: String? = null
    private var activeRouter: ServerRequestRouter? = null

    fun bind(
        accountIdentity: String?,
        router: ServerRequestRouter,
    ) {
        val cleanAccount = accountIdentity?.trim()?.takeIf(String::isNotEmpty)
        synchronized(lock) {
            if (cleanAccount == null) {
                if (activeRouter === router) {
                    activeRouter = null
                    activeAccount = null
                }
            } else {
                activeAccount = cleanAccount
                activeRouter = router
            }
        }
    }

    fun unbind(router: ServerRequestRouter) {
        synchronized(lock) {
            if (activeRouter === router) {
                activeRouter = null
                activeAccount = null
            }
        }
    }

    fun routerFor(accountIdentity: String?): ServerRequestRouter? {
        val cleanAccount = accountIdentity?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return synchronized(lock) {
            val router = activeRouter ?: return null
            if (!activeAccount.isNullOrBlank() && activeAccount == cleanAccount) {
                router
            } else {
                null
            }
        }
    }
}
