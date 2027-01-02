package app.hermes.android

import androidx.compose.runtime.Immutable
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
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val MAX_MESSAGING_HTTP_BYTES: Long = 2L * 1024L * 1024L

private val safePlatformSegmentRegex = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}$")

// Upstream messaging.py:649 allows leading '-' or '_' on WhatsApp pairing IDs only.
private val safeWhatsAppPairingIdRegex = Regex("^[A-Za-z0-9_-]{1,128}$")
private val telegramNumericUserIdRegex = Regex("^\\d+$")
private val redactedPreviewRegex = Regex("""^(\*{3,}|•{3,}|[^\s]{1,6}(?:\.{3}|\*{3,}|•{3,})[^\s]{0,6})$""")

internal enum class ChannelOriginTier(
    val label: String,
) {
    BUNDLED("内置渠道"),
    CATALOG_OFFICIAL("官方插件目录"),
    CATALOG_VERIFIED("已验证插件"),
}

@Immutable
internal data class MessagingChannelGuide(
    val id: String,
    val displayName: String,
    val tier: ChannelOriginTier,
    val category: String,
    val quickSetupKind: String? = null,
    val setupHint: String = "",
)

/**
 * Honest classification of Hermes `v1.0.8` messaging platforms (verified against `plugins/platforms/`
 * and `plugin-catalog/`).
 */
