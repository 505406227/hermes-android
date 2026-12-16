package app.hermes.android.gateway

import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** The credential stays inside the runtime service, even during setup. */
internal object ProviderModels {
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
            val id = ((item.opt("id") ?: item.opt("name") ?: item.opt("model")) as? String)?.trim() ?: continue
            if (PhoneProtocol.modelId.matches(id) && found.add(id)) chars += id.length + 4
            if (chars >= 90000) break
        }
        return found.toList()
    }

    fun request(entry: Provider): Request {
        val url = entry.url.newBuilder().addPathSegment("models")
        val request = Request.Builder()
        if (entry.url.host == "api.anthropic.com" && entry.url.encodedPath == "/v1") {
            url.addQueryParameter("limit", "1000")
            request.header("anthropic-version", "2026-10-21")
        }
        if (entry.key.isNotEmpty()) request.header("Authorization", "Bearer " + entry.key)
        return request.url(url.build()).build()
    }

    fun list(entry: Provider): List<String> {
        return http.newCall(request(entry)).execute().use {
            if (!it.isSuccessful || it.body.source().request(8L * 1024 * 1024 + 1)) return emptyList()
            decode(it.body.string())
        }
    }
}
