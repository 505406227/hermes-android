package app.hermes.android

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_CAPABILITY_MGMT_BYTES = 2L * 1024L * 1024L

internal fun interface CapabilityRpcCaller {
    suspend fun call(
        profile: String,
        method: String,
        params: JSONObject,
    ): JSONObject
}

internal val LocalCapabilityManagementClient = staticCompositionLocalOf<CapabilityManagementClient?> { null }

// ── Skills & Skill Hub Models ─────────────────────────────────────────────────

@Immutable
internal data class ManagedSkillItem(
    val name: String,
    val category: String = "",
    val description: String = "",
    val enabled: Boolean = true,
    val locked: Boolean = false,
    val usage: Int = 0,
    val provenance: String = "agent",
) {
    fun toCapabilityItem(): SkillCapabilityItem =
        SkillCapabilityItem(
            name = name,
            category = category,
            description = description,
            enabled = enabled,
        )
}

@Immutable
internal data class SkillContentDocument(
    val name: String,
    val content: String,
    val pathHint: String = "",
)

@Immutable
internal data class SkillMutationResult(
    val ok: Boolean,
    val name: String = "",
    val message: String = "",
    val enabled: Boolean? = null,
    val locked: Boolean? = null,
)

@Immutable
internal data class SkillHubSource(
    val id: String,
    val label: String,
    val available: Boolean = true,
    val rateLimited: Boolean = false,
    val searchable: Boolean = true,
)

@Immutable
internal data class SkillHubEntry(
    val name: String,
    val description: String,
    val source: String,
    val identifier: String,
    val trustLevel: String,
    val repo: String? = null,
    val tags: List<String> = emptyList(),
    val category: String = "",
    val installed: Boolean = false,
)

@Immutable
internal data class SkillHubSourcesSnapshot(
    val sources: List<SkillHubSource> = emptyList(),
    val indexAvailable: Boolean = false,
    val featured: List<SkillHubEntry> = emptyList(),
    val installedIdentifiers: Set<String> = emptySet(),
)

@Immutable
internal data class SkillHubSearchResult(
    val results: List<SkillHubEntry> = emptyList(),
    val sourceCounts: Map<String, Int> = emptyMap(),
    val timedOut: List<String> = emptyList(),
    val installedIdentifiers: Set<String> = emptySet(),
)

@Immutable
internal data class SkillHubPreview(
    val name: String,
    val description: String,
    val source: String,
    val identifier: String,
    val trustLevel: String,
    val repo: String? = null,
    val tags: List<String> = emptyList(),
    val skillMd: String = "",
    val files: List<String> = emptyList(),
)

@Immutable
internal data class SkillHubScanFinding(
    val severity: String,
    val category: String,
    val file: String,
    val line: Int?,
    val description: String,
)

@Immutable
internal data class SkillHubScanResult(
    val name: String,
    val identifier: String,
    val source: String,
    val trustLevel: String,
    val verdict: String,
    val summary: String,
    val policy: String,
    val policyReason: String,
    val findings: List<SkillHubScanFinding> = emptyList(),
    val severityCounts: Map<String, Int> = emptyMap(),
)

@Immutable
internal data class BackgroundActionReceipt(
    val ok: Boolean,
    val pid: Long? = null,
    val name: String = "",
    val key: String? = null,
)

// ── Skill Curator Models ──────────────────────────────────────────────────────

@Immutable
internal data class CuratorStatus(
    val enabled: Boolean = true,
    val paused: Boolean = false,
    val intervalHours: Double? = null,
    val lastRunAt: String? = null,
    val minIdleHours: Double? = null,
    val staleAfterDays: Double? = null,
    val archiveAfterDays: Double? = null,
)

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

// ── Toolsets, Plugins & Connectors Models (Distinct Mechanisms!) ──────────────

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

@Immutable
internal data class HubAgentPlugin(
    val name: String,
    val version: String = "",
    val description: String = "",
    val source: String = "",
    val runtimeStatus: String = "inactive",
    val hasDashboardManifest: Boolean = false,
    val canRemove: Boolean = false,
    val canUpdateGit: Boolean = false,
    val authRequired: Boolean = false,
    val authCommand: String = "",
    val userHidden: Boolean = false,
    val removedReason: String? = null,
)

@Immutable
internal data class ContextEngineOption(
    val name: String,
    val description: String = "",
)

@Immutable
internal data class PluginsHubSnapshot(
    val plugins: List<HubAgentPlugin> = emptyList(),
    val memoryProvider: String = "",
    val contextEngine: String = "",
    val contextOptions: List<ContextEngineOption> = emptyList(),
    val orphanDashboardPluginCount: Int = 0,
)

@Immutable
internal data class PluginCatalogEntry(
    val name: String,
    val description: String = "",
    val repo: String = "",
    val shaShort: String = "",
    val tier: String = "",
    val category: String = "",
    val capabilitySummary: String = "",
    val installed: Boolean = false,
    val installedSha: String? = null,
    val updateAvailable: Boolean = false,
    val runtimeStatus: String? = null,
)

@Immutable
internal data class PluginCatalogRemovedEntry(
    val name: String,
    val repo: String = "",
    val reason: String = "",
    val date: String = "",
)

@Immutable
internal data class PluginCatalogSnapshot(
    val entries: List<PluginCatalogEntry> = emptyList(),
    val removed: List<PluginCatalogRemovedEntry> = emptyList(),
    val generatedAt: String = "",
)

@Immutable
internal data class PluginAutoUpdateConfig(
    val autoApply: Boolean = false,
    val checkHours: Double? = null,
)

@Immutable
internal data class PluginMutationOutcome(
    val ok: Boolean,
    val pluginName: String = "",
    val enabled: Boolean? = null,
    val unchanged: Boolean = false,
    val restartRequired: Boolean = false,
    val consentRequired: Boolean = false,
    val scanBlocked: Boolean = false,
    val consentSha: String? = null,
    val consentHash: String? = null,
    val warnings: List<String> = emptyList(),
    val missingEnv: List<String> = emptyList(),
    val error: String? = null,
)

@Immutable
internal data class PluginBatchUpdateRow(
    val name: String,
    val status: String,
    val detail: String = "",
)

