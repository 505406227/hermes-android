package app.hermes.android

import android.content.Context
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.Immutable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private val HOSTED_CONNECTOR_SLUG_REGEX = Regex("^[a-z0-9][a-z0-9_-]*$")
private val HOSTED_CONNECTOR_ALIAS_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,31}$")
private val HOSTED_POLICY_REVISION_REGEX = Regex("^[0-7][0-9A-HJKMNP-TV-Z]{25}$")

internal fun isValidHostedConnectorSlug(slug: String): Boolean = HOSTED_CONNECTOR_SLUG_REGEX.matches(slug.trim())

internal fun isValidHostedConnectorAlias(alias: String): Boolean = HOSTED_CONNECTOR_ALIAS_REGEX.matches(alias.trim())

internal fun isValidHostedPolicyRevision(revision: String): Boolean = HOSTED_POLICY_REVISION_REGEX.matches(revision.trim())

/**
 * Validates OAuth connect URLs for Custom Tabs: strictly HTTPS, no embedded credentials, no control chars.
 */
internal fun safeHostedConnectorAuthUrl(raw: String?): HttpUrl? {
    val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) } ?: return null
    val parsed = trimmed.toHttpUrlOrNull() ?: return null
    return parsed.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
}

internal fun launchHostedConnectorAuthTab(
    context: Context,
    url: HttpUrl,
): Boolean =
    runCatching {
        CustomTabsIntent.Builder().build().launchUrl(context, Uri.parse(url.toString()))
        true
    }.getOrDefault(false)

internal fun interface HostedConnectorRpcCaller {
    suspend fun call(
        method: String,
        params: JSONObject,
        beforeSend: () -> Unit,
    ): JSONObject

    companion object {
        fun fromConnection(connection: NativeGatewayConnection): HostedConnectorRpcCaller =
            HostedConnectorRpcCaller { method, params, beforeSend ->
                connection.call(method, params, beforeSend)
            }
    }
}

/** Matches upstream `tui_gateway/contracts/connectors.py::ConnectorErrorReason` (24 reasons). */
internal enum class HostedConnectorErrorReason(
    val wireValue: String,
    val userHint: String,
) {
    INVALID_PARAMS("INVALID_PARAMS", "参数无效，请检查连接器标识或别名格式"),
    NOT_OWNER("NOT_OWNER", "会话所有权已变化，请刷新页面"),
    UNSUPPORTED_RUNTIME("UNSUPPORTED_RUNTIME", "当前会话运行在远端算力主机上，请在对应主机管理连接器"),
    CONNECTOR_REQUEST_FAILED("CONNECTOR_REQUEST_FAILED", "连接器请求失败，请重试"),
    INVALID_CONNECTOR_RESPONSE("INVALID_CONNECTOR_RESPONSE", "连接器服务返回了无效数据"),
    UNKNOWN_TARGET("UNKNOWN_TARGET", "未找到对应的连接目标"),
    LINK_STILL_VALID("LINK_STILL_VALID", "已有生效中的授权链接，请直接打开继续完成授权"),
    REISSUE_REFUSED("REISSUE_REFUSED", "当前目标无法重新发起授权"),
    UNKNOWN_OPERATION("UNKNOWN_OPERATION", "该授权流程已不存在或已过期"),
    INVALID_ANSWER("INVALID_ANSWER", "提交的确认结果无效"),
    NEEDS_NOUS_AUTH("NEEDS_NOUS_AUTH", "请先登录 Nous 账号后再使用托管连接器"),
    CONNECTOR_NOT_FOUND("CONNECTOR_NOT_FOUND", "未找到该连接器"),
    TOOLS_UNAVAILABLE("TOOLS_UNAVAILABLE", "暂时无法读取该连接器的工具列表"),
    CONNECTORS_UNAVAILABLE("CONNECTORS_UNAVAILABLE", "当前服务器未启用托管连接器"),
    CATALOG_UNAVAILABLE("CATALOG_UNAVAILABLE", "连接器目录暂不可用"),
    ACCOUNTS_UNAVAILABLE("ACCOUNTS_UNAVAILABLE", "连接器账号列表暂不可用"),
    CONNECTION_NOT_FOUND("CONNECTION_NOT_FOUND", "未找到该连接账号"),
    POLICY_UNAVAILABLE("POLICY_UNAVAILABLE", "连接器权限策略暂不可用"),
    POLICY_CONFLICT("POLICY_CONFLICT", "权限策略已在其他端变更，请刷新后重试"),
    FORBIDDEN_SCOPE("FORBIDDEN_SCOPE", "当前成员无权修改此连接器权限"),
    ORG_REQUIRED("ORG_REQUIRED", "请先选择组织后再管理连接器规则"),
    ORG_ACCESS_DENIED("ORG_ACCESS_DENIED", "当前账号无权管理该组织的连接器"),
    INVALID_POLICY("INVALID_POLICY", "连接器策略变更无效"),
    ALIAS_TAKEN("ALIAS_TAKEN", "该账号别名已被占用，请换一个名称"),
    ;

    companion object {
        private val byWire = entries.associateBy { it.wireValue }

        fun fromWire(value: String?): HostedConnectorErrorReason? = value?.trim()?.uppercase()?.let(byWire::get)

        fun detectInText(text: String?): HostedConnectorErrorReason? {
            val upper = text?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
            byWire[upper]?.let { return it }
            return entries.firstOrNull { upper.contains(it.wireValue) }
        }
    }
}

