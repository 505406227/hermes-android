package app.hermes.android

import android.content.res.Resources
import app.hermes.android.gateway.Provider
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

internal fun providerModeLabel(mode: String): String =
    when (mode) {
        "" -> "自动识别"
        Provider.API_MODE_CHAT_COMPLETIONS -> "Chat Completions"
        Provider.API_MODE_ANTHROPIC_MESSAGES -> "Anthropic Messages"
        Provider.API_MODE_CODEX_RESPONSES -> "Responses"
        else -> mode
    }

/** No query, URL path, user-supplied name or credential is needed in a fee confirmation. */
internal fun endpointProbeDisclosure(
    raw: String,
    model: String,
    mode: String,
    enteredKey: Boolean,
): String =
    buildString {
        val origin = requireNotNull(checkedEndpointOrigin(raw))
        append("$origin\n${model.trim().ifBlank { "目录中的第一个模型" }} · ${providerModeLabel(mode)}")
        append("\nHermes 将读取模型目录，可能向模型发送“hi”。服务商可能收费。")
        append(if (enteredKey) "\n使用这次输入的密钥。" else "\n本次测试不带密钥。")
        if (!origin.isHttps) append("\n该地址使用明文 HTTP。请确认所在网络可信。")
    }

internal fun endpointProbeProblem(
    failure: Exception,
    resources: Resources? = null,
): String =
    when {
        failure is ServiceReadDeferred ->
            resources?.let { failure.localizedMessage(it) } ?: failure.message ?: "请检查网络后再测试。"
        failure is ApiException && failure.httpCode in setOf(400, 401, 403, 409, 429) && !failure.maybeAccepted ->
            providerOperationProblem(failure, "测试被拒绝", resources)
        else -> "没有收到完整的测试结果。服务商可能已计费。请先核对用量，再决定是否重试。"
    }

internal fun providerOperationProblem(
    failure: Exception,
    fallback: String,
    resources: Resources? = null,
): String =
    when {
        failure is ServiceReadDeferred -> resources?.let { failure.localizedMessage(it) } ?: failure.message ?: fallback
        failure !is ApiException -> fallback
        failure.maybeAccepted -> "未确认操作结果。请刷新后核对，避免重复提交。"
        failure.httpCode == 401 -> "登录已过期。请重新登录。"
        failure.httpCode == 403 -> "当前账号或 Bot 无权访问。请核对权限。"
        failure.httpCode == 429 -> "请求过多。请稍后重试。"
        failure.httpCode == 404 || failure.httpCode == 405 -> "实例未提供此功能。请核对 Hermes 版本。"
        failure.httpCode >= 500 -> "实例暂不可用。请稍后重试。"
        else -> failure.message?.takeIf { it.isNotBlank() } ?: fallback
    }

internal fun endpointDraftProblem(
    initial: CustomEndpointEntry?,
    address: String,
    apiKey: String,
    clearSavedKey: Boolean,
    contextLength: String,
): String? {
    val origin = checkedEndpointOrigin(address) ?: return "请填写有效的接口地址，移除账号、密钥和查询参数。"
    if (isRedactedSecretPreview(apiKey)) return "请使用真实密钥，不能保存遮盖的预览值。"
    if (initial?.hasApiKey == true &&
        apiKey.isBlank() &&
        !clearSavedKey &&
        (checkedEndpointOrigin(initial.baseUrl) != origin || resolvedDiscoveryBase(initial.baseUrl, address) == null)
    ) {
        return "服务地址已变化。请重新输入密钥，或选择移除原密钥。"
    }
    if (contextLength.isNotBlank() && (contextLength.toIntOrNull() ?: 0) <= 0) return "请输入有效的上下文上限，或留空。"
    return null
}

/** Upstream upserts by literal ID, then by its slug. Supply an explicit
 * collision-resistant ID for user-created endpoints, independent of display names. */
internal fun checkedEndpointId(
    entries: List<CustomEndpointEntry>,
    editing: CustomEndpointEntry?,
    name: String,
    templateId: String = "",
): String {
    if (editing != null) {
        if (entries.singleOrNull { it.id.equals(editing.id, true) } != editing) {
            throw ApiException("接口已变化。请刷新后重新编辑。", 409)
        }
        if (entries.any { it.id != editing.id && it.name.trim().equals(name.trim(), true) }) {
            throw ApiException("已存在同名接口。请使用其他名称。", 409)
        }
        return editing.id
    }
    val id = templateId.ifBlank { "mobile-${UUID.randomUUID()}" }
    if (entries.any { it.id.equals(id, true) || it.name.trim().equals(name.trim(), true) }) {
        throw ApiException("已存在同名接口。请在接口列表中编辑，或使用其他名称。", 409)
    }
    return id
}

