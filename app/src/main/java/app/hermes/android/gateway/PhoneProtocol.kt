package app.hermes.android.gateway

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Private protocol between the UI and its non-exported runtime process. */
internal object PhoneProtocol {
    const val DESCRIPTOR = "app.hermes.android.gateway.v1"
    const val SETTINGS = 1
    const val CONFIGURE = 2
    const val START = 3
    const val STATE = 4
    const val HTTP = 5
    const val SOCKET = 6
    const val STOP = 7
    const val FORGET = 8
    const val MODELS = 9
    const val DOCUMENT = 10
    const val ACCOUNT_START = 11
    const val ACCOUNT_POLL = 12
    const val ACCOUNT_FINISH = 13
    const val CANCEL_MODELS = 14
    const val RELAY_SAMPLE = 15
    const val OLLAMA = "https://ollama.com/v1"
    const val SUGGESTED_MODEL = "deepseek-v4.1-flash:1214"
    const val RUNNING = "running"
    const val UNPACKING = "unpacking"
    const val STARTING = "starting"
    const val STOPPED = "stopped"
    const val STOPPING = "stopping"

    fun label(url: HttpUrl): String =
        when (url.host) {
            "ollama.com" -> "Ollama"
            "api.openai.com" -> "OpenAI"
            "api.anthropic.com" -> "Claude"
            "api.deepseek.com" -> "DeepSeek"
            "openrouter.ai" -> "OpenRouter"
            "generativelanguage.googleapis.com" -> "Gemini"
            else -> url.host.removePrefix("api.")
        }

    val instance = Regex("[a-f0-9]{32}")
    val modelId = Regex("[a-zA-Z0-9][a-zA-Z0-9_./:+@~-]{0,191}")
    val ticket = Regex("[a-zA-Z0-9_-]{1,4096}")

    /** Normalize a provider root, a /v1 URL or a pasted chat endpoint. No credentials in the URL. */
    fun endpoint(input: String): HttpUrl? {
        val raw = input.trim()
        if (raw.length > 768 || raw.any { it.isWhitespace() || it.isISOControl() || it in "@\\?#%" }) return null
        if (!raw.startsWith("https://", ignoreCase = true)) return null
        val authority = raw.substring(8).substringBefore('/')
        if (authority.isEmpty() || authority.endsWith(':')) return null
        val parsed = raw.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps || parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.host in setOf("localhost", "::1", "0.0.0.0") || parsed.host.startsWith("127.")) return null
        val path =
            parsed.encodedPath
                .trimEnd('/')
                .removeSuffix("/chat/completions")
                .ifEmpty { "/v1" }
        return parsed.newBuilder().encodedPath(path.trimEnd('/')).build()
    }

    fun validKey(key: String) = key.length <= 2048 && key.all { it.code in 33..126 }
}