internal fun resolveHostedConnectorErrorMessage(
    error: Throwable,
    fallback: String,
): String {
    (error as? NativeGatewayRpcException)
        ?.reason
        ?.let(HostedConnectorErrorReason::fromWire)
        ?.userHint
        ?.let { return it }
    val raw = error.message?.trim().orEmpty()
    HostedConnectorErrorReason.detectInText(raw)?.let { return it.userHint }
    return raw.ifBlank { fallback }
}

internal sealed interface HostedConnectorOwner {
    fun toJson(): JSONObject

    data object Account : HostedConnectorOwner {
        override fun toJson(): JSONObject = JSONObject().put("type", "account")
    }

    data class Session(
        val sessionId: String,
    ) : HostedConnectorOwner {
        init {
            require(sessionId.isNotBlank() && sessionId.none(Char::isISOControl))
        }

        override fun toJson(): JSONObject =
            JSONObject()
                .put("type", "session")
                .put("session_id", sessionId)
    }
}

internal enum class HostedConnectorAccountStatus(
    val wireValue: String,
    val label: String,
) {
    PENDING("pending", "待授权"),
    ACTIVE("active", "已连接"),
    FAILED("failed", "连接失败"),
    EXPIRED("expired", "已过期"),
    REVOKED("revoked", "已撤销"),
    INACTIVE("inactive", "未启用"),
    ;

    companion object {
        fun fromWire(value: String?): HostedConnectorAccountStatus =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: INACTIVE
    }
}

internal enum class HostedConnectorToolFacet(
    val wireValue: String,
    val label: String,
) {
    READ("read", "只读"),
    WRITE("write", "写入"),
    DESTRUCTIVE("destructive", "高危破坏"),
    UNCLASSIFIED("unclassified", "未分类"),
    ;

    companion object {
        fun fromWire(value: String?): HostedConnectorToolFacet =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: UNCLASSIFIED
    }
}

internal enum class HostedConnectorPolicyMode(
    val wireValue: String,
    val label: String,
) {
    UNRESTRICTED("unrestricted", "无限制"),
    DENY_ALL("deny-all", "全部禁止"),
    ALLOW("allow", "仅允许白名单"),
    DENY("deny", "黑名单禁用"),
    ;

    companion object {
        fun fromWire(value: String?): HostedConnectorPolicyMode =
            entries.firstOrNull { it.wireValue.equals(value?.trim(), ignoreCase = true) } ?: UNRESTRICTED
    }
}

@Immutable
internal data class HostedConnectorCatalogItem(
    val slug: String,
    val name: String,
    val description: String,
    val category: String,
    val logoUrl: String? = null,
)

@Immutable
internal data class HostedConnectorStatusRow(
    val connector: String,
    val enabled: Boolean,
    val connected: Boolean,
    val connectionStatus: HostedConnectorAccountStatus? = null,
    val statusReason: String? = null,
    val gatewayDisabledTools: List<String> = emptyList(),
)

@Immutable
internal data class HostedConnectorsListResult(
    val available: Boolean,
    val connectors: List<HostedConnectorStatusRow> = emptyList(),
)

@Immutable
internal data class HostedConnectorAccount(
    val connectionId: String,
    val connector: String,
    val status: HostedConnectorAccountStatus,
    val statusReason: String? = null,
    val label: String,
    val alias: String? = null,
    val active: Boolean,
    val disabled: Boolean = false,
    val createdAt: String = "",
    val updatedAt: String = "",
)

