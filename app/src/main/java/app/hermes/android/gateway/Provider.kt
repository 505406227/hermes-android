package app.hermes.android.gateway

import okhttp3.HttpUrl
import org.json.JSONObject
import java.util.UUID

internal data class RelayRoute(
    val port: Int,
    val grant: String,
) {
    init {
        require(port in 1024..65535 && token.matches(grant))
    }

    override fun toString() = "RelayRoute"

    companion object {
        private val token = Regex("[a-f0-9]{64}")
        private val local = Regex("http://127[.]0[.]0[.]1:([0-9]{4,5})/v1")

        /** Version 34 saved just the most recent relay in the private Hermes home. */
        fun legacy(block: JSONObject?): RelayRoute? {
            if (block == null) return null
            val port = local.matchEntire(block.optString("base_url"))?.groupValues?.get(1)?.toIntOrNull() ?: return null
            val grant = block.optString("api_key")
            return if (port in 1024..65535 && token.matches(grant)) RelayRoute(port, grant) else null
        }
    }
}

internal data class Provider(
    val url: HttpUrl,
    val model: String,
    val key: String,
    val id: String = UUID.randomUUID().toString().replace("-", ""),
    val label: String = PhoneProtocol.label(url),
    val route: RelayRoute? = null,
    val account: AccountProvider? = null,
    val apiMode: String = API_MODE_CHAT_COMPLETIONS,
) {
    init {
        require(apiMode in VALID_API_MODES)
        if (account != null) require(key.isEmpty() && route == null && url == account.url)
    }

    override fun toString() = "Provider"

    fun edit(
        destination: HttpUrl,
        selected: String,
        credential: String,
        name: String,
        mode: String = apiMode,
    ): Provider =
        copy(
            url = destination,
            model = selected,
            key = credential,
            label = name,
            route = route.takeIf { destination == url && credential == key && mode == apiMode },
            apiMode = mode,
        )

    fun summary(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("label", label)
            .put("base", url.toString())
            .put("model", model)
            .put("hasKey", key.isNotEmpty())
            .put("account", account?.slug)
            .put("apiMode", apiMode)

    fun encode(via: RelayRoute? = route): JSONObject =
        summary().put("key", key).apply {
            if (via != null) put("port", via.port).put("grant", via.grant)
        }

    companion object {
        const val API_MODE_CHAT_COMPLETIONS = "chat_completions"
        const val API_MODE_ANTHROPIC_MESSAGES = "anthropic_messages"
        const val API_MODE_CODEX_RESPONSES = "codex_responses"

        val VALID_API_MODES: Set<String> =
            setOf(
                API_MODE_CHAT_COMPLETIONS,
                API_MODE_ANTHROPIC_MESSAGES,
                API_MODE_CODEX_RESPONSES,
            )

        fun normalizeApiMode(raw: String?): String =
            raw
                ?.trim()
                ?.lowercase()
                ?.takeIf { it in VALID_API_MODES }
                ?: API_MODE_CHAT_COMPLETIONS

        fun detectApiMode(url: HttpUrl): String {
            val host = url.host.lowercase()
            val path = url.encodedPath.trimEnd('/').lowercase()
            return when {
                host == "api.anthropic.com" -> API_MODE_ANTHROPIC_MESSAGES
                path.endsWith("/anthropic") || path.endsWith("/anthropic/v1") -> API_MODE_ANTHROPIC_MESSAGES
                host == "api.kimi.com" && path.startsWith("/coding") -> API_MODE_ANTHROPIC_MESSAGES
                host == "api.openai.com" || host == "chatgpt.com" -> API_MODE_CODEX_RESPONSES
                host == "api.x.ai" || host == "cli-chat-proxy.grok.com" -> API_MODE_CODEX_RESPONSES
                else -> API_MODE_CHAT_COMPLETIONS
            }
        }

        fun decode(stored: JSONObject): Provider =
            Provider(
                checkNotNull(PhoneProtocol.endpoint(stored.getString("base"))),
                stored.getString("model").also { require(PhoneProtocol.modelId.matches(it) || it.isEmpty() && stored.has("account")) },
                stored.getString("key"),
                stored.getString("id").also { require(PhoneProtocol.instance.matches(it)) },
                stored.getString("label"),
                if (stored.has("port")) RelayRoute(stored.getInt("port"), stored.getString("grant")) else null,
                if (stored.has("account")) requireNotNull(AccountProvider.forId(stored.getString("account"))) else null,
                stored
                    .optString("apiMode", API_MODE_CHAT_COMPLETIONS)
                    .ifBlank { API_MODE_CHAT_COMPLETIONS }
                    .also { require(it in VALID_API_MODES) },
            )
    }
}
