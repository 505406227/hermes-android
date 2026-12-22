package app.hermes.android

import androidx.compose.runtime.Immutable
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.ProviderModels

/**
 * Upstream v1.0.8 (`a6a705983d77`) source-verified provider support tier.
 * Custom OpenAI/Anthropic templates must never be presented as official built-in plugins.
 */
internal enum class ProviderTier(
    val code: String,
    val badgeLabel: String,
    val description: String,
) {
    T1_OFFICIAL_BUILTIN(
        code = "T1",
        badgeLabel = "官方内置",
        description = "Hermes v1.0.8 内置注册表或随包内置插件",
    ),
    T2_OFFICIAL_PLUGIN(
        code = "T2",
        badgeLabel = "官方插件",
        description = "来自 NousResearch/hermes-official-plugins 官方插件目录",
    ),
    T3_MODELS_DEV_CATALOG(
        code = "T3",
        badgeLabel = "models.dev 目录",
        description = "通过 models.dev 动态目录解析，非内置插件",
    ),
    T4_CUSTOM_COMPATIBLE(
        code = "T4",
        badgeLabel = "自定义兼容模板",
        description = "OpenAI / Anthropic 兼容自定义端点模板，非上游内置插件",
    ),
}

internal enum class ProviderAuthMethod(
    val wireValue: String,
    val label: String,
) {
    API_KEY("api_key", "API 密钥"),
    OAUTH_DEVICE_CODE("oauth_device_code", "设备码 OAuth"),
    OAUTH_PKCE("oauth_pkce", "浏览器 OAuth PKCE"),
    OAUTH_EXTERNAL("oauth_external", "外部账号 OAuth"),
    VERTEX_OAUTH2("vertex", "Google OAuth2 / SA"),
    AZURE_ENTRA_ID("entra_id", "Azure Entra ID"),
    AWS_SDK("aws_sdk", "AWS SDK / IAM"),
    KEYLESS_OR_OPTIONAL("keyless", "无需密钥（可选）"),
}

internal enum class ProviderDiscoveryKind(
    val label: String,
) {
    OPENAI_MODELS("GET {base}/models"),
    ANTHROPIC_MODELS("GET {base}/v1/models"),
    OLLAMA_TAGS("GET {root}/api/tags"),
    LM_STUDIO_NATIVE("GET {root}/api/v1/models"),
    LOCAL_MANAGED_LLAMACPP("/api/local-models/*"),
    STATIC_CURATED("静态精选列表"),
    MODELS_DEV_CATALOG("models.dev + /models"),
}

internal enum class ProviderQuotaSupport(
    val label: String,
) {
    SUPPORTED("支持官方额度查询"),
    OAUTH_ONLY("仅 OAuth 账号支持额度查询"),
    SUPPORTED_ON_DEMAND("按需额度查询"),
    NONE("上游未提供额度接口"),
}

@Immutable
internal data class ProviderRegionVariant(
    val id: String,
    val label: String,
    val baseUrl: String,
    val apiMode: String = Provider.API_MODE_CHAT_COMPLETIONS,
    val apiKeyEnvVar: String = "",
    val regionCode: String = "global",
    val notes: String = "",
)

@Immutable
internal data class ProviderSetupField(
    val key: String,
    val label: String,
    val placeholder: String = "",
    val required: Boolean = false,
    val secret: Boolean = false,
    val defaultValue: String = "",
    val options: List<String> = emptyList(),
    val hint: String = "",
)

@Immutable
internal data class ProviderCatalogEntry(
    val id: String,
    val displayName: String,
    val tier: ProviderTier,
    val aliases: List<String> = emptyList(),
    val authMethods: List<ProviderAuthMethod>,
    val primaryApiKeyEnvVar: String = "",
    val aliasApiKeyEnvVars: List<String> = emptyList(),
    val baseUrlEnvVar: String = "",
    val defaultBaseUrl: String = "",
    val defaultApiMode: String = Provider.API_MODE_CHAT_COMPLETIONS,
    val supportsApiModeSelection: Boolean = false,
    val discoveryKind: ProviderDiscoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
    val quotaSupport: ProviderQuotaSupport = ProviderQuotaSupport.NONE,
    val quotaEndpointNote: String = "",
    val regions: List<ProviderRegionVariant> = emptyList(),
    val setupFields: List<ProviderSetupField> = emptyList(),
    val officialPluginPackage: String? = null,
    val notes: String = "",
    val isAggregator: Boolean = false,
    val isLocalDefault: Boolean = false,
    val storedAsCustomTemplate: Boolean = false,
) {
    val allApiKeyEnvVars: List<String>
        get() = listOfNotNull(primaryApiKeyEnvVar.takeIf { it.isNotBlank() }) + aliasApiKeyEnvVars
}

@Immutable
internal data class KimiResolvedRoute(
    val baseUrl: String,
    val apiMode: String,
    val modelDiscoveryPath: String,
    val requiredHeaders: Map<String, String>,
    val omitTemperature: Boolean = true,
)

/**
 * Complete source-verified provider catalog aligned to `NousResearch/hermes-agent` `v1.0.8`
 * (`a6a705983d77be85fa50121eb5f7768f4f6c321d`) + `NousResearch/hermes-official-plugins`.
 */
internal object ProviderCatalog {
    /** Exact 6 providers with verified upstream quota/usage endpoints in v1.0.8. */
    val QUOTA_SUPPORTED_PROVIDERS: Set<String> =
        setOf(
            "nous",
            "openai-codex",
            "anthropic",
            "openrouter",
            "opencode-go",
            "google-ai-ultra",
        )

    /** Exact Zhipu / Z.AI auto-probe endpoint order (`auth_zai_kimi.py:32-41`). */
    val ZHIPU_PROBE_ENDPOINTS: List<String> = ProviderModels.ZHIPU_PROBE_ENDPOINTS

