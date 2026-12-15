package app.hermes.android

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

internal data class BotProfileDetails(
    val summary: BotProfileSummary,
    val description: String,
    val soul: String,
    val model: String,
    val provider: String,
    private val mcpServers: List<McpServerCapabilityItem>? = null,
    private val malformedMcpSummary: Boolean = false,
) {
    fun readMcpServers(): List<McpServerCapabilityItem>? {
        if (malformedMcpSummary) throw ApiException("服务器返回的 MCP 配置摘要格式无效，暂时无法读取", 502, retryable = true)
        return mcpServers
    }
}

internal enum class BotProfileField(
    val label: String,
    val key: String,
) {
    Title("显示称呼", "ui_meta"),
    Description("简介", "description"),
    Soul("角色设定", "soul"),
    Model("模型", "model"),
}

internal class BotProfileClient(
    private val call: suspend (String, String, JSONObject) -> JSONObject,
) {
    suspend fun summary(profile: String): BotProfileSummary =
        parseBotSummary(profile, call(profile, "profiles.list", JSONObject().put("include_sessions", false)))

    /** Read-only desensitized model catalog for Bot default model selection; save still uses `profiles.configure`. */
    suspend fun modelOptions(profile: String): ModelCatalogSnapshot =
        projectDesensitizedModelCatalog(
            call(profile, "model.options", JSONObject().put("include_unconfigured", false)),
            expectedProfile = profile,
        )

    suspend fun approvalMode(
        profile: String,
        desired: BotApprovalMode?,
    ): BotApprovalMode {
        val rpc: GroupRpc = { method, params -> call(profile, method, params) }
        return if (desired == null) readBotApprovalMode(rpc) else writeBotApprovalMode(desired, rpc)
    }

    suspend fun details(profile: String): BotProfileDetails =
        coroutineScope {
            val summary = async { summary(profile) }
            val row = call(profile, "profiles.describe", JSONObject().put("name", profile))
            parseDetails(summary.await(), row)
        }

    suspend fun describe(summary: BotProfileSummary): BotProfileDetails =
        parseDetails(summary, call(summary.name, "profiles.describe", JSONObject().put("name", summary.name)))

    private fun parseDetails(
        summary: BotProfileSummary,
        row: JSONObject,
    ): BotProfileDetails {
        if (row.opt("name") != summary.name) throw BotProfileProblem("网关返回的 Bot 与当前资料不一致")
        val model = row.getJSONObject("model")
        val mcpServers = row.profileMcpServers()
        return BotProfileDetails(
            summary,
            row.getString("description"),
            row.getString("soul"),
            model.getString("default"),
            model.getString("provider"),
            mcpServers,
            malformedMcpSummary = row.has("mcp_servers") && mcpServers == null,
        )
    }

    /** One changed section per request: a guarded model's confirmation can safely resubmit that model alone. */
    suspend fun save(
        details: BotProfileDetails,
        field: BotProfileField,
        value: String,
        provider: String,
        confirmed: Boolean = false,
    ): String? {
        val profile = details.summary.name
        val params =
            when (field) {
                BotProfileField.Title -> details.summary.titlePayload(value)
                BotProfileField.Model -> {
                    if (value.isBlank() || provider.isBlank()) throw BotProfileProblem("请填写模型名称和服务商")
                    JSONObject().put("model", value.trim()).put("provider", provider.trim()).also {
                        if (confirmed) it.put("confirm_expensive_model", true)
                    }
                }
                else -> JSONObject().put(field.key, value)
            }
        val result = call(profile, "profiles.configure", params.put("name", profile))
        if (field == BotProfileField.Model && result.optBoolean("confirm_required")) {
            return (result.opt("confirm_message") as? String)?.takeIf(String::isNotBlank) ?: "网关要求确认此次模型更改。"
        }
        val applied = result.optJSONObject("applied")
        if (applied?.has("ui_meta_conflicts") == true) throw BotProfileProblem("称呼已在别处更改，请刷新后核对")
        if (!result.optBoolean("ok") || applied?.optBoolean(field.key) != true) throw BotProfileProblem("网关未保存" + field.label + "，请刷新核对")
        return null
    }

    suspend fun avatar(profile: String): ByteArray? {
        val result = call(profile, "profiles.get_asset", JSONObject().put("name", profile).put("asset", "avatar"))
        if (!result.getBoolean("found")) return null
        return decodeBotAvatar(result)
    }
}
