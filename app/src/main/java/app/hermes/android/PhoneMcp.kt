package app.hermes.android

import android.content.Context
import app.hermes.android.gateway.PublicLinks
import app.hermes.android.gateway.ToolHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal data class PhoneServer(val name: String, val host: String, val enabled: Boolean)

internal fun parsePhoneServers(payload: JSONObject): List<PhoneServer> {
    val entries = payload.getJSONArray("servers")
    return buildList {
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            if (entry.optString("source") != "config" || entry.optString("transport") != "http") continue
            val name = entry.optString("name")
            if (!nativeProfileName.matches(name)) continue
            val address = PublicLinks.url(entry.optString("url")) ?: continue
            add(PhoneServer(name, address.host, entry.optBoolean("enabled", true)))
        }
    }
}

/** Only the phone's own ticketed connection can edit its default profile. */
internal class PhoneMcp(context: Context, private val api: Api) {
    private val access = requireNotNull(api.phone)
    private val hosts = ToolHosts(context.applicationContext)
    private val lock = Mutex()

    private fun request(method: String, route: String, data: JSONObject? = null): JSONObject {
        val endpoint = checkNotNull(phoneOrigin.resolve("/api/mcp/servers$route"))
        val body = data?.toString()?.toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(endpoint).method(method, body).build()
        return access.client.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) throw ApiException("无权查看 MCP 服务", response.code)
            check(response.isSuccessful && !response.body.source().request(4_194_305))
            JSONObject(response.body.string())
        }
    }

    private suspend fun <T> io(work: () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { check(access.identity != null); work() }
    }

    // The save is authoritative. If the current connection is lost, Hermes reconciles
    // the saved configuration on the next attach. Do not replay a successful POST.
    private suspend fun applyChange(work: () -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(access.identity != null)
            work()
            try {
                api.nativeGateway.refreshPhoneTools()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }

    suspend fun list() = io { parsePhoneServers(request("GET", "")) }

    suspend fun add(name: String, address: String, secret: String) = applyChange {
        require(nativeProfileName.matches(name))
        val target = requireNotNull(PublicLinks.url(address))
        require(target.query == null && secret.length <= 2048 && secret.none(Char::isISOControl))
        val existing = parsePhoneServers(request("GET", ""))
        require(existing.none { it.name == name })
        hosts.update(name, target.host)
        val data = JSONObject().put("name", name).put("url", target.toString())
        if (secret.isBlank()) data.put("auth", "none") else data.put("auth", "header").put("bearer_token", secret)
        try {
            check(request("POST", "", data).optString("name") == name)
        } catch (failure: Exception) {
            if (failure.isBotPermissionDenied()) {
                runCatching { hosts.update(name, null) }
                throw failure
            }
            // A response can be lost after a successful save.
            val saved = runCatching { parsePhoneServers(request("GET", "")).any { it.name == name && it.host == target.host } }
            if (saved.getOrNull() == false) runCatching { hosts.update(name, null) }
            if (saved.getOrNull() != true) throw failure
        }
    }

    suspend fun toggle(server: PhoneServer, enabled: Boolean) = applyChange {
        require(nativeProfileName.matches(server.name))
        if (enabled) hosts.update(server.name, server.host)
        check(request("PUT", "/${server.name}/enabled", JSONObject().put("enabled", enabled)).optBoolean("ok"))
        if (!enabled) hosts.update(server.name, null)
    }

    suspend fun remove(server: PhoneServer) = applyChange {
        require(nativeProfileName.matches(server.name))
        check(request("DELETE", "/${server.name}").optBoolean("ok"))
        hosts.update(server.name, null)
    }

    suspend fun tools(server: PhoneServer): List<String> = io {
        require(server.enabled && nativeProfileName.matches(server.name))
        hosts.update(server.name, server.host)
        val reply = request("POST", "/${server.name}/test?refresh=true", JSONObject())
        check(reply.optBoolean("ok"))
        val rows = reply.optJSONArray("tools") ?: JSONArray()
        List(rows.length()) { i -> rows.optJSONObject(i)?.optString("name") ?: rows.optString(i) }
            .filter { it.length in 1..128 && it.none(Char::isISOControl) }
    }
}
