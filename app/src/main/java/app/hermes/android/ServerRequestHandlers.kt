package app.hermes.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal const val SERVER_REQUEST_NOT_SHOWN_CODE = 4404
internal const val SERVER_REQUEST_DECLINED_CODE = 4403
private const val MAX_PENDING_SERVER_REQUESTS = 32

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
    val hasSelector: Boolean,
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
        val hasExplicitCommand: Boolean = true,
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
        val details: List<ServerRequestReviewFact> = emptyList(),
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
        val targetUrl: String? = null,
    ) : ServerRequestPrompt {
        override val method: String = "connection.request"

        override fun toString(): String =
            "ServerRequestPrompt.ConnectionRequest(id=$requestIdKey, connector=$connectorId, scopes=${scopes.size})"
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
        val suggestedName: String?,
    ) : ServerRequestPrompt {
        override val method: String = "setup_beat"

        override fun toString(): String = "ServerRequestPrompt.SetupBeat(id=$requestIdKey, beat=$beat)"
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
        val picker: String,
    ) : ServerRequestPrompt {
        override val method: String = "theme.pick"

        override fun toString(): String = "ServerRequestPrompt.ThemePick(id=$requestIdKey, picker=$picker)"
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
        val hasDesktopTarget: Boolean,
    ) : ServerRequestPrompt {
        override val method: String = "tour"

        override fun toString(): String = "ServerRequestPrompt.Tour(id=$requestIdKey, action=$action, steps=${steps.size})"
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

        override fun toString(): String = "ServerRequestPrompt.TipShow(id=$requestIdKey, tipId=$tipId)"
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
        val scopes: List<String> = emptyList(),
        val details: List<ServerRequestReviewFact> = emptyList(),
    ) : ServerRequestPrompt {
        override val method: String = "voice.live.grant"

        override fun toString(): String =
            "ServerRequestPrompt.VoiceLiveGrant(id=$requestIdKey, scopes=${scopes.size}, capabilities=${capabilities.size})"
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
                        if (!approved) reason.checkedDenialReason()?.let { put("reason", it) }
                    },
            )

        /** No answer closes one card. It must never skip the entire upstream run. */
        fun closeSetupCard(): Result = Result(JSONObject())

        /** Only a desktop renderer that actually applied a preference may return a picked value. */
        fun desktopPreference(words: String?): Result {
            val said = words?.trim()?.takeIf { it.isNotBlank() }
            return Result(if (said == null) JSONObject().put("cancelled", true) else JSONObject().put("said", said))
        }

        fun voiceLiveGrant(
            granted: Boolean,
            reason: String? = null,
        ): Result =
            Result(
                JSONObject()
                    .put("granted", granted)
                    .put("approved", granted)
                    .put("value", if (granted) "granted" else "")
                    .apply {
                        if (!granted) reason.checkedDenialReason()?.let { put("reason", it) }
                    },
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
            if (d.isFinite() && d % 1.0 == 0.0 && d in -9007199254740991.0..9007199254740991.0) d.toLong() else null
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

/** Validate all explicit owner echoes before displaying a prompt, even when the action is only a tip. */
internal fun JSONObject.matchesRequestScope(
    profile: String,
    sessionId: String?,
): Boolean {
    if (has("ref") && optJSONObject("ref") == null || has("payload") && optJSONObject("payload") == null) return false
    return listOfNotNull(this, optJSONObject("ref"), optJSONObject("payload")).all { part ->
        (part === this || !part.has("ref") && !part.has("payload")) &&
            listOf("profile", "profile_name", "bot_profile").all { !part.has(it) || part.opt(it) == profile } &&
            listOf("session_id", "parent_session_id").all { !part.has(it) || part.opt(it) == sessionId }
    }
}

private fun JSONObject.allServerRequestScopes(vararg names: String): List<String>? {
    val result = linkedSetOf<String>()
    for (name in names) {
        if (!has(name)) continue
        val values = parseVerifiedScopeList(optJSONArray(name) ?: return null) ?: return null
        result.addAll(values)
        if (result.size > MAX_VERIFIED_SCOPE_ITEMS) return null
    }
    return result.toList()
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
    val rawSession = params.opt("session_id") as? String
    if (params.has("session_id") && rawSession == null || !params.matchesRequestScope(profile, rawSession)) return null
    if (rawSession != null &&
        (
            rawSession != rawSession.trim() ||
                rawSession.any(Char::isISOControl) ||
                rawSession.isEmpty() != (method == "display.install.sudo")
        )
    ) {
        return null
    }
    if (extractJsonRpcRequestId(JSONObject().put("id", requestId)) == null) return null
    val key = jsonRpcRequestIdKey(requestId)
    val sessionId = rawSession?.takeIf(String::isNotEmpty)
    val expiresAtMs = parseRequestDeadlineMs(params, nowMs)
    if (expiresAtMs != null && expiresAtMs < nowMs) return null

    fun text(
        vararg keys: String,
        fallback: String = "",
    ): String {
        for (k in keys) {
            val v = (params.opt(k) as? String)?.trim()
            if (!v.isNullOrEmpty()) return v
        }
        return fallback
    }

    return when (method) {
        "sudo" -> {
            val rawCommand = text("command", "prompt", "reason")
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
                command = if (rawCommand.isNotBlank()) sanitizeFreeTextHostPaths(rawCommand) else "",
                isDisplayInstall = false,
                hasExplicitCommand = rawCommand.isNotBlank(),
            )
        }
        "display.install.sudo" -> {
            // The transport resolves a private installation registry key to the bound Bot.
            val profileKey = params.opt("profile_key") as? String ?: return null
            if (profileKey != profile) return null
            val rawCommand = text("command", "reason")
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
                command = if (rawCommand.isNotBlank()) sanitizeFreeTextHostPaths(rawCommand) else "",
                profileKey = profileKey,
                isDisplayInstall = true,
                hasExplicitCommand = rawCommand.isNotBlank(),
            )
        }
        "secret" -> {
            val envVar = text("env_var", "name", "key")
            if (envVar.isBlank() || envVar.any(Char::isISOControl)) return null
            val meta = params.optJSONObject("metadata")
            val promptText = sanitizeFreeTextHostPaths(text("prompt", "label", fallback = "请输入 $envVar"))
            val metaDesc = (meta?.opt("description") as? String)?.trim().orEmpty()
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
                description = sanitizeFreeTextHostPaths(text("description", fallback = metaDesc)),
                details = safeSecretMetadataFacts(meta),
            )
        }
        "vault.unlock_prompt" -> {
            val backend = text("backend")
            val displayName = text("display_name", "vault_name", "name")
            if (backend.isBlank() || displayName.isBlank()) return null
            ServerRequestPrompt.VaultUnlock(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                backend = backend,
                displayName = displayName,
            )
        }
        "vault.save_login" -> {
            val rawOrigin = text("origin", "url")
            val rawSite = text("site", "host", "title")
            if (rawOrigin.isBlank() || rawSite.isBlank()) return null
            ServerRequestPrompt.VaultSaveLogin(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                origin = sanitizeDisplayOrigin(rawOrigin).ifEmpty { return null },
                site = sanitizeDisplayOrigin(rawSite).ifEmpty { return null },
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
                site = text("site", "origin").ifBlank { null }?.let { sanitizeDisplayOrigin(it).ifEmpty { return null } },
                hint = text("hint", "prompt").ifBlank { null }?.let(::sanitizeFreeTextHostPaths),
            )
        "connection.request" -> {
            val rawConnectorId = text("connector_id", "connector", "id")
            val rawConnectorName = text("connector_name", "name", "display_name")
            if (rawConnectorId.isBlank() && rawConnectorName.isBlank()) return null
            val connectorId = rawConnectorId.ifBlank { rawConnectorName }
            val connectorName = rawConnectorName.ifBlank { connectorId }
            val provider = text("provider")
            val scopes = params.allServerRequestScopes("scopes", "permissions", "capabilities") ?: return null
            val rawReason = text("reason", "message", "description")
            val targetUrl =
                text("origin", "url", "resource").ifBlank { null }?.let {
                    sanitizeDisplayOrigin(it).ifEmpty { return null }
                }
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
                reason = if (rawReason.isNotBlank()) sanitizeFreeTextHostPaths(rawReason) else "",
                targetUrl = targetUrl,
            )
        }
        "setup_beat" -> {
            val beat = text("beat")
            val card = params.optJSONObject("card") ?: return null
            val options =
                when (beat) {
                    "name" -> emptyList()
                    "theme" -> if (card.opt("picker") == "accent") desktopAccents else return null
                    "layout", "tour", "build" -> parseServerRequestOptions(card.optJSONArray("options")) ?: return null
                    "connectors" -> {
                        val list =
                            if (card.has("suggested") && !card.isNull("suggested")) {
                                parseVerifiedScopeList(card.optJSONArray("suggested") ?: return null) ?: return null
                            } else {
                                emptyList()
                            }
                        list.map { ServerRequestOption(it, it) }
                    }
                    "plugins" -> {
                        val list =
                            if (card.has("plugins") && !card.isNull("plugins")) {
                                parseVerifiedScopeList(card.optJSONArray("plugins") ?: return null) ?: return null
                            } else {
                                emptyList()
                            }
                        list.map { ServerRequestOption(it, it) }
                    }
                    else -> return null
                }
            val question = text("question", fallback = setupQuestion(beat))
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
                suggestedName = if (beat == "name") (card.opt("suggested") as? String)?.trim()?.takeIf { it.isNotEmpty() } else null,
            )
        }
        "theme.pick" -> {
            val picker = text("picker").takeIf { it == "accent" || it == "layout" } ?: return null
            ServerRequestPrompt.ThemePick(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                picker = picker,
            )
        }
        "tour" -> {
            val action = text("action", fallback = "show")
            val title = text("title")
            val bodyText = text("text", "description")
            val rawSteps = params.optJSONArray("steps")
            // Desktop selectors and built-in presets are unavailable on the phone. Never fake a match.
            if (action !in setOf("start", "show") || (rawSteps?.length() ?: 0) > 20) return null
            val hasPreset = params.has("preset") && !params.isNull("preset")
            val steps =
                buildList {
                    if (rawSteps != null) {
                        for (i in 0 until minOf(rawSteps.length(), 20)) {
                            val obj = rawSteps.optJSONObject(i) ?: return null
                            val stTitle = (obj.opt("title") as? String)?.trim().orEmpty()
                            val stText = (obj.opt("text") as? String)?.trim().orEmpty()
                            if (stTitle.isBlank() && stText.isBlank()) return null
                            val hasSelector = !(obj.opt("selector") as? String).isNullOrBlank()
                            add(ServerTourStep(stTitle.ifBlank { "步骤 ${i + 1}" }, stText, hasSelector))
                        }
                    }
                }
            val stepIndex = (params.opt("step_index") as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
            if (steps.isEmpty() && (action == "start" || hasPreset || (title.isBlank() && bodyText.isBlank()))) return null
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
                title = title.ifBlank { "桌面端操作说明" },
                text = bodyText,
                steps = steps,
                initialStepIndex = stepIndex,
                hasDesktopTarget = text("selector").isNotBlank() || text("surface") == "preview" || steps.any { it.hasSelector },
            )
        }
        "tip.show" -> {
            val rawTitle = text("title")
            val rawBody = text("body", "text", "message")
            if (rawTitle.isBlank() && rawBody.isBlank()) return null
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
                title = sanitizeFreeTextHostPaths(rawTitle.ifBlank { "使用提示" }),
                body = sanitizeFreeTextHostPaths(rawBody),
                actionLabel = text("action_label").ifBlank { null },
                dismissLabel = text("dismiss_label", fallback = "知道了"),
            )
        }
        "voice.live.grant" -> {
            val scopes = params.allServerRequestScopes("scopes", "voice_scopes", "permissions") ?: return null
            val capabilities = params.allServerRequestScopes("capabilities") ?: return null
            val rawReason = text("reason", "message", "description")
            ServerRequestPrompt.VoiceLiveGrant(
                requestId = requestId,
                requestIdKey = key,
                profile = profile,
                accountIdentity = accountIdentity,
                connectionGeneration = connectionGeneration,
                sessionId = sessionId,
                receivedAtMs = nowMs,
                expiresAtMs = expiresAtMs,
                engine = text("engine", "mode"),
                reason = if (rawReason.isNotBlank()) sanitizeFreeTextHostPaths(rawReason) else "",
                capabilities = capabilities,
                scopes = scopes,
                details = safeVoiceGrantDetails(params),
            )
        }
        else -> null
    }
}