@Immutable
internal data class HostedConnectorAccountRemoval(
    val connectionId: String,
    val connector: String,
    val status: String,
)

@Immutable
internal data class HostedConnectorTool(
    val slug: String,
    val name: String,
    val description: String,
    val facet: HostedConnectorToolFacet,
    val hints: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
    val noAuth: Boolean = false,
    val deprecated: Boolean = false,
)

@Immutable
internal data class HostedConnectorToolsListing(
    val connector: String,
    val toolkitVersion: String = "",
    val etag: String = "",
    val fetchedAt: Double = 0.0,
    val source: String = "cache",
    val stale: Boolean = false,
    val tools: List<HostedConnectorTool> = emptyList(),
)

@Immutable
internal data class HostedConnectorPolicyTags(
    val enable: List<String> = emptyList(),
    val disable: List<String> = emptyList(),
)

@Immutable
internal data class HostedConnectorPolicyBody(
    val mode: HostedConnectorPolicyMode,
    val connectors: List<String> = emptyList(),
    val disabledConnectors: List<String> = emptyList(),
    val disabledToolsByConnector: Map<String, List<String>> = emptyMap(),
    val tags: HostedConnectorPolicyTags? = null,
) {
    fun isConnectorAllowed(slug: String): Boolean =
        when (mode) {
            HostedConnectorPolicyMode.UNRESTRICTED -> true
            HostedConnectorPolicyMode.DENY_ALL -> false
            HostedConnectorPolicyMode.ALLOW -> slug in connectors
            HostedConnectorPolicyMode.DENY -> slug !in disabledConnectors
        }

    fun disabledToolsFor(slug: String): Set<String> = disabledToolsByConnector[slug].orEmpty().toSet()
}

@Immutable
internal data class HostedConnectorPolicyLayer(
    val kind: String,
    val revision: String,
    val body: HostedConnectorPolicyBody,
)

@Immutable
internal data class HostedConnectorPolicyEffective(
    val version: Int = 1,
    val revision: String = "",
    val issuedAtMs: Long = 0L,
    val body: HostedConnectorPolicyBody = HostedConnectorPolicyBody(HostedConnectorPolicyMode.UNRESTRICTED),
)

@Immutable
internal data class HostedConnectorPolicySnapshot(
    val layers: List<HostedConnectorPolicyLayer> = emptyList(),
    val effective: HostedConnectorPolicyEffective = HostedConnectorPolicyEffective(),
) {
    val memberRevision: String
        get() = layers.firstOrNull { it.kind == "member" }?.revision?.takeIf { it.isNotBlank() } ?: effective.revision

    fun withUpdatedMemberPolicy(
        revision: String,
        effective: HostedConnectorPolicyEffective,
    ): HostedConnectorPolicySnapshot {
        val nextRev = revision.trim().ifBlank { effective.revision }
        val hasMember = layers.any { it.kind == "member" }
        val nextLayers =
            if (hasMember) {
                layers.map { layer ->
                    if (layer.kind == "member") layer.copy(revision = nextRev, body = effective.body) else layer
                }
            } else {
                layers + HostedConnectorPolicyLayer(kind = "member", revision = nextRev, body = effective.body)
            }
        return copy(layers = nextLayers, effective = effective)
    }
}

@Immutable
internal data class HostedConnectorPolicyUpdateResult(
    val revision: String,
    val effective: HostedConnectorPolicyEffective,
)

internal sealed interface HostedConnectorPolicyChange {
    fun toJson(): JSONObject

    data class ToggleConnector(
        val connector: String,
        val enabled: Boolean,
    ) : HostedConnectorPolicyChange {
        init {
            require(isValidHostedConnectorSlug(connector)) { "连接器标识无效" }
        }

        override fun toJson(): JSONObject =
            JSONObject()
                .put("type", "connector")
                .put("connector", connector.trim())
                .put("enabled", enabled)
    }

    data class SetDisabledTools(
        val connector: String,
        val disabledTools: List<String>,
    ) : HostedConnectorPolicyChange {
        init {
            require(isValidHostedConnectorSlug(connector)) { "连接器标识无效" }
            require(disabledTools.size <= 2000) { "禁用工具数超出上限" }
        }

        override fun toJson(): JSONObject =
            JSONObject()
                .put("type", "tools")
                .put("connector", connector.trim())
                .put("disabled_tools", JSONArray(disabledTools.map(String::trim).filter(String::isNotEmpty).distinct()))
    }
}

