package app.hermes.android.gateway

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class LmStudioModelInfo(
    val id: String,
    val loaded: Boolean = false,
    val supportsReasoning: Boolean = false,
    val reasoningOptions: List<String> = emptyList(),
    val maxContextLength: Long? = null,
)

/** The credential stays inside the runtime service, even during setup. */
internal object ProviderModels {
    private val jsonMediaType = "application/json".toMediaType()

    /** Zhipu / Z.AI auto-probe priority order matching upstream `auth_zai_kimi.py:32-41`. */
    val ZHIPU_PROBE_ENDPOINTS: List<String> =
        listOf(
            "https://api.z.ai/api/coding/paas/v4",
            "https://open.bigmodel.cn/api/coding/paas/v4",
            "https://api.z.ai/api/paas/v4",
            "https://open.bigmodel.cn/api/paas/v4",
        )

    private val http =
        OkHttpClient.Builder()
            .proxyAuthenticator(Authenticator.NONE)
            .authenticator(Authenticator.NONE)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    fun decode(raw: String): List<String> {
        val body = JSONObject(raw)
        val rows = body.optJSONArray("data") ?: body.optJSONArray("models") ?: return emptyList()
        val found = linkedSetOf<String>()
        var chars = 0
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            val id = ((item.opt("id") ?: item.opt("key") ?: item.opt("name") ?: item.opt("model")) as? String)?.trim() ?: continue
            if (PhoneProtocol.modelId.matches(id) && found.add(id)) chars += id.length + 4
            if (chars >= 90000) break
        }
        return found.toList()
    }

    fun request(entry: Provider): Request {
        val url = entry.url.newBuilder()
        val request = Request.Builder()
        if (entry.url.host == "api.anthropic.com" && entry.url.encodedPath == "/v1") {
            url.addPathSegment("models").addQueryParameter("limit", "1000")
            request.header("anthropic-version", "2026-10-21")
            if (entry.key.isNotEmpty()) request.header("Authorization", "Bearer " + entry.key)
            return request.url(url.build()).build()
        }
        if (entry.apiMode == Provider.API_MODE_ANTHROPIC_MESSAGES) {
            val cleanPath = entry.url.encodedPath.trimEnd('/')
            if (cleanPath.endsWith("/v1")) {
                url.addPathSegment("models")
            } else {
                url.addPathSegment("v1").addPathSegment("models")
            }
            request.header("anthropic-version", "2023-06-01")
            if (entry.key.startsWith("sk-ant-oat01")) {
                request.header("Authorization", "Bearer " + entry.key)
                request.header("anthropic-beta", "oauth-2025-04-20")
            } else if (entry.key.isNotEmpty()) {
                request.header("x-api-key", entry.key)
            }
            return request.url(url.build()).build()
        }
        url.addPathSegment("models")
        if (entry.key.isNotEmpty()) request.header("Authorization", "Bearer " + entry.key)
        return request.url(url.build()).build()
    }

    fun stripV1Suffix(url: HttpUrl): HttpUrl {
        val cleanPath = url.encodedPath.trimEnd('/')
        val stripped =
            when {
                cleanPath.equals("/v1", ignoreCase = true) -> "/"
                cleanPath.endsWith("/v1", ignoreCase = true) -> cleanPath.dropLast(3).ifEmpty { "/" }
                cleanPath.isEmpty() -> "/"
                else -> cleanPath
            }
        return url.newBuilder().encodedPath(stripped).query(null).fragment(null).build()
    }

    /** Native local Ollama model discovery: `GET {root}/api/tags`. */
    fun ollamaTagsRequest(
        baseUrl: HttpUrl,
        apiKey: String = "",
    ): Request {
        val root = stripV1Suffix(baseUrl)
        val target = root.newBuilder().addPathSegment("api").addPathSegment("tags").build()
        return Request
            .Builder()
            .url(target)
            .header("Accept", "application/json")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}") }
            .build()
    }

    /** Native local Ollama thinking capability probe: `POST {root}/api/show`. */
    fun ollamaShowRequest(
        baseUrl: HttpUrl,
        model: String,
        apiKey: String = "",
    ): Request {
        val root = stripV1Suffix(baseUrl)
        val target = root.newBuilder().addPathSegment("api").addPathSegment("show").build()
        val payload = JSONObject().put("name", model.trim()).toString().toRequestBody(jsonMediaType)
        return Request
            .Builder()
            .url(target)
            .header("Accept", "application/json")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}") }
            .post(payload)
            .build()
    }

    fun decodeOllamaThinkingCapability(raw: String): Boolean {
        val body = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val capabilities = body.optJSONArray("capabilities") ?: return false
        for (i in 0 until capabilities.length()) {
            if (capabilities.optString(i).equals("thinking", ignoreCase = true)) return true
        }
        return false
    }

    /** Native LM Studio discovery: `GET {root}/api/v1/models`. */
    fun lmStudioModelsRequest(
        baseUrl: HttpUrl,
        apiKey: String = "",
    ): Request {
        val root = stripV1Suffix(baseUrl)
        val target = root.newBuilder().addPathSegment("api").addPathSegment("v1").addPathSegment("models").build()
        return Request
            .Builder()
            .url(target)
            .header("Accept", "application/json")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}") }
            .build()
    }

    /** Native LM Studio load-on-demand: `POST {root}/api/v1/models/load`. */
    fun lmStudioLoadRequest(
        baseUrl: HttpUrl,
        modelId: String,
        apiKey: String = "",
    ): Request {
        val root = stripV1Suffix(baseUrl)
        val target =
            root
                .newBuilder()
                .addPathSegment("api")
                .addPathSegment("v1")
                .addPathSegment("models")
                .addPathSegment("load")
                .build()
        val payload = JSONObject().put("model", modelId.trim()).toString().toRequestBody(jsonMediaType)
        return Request
            .Builder()
            .url(target)
            .header("Accept", "application/json")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer ${apiKey.trim()}") }
            .post(payload)
            .build()
    }

    fun decodeLmStudioModels(raw: String): List<LmStudioModelInfo> {
        val body = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyList()
        val rows = body.optJSONArray("models") ?: body.optJSONArray("data") ?: return emptyList()
        val seen = mutableSetOf<String>()
        return buildList {
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                val id = ((item.opt("key") ?: item.opt("id") ?: item.opt("model") ?: item.opt("name")) as? String)?.trim() ?: continue
                if (!PhoneProtocol.modelId.matches(id) || !seen.add(id)) continue
                val state = item.optString("state").trim().lowercase()
                val loaded = state == "loaded" || (item.optJSONArray("loaded_instances")?.length() ?: 0) > 0
                val capabilities = item.optJSONObject("capabilities")
                val reasoningNode = capabilities?.opt("reasoning")
                val reasoningObj = reasoningNode as? JSONObject
                val reasoningOptions =
                    buildList {
                        val opts = reasoningObj?.optJSONArray("allowed_options") ?: reasoningObj?.optJSONArray("options")
                        if (opts != null) {
                            for (j in 0 until opts.length()) {
                                (opts.opt(j) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                val supportsReasoning =
                    reasoningNode == true ||
                        reasoningObj?.optBoolean("allowed") == true ||
                        reasoningOptions.isNotEmpty()
                val maxContext =
                    (item.opt("max_context_length") as? Number)?.toLong()?.takeIf { it > 0L }
                        ?: (item.opt("loaded_context_length") as? Number)?.toLong()?.takeIf { it > 0L }
                add(
                    LmStudioModelInfo(
                        id = id,
                        loaded = loaded,
                        supportsReasoning = supportsReasoning,
                        reasoningOptions = reasoningOptions,
                        maxContextLength = maxContext,
                    ),
                )
            }
        }
    }

    /** Heuristic model-list candidate URLs mirroring upstream `config_env._probe_openai_compatible_models`. */
    fun candidateModelUrls(
        baseUrl: HttpUrl,
        apiMode: String = Provider.API_MODE_CHAT_COMPLETIONS,
    ): List<HttpUrl> {
        val cleanPath = baseUrl.encodedPath.trimEnd('/')
        val normalizedBase = baseUrl.newBuilder().encodedPath(cleanPath.ifEmpty { "/" }).query(null).fragment(null).build()
        if (apiMode == Provider.API_MODE_ANTHROPIC_MESSAGES) {
            val primary =
                if (cleanPath.endsWith("/v1", ignoreCase = true)) {
                    normalizedBase.newBuilder().addPathSegment("models").build()
                } else {
                    normalizedBase.newBuilder().addPathSegment("v1").addPathSegment("models").build()
                }
            return listOf(primary)
        }
        val primary = normalizedBase.newBuilder().addPathSegment("models").build()
        val alternateBase =
            if (cleanPath.endsWith("/v1", ignoreCase = true)) {
                stripV1Suffix(normalizedBase)
            } else {
                normalizedBase.newBuilder().addPathSegment("v1").build()
            }
        val alternate = alternateBase.newBuilder().addPathSegment("models").build()
        return listOf(primary, alternate).distinct()
    }

    /** Kimi / Moonshot smart route: `sk-kimi-` keys mandate `https://api.kimi.com/coding` + `anthropic_messages`. */
    fun resolveKimiRoute(
        apiKey: String,
        chinaRegion: Boolean,
    ): Pair<String, String> {
        if (apiKey.trim().startsWith("sk-kimi-")) {
            return "https://api.kimi.com/coding" to Provider.API_MODE_ANTHROPIC_MESSAGES
        }
        val base = if (chinaRegion) "https://api.moonshot.cn/v1" else "https://api.moonshot.ai/v1"
        return base to Provider.API_MODE_CHAT_COMPLETIONS
    }

    fun list(entry: Provider): List<String> {
        return http.newCall(request(entry)).execute().use {
            if (!it.isSuccessful || it.body.source().request(8L * 1024 * 1024 + 1)) return emptyList()
            decode(it.body.string())
        }
    }
}