private fun parseRequestDeadlineMs(
    params: JSONObject,
    nowMs: Long,
): Long? {
    val candidates = mutableListOf<Long>()
    for (key in listOf("remaining_s", "timeout_seconds", "deadline_at", "expires_at")) {
        if (params.isNull(key)) continue
        val value = (params.opt(key) as? Number)?.toDouble()
        if (value == null || !value.isFinite() || value <= 0.0) return nowMs
    }
    (params.opt("remaining_s") as? Number)?.toDouble()?.takeIf(Double::isFinite)?.let { remaining ->
        if (remaining <= 0.0) {
            candidates.add(nowMs)
        } else {
            candidates.add(nowMs + (remaining * 1000.0).toLong().coerceAtMost(300_000L))
        }
    }
    (params.opt("timeout_seconds") as? Number)?.toDouble()?.takeIf(Double::isFinite)?.let { timeoutSec ->
        if (timeoutSec <= 0.0) {
            candidates.add(nowMs)
        } else {
            candidates.add(nowMs + (timeoutSec * 1000.0).toLong().coerceAtMost(300_000L))
        }
    }
    for (key in listOf("deadline_at", "expires_at")) {
        val raw = (params.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
        if (raw != null) {
            candidates.add(if (raw < 10_000_000_000.0) (raw * 1000.0).toLong() else raw.toLong())
        }
    }
    return candidates.minOrNull()
}

private fun parseServerRequestOptions(array: JSONArray?): List<ServerRequestOption>? {
    if (array == null) return null
    val seen = mutableSetOf<String>()
    return buildList {
        for (i in 0 until array.length()) {
            when (val item = array.opt(i)) {
                is String -> {
                    val clean = item.trim()
                    if (clean.isEmpty() || clean != item || clean.any(Char::isISOControl) || !seen.add(clean)) return null
                    add(ServerRequestOption(clean, clean))
                }
                is JSONObject -> {
                    val id =
                        ((item.opt("id") as? String) ?: (item.opt("value") as? String) ?: (item.opt("name") as? String))
                            .orEmpty()
                    val label = ((item.opt("label") as? String) ?: (item.opt("title") as? String) ?: id).trim()
                    val desc = (item.opt("description") as? String)?.trim().orEmpty()
                    if (id.isEmpty() || id != id.trim() || id.any(Char::isISOControl) || !seen.add(id)) return null
                    add(ServerRequestOption(id, label.ifBlank { id }, desc))
                }
                else -> return null
            }
        }
    }
}

internal enum class ServerRequestRespondOutcome {
    SENT,
    EXPIRED,
    STALE_OR_CANCELLED,
    SEND_FAILED,
}

internal data class ServerRequestDeliveryNotice(
    val id: Long,
    val accountIdentity: String?,
    val profile: String,
    val method: String,
    val outcome: ServerRequestRespondOutcome,
    val message: String,
) {
    override fun toString(): String = "ServerRequestDeliveryNotice(id=$id, profile=$profile, method=$method, outcome=$outcome)"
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
 * - Failed replies are never retained or auto-resent when connectivity recovers.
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
    private var nextNoticeId: Long = 0L
    private var boundAccount: String? = null
    private var allowedProfiles: Set<String>? = null
    private val grants = mutableMapOf<String, Any>()
    private val mutablePending = MutableStateFlow<List<ServerRequestPrompt>>(emptyList())
    val pendingRequests: StateFlow<List<ServerRequestPrompt>> = mutablePending.asStateFlow()
    private val mutableDeliveryNotice = MutableStateFlow<ServerRequestDeliveryNotice?>(null)
    val deliveryNotice: StateFlow<ServerRequestDeliveryNotice?> = mutableDeliveryNotice.asStateFlow()

    val isUiAttached: Boolean get() = synchronized(lock) { uiAttached }

    fun nowMs(): Long = clock()

    private fun authorizedLocked(
        account: String?,
        profile: String,
    ): Boolean =
        uiAttached &&
            !account.isNullOrBlank() &&
            (boundAccount == null || boundAccount == account) &&
            allowedProfiles?.contains(profile) != false

    /** Capture the grant before buffering, and check the very same grant at the physical write. */
    fun retainGrant(
        account: String?,
        profile: String,
    ): (() -> Boolean)? {
        val token =
            synchronized(lock) {
                if (!authorizedLocked(account, profile)) return null
                grants.getOrPut(profile) { Any() }
            }
        return { synchronized(lock) { grants[profile] === token && authorizedLocked(account, profile) } }
    }

    fun replaceAuthorizedProfiles(
        account: String?,
        profiles: Set<String>?,
    ) {
        val dropped =
            synchronized(lock) {
                if (boundAccount != account) grants.clear()
                boundAccount = account
                allowedProfiles = profiles?.toSet()
                if (profiles != null) grants.keys.retainAll(profiles)

                fun matches(
                    owner: String?,
                    profile: String,
                ) = account != null &&
                    owner == account &&
                    (profiles == null || profile in profiles)
                val stale = entries.filterValues { !matches(it.prompt.accountIdentity, it.prompt.profile) }
                stale.keys.forEach(entries::remove)
                if (stale.isNotEmpty()) publishLocked()
                mutableDeliveryNotice.value?.let { if (!matches(it.accountIdentity, it.profile)) mutableDeliveryNotice.value = null }
                stale.values
            }
        dropped.forEach { safeSend(it.sendFrame, buildJsonRpcNotShownErrorFrame(it.prompt.requestId, it.prompt.method)) }
    }

    fun dismissDeliveryNotice(noticeId: Long) {
        synchronized(lock) {
            if (mutableDeliveryNotice.value?.id == noticeId) {
                mutableDeliveryNotice.value = null
            }
        }
    }

    fun setUiAttached(attached: Boolean) {
        val dropped =
            synchronized(lock) {
                uiAttached = attached
                if (!attached) {
                    grants.clear()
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
            safeSend(
                entry.sendFrame,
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
        receivedAtMs: Long = clock(),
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
                nowMs = receivedAtMs,
            )
        if (prompt == null) {
            safeSend(sendFrame, buildJsonRpcNotShownErrorFrame(requestId, method = method))
            return false
        }
        val expiresAt = prompt.expiresAtMs
        if (expiresAt != null && nowMs >= expiresAt) {
            safeSend(
                sendFrame,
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
                // A response carries only the typed request id. Two owners cannot share that address.
                if (!authorizedLocked(accountIdentity, profile)) {
                    false
                } else if (entries.remove(compositeKey) != null) {
                    publishLocked()
                    false
                } else if (entries.size >= MAX_PENDING_SERVER_REQUESTS) {
                    false
                } else {
                    entries[compositeKey] = PendingEntry(prompt, sendFrame)
                    publishLocked()
                    true
                }
            }
        if (!accepted) {
            safeSend(
                sendFrame,
                buildJsonRpcNotShownErrorFrame(
                    id = requestId,
                    method = method,
                    message = "No unambiguous interactive request owner",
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
    ): Boolean = respondDetailed(prompt, reply) == ServerRequestRespondOutcome.SENT

    fun respondDetailed(
        prompt: ServerRequestPrompt,
        reply: ServerRequestReply,
    ): ServerRequestRespondOutcome {
        val nowMs = clock()
        val key = compositeKey(prompt.profile, prompt.connectionGeneration, prompt.requestIdKey)
        var targetExpired = false
        val (expired, entry) =
            synchronized(lock) {
                val existing = entries[key]
                val matchesTarget = existing?.prompt === prompt
                val deadline = prompt.expiresAtMs
                if (matchesTarget && deadline != null && nowMs >= deadline) {
                    targetExpired = true
                }
                val pruned = pruneExpiredLocked(nowMs)
                // A delayed click from a replaced request cannot answer the replacement.
                val removed = if (entries[key]?.prompt === prompt) entries.remove(key) else null
                if (removed != null) publishLocked()
                pruned to removed
            }
        sendExpiredErrors(expired)
        if (entry == null) {
            val outcome =
                if (targetExpired) {
                    ServerRequestRespondOutcome.EXPIRED
                } else {
                    ServerRequestRespondOutcome.STALE_OR_CANCELLED
                }
            val message =
                if (targetExpired) {
                    "请求已过期，未发送你的答复。"
                } else {
                    "请求已取消或已更新，未发送你的答复。"
                }
            publishNotice(prompt, outcome, message)
            return outcome
        }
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
        val sent = safeSend(entry.sendFrame, frame)
        if (!sent) {
            publishNotice(
                prompt = entry.prompt,
                outcome = ServerRequestRespondOutcome.SEND_FAILED,
                message = "请检查连接并核对原请求。网络恢复后不会自动重发。",
            )
            return ServerRequestRespondOutcome.SEND_FAILED
        }
        return ServerRequestRespondOutcome.SENT
    }

    private fun publishNotice(
        prompt: ServerRequestPrompt,
        outcome: ServerRequestRespondOutcome,
        message: String,
    ) {
        synchronized(lock) {
            mutableDeliveryNotice.value =
                ServerRequestDeliveryNotice(
                    id = ++nextNoticeId,
                    accountIdentity = prompt.accountIdentity,
                    profile = prompt.profile,
                    method = prompt.method,
                    outcome = outcome,
                    message = message,
                )
        }
    }

    private fun safeSend(
        sendFrame: (JSONObject) -> Boolean,
        frame: JSONObject,
    ): Boolean =
        try {
            sendFrame(frame)
        } catch (_: Exception) {
            false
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
            safeSend(
                entry.sendFrame,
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
        cancelRequest(profile, connectionGeneration, rawRequestId as Any, method = null, sessionId = null)
    }

    fun cancelRequest(
        profile: String,
        connectionGeneration: Long,
        rawRequestId: Any,
        method: String? = null,
        sessionId: String? = null,
    ): Boolean {
        // v1.0.8 issues string srq-* ids. An extension can use a JSON number, which
        // is a distinct address even when a cancellation looks like its decimal text.
        val id = extractJsonRpcRequestId(JSONObject().put("id", rawRequestId)) ?: return false
        val key = compositeKey(profile, connectionGeneration, jsonRpcRequestIdKey(id))
        return synchronized(lock) {
            val entry = entries[key] ?: return false
            if (method != null &&
                method != entry.prompt.method ||
                sessionId != null &&
                sessionId != entry.prompt.sessionId
            ) {
                return false
            }
            entries.remove(key)
            publishLocked()
            true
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
                grants.remove(profile)
                allowedProfiles = allowedProfiles?.minus(profile)
                val matched = entries.entries.filter { it.value.prompt.profile == profile }
                matched.forEach { entries.remove(it.key) }
                if (mutableDeliveryNotice.value?.profile == profile) mutableDeliveryNotice.value = null
                if (matched.isNotEmpty()) publishLocked()
                matched.map { it.value }
            }
        revoked.forEach { entry ->
            safeSend(
                entry.sendFrame,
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
                grants.clear()
                val all = entries.values.toList()
                entries.clear()
                mutableDeliveryNotice.value = null
                publishLocked()
                all
            }
        cleared.forEach { entry ->
            safeSend(
                entry.sendFrame,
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