@Immutable
internal data class HostedConnectionTarget(
    val name: String,
    val kind: String,
    val action: String,
    val state: String,
    val resolved: Boolean? = null,
    val detail: String? = null,
    val instructions: String? = null,
    val connectUrl: HttpUrl? = null,
    val connectionId: String? = null,
    val alias: String? = null,
) {
    override fun toString(): String =
        "HostedConnectionTarget(name=$name, kind=$kind, action=$action, state=$state, hasAuthUrl=${connectUrl != null})"
}

@Immutable
internal data class HostedConnectionOperation(
    val opId: String,
    val seq: Long,
    val deadlineAt: Double = 0.0,
    val settled: Boolean = false,
    val settledAt: Double? = null,
    val settledBy: String? = null,
    val targets: List<HostedConnectionTarget> = emptyList(),
    val status: String? = null,
    val note: String? = null,
) {
    /** Monotonic seq reconciliation: older out-of-order `connection.update` frames never roll back state. */
    fun mergeNewer(incoming: HostedConnectionOperation): HostedConnectionOperation {
        if (incoming.opId != opId) return incoming
        if (incoming.seq < seq) return this
        if (incoming.seq == seq && settled && !incoming.settled) return this
        return incoming
    }

    override fun toString(): String = "HostedConnectionOperation(opId=$opId, seq=$seq, settled=$settled, targets=${targets.size})"
}

@Immutable
internal data class HostedConnectionAnswerTarget(
    val name: String,
    val approved: Boolean,
    val detail: String? = null,
    val env: Map<String, String> = emptyMap(),
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("name", name)
            put("status", if (approved) "approved" else "skipped")
            detail?.takeIf { it.isNotBlank() }?.let { put("detail", it) }
            if (env.isNotEmpty()) {
                val envJson = JSONObject()
                env.forEach { (k, v) -> envJson.put(k, v) }
                put("env", envJson)
            }
        }
}

/**
 * Full client for Hermes v1.0.8 Hosted OAuth Connectors (`tui_gateway/methods_connectors.py`
 * and `methods_connectors_account.py`):
 * `connectors.{catalog,list,connect,operation.status,operation.wake,accounts,accounts.rename,accounts.remove,tools,policy.get,policy.set}`
 * and `connection.respond`.
 */
