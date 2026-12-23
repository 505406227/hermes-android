package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

// ── Remote MCP Models ─────────────────────────────────────────────────────────

internal enum class McpTransport(
    val wireValue: String,
    val label: String,
) {
    HTTP("http", "HTTP / SSE"),
    STDIO("stdio", "Stdio"),
    UNKNOWN("unknown", "未知"),
    ;

    companion object {
        fun fromWire(raw: String?): McpTransport =
            when (raw?.trim()?.lowercase()) {
                "http", "sse", "streamable_http" -> HTTP
                "stdio" -> STDIO
                else -> UNKNOWN
            }
    }
}

internal enum class McpAuthMode(
    val wireValue: String,
    val label: String,
) {
    NONE("none", "无需认证"),
    HEADER("header", "Bearer / Header"),
    OAUTH("oauth", "OAuth"),
    ;

    companion object {
        fun fromWire(raw: String?): McpAuthMode =
            when (raw?.trim()?.lowercase()) {
                "oauth" -> OAUTH
                "header" -> HEADER
                else -> NONE
            }
    }
}

@Immutable
internal data class McpToolFilter(
    val include: List<String>? = null,
    val exclude: List<String>? = null,
)

@Immutable
internal data class McpServerEntry(
    val name: String,
    val transport: McpTransport = McpTransport.UNKNOWN,
    val url: String? = null,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val redactedEnv: Map<String, String> = emptyMap(),
    val auth: McpAuthMode = McpAuthMode.NONE,
    val enabled: Boolean = true,
    val toolFilter: McpToolFilter = McpToolFilter(),
    val source: String = "config",
    val plugin: String? = null,
    val description: String = "",
) {
    val isPluginOwned: Boolean get() = source == "plugin" || !plugin.isNullOrBlank()
}

internal data class McpServerCreateInput(
    val name: String,
    val url: String? = null,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val auth: McpAuthMode = McpAuthMode.NONE,
    val bearerToken: String? = null,
) {
    override fun toString(): String =
        "McpServerCreateInput(name=$name, url=${url != null}, command=${command != null}, auth=$auth, bearerToken=<redacted>, envKeys=${env.keys})"
}

@Immutable
internal data class McpToolDescriptor(
    val name: String,
    val description: String = "",
)

@Immutable
internal data class McpServerTestResult(
    val ok: Boolean,
    val error: String? = null,
    val tools: List<McpToolDescriptor> = emptyList(),
    val promptsCount: Int? = null,
    val resourcesCount: Int? = null,
)

@Immutable
internal data class McpOAuthFlowState(
    val flowId: String,
    val serverName: String,
    val status: String,
    val authorizationUrl: String? = null,
    val error: String? = null,
    val tools: List<McpToolDescriptor> = emptyList(),
)

@Immutable
internal data class McpCatalogEntry(
    val name: String,
    val description: String = "",
    val url: String? = null,
    val command: String? = null,
    val auth: McpAuthMode = McpAuthMode.NONE,
    val installed: Boolean = false,
)

@Immutable
internal data class McpCatalogResult(
    val entries: List<McpCatalogEntry> = emptyList(),
    val diagnostics: List<String> = emptyList(),
    val removedOnServer: Boolean = false,
)

// ── Toolsets & Terminal Backends Models ───────────────────────────────────────

@Immutable
internal data class ToolsetItem(
    val name: String,
    val label: String,
    val description: String,
    val platform: String,
    val platformLabel: String,
    val enabled: Boolean,
    val available: Boolean,
    val configured: Boolean,
    val tools: List<String> = emptyList(),
)

@Immutable
internal data class ToolsetEnvVar(
    val key: String,
    val prompt: String,
    val url: String? = null,
    val defaultValue: String? = null,
    val isSet: Boolean = false,
)

@Immutable
internal data class ToolsetProviderOption(
    val name: String,
    val badge: String = "",
    val tag: String = "",
    val envVars: List<ToolsetEnvVar> = emptyList(),
    val altEnvVars: List<ToolsetEnvVar> = emptyList(),
    val postSetup: String? = null,
    val requiresNousAuth: Boolean = false,
    val managedNousFeature: String? = null,
    val isActive: Boolean = false,
    val status: String = "",
    val authDetail: String? = null,
    val webBackend: String? = null,
    val capabilities: List<String> = emptyList(),
)

