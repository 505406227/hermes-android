package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class DashboardServer(
    val origin: HttpUrl,
) {
    init {
        require(
            origin.isHttps &&
                origin.encodedUsername.isEmpty() &&
                origin.encodedPassword.isEmpty() &&
                origin.encodedPath == "/" &&
                origin.query == null &&
                origin.fragment == null,
        )
    }

    // The trailing slash is part of the existing Keystore AAD and preference key.
    val originKey: String get() = origin.toString()
    val display: String get() = originKey.removeSuffix("/")
}

internal sealed interface DashboardServerInput {
    data class Valid(
        val server: DashboardServer,
    ) : DashboardServerInput

    data class Invalid(
        val message: String,
        val suggestion: DashboardServer? = null,
    ) : DashboardServerInput
}

private val serverAuthority = Regex("""(?:\[[0-9a-fA-F:.]+\]|[^:/\[\]@%]+)(?::[0-9]+)?""")
private val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

private fun isDecimalOctet(label: String): Boolean {
    val number = label.toIntOrNull() ?: return false
    return number in 0..255 && number.toString() == label
}

/** Only interactive entry accepts an omitted HTTPS scheme. Stored and discovered origins stay strict. */
internal fun enteredDashboardAddress(input: String): DashboardServerInput =
    parseDashboardServer(if (input.isEmpty() || "://" in input) input else "https://$input")

internal fun parseDashboardServer(input: String): DashboardServerInput {
    if (input.isEmpty()) return DashboardServerInput.Invalid("请输入服务器地址。")
    if (input.any { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT }) {
        return DashboardServerInput.Invalid("地址不能包含空格、换行或隐藏字符。")
    }
    if (!input.startsWith("https://", ignoreCase = true)) return DashboardServerInput.Invalid("服务器地址必须以 https:// 开头。")
    if ('\\' in input) return DashboardServerInput.Invalid("服务器地址不能包含反斜线。")
    if ('?' in input || '#' in input) return DashboardServerInput.Invalid("请去掉地址中的查询参数或片段。")

    // Check the raw path first. HttpUrl would otherwise turn /a/.. and /%2e into /.
    val afterScheme = input.substring("https://".length)
    val authority = afterScheme.substringBefore('/')
    if ('@' in authority) return DashboardServerInput.Invalid("请去掉地址中的用户名和密码。")
    val invalidHost = DashboardServerInput.Invalid("请输入有效的主机名或 IP 地址，端口须在 1 到 65535 之间。")
    if (!serverAuthority.matches(authority)) return invalidHost
    val root = "https://$authority/".toHttpUrlOrNull() ?: return invalidHost
    if (root == phoneOrigin) return invalidHost
    if (':' !in root.host) {
        val host = root.host.removeSuffix(".")
        val labels = host.split('.')
        if (host.length > 253 || labels.any { !dnsLabel.matches(it) }) return invalidHost
        // Other numeric forms can resolve differently across devices.
        if (host.all { it in '0'..'9' || it == '.' } && (labels.size != 4 || !labels.all(::isDecimalOctet))) return invalidHost
    }
    val server = DashboardServer(root)
    val path = afterScheme.substring(authority.length)
    if (path.isNotEmpty() && path != "/") {
        return DashboardServerInput.Invalid("请填写 Webapp 的 HTTPS 根地址。要使用下面的地址吗？", server)
    }
    return DashboardServerInput.Valid(server)
}

internal class DashboardServerStore(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(context.getSharedPreferences("dashboard_servers", Context.MODE_PRIVATE))

    val servers: List<DashboardServer>
        get() =
            prefs
                .getString("servers", null)
                .orEmpty()
                .lineSequence()
                .filter { it.isNotEmpty() }
                .mapNotNull { (parseDashboardServer(it) as? DashboardServerInput.Valid)?.server }
                .distinct()
                .toList()

    val active: DashboardServer?
        get() = prefs.getString("active", null)?.let { key -> servers.firstOrNull { it.originKey == key } }

    fun label(server: DashboardServer): String? = prefs.getString("label." + server.originKey, null)

    fun rename(
        server: DashboardServer,
        input: String,
    ): Boolean =
        synchronized(prefs) {
            val name = input.trim()
            if (server !in servers || name.length > 64 || input.any { it.isISOControl() || it.category == CharCategory.FORMAT }) {
                return@synchronized false
            }
            val key = "label." + server.originKey
            prefs.commitOrRestore(mapOf(key to name.ifEmpty { null }))
        }

    fun lastProvider(server: DashboardServer): String? = prefs.getString("last-provider." + server.originKey, null)

    fun recordProvider(
        server: DashboardServer,
        provider: String,
    ) {
        if (server in servers && nativeProfileName.matches(provider)) {
            prefs.edit { putString("last-provider." + server.originKey, provider) }
        }
    }

    /** Remember the explicit choice and its origin together. A new install starts with no active server. */
    fun select(server: DashboardServer) {
        synchronized(prefs) {
            val saved = (servers + server).distinct()
            prefs.edit {
                putString("servers", saved.joinToString("\n") { it.originKey })
                putString("active", server.originKey)
            }
        }
    }

    /** Save an additional HTTPS server without switching away from the currently active server. */
    fun add(server: DashboardServer) {
        synchronized(prefs) {
            val saved = (servers + server).distinct()
            prefs.edit { putString("servers", saved.joinToString("\n") { it.originKey }) }
        }
    }

    fun deselect() {
        synchronized(prefs) { prefs.edit { remove("active") } }
    }

    /** Forget the address in this list. Credentials and account files have independent lifetimes. */
    fun remove(server: DashboardServer) {
        synchronized(prefs) {
            val saved = servers - server
            // A stopped process can lose an asynchronous address removal after the credential was already cleared.
            val fields =
                mutableMapOf<String, String?>(
                    "servers" to saved.joinToString("\n") { it.originKey },
                    "last-provider.${server.originKey}" to null,
                    "label.${server.originKey}" to null,
                )
            if (prefs.getString("active", null) == server.originKey) fields["active"] = null
            check(prefs.commitOrRestore(fields)) { "未能保存服务器列表" }
        }
    }
}