internal class HostedConnectorsClient(
    private val rpc: HostedConnectorRpcCaller,
    private val profile: String? = null,
) {
    private fun profileParams(): JSONObject =
        JSONObject().apply {
            profile?.trim()?.takeIf { it.isNotEmpty() }?.let { put("profile", it) }
        }

    suspend fun fetchCatalog(beforeSend: () -> Unit = {}): List<HostedConnectorCatalogItem> {
        val raw = rpc.call("connectors.catalog", profileParams(), beforeSend)
        val array = raw.optJSONArray("connectors") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val slug = item.optString("slug").trim()
                if (slug.isEmpty()) continue
                add(
                    HostedConnectorCatalogItem(
                        slug = slug,
                        name = item.optString("name").ifBlank { slug },
                        description = item.optString("description"),
                        category = item.optString("category"),
                        logoUrl = safeHostedConnectorAuthUrl(item.optConnectorStringOrNull("logo_url"))?.toString(),
                    ),
                )
            }
        }
    }

    suspend fun listConnectors(
        owner: HostedConnectorOwner = HostedConnectorOwner.Account,
        beforeSend: () -> Unit = {},
    ): HostedConnectorsListResult {
        val params = profileParams().put("owner", owner.toJson())
        val raw = rpc.call("connectors.list", params, beforeSend)
        val available = raw.optBoolean("available", false)
        val array = raw.optJSONArray("connectors")
        val rows =
            buildList {
                if (array != null) {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val slug = item.optString("connector").trim()
                        if (slug.isEmpty()) continue
                        add(
                            HostedConnectorStatusRow(
                                connector = slug,
                                enabled = item.optBoolean("enabled", false),
                                connected = item.optBoolean("connected", false),
                                connectionStatus =
                                    item.optConnectorStringOrNull("connection_status")?.let {
                                        HostedConnectorAccountStatus.fromWire(it)
                                    },
                                statusReason = item.optConnectorStringOrNull("status_reason"),
                                gatewayDisabledTools = item.optStringList("gateway_disabled_tools"),
                            ),
                        )
                    }
                }
            }
        return HostedConnectorsListResult(available = available, connectors = rows)
    }

    suspend fun connect(
        connectors: List<String>,
        owner: HostedConnectorOwner = HostedConnectorOwner.Account,
        reconnect: Boolean = false,
        alias: String? = null,
        connectionId: String? = null,
        beforeSend: () -> Unit = {},
    ): HostedConnectionOperation {
        val cleanSlugs = connectors.map(String::trim).filter(String::isNotEmpty)
        require(cleanSlugs.isNotEmpty() && cleanSlugs.all(::isValidHostedConnectorSlug)) { "连接器标识无效" }
        val cleanAlias = alias?.trim()?.takeIf { it.isNotEmpty() }
        val cleanConnId = connectionId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanAlias != null) {
            require(isValidHostedConnectorAlias(cleanAlias)) { "账号别名仅支持小写字母、数字和短横线（1-32 位）" }
            require(cleanSlugs.size == 1) { "指定别名时每次只能连接一个连接器" }
        }
        if (cleanConnId != null) {
            require(reconnect && cleanSlugs.size == 1 && cleanAlias == null) {
                "修复指定账号需启用重连、选择单个连接器且不附带别名"
            }
        }
        val params =
            profileParams()
                .put("owner", owner.toJson())
                .put("connectors", JSONArray(cleanSlugs))
                .put("reconnect", reconnect)
                .apply {
                    if (cleanAlias != null) put("alias", cleanAlias)
                    if (cleanConnId != null) put("connection_id", cleanConnId)
                }
        return parseHostedConnectionOperation(rpc.call("connectors.connect", params, beforeSend))
    }

    suspend fun fetchOperationStatus(
        opId: String,
        owner: HostedConnectorOwner = HostedConnectorOwner.Account,
        beforeSend: () -> Unit = {},
    ): HostedConnectionOperation {
        val trimmed = opId.trim()
        require(trimmed.isNotEmpty() && trimmed.none(Char::isISOControl)) { "授权流程标识无效" }
        val params =
            profileParams()
                .put("owner", owner.toJson())
                .put("op_id", trimmed)
        return parseHostedConnectionOperation(rpc.call("connectors.operation.status", params, beforeSend))
    }

    suspend fun wakeOperation(
        opId: String,
        owner: HostedConnectorOwner = HostedConnectorOwner.Account,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val trimmed = opId.trim()
        require(trimmed.isNotEmpty() && trimmed.none(Char::isISOControl)) { "授权流程标识无效" }
        val params =
            profileParams()
                .put("owner", owner.toJson())
                .put("op_id", trimmed)
        val raw = rpc.call("connectors.operation.wake", params, beforeSend)
        return raw.optString("status") == "ok"
    }

    suspend fun respondToOperation(
        opId: String,
        targets: List<HostedConnectionAnswerTarget> = emptyList(),
        settledBy: String? = null,
        said: String? = null,
        owner: HostedConnectorOwner = HostedConnectorOwner.Account,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val trimmed = opId.trim()
        require(trimmed.isNotEmpty() && trimmed.none(Char::isISOControl)) { "授权流程标识无效" }
        val resultObj =
            JSONObject().apply {
                put("targets", JSONArray(targets.map(HostedConnectionAnswerTarget::toJson)))
                settledBy?.trim()?.takeIf { it.isNotEmpty() }?.let { put("settled_by", it) }
                said?.takeIf { it.isNotBlank() }?.let { put("said", it) }
            }
        val params =
            profileParams()
                .put("owner", owner.toJson())
                .put("op_id", trimmed)
                .put("result", resultObj)
        val raw = rpc.call("connection.respond", params, beforeSend)
        return raw.optBoolean("settled", false)
    }

    suspend fun listAccounts(
        connector: String? = null,
        beforeSend: () -> Unit = {},
    ): List<HostedConnectorAccount> {
        val cleanSlug = connector?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSlug != null) require(isValidHostedConnectorSlug(cleanSlug)) { "连接器标识无效" }
        val params =
            profileParams().apply {
                if (cleanSlug != null) put("connector", cleanSlug)
            }
        val raw = rpc.call("connectors.accounts", params, beforeSend)
        val array = raw.optJSONArray("accounts") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { add(parseHostedConnectorAccount(it)) }
            }
        }
    }

    suspend fun renameAccount(
        connectionId: String,
        alias: String,
        beforeSend: () -> Unit = {},
    ): HostedConnectorAccount {
        val cleanConn = connectionId.trim()
        val cleanAlias = alias.trim()
        require(cleanConn.isNotEmpty() && cleanConn.none(Char::isISOControl)) { "连接账号标识无效" }
        require(isValidHostedConnectorAlias(cleanAlias)) { "账号别名仅支持小写字母、数字和短横线（1-32 位）" }
        val params =
            profileParams()
                .put("connection_id", cleanConn)
                .put("alias", cleanAlias)
        return parseHostedConnectorAccount(rpc.call("connectors.accounts.rename", params, beforeSend))
    }

    suspend fun removeAccount(
        connectionId: String,
        beforeSend: () -> Unit = {},
    ): HostedConnectorAccountRemoval {
        val cleanConn = connectionId.trim()
        require(cleanConn.isNotEmpty() && cleanConn.none(Char::isISOControl)) { "连接账号标识无效" }
        val params = profileParams().put("connection_id", cleanConn)
        val raw = rpc.call("connectors.accounts.remove", params, beforeSend)
        return HostedConnectorAccountRemoval(
            connectionId = raw.optString("connection_id").ifBlank { cleanConn },
            connector = raw.optString("connector"),
            status = raw.optString("status", "removed"),
        )
    }

    suspend fun fetchTools(
        slug: String,
        refresh: Boolean = false,
        beforeSend: () -> Unit = {},
    ): HostedConnectorToolsListing {
        val cleanSlug = slug.trim()
        require(isValidHostedConnectorSlug(cleanSlug)) { "连接器标识无效" }
        val params =
            profileParams()
                .put("slug", cleanSlug)
                .put("refresh", refresh)
        val raw = rpc.call("connectors.tools", params, beforeSend)
        val array = raw.optJSONArray("tools")
        val tools =
            buildList {
                if (array != null) {
                    for (index in 0 until array.length()) {
                        val item = array.optJSONObject(index) ?: continue
                        val toolSlug = item.optString("slug").trim()
                        if (toolSlug.isEmpty()) continue
                        add(
                            HostedConnectorTool(
                                slug = toolSlug,
                                name = item.optString("name").ifBlank { toolSlug },
                                description = item.optString("description"),
                                facet = HostedConnectorToolFacet.fromWire(item.optString("facet")),
                                hints = item.optStringList("hints"),
                                categories = item.optStringList("categories"),
                                noAuth = item.optBoolean("no_auth", false),
                                deprecated = item.optBoolean("deprecated", false),
                            ),
                        )
                    }
                }
            }
        return HostedConnectorToolsListing(
            connector = raw.optString("connector").ifBlank { cleanSlug },
            toolkitVersion = raw.optString("toolkit_version"),
            etag = raw.optString("etag"),
            fetchedAt = raw.optDouble("fetched_at", 0.0).takeIf(Double::isFinite) ?: 0.0,
            source = raw.optString("source", "cache"),
            stale = raw.optBoolean("stale", false),
            tools = tools,
        )
    }

    suspend fun fetchPolicy(beforeSend: () -> Unit = {}): HostedConnectorPolicySnapshot {
        val raw = rpc.call("connectors.policy.get", profileParams(), beforeSend)
        val layersArray = raw.optJSONArray("layers")
        val layers =
            buildList {
                if (layersArray != null) {
                    for (index in 0 until layersArray.length()) {
                        val layer = layersArray.optJSONObject(index) ?: continue
                        add(
                            HostedConnectorPolicyLayer(
                                kind = layer.optString("kind"),
                                revision = layer.optString("revision"),
                                body = parsePolicyBody(layer.optJSONObject("body")),
                            ),
                        )
                    }
                }
            }
        return HostedConnectorPolicySnapshot(
            layers = layers,
            effective = parsePolicyEffective(raw.optJSONObject("effective")),
        )
    }

    suspend fun setPolicy(
        change: HostedConnectorPolicyChange,
        expectedRevision: String,
        beforeSend: () -> Unit = {},
    ): HostedConnectorPolicyUpdateResult {
        val cleanRevision = expectedRevision.trim()
        require(isValidHostedPolicyRevision(cleanRevision)) { "策略版本号格式无效，请刷新策略后重试" }
        val params =
            profileParams()
                .put("change", change.toJson())
                .put("expected_revision", cleanRevision)
        val raw = rpc.call("connectors.policy.set", params, beforeSend)
        return HostedConnectorPolicyUpdateResult(
            revision = raw.optString("revision"),
            effective = parsePolicyEffective(raw.optJSONObject("effective")),
        )
    }
}