@Immutable
internal data class ToolsetConfigSnapshot(
    val name: String,
    val hasCategory: Boolean,
    val providers: List<ToolsetProviderOption> = emptyList(),
    val activeProvider: String? = null,
    val activeSearchBackend: String? = null,
    val activeExtractBackend: String? = null,
    val searchViaNous: Boolean = false,
    val extractViaNous: Boolean = false,
    val sttAutoProvider: String? = null,
)

@Immutable
internal data class ToolsetModelOption(
    val id: String,
    val display: String,
    val speed: String = "",
    val strengths: String = "",
    val price: String = "",
)

@Immutable
internal data class ToolsetModelsSnapshot(
    val name: String,
    val hasModels: Boolean,
    val provider: String? = null,
    val plugin: String? = null,
    val models: List<ToolsetModelOption> = emptyList(),
    val current: String? = null,
    val defaultModel: String? = null,
)

@Immutable
internal data class ToolsetToggleResult(
    val ok: Boolean,
    val name: String,
    val platform: String,
    val enabled: Boolean,
    val postSetupStarted: String? = null,
)

@Immutable
internal data class ToolsetProviderSelectResult(
    val ok: Boolean,
    val name: String,
    val provider: String,
    val capability: String? = null,
    val needsNousAuth: Boolean = false,
    val feature: String? = null,
)

@Immutable
internal data class ToolsetEnvSaveResult(
    val ok: Boolean,
    val name: String,
    val saved: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val isSet: Map<String, Boolean> = emptyMap(),
)

@Immutable
internal data class TerminalBackendOption(
    val name: String,
    val label: String,
    val description: String,
    val active: Boolean,
    val status: String,
    val detail: String = "",
)

@Immutable
internal data class TerminalBackendsSnapshot(
    val active: String,
    val backends: List<TerminalBackendOption> = emptyList(),
)

// ── Remote MCP CRUD, OAuth & Catalog ──────────────────────────────────────────

