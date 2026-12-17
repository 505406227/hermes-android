package app.hermes.android.gateway

import app.hermes.android.GUIDE_INSTRUCTIONS
import app.hermes.android.OneShotRequestBody
import app.hermes.android.allowedReasoningEfforts
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

private val loopback = Regex("""http://127[.]0[.]0[.]1:([1-9][0-9]{3,4})/v1""")
private val customSlug = Regex("custom:[a-z0-9._:+-]{1,93}")

/** Retain no URLs, credentials or models from the raw, local model.options result. */
internal fun guidePorts(profile: String, raw: JSONObject): Map<String, Int> {
    if (profile != "default" || raw.has("profile") && raw.opt("profile") != profile) return emptyMap()
    val rows = raw.optJSONArray("providers") ?: return emptyMap()
    val names = mutableSetOf<String>()
    val ports = mutableSetOf<Int>()
    val repeatedNames = mutableSetOf<String>()
    val repeatedPorts = mutableSetOf<Int>()
    val matches = mutableMapOf<String, Int>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val name = row.opt("slug") as? String ?: continue
        val normalized = name.trim().lowercase()
        if (!names.add(normalized)) repeatedNames.add(normalized)
        val address = row.opt("api_url") as? String ?: continue
        val port = loopback.matchEntire(address)?.groupValues?.get(1)?.toIntOrNull() ?: continue
        if (!ports.add(port)) repeatedPorts.add(port)
        if (port !in 1024..65535 || !customSlug.matches(name) || row.opt("is_user_defined") != true ||
            row.opt("source") != "user-config" || row.has("authenticated") && row.opt("authenticated") != true
        ) continue
        matches[name] = port
    }
    return matches.filter { (name, port) -> name !in repeatedNames && port !in repeatedPorts }
}

// Hermes 1.0.4 drops provider_key from legacy custom_providers, then suffixes duplicate
// names in configuration order. This identity is only a cross-check on the live port.
private fun guideSlugs(providers: List<Provider>): Map<String, String> {
    val seen = mutableSetOf<String>()
    return providers.associate { provider ->
        val label = provider.label.trim().let { if (it.equals("ollama", true)) "Ollama Cloud" else it }
        val prefix = (if ('—' in label) label.substringBefore('—') else label.substringBefore(" - ")).trim()
        val plain = prefix.ifEmpty { label }.lowercase().replace(' ', '-')
        val base = if (plain.startsWith("custom:")) plain else "custom:$plain"
        var slug = base
        var suffix = 2
        while (!seen.add(slug)) slug = base + "-" + suffix++
        provider.id to slug
    }
}

