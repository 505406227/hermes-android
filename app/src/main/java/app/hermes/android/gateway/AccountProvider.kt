package app.hermes.android.gateway

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** These are Hermes' built-in, interactive device-code providers. No client secret lives in this app. */
internal enum class AccountProvider(
    val slug: String,
    val label: String,
    base: String,
    private val portals: Set<String>,
    val hosts: Set<String>,
) {
    Codex(
        "openai-codex", "ChatGPT / Codex", "https://chatgpt.com/backend-api/codex",
        setOf("auth.openai.com"), setOf("auth.openai.com", "chatgpt.com"),
    ),
    Nous(
        "nous", "Nous Portal", "https://inference-api.nousresearch.com/v1",
        setOf("nousresearch.com"), setOf("portal.nousresearch.com", "inference-api.nousresearch.com", "welcome-api.nousresearch.com"),
    ),
    MiniMax(
        "minimax-oauth", "MiniMax", "https://api.minimax.io/anthropic",
        setOf("minimax.io"), setOf("api.minimax.io", "account.minimax.io"),
    ),
    Grok(
        "xai-oauth", "Grok", "https://cli-chat-proxy.grok.com/v1",
        setOf("x.ai", "grok.com"), setOf("auth.x.ai", "accounts.x.ai", "cli-chat-proxy.grok.com", "api.x.ai"),
    ),
    ;

    val url: HttpUrl = base.toHttpUrl()

    fun verifyLink(value: String): String? {
        if (value.length !in 1..2048 || value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        val parsed = value.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps || parsed.port != 443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (portals.none { parsed.host == it || parsed.host.endsWith(".$it") }) return null
        return parsed.toString()
    }

    companion object {
        fun forId(slug: String) = entries.singleOrNull { it.slug == slug }
    }
}

/** The short code is shown to the owner. The device secret and all tokens stay inside Hermes. */
internal class AccountChallenge(val code: String, val link: String) {
    companion object {
        fun read(provider: AccountProvider, reply: JSONObject): AccountChallenge {
            val code = reply.getString("code")
            require(code.length in 2..100 && code.all { it.code in 32..126 } && code.isNotBlank())
            return AccountChallenge(code, requireNotNull(provider.verifyLink(reply.getString("link"))))
        }
    }
}