internal suspend fun CapabilityManagementClient.listMcpServers(profile: String): List<McpServerEntry> {
    validateCapabilityProfile(profile)
    val json = executeJson("GET", "/api/mcp/servers", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
    return json.optJSONArray("servers").mapObjects(::parseMcpServerEntry)
}

internal suspend fun CapabilityManagementClient.addMcpServer(
    profile: String,
    input: McpServerCreateInput,
): McpServerEntry {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(input.name, "MCP 服务名称")
    val url = input.url?.trim()?.takeIf { it.isNotEmpty() }
    val command = input.command?.trim()?.takeIf { it.isNotEmpty() }
    require((url != null) != (command != null)) { "请填写 HTTP URL 或 stdio 命令之一（不能同时填写或都留空）" }
    val body =
        JSONObject()
            .put("name", cleanName)
            .put("profile", profile)
    if (url != null) {
        require(input.args.isEmpty() && input.env.isEmpty()) { "HTTP MCP 服务不支持 args 或 env 参数" }
        body.put("url", url)
        body.put("auth", input.auth.wireValue)
        if (input.auth == McpAuthMode.HEADER) {
            val token = input.bearerToken?.trim().orEmpty()
            require(token.isNotEmpty()) { "Header 认证模式需要填写访问令牌" }
            body.put("bearer_token", token)
        } else {
            require(input.bearerToken.isNullOrBlank()) { "非 Header 认证模式不应传入 bearer_token" }
        }
    } else {
        require(input.auth == McpAuthMode.NONE && input.bearerToken.isNullOrBlank()) {
            "stdio MCP 服务通过环境变量认证，不支持 HTTP 认证模式"
        }
        body.put("command", command)
        if (input.args.isNotEmpty()) body.put("args", JSONArray(input.args))
        if (input.env.isNotEmpty()) {
            val envObj = JSONObject()
            input.env.forEach { (k, v) -> envObj.put(k, v) }
            body.put("env", envObj)
        }
    }
    val json =
        executeJson("POST", "/api/mcp/servers", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return parseMcpServerEntry(json)
}

internal suspend fun CapabilityManagementClient.replaceMcpServers(
    profile: String,
    servers: JSONObject,
): Boolean {
    validateCapabilityProfile(profile)
    val body = JSONObject().put("servers", servers).put("profile", profile)
    val json =
        executeJson("PUT", "/api/mcp/servers", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.opt("ok") as? Boolean ?: true
}

internal suspend fun CapabilityManagementClient.deleteMcpServer(
    profile: String,
    name: String,
): Boolean {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "MCP 服务名称")
    val json =
        executeJson("DELETE", "/api/mcp/servers/$cleanName", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.opt("ok") as? Boolean ?: true
}

internal suspend fun CapabilityManagementClient.testMcpServer(
    profile: String,
    name: String,
    refresh: Boolean = false,
): McpServerTestResult {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "MCP 服务名称")
    val query = if (refresh) mapOf("refresh" to "true") else emptyMap()
    val json =
        executeJson(
            method = "POST",
            path = "/api/mcp/servers/$cleanName/test",
            profile = profile,
            query = query,
            body = JSONObject(),
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return McpServerTestResult(
        ok = json.opt("ok") as? Boolean ?: false,
        error = json.optNullableString("error")?.let(::sanitizeFreeTextHostPaths),
        tools = parseMcpTools(json.optJSONArray("tools")),
        promptsCount = json.optJSONArray("prompts")?.length(),
        resourcesCount = json.optJSONArray("resources")?.length(),
    )
}

internal suspend fun CapabilityManagementClient.startMcpOAuth(
    profile: String,
    name: String,
): McpOAuthFlowState {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "MCP 服务名称")
    val json =
        executeJson(
            method = "POST",
            path = "/api/mcp/servers/$cleanName/auth",
            profile = profile,
            body = JSONObject(),
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parseMcpOAuthFlow(json, cleanName)
}

internal suspend fun CapabilityManagementClient.pollMcpOAuthFlow(
    profile: String,
    flowId: String,
): McpOAuthFlowState {
    validateCapabilityProfile(profile)
    val cleanId = validatePathSegment(flowId, "OAuth flow_id")
    val json =
        executeJson(
            method = "GET",
            path = "/api/mcp/oauth/flows/$cleanId",
            profile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parseMcpOAuthFlow(json, "")
}

internal suspend fun CapabilityManagementClient.cancelMcpOAuthFlow(
    profile: String,
    flowId: String,
): String {
    validateCapabilityProfile(profile)
    val cleanId = validatePathSegment(flowId, "OAuth flow_id")
    val json =
        executeJson(
            method = "DELETE",
            path = "/api/mcp/oauth/flows/$cleanId",
            profile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return json.optStringTrim("status").ifBlank { "cancelled" }
}

internal suspend fun CapabilityManagementClient.setMcpServerEnabled(
    profile: String,
    name: String,
    enabled: Boolean,
): Boolean {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "MCP 服务名称")
    val body = JSONObject().put("enabled", enabled).put("profile", profile)
    val json =
        executeJson("PUT", "/api/mcp/servers/$cleanName/enabled", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.opt("enabled") as? Boolean ?: enabled
}

internal suspend fun CapabilityManagementClient.setMcpServerTools(
    profile: String,
    name: String,
    include: List<String>? = null,
    exclude: List<String>? = null,
): McpToolFilter {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "MCP 服务名称")
    val body = JSONObject().put("profile", profile)
    if (include != null) body.put("include", JSONArray(include))
    if (exclude != null) body.put("exclude", JSONArray(exclude))
    val json =
        executeJson("PUT", "/api/mcp/servers/$cleanName/tools", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return parseMcpToolFilter(json.opt("tools"))
}

internal suspend fun CapabilityManagementClient.getMcpCatalog(profile: String): McpCatalogResult {
    validateCapabilityProfile(profile)
    val json = executeJson("GET", "/api/mcp/catalog", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
    val entries =
        json
            .optJSONArray("entries")
            .mapObjects { row ->
                McpCatalogEntry(
                    name = row.optStringTrim("name"),
                    description = row.optStringTrim("description"),
                    url = row.optNullableString("url"),
                    command = row.optNullableString("command"),
                    auth = McpAuthMode.fromWire(row.optNullableString("auth")),
                    installed = row.opt("installed") as? Boolean ?: false,
                )
            }.filter { it.name.isNotEmpty() }
    val diagnostics = json.optJSONArray("diagnostics").toTrimmedStringList()
    return McpCatalogResult(
        entries = entries,
        diagnostics = diagnostics,
        removedOnServer = entries.isEmpty() && diagnostics.isEmpty(),
    )
}

internal suspend fun CapabilityManagementClient.installMcpCatalogEntry(
    profile: String,
    name: String,
): JSONObject {
    validateCapabilityProfile(profile)
    val cleanName = requireNonBlankField(name, "MCP 目录条目名称")
    val body = JSONObject().put("name", cleanName).put("profile", profile)
    return try {
        executeJson("POST", "/api/mcp/catalog/install", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    } catch (error: ApiException) {
        if (error.httpCode == 410) {
            throw ApiException("当前 Hermes 版本已移除内置 MCP 目录安装，请直接使用“添加 MCP 服务”配置 URL 或命令", 410)
        }
        throw error
    }
}

// ── Toolsets & Terminal Backends ──────────────────────────────────────────────

internal suspend fun CapabilityManagementClient.listToolsets(profile: String): List<ToolsetItem> {
    validateCapabilityProfile(profile)
    val parsed = executeJson("GET", "/api/tools/toolsets", profile = profile)
    val rows =
        parsed as? JSONArray
            ?: (parsed as? JSONObject)?.optJSONArray("toolsets")
            ?: throw invalidCapabilityPayload()
    return rows
        .mapObjects { row ->
            ToolsetItem(
                name = row.optStringTrim("name"),
                label = row.optStringTrim("label").ifBlank { row.optStringTrim("name") },
                description = row.optStringTrim("description"),
                platform = row.optStringTrim("platform"),
                platformLabel = row.optStringTrim("platform_label").ifBlank { row.optStringTrim("platform") },
                enabled = row.opt("enabled") as? Boolean ?: false,
                available = row.opt("available") as? Boolean ?: false,
                configured = row.opt("configured") as? Boolean ?: false,
                tools = row.optJSONArray("tools").toTrimmedStringList(),
            )
        }.filter { it.name.isNotEmpty() }
}

internal suspend fun CapabilityManagementClient.toggleToolset(
    profile: String,
    name: String,
    enabled: Boolean,
): ToolsetToggleResult {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val body = JSONObject().put("enabled", enabled).put("profile", profile)
    val json =
        executeJson("PUT", "/api/tools/toolsets/$cleanName", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return ToolsetToggleResult(
        ok = json.opt("ok") as? Boolean ?: true,
        name = json.optStringTrim("name").ifBlank { cleanName },
        platform = json.optStringTrim("platform"),
        enabled = json.opt("enabled") as? Boolean ?: enabled,
        postSetupStarted = json.optNullableString("post_setup_started"),
    )
}

internal suspend fun CapabilityManagementClient.getToolsetConfig(
    profile: String,
    name: String,
): ToolsetConfigSnapshot {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val json =
        executeJson("GET", "/api/tools/toolsets/$cleanName/config", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    val providers =
        json.optJSONArray("providers").mapObjects { row ->
            ToolsetProviderOption(
                name = row.optStringTrim("name"),
                badge = row.optStringTrim("badge"),
                tag = row.optStringTrim("tag"),
                envVars = parseToolsetEnvVars(row.optJSONArray("env_vars")),
                altEnvVars = parseToolsetEnvVars(row.optJSONArray("alt_env_vars")),
                postSetup = row.optNullableString("post_setup"),
                requiresNousAuth = row.opt("requires_nous_auth") as? Boolean ?: false,
                managedNousFeature = row.optNullableString("managed_nous_feature"),
                isActive = row.opt("is_active") as? Boolean ?: false,
                status = row.optStringTrim("status"),
                authDetail = row.optNullableString("auth_detail"),
                webBackend = row.optNullableString("web_backend"),
                capabilities = row.optJSONArray("capabilities").toTrimmedStringList(),
            )
        }
    return ToolsetConfigSnapshot(
        name = json.optStringTrim("name").ifBlank { cleanName },
        hasCategory = json.opt("has_category") as? Boolean ?: providers.isNotEmpty(),
        providers = providers,
        activeProvider = json.optNullableString("active_provider"),
        activeSearchBackend = json.optNullableString("active_search_backend"),
        activeExtractBackend = json.optNullableString("active_extract_backend"),
        searchViaNous = json.opt("search_via_nous") as? Boolean ?: false,
        extractViaNous = json.opt("extract_via_nous") as? Boolean ?: false,
        sttAutoProvider = json.optNullableString("stt_auto_provider"),
    )
}

internal suspend fun CapabilityManagementClient.getToolsetModels(
    profile: String,
    name: String,
    provider: String? = null,
): ToolsetModelsSnapshot {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val query = provider?.trim()?.takeIf { it.isNotEmpty() }?.let { mapOf("provider" to it) } ?: emptyMap()
    val json =
        executeJson("GET", "/api/tools/toolsets/$cleanName/models", profile = profile, query = query) as? JSONObject
            ?: throw invalidCapabilityPayload()
    val models =
        json
            .optJSONArray("models")
            .mapObjects { row ->
                ToolsetModelOption(
                    id = row.optStringTrim("id"),
                    display = row.optStringTrim("display").ifBlank { row.optStringTrim("id") },
                    speed = row.optStringTrim("speed"),
                    strengths = row.optStringTrim("strengths"),
                    price = row.optStringTrim("price"),
                )
            }.filter { it.id.isNotEmpty() }
    return ToolsetModelsSnapshot(
        name = json.optStringTrim("name").ifBlank { cleanName },
        hasModels = json.opt("has_models") as? Boolean ?: models.isNotEmpty(),
        provider = json.optNullableString("provider"),
        plugin = json.optNullableString("plugin"),
        models = models,
        current = json.optNullableString("current"),
        defaultModel = json.optNullableString("default"),
    )
}

internal suspend fun CapabilityManagementClient.selectToolsetModel(
    profile: String,
    name: String,
    model: String,
    provider: String? = null,
): String {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val cleanModel = requireNonBlankField(model, "模型名称")
    val body =
        JSONObject()
            .put("model", cleanModel)
            .put("profile", profile)
            .apply {
                provider?.trim()?.takeIf { it.isNotEmpty() }?.let { put("provider", it) }
            }
    val json =
        executeJson("PUT", "/api/tools/toolsets/$cleanName/model", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.optStringTrim("model").ifBlank { cleanModel }
}

internal suspend fun CapabilityManagementClient.selectToolsetProvider(
    profile: String,
    name: String,
    provider: String,
    capability: String? = null,
): ToolsetProviderSelectResult {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val cleanProvider = requireNonBlankField(provider, "提供方名称")
    val body =
        JSONObject()
            .put("provider", cleanProvider)
            .put("profile", profile)
            .apply {
                capability?.trim()?.takeIf { it.isNotEmpty() }?.let { put("capability", it) }
            }
    val json =
        executeJson("PUT", "/api/tools/toolsets/$cleanName/provider", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return ToolsetProviderSelectResult(
        ok = json.opt("ok") as? Boolean ?: true,
        name = json.optStringTrim("name").ifBlank { cleanName },
        provider = json.optStringTrim("provider").ifBlank { cleanProvider },
        capability = json.optNullableString("capability") ?: capability,
        needsNousAuth = json.opt("needs_nous_auth") as? Boolean ?: false,
        feature = json.optNullableString("feature"),
    )
}

internal suspend fun CapabilityManagementClient.saveToolsetEnv(
    profile: String,
    name: String,
    env: Map<String, String>,
): ToolsetEnvSaveResult {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val envObj = JSONObject()
    env.forEach { (k, v) -> envObj.put(k, v) }
    val body = JSONObject().put("env", envObj).put("profile", profile)
    val json =
        executeJson("PUT", "/api/tools/toolsets/$cleanName/env", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    val isSetObj = json.optJSONObject("is_set")
    val isSet =
        buildMap {
            if (isSetObj != null) {
                for (k in isSetObj.keys()) {
                    put(k, isSetObj.opt(k) as? Boolean ?: false)
                }
            }
        }
    return ToolsetEnvSaveResult(
        ok = json.opt("ok") as? Boolean ?: true,
        name = json.optStringTrim("name").ifBlank { cleanName },
        saved = json.optJSONArray("saved").toTrimmedStringList(),
        skipped = json.optJSONArray("skipped").toTrimmedStringList(),
        isSet = isSet,
    )
}

internal suspend fun CapabilityManagementClient.runToolsetPostSetup(
    profile: String,
    name: String,
    key: String,
): BackgroundActionReceipt {
    validateCapabilityProfile(profile)
    val cleanName = validatePathSegment(name, "工具集名称")
    val cleanKey = requireNonBlankField(key, "post-setup key")
    val body = JSONObject().put("key", cleanKey).put("profile", profile)
    val json =
        executeJson("POST", "/api/tools/toolsets/$cleanName/post-setup", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return parseBackgroundActionReceipt(json)
}

internal suspend fun CapabilityManagementClient.getTerminalBackends(profile: String): TerminalBackendsSnapshot {
    validateCapabilityProfile(profile)
    val json =
        executeJson("GET", "/api/tools/terminal/backends", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    val backends =
        json.optJSONArray("backends").mapObjects { row ->
            TerminalBackendOption(
                name = row.optStringTrim("name"),
                label = row.optStringTrim("label").ifBlank { row.optStringTrim("name") },
                description = row.optStringTrim("description"),
                active = row.opt("active") as? Boolean ?: false,
                status = row.optStringTrim("status").ifBlank { "unavailable" },
                detail = sanitizeFreeTextHostPaths(row.optStringTrim("detail")),
            )
        }
    return TerminalBackendsSnapshot(
        active = json.optStringTrim("active").ifBlank { "local" },
        backends = backends,
    )
}

internal suspend fun CapabilityManagementClient.selectTerminalBackend(
    profile: String,
    backend: String,
): String {
    validateCapabilityProfile(profile)
    val cleanBackend = requireNonBlankField(backend, "终端后端")
    val body = JSONObject().put("backend", cleanBackend).put("profile", profile)
    val json =
        executeJson("PUT", "/api/tools/terminal/backend", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.optStringTrim("backend").ifBlank { cleanBackend }
}

// ── MCP & Toolsets Private Helpers ────────────────────────────────────────────

private fun parseMcpServerEntry(row: JSONObject): McpServerEntry {
    val envObj = row.optJSONObject("env")
    val redactedEnv =
        buildMap {
            if (envObj != null) {
                for (k in envObj.keys()) {
                    put(k, envObj.optStringTrim(k))
                }
            }
        }
    return McpServerEntry(
        name = row.optStringTrim("name"),
        transport = McpTransport.fromWire(row.optNullableString("transport")),
        url = row.optNullableString("url"),
        command = row.optNullableString("command"),
        args = row.optJSONArray("args").toTrimmedStringList(),
        redactedEnv = redactedEnv,
        auth = McpAuthMode.fromWire(row.optNullableString("auth")),
        enabled = row.opt("enabled") as? Boolean ?: true,
        toolFilter = parseMcpToolFilter(row.opt("tools")),
        source = row.optStringTrim("source").ifBlank { "config" },
        plugin = row.optNullableString("plugin"),
        description = row.optStringTrim("description"),
    )
}

private fun parseMcpToolFilter(raw: Any?): McpToolFilter =
    when (raw) {
        is JSONObject ->
            McpToolFilter(
                include = raw.optJSONArray("include")?.toTrimmedStringList(),
                exclude = raw.optJSONArray("exclude")?.toTrimmedStringList(),
            )
        is JSONArray -> McpToolFilter(include = raw.toTrimmedStringList(), exclude = null)
        else -> McpToolFilter()
    }

private fun parseMcpTools(arr: JSONArray?): List<McpToolDescriptor> {
    if (arr == null) return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            when (val entry = arr.opt(i)) {
                is String -> entry.trim().takeIf { it.isNotEmpty() }?.let { add(McpToolDescriptor(it)) }
                is JSONObject -> {
                    val name = entry.optStringTrim("name")
                    if (name.isNotEmpty()) {
                        add(McpToolDescriptor(name = name, description = entry.optStringTrim("description")))
                    }
                }
            }
        }
    }
}

private fun parseMcpOAuthFlow(
    json: JSONObject,
    fallbackServerName: String,
): McpOAuthFlowState =
    McpOAuthFlowState(
        flowId = json.optStringTrim("flow_id"),
        serverName = json.optStringTrim("server_name").ifBlank { fallbackServerName },
        status = json.optStringTrim("status").ifBlank { "starting" },
        authorizationUrl = json.optNullableString("authorization_url"),
        error = json.optNullableString("error")?.let(::sanitizeFreeTextHostPaths),
        tools = parseMcpTools(json.optJSONArray("tools")),
    )

private fun parseToolsetEnvVars(arr: JSONArray?): List<ToolsetEnvVar> =
    arr
        .mapObjects { row ->
            ToolsetEnvVar(
                key = row.optStringTrim("key"),
                prompt = row.optStringTrim("prompt").ifBlank { row.optStringTrim("key") },
                url = row.optNullableString("url"),
                defaultValue = row.optNullableString("default"),
                isSet = row.opt("is_set") as? Boolean ?: false,
            )
        }.filter { it.key.isNotEmpty() }