internal fun parseHostedConnectorAccount(json: JSONObject): HostedConnectorAccount =
    HostedConnectorAccount(
        connectionId = json.optString("connection_id"),
        connector = json.optString("connector"),
        status = HostedConnectorAccountStatus.fromWire(json.optString("status")),
        statusReason = json.optConnectorStringOrNull("status_reason"),
        label = json.optString("label"),
        alias = json.optConnectorStringOrNull("alias"),
        active = json.optBoolean("active", false),
        disabled = json.optBoolean("disabled", false),
        createdAt = json.optString("created_at"),
        updatedAt = json.optString("updated_at"),
    )

internal fun parseHostedConnectionOperation(json: JSONObject): HostedConnectionOperation {
    val array = json.optJSONArray("targets")
    val targets =
        buildList {
            if (array != null) {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    add(
                        HostedConnectionTarget(
                            name = item.optString("name"),
                            kind = item.optString("kind", "connector"),
                            action = item.optString("action", "connect"),
                            state = item.optString("state", "pending"),
                            resolved = if (item.isNull("resolved") || !item.has("resolved")) null else item.optBoolean("resolved"),
                            detail = item.optConnectorStringOrNull("detail"),
                            instructions = item.optConnectorStringOrNull("instructions"),
                            connectUrl = safeHostedConnectorAuthUrl(item.optConnectorStringOrNull("connect_url")),
                            connectionId = item.optConnectorStringOrNull("connection_id"),
                            alias = item.optConnectorStringOrNull("alias"),
                        ),
                    )
                }
            }
        }
    return HostedConnectionOperation(
        opId = json.optString("op_id"),
        seq = json.optLong("seq", 0L),
        deadlineAt = json.optDouble("deadline_at", 0.0).takeIf(Double::isFinite) ?: 0.0,
        settled = json.optBoolean("settled", false),
        settledAt = if (json.isNull("settled_at") || !json.has("settled_at")) null else json.optDouble("settled_at"),
        settledBy = json.optConnectorStringOrNull("settled_by"),
        targets = targets,
        status = json.optConnectorStringOrNull("status"),
        note = json.optConnectorStringOrNull("note"),
    )
}

