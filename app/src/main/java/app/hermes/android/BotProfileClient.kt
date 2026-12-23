package app.hermes.android

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

private const val BOTS_UI_META_NAMESPACE = "hermes-bots"
private val customHexAccentPattern = Regex("^custom:#[0-9a-fA-F]{6}$")
private val rawHexAccentPattern = Regex("^#[0-9a-fA-F]{6}$")

internal val OFFICIAL_AGENT_ACCENT_SWATCHES: List<String> =
    listOf("mono", "green", "cyan", "nous", "violet", "pink", "red", "orange")

internal data class BotProfileUiPreferences(
    val title: String = "",
    val hidden: Boolean = false,
    val sortOrder: Int? = null,
    val accentColor: String? = null,
)

internal fun normalizeAgentAccentColor(raw: String?): String? {
    val clean = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val lower = clean.lowercase()
    if (lower in OFFICIAL_AGENT_ACCENT_SWATCHES) return lower
    if (customHexAccentPattern.matches(clean)) return "custom:${clean.substringAfter(':').uppercase()}"
    if (rawHexAccentPattern.matches(clean)) return "custom:${clean.uppercase()}"
    return null
}

internal fun parseBotUiPreferences(summary: BotProfileSummary): BotProfileUiPreferences =
    parseBotUiPreferencesJson(summary.botMetadata, fallbackTitle = summary.title)

internal fun parseBotUiPreferencesJson(
    rawMetadata: String?,
    fallbackTitle: String = "",
): BotProfileUiPreferences {
    val json = rawMetadata?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }
    val title = (json?.opt("title") as? String)?.trim().orEmpty().ifBlank { fallbackTitle }
    val hidden = json?.opt("hidden") as? Boolean ?: false
    val sortOrder =
        when (val rawOrder = json?.opt("sort_order")) {
            is Int -> rawOrder
            is Long -> rawOrder.toInt()
            is Number -> rawOrder.toInt()
            else -> null
        }
    val accent = normalizeAgentAccentColor(json?.opt("accent_color") as? String)
    return BotProfileUiPreferences(
        title = title,
        hidden = hidden,
        sortOrder = sortOrder,
        accentColor = accent,
    )
}

internal fun sortBotProfileIds(
    profileIds: List<String>,
    preferencesById: Map<String, BotProfileUiPreferences>,
    includeHidden: Boolean = false,
): List<String> {
    val indexed = profileIds.withIndex().toList()
    return indexed
        .filter { (_, id) -> includeHidden || preferencesById[id]?.hidden != true }
        .sortedWith(
            compareBy<IndexedValue<String>>(
                { preferencesById[it.value]?.sortOrder == null },
                { preferencesById[it.value]?.sortOrder ?: Int.MAX_VALUE },
                { it.index },
            ),
        ).map { it.value }
}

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