/** A snapshot of the vault entries bound to this specific, running Hermes home. */
internal class GuideCalls(
    private val providers: List<Provider>,
    private val running: () -> Boolean,
    transport: OkHttpClient = OkHttpClient(),
) : Closeable {
    val lease = UUID.randomUUID().toString().replace("-", "")
    private val slugs = guideSlugs(providers)
    private val pending = mutableMapOf<String, Call>()
    @Volatile private var closed = false
    private val consent = Interceptor { chain ->
        val request = chain.request()
        if (closed || !running() || chain.call().isCanceled() ||
            request.tag(GuidePermission::class.java)?.allowed() != true
        ) throw IOException("Guide ended")
        chain.proceed(request)
    }

    private val client = transport.newBuilder()
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(35, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        // A queued request may already be stale. Check before DNS, and again after TLS.
        .addInterceptor(consent)
        .addNetworkInterceptor(consent)
        .build()

    private fun resolve(input: JSONObject): Provider? {
        if (closed || !running() || input.opt("lease") != lease || input.opt("profile") != "default") return null
        // Never infer a route from display name, model name, generic "custom" or the first slot.
        val slug = input.opt("provider") as? String ?: return null
        val port = input.opt("relay") as? Int ?: return null
        return providers.singleOrNull { it.route?.port == port }?.takeIf {
            it.account == null && it.url.isHttps && PhoneProtocol.instance.matches(it.id) &&
                (slug == "custom:phone-" + it.id || slug == slugs[it.id])
        }
    }

    fun supports(input: JSONObject): Boolean = input.length() == 4 && resolve(input) != null

    @Synchronized
    fun start(input: JSONObject, owner: GuidePermission, image: GuideImage? = null): Boolean {
        if (input.length() != 8 || pending.size >= 2) return false
        val provider = resolve(input) ?: return false
        val id = input.opt("id") as? String ?: return false
        if (!PhoneProtocol.instance.matches(id) || id in pending) return false
        val payload = guidePayload(provider, input, image) ?: return false
        val request = Request.Builder()
            .url(provider.url.newBuilder().addPathSegments("chat/completions").build())
            .tag(GuidePermission::class.java, owner)
            .apply { if (provider.key.isNotEmpty()) header("Authorization", "Bearer " + provider.key) }
            .post(OneShotRequestBody(payload.toString().toByteArray(), "application/json".toMediaType()))
            .build()
        val call = client.newCall(request)
        pending[id] = call
        try {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = finish(call, null)

                override fun onResponse(call: Call, response: Response) {
                    val text = runCatching {
                        response.use {
                            if (!it.isSuccessful || it.body.source().request(512L * 1024 + 1)) null
                            else guideResponse(it.body.string())
                        }
                    }.getOrNull()
                    finish(call, text)
                }

                private fun finish(finished: Call, answer: String?) {
                    synchronized(this@GuideCalls) {
                        if (pending[id] !== finished) return
                        pending.remove(id)
                    }
                    owner.answer(answer?.takeIf { !closed && running() && owner.allowed() })
                }
            })
        } catch (_: Exception) {
            pending.remove(id)
            call.cancel()
            return false
        }
        return true
    }

    @Synchronized
    fun cancel(id: String) {
        pending.remove(id)?.cancel()
    }

    @Synchronized
    override fun close() {
        closed = true
        pending.values.forEach { it.cancel() }
        pending.clear()
    }
}

/** Fixed, tool-free Chat Completions envelope. Never merge user data into the request. */
internal fun guidePayload(provider: Provider, input: JSONObject, image: GuideImage? = null): JSONObject? {
    val model = input.opt("model") as? String ?: return null
    val effort = input.opt("effort") as? String ?: return null
    val prompt = input.opt("prompt") as? String ?: return null
    if (!PhoneProtocol.modelId.matches(model) || "://" in model || (effort.isNotEmpty() && effort !in allowedReasoningEfforts) ||
        prompt.length !in 2..4000 || prompt.isBlank()
    ) return null
    val messages = JSONArray()
        .put(JSONObject().put("role", "system").put("content", GUIDE_INSTRUCTIONS))
        .put(JSONObject().put("role", "user").put("content", image?.content(prompt) ?: prompt))
    val body = JSONObject().put("model", model).put("stream", false).put("messages", messages)
    if (provider.url.host == "api.openai.com") body.put("store", false)
    if (effort.isEmpty()) return body
    when (provider.url.host) {
        "api.deepseek.com" -> {
            body.put("thinking", JSONObject().put("type", if (effort == "none") "disabled" else "enabled"))
            if (effort != "none") body.put("reasoning_effort", effort)
        }
        "openrouter.ai" -> body.put("reasoning", JSONObject().put("effort", effort))
        else -> body.put("reasoning_effort", effort)
    }
    return body
}

internal fun guideResponse(body: String): String? {
    val choice = JSONObject(body).optJSONArray("choices")?.takeIf { it.length() == 1 }?.optJSONObject(0) ?: return null
    if (choice.opt("finish_reason") != "stop") return null
    val message = choice.optJSONObject("message") ?: return null
    if (message.opt("role") != "assistant" || !message.isNull("function_call") || !message.isNull("refusal") ||
        !message.isNull("tool_calls") && message.optJSONArray("tool_calls")?.length() != 0
    ) return null
    return (message.opt("content") as? String)?.trim()?.takeIf { it.length in 1..6000 }
}
