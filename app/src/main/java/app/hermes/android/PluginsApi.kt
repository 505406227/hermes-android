package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

// ── Plugins & Managed Connectors Models ───────────────────────────────────────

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

// ── Per-Profile Plugin Operations (Accept `?profile=` on Server) ──────────────

internal suspend fun CapabilityManagementClient.rescanDashboardPlugins(profile: String): Int {
    validateCapabilityProfile(profile)
    val json =
        executeJson("GET", "/api/dashboard/plugins/rescan", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    return json.optNonNegInt("count")
}

internal suspend fun CapabilityManagementClient.getPluginsHub(profile: String): PluginsHubSnapshot {
    validateCapabilityProfile(profile)
    val json =
        executeJson("GET", "/api/dashboard/plugins/hub", profile = profile) as? JSONObject
            ?: throw invalidCapabilityPayload()
    val plugins =
        json
            .optJSONArray("plugins")
            .mapObjects { row ->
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

internal suspend fun CapabilityManagementClient.setPluginVisibility(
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

internal suspend fun CapabilityManagementClient.savePluginProviders(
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

// ── Server-Primary-Profile Plugin Operations (`_config_profile_scope(None)`) ──
// Server REST mutations in dashboard_ui.py always target the serving primary profile.
// Pass the caller's `profile` whenever known so non-primary Bots cannot mutate the primary profile.

internal suspend fun CapabilityManagementClient.getPluginsCatalog(profile: String? = null): PluginCatalogSnapshot {
    val json =
        executeJson(
            method = "GET",
            path = "/api/dashboard/plugins/catalog",
            profile = null,
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_READ,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    val entries =
        json
            .optJSONArray("entries")
            .mapObjects { row ->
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

internal suspend fun CapabilityManagementClient.getPluginAutoUpdate(profile: String? = null): PluginAutoUpdateConfig {
    val json =
        executeJson(
            method = "GET",
            path = "/api/dashboard/plugins/auto-update",
            profile = null,
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_READ,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return PluginAutoUpdateConfig(
        autoApply = json.opt("auto_apply") as? Boolean ?: false,
        checkHours = json.optNullableDouble("check_hours"),
    )
}

internal suspend fun CapabilityManagementClient.setPluginAutoUpdate(
    enabled: Boolean,
    profile: String? = null,
): PluginAutoUpdateConfig {
    val body = JSONObject().put("enabled", enabled)
    val json =
        executeJson(
            method = "PUT",
            path = "/api/dashboard/plugins/auto-update",
            profile = null,
            body = body,
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return PluginAutoUpdateConfig(
        autoApply = json.opt("auto_apply") as? Boolean ?: enabled,
        checkHours = json.optNullableDouble("check_hours"),
    )
}

internal suspend fun CapabilityManagementClient.installAgentPlugin(
    identifier: String = "",
    catalogName: String? = null,
    force: Boolean = false,
    enable: Boolean = true,
    ref: String? = null,
    inspectedSha: String? = null,
    consentSha: String? = null,
    consentHash: String? = null,
    profile: String? = null,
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
        executeJson(
            method = "POST",
            path = "/api/dashboard/agent-plugins/install",
            profile = null,
            body = body,
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parsePluginMutationOutcome(json, cleanCatalog.ifEmpty { cleanId })
}

internal suspend fun CapabilityManagementClient.enableAgentPlugin(
    name: String,
    profile: String? = null,
): PluginMutationOutcome {
    val safePath = validatePluginRouteName(name)
    val json =
        executeJson(
            method = "POST",
            path = "/api/dashboard/agent-plugins/$safePath/enable",
            profile = null,
            body = JSONObject(),
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parsePluginMutationOutcome(json, safePath)
}

internal suspend fun CapabilityManagementClient.disableAgentPlugin(
    name: String,
    profile: String? = null,
): PluginMutationOutcome {
    val safePath = validatePluginRouteName(name)
    val json =
        executeJson(
            method = "POST",
            path = "/api/dashboard/agent-plugins/$safePath/disable",
            profile = null,
            body = JSONObject(),
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parsePluginMutationOutcome(json, safePath)
}

internal suspend fun CapabilityManagementClient.updateAgentPlugin(
    name: String,
    acceptCapabilities: Boolean = false,
    force: Boolean = false,
    profile: String? = null,
): PluginMutationOutcome {
    val safePath = validatePluginRouteName(name)
    val body =
        JSONObject()
            .put("accept_capabilities", acceptCapabilities)
            .put("force", force)
    val json =
        executeJson(
            method = "POST",
            path = "/api/dashboard/agent-plugins/$safePath/update",
            profile = null,
            body = body,
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parsePluginMutationOutcome(json, safePath)
}

internal suspend fun CapabilityManagementClient.updateAllAgentPlugins(profile: String? = null): List<PluginBatchUpdateRow> {
    val json =
        executeJson(
            method = "POST",
            path = "/api/dashboard/agent-plugins/update-all",
            profile = null,
            body = JSONObject(),
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return json.optJSONArray("results").mapObjects { row ->
        PluginBatchUpdateRow(
            name = row.optStringTrim("name"),
            status = row.optStringTrim("status"),
            detail = sanitizeFreeTextHostPaths(row.optStringTrim("detail").ifBlank { row.optStringTrim("error") }),
        )
    }
}

internal suspend fun CapabilityManagementClient.removeAgentPlugin(
    name: String,
    profile: String? = null,
): PluginMutationOutcome {
    val safePath = validatePluginRouteName(name)
    val json =
        executeJson(
            method = "DELETE",
            path = "/api/dashboard/agent-plugins/$safePath",
            profile = null,
            operationKind = CapabilityOperationKind.SERVER_PRIMARY_WRITE,
            requestedProfile = profile,
        ) as? JSONObject ?: throw invalidCapabilityPayload()
    return parsePluginMutationOutcome(json, safePath)
}

// ── Managed OAuth Connectors (Distinct `connectors.*` RPC Surface) ────────────

internal suspend fun CapabilityManagementClient.listConnectors(profile: String): List<ConnectorSummary> {
    val reply =
        executeRpc(
            profile = profile,
            method = "connectors.list",
            params = JSONObject().put("owner", JSONObject().put("type", "account")),
            isWrite = false,
            missingRpcMessage = "当前连接未开启实时网关，无法读取托管连接器",
        )
    val rows = reply.optJSONArray("connectors") ?: reply.optJSONArray("items") ?: JSONArray()
    return rows.mapObjects(::parseConnectorSummary).filter { it.id.isNotEmpty() }
}

internal suspend fun CapabilityManagementClient.listConnectorCatalog(profile: String): List<ConnectorSummary> {
    val reply =
        executeRpc(
            profile = profile,
            method = "connectors.catalog",
            isWrite = false,
            missingRpcMessage = "当前连接未开启实时网关，无法读取连接器目录",
        )
    val rows = reply.optJSONArray("connectors") ?: reply.optJSONArray("entries") ?: reply.optJSONArray("items") ?: JSONArray()
    return rows.mapObjects(::parseConnectorSummary).filter { it.id.isNotEmpty() }
}

internal suspend fun CapabilityManagementClient.listConnectorAccounts(
    profile: String,
    connectorId: String,
): List<ConnectorAccountSummary> {
    validateCapabilityProfile(profile)
    val cleanId = requireNonBlankField(connectorId, "连接器标识")
    val reply =
        executeRpc(
            profile = profile,
            method = "connectors.accounts",
            params = JSONObject().put("connector", cleanId),
            isWrite = false,
        )
    return (reply.optJSONArray("accounts") ?: JSONArray())
        .mapObjects { row ->
            ConnectorAccountSummary(
                id = row.optStringTrim("connection_id").ifBlank { row.optStringTrim("id").ifBlank { row.optStringTrim("account_id") } },
                label = row.optStringTrim("label").ifBlank { row.optStringTrim("alias").ifBlank { row.optStringTrim("name") } },
                status = row.optStringTrim("status"),
            )
        }.filter { it.id.isNotEmpty() }
}

internal suspend fun CapabilityManagementClient.connectConnector(
    profile: String,
    connectorId: String,
): JSONObject {
    validateCapabilityProfile(profile)
    val cleanId = requireNonBlankField(connectorId, "连接器标识")
    val params =
        JSONObject()
            .put("owner", JSONObject().put("type", "account"))
            .put("connectors", JSONArray().put(cleanId))
    return executeRpc(
        profile = profile,
        method = "connectors.connect",
        params = params,
        isWrite = true,
    )
}

internal suspend fun CapabilityManagementClient.removeConnectorAccount(
    profile: String,
    connectorId: String,
    accountId: String,
): Boolean {
    validateCapabilityProfile(profile)
    requireNonBlankField(connectorId, "连接器标识")
    val cleanConnectionId = requireNonBlankField(accountId, "账号标识")
    val reply =
        executeRpc(
            profile = profile,
            method = "connectors.accounts.remove",
            params = JSONObject().put("connection_id", cleanConnectionId),
            isWrite = true,
        )
    return reply.opt("ok") as? Boolean
        ?: (reply.optStringTrim("status") == "removed" || reply.optStringTrim("connection_id").isNotEmpty())
}

internal suspend fun CapabilityManagementClient.listConnectorTools(
    profile: String,
    connectorId: String,
): List<String> {
    validateCapabilityProfile(profile)
    val cleanSlug = requireNonBlankField(connectorId, "连接器标识")
    val reply =
        executeRpc(
            profile = profile,
            method = "connectors.tools",
            params = JSONObject().put("slug", cleanSlug).put("refresh", false),
            isWrite = false,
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

// ── Plugins & Connectors Private Helpers ──────────────────────────────────────

private fun validatePluginRouteName(raw: String): String {
    val clean = raw.trim().trim('/')
    val segments = clean.split('/')
    require(
        clean.isNotEmpty() &&
            ".." !in clean &&
            "\\" !in clean &&
            clean.none(Char::isISOControl) &&
            segments.none { it.isEmpty() || it == "." || it == ".." },
    ) {
        "插件名称格式无效"
    }
    return clean
}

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