private fun parsePolicyBody(json: JSONObject?): HostedConnectorPolicyBody {
    if (json == null) return HostedConnectorPolicyBody(HostedConnectorPolicyMode.UNRESTRICTED)
    val mode = HostedConnectorPolicyMode.fromWire(json.optString("mode"))
    val toolsObj = json.optJSONObject("tools")
    val tools =
        buildMap {
            if (toolsObj != null) {
                val keys = toolsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, toolsObj.optStringList(key))
                }
            }
        }
    val tagsObj = json.optJSONObject("tags")
    val tags =
        tagsObj?.let {
            HostedConnectorPolicyTags(
                enable = it.optStringList("enable"),
                disable = it.optStringList("disable"),
            )
        }
    return HostedConnectorPolicyBody(
        mode = mode,
        connectors = json.optStringList("connectors"),
        disabledConnectors = json.optStringList("disabled_connectors"),
        disabledToolsByConnector = tools,
        tags = tags,
    )
}

private fun parsePolicyEffective(json: JSONObject?): HostedConnectorPolicyEffective {
    if (json == null) return HostedConnectorPolicyEffective()
    return HostedConnectorPolicyEffective(
        version = json.optInt("version", 1),
        revision = json.optString("revision"),
        issuedAtMs = json.optLong("issued_at_ms", 0L),
        body = parsePolicyBody(json),
    )
}

private fun JSONObject.optConnectorStringOrNull(key: String): String? {
    if (isNull(key)) return null
    return optString(key).trim().takeIf { it.isNotEmpty() }
}

private fun JSONObject.optStringList(key: String): List<String> {
    val array = optJSONArray(key) ?: return emptyList()
    return buildList(array.length()) {
        for (index in 0 until array.length()) {
            array
                .optString(index)
                .trim()
                .takeIf { it.isNotEmpty() }
                ?.let(::add)
        }
    }
}
