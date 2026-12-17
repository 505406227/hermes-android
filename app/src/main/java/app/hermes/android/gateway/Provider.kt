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
) {
    init {
        if (account != null) require(key.isEmpty() && route == null && url == account.url)
    }

    override fun toString() = "Provider"

    fun edit(
        destination: HttpUrl,
        selected: String,
        credential: String,
        name: String,
    ): Provider =
        copy(
            url = destination,
            model = selected,
            key = credential,
            label = name,
            route = route.takeIf { destination == url && credential == key },
        )

    fun summary(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("label", label)
            .put("base", url.toString())
            .put("model", model)
            .put("hasKey", key.isNotEmpty())
            .put("account", account?.slug)

    fun encode(via: RelayRoute? = route): JSONObject =
        summary().put("key", key).apply {
            if (via != null) put("port", via.port).put("grant", via.grant)
        }

    companion object {
        fun decode(stored: JSONObject): Provider =
            Provider(
                checkNotNull(PhoneProtocol.endpoint(stored.getString("base"))),
                stored.getString("model").also { require(PhoneProtocol.modelId.matches(it) || it.isEmpty() && stored.has("account")) },
                stored.getString("key"),
                stored.getString("id").also { require(PhoneProtocol.instance.matches(it)) },
                stored.getString("label"),
                if (stored.has("port")) RelayRoute(stored.getInt("port"), stored.getString("grant")) else null,
                if (stored.has("account")) requireNotNull(AccountProvider.forId(stored.getString("account"))) else null,
            )
    }
}