@Immutable
internal data class ConnectorAccountSummary(
    val id: String,
    val label: String,
    val status: String = "",
)

@Immutable
internal data class ConnectorSummary(
    val id: String,
    val name: String,
    val description: String = "",
    val status: String = "",
    val authKind: String = "oauth",
    val accounts: List<ConnectorAccountSummary> = emptyList(),
    val tools: List<String> = emptyList(),
)

/**
 * Full Section M capability management client for Hermes `v1.0.8`:
 * - Skills CRUD, Hub & write approval (`/api/skills`, `/api/config`, `skills.reload`)
 * - Skill Curator (`/api/curator`)
 * - Remote MCP CRUD, OAuth flows & catalog (`/api/mcp/{path}`)
 * - Toolsets & terminal backends (`/api/tools/toolsets`, `/api/tools/terminal/{path}`)
 * - Agent/Dashboard Plugins (`/api/dashboard/plugins/{path}`, `/api/dashboard/agent-plugins/{path}`)
 * - Managed OAuth Connectors (`connectors.*` RPCs — kept distinct from MCP & Plugins)
 */
internal class CapabilityManagementClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val identity: () -> NativeAccountIdentity?,
    private val rpcCaller: CapabilityRpcCaller? = null,
) {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val readHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    private val writeHttp =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    // ── Slash command helpers for pending approval & curator operations ───────

    fun skillsPendingCommand(): String = "/skills pending"

    fun skillsApproveCommand(id: String? = null): String =
        if (id.isNullOrBlank()) "/skills approve" else "/skills approve ${id.trim()}"

    fun skillsRejectCommand(id: String? = null): String =
        if (id.isNullOrBlank()) "/skills reject" else "/skills reject ${id.trim()}"

    fun skillsDiffCommand(id: String? = null): String =
        if (id.isNullOrBlank()) "/skills diff" else "/skills diff ${id.trim()}"

    fun curatorRestoreCommand(skillName: String): String = "/curator restore ${skillName.trim()}"

    fun curatorListArchivedCommand(): String = "/curator list-archived"

    // ── Skills CRUD & Hub ─────────────────────────────────────────────────────

    suspend fun listSkills(profile: String): List<ManagedSkillItem> {
        validateCapabilityProfile(profile)
        val parsed = executeJson("GET", "/api/skills", profile = profile)
        val rows =
            parsed as? JSONArray
                ?: (parsed as? JSONObject)?.optJSONArray("skills")
                ?: throw invalidCapabilityPayload()
        return buildList {
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val name = row.optStringTrim("name").takeIf { it.isNotEmpty() } ?: continue
                add(
                    ManagedSkillItem(
                        name = name,
                        category = row.optStringTrim("category"),
                        description = row.optStringTrim("description"),
                        enabled = row.opt("enabled") as? Boolean ?: true,
                        locked = row.opt("locked") as? Boolean ?: false,
                        usage = row.optNonNegInt("usage"),
                        provenance = row.optStringTrim("provenance").ifBlank { "agent" },
                    ),
                )
            }
        }
    }

    suspend fun getSkillContent(
        profile: String,
        name: String,
    ): SkillContentDocument {
        validateCapabilityProfile(profile)
        val cleanName = requireNonBlankField(name, "技能名称")
        val json =
            executeJson(
                method = "GET",
                path = "/api/skills/content",
                profile = profile,
                query = mapOf("name" to cleanName),
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        return SkillContentDocument(
            name = json.optStringTrim("name").ifBlank { cleanName },
            content = json.opt("content") as? String ?: throw invalidCapabilityPayload(),
            pathHint = sanitizeFreeTextHostPaths(json.optStringTrim("path")),
        )
    }

    suspend fun createSkill(
        profile: String,
        name: String,
        content: String,
        category: String? = null,
    ): SkillMutationResult {
        validateCapabilityProfile(profile)
        val cleanName = requireNonBlankField(name, "技能名称")
        require(content.isNotBlank()) { "技能内容不能为空" }
        val body =
            JSONObject()
                .put("name", cleanName)
                .put("content", content)
                .put("profile", profile)
                .apply {
                    val cleanCat = category?.trim().orEmpty()
                    if (cleanCat.isNotEmpty()) put("category", cleanCat)
                }
        val json = executeJson("POST", "/api/skills", profile = profile, body = body) as? JSONObject ?: throw invalidCapabilityPayload()
        val ok = json.opt("success") as? Boolean ?: json.opt("ok") as? Boolean ?: true
        return SkillMutationResult(
            ok = ok,
            name = json.optStringTrim("name").ifBlank { cleanName },
            message = sanitizeFreeTextHostPaths(json.optStringTrim("message").ifBlank { json.optStringTrim("error") }),
        )
    }

    suspend fun updateSkillContent(
        profile: String,
        name: String,
        content: String,
    ): SkillMutationResult {
        validateCapabilityProfile(profile)
        val cleanName = requireNonBlankField(name, "技能名称")
        val body =
            JSONObject()
                .put("name", cleanName)
                .put("content", content)
                .put("profile", profile)
        val json =
            executeJson("PUT", "/api/skills/content", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        val ok = json.opt("success") as? Boolean ?: json.opt("ok") as? Boolean ?: true
        return SkillMutationResult(
            ok = ok,
            name = json.optStringTrim("name").ifBlank { cleanName },
            message = sanitizeFreeTextHostPaths(json.optStringTrim("message").ifBlank { json.optStringTrim("error") }),
        )
    }

    suspend fun toggleSkill(
        profile: String,
        name: String,
        enabled: Boolean,
    ): SkillMutationResult {
        validateCapabilityProfile(profile)
        val cleanName = requireNonBlankField(name, "技能名称")
        val body =
            JSONObject()
                .put("name", cleanName)
                .put("enabled", enabled)
                .put("profile", profile)
        val json =
            executeJson("PUT", "/api/skills/toggle", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return SkillMutationResult(
            ok = json.opt("ok") as? Boolean ?: true,
            name = json.optStringTrim("name").ifBlank { cleanName },
            enabled = json.opt("enabled") as? Boolean ?: enabled,
        )
    }

    suspend fun lockSkill(
        profile: String,
        name: String,
        locked: Boolean,
    ): SkillMutationResult {
        validateCapabilityProfile(profile)
        val cleanName = requireNonBlankField(name, "技能名称")
        val body =
            JSONObject()
                .put("name", cleanName)
                .put("locked", locked)
                .put("profile", profile)
        val json =
            executeJson("PUT", "/api/skills/lock", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return SkillMutationResult(
            ok = json.opt("ok") as? Boolean ?: true,
            name = json.optStringTrim("name").ifBlank { cleanName },
            locked = json.opt("locked") as? Boolean ?: locked,
        )
    }

    suspend fun reloadSkills(profile: String): SkillMutationResult {
        validateCapabilityProfile(profile)
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关，无法热重载技能", 405)
        val reply = caller.call(profile, "skills.reload", JSONObject().put("profile", profile))
        return SkillMutationResult(
            ok = reply.opt("ok") as? Boolean ?: true,
            message = sanitizeFreeTextHostPaths(reply.optStringTrim("message")),
        )
    }

    suspend fun getSkillsWriteApproval(profile: String): Boolean {
        validateCapabilityProfile(profile)
        val config = executeJson("GET", "/api/config", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        val skillsCfg = config.optJSONObject("skills")
        return skillsCfg?.opt("write_approval") as? Boolean ?: false
    }

    suspend fun setSkillsWriteApproval(
        profile: String,
        enabled: Boolean,
    ): Boolean {
        validateCapabilityProfile(profile)
        val body =
            JSONObject()
                .put("config", JSONObject().put("skills", JSONObject().put("write_approval", enabled)))
                .put("profile", profile)
        executeJson("PUT", "/api/config", profile = profile, body = body)
        return enabled
    }

    suspend fun listSkillHubSources(profile: String): SkillHubSourcesSnapshot {
        validateCapabilityProfile(profile)
        val json =
            executeJson("GET", "/api/skills/hub/sources", profile = profile) as? JSONObject
                ?: throw invalidCapabilityPayload()
        val installed = parseInstalledMapKeys(json.optJSONObject("installed"))
        val sources =
            json.optJSONArray("sources").mapObjects { row ->
                SkillHubSource(
                    id = row.optStringTrim("id"),
                    label = row.optStringTrim("label").ifBlank { row.optStringTrim("id") },
                    available = row.opt("available") as? Boolean ?: true,
                    rateLimited = row.opt("rate_limited") as? Boolean ?: false,
                    searchable = row.opt("searchable") as? Boolean ?: true,
                )
            }.filter { it.id.isNotEmpty() }
        val featured = json.optJSONArray("featured").mapObjects { parseSkillHubEntry(it, installed) }
        return SkillHubSourcesSnapshot(
            sources = sources,
            indexAvailable = json.opt("index_available") as? Boolean ?: false,
            featured = featured,
            installedIdentifiers = installed,
        )
    }

    suspend fun listOfficialSkills(profile: String): List<SkillHubEntry> {
        validateCapabilityProfile(profile)
        val json =
            executeJson("GET", "/api/skills/hub/official", profile = profile) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.optJSONArray("skills").mapObjects { parseSkillHubEntry(it, emptySet()) }
    }

    suspend fun searchSkillHub(
        profile: String,
        query: String,
        source: String = "all",
        limit: Int = 20,
    ): SkillHubSearchResult {
        validateCapabilityProfile(profile)
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return SkillHubSearchResult()
        val json =
            executeJson(
                method = "GET",
                path = "/api/skills/hub/search",
                profile = profile,
                query =
                    mapOf(
                        "q" to cleanQuery,
                        "source" to source.ifBlank { "all" },
                        "limit" to limit.coerceIn(1, 50).toString(),
                    ),
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        val installed = parseInstalledMapKeys(json.optJSONObject("installed"))
        val countsObj = json.optJSONObject("source_counts")
        val counts =
            buildMap {
                if (countsObj != null) {
                    for (k in countsObj.keys()) {
                        put(k, countsObj.optNonNegInt(k))
                    }
                }
            }
        return SkillHubSearchResult(
            results = json.optJSONArray("results").mapObjects { parseSkillHubEntry(it, installed) },
            sourceCounts = counts,
            timedOut = json.optJSONArray("timed_out").toTrimmedStringList(),
            installedIdentifiers = installed,
        )
    }

    suspend fun previewSkillHub(
        profile: String,
        identifier: String,
    ): SkillHubPreview {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(identifier, "技能标识")
        val json =
            executeJson(
                method = "GET",
                path = "/api/skills/hub/preview",
                profile = profile,
                query = mapOf("identifier" to cleanId),
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        return SkillHubPreview(
            name = json.optStringTrim("name").ifBlank { cleanId },
            description = json.optStringTrim("description"),
            source = json.optStringTrim("source"),
            identifier = json.optStringTrim("identifier").ifBlank { cleanId },
            trustLevel = json.optStringTrim("trust_level").ifBlank { "community" },
            repo = json.optNullableString("repo"),
            tags = json.optJSONArray("tags").toTrimmedStringList(),
            skillMd = json.opt("skill_md") as? String ?: "",
            files = json.optJSONArray("files").toTrimmedStringList(),
        )
    }

    suspend fun scanSkillHub(
        profile: String,
        identifier: String,
    ): SkillHubScanResult {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(identifier, "技能标识")
        val json =
            executeJson(
                method = "GET",
                path = "/api/skills/hub/scan",
                profile = profile,
                query = mapOf("identifier" to cleanId),
            ) as? JSONObject ?: throw invalidCapabilityPayload()
        val findings =
            json.optJSONArray("findings").mapObjects { row ->
                SkillHubScanFinding(
                    severity = row.optStringTrim("severity"),
                    category = row.optStringTrim("category"),
                    file = row.optStringTrim("file"),
                    line = row.optNullableInt("line"),
                    description = row.optStringTrim("description"),
                )
            }
        val sevObj = json.optJSONObject("severity_counts")
        val sevCounts =
            buildMap {
                if (sevObj != null) {
                    for (k in sevObj.keys()) {
                        put(k, sevObj.optNonNegInt(k))
                    }
                }
            }
        return SkillHubScanResult(
            name = json.optStringTrim("name").ifBlank { cleanId },
            identifier = json.optStringTrim("identifier").ifBlank { cleanId },
            source = json.optStringTrim("source"),
            trustLevel = json.optStringTrim("trust_level"),
            verdict = json.optStringTrim("verdict"),
            summary = json.optStringTrim("summary"),
            policy = json.optStringTrim("policy"),
            policyReason = json.optStringTrim("policy_reason"),
            findings = findings,
            severityCounts = sevCounts,
        )
    }

    suspend fun installSkillHub(
        profile: String,
        identifier: String,
    ): BackgroundActionReceipt {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(identifier, "技能标识")
        val body = JSONObject().put("identifier", cleanId).put("profile", profile)
        val json = executeJson("POST", "/api/skills/hub/install", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
        return parseBackgroundActionReceipt(json)
    }

    suspend fun uninstallSkillHub(
        profile: String,
        name: String,
    ): BackgroundActionReceipt {
        validateCapabilityProfile(profile)
        val cleanName = requireNonBlankField(name, "技能名称")
        val body = JSONObject().put("name", cleanName).put("profile", profile)
        val json = executeJson("POST", "/api/skills/hub/uninstall", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
        return parseBackgroundActionReceipt(json)
    }

    suspend fun updateSkillsHub(profile: String): BackgroundActionReceipt {
        validateCapabilityProfile(profile)
        val body = JSONObject().put("profile", profile)
        val json = executeJson("POST", "/api/skills/hub/update", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
        return parseBackgroundActionReceipt(json)
    }

    // ── Skill Curator ─────────────────────────────────────────────────────────

    suspend fun getCuratorStatus(profile: String): CuratorStatus {
        validateCapabilityProfile(profile)
        val json = executeJson("GET", "/api/curator", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        return CuratorStatus(
            enabled = json.opt("enabled") as? Boolean ?: true,
            paused = json.opt("paused") as? Boolean ?: false,
            intervalHours = json.optNullableDouble("interval_hours"),
            lastRunAt = json.optNullableString("last_run_at"),
            minIdleHours = json.optNullableDouble("min_idle_hours"),
            staleAfterDays = json.optNullableDouble("stale_after_days"),
            archiveAfterDays = json.optNullableDouble("archive_after_days"),
        )
    }

    suspend fun setCuratorPaused(
        profile: String,
        paused: Boolean,
    ): Boolean {
        validateCapabilityProfile(profile)
        val body = JSONObject().put("paused", paused)
        val json =
            executeJson("PUT", "/api/curator/paused", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.opt("paused") as? Boolean ?: paused
    }

    suspend fun runCuratorNow(profile: String): BackgroundActionReceipt {
        validateCapabilityProfile(profile)
        val json =
            executeJson("POST", "/api/curator/run", profile = profile, body = JSONObject()) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return parseBackgroundActionReceipt(json)
    }

    // ── Remote MCP CRUD, OAuth & Catalog ──────────────────────────────────────

    suspend fun listMcpServers(profile: String): List<McpServerEntry> {
        validateCapabilityProfile(profile)
        val json = executeJson("GET", "/api/mcp/servers", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        return json.optJSONArray("servers").mapObjects(::parseMcpServerEntry)
    }

    suspend fun addMcpServer(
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
        val json = executeJson("POST", "/api/mcp/servers", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
        return parseMcpServerEntry(json)
    }

    suspend fun replaceMcpServers(
        profile: String,
        servers: JSONObject,
    ): Boolean {
        validateCapabilityProfile(profile)
        val body = JSONObject().put("servers", servers).put("profile", profile)
        val json = executeJson("PUT", "/api/mcp/servers", profile = profile, body = body) as? JSONObject
            ?: throw invalidCapabilityPayload()
        return json.opt("ok") as? Boolean ?: true
    }

    suspend fun deleteMcpServer(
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

    suspend fun testMcpServer(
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

    suspend fun startMcpOAuth(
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

    suspend fun pollMcpOAuthFlow(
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

    suspend fun cancelMcpOAuthFlow(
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

    suspend fun setMcpServerEnabled(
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

    suspend fun setMcpServerTools(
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

    suspend fun getMcpCatalog(profile: String): McpCatalogResult {
        validateCapabilityProfile(profile)
        val json = executeJson("GET", "/api/mcp/catalog", profile = profile) as? JSONObject ?: throw invalidCapabilityPayload()
        val entries =
            json.optJSONArray("entries").mapObjects { row ->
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

    suspend fun installMcpCatalogEntry(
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

    // ── Toolsets & Terminal Backends ──────────────────────────────────────────

    suspend fun listToolsets(profile: String): List<ToolsetItem> {
        validateCapabilityProfile(profile)
        val parsed = executeJson("GET", "/api/tools/toolsets", profile = profile)
        val rows =
            parsed as? JSONArray
                ?: (parsed as? JSONObject)?.optJSONArray("toolsets")
                ?: throw invalidCapabilityPayload()
        return rows.mapObjects { row ->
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

    suspend fun toggleToolset(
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

    suspend fun getToolsetConfig(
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

    suspend fun getToolsetModels(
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
            json.optJSONArray("models").mapObjects { row ->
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

    suspend fun selectToolsetModel(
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

    suspend fun selectToolsetProvider(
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

    suspend fun saveToolsetEnv(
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

    suspend fun runToolsetPostSetup(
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

    suspend fun getTerminalBackends(profile: String): TerminalBackendsSnapshot {
        validateCapabilityProfile(profile)
        val json = executeJson("GET", "/api/tools/terminal/backends", profile = profile) as? JSONObject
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

    suspend fun selectTerminalBackend(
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

    // ── Plugins Hub, Catalog, Lifecycle & Auto-Update ─────────────────────────

    suspend fun rescanDashboardPlugins(profile: String): Int {
        validateCapabilityProfile(profile)
        val json =
            executeJson("GET", "/api/dashboard/plugins/rescan", profile = profile) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.optNonNegInt("count")
    }

    suspend fun getPluginsHub(profile: String): PluginsHubSnapshot {
        validateCapabilityProfile(profile)
        val json =
            executeJson("GET", "/api/dashboard/plugins/hub", profile = profile) as? JSONObject
                ?: throw invalidCapabilityPayload()
        val plugins =
            json.optJSONArray("plugins").mapObjects { row ->
                HubAgentPlugin(
                    name = row.optStringTrim("name"),
                    version = row.optStringTrim("version"),
                    description = row.optStringTrim("description"),
                    source = row.optStringTrim("source"),
                    runtimeStatus = row.optStringTrim("runtime_status").ifBlank { "inactive" },
                    hasDashboardManifest = row.opt("has_dashboard_manifest") as? Boolean ?: false,
                    canRemove = row.opt("can_remove") as? Boolean ?: false,
                    canUpdateGit = row.opt("can_update_git") as? Boolean ?: false,
                    authRequired = row.opt("auth_required") as? Boolean ?: false,
                    authCommand = row.optStringTrim("auth_command"),
                    userHidden = row.opt("user_hidden") as? Boolean ?: false,
                    removedReason = row.optNullableString("removed_reason"),
                )
            }.filter { it.name.isNotEmpty() }
        val providersObj = json.optJSONObject("providers")
        val contextOptions =
            providersObj?.optJSONArray("context_options").mapObjects { row ->
                ContextEngineOption(
                    name = row.optStringTrim("name"),
                    description = row.optStringTrim("description"),
                )
            }
        return PluginsHubSnapshot(
            plugins = plugins,
            memoryProvider = providersObj?.optStringTrim("memory_provider").orEmpty(),
            contextEngine = providersObj?.optStringTrim("context_engine").orEmpty(),
            contextOptions = contextOptions,
            orphanDashboardPluginCount = json.optJSONArray("orphan_dashboard_plugins")?.length() ?: 0,
        )
    }

    suspend fun getPluginsCatalog(): PluginCatalogSnapshot {
        val json =
            executeJson("GET", "/api/dashboard/plugins/catalog", profile = null) as? JSONObject
                ?: throw invalidCapabilityPayload()
        val entries =
            json.optJSONArray("entries").mapObjects { row ->
                PluginCatalogEntry(
                    name = row.optStringTrim("name"),
                    description = row.optStringTrim("description"),
                    repo = row.optStringTrim("repo"),
                    shaShort = row.optStringTrim("sha_short"),
                    tier = row.optStringTrim("tier"),
                    category = row.optStringTrim("category"),
                    capabilitySummary = row.optStringTrim("capability_summary"),
                    installed = row.opt("installed") as? Boolean ?: false,
                    installedSha = row.optNullableString("installed_sha"),
                    updateAvailable = row.opt("update_available") as? Boolean ?: false,
                    runtimeStatus = row.optNullableString("runtime_status"),
                )
            }.filter { it.name.isNotEmpty() }
        val removed =
            json.optJSONArray("removed").mapObjects { row ->
                PluginCatalogRemovedEntry(
                    name = row.optStringTrim("name"),
                    repo = row.optStringTrim("repo"),
                    reason = row.optStringTrim("reason"),
                    date = row.optStringTrim("date"),
                )
            }
        return PluginCatalogSnapshot(
            entries = entries,
            removed = removed,
            generatedAt = json.optStringTrim("generated_at"),
        )
    }

    suspend fun getPluginAutoUpdate(): PluginAutoUpdateConfig {
        val json =
            executeJson("GET", "/api/dashboard/plugins/auto-update", profile = null) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return PluginAutoUpdateConfig(
            autoApply = json.opt("auto_apply") as? Boolean ?: false,
            checkHours = json.optNullableDouble("check_hours"),
        )
    }

    suspend fun setPluginAutoUpdate(enabled: Boolean): PluginAutoUpdateConfig {
        val body = JSONObject().put("enabled", enabled)
        val json =
            executeJson("PUT", "/api/dashboard/plugins/auto-update", profile = null, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return PluginAutoUpdateConfig(
            autoApply = json.opt("auto_apply") as? Boolean ?: enabled,
            checkHours = json.optNullableDouble("check_hours"),
        )
    }

    suspend fun installAgentPlugin(
        identifier: String = "",
        catalogName: String? = null,
        force: Boolean = false,
        enable: Boolean = true,
        ref: String? = null,
        inspectedSha: String? = null,
        consentSha: String? = null,
        consentHash: String? = null,
    ): PluginMutationOutcome {
        val cleanId = identifier.trim()
        val cleanCatalog = catalogName?.trim().orEmpty()
        require(cleanId.isNotEmpty() || cleanCatalog.isNotEmpty()) { "请提供插件标识或目录名称" }
        val body =
            JSONObject()
                .put("identifier", cleanId)
                .put("force", force)
                .put("enable", enable)
                .apply {
                    if (cleanCatalog.isNotEmpty()) put("catalog_name", cleanCatalog)
                    ref?.trim()?.takeIf { it.isNotEmpty() }?.let { put("ref", it) }
                    inspectedSha?.trim()?.takeIf { it.isNotEmpty() }?.let { put("inspected_sha", it) }
                    if (!consentSha.isNullOrBlank() && !consentHash.isNullOrBlank()) {
                        put(
                            "capability_consent",
                            JSONObject().put("sha", consentSha.trim()).put("hash", consentHash.trim()),
                        )
                    }
                }
        val json =
            executeJson("POST", "/api/dashboard/agent-plugins/install", profile = null, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return parsePluginMutationOutcome(json, cleanCatalog.ifEmpty { cleanId })
    }

    suspend fun enableAgentPlugin(name: String): PluginMutationOutcome {
        val safePath = validatePluginRouteName(name)
        val json =
            executeJson("POST", "/api/dashboard/agent-plugins/$safePath/enable", profile = null, body = JSONObject()) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return parsePluginMutationOutcome(json, safePath)
    }

    suspend fun disableAgentPlugin(name: String): PluginMutationOutcome {
        val safePath = validatePluginRouteName(name)
        val json =
            executeJson("POST", "/api/dashboard/agent-plugins/$safePath/disable", profile = null, body = JSONObject()) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return parsePluginMutationOutcome(json, safePath)
    }

    suspend fun updateAgentPlugin(
        name: String,
        acceptCapabilities: Boolean = false,
        force: Boolean = false,
    ): PluginMutationOutcome {
        val safePath = validatePluginRouteName(name)
        val body =
            JSONObject()
                .put("accept_capabilities", acceptCapabilities)
                .put("force", force)
        val json =
            executeJson("POST", "/api/dashboard/agent-plugins/$safePath/update", profile = null, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return parsePluginMutationOutcome(json, safePath)
    }

    suspend fun updateAllAgentPlugins(): List<PluginBatchUpdateRow> {
        val json =
            executeJson("POST", "/api/dashboard/agent-plugins/update-all", profile = null, body = JSONObject()) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.optJSONArray("results").mapObjects { row ->
            PluginBatchUpdateRow(
                name = row.optStringTrim("name"),
                status = row.optStringTrim("status"),
                detail = sanitizeFreeTextHostPaths(row.optStringTrim("detail").ifBlank { row.optStringTrim("error") }),
            )
        }
    }

    suspend fun removeAgentPlugin(name: String): PluginMutationOutcome {
        val safePath = validatePluginRouteName(name)
        val json =
            executeJson("DELETE", "/api/dashboard/agent-plugins/$safePath", profile = null) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return parsePluginMutationOutcome(json, safePath)
    }

    suspend fun setPluginVisibility(
        profile: String,
        name: String,
        hidden: Boolean,
    ): Boolean {
        validateCapabilityProfile(profile)
        val safePath = validatePluginRouteName(name)
        val body = JSONObject().put("hidden", hidden)
        val json =
            executeJson("POST", "/api/dashboard/plugins/$safePath/visibility", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.opt("hidden") as? Boolean ?: hidden
    }

    suspend fun savePluginProviders(
        profile: String,
        memoryProvider: String? = null,
        contextEngine: String? = null,
    ): Boolean {
        validateCapabilityProfile(profile)
        val body =
            JSONObject().apply {
                if (memoryProvider != null) put("memory_provider", memoryProvider)
                if (contextEngine != null) put("context_engine", contextEngine)
            }
        val json =
            executeJson("PUT", "/api/dashboard/plugin-providers", profile = profile, body = body) as? JSONObject
                ?: throw invalidCapabilityPayload()
        return json.opt("ok") as? Boolean ?: true
    }

    // ── Managed OAuth Connectors (Distinct `connectors.*` RPC Surface) ────────

    val supportsConnectorsRpc: Boolean get() = rpcCaller != null

    suspend fun listConnectors(profile: String): List<ConnectorSummary> {
        validateCapabilityProfile(profile)
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关，无法读取托管连接器", 405)
        val params =
            JSONObject()
                .put("owner", JSONObject().put("type", "account"))
                .put("profile", profile)
        val reply = caller.call(profile, "connectors.list", params)
        val rows = reply.optJSONArray("connectors") ?: reply.optJSONArray("items") ?: JSONArray()
        return rows.mapObjects(::parseConnectorSummary).filter { it.id.isNotEmpty() }
    }

    suspend fun listConnectorCatalog(profile: String): List<ConnectorSummary> {
        validateCapabilityProfile(profile)
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关，无法读取连接器目录", 405)
        val reply = caller.call(profile, "connectors.catalog", JSONObject().put("profile", profile))
        val rows = reply.optJSONArray("connectors") ?: reply.optJSONArray("entries") ?: reply.optJSONArray("items") ?: JSONArray()
        return rows.mapObjects(::parseConnectorSummary).filter { it.id.isNotEmpty() }
    }

    suspend fun listConnectorAccounts(
        profile: String,
        connectorId: String,
    ): List<ConnectorAccountSummary> {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(connectorId, "连接器标识")
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关", 405)
        val reply =
            caller.call(
                profile,
                "connectors.accounts",
                JSONObject().put("connector", cleanId).put("profile", profile),
            )
        return (reply.optJSONArray("accounts") ?: JSONArray()).mapObjects { row ->
            ConnectorAccountSummary(
                id = row.optStringTrim("connection_id").ifBlank { row.optStringTrim("id").ifBlank { row.optStringTrim("account_id") } },
                label = row.optStringTrim("label").ifBlank { row.optStringTrim("alias").ifBlank { row.optStringTrim("name") } },
                status = row.optStringTrim("status"),
            )
        }.filter { it.id.isNotEmpty() }
    }

    suspend fun connectConnector(
        profile: String,
        connectorId: String,
    ): JSONObject {
        validateCapabilityProfile(profile)
        val cleanId = requireNonBlankField(connectorId, "连接器标识")
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关", 405)
        val params =
            JSONObject()
                .put("owner", JSONObject().put("type", "account"))
                .put("connectors", JSONArray().put(cleanId))
                .put("profile", profile)
        return caller.call(profile, "connectors.connect", params)
    }

    suspend fun removeConnectorAccount(
        profile: String,
        connectorId: String,
        accountId: String,
    ): Boolean {
        validateCapabilityProfile(profile)
        requireNonBlankField(connectorId, "连接器标识")
        val cleanConnectionId = requireNonBlankField(accountId, "账号标识")
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关", 405)
        val reply =
            caller.call(
                profile,
                "connectors.accounts.remove",
                JSONObject()
                    .put("connection_id", cleanConnectionId)
                    .put("profile", profile),
            )
        return reply.opt("ok") as? Boolean
            ?: (reply.optStringTrim("status") == "removed" || reply.optStringTrim("connection_id").isNotEmpty())
    }

    suspend fun listConnectorTools(
        profile: String,
        connectorId: String,
    ): List<String> {
        validateCapabilityProfile(profile)
        val cleanSlug = requireNonBlankField(connectorId, "连接器标识")
        val caller = rpcCaller ?: throw ApiException("当前连接未开启实时网关", 405)
        val reply =
            caller.call(
                profile,
                "connectors.tools",
                JSONObject()
                    .put("slug", cleanSlug)
                    .put("refresh", false)
                    .put("profile", profile),
            )
        val arr = reply.optJSONArray("tools") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                when (val entry = arr.opt(i)) {
                    is String -> entry.trim().takeIf { it.isNotEmpty() }?.let(::add)
                    is JSONObject ->
                        entry
                            .optStringTrim("name")
                            .ifBlank { entry.optStringTrim("slug") }
                            .takeIf { it.isNotEmpty() }
                            ?.let(::add)
                }
            }
        }
    }

    // ── Shared Strict HTTP Execution ──────────────────────────────────────────

    private suspend fun executeJson(
        method: String,
        path: String,
        profile: String?,
        query: Map<String, String> = emptyMap(),
        body: JSONObject? = null,
    ): Any {
        val owner = identity() ?: throw ApiException(LOGIN_EXPIRED_MESSAGE, 401)
        val urlBuilder = buildOriginUrlBuilder(origin, path)
        if (profile != null) {
            urlBuilder.addQueryParameter("profile", profile)
        }
        query.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val isWrite = method != "GET"
        val requestBody =
            if (isWrite && body != null) {
                OneShotRequestBody(body.toString().encodeToByteArray(), jsonMedia)
            } else if (isWrite && method != "DELETE") {
                OneShotRequestBody("{}".encodeToByteArray(), jsonMedia)
            } else {
                null
            }
        val guard =
            NativeWriteGuard {
                if (identity() != owner) throw ApiException("登录状态已更改", 401)
            }
        val request =
            Request
                .Builder()
                .url(urlBuilder.build())
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .apply { if (isWrite) tag(NativeWriteGuard::class.java, guard) }
                .build()
        if (isWrite) guard.verify()
        val transport = if (isWrite) writeHttp else readHttp
        return suspendCancellableCoroutine { continuation ->
            val call = transport.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(ApiException("网络或服务器暂不可用，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { res ->
                                    val rawBytes = readBoundedResponseBytes(res, MAX_CAPABILITY_MGMT_BYTES)
                                    val rawText =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(rawBytes))
                                            .toString()
                                    if (!res.isSuccessful) {
                                        val detail = extractServerErrorDetail(rawText)
                                        throw capabilityManagementHttpError(res.code, detail)
                                    }
                                    if (identity() != owner) throw ApiException("登录状态已更改", 401)
                                    val parsed =
                                        if (rawText.isBlank()) {
                                            JSONObject().put("ok", true)
                                        } else {
                                            StrictJsonReader(rawText).read()
                                        }
                                    if (profile != null && parsed is JSONObject && parsed.has("profile") &&
                                        !parsed.isNull("profile") && parsed.opt("profile") != profile
                                    ) {
                                        throw ApiException("返回的能力数据与所选 Bot 不一致", 502)
                                    }
                                    parsed
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw invalidCapabilityPayload()
                                    is IOException ->
                                        throw ApiException("读取服务器响应失败，请稍后重试", 503, retryable = true, maybeAccepted = isWrite)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }
}

// ── Shared Parsing & Validation Helpers (package-internal for MemoryEditorClient) ─

internal fun validateCapabilityProfile(profile: String) {
    require(nativeProfileName.matches(profile)) { "Bot 名称格式无效" }
    if (profile == "current") {
        throw ApiException("服务器将 current 视为当前 Bot 别名，请指定明确的 Bot 名称", 400)
    }
}

internal fun buildOriginUrlBuilder(
    origin: HttpUrl,
    path: String,
): HttpUrl.Builder {
    val builder = origin.newBuilder()
    val segments = path.trimStart('/').split('/').filter { it.isNotEmpty() }
    for (segment in segments) {
        builder.addPathSegment(segment)
    }
    return builder
}

internal fun requireNonBlankField(
    raw: String,
    label: String,
): String {
    val clean = raw.trim()
    require(clean.isNotEmpty()) { "${label}不能为空" }
    return clean
}

internal fun validatePathSegment(
    raw: String,
    label: String,
): String {
    val clean = requireNonBlankField(raw, label)
    require(".." !in clean && "/" !in clean && "\\" !in clean && clean.none(Char::isISOControl)) {
        "${label}包含非法字符"
    }
    return clean
}

private fun validatePluginRouteName(raw: String): String {
    val clean = raw.trim().trim('/')
    require(clean.isNotEmpty() && ".." !in clean && "\\" !in clean && clean.none(Char::isISOControl)) {
        "插件名称格式无效"
    }
    return clean
}

internal fun readBoundedResponseBytes(
    response: Response,
    maxBytes: Long,
): ByteArray {
    val source = response.body.source()
    if (response.body.contentLength() > maxBytes || source.request(maxBytes + 1)) {
        throw ApiException("服务器返回数据超过大小上限", 503, retryable = true)
    }
    return source.readByteArray()
}

internal fun extractServerErrorDetail(rawText: String): String? {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty() || trimmed.length > 8192) return null
    val parsed = runCatching { StrictJsonReader(trimmed).read() as? JSONObject }.getOrNull() ?: return null
    val detail =
        (parsed.opt("detail") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (parsed.opt("error") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (parsed.opt("message") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
    return sanitizeFreeTextHostPaths(detail).take(240)
}

internal fun capabilityManagementHttpError(
    code: Int,
    detail: String?,
): ApiException {
    val message =
        when (code) {
            401 -> LOGIN_EXPIRED_MESSAGE
            403 -> detail?.ifBlank { null } ?: "当前账号无权执行此操作"
            404 -> detail?.ifBlank { null } ?: "未找到对应项目或服务器暂不支持此项"
            405, 501 -> "当前服务器暂不支持此功能"
            409 -> detail?.ifBlank { null } ?: "操作冲突或该设置由管理员锁定"
            410 -> detail?.ifBlank { null } ?: "此接口已被服务器移除"
            429 -> detail?.ifBlank { null } ?: "请求过于频繁，请稍后重试"
            in 400..499 -> detail?.ifBlank { null } ?: "请求参数无效"
            else -> detail?.ifBlank { null } ?: "服务器暂不可用，请稍后重试"
        }
    return ApiException(
        message = message,
        httpCode = code,
        retryable = code == 429 || (code in 500..599 && code != 501),
    )
}

internal fun invalidCapabilityPayload(): ApiException = ApiException("服务器返回的数据格式无效，暂时无法读取", 502, retryable = true)

internal fun JSONObject.optStringTrim(key: String): String =
    if (isNull(key)) "" else (opt(key) as? String)?.trim().orEmpty()

internal fun JSONObject.optNullableString(key: String): String? = optStringTrim(key).takeIf { it.isNotEmpty() }

internal fun JSONObject.optNonNegInt(key: String): Int =
    when (val v = opt(key)) {
        is Int -> v.coerceAtLeast(0)
        is Long -> v.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        is Double -> if (v.isFinite() && v >= 0.0) v.toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else 0
        else -> 0
    }

internal fun JSONObject.optNullableInt(key: String): Int? =
    when (val v = opt(key)) {
        is Int -> v
        is Long -> v.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
        is Double -> if (v.isFinite()) v.toInt() else null
        else -> null
    }

internal fun JSONObject.optNullableDouble(key: String): Double? =
    when (val v = opt(key)) {
        is Double -> if (v.isFinite()) v else null
        is Number -> v.toDouble().takeIf { it.isFinite() }
        else -> null
    }

internal fun JSONArray?.toTrimmedStringList(): List<String> {
    if (this == null) return emptyList()
    return buildList {
        for (i in 0 until length()) {
            (opt(i) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
        }
    }
}

internal inline fun <T> JSONArray?.mapObjects(transform: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return buildList {
        for (i in 0 until length()) {
            val row = optJSONObject(i) ?: continue
            add(transform(row))
        }
    }
}

private fun parseInstalledMapKeys(obj: JSONObject?): Set<String> {
    if (obj == null) return emptySet()
    val set = LinkedHashSet<String>()
    for (k in obj.keys()) {
        set.add(k)
    }
    return set
}

private fun parseSkillHubEntry(
    row: JSONObject,
    installedSet: Set<String>,
): SkillHubEntry {
    val identifier = row.optStringTrim("identifier")
    return SkillHubEntry(
        name = row.optStringTrim("name").ifBlank { identifier },
        description = row.optStringTrim("description"),
        source = row.optStringTrim("source"),
        identifier = identifier,
        trustLevel = row.optStringTrim("trust_level").ifBlank { "community" },
        repo = row.optNullableString("repo"),
        tags = row.optJSONArray("tags").toTrimmedStringList(),
        category = row.optStringTrim("category"),
        installed = (row.opt("installed") as? Boolean) ?: (identifier.isNotEmpty() && identifier in installedSet),
    )
}

private fun parseBackgroundActionReceipt(json: JSONObject): BackgroundActionReceipt =
    BackgroundActionReceipt(
        ok = json.opt("ok") as? Boolean ?: true,
        pid =
            when (val pid = json.opt("pid")) {
                is Long -> pid
                is Int -> pid.toLong()
                else -> null
            },
        name = json.optStringTrim("name"),
        key = json.optNullableString("key"),
    )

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
    arr.mapObjects { row ->
        ToolsetEnvVar(
            key = row.optStringTrim("key"),
            prompt = row.optStringTrim("prompt").ifBlank { row.optStringTrim("key") },
            url = row.optNullableString("url"),
            defaultValue = row.optNullableString("default"),
            isSet = row.opt("is_set") as? Boolean ?: false,
        )
    }.filter { it.key.isNotEmpty() }

private fun parsePluginMutationOutcome(
    json: JSONObject,
    fallbackName: String,
): PluginMutationOutcome {
    val consentObj = json.optJSONObject("capability_consent") ?: json.optJSONObject("consent")
    return PluginMutationOutcome(
        ok = json.opt("ok") as? Boolean ?: false,
        pluginName = json.optStringTrim("plugin_name").ifBlank { json.optStringTrim("name").ifBlank { fallbackName } },
        enabled = json.opt("enabled") as? Boolean,
        unchanged = json.opt("unchanged") as? Boolean ?: false,
        restartRequired = json.opt("restart_required") as? Boolean ?: false,
        consentRequired = json.opt("consent_required") as? Boolean ?: false,
        scanBlocked = json.opt("scan_blocked") as? Boolean ?: false,
        consentSha = consentObj?.optNullableString("sha") ?: json.optNullableString("inspected_sha") ?: json.optNullableString("sha"),
        consentHash = consentObj?.optNullableString("hash") ?: json.optNullableString("hash"),
        warnings = json.optJSONArray("warnings").toTrimmedStringList(),
        missingEnv = json.optJSONArray("missing_env").toTrimmedStringList(),
        error = json.optNullableString("error")?.let(::sanitizeFreeTextHostPaths),
    )
}

private fun parseConnectorSummary(row: JSONObject): ConnectorSummary {
    val accounts =
        row.optJSONArray("accounts").mapObjects { acc ->
            ConnectorAccountSummary(
                id = acc.optStringTrim("connection_id").ifBlank { acc.optStringTrim("id").ifBlank { acc.optStringTrim("account_id") } },
                label = acc.optStringTrim("label").ifBlank { acc.optStringTrim("alias").ifBlank { acc.optStringTrim("name") } },
                status = acc.optStringTrim("status"),
            )
        }
    val resolvedId =
        row
            .optStringTrim("connector")
            .ifBlank { row.optStringTrim("slug").ifBlank { row.optStringTrim("id").ifBlank { row.optStringTrim("name") } } }
    val resolvedStatus =
        row
            .optStringTrim("connection_status")
            .ifBlank { row.optStringTrim("status") }
            .ifBlank { if (row.opt("connected") == true || accounts.isNotEmpty()) "connected" else "available" }
    return ConnectorSummary(
        id = resolvedId,
        name = row.optStringTrim("name").ifBlank { resolvedId },
        description = row.optStringTrim("description"),
        status = resolvedStatus,
        authKind = row.optStringTrim("auth_kind").ifBlank { row.optStringTrim("auth").ifBlank { "oauth" } },
        accounts = accounts,
        tools = row.optJSONArray("tools").toTrimmedStringList(),
    )
}
