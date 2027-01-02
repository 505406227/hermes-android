package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal enum class DashboardTransportSecurity(
    val badgeLabel: String,
    val isEncrypted: Boolean,
    val requiresExplicitConfirmation: Boolean,
) {
    HTTPS("HTTPS", isEncrypted = true, requiresExplicitConfirmation = false),
    TAILSCALE_HTTP_UNENCRYPTED("Tailscale HTTP · 明文", isEncrypted = false, requiresExplicitConfirmation = true),
    LAN_HTTP_UNENCRYPTED("局域网 HTTP · 明文", isEncrypted = false, requiresExplicitConfirmation = true),
}

internal fun isTailscaleDnsHost(host: String): Boolean {
    val clean = host.lowercase().removeSuffix(".")
    if (!clean.endsWith(".ts.net") || clean.length <= ".ts.net".length) return false
    val labels = clean.split('.')
    return labels.size >= 3 && labels.all { dnsLabel.matches(it) }
}

internal fun isPrivateLanOrTailscaleIpv4(host: String): Boolean {
    val clean = host.removeSuffix(".")
    val labels = clean.split('.')
    if (labels.size != 4 || !labels.all(::isDecimalOctet)) return false
    val a = labels[0].toInt()
    val b = labels[1].toInt()
    return when {
        a == 10 -> true // 10.0.0.0/8 (RFC 1918)
        a == 100 && b in 64..127 -> true // 100.64.0.0/10 (RFC 6598 / Tailscale CGNAT)
        a == 172 && b in 16..31 -> true // 172.16.0.0/12 (RFC 1918)
        a == 192 && b == 168 -> true // 192.168.0.0/16 (RFC 1918)
        else -> false
    }
}

internal fun isPrivateLanOrTailscaleHost(host: String): Boolean = isTailscaleDnsHost(host) || isPrivateLanOrTailscaleIpv4(host)

internal fun isAllowedDashboardOrigin(origin: HttpUrl): Boolean =
    (origin.isHttps || (origin.scheme == "http" && isPrivateLanOrTailscaleHost(origin.host))) &&
        origin.encodedUsername.isEmpty() &&
        origin.encodedPassword.isEmpty() &&
        origin.encodedPath == "/" &&
        origin.query == null &&
        origin.fragment == null &&
        origin != phoneOrigin

internal data class DashboardServer(
    val origin: HttpUrl,
) {
    init {
        require(isAllowedDashboardOrigin(origin))
    }

    // The trailing slash is part of the existing Keystore AAD and preference key.
    val originKey: String get() = origin.toString()
    val display: String get() = originKey.removeSuffix("/")
    val isCleartextHttp: Boolean get() = !origin.isHttps
    val transportSecurity: DashboardTransportSecurity
        get() =
            when {
                origin.isHttps -> DashboardTransportSecurity.HTTPS
                isTailscaleDnsHost(origin.host) || origin.host.startsWith("100.") ->
                    DashboardTransportSecurity.TAILSCALE_HTTP_UNENCRYPTED
                else -> DashboardTransportSecurity.LAN_HTTP_UNENCRYPTED
            }
    val transportBadgeText: String get() = transportSecurity.badgeLabel
    val transportSecurityNotice: String?
        get() =
            when (transportSecurity) {
                DashboardTransportSecurity.HTTPS -> null
                DashboardTransportSecurity.TAILSCALE_HTTP_UNENCRYPTED ->
                    "当前使用 Tailscale 内网明文 HTTP 连接（未启用 TLS），请确认仅在受信任的 Tailscale 设备间使用。"
                DashboardTransportSecurity.LAN_HTTP_UNENCRYPTED ->
                    "当前使用局域网私有 IP 明文 HTTP 连接（未启用 TLS），请确认处于受信任的内网环境。"
            }
}

internal sealed interface DashboardServerInput {
    data class Valid(
        val server: DashboardServer,
        val transportSecurity: DashboardTransportSecurity = server.transportSecurity,
    ) : DashboardServerInput