internal val MESSAGING_CHANNEL_GUIDES: Map<String, MessagingChannelGuide> =
    listOf(
        MessagingChannelGuide(
            id = "telegram",
            displayName = "Telegram",
            tier = ChannelOriginTier.BUNDLED,
            category = "常用推荐",
            quickSetupKind = "telegram",
            setupHint = "支持扫码 / 深链接快速创建 Bot 并自动写入白名单",
        ),
        MessagingChannelGuide(
            id = "whatsapp",
            displayName = "WhatsApp",
            tier = ChannelOriginTier.BUNDLED,
            category = "常用推荐",
            quickSetupKind = "whatsapp",
            setupHint = "支持扫码绑定 Bot 模式或本人自聊模式",
        ),
        MessagingChannelGuide(
            id = "discord",
            displayName = "Discord",
            tier = ChannelOriginTier.BUNDLED,
            category = "常用推荐",
            setupHint = "填入 Bot Token 并配置允许用户或频道",
        ),
        MessagingChannelGuide(
            id = "slack",
            displayName = "Slack",
            tier = ChannelOriginTier.BUNDLED,
            category = "常用推荐",
            setupHint = "配置 Bot Token 与 App-Level Socket Token",
        ),
        MessagingChannelGuide(
            id = "email",
            displayName = "邮件 (Email)",
            tier = ChannelOriginTier.BUNDLED,
            category = "邮件与自动化",
            setupHint = "配置 IMAP/SMTP 主机、邮箱地址与应用专用密码",
        ),
        MessagingChannelGuide(
            id = "webhook",
            displayName = "Webhook",
            tier = ChannelOriginTier.BUNDLED,
            category = "邮件与自动化",
            setupHint = "入站事件触发与 HMAC 签名校验",
        ),
        MessagingChannelGuide(
            id = "feishu",
            displayName = "飞书 (Feishu / Lark)",
            tier = ChannelOriginTier.CATALOG_OFFICIAL,
            category = "中国与企业办公",
            setupHint = "从官方目录一键安装后配置 App ID / App Secret",
        ),
        MessagingChannelGuide(
            id = "feishu-card2",
            displayName = "飞书交互卡片 2.0",
            tier = ChannelOriginTier.CATALOG_VERIFIED,
            category = "中国与企业办公",
            setupHint = "支持飞书新版卡片交互的插件渠道",
        ),
        MessagingChannelGuide(
            id = "weixin",
            displayName = "微信个人号 (WeChat / iLink)",
            tier = ChannelOriginTier.CATALOG_VERIFIED,
            category = "中国与企业办公",
            setupHint = "通过插件目录安装后基于腾讯 iLink Bot API 扫码登录",
        ),
        MessagingChannelGuide(
            id = "wecom",
            displayName = "企业微信 (WeCom)",
            tier = ChannelOriginTier.CATALOG_VERIFIED,
            category = "中国与企业办公",
            setupHint = "从插件目录安装后配置企业 ID、AgentId 与 Secret",
        ),
        MessagingChannelGuide(
            id = "dingtalk",
            displayName = "钉钉 (DingTalk)",
            tier = ChannelOriginTier.CATALOG_VERIFIED,
            category = "中国与企业办公",
            setupHint = "从插件目录安装后配置 Client ID 与 Client Secret",
        ),
        MessagingChannelGuide(
            id = "qqbot",
            displayName = "QQ Bot",
            tier = ChannelOriginTier.CATALOG_VERIFIED,
            category = "中国与企业办公",
            setupHint = "从插件目录安装后配置 QQ 开放平台 App ID 与 Secret",
        ),
        MessagingChannelGuide("whatsapp_cloud", "WhatsApp Cloud API", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("signal", "Signal", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("matrix", "Matrix", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("mattermost", "Mattermost", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("line", "LINE", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("teams", "Microsoft Teams", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("google_chat", "Google Chat", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("irc", "IRC", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("bluebubbles", "BlueBubbles (iMessage)", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("sms", "SMS (Twilio)", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("ntfy", "ntfy", ChannelOriginTier.BUNDLED, "其他内置渠道"),
        MessagingChannelGuide("simplex", "SimpleX", ChannelOriginTier.BUNDLED, "其他内置渠道"),
    ).associateBy { it.id }

internal fun isLikelyRedactedCredentialPreview(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("«redacted")) return true
    if (trimmed == "***" || trimmed == "****" || trimmed.contains("••••")) return true
    return redactedPreviewRegex.matches(trimmed) && (trimmed.contains("***") || trimmed.contains("•••") || trimmed.contains("..."))
}

internal fun parseValidTelegramUserIds(rawIds: List<String>): List<String> {
    val cleaned =
        rawIds
            .flatMap { it.split(',', ' ', '\n', '\t') }
            .map(String::trim)
            .filter(String::isNotEmpty)
    if (cleaned.isEmpty()) throw ApiException("请至少添加一位允许访问的 Telegram 数字用户 ID", 400)
    val invalid = cleaned.firstOrNull { !telegramNumericUserIdRegex.matches(it) }
    if (invalid != null) throw ApiException("Telegram 用户 ID 必须为纯数字：$invalid", 400)
    return cleaned.distinct()
}

@Immutable
internal data class MessagingEnvField(
    val key: String,
    val required: Boolean,
    val isSet: Boolean,
    val redactedValue: String,
    val value: String?,
    val description: String,
    val prompt: String,
    val help: String,
    val docsUrl: String?,
    val isPassword: Boolean,
    val isList: Boolean,
    val advanced: Boolean,
)

@Immutable
internal data class WhatsAppSetupSummary(
    val mode: String,
    val allowedUsersSet: Boolean,
    val homeChannelSet: Boolean,
)

@Immutable
internal data class MessagingPlatformItem(
    val id: String,
    val name: String,
    val description: String,
    val docsUrl: String?,
    val enabled: Boolean,
    val configured: Boolean,
    val gatewayRunning: Boolean,
    val state: String,
    val errorCode: String?,
    val errorMessage: String?,
    val updatedAt: String?,
    val homeChannelId: String?,
    val envVars: List<MessagingEnvField>,
    val disabledByRelay: Boolean,
    val relayFronted: Boolean,
    val relayExclusive: Boolean,
    val ingressUrl: String?,
    val whatsappSetup: WhatsAppSetupSummary? = null,
) {
    val displayTitle: String get() = MESSAGING_CHANNEL_GUIDES[id]?.displayName ?: name.ifBlank { id }
}

@Immutable
internal data class CatalogPlatformItem(
    val name: String,
    val title: String,
    val badge: String,
    val summary: String,
    val disclosure: String,
    val blocked: String,
    val blockedReason: String,
    val installCommand: String,
) {
    val canInstall: Boolean get() = blocked.isBlank()
    val displayTitle: String get() = MESSAGING_CHANNEL_GUIDES[name]?.displayName ?: title.ifBlank { name }
}

@Immutable
internal data class MessagingPlatformsSnapshot(
    val signature: String,
    val gatewayStartCommand: String,
    val platforms: List<MessagingPlatformItem>,
    val availableCatalog: List<CatalogPlatformItem>,
)

@Immutable
internal data class MessagingPlatformUpdateResult(
    val ok: Boolean,
    val platform: String,
    val hotServed: Boolean,
    val liveState: String?,
    val liveDetail: String?,
)

internal enum class PlatformAuthPosture(
    val wire: String,
    val label: String,
) {
    OPEN("open", "开放访问"),
    ALLOWLIST("allowlist", "白名单限制"),
    PAIRING("pairing", "配对授权"),
    DENY_ALL("deny_all", "已连接但未授权任何用户"),
}

@Immutable
internal data class MessagingPlatformTestResult(
    val ok: Boolean,
    val state: String,
    val message: String,
    val authPosture: PlatformAuthPosture? = null,
) {
    val needsAuthorizationWarning: Boolean get() = ok && authPosture == PlatformAuthPosture.DENY_ALL
}

@Immutable
internal data class CatalogInstallResult(
    val ok: Boolean,
    val installedPlatforms: List<String> = emptyList(),
    val reason: String? = null,
    val detail: String? = null,
    val installCommand: String? = null,
    val restartRequired: Boolean = false,
)

@Immutable
internal data class TelegramOnboardingSession(
    val pairingId: String,
    val suggestedUsername: String,
    val deepLink: String,
    val qrPayload: String,
    val expiresAt: String,
)

internal sealed interface TelegramOnboardingPollState {
    data class Waiting(
        val expiresAt: String,
    ) : TelegramOnboardingPollState

    data class Ready(
        val botUsername: String?,
        val ownerUserId: String?,
        val expiresAt: String,
    ) : TelegramOnboardingPollState

    data class Expired(
        val message: String,
    ) : TelegramOnboardingPollState

    data class NotFound(
        val message: String,
    ) : TelegramOnboardingPollState
}

@Immutable
internal data class WhatsAppOnboardingState(
    val pairingId: String,
    val status: String,
    val qrPayload: String?,
    val expiresAt: String,
    val mode: String,
    val allowedUsers: String,
    val accountId: String?,
    val accountName: String?,
    val accountPhone: String?,
    val error: String?,
) {
    val isTerminal: Boolean get() = status in setOf("connected", "error", "expired", "not_found", "cancelled")
}

@Immutable
internal data class OnboardingApplyResult(
    val ok: Boolean,
    val platform: String,
    val botUsername: String? = null,
    val needsRestart: Boolean = false,
    val restartStarted: Boolean = false,
    val restartDetail: String? = null,
)

@Immutable
internal data class RelayLinkedAccount(
    val platform: String,
    val platformUserId: String,
    val displayName: String,
    val linkedAt: String? = null,
)

@Immutable
internal data class RelayPlatformInfo(
    val platform: String,
    val botDmLink: String?,
    val accounts: List<RelayLinkedAccount>,
)

@Immutable
internal data class RelayLinksSnapshot(
    val platforms: List<RelayPlatformInfo>,
)

@Immutable
internal data class RelayLinkCodeResult(
    val platform: String,
    val code: String,
    val command: String,
    val dmLink: String?,
    val expiresAt: String?,
)

@Immutable
internal data class RelayLinkPollResult(
    val code: String,
    val status: String,
    val platformUserId: String? = null,
    val displayName: String? = null,
)

internal enum class RelayLinkPollOutcome {
    LINKED,
    PENDING,
    EXPIRED,
    NOT_FOUND,
    TERMINAL_ERROR,
}

internal fun classifyRelayLinkStatus(status: String): RelayLinkPollOutcome =
    when (status.trim().lowercase(Locale.ROOT)) {
        "linked", "completed", "confirmed" -> RelayLinkPollOutcome.LINKED
        "pending", "waiting" -> RelayLinkPollOutcome.PENDING
        "expired" -> RelayLinkPollOutcome.EXPIRED
        "not_found" -> RelayLinkPollOutcome.NOT_FOUND
        "cancelled", "revoked", "error", "failed" -> RelayLinkPollOutcome.TERMINAL_ERROR
        else -> RelayLinkPollOutcome.TERMINAL_ERROR
    }

@Immutable
internal data class PairingPendingRequest(
    val platform: String,
    val requestId: String,
    val code: String,
    val userId: String,
    val username: String,
    val createdAt: String?,
)

@Immutable
internal data class PairingApprovedUser(
    val platform: String,
    val userId: String,
    val username: String,
    val approvedAt: String?,
)

@Immutable
internal data class PairingSnapshot(
    val pending: List<PairingPendingRequest>,
    val approved: List<PairingApprovedUser>,
)

@Immutable
internal data class PairingApproveResult(
    val ok: Boolean,
    val userId: String?,
    val username: String?,
)

/**
 * Full Hermes `v1.0.8` REST client for Section P:
 * - Messaging Platforms CRUD (`/api/messaging/platforms`, `/api/messaging/catalog/{name}/install`)
 * - Team Gateway Relay Linking (`/api/messaging/relay/{platform}/link`, `/api/messaging/relay/link/{code}`)
 * - Pairing Approve/Revoke (`/api/pairing`, `/api/pairing/approve`, `/api/pairing/revoke`, `/api/pairing/clear-pending`)
 * - Telegram Quick Setup (`/api/messaging/telegram/onboarding/{start,pairing_id,apply}`)
 * - WhatsApp QR Onboarding (`/api/messaging/whatsapp/onboarding/{start,pairing_id,apply}`)
 */
internal fun mapMessagingChannelsFailure(
    e: Throwable,
    write: Boolean,
    isAuthRefreshBackoff: (Throwable) -> Boolean = {
        it is AuthRefreshBackoffException || it is AuthRefreshBackoffIOException || it is AuthRefreshBackoffApiException
    },
): Throwable {
    val unwrapped = if (e is NativeWriteGuardAbortedException) e.originalCause else e
    if (unwrapped is DeferredServiceReadIOException) return unwrapped.deferred
    if (unwrapped is AuthRefreshBackoffIOException) return unwrapped.toApiException()
    if (unwrapped is AuthRefreshBackoffException) return AuthRefreshBackoffApiException(unwrapped)
    if (unwrapped is ServiceReadDeferred || unwrapped is RpcActionDeferred || isAuthRefreshBackoff(unwrapped)) {
        return unwrapped
    }
    val cause = unwrapped.cause
    if (cause is DeferredServiceReadIOException) return cause.deferred
    if (cause is AuthRefreshBackoffIOException) return cause.toApiException()
    if (cause is AuthRefreshBackoffException) return AuthRefreshBackoffApiException(cause)
    if (cause != null && (cause is ServiceReadDeferred || cause is RpcActionDeferred || isAuthRefreshBackoff(cause))) {
        return cause
    }
    return ApiException("消息渠道服务暂不可用", retryable = true, maybeAccepted = write)
}

internal class MessagingChannelsHttpException(
    message: String,
    httpCode: Int,
    retryable: Boolean,
    maybeAccepted: Boolean,
    retryAfterHeader: String? = null,
    val dateHeader: String? = null,
    val retryAfterMs: Long? = retryAfterMillis(retryAfterHeader, dateHeader),
) : ApiException(
        message = message,
        httpCode = httpCode,
        retryable = retryable,
        maybeAccepted = maybeAccepted,
        retryAfterHeader = retryAfterHeader,
    )

internal class MessagingChannelsClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val beforeWrite: () -> Unit = {},
) {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "localhost", "::1")
        require((origin.isHttps || loopback) && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    val scopeKey: String
        get() = origin.toString()

    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

    private fun requireSafeSegment(
        value: String,
        label: String,
    ): String {
        val clean = value.trim()
        if (!safePlatformSegmentRegex.matches(clean) || ".." in clean) {
            throw ApiException("无效的$label：$clean", 400)
        }
        return clean
    }

    private fun requireSafeWhatsAppPairingId(value: String): String {
        val clean = value.trim()
        if (!safeWhatsAppPairingIdRegex.matches(clean)) {
            throw ApiException("无效的 WhatsApp 配对 ID：$clean", 400)
        }
        return clean
    }

    private fun url(
        path: String,
        profile: String? = null,
    ): HttpUrl {
        val builder = requireNotNull(origin.resolve(path)).newBuilder()
        profile?.trim()?.takeIf(String::isNotEmpty)?.let { builder.addQueryParameter("profile", it) }
        return builder.build()
    }

    suspend fun getPlatforms(profile: String? = null): MessagingPlatformsSnapshot {
        val json =
            executeJson(url("/api/messaging/platforms", profile), method = "GET") as? JSONObject
                ?: throw ApiException("消息渠道列表格式无效", 502, retryable = true)
        val platformsArr =
            json.optJSONArray("platforms")
                ?: throw ApiException("消息渠道列表缺少 platforms 字段", 502, retryable = true)
        val platforms =
            buildList {
                for (i in 0 until platformsArr.length()) {
                    val row = platformsArr.optJSONObject(i) ?: continue
                    val id = (row.opt("id") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    val envArr = row.optJSONArray("env_vars") ?: JSONArray()
                    val envFields =
                        buildList {
                            for (j in 0 until envArr.length()) {
                                val f = envArr.optJSONObject(j) ?: continue
                                val key = (f.opt("key") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                                add(
                                    MessagingEnvField(
                                        key = key,
                                        required = f.optBoolean("required", false),
                                        isSet = f.optBoolean("is_set", false),
                                        redactedValue = (f.opt("redacted_value") as? String).orEmpty(),
                                        value = (f.opt("value") as? String)?.takeIf { f.opt("value") != JSONObject.NULL },
                                        description = (f.opt("description") as? String).orEmpty(),
                                        prompt = (f.opt("prompt") as? String).orEmpty().ifBlank { key },
                                        help = (f.opt("help") as? String).orEmpty(),
                                        docsUrl = (f.opt("url") as? String)?.takeIf(String::isNotBlank),
                                        isPassword = f.optBoolean("is_password", false),
                                        isList = f.optBoolean("is_list", false),
                                        advanced = f.optBoolean("advanced", false),
                                    ),
                                )
                            }
                        }
                    val hc = row.optJSONObject("home_channel")
                    val waObj = row.optJSONObject("whatsapp_setup")
                    add(
                        MessagingPlatformItem(
                            id = id,
                            name = (row.opt("name") as? String).orEmpty().ifBlank { id },
                            description = (row.opt("description") as? String).orEmpty(),
                            docsUrl = (row.opt("docs_url") as? String)?.takeIf(String::isNotBlank),
                            enabled = row.optBoolean("enabled", false),
                            configured = row.optBoolean("configured", false),
                            gatewayRunning = row.optBoolean("gateway_running", false),
                            state = (row.opt("state") as? String).orEmpty().ifBlank { "not_configured" },
                            errorCode = (row.opt("error_code") as? String)?.takeIf(String::isNotBlank),
                            errorMessage =
                                (row.opt("error_message") as? String)
                                    ?.takeIf(String::isNotBlank)
                                    ?.let(::sanitizeFreeTextHostPaths),
                            updatedAt = (row.opt("updated_at") as? String)?.takeIf(String::isNotBlank),
                            homeChannelId = (hc?.opt("chat_id") as? String ?: hc?.opt("id") as? String)?.takeIf(String::isNotBlank),
                            envVars = envFields,
                            disabledByRelay = row.optBoolean("disabled_by_relay", false),
                            relayFronted = row.optBoolean("relay_fronted", false),
                            relayExclusive = row.optBoolean("relay_exclusive", false),
                            ingressUrl = (row.opt("ingress_url") as? String)?.takeIf(String::isNotBlank),
                            whatsappSetup =
                                waObj?.let {
                                    WhatsAppSetupSummary(
                                        mode = (it.opt("mode") as? String).orEmpty(),
                                        allowedUsersSet = it.optBoolean("allowed_users_set", false),
                                        homeChannelSet = it.optBoolean("home_channel_set", false),
                                    )
                                },
                        ),
                    )
                }
            }
        val catalogArr = json.optJSONArray("available") ?: JSONArray()
        val catalog =
            buildList {
                for (i in 0 until catalogArr.length()) {
                    val row = catalogArr.optJSONObject(i) ?: continue
                    val name = (row.opt("name") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    add(
                        CatalogPlatformItem(
                            name = name,
                            title = (row.opt("title") as? String).orEmpty().ifBlank { name },
                            badge = (row.opt("badge") as? String).orEmpty(),
                            summary = (row.opt("summary") as? String).orEmpty(),
                            disclosure = (row.opt("disclosure") as? String).orEmpty(),
                            blocked = (row.opt("blocked") as? String).orEmpty(),
                            blockedReason = (row.opt("blocked_reason") as? String).orEmpty(),
                            installCommand = (row.opt("install_command") as? String).orEmpty(),
                        ),
                    )
                }
            }
        return MessagingPlatformsSnapshot(
            signature = (json.opt("signature") as? String).orEmpty(),
            gatewayStartCommand = (json.opt("gateway_start_command") as? String).orEmpty(),
            platforms = platforms,
            availableCatalog = catalog,
        )
    }

    suspend fun getPlatformsSignature(profile: String? = null): String {
        val json =
            executeJson(url("/api/messaging/platforms/signature", profile), method = "GET") as? JSONObject
                ?: throw ApiException("消息渠道签名响应格式无效", 502, retryable = true)
        return json.opt("signature") as? String
            ?: throw ApiException("消息渠道签名响应缺少 signature 字段", 502, retryable = true)
    }

    suspend fun updatePlatform(
        platformId: String,
        enabled: Boolean? = null,
        envUpdates: Map<String, String> = emptyMap(),
        clearEnvKeys: List<String> = emptyList(),
        profile: String? = null,
    ): MessagingPlatformUpdateResult {
        val cleanId = requireSafeSegment(platformId, "渠道 ID")
        val safeEnv = JSONObject()
        for ((k, v) in envUpdates) {
            val trimmed = v.trim()
            if (trimmed.isEmpty()) continue
            if (isLikelyRedactedCredentialPreview(trimmed)) {
                throw ApiException("检测到脱敏占位符，未提交字段 $k；如需修改请输入真实凭据", 400)
            }
            safeEnv.put(k, trimmed)
        }
        val body =
            JSONObject()
                .put("env", safeEnv)
                .put("clear_env", JSONArray(clearEnvKeys.distinct()))
                .apply {
                    if (enabled != null) put("enabled", enabled)
                    profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) }
                }
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/platforms"))
                .newBuilder()
                .addPathSegment(cleanId)
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { addQueryParameter("profile", it) } }
                .build()
        val json =
            executeJson(endpoint, method = "PUT", body = body) as? JSONObject
                ?: throw ApiException("保存渠道配置回执无效", 502, maybeAccepted = true)
        if (json.opt("ok") != true) {
            throw ApiException("保存渠道配置未返回明确确认，请刷新核对当前配置。", 502, maybeAccepted = true)
        }
        val returnedPlatform = (json.opt("platform") as? String)?.trim().orEmpty()
        if (returnedPlatform.isEmpty() || returnedPlatform != cleanId) {
            throw ApiException("保存渠道配置回执缺少或未匹配平台标识，请刷新核对。", 502, maybeAccepted = true)
        }
        val live = json.optJSONObject("live")
        return MessagingPlatformUpdateResult(
            ok = true,
            platform = returnedPlatform,
            hotServed = json.optBoolean("hot_served", false),
            liveState = (live?.opt("state") as? String)?.takeIf(String::isNotBlank),
            liveDetail = (live?.opt("detail") as? String)?.takeIf(String::isNotBlank)?.let(::sanitizeFreeTextHostPaths),
        )
    }

    suspend fun testPlatform(
        platformId: String,
        profile: String? = null,
    ): MessagingPlatformTestResult {
        val cleanId = requireSafeSegment(platformId, "渠道 ID")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/platforms"))
                .newBuilder()
                .addPathSegment(cleanId)
                .addPathSegment("test")
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { addQueryParameter("profile", it) } }
                .build()
        val json =
            executeJson(endpoint, method = "POST", body = JSONObject()) as? JSONObject
                ?: throw ApiException("渠道连通性测试回执无效", 502)
        val postureWire = (json.opt("auth_posture") as? String)?.trim()?.lowercase()
        val posture = PlatformAuthPosture.entries.firstOrNull { it.wire == postureWire }
        return MessagingPlatformTestResult(
            ok = json.optBoolean("ok", false),
            state = (json.opt("state") as? String).orEmpty(),
            message = sanitizeFreeTextHostPaths((json.opt("message") as? String).orEmpty()),
            authPosture = posture,
        )
    }

    suspend fun installCatalogPlatform(
        catalogName: String,
        profile: String? = null,
    ): CatalogInstallResult {
        val cleanName = requireSafeSegment(catalogName, "插件名称")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/catalog"))
                .newBuilder()
                .addPathSegment(cleanName)
                .addPathSegment("install")
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { addQueryParameter("profile", it) } }
                .build()
        val body = JSONObject().apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) } }
        val json =
            executeJson(endpoint, method = "POST", body = body) as? JSONObject
                ?: throw ApiException("安装渠道插件回执无效", 502)
        val platformsArr = json.optJSONArray("platforms") ?: JSONArray()
        val platforms = (0 until platformsArr.length()).mapNotNull { platformsArr.opt(it) as? String }
        return CatalogInstallResult(
            ok = json.optBoolean("ok", false),
            installedPlatforms = platforms,
            reason = (json.opt("reason") as? String)?.takeIf(String::isNotBlank),
            detail =
                (json.opt("detail") as? String ?: json.opt("message") as? String)
                    ?.takeIf(String::isNotBlank)
                    ?.let(::sanitizeFreeTextHostPaths),
            installCommand = (json.opt("install_command") as? String)?.takeIf(String::isNotBlank),
            restartRequired = json.optBoolean("restart_required", false),
        )
    }

    // ── Telegram Quick Setup ───────────────────────────────────

    suspend fun startTelegramOnboarding(botName: String = "Hermes Agent"): TelegramOnboardingSession {
        val cleanName = botName.trim().ifBlank { "Hermes Agent" }
        val json =
            executeJson(
                url("/api/messaging/telegram/onboarding/start"),
                method = "POST",
                body = JSONObject().put("bot_name", cleanName),
            ) as? JSONObject ?: throw ApiException("Telegram 快速配置响应无效", 502)
        val pairingId = (json.opt("pairing_id") as? String)?.trim().orEmpty()
        val deepLink = (json.opt("deep_link") as? String)?.trim().orEmpty()
        val expiresAt = (json.opt("expires_at") as? String)?.trim().orEmpty()
        if (pairingId.isEmpty() || deepLink.isEmpty()) {
            throw ApiException("Telegram 快速配置返回缺少配对标识或深链接", 502)
        }
        return TelegramOnboardingSession(
            pairingId = pairingId,
            suggestedUsername = (json.opt("suggested_username") as? String)?.trim().orEmpty(),
            deepLink = deepLink,
            qrPayload = (json.opt("qr_payload") as? String)?.trim().orEmpty().ifBlank { deepLink },
            expiresAt = expiresAt,
        )
    }

    suspend fun pollTelegramOnboarding(pairingId: String): TelegramOnboardingPollState {
        val cleanId = requireSafeSegment(pairingId, "配对 ID")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/telegram/onboarding"))
                .newBuilder()
                .addPathSegment(cleanId)
                .build()
        return try {
            val json =
                executeJson(endpoint, method = "GET") as? JSONObject
                    ?: throw ApiException("Telegram 配对状态格式无效", 502, retryable = true)
            when ((json.opt("status") as? String)?.trim()?.lowercase()) {
                "waiting" -> TelegramOnboardingPollState.Waiting((json.opt("expires_at") as? String).orEmpty())
                "ready" ->
                    TelegramOnboardingPollState.Ready(
                        botUsername = (json.opt("bot_username") as? String)?.trim()?.takeIf(String::isNotEmpty),
                        ownerUserId = (json.opt("owner_user_id") as? String)?.trim()?.takeIf(String::isNotEmpty),
                        expiresAt = (json.opt("expires_at") as? String).orEmpty(),
                    )
                else -> throw ApiException("Telegram 快速配置返回未知状态", 502, retryable = true)
            }
        } catch (error: ApiException) {
            when (error.httpCode) {
                410 -> TelegramOnboardingPollState.Expired(error.message.orEmpty().ifBlank { "Telegram 配对已过期，请重新发起" })
                404 -> TelegramOnboardingPollState.NotFound(error.message.orEmpty().ifBlank { "未找到该配对会话，请重新发起" })
                else -> throw error
            }
        }
    }

    suspend fun applyTelegramOnboarding(
        pairingId: String,
        allowedUserIds: List<String>,
        profile: String? = null,
    ): OnboardingApplyResult {
        val cleanId = requireSafeSegment(pairingId, "配对 ID")
        val validIds = parseValidTelegramUserIds(allowedUserIds)
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/telegram/onboarding"))
                .newBuilder()
                .addPathSegment(cleanId)
                .addPathSegment("apply")
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { addQueryParameter("profile", it) } }
                .build()
        val body =
            JSONObject()
                .put("allowed_user_ids", JSONArray(validIds))
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) } }
        val json =
            executeJson(endpoint, method = "POST", body = body) as? JSONObject
                ?: throw ApiException("保存 Telegram 配置回执无效", 502, maybeAccepted = true)
        val ok =
            json.opt("ok") as? Boolean
                ?: throw ApiException("保存 Telegram 配置未返回明确确认，请刷新渠道列表核对。", 502, maybeAccepted = true)
        val returnedPlatform = (json.opt("platform") as? String)?.trim().orEmpty()
        if (ok && (returnedPlatform.isEmpty() || returnedPlatform != "telegram")) {
            throw ApiException("保存 Telegram 配置回执缺少或未匹配平台标识，请刷新渠道列表核对。", 502, maybeAccepted = true)
        }
        return OnboardingApplyResult(
            ok = ok,
            platform = returnedPlatform,
            botUsername = (json.opt("bot_username") as? String)?.takeIf(String::isNotBlank),
            needsRestart = json.optBoolean("needs_restart", false),
            restartStarted = json.optBoolean("restart_started", false),
            restartDetail = (json.opt("restart_message") as? String ?: json.opt("detail") as? String)?.takeIf(String::isNotBlank),
        )
    }

    suspend fun cancelTelegramOnboarding(pairingId: String): Boolean {
        val cleanId = requireSafeSegment(pairingId, "配对 ID")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/telegram/onboarding"))
                .newBuilder()
                .addPathSegment(cleanId)
                .build()
        val json = executeJson(endpoint, method = "DELETE") as? JSONObject
        return json?.opt("ok") == true
    }

    // ── WhatsApp QR Onboarding ─────────────────────────────────

    suspend fun startWhatsAppOnboarding(
        mode: String = "bot",
        allowedUsers: String = "",
        profile: String? = null,
        resetSession: Boolean = false,
    ): WhatsAppOnboardingState {
        val cleanMode = mode.trim().lowercase()
        if (cleanMode !in setOf("bot", "self-chat")) {
            throw ApiException("WhatsApp 模式必须为 bot 或 self-chat", 400)
        }
        val body =
            JSONObject()
                .put("mode", cleanMode)
                .put("allowed_users", allowedUsers.trim())
                .put("reset_session", resetSession)
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) } }
        val json =
            executeJson(url("/api/messaging/whatsapp/onboarding/start", profile), method = "POST", body = body) as? JSONObject
                ?: throw ApiException("WhatsApp 扫码初始化回执无效", 502, retryable = false, maybeAccepted = true)
        return parseWhatsAppOnboardingState(json, isWrite = true)
    }

    suspend fun pollWhatsAppOnboarding(pairingId: String): WhatsAppOnboardingState {
        val cleanId = requireSafeWhatsAppPairingId(pairingId)
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/whatsapp/onboarding"))
                .newBuilder()
                .addPathSegment(cleanId)
                .build()
        return try {
            val json =
                executeJson(endpoint, method = "GET") as? JSONObject
                    ?: throw ApiException("WhatsApp 配对状态无效", 502, retryable = true)
            parseWhatsAppOnboardingState(json, isWrite = false)
        } catch (error: ApiException) {
            when (error.httpCode) {
                410 ->
                    WhatsAppOnboardingState(
                        pairingId = cleanId,
                        status = "expired",
                        qrPayload = null,
                        expiresAt = "",
                        mode = "bot",
                        allowedUsers = "",
                        accountId = null,
                        accountName = null,
                        accountPhone = null,
                        error = error.message.orEmpty().ifBlank { "WhatsApp 扫码会话已过期" },
                    )
                404 ->
                    WhatsAppOnboardingState(
                        pairingId = cleanId,
                        status = "not_found",
                        qrPayload = null,
                        expiresAt = "",
                        mode = "bot",
                        allowedUsers = "",
                        accountId = null,
                        accountName = null,
                        accountPhone = null,
                        error = error.message.orEmpty().ifBlank { "未找到该 WhatsApp 配对会话，请重新发起" },
                    )
                else -> throw error
            }
        }
    }

    suspend fun applyWhatsAppOnboarding(
        pairingId: String,
        mode: String? = null,
        allowedUsers: String? = null,
        profile: String? = null,
    ): OnboardingApplyResult {
        val cleanId = requireSafeWhatsAppPairingId(pairingId)
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/whatsapp/onboarding"))
                .newBuilder()
                .addPathSegment(cleanId)
                .addPathSegment("apply")
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { addQueryParameter("profile", it) } }
                .build()
        val body =
            JSONObject().apply {
                mode?.trim()?.takeIf(String::isNotEmpty)?.let { put("mode", it) }
                if (allowedUsers != null) put("allowed_users", allowedUsers.trim())
                profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) }
            }
        val json =
            executeJson(endpoint, method = "POST", body = body) as? JSONObject
                ?: throw ApiException("保存 WhatsApp 配置回执无效", 502, maybeAccepted = true)
        val ok =
            json.opt("ok") as? Boolean
                ?: throw ApiException("保存 WhatsApp 配置未返回明确确认，请刷新渠道列表核对。", 502, maybeAccepted = true)
        val returnedPlatform = (json.opt("platform") as? String)?.trim().orEmpty()
        if (ok && (returnedPlatform.isEmpty() || returnedPlatform != "whatsapp")) {
            throw ApiException("保存 WhatsApp 配置回执缺少或未匹配平台标识，请刷新渠道列表核对。", 502, maybeAccepted = true)
        }
        return OnboardingApplyResult(
            ok = ok,
            platform = returnedPlatform,
            needsRestart = json.optBoolean("needs_restart", false),
            restartStarted = json.optBoolean("restart_started", false),
            restartDetail = (json.opt("restart_message") as? String ?: json.opt("detail") as? String)?.takeIf(String::isNotBlank),
        )
    }

    suspend fun cancelWhatsAppOnboarding(pairingId: String): Boolean {
        val cleanId = requireSafeWhatsAppPairingId(pairingId)
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/whatsapp/onboarding"))
                .newBuilder()
                .addPathSegment(cleanId)
                .build()
        val json = executeJson(endpoint, method = "DELETE") as? JSONObject
        return json?.opt("ok") == true
    }

    // ── Team Gateway Relay Linking ─────────────────────────────

    suspend fun getRelayLinks(): RelayLinksSnapshot {
        val json =
            executeJson(url("/api/messaging/relay"), method = "GET") as? JSONObject
                ?: throw ApiException("团队中继状态格式无效", 502, retryable = true)
        val platformsObj =
            json.optJSONObject("platforms")
                ?: throw ApiException("团队中继状态缺少 platforms 字段", 502, retryable = true)
        val list =
            buildList {
                val keys = platformsObj.keys()
                while (keys.hasNext()) {
                    val plat = keys.next()
                    val entry = platformsObj.optJSONObject(plat) ?: continue
                    val accArr = entry.optJSONArray("accounts") ?: JSONArray()
                    val accounts =
                        (0 until accArr.length()).mapNotNull { idx ->
                            val a = accArr.optJSONObject(idx) ?: return@mapNotNull null
                            val uid = (a.opt("platform_user_id") as? String ?: a.opt("user_id") as? String)?.trim().orEmpty()
                            if (uid.isEmpty()) return@mapNotNull null
                            RelayLinkedAccount(
                                platform = plat,
                                platformUserId = uid,
                                displayName =
                                    (a.opt("display_name") as? String ?: a.opt("username") as? String)
                                        .orEmpty()
                                        .ifBlank { uid },
                                linkedAt = (a.opt("linked_at") as? String)?.takeIf(String::isNotBlank),
                            )
                        }
                    add(
                        RelayPlatformInfo(
                            platform = plat,
                            botDmLink =
                                (entry.opt("dm_link") as? String ?: entry.opt("bot_dm_link") as? String)
                                    ?.takeIf(String::isNotBlank),
                            accounts = accounts,
                        ),
                    )
                }
            }
        return RelayLinksSnapshot(platforms = list)
    }

    suspend fun requestRelayLink(platform: String): RelayLinkCodeResult {
        val cleanPlatform = requireSafeSegment(platform, "平台名称")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/relay"))
                .newBuilder()
                .addPathSegment(cleanPlatform)
                .addPathSegment("link")
                .build()
        val json =
            executeJson(endpoint, method = "POST", body = JSONObject()) as? JSONObject
                ?: throw ApiException("生成中继绑定码失败", 502)
        val rawCode = (json.opt("code") as? String)?.trim().orEmpty()
        if (rawCode.isEmpty()) throw ApiException("中继服务未返回绑定码", 502)
        val code = requireSafeSegment(rawCode, "绑定码")
        return RelayLinkCodeResult(
            platform = cleanPlatform,
            code = code,
            command = (json.opt("command") as? String)?.takeIf(String::isNotBlank) ?: "/link $code",
            dmLink = (json.opt("dm_link") as? String ?: json.opt("bot_dm_link") as? String)?.takeIf(String::isNotBlank),
            expiresAt = (json.opt("expires_at") as? String)?.takeIf(String::isNotBlank),
        )
    }

    suspend fun pollRelayLinkState(code: String): RelayLinkPollResult {
        val cleanCode = requireSafeSegment(code, "绑定码")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/relay/link"))
                .newBuilder()
                .addPathSegment(cleanCode)
                .build()
        return try {
            val json =
                executeJson(endpoint, method = "GET") as? JSONObject
                    ?: throw ApiException("中继绑定状态格式无效", 502, retryable = true)
            val status =
                (json.opt("status") as? String)?.trim()?.takeIf(String::isNotEmpty)
                    ?: throw ApiException("中继绑定状态缺少 status 字段", 502, retryable = true)
            RelayLinkPollResult(
                code = cleanCode,
                status = status,
                platformUserId = (json.opt("platform_user_id") as? String)?.takeIf(String::isNotBlank),
                displayName = (json.opt("display_name") as? String)?.takeIf(String::isNotBlank),
            )
        } catch (error: ApiException) {
            when (error.httpCode) {
                410 -> RelayLinkPollResult(cleanCode, "expired")
                404 -> RelayLinkPollResult(cleanCode, "not_found")
                else -> throw error
            }
        }
    }

    suspend fun unlinkRelayAccount(
        platform: String,
        platformUserId: String,
    ): Boolean {
        val cleanPlatform = requireSafeSegment(platform, "平台名称")
        val cleanUser = requireSafeSegment(platformUserId, "用户 ID")
        val endpoint =
            requireNotNull(origin.resolve("/api/messaging/relay"))
                .newBuilder()
                .addPathSegment(cleanPlatform)
                .addPathSegment("accounts")
                .addPathSegment(cleanUser)
                .build()
        val json =
            executeJson(endpoint, method = "DELETE") as? JSONObject
                ?: throw ApiException("解绑中继账号回执无效，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        return when (json.opt("unlinked") as? Boolean) {
            true -> true
            false -> false
            null -> throw ApiException("解绑中继账号未返回明确确认，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        }
    }

    // ── Pairing Management ─────────────────────────────────────

    suspend fun getPairing(profile: String? = null): PairingSnapshot {
        val json =
            executeJson(url("/api/pairing", profile), method = "GET") as? JSONObject
                ?: throw ApiException("配对列表格式无效", 502, retryable = true)
        val pendingArr =
            json.optJSONArray("pending")
                ?: throw ApiException("配对列表缺少 pending 字段", 502, retryable = true)
        val pending =
            buildList {
                for (i in 0 until pendingArr.length()) {
                    val row = pendingArr.optJSONObject(i) ?: continue
                    val plat = (row.opt("platform") as? String)?.trim().orEmpty()
                    if (plat.isEmpty()) continue
                    add(
                        PairingPendingRequest(
                            platform = plat,
                            requestId = (row.opt("request_id") as? String).orEmpty(),
                            code = (row.opt("code") as? String).orEmpty(),
                            userId = (row.opt("user_id") as? String).orEmpty(),
                            username = (row.opt("username") as? String ?: row.opt("display_name") as? String).orEmpty(),
                            createdAt = (row.opt("created_at") as? String)?.takeIf(String::isNotBlank),
                        ),
                    )
                }
            }
        val approvedArr =
            json.optJSONArray("approved")
                ?: throw ApiException("配对列表缺少 approved 字段", 502, retryable = true)
        val approved =
            buildList {
                for (i in 0 until approvedArr.length()) {
                    val row = approvedArr.optJSONObject(i) ?: continue
                    val plat = (row.opt("platform") as? String)?.trim().orEmpty()
                    val uid = (row.opt("user_id") as? String)?.trim().orEmpty()
                    if (plat.isEmpty() || uid.isEmpty()) continue
                    add(
                        PairingApprovedUser(
                            platform = plat,
                            userId = uid,
                            username = (row.opt("username") as? String ?: row.opt("display_name") as? String).orEmpty(),
                            approvedAt = (row.opt("approved_at") as? String)?.takeIf(String::isNotBlank),
                        ),
                    )
                }
            }
        return PairingSnapshot(pending = pending, approved = approved)
    }

    suspend fun approvePairing(
        platform: String,
        requestId: String = "",
        code: String = "",
        profile: String? = null,
    ): PairingApproveResult {
        val cleanPlat = platform.trim().lowercase()
        val cleanReq = requestId.trim()
        val cleanCode = code.trim()
        if (cleanPlat.isEmpty() || (cleanReq.isEmpty() && cleanCode.isEmpty())) {
            throw ApiException("请提供平台名称及配对请求或配对码", 400)
        }
        val body =
            JSONObject()
                .put("platform", cleanPlat)
                .put("request_id", cleanReq)
                .put("code", cleanCode)
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) } }
        val json =
            executeJson(url("/api/pairing/approve"), method = "POST", body = body) as? JSONObject
                ?: throw ApiException("审批配对回执无效", 502)
        val user = json.optJSONObject("user")
        return PairingApproveResult(
            ok = json.optBoolean("ok", false),
            userId = (user?.opt("user_id") as? String)?.takeIf(String::isNotBlank),
            username = (user?.opt("username") as? String ?: user?.opt("display_name") as? String)?.takeIf(String::isNotBlank),
        )
    }

    suspend fun revokePairing(
        platform: String,
        userId: String,
        profile: String? = null,
    ): Boolean {
        val cleanPlat = platform.trim().lowercase()
        val cleanUser = userId.trim()
        if (cleanPlat.isEmpty() || cleanUser.isEmpty()) throw ApiException("请指定平台与用户 ID", 400)
        val body =
            JSONObject()
                .put("platform", cleanPlat)
                .put("user_id", cleanUser)
                .apply { profile?.trim()?.takeIf(String::isNotEmpty)?.let { put("profile", it) } }
        val json =
            executeJson(url("/api/pairing/revoke"), method = "POST", body = body) as? JSONObject
                ?: throw ApiException("撤销配对回执无效，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        return when (json.opt("ok") as? Boolean) {
            true -> true
            false -> false
            null -> throw ApiException("撤销配对未返回明确确认，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        }
    }

    suspend fun clearPendingPairing(profile: String? = null): Int {
        val json =
            executeJson(url("/api/pairing/clear-pending", profile), method = "POST", body = JSONObject()) as? JSONObject
                ?: throw ApiException("清空待审批配对回执无效，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        if (json.opt("ok") != true) {
            throw ApiException("清空待审批配对未返回明确确认，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        }
        val cleared =
            (json.opt("cleared") as? Number)
                ?.takeIf {
                    val d = it.toDouble()
                    d.isFinite() && d >= 0.0 && d == kotlin.math.floor(d) && d <= Int.MAX_VALUE
                }?.toInt()
                ?: throw ApiException("清空待审批配对回执缺少有效 cleared 数量，请刷新核对。", 502, retryable = false, maybeAccepted = true)
        return cleared
    }

    private fun parseWhatsAppOnboardingState(
        json: JSONObject,
        isWrite: Boolean,
    ): WhatsAppOnboardingState {
        val pairingId = (json.opt("pairing_id") as? String)?.trim().orEmpty()
        val status = (json.opt("status") as? String)?.trim().orEmpty()
        if (pairingId.isEmpty() || status.isEmpty()) {
            throw ApiException(
                "WhatsApp 配对状态缺少 pairing_id 或 status 字段",
                502,
                retryable = !isWrite,
                maybeAccepted = isWrite,
            )
        }
        return WhatsAppOnboardingState(
            pairingId = pairingId,
            status = status,
            qrPayload = (json.opt("qr_payload") as? String)?.takeIf(String::isNotBlank),
            expiresAt = (json.opt("expires_at") as? String).orEmpty(),
            mode = (json.opt("mode") as? String).orEmpty().ifBlank { "bot" },
            allowedUsers = (json.opt("allowed_users") as? String).orEmpty(),
            accountId = (json.opt("account_id") as? String)?.takeIf(String::isNotBlank),
            accountName = (json.opt("account_name") as? String)?.takeIf(String::isNotBlank),
            accountPhone = (json.opt("account_phone") as? String)?.takeIf(String::isNotBlank),
            error =
                (json.opt("error") as? String)
                    ?.takeIf(String::isNotBlank)
                    ?.let(::sanitizeFreeTextHostPaths),
        )
    }

    private suspend fun executeJson(
        url: HttpUrl,
        method: String,
        body: JSONObject? = null,
    ): Any {
        val write = method != "GET"
        val requestBody =
            if (write && (body != null || method in setOf("POST", "PUT", "PATCH"))) {
                OneShotRequestBody((body?.toString() ?: "{}").encodeToByteArray(), "application/json".toMediaType())
            } else {
                null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .apply { if (write) tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeWrite)) }
                .build()
        if (write) beforeWrite()
        return http.newCall(request).awaitResponse(
            onFailure = { e -> mapMessagingChannelsFailure(e, write = write) },
        ) { res ->
            if (!res.isSuccessful) {
                val detail = extractErrorDetail(res)
                val isRateLimited = res.code == 429 || res.code == 503
                val retryAfter = if (isRateLimited) res.header("Retry-After") else null
                val dateHeader = if (isRateLimited) res.header("Date") else null
                val uncertainWrite = write && (res.code == 408 || (res.code in 500..599 && res.code != 501))
                throw MessagingChannelsHttpException(
                    message = detail ?: httpMessage(res.code),
                    httpCode = res.code,
                    retryable = !uncertainWrite && (res.code == 429 || (res.code in 500..599 && res.code != 501)),
                    maybeAccepted = uncertainWrite,
                    retryAfterHeader = retryAfter,
                    dateHeader = dateHeader,
                )
            }
            try {
                val source = res.body.source()
                if (res.body.contentLength() > MAX_MESSAGING_HTTP_BYTES ||
                    source.request(MAX_MESSAGING_HTTP_BYTES + 1)
                ) {
                    throw ApiException(
                        "消息渠道返回超出大小限制",
                        503,
                        retryable = !write,
                        maybeAccepted = write,
                    )
                }
                val raw =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(source.readByteArray()))
                        .toString()
                if (raw.isBlank()) {
                    if (write) {
                        throw ApiException(
                            "服务端已返回成功状态但回执为空，请刷新渠道列表核对。",
                            502,
                            retryable = false,
                            maybeAccepted = true,
                        )
                    }
                    throw ApiException("消息渠道响应为空", 502, retryable = true)
                } else {
                    StrictJsonReader(raw).read()
                }
            } catch (err: Exception) {
                when (err) {
                    is ApiException -> throw err
                    is JSONException,
                    is CharacterCodingException,
                    is IllegalArgumentException,
                    is NumberFormatException,
                    ->
                        throw ApiException(
                            "消息渠道响应格式无效",
                            502,
                            retryable = !write,
                            maybeAccepted = write,
                        )
                    is IOException -> throw mapMessagingChannelsFailure(err, write = write)
                    else -> throw err
                }
            }
        }
    }

    private fun extractErrorDetail(response: Response): String? {
        val raw =
            runCatching {
                val src = response.body.source()
                src.request(16_384)
                src.buffer
                    .clone()
                    .readByteArray()
                    .decodeToString()
            }.getOrNull() ?: return null
        val json =
            runCatching { StrictJsonReader(raw).read() as? JSONObject }.getOrNull() ?: return null
        val detail =
            when (val d = json.opt("detail")) {
                is String -> d
                is JSONObject -> (d.opt("message") as? String) ?: (d.opt("code") as? String)
                else -> (json.opt("error") as? String) ?: (json.opt("message") as? String)
            }?.trim()?.takeIf(String::isNotEmpty) ?: return null
        return sanitizeFreeTextHostPaths(detail).take(300)
    }
}