internal fun verifiedAuthorizationUrl(input: String): String? {
    val raw = input.trim()
    if (!raw.startsWith("https://", true) || raw.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    return raw.takeIf { url.isHttps && url.username.isBlank() && url.password.isBlank() }
}

internal fun EndpointValidationResult.discoveryIssue(): ServiceIssue? {
    if (!reachable) return if (ok) null else ServiceIssue.CONNECTION
    if (models.isNotEmpty()) return null
    if (message.contains("rejected", true)) return ServiceIssue.AUTHENTICATION
    val code =
        Regex("""(?i)\bHTTP\s+(\d{3})\b""")
            .find(message)
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
    return when (code ?: 0) {
        401 -> ServiceIssue.AUTHENTICATION
        403 -> ServiceIssue.PERMISSION
        408, 504 -> ServiceIssue.TIMEOUT
        429 -> ServiceIssue.RATE_LIMITED
        in 500..599 -> ServiceIssue.SERVER
        0 -> if (ok) null else ServiceIssue.INVALID_RESPONSE
        else -> ServiceIssue.REJECTED
    }
}

internal fun EndpointValidationResult.discoveryFailureText(): String =
    when (discoveryIssue()) {
        ServiceIssue.AUTHENTICATION, ServiceIssue.PERMISSION -> "服务商拒绝访问。检查密钥和权限。"
        ServiceIssue.RATE_LIMITED -> "服务商限制请求。请稍后再试。"
        ServiceIssue.TIMEOUT -> "服务商响应超时。请稍后核对。"
        ServiceIssue.SERVER -> "服务商暂不可用。请稍后重试。"
        ServiceIssue.CONNECTION -> "实例无法连接服务商。请检查地址和实例网络。"
        else -> "没有读到模型。请检查接口地址，或手动输入模型 ID。"
    }

internal fun matchesCredentialRow(
    expected: CredentialPoolEntry,
    current: List<CredentialPoolEntry>,
): Boolean {
    val found = current.singleOrNull { it.index == expected.index } ?: return false
    if (found.id != expected.id ||
        found.label != expected.label ||
        found.tokenPreview != expected.tokenPreview ||
        found.authType != expected.authType ||
        found.source != expected.source
    ) {
        return false
    }
    // Old servers need not return an ID. In that case require an unambiguous preview.
    return if (expected.id.isNotBlank()) {
        current.count { it.id == expected.id } == 1
    } else {
        expected.tokenPreview.isNotBlank() &&
            current.count { it.tokenPreview == expected.tokenPreview && it.label == expected.label } == 1
    }
}

/** The ID of a catalog variant is not necessarily a provider or an environment variable.
 * In particular OAuth-only variants must never inherit the parent API key. */
internal data class ProviderSetupRoute(
    val provider: String,
    val keyEnv: String,
    val baseEnv: String,
) {
    val offersCheck: Boolean get() =
        keyEnv in
            setOf(
                "OPENAI_API_KEY",
                "OPENROUTER_API_KEY",
                "GEMINI_API_KEY",
                "XAI_API_KEY",
            )
}

internal fun ProviderCatalogEntry.initialRoute(): ProviderRegionVariant? =
    regions.firstOrNull { it.baseUrl == defaultBaseUrl } ?: regions.firstOrNull()

internal fun ProviderCatalogEntry.setupRoute(region: ProviderRegionVariant?): ProviderSetupRoute {
    require(if (regions.isEmpty()) region == null else region != null && region in regions)
    val variant = region?.id ?: id
    val target =
        when {
            id == "zai" -> "zai"
            variant == "kimi-coding-plan" -> "kimi-coding"
            else -> variant
        }
    val baseEnv =
        when (variant) {
            "minimax-cn" -> "MINIMAX_CN_BASE_URL"
            "tencent-tokenplan" -> "TOKENPLAN_BASE_URL"
            "kimi-coding", "kimi-coding-plan" -> "KIMI_BASE_URL"
            "alibaba" -> "DASHSCOPE_BASE_URL"
            "alibaba-coding-plan" -> "ALIBABA_CODING_PLAN_BASE_URL"
            else -> if (target == id) baseUrlEnvVar else ""
        }
    return ProviderSetupRoute(target, region?.apiKeyEnvVar ?: primaryApiKeyEnvVar, baseEnv)
}

internal fun ProviderSetupRoute.checkDisclosure(name: String): String {
    require(offersCheck)
    val action = if (keyEnv == "OPENROUTER_API_KEY") "查询密钥状态" else "查询模型列表"
    return "Hermes 将使用这次输入的密钥向 $name$action。不会保存密钥。"
}

/** The native handoff API is a read of the latest local record. It cannot move data. */
internal fun NousHandoffStatus.summary(): String =
    when (status) {
        "idle", "none" -> "这个 Bot 没有访客账号转接记录。"
        "pending" -> "访客账号正在转接。可稍后查看进度。"
        "retrying" -> "实例正在重试转接。无需重新授权。"
        "claimed" ->
            when {
                reconnectRequired -> "账号已转接。请检查需要重新连接的服务。"
                moved -> "账号与连接器已转接。请核对连接状态。"
                else -> "账号已转接。请核对连接状态。"
            }
        "gone" -> "原访客账号已不可用。请核对当前账号。"
        "failed" -> "转接未完成。请先核对账号和原有连接。"
        else -> "暂时无法确认转接状态。请在实例中核对。"
    }

internal fun OAuthPollResult.isTerminal(): Boolean =
    !status.equals("interrupted", true) && nextOAuthPollAction(this, 5) is OAuthPollAction.TerminalFailure

internal fun String.maskedProviderSuffix(): String? {
    val tail = trim().takeLast(4)
    return tail
        .takeIf { it.length == 4 && it.all { ch -> ch.isLetterOrDigit() || ch == '_' || ch == '-' } }
        ?.let { "••••$it" }
}