    data class Invalid(
        val message: String,
        val suggestion: DashboardServer? = null,
        val requiresHttpConfirmation: Boolean = false,
    ) : DashboardServerInput
}

private val serverAuthority = Regex("""(?:\[[0-9a-fA-F:.]+\]|[^:/\[\]@%]+)(?::[0-9]+)?""")
private val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

private fun isDecimalOctet(label: String): Boolean {
    val number = label.toIntOrNull() ?: return false
    return number in 0..255 && number.toString() == label
}

/**
 * Only interactive entry accepts an omitted HTTPS scheme (always defaulting to `https://` for
 * both public and private hosts). Cleartext `http://` requires explicit scheme entry AND explicit
 * user confirmation for private LAN (`10.x`, `172.16-31.x`, `192.168.x`) or Tailscale
 * (`100.64.0.0/10`, `*.ts.net`) hosts.
 */
internal fun enteredDashboardAddress(
    input: String,
    allowConfirmedPrivateHttp: Boolean = false,
): DashboardServerInput =
    parseDashboardServer(
        input = if (input.isEmpty() || "://" in input) input else "https://$input",
        allowConfirmedPrivateHttp = allowConfirmedPrivateHttp,
    )

internal fun parseDashboardServer(
    input: String,
    allowConfirmedPrivateHttp: Boolean = false,
): DashboardServerInput {
    if (input.isEmpty()) return DashboardServerInput.Invalid("请输入服务器地址。")
    if (input.any { it.isWhitespace() || it.isISOControl() || it.category == CharCategory.FORMAT }) {
        return DashboardServerInput.Invalid("地址不能包含空格、换行或隐藏字符。")
    }
    val isHttpsInput = input.startsWith("https://", ignoreCase = true)
    val isHttpInput = input.startsWith("http://", ignoreCase = true)
    if (!isHttpsInput && !isHttpInput) {
        return DashboardServerInput.Invalid("服务器地址必须以 https:// 开头（局域网私有 IP 或 *.ts.net 支持确认后使用 http://）。")
    }
    if ('\\' in input) return DashboardServerInput.Invalid("服务器地址不能包含反斜线。")
    if ('?' in input || '#' in input) return DashboardServerInput.Invalid("请去掉地址中的查询参数或片段。")

    val scheme = if (isHttpsInput) "https" else "http"
    val schemePrefixLen = if (isHttpsInput) "https://".length else "http://".length
    // Check the raw path first. HttpUrl would otherwise turn /a/.. and /%2e into /.
    val afterScheme = input.substring(schemePrefixLen)
    val authority = afterScheme.substringBefore('/')
    if ('@' in authority) return DashboardServerInput.Invalid("请去掉地址中的用户名和密码。")
    val invalidHost = DashboardServerInput.Invalid("请输入有效的主机名或 IP 地址，端口须在 1 到 65535 之间。")
    if (!serverAuthority.matches(authority)) return invalidHost
    val root = "$scheme://$authority/".toHttpUrlOrNull() ?: return invalidHost
    if (root == phoneOrigin) return invalidHost
    if (':' !in root.host) {
        val host = root.host.removeSuffix(".")
        val labels = host.split('.')
        if (host.length > 253 || labels.any { !dnsLabel.matches(it) }) return invalidHost
        // Other numeric forms can resolve differently across devices.
        if (host.all { it in '0'..'9' || it == '.' } && (labels.size != 4 || !labels.all(::isDecimalOctet))) return invalidHost
    }
    if (isHttpInput) {
        if (!isPrivateLanOrTailscaleHost(root.host)) {
            val httpsSuggestion =
                "https://$authority/"
                    .toHttpUrlOrNull()
                    ?.takeIf { it != phoneOrigin && isAllowedDashboardOrigin(it) }
                    ?.let(::DashboardServer)
            return DashboardServerInput.Invalid(
                message = "公网或本机回环地址不支持明文 http://，请改用 https://（仅局域网私有 IP 或 *.ts.net 支持确认后使用 http://）。",
                suggestion =
                    httpsSuggestion.takeIf {
                        root.host !in setOf("127.0.0.1", "localhost", "::1") && !root.host.startsWith("127.")
                    },
                requiresHttpConfirmation = false,
            )
        }
        val server = DashboardServer(root)
        val path = afterScheme.substring(authority.length)
        if (path.isNotEmpty() && path != "/") {
            return DashboardServerInput.Invalid(
                message = "要改用服务器的 HTTP 根地址吗？",
                suggestion = server,
                requiresHttpConfirmation = !allowConfirmedPrivateHttp,
            )
        }
        if (!allowConfirmedPrivateHttp) {
            return DashboardServerInput.Invalid(
                message = server.transportSecurityNotice ?: "明文 HTTP 连接须经确认后使用。",
                suggestion = server,
                requiresHttpConfirmation = true,
            )
        }
        return DashboardServerInput.Valid(server, server.transportSecurity)
    }
    val server = DashboardServer(root)
    val path = afterScheme.substring(authority.length)
    if (path.isNotEmpty() && path != "/") {
        return DashboardServerInput.Invalid("要改用服务器的 HTTPS 根地址吗？", server)
    }
    return DashboardServerInput.Valid(server, DashboardTransportSecurity.HTTPS)
}