internal class BotProfileClient private constructor(
    private val execute: suspend (String, String, JSONObject, () -> Unit) -> JSONObject,
    private val checkOwner: () -> Unit,
) {
    constructor(call: suspend (String, String, JSONObject) -> JSONObject) :
        this({ profile, method, params, _ -> call(profile, method, params) }, {})

    constructor(gateway: NativeGateway) : this(gateway::callProfileGuarded, {})

    fun guarded(allowed: DeliveryPermission) =
        BotProfileClient(execute) {
            checkOwner()
            if (!allowed()) throw BotProfileProblem(CHANGED_ROUTE_OWNER)
        }

    private suspend fun call(
        profile: String,
        method: String,
        params: JSONObject,
    ): JSONObject {
        checkOwner()
        val result = execute(profile, method, params, checkOwner)
        checkOwner()
        return result
    }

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
        if (row.opt("name") != summary.name) throw BotProfileProblem("请重新选择 Bot")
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
            return (result.opt("confirm_message") as? String)?.takeIf(String::isNotBlank) ?: "确认更改模型？"
        }
        val applied = result.optJSONObject("applied")
        if (applied?.has("ui_meta_conflicts") == true) throw BotProfileProblem("称呼已在别处更改，请刷新后核对")
        if (!result.optBoolean("ok") || applied?.optBoolean(field.key) != true) throw BotProfileProblem("未能保存" + field.label + "，请刷新核对")
        return null
    }

    /** Compare-and-swap update of Agent UI preferences (`hidden`, `sort_order`, `accent_color`, `title`). */
    suspend fun saveUiPreferences(
        summary: BotProfileSummary,
        mutate: (JSONObject) -> Unit,
    ) {
        val expected = summary.revision ?: throw BotProfileProblem("请先刷新资料，再修改 Agent 显示设置")
        val values = summary.botMetadata?.takeIf(String::isNotBlank)?.let(::JSONObject) ?: JSONObject()
        mutate(values)
        val params =
            JSONObject()
                .put("name", summary.name)
                .put("ui_meta", JSONObject().put(BOTS_UI_META_NAMESPACE, values))
                .put("ui_meta_expected_revisions", JSONObject().put(BOTS_UI_META_NAMESPACE, expected))
        val result = call(summary.name, "profiles.configure", params)
        val applied = result.optJSONObject("applied")
        if (applied?.has("ui_meta_conflicts") == true) {
            throw BotProfileProblem("Agent 显示设置已在别处更改，请刷新后核对")
        }
        if (!result.optBoolean("ok") || applied?.optBoolean("ui_meta") != true) {
            throw BotProfileProblem("未能保存 Agent 显示设置，请刷新核对")
        }
    }

    suspend fun setHidden(
        summary: BotProfileSummary,
        hidden: Boolean,
    ) {
        saveUiPreferences(summary) { meta ->
            if (hidden) meta.put("hidden", true) else meta.remove("hidden")
        }
    }

    suspend fun setSortOrder(
        summary: BotProfileSummary,
        sortOrder: Int?,
    ) {
        saveUiPreferences(summary) { meta ->
            if (sortOrder == null) meta.remove("sort_order") else meta.put("sort_order", sortOrder)
        }
    }

    suspend fun setAccentColor(
        summary: BotProfileSummary,
        accentColor: String?,
    ) {
        val normalized = accentColor?.let { normalizeAgentAccentColor(it) ?: throw BotProfileProblem("不支持的强调色格式") }
        saveUiPreferences(summary) { meta ->
            if (normalized == null) meta.remove("accent_color") else meta.put("accent_color", normalized)
        }
    }

    suspend fun avatar(profile: String): ByteArray? {
        val result = call(profile, "profiles.get_asset", JSONObject().put("name", profile).put("asset", "avatar"))
        return when (result.opt("found")) {
            false -> null
            true -> decodeBotAvatar(result)
            else -> throw BotProfileProblem("无法核对当前头像")
        }
    }

    /** The mobile picker produces a still PNG. Never send source paths, EXIF data, or local slideshow choices. */
    suspend fun replaceAvatar(
        profile: String,
        previous: ByteArray?,
        next: ByteArray?,
    ) {
        if (!avatar(profile).contentEquals(previous)) throw BotProfileProblem("服务器头像已更改，请重新核对")
        if (previous.contentEquals(next)) return
        val payload = JSONObject().put("name", profile).put("asset", "avatar")
        if (next == null) {
            payload.put("clear", true)
        } else {
            if (next.size !in 1..BOT_AVATAR_MAX_BYTES) throw BotProfileProblem("静态头像最大为 2 MB")
            payload.put(
                "data",
                java.util.Base64
                    .getEncoder()
                    .encodeToString(next),
            )
        }
        if (!allowsBotAvatarEdit(payload)) throw BotProfileProblem("无法读取静态头像")
        val receipt = call(profile, "profiles.set_asset", payload)
        val size = receipt.opt("size")
        if (receipt.opt("ok") != true ||
            receipt.opt("asset") != "avatar" ||
            size !is Int ||
            size != (next?.size ?: 0) ||
            !avatar(profile).contentEquals(next)
        ) {
            throw BotProfileProblem("无法确认服务器头像，请刷新后核对")
        }
    }
}