    val AZURE_AUTH_MODES: List<String> = listOf("api_key", "entra_id")
    val BEDROCK_GEO_PREFIXES: List<String> = listOf("us.", "eu.", "ap.", "global.")
    val CUSTOM_API_MODES: List<String> =
        listOf(
            Provider.API_MODE_CHAT_COMPLETIONS,
            Provider.API_MODE_ANTHROPIC_MESSAGES,
            Provider.API_MODE_CODEX_RESPONSES,
        )

    val entries: List<ProviderCatalogEntry> =
        listOf(
            ProviderCatalogEntry(
                id = "nous",
                displayName = "Nous Research Portal",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("nous-portal"),
                authMethods = listOf(ProviderAuthMethod.OAUTH_DEVICE_CODE),
                defaultBaseUrl = "https://inference-api.nousresearch.com/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.SUPPORTED,
                quotaEndpointNote = "Nous Portal 账户额度（方案 + 充值余额 + usage_window + 模型倍率）",
                notes = "支持免费欢迎层（welcome-api.nousresearch.com/v1）及设备码 OAuth 登录。",
            ),
            ProviderCatalogEntry(
                id = "openai-api",
                displayName = "OpenAI",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("openai-direct"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "OPENAI_API_KEY",
                baseUrlEnvVar = "OPENAI_BASE_URL",
                defaultBaseUrl = "https://api.openai.com/v1",
                defaultApiMode = Provider.API_MODE_CODEX_RESPONSES,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("OPENAI_API_KEY", "API 密钥", "sk-...", required = true, secret = true),
                        ProviderSetupField(
                            "OPENAI_BASE_URL",
                            "自定义地址（可选）",
                            "https://api.openai.com/v1",
                            defaultValue = "https://api.openai.com/v1",
                        ),
                        ProviderSetupField(
                            "service_tier",
                            "服务档位（可选）",
                            options = listOf("normal", "priority", "ultrafast"),
                            defaultValue = "normal",
                            hint = "适用于 GPT-5 / o 系列；Codex OAuth 不支持。",
                        ),
                    ),
                notes = "官方 OpenAI 主机默认使用 codex_responses；上游旧别名 openai 指向 openrouter。",
            ),
            ProviderCatalogEntry(
                id = "openai-codex",
                displayName = "ChatGPT / OpenAI Codex",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("codex", "chatgpt"),
                authMethods = listOf(ProviderAuthMethod.OAUTH_DEVICE_CODE, ProviderAuthMethod.OAUTH_EXTERNAL),
                baseUrlEnvVar = "HERMES_CODEX_BASE_URL",
                defaultBaseUrl = "https://chatgpt.com/backend-api/codex",
                defaultApiMode = Provider.API_MODE_CODEX_RESPONSES,
                discoveryKind = ProviderDiscoveryKind.STATIC_CURATED,
                quotaSupport = ProviderQuotaSupport.SUPPORTED,
                quotaEndpointNote = "GET {codex_base}/usage 与 rate-limit-reset-credits",
                notes = "通过 OpenAI 设备码 OAuth 授权，无需手动填写 API 密钥。",
            ),
            ProviderCatalogEntry(
                id = "anthropic",
                displayName = "Anthropic (Claude)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("claude", "claude-code", "claude-oauth"),
                authMethods = listOf(ProviderAuthMethod.API_KEY, ProviderAuthMethod.OAUTH_EXTERNAL),
                primaryApiKeyEnvVar = "ANTHROPIC_API_KEY",
                aliasApiKeyEnvVars = listOf("ANTHROPIC_TOKEN", "CLAUDE_CODE_OAUTH_TOKEN"),
                baseUrlEnvVar = "ANTHROPIC_BASE_URL",
                defaultBaseUrl = "https://api.anthropic.com",
                defaultApiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                discoveryKind = ProviderDiscoveryKind.ANTHROPIC_MODELS,
                quotaSupport = ProviderQuotaSupport.OAUTH_ONLY,
                quotaEndpointNote = "仅 OAuth 令牌支持 GET /api/oauth/usage；API 密钥无额度接口",
                setupFields =
                    listOf(
                        ProviderSetupField(
                            "ANTHROPIC_API_KEY",
                            "API 密钥 / OAuth 令牌",
                            "sk-ant-...",
                            required = true,
                            secret = true,
                            hint = "sk-ant-oat01 前缀自动走 Bearer + anthropic-beta: oauth-2025-04-20。",
                        ),
                        ProviderSetupField(
                            "ANTHROPIC_BASE_URL",
                            "自定义地址（可选）",
                            "https://api.anthropic.com",
                            defaultValue = "https://api.anthropic.com",
                        ),
                    ),
                notes = "使用 anthropic_messages 协议与 anthropic-version: 2023-06-01。",
            ),
            ProviderCatalogEntry(
                id = "claude-subscription-directsdk-experimental",
                displayName = "Claude 订阅直连插件 (DirectSDK)",
                tier = ProviderTier.T2_OFFICIAL_PLUGIN,
                aliases = listOf("claude-directsdk"),
                authMethods = listOf(ProviderAuthMethod.OAUTH_EXTERNAL),
                defaultApiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                discoveryKind = ProviderDiscoveryKind.STATIC_CURATED,
                quotaSupport = ProviderQuotaSupport.NONE,
                officialPluginPackage = "NousResearch/hermes-official-plugins/claude-subscription-directsdk (v0.5.7)",
                setupFields =
                    listOf(
                        ProviderSetupField("claude_config_dir", "Claude CLI 配置目录（可选）", "~/.claude"),
                        ProviderSetupField("upstream_url", "上游地址（可选）", "https://api.anthropic.com"),
                    ),
                notes = "官方可选插件，驱动宿主 claude CLI 订阅会话。",
            ),
            ProviderCatalogEntry(
                id = "gemini",
                displayName = "Google Gemini (AI Studio)",
                tier = ProviderTier.T2_OFFICIAL_PLUGIN,
                aliases = listOf("google", "google-gemini", "google-ai-studio"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "GEMINI_API_KEY",
                aliasApiKeyEnvVars = listOf("GOOGLE_API_KEY"),
                baseUrlEnvVar = "GEMINI_BASE_URL",
                defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                officialPluginPackage = "NousResearch/hermes-official-plugins/google (v1.2.0)",
                setupFields =
                    listOf(
                        ProviderSetupField("GEMINI_API_KEY", "Gemini API 密钥", "AIza...", required = true, secret = true),
                        ProviderSetupField(
                            "GEMINI_BASE_URL",
                            "接口地址（可选）",
                            "https://generativelanguage.googleapis.com/v1beta",
                            defaultValue = "https://generativelanguage.googleapis.com/v1beta",
                        ),
                        ProviderSetupField(
                            "thinking_level",
                            "思考等级配置（可选）",
                            options = listOf("default", "low", "medium", "high"),
                            defaultValue = "default",
                        ),
                    ),
                notes = "v1.0.8 已从核心拆出至官方 google 插件（v1.2.0）；OpenAI 兼容地址为 /v1beta/openai。",
            ),
            ProviderCatalogEntry(
                id = "google-ai-ultra",
                displayName = "Google AI Ultra (Google 账号)",
                tier = ProviderTier.T2_OFFICIAL_PLUGIN,
                aliases = listOf("google-account", "solstice"),
                authMethods = listOf(ProviderAuthMethod.OAUTH_EXTERNAL),
                defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.STATIC_CURATED,
                quotaSupport = ProviderQuotaSupport.SUPPORTED_ON_DEMAND,
                quotaEndpointNote = "按需查询 v1alpha:getUsagePerUserQuota（picker_usage=true）",
                officialPluginPackage = "NousResearch/hermes-official-plugins/google (v1.2.0)",
                notes = "官方 google 插件提供；使用固定发布模型表（/models 返回 403）。",
            ),
            ProviderCatalogEntry(
                id = "vertex",
                displayName = "Google Cloud Vertex AI",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("google-vertex", "vertex-ai", "gcp-vertex", "vertexai"),
                authMethods = listOf(ProviderAuthMethod.VERTEX_OAUTH2),
                defaultBaseUrl = "https://aiplatform.googleapis.com/v1beta1/projects/{project_id}/locations/global/endpoints/openapi",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.STATIC_CURATED,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("VERTEX_PROJECT_ID", "GCP Project ID", "my-gcp-project", required = true),
                        ProviderSetupField("VERTEX_REGION", "区域 (Region)", "global", required = true, defaultValue = "global"),
                        ProviderSetupField(
                            "VERTEX_CREDENTIALS_PATH",
                            "Service Account JSON 路径（留空则用 ADC）",
                            "/path/to/service-account.json",
                            hint = "优先读取 VERTEX_CREDENTIALS_PATH，其次 GOOGLE_APPLICATION_CREDENTIALS 或 ADC。",
                        ),
                    ),
                notes = "根据 project_id 与 region 动态生成 OpenAI 兼容端点；不提供 REST /models 列表。",
            ),
            ProviderCatalogEntry(
                id = "azure-foundry",
                displayName = "Azure OpenAI / AI Foundry",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("azure", "azure-ai-foundry", "azure-ai"),
                authMethods = listOf(ProviderAuthMethod.API_KEY, ProviderAuthMethod.AZURE_ENTRA_ID),
                primaryApiKeyEnvVar = "AZURE_FOUNDRY_API_KEY",
                baseUrlEnvVar = "AZURE_FOUNDRY_BASE_URL",
                defaultBaseUrl = "",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                supportsApiModeSelection = true,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField(
                            "AZURE_FOUNDRY_BASE_URL",
                            "资源/部署地址 (Base URL)",
                            "https://<resource>.services.ai.azure.com/models",
                            required = true,
                        ),
                        ProviderSetupField(
                            "auth_mode",
                            "鉴权方式",
                            required = true,
                            defaultValue = "api_key",
                            options = AZURE_AUTH_MODES,
                        ),
                        ProviderSetupField(
                            "AZURE_FOUNDRY_API_KEY",
                            "API 密钥（api_key 模式）",
                            secret = true,
                        ),
                        ProviderSetupField(
                            "api_mode",
                            "接口协议 (api_mode)",
                            defaultValue = Provider.API_MODE_CHAT_COMPLETIONS,
                            options = CUSTOM_API_MODES,
                            hint = "codex / gpt-5 / o1-o4 自动选 codex_responses；/anthropic 选 anthropic_messages。",
                        ),
                        ProviderSetupField("api_version", "API Version（旧部署可选）", "2024-10-21"),
                        ProviderSetupField(
                            "entra_scope",
                            "Entra Scope（entra_id 可选）",
                            "https://ai.azure.com/.default",
                            defaultValue = "https://ai.azure.com/.default",
                        ),
                    ),
                notes = "必须填写资源专属 base_url；支持 API Key 与 Entra ID 两种认证。",
            ),
            ProviderCatalogEntry(
                id = "bedrock",
                displayName = "AWS Bedrock",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("aws", "aws-bedrock", "amazon-bedrock", "amazon"),
                authMethods = listOf(ProviderAuthMethod.AWS_SDK, ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "AWS_BEARER_TOKEN_BEDROCK",
                baseUrlEnvVar = "BEDROCK_BASE_URL",
                defaultBaseUrl = "https://bedrock-runtime.us-east-1.amazonaws.com",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.STATIC_CURATED,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("AWS_REGION", "AWS Region", "us-east-1", required = true, defaultValue = "us-east-1"),
                        ProviderSetupField(
                            "geo_prefix",
                            "跨区域路由前缀",
                            defaultValue = "us.",
                            options = BEDROCK_GEO_PREFIXES,
                        ),
                        ProviderSetupField(
                            "AWS_BEARER_TOKEN_BEDROCK",
                            "Bedrock API 密钥（可选，Mantle 模式）",
                            secret = true,
                            hint = "填 API 密钥时走 bedrock-mantle.{region}.api.aws/openai/v1；否则走 AWS SDK 凭据链。",
                        ),
                        ProviderSetupField("AWS_PROFILE", "AWS Profile（SDK 模式可选）", "default"),
                        ProviderSetupField("inference_profile_arn", "推理配置 ARN（可选）", "arn:aws:bedrock:..."),
                    ),
                notes = "原生 SDK 模式使用 bedrock_converse；API 密钥模式保存为 custom:bedrock-mantle。",
            ),
            ProviderCatalogEntry(
                id = "xai",
                displayName = "xAI (Grok)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("grok", "x-ai", "x.ai"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "XAI_API_KEY",
                baseUrlEnvVar = "XAI_BASE_URL",
                defaultBaseUrl = "https://api.x.ai/v1",
                defaultApiMode = Provider.API_MODE_CODEX_RESPONSES,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("XAI_API_KEY", "xAI API 密钥", "xai-...", required = true, secret = true),
                    ),
                notes = "使用 codex_responses 协议；支持 Grok 系列模型。",
            ),
            ProviderCatalogEntry(
                id = "xai-oauth",
                displayName = "xAI Grok (OAuth)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("grok-oauth"),
                authMethods = listOf(ProviderAuthMethod.OAUTH_DEVICE_CODE),
                defaultBaseUrl = "https://cli-chat-proxy.grok.com/v1",
                defaultApiMode = Provider.API_MODE_CODEX_RESPONSES,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                notes = "使用 auth.x.ai 设备码 OAuth 授权。",
            ),
            ProviderCatalogEntry(
                id = "deepseek",
                displayName = "DeepSeek",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("deepseek-chat", "deep-seek"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "DEEPSEEK_API_KEY",
                baseUrlEnvVar = "DEEPSEEK_BASE_URL",
                defaultBaseUrl = "https://api.deepseek.com/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("DEEPSEEK_API_KEY", "DeepSeek API 密钥", "sk-...", required = true, secret = true),
                    ),
            ),
            ProviderCatalogEntry(
                id = "openrouter",
                displayName = "OpenRouter",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("or", "openai"),
                authMethods = listOf(ProviderAuthMethod.API_KEY, ProviderAuthMethod.OAUTH_PKCE),
                primaryApiKeyEnvVar = "OPENROUTER_API_KEY",
                baseUrlEnvVar = "OPENROUTER_BASE_URL",
                defaultBaseUrl = "https://openrouter.ai/api/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.SUPPORTED,
                quotaEndpointNote = "GET /api/v1/credits 与 /api/v1/key（余额、日/周/月消耗）",
                isAggregator = true,
                setupFields =
                    listOf(
                        ProviderSetupField(
                            "OPENROUTER_API_KEY",
                            "OpenRouter API 密钥",
                            "sk-or-...",
                            required = true,
                            secret = true,
                            hint = "官方密钥通常以 sk-or- 开头，也可使用浏览器 PKCE 授权签发。",
                        ),
                    ),
                notes = "聚合多模型平台，/api/v1/models 公开可读。",
            ),
            ProviderCatalogEntry(
                id = "fireworks",
                displayName = "Fireworks AI",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("fireworks-ai", "fw"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "FIREWORKS_API_KEY",
                defaultBaseUrl = "https://api.fireworks.ai/inference/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("FIREWORKS_API_KEY", "Fireworks API 密钥", "fw_...", required = true, secret = true),
                    ),
            ),
            ProviderCatalogEntry(
                id = "alibaba",
                displayName = "阿里云百炼 / DashScope (Qwen)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases =
                    listOf(
                        "dashscope",
                        "aliyun",
                        "qwen",
                        "alibaba-cn",
                        "alibaba-coding-plan",
                        "alibaba-coding-plan-cn",
                        "alibaba-token-plan",
                        "alibaba-token-plan-cn",
                        "qwen-oauth",
                        "qwen-portal",
                    ),
                authMethods = listOf(ProviderAuthMethod.API_KEY, ProviderAuthMethod.OAUTH_EXTERNAL),
                primaryApiKeyEnvVar = "DASHSCOPE_API_KEY",
                aliasApiKeyEnvVars =
                    listOf(
                        "ALIBABA_CODING_PLAN_API_KEY",
                        "ALIBABA_CODING_PLAN_CN_API_KEY",
                        "ALIBABA_TOKEN_PLAN_API_KEY",
                        "ALIBABA_TOKEN_PLAN_CN_API_KEY",
                    ),
                defaultBaseUrl = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "alibaba",
                            label = "国际版 · 按量付费",
                            baseUrl = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1",
                            apiKeyEnvVar = "DASHSCOPE_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "alibaba-cn",
                            label = "中国内地 · 按量付费",
                            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                            apiKeyEnvVar = "DASHSCOPE_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "alibaba-coding-plan",
                            label = "国际版 · Coding Plan",
                            baseUrl = "https://coding-intl.dashscope.aliyuncs.com/v1",
                            apiKeyEnvVar = "ALIBABA_CODING_PLAN_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "alibaba-coding-plan-cn",
                            label = "中国内地 · Coding Plan",
                            baseUrl = "https://coding.dashscope.aliyuncs.com/v1",
                            apiKeyEnvVar = "ALIBABA_CODING_PLAN_CN_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "alibaba-token-plan",
                            label = "国际版 · Token Plan",
                            baseUrl = "https://token-plan.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1",
                            apiKeyEnvVar = "ALIBABA_TOKEN_PLAN_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "alibaba-token-plan-cn",
                            label = "中国内地 · Token Plan",
                            baseUrl = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
                            apiKeyEnvVar = "ALIBABA_TOKEN_PLAN_CN_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "qwen-oauth",
                            label = "Qwen OAuth (Portal)",
                            baseUrl = "https://portal.qwen.ai/v1",
                            regionCode = "global",
                            notes = "通过 Qwen OAuth 账号授权，无需 API 密钥。",
                        ),
                    ),
                notes = "支持国际版与中国内地版、按量/Coding Plan/Token Plan 与 Qwen OAuth。",
            ),
            ProviderCatalogEntry(
                id = "tencent-tokenhub",
                displayName = "腾讯云 (TokenHub / TokenPlan)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("tencent", "tokenhub", "tencent-cloud", "tencentmaas", "tencent-tokenplan", "tokenplan", "tencent-lkeap"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "TOKENHUB_API_KEY",
                aliasApiKeyEnvVars = listOf("TOKENPLAN_API_KEY"),
                baseUrlEnvVar = "TOKENHUB_BASE_URL",
                defaultBaseUrl = "https://tokenhub.tencentmaas.com/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.STATIC_CURATED,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "tencent-tokenhub",
                            label = "TokenHub (OpenAI 协议)",
                            baseUrl = "https://tokenhub.tencentmaas.com/v1",
                            apiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                            apiKeyEnvVar = "TOKENHUB_API_KEY",
                            regionCode = "cn",
                            notes = "默认主轮次 reasoning_effort=high。",
                        ),
                        ProviderRegionVariant(
                            id = "tencent-tokenplan",
                            label = "TokenPlan (Anthropic 协议)",
                            baseUrl = "https://api.lkeap.cloud.tencent.com/plan/anthropic",
                            apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                            apiKeyEnvVar = "TOKENPLAN_API_KEY",
                            regionCode = "cn",
                        ),
                    ),
            ),
            ProviderCatalogEntry(
                id = "zai",
                displayName = "智谱 AI (Z.AI / GLM)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("glm", "z-ai", "z.ai", "zhipu"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "GLM_API_KEY",
                aliasApiKeyEnvVars = listOf("ZAI_API_KEY", "Z_AI_API_KEY"),
                baseUrlEnvVar = "GLM_BASE_URL",
                defaultBaseUrl = "https://api.z.ai/api/paas/v4",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "zai-global-coding",
                            label = "探测 #1 · 国际 Coding Plan",
                            baseUrl = ZHIPU_PROBE_ENDPOINTS[0],
                            apiKeyEnvVar = "GLM_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "zai-cn-coding",
                            label = "探测 #2 · 中国内地 Coding Plan",
                            baseUrl = ZHIPU_PROBE_ENDPOINTS[1],
                            apiKeyEnvVar = "GLM_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "zai-global",
                            label = "探测 #3 · 国际标准版 (默认)",
                            baseUrl = ZHIPU_PROBE_ENDPOINTS[2],
                            apiKeyEnvVar = "GLM_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "zai-cn",
                            label = "探测 #4 · 中国内地标准版",
                            baseUrl = ZHIPU_PROBE_ENDPOINTS[3],
                            apiKeyEnvVar = "GLM_API_KEY",
                            regionCode = "cn",
                        ),
                    ),
                notes = "自动按 国际 Coding → 国内 Coding → 国际 PaaS → 国内 PaaS 顺序探测并按密钥哈希缓存。",
            ),
            ProviderCatalogEntry(
                id = "kimi-coding",
                displayName = "月之暗面 / Kimi (Moonshot)",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("kimi", "moonshot", "kimi-for-coding", "kimi-coding-cn", "kimi-cn", "moonshot-cn"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "KIMI_API_KEY",
                aliasApiKeyEnvVars = listOf("KIMI_CODING_API_KEY", "KIMI_CN_API_KEY"),
                defaultBaseUrl = "https://api.moonshot.ai/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "kimi-coding",
                            label = "国际版 (moonshot.ai)",
                            baseUrl = "https://api.moonshot.ai/v1",
                            apiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                            apiKeyEnvVar = "KIMI_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "kimi-coding-cn",
                            label = "中国内地 (moonshot.cn)",
                            baseUrl = "https://api.moonshot.cn/v1",
                            apiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                            apiKeyEnvVar = "KIMI_CN_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "kimi-coding-plan",
                            label = "Coding Plan (sk-kimi- 自动路由)",
                            baseUrl = "https://api.kimi.com/coding",
                            apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                            apiKeyEnvVar = "KIMI_CODING_API_KEY",
                            regionCode = "global",
                            notes = "sk-kimi- 前缀密钥自动路由至此并使用 anthropic_messages。",
                        ),
                    ),
                notes = "sk-kimi- 密钥自动路由到 api.kimi.com/coding（anthropic_messages）；需 gzip 压缩并省略 temperature。",
            ),
            ProviderCatalogEntry(
                id = "minimax",
                displayName = "MiniMax",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("mini-max", "minimax-cn", "minimax-china", "minimax-oauth", "minimax-portal"),
                authMethods = listOf(ProviderAuthMethod.API_KEY, ProviderAuthMethod.OAUTH_DEVICE_CODE),
                primaryApiKeyEnvVar = "MINIMAX_API_KEY",
                aliasApiKeyEnvVars = listOf("MINIMAX_CN_API_KEY"),
                baseUrlEnvVar = "MINIMAX_BASE_URL",
                defaultBaseUrl = "https://api.minimax.io/anthropic",
                defaultApiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                discoveryKind = ProviderDiscoveryKind.ANTHROPIC_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "minimax",
                            label = "国际版 (api.minimax.io)",
                            baseUrl = "https://api.minimax.io/anthropic",
                            apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                            apiKeyEnvVar = "MINIMAX_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "minimax-cn",
                            label = "中国内地 (api.minimaxi.com)",
                            baseUrl = "https://api.minimaxi.com/anthropic",
                            apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                            apiKeyEnvVar = "MINIMAX_CN_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "minimax-oauth",
                            label = "MiniMax OAuth 账号",
                            baseUrl = "https://api.minimax.io/anthropic",
                            apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                            regionCode = "global",
                            notes = "支持国际/中国内地设备码 OAuth 授权。",
                        ),
                    ),
                notes = "使用 anthropic_messages 协议。",
            ),
            ProviderCatalogEntry(
                id = "ollama-cloud",
                displayName = "Ollama Cloud",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "OLLAMA_API_KEY",
                baseUrlEnvVar = "OLLAMA_BASE_URL",
                defaultBaseUrl = "https://ollama.com/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("OLLAMA_API_KEY", "Ollama Cloud API 密钥", required = true, secret = true),
                    ),
                notes = "官方内置云端 Ollama；本地 Ollama 请使用「本地 Ollama」自定义兼容模板。",
            ),
            ProviderCatalogEntry(
                id = "lmstudio",
                displayName = "LM Studio",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("lm-studio", "lm_studio"),
                authMethods = listOf(ProviderAuthMethod.KEYLESS_OR_OPTIONAL),
                primaryApiKeyEnvVar = "LM_API_KEY",
                baseUrlEnvVar = "LM_BASE_URL",
                defaultBaseUrl = "http://127.0.0.1:1234/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.LM_STUDIO_NATIVE,
                quotaSupport = ProviderQuotaSupport.NONE,
                isLocalDefault = true,
                setupFields =
                    listOf(
                        ProviderSetupField(
                            "LM_BASE_URL",
                            "LM Studio 地址",
                            "http://127.0.0.1:1234/v1",
                            required = true,
                            defaultValue = "http://127.0.0.1:1234/v1",
                        ),
                        ProviderSetupField("LM_API_KEY", "API 密钥（可选，免密可留空）", secret = true),
                    ),
                notes = "通过原生 GET /api/v1/models 发现模型，支持 POST /api/v1/models/load 按需加载。",
            ),
            ProviderCatalogEntry(
                id = "llamacpp",
                displayName = "llama.cpp 托管本地引擎",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("llama.cpp", "llama-cpp"),
                authMethods = listOf(ProviderAuthMethod.KEYLESS_OR_OPTIONAL),
                defaultBaseUrl = "http://127.0.0.1:8080/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.LOCAL_MANAGED_LLAMACPP,
                quotaSupport = ProviderQuotaSupport.NONE,
                isLocalDefault = true,
                notes = "Hermes 托管的本地 GGUF 推理服务，通过 /api/local-models/* 管理。",
            ),
            ProviderCatalogEntry(
                id = "opencode-go",
                displayName = "OpenCode Go",
                tier = ProviderTier.T1_OFFICIAL_BUILTIN,
                aliases = listOf("opencode", "opencode-zen"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "OPENCODE_API_KEY",
                defaultBaseUrl = "https://opencode.ai/zen/go/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.SUPPORTED,
                quotaEndpointNote = "GET https://opencode.ai/zen/go/v1/usage",
            ),
            ProviderCatalogEntry(
                id = "groq",
                displayName = "Groq",
                tier = ProviderTier.T3_MODELS_DEV_CATALOG,
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "GROQ_API_KEY",
                defaultBaseUrl = "https://api.groq.com/openai/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("GROQ_API_KEY", "Groq API 密钥", "gsk_...", required = true, secret = true),
                        ProviderSetupField(
                            "base_url",
                            "OpenAI 兼容地址",
                            "https://api.groq.com/openai/v1",
                            required = true,
                            defaultValue = "https://api.groq.com/openai/v1",
                            hint = "models.dev 元数据中 api 字段为空，因此显式预填官方 OpenAI 兼容地址。",
                        ),
                    ),
                notes = "非 v1.0.8 内置 LLM 插件，经 models.dev 目录或显式 OpenAI 兼容端点接入。",
            ),
            ProviderCatalogEntry(
                id = "mistral",
                displayName = "Mistral AI",
                tier = ProviderTier.T3_MODELS_DEV_CATALOG,
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "MISTRAL_API_KEY",
                defaultBaseUrl = "https://api.mistral.ai/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("MISTRAL_API_KEY", "Mistral API 密钥", required = true, secret = true),
                        ProviderSetupField(
                            "base_url",
                            "OpenAI 兼容地址",
                            "https://api.mistral.ai/v1",
                            required = true,
                            defaultValue = "https://api.mistral.ai/v1",
                        ),
                    ),
                notes = "语音 STT/TTS 已内置；对话 LLM 通过 models.dev 目录或 OpenAI 兼容端点接入。",
            ),
            ProviderCatalogEntry(
                id = "togetherai",
                displayName = "Together AI",
                tier = ProviderTier.T3_MODELS_DEV_CATALOG,
                aliases = listOf("together"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "TOGETHER_API_KEY",
                defaultBaseUrl = "https://api.together.xyz/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                setupFields =
                    listOf(
                        ProviderSetupField("TOGETHER_API_KEY", "Together API 密钥", required = true, secret = true),
                        ProviderSetupField(
                            "base_url",
                            "OpenAI 兼容地址",
                            "https://api.together.xyz/v1",
                            required = true,
                            defaultValue = "https://api.together.xyz/v1",
                        ),
                    ),
                notes = "非 v1.0.8 内置插件，通过 models.dev 目录或显式 OpenAI 兼容端点接入。",
            ),
            ProviderCatalogEntry(
                id = "siliconflow",
                displayName = "硅基流动 (SiliconFlow)",
                tier = ProviderTier.T3_MODELS_DEV_CATALOG,
                aliases = listOf("siliconflow-cn"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "SILICONFLOW_API_KEY",
                aliasApiKeyEnvVars = listOf("SILICONFLOW_CN_API_KEY"),
                defaultBaseUrl = "https://api.siliconflow.com/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "siliconflow",
                            label = "国际版 (siliconflow.com)",
                            baseUrl = "https://api.siliconflow.com/v1",
                            apiKeyEnvVar = "SILICONFLOW_API_KEY",
                            regionCode = "global",
                        ),
                        ProviderRegionVariant(
                            id = "siliconflow-cn",
                            label = "中国内地 (siliconflow.cn)",
                            baseUrl = "https://api.siliconflow.cn/v1",
                            apiKeyEnvVar = "SILICONFLOW_CN_API_KEY",
                            regionCode = "cn",
                        ),
                    ),
                notes = "通过 models.dev 目录或自定义兼容端点接入，支持国际与中国内地双区。",
            ),
            ProviderCatalogEntry(
                id = "volcengine",
                displayName = "火山引擎 (方舟 Ark / BytePlus)",
                tier = ProviderTier.T3_MODELS_DEV_CATALOG,
                aliases = listOf("ark", "doubao", "volcengine-coding-plan", "byteplus"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "ARK_API_KEY",
                aliasApiKeyEnvVars = listOf("ARK_CODING_PLAN_API_KEY", "BYTEPLUS_API_KEY"),
                defaultBaseUrl = "https://ark.cn-beijing.volces.com/api/v3",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.MODELS_DEV_CATALOG,
                quotaSupport = ProviderQuotaSupport.NONE,
                regions =
                    listOf(
                        ProviderRegionVariant(
                            id = "volcengine",
                            label = "中国内地 · 火山方舟 Ark",
                            baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
                            apiKeyEnvVar = "ARK_API_KEY",
                            regionCode = "cn",
                            notes = "接入点 ID（如 ep-xxxx）常需手动填入模型名。",
                        ),
                        ProviderRegionVariant(
                            id = "volcengine-coding-plan",
                            label = "中国内地 · Coding Plan",
                            baseUrl = "https://ark.cn-beijing.volces.com/api/coding/v3",
                            apiKeyEnvVar = "ARK_CODING_PLAN_API_KEY",
                            regionCode = "cn",
                        ),
                        ProviderRegionVariant(
                            id = "byteplus",
                            label = "国际版 · BytePlus",
                            baseUrl = "https://ark.ap-southeast.bytepluses.com/api/v3",
                            apiKeyEnvVar = "BYTEPLUS_API_KEY",
                            regionCode = "global",
                        ),
                    ),
                notes = "通过 models.dev 目录或自定义端点接入；若使用推理接入点，请在模型字段输入 ep-... ID。",
            ),
            ProviderCatalogEntry(
                id = "baidu-qianfan",
                displayName = "百度智能云千帆 (兼容模板)",
                tier = ProviderTier.T4_CUSTOM_COMPATIBLE,
                aliases = listOf("qianfan", "baidu"),
                authMethods = listOf(ProviderAuthMethod.API_KEY),
                defaultBaseUrl = "https://qianfan.baidubce.com/v2",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                supportsApiModeSelection = true,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                storedAsCustomTemplate = true,
                setupFields =
                    listOf(
                        ProviderSetupField(
                            "base_url",
                            "千帆 OpenAI 兼容地址",
                            "https://qianfan.baidubce.com/v2",
                            required = true,
                            defaultValue = "https://qianfan.baidubce.com/v2",
                        ),
                        ProviderSetupField("api_key", "千帆 API 密钥", "bce-v3/...", required = true, secret = true),
                        ProviderSetupField(
                            "model",
                            "显式模型名（建议手动指定）",
                            "ernie-4.5-turbo-128k",
                            required = true,
                            hint = "千帆 /models 可能返回 100+ 模型但账号仅开通其中 2-3 个，建议显式填写模型白名单。",
                        ),
                    ),
                notes = "非上游内置插件或 models.dev 条目；保存为 providers.<id> 自定义 OpenAI 兼容端点。",
            ),
            ProviderCatalogEntry(
                id = "ollama-local",
                displayName = "本地 Ollama (兼容模板)",
                tier = ProviderTier.T4_CUSTOM_COMPATIBLE,
                aliases = listOf("ollama"),
                authMethods = listOf(ProviderAuthMethod.KEYLESS_OR_OPTIONAL),
                baseUrlEnvVar = "OLLAMA_HOST",
                defaultBaseUrl = "http://localhost:11434/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                discoveryKind = ProviderDiscoveryKind.OLLAMA_TAGS,
                quotaSupport = ProviderQuotaSupport.NONE,
                isLocalDefault = true,
                storedAsCustomTemplate = true,
                setupFields =
                    listOf(
                        ProviderSetupField(
                            "base_url",
                            "本地 Ollama 地址",
                            "http://localhost:11434/v1",
                            required = true,
                            defaultValue = "http://localhost:11434/v1",
                            hint = "自动使用原生 GET {root}/api/tags 发现本地模型，并通过 POST {root}/api/show 检测思考能力。",
                        ),
                        ProviderSetupField("api_key", "Bearer 令牌（可选，本地默认留空）", secret = true),
                    ),
                notes = "上游中本地 ollama 为 custom 别名（区别于 T1 官方内置 ollama-cloud），通过自定义兼容端点管理。",
            ),
            ProviderCatalogEntry(
                id = "self-hosted",
                displayName = "自托管推理服务 (vLLM / SGLang / Local)",
                tier = ProviderTier.T4_CUSTOM_COMPATIBLE,
                aliases = listOf("vllm", "sglang", "local"),
                authMethods = listOf(ProviderAuthMethod.KEYLESS_OR_OPTIONAL),
                defaultBaseUrl = "http://127.0.0.1:8000/v1",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                supportsApiModeSelection = true,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                isLocalDefault = true,
                storedAsCustomTemplate = true,
                setupFields =
                    listOf(
                        ProviderSetupField("base_url", "服务地址", "http://host:8000/v1", required = true),
                        ProviderSetupField("model", "模型 ID", required = true),
                        ProviderSetupField("api_key", "API 密钥（可选）", secret = true),
                        ProviderSetupField(
                            "api_mode",
                            "接口协议",
                            defaultValue = Provider.API_MODE_CHAT_COMPLETIONS,
                            options = CUSTOM_API_MODES,
                        ),
                        ProviderSetupField("context_length", "上下文长度覆盖（可选）", "131072"),
                    ),
                notes = "自定义兼容端点，支持自定义协议与上下文窗口覆盖。",
            ),
            ProviderCatalogEntry(
                id = "custom",
                displayName = "自定义 OpenAI / Anthropic 兼容端点",
                tier = ProviderTier.T4_CUSTOM_COMPATIBLE,
                aliases = listOf("openai-compatible", "anthropic-compatible"),
                authMethods = listOf(ProviderAuthMethod.KEYLESS_OR_OPTIONAL, ProviderAuthMethod.API_KEY),
                primaryApiKeyEnvVar = "CUSTOM_API_KEY",
                defaultBaseUrl = "",
                defaultApiMode = Provider.API_MODE_CHAT_COMPLETIONS,
                supportsApiModeSelection = true,
                discoveryKind = ProviderDiscoveryKind.OPENAI_MODELS,
                quotaSupport = ProviderQuotaSupport.NONE,
                storedAsCustomTemplate = true,
                setupFields =
                    listOf(
                        ProviderSetupField("name", "显示名称", "我的私有网关", required = true),
                        ProviderSetupField("base_url", "接口地址 (Base URL)", "https://api.example.com/v1", required = true),
                        ProviderSetupField("model", "默认模型 ID", required = true),
                        ProviderSetupField("api_key", "API 密钥（可选）", secret = true),
                        ProviderSetupField(
                            "api_mode",
                            "接口协议 (api_mode)",
                            defaultValue = Provider.API_MODE_CHAT_COMPLETIONS,
                            options = CUSTOM_API_MODES,
                            hint = "URL 以 /anthropic 结尾时自动检测为 anthropic_messages。",
                        ),
                        ProviderSetupField("context_length", "上下文长度覆盖（留空自动）", "128000"),
                    ),
                notes = "支持 chat_completions、anthropic_messages、codex_responses 三种协议。",
            ),
        )

    fun byId(idOrAlias: String): ProviderCatalogEntry? {
        val needle = idOrAlias.trim().lowercase()
        if (needle.isEmpty()) return null
        return entries.firstOrNull { entry ->
            entry.id.equals(needle, ignoreCase = true) ||
                entry.aliases.any { it.equals(needle, ignoreCase = true) } ||
                entry.regions.any { it.id.equals(needle, ignoreCase = true) }
        }
    }

    fun byTier(tier: ProviderTier): List<ProviderCatalogEntry> = entries.filter { it.tier == tier }

    fun search(
        query: String,
        tier: ProviderTier? = null,
    ): List<ProviderCatalogEntry> {
        val q = query.trim().lowercase()
        return entries.filter { entry ->
            val tierOk = tier == null || entry.tier == tier
            if (!tierOk) return@filter false
            if (q.isEmpty()) return@filter true
            entry.id.lowercase().contains(q) ||
                entry.displayName.lowercase().contains(q) ||
                entry.aliases.any { it.lowercase().contains(q) } ||
                entry.notes.lowercase().contains(q) ||
                entry.regions.any { it.label.lowercase().contains(q) || it.id.lowercase().contains(q) }
        }
    }

    fun hasOfficialQuotaApi(providerId: String): Boolean =
        providerId.trim().lowercase() in QUOTA_SUPPORTED_PROVIDERS

    /** Dynamic Google Cloud Vertex AI OpenAI-compatible endpoint builder. */
    fun buildVertexOpenAiEndpoint(
        projectId: String,
        region: String = "global",
    ): String {
        val cleanProject = projectId.trim()
        require(cleanProject.isNotEmpty() && cleanProject.none { it.isWhitespace() || it == '/' }) {
            "请填写有效的 Vertex Project ID"
        }
        val cleanRegion = region.trim().lowercase().ifEmpty { "global" }
        require(cleanRegion.none { it.isWhitespace() || it == '/' }) { "请填写有效的 Vertex Region" }
        val host =
            if (cleanRegion == "global") {
                "aiplatform.googleapis.com"
            } else {
                "$cleanRegion-aiplatform.googleapis.com"
            }
        return "https://$host/v1beta1/projects/$cleanProject/locations/$cleanRegion/endpoints/openapi"
    }

    /** Dynamic AWS Bedrock endpoint builder (native Bedrock Runtime vs Mantle API-key mode). */
    fun buildBedrockEndpoint(
        region: String = "us-east-1",
        apiKeyMode: Boolean = false,
    ): String {
        val cleanRegion = region.trim().lowercase().ifEmpty { "us-east-1" }
        require(cleanRegion.matches(Regex("[a-z0-9-]+"))) { "请填写有效的 AWS Region" }
        return if (apiKeyMode) {
            "https://bedrock-mantle.$cleanRegion.api.aws/openai/v1"
        } else {
            "https://bedrock-runtime.$cleanRegion.amazonaws.com"
        }
    }

    /** Auto-detects Azure Foundry wire transport (`azure_detect.py` contract). */
    fun resolveAzureApiMode(
        baseUrl: String,
        modelHint: String = "",
    ): String {
        val cleanUrl = baseUrl.trim().trimEnd('/').lowercase()
        val cleanModel = modelHint.trim().lowercase()
        return when {
            cleanUrl.endsWith("/anthropic") || "/anthropic/" in cleanUrl -> Provider.API_MODE_ANTHROPIC_MESSAGES
            "codex" in cleanModel ||
                cleanModel.startsWith("gpt-5") ||
                Regex("(^|/)o[134]($|[-.])").containsMatchIn(cleanModel) -> Provider.API_MODE_CODEX_RESPONSES
            else -> Provider.API_MODE_CHAT_COMPLETIONS
        }
    }

    /** Resolves Kimi/Moonshot route, honoring `sk-kimi-` automatic coding-plan routing. */
    fun resolveKimiConfiguration(
        apiKey: String,
        chinaRegion: Boolean,
    ): KimiResolvedRoute {
        val (base, mode) = ProviderModels.resolveKimiRoute(apiKey, chinaRegion)
        val discoveryPath =
            if (mode == Provider.API_MODE_ANTHROPIC_MESSAGES) {
                "$base/v1/models"
            } else {
                "$base/models"
            }
        return KimiResolvedRoute(
            baseUrl = base,
            apiMode = mode,
            modelDiscoveryPath = discoveryPath,
            requiredHeaders = mapOf("Accept-Encoding" to "gzip"),
            omitTemperature = true,
        )
    }
}