internal data class GatewayStartupPolicySnapshot(
    val mode: GatewayLaunchMode,
    val primaryOrigin: String? = null,
    val lastUsedOrigin: String? = null,
)

internal fun normalizeGatewayStartupOriginKey(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val parsed = parseDashboardServer(trimmed, allowConfirmedPrivateHttp = false) as? DashboardServerInput.Valid ?: return null
    return parsed.server.takeUnless { it.isCleartextHttp }?.originKey
}

internal class DashboardServerStore(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(context.getSharedPreferences("dashboard_servers", Context.MODE_PRIVATE))

    private fun safeString(key: String): String? =
        try {
            prefs.getString(key, null)
        } catch (_: ClassCastException) {
            null
        }

    private fun confirmedHttpOriginsLocked(): Set<String> =
        safeString("confirmed_http")
            .orEmpty()
            .lineSequence()
            .filter(String::isNotEmpty)
            .toSet()

    fun isHttpConfirmed(server: DashboardServer): Boolean =
        !server.isCleartextHttp || synchronized(prefs) { server.originKey in confirmedHttpOriginsLocked() }

    fun confirmPrivateHttp(server: DashboardServer) {
        require(server.isCleartextHttp && isPrivateLanOrTailscaleHost(server.origin.host)) {
            "仅支持为局域网私有 IP 或 Tailscale 主机确认明文 HTTP。"
        }
        synchronized(prefs) {
            val updated = (confirmedHttpOriginsLocked() + server.originKey).sorted()
            prefs.edit { putString("confirmed_http", updated.joinToString("\n")) }
        }
    }

    val servers: List<DashboardServer>
        get() =
            synchronized(prefs) {
                val confirmedHttp = confirmedHttpOriginsLocked()
                safeString("servers")
                    .orEmpty()
                    .lineSequence()
                    .filter { it.isNotEmpty() }
                    .mapNotNull { raw ->
                        (parseDashboardServer(raw, allowConfirmedPrivateHttp = raw in confirmedHttp) as? DashboardServerInput.Valid)?.server
                    }.distinct()
                    .toList()
            }

    val active: DashboardServer?
        get() = safeString("active")?.let { key -> servers.firstOrNull { it.originKey == key } }

    fun label(server: DashboardServer): String? = safeString("label." + server.originKey)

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

    fun lastProvider(server: DashboardServer): String? = safeString("last-provider." + server.originKey)

    fun recordProvider(
        server: DashboardServer,
        provider: String,
    ) {
        if (server in servers && nativeProfileName.matches(provider)) {
            prefs.edit { putString("last-provider." + server.originKey, provider) }
        }
    }

    /** Remember the explicit choice and its origin together. A new install starts with no active server. */
    fun select(
        server: DashboardServer,
        confirmPrivateHttp: Boolean = false,
    ) {
        synchronized(prefs) {
            val confirmedHttp = confirmedHttpOriginsLocked()
            if (server.isCleartextHttp && !confirmPrivateHttp && server.originKey !in confirmedHttp) {
                throw IllegalStateException("私有网络明文 HTTP 服务器须先经用户显式确认。")
            }
            val nextConfirmed = if (server.isCleartextHttp) (confirmedHttp + server.originKey).sorted() else confirmedHttp.sorted()
            val saved = (servers + server).distinct()
            prefs.edit {
                putString("confirmed_http", nextConfirmed.joinToString("\n"))
                putString("servers", saved.joinToString("\n") { it.originKey })
                putString("active", server.originKey)
            }
        }
    }

    /** Save an additional server without switching away from the currently active server. */
    fun add(
        server: DashboardServer,
        confirmPrivateHttp: Boolean = false,
    ) {
        synchronized(prefs) {
            val confirmedHttp = confirmedHttpOriginsLocked()
            if (server.isCleartextHttp && !confirmPrivateHttp && server.originKey !in confirmedHttp) {
                throw IllegalStateException("私有网络明文 HTTP 服务器须先经用户显式确认。")
            }
            val nextConfirmed = if (server.isCleartextHttp) (confirmedHttp + server.originKey).sorted() else confirmedHttp.sorted()
            val saved = (servers + server).distinct()
            prefs.edit {
                putString("confirmed_http", nextConfirmed.joinToString("\n"))
                putString("servers", saved.joinToString("\n") { it.originKey })
            }
        }
    }

    fun deselect() {
        synchronized(prefs) { prefs.edit { remove("active") } }
    }

    fun saveLaunchPolicy(snapshot: GatewayStartupPolicySnapshot) {
        val primaryOrigin = normalizeGatewayStartupOriginKey(snapshot.primaryOrigin)
        val lastUsedOrigin = normalizeGatewayStartupOriginKey(snapshot.lastUsedOrigin)
        synchronized(prefs) {
            prefs.edit {
                putString(LAUNCH_MODE_KEY, snapshot.mode.wireValue)
                if (primaryOrigin != null) {
                    putString(LAUNCH_PRIMARY_ORIGIN_KEY, primaryOrigin)
                } else {
                    remove(LAUNCH_PRIMARY_ORIGIN_KEY)
                }
                if (lastUsedOrigin != null) {
                    putString(LAUNCH_LAST_USED_ORIGIN_KEY, lastUsedOrigin)
                } else {
                    remove(LAUNCH_LAST_USED_ORIGIN_KEY)
                }
            }
        }
    }

    fun launchPolicy(): GatewayStartupPolicySnapshot? =
        synchronized(prefs) {
            val rawMode = safeString(LAUNCH_MODE_KEY)?.trim()?.takeIf(String::isNotEmpty) ?: return@synchronized null
            val mode =
                when (rawMode.lowercase()) {
                    "last-used", "last_used" -> GatewayLaunchMode.LAST_USED
                    "primary", "default" -> GatewayLaunchMode.PRIMARY
                    else -> return@synchronized null
                }
            val rawPrimary = safeString(LAUNCH_PRIMARY_ORIGIN_KEY)
            val rawLastUsed = safeString(LAUNCH_LAST_USED_ORIGIN_KEY)
            val primaryOrigin = normalizeGatewayStartupOriginKey(rawPrimary)
            val lastUsedOrigin = normalizeGatewayStartupOriginKey(rawLastUsed)
            val clearPrimary = rawPrimary != null && primaryOrigin == null
            val clearLastUsed = rawLastUsed != null && lastUsedOrigin == null
            if (clearPrimary || clearLastUsed) {
                prefs.edit {
                    if (clearPrimary) remove(LAUNCH_PRIMARY_ORIGIN_KEY)
                    if (clearLastUsed) remove(LAUNCH_LAST_USED_ORIGIN_KEY)
                }
            }
            GatewayStartupPolicySnapshot(
                mode = mode,
                primaryOrigin = primaryOrigin,
                lastUsedOrigin = lastUsedOrigin,
            )
        }

    fun resolveStartupServer(
        servers: List<DashboardServer>,
        active: DashboardServer?,
        policy: GatewayStartupPolicySnapshot?,
        hasCredentials: (DashboardServer) -> Boolean,
    ): DashboardServer? {
        // Never override fresh install, phone local mode, or reject-cleartext invariants.
        if (active == null || active.isCleartextHttp) return null
        if (policy == null) return active
        val normalizedPrimary = normalizeGatewayStartupOriginKey(policy.primaryOrigin)
        val normalizedLastUsed = normalizeGatewayStartupOriginKey(policy.lastUsedOrigin)
        if (normalizedPrimary == null && normalizedLastUsed == null) return active
        val eligible =
            servers
                .distinct()
                .filter { !it.isCleartextHttp && hasCredentials(it) }
        if (eligible.isEmpty()) return active
        val eligibleByOrigin = eligible.associateBy { it.originKey }
        val primaryEligible = normalizedPrimary != null && normalizedPrimary in eligibleByOrigin
        val lastUsedEligible = normalizedLastUsed != null && normalizedLastUsed in eligibleByOrigin
        if (!primaryEligible && !lastUsedEligible) return active
        val registry =
            GatewayConnectionsRegistry(
                connections =
                    eligible.map { server ->
                        SavedGatewayConnection(
                            id = server.originKey,
                            label = server.display,
                            kind = GatewayConnectionKind.URL,
                            url = server.display,
                            isPrimary = server.originKey == normalizedPrimary,
                            hasToken = true,
                        )
                    },
                primaryId = normalizedPrimary,
                lastUsedId = normalizedLastUsed,
                launchMode = policy.mode,
            )
        val resolved =
            GatewayLaunchResolver.resolveStartupTarget(
                registry = registry,
                localFallbackId = active.originKey,
            ) ?: return active
        return eligibleByOrigin[resolved.id] ?: active
    }

    /** Forget the address in this list. Credentials and account files have independent lifetimes. */
    fun remove(server: DashboardServer) {
        synchronized(prefs) {
            val saved = servers - server
            val nextConfirmed = (confirmedHttpOriginsLocked() - server.originKey).sorted()
            // A stopped process can lose an asynchronous address removal after the credential was already cleared.
            val fields =
                mutableMapOf<String, String?>(
                    "servers" to saved.joinToString("\n") { it.originKey },
                    "confirmed_http" to nextConfirmed.joinToString("\n").ifEmpty { null },
                    "last-provider.${server.originKey}" to null,
                    "label.${server.originKey}" to null,
                )
            if (safeString("active") == server.originKey) fields["active"] = null
            if (normalizeGatewayStartupOriginKey(safeString(LAUNCH_PRIMARY_ORIGIN_KEY)) == server.originKey) {
                fields[LAUNCH_PRIMARY_ORIGIN_KEY] = null
            }
            if (normalizeGatewayStartupOriginKey(safeString(LAUNCH_LAST_USED_ORIGIN_KEY)) == server.originKey) {
                fields[LAUNCH_LAST_USED_ORIGIN_KEY] = null
            }
            check(prefs.commitOrRestore(fields)) { "未能保存服务器列表" }
        }
    }

    private companion object {
        const val LAUNCH_MODE_KEY = "gateway_launch_mode"
        const val LAUNCH_PRIMARY_ORIGIN_KEY = "gateway_launch_primary_origin"
        const val LAUNCH_LAST_USED_ORIGIN_KEY = "gateway_launch_last_used_origin"
    }
}
