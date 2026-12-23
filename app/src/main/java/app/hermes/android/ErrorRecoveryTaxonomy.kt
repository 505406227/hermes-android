package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.SSLException
import kotlin.math.ceil

/**
 * Exhaustive Section H error taxonomy distinguishing all 15 failure domains so recovery UI never
 * collapses unrelated failures into generic "retry" banners.
 */
internal enum class ErrorRecoveryCategory(
    val labelZh: String,
    val labelEn: String,
) {
    MODEL("模型错误", "Model"),
    PROVIDER("提供商异常", "Provider"),
    ENDPOINT("Endpoint 配置异常", "Endpoint"),
    AUTH("认证失败", "Auth"),
    ACCOUNT("账号异常", "Account"),
    BILLING_PAYMENT("账单与支付异常", "Billing / Payment"),
    QUOTA("额度已耗尽", "Quota"),
    RATE_LIMIT("请求频率受限", "Rate Limit"),
    NETWORK("网络连接异常", "Network"),
    STREAM("流式连接中断", "Stream"),
    GATEWAY("Gateway 服务异常", "Gateway"),
    LOCAL_RUNTIME("本地运行时异常", "Local Runtime"),
    DISK("磁盘或存储异常", "Disk / Storage"),
    TOOL("工具执行失败", "Tool"),
    PERMISSION("权限不足或已撤权", "Permission"),
}

internal enum class ErrorAttributionSource(
    val labelZh: String,
) {
    MODEL_API("模型服务"),
    PROVIDER_SERVICE("模型提供商"),
    ENDPOINT_CONFIG("自定义 Endpoint"),
    ACCOUNT_OR_BILLING("账号与账单"),
    HERMES_GATEWAY("Hermes Gateway"),
    LOCAL_ANDROID_RUNTIME("手机本地运行时"),
    ANDROID_DEVICE_STORAGE("设备存储"),
    ANDROID_OS_PERMISSION("Android 系统权限"),
    MOBILE_CONNECTOR("手机连接器授权"),
    TOOL_OR_MCP("工具 / MCP"),
    NETWORK_TRANSPORT("网络传输"),
    UNKNOWN("未知来源"),
}

internal enum class ErrorDeliveryState {
    /** Confirmed rejected locally or before server admission; zero server side effects. */
    NOT_SENT,

    /** Confirmed failed upstream before any tool/write execution occurred. */
    CONFIRMED_FAILED_NO_SIDE_EFFECTS,

    /** Delivery or admission receipt was lost; server may already have accepted the turn. */
    MAYBE_ACCEPTED,

    /** Partial reply tokens or one or more tool actions already ran before failure. */
    PARTIAL_OUTPUT_OR_TOOLS_RAN,
}

@Immutable
internal data class ErrorPartialExecutionState(
    val deliveryState: ErrorDeliveryState = ErrorDeliveryState.CONFIRMED_FAILED_NO_SIDE_EFFECTS,
    val draftPreserved: Boolean = true,
    val hasPartialOutput: Boolean = false,
    val executedToolCount: Int = 0,
    val hasNonIdempotentSideEffects: Boolean = false,
) {
    val hasPossibleSideEffects: Boolean
        get() =
            deliveryState == ErrorDeliveryState.MAYBE_ACCEPTED ||
                deliveryState == ErrorDeliveryState.PARTIAL_OUTPUT_OR_TOOLS_RAN ||
                hasPartialOutput ||
                executedToolCount > 0 ||
                hasNonIdempotentSideEffects
}

@Immutable
internal data class ErrorAttribution(
    val sourceKind: ErrorAttributionSource,
    val serverOrigin: String? = null,
    val accountId: String? = null,
    val botProfile: String? = null,
    val sessionId: String? = null,
    val providerSlug: String? = null,
    val modelId: String? = null,
    val toolName: String? = null,
    val endpointHost: String? = null,
    val requestId: String? = null,
) {
    fun summaryLabel(): String =
        buildList {
            add(sourceKind.labelZh)
            providerSlug?.takeIf(String::isNotBlank)?.let { add("提供商 $it") }
            modelId?.takeIf(String::isNotBlank)?.let { add("模型 ${shortModelDisplayName(it)}") }
            toolName?.takeIf(String::isNotBlank)?.let { add("工具 $it") }
            endpointHost?.takeIf(String::isNotBlank)?.let { add(it) }
        }.joinToString(" · ")
}

internal enum class RetryAfterSource {
    ERROR_SURFACE_RESETS_AT,
    ERROR_SURFACE_RETRY_AFTER,
    HTTP_RETRY_AFTER_DELTA,
    HTTP_RETRY_AFTER_DATE,
    RATE_LIMIT_RESET_HEADER,
    QUOTA_WINDOW_RESET,
    EXPLICIT_TYPED,
}

@Immutable
internal data class CredibleRetryAfter(
    val retryAtEpochMs: Long,
    val observedAtEpochMs: Long,
    val source: RetryAfterSource,
    val autoRetryEligible: Boolean,
) {
    fun remainingMs(nowMs: Long): Long = (retryAtEpochMs - nowMs).coerceAtLeast(0L)
}

internal enum class RetryDisposition {
    /** Safe for user-initiated manual retry right now (transient failure, zero applied side effects). */
    MANUAL_RETRY_SAFE,

    /** Rate-limited / quota window with credible recovery time and zero side effects; can arm auto-retry once. */
    RETRY_AFTER_ELIGIBLE,

    /** Uncertain delivery or partial tool/stream execution; user must inspect before any manual resend. */
    INSPECT_BEFORE_RETRY,

    /** Deterministic config/auth/billing/permission/disk/model error; blind retry is useless and suppressed. */
    DO_NOT_RETRY_BLINDLY,
}

@Immutable
internal data class ErrorRetryPolicy(
    val disposition: RetryDisposition,
    val allowBlindManualRetry: Boolean,
    val canArmAutoRetry: Boolean,
    val autoResendOnScreenReturn: Boolean = false,
    val suppressionReason: String? = null,
)

internal enum class ErrorRecoveryActionKind(
    val labelZh: String,
    val labelEn: String,
    val icon: AppIconName,
) {
    RETRY_IN_PLACE("原地重试", "Retry", AppIconName.Refresh),
    ARM_RETRY_AFTER("恢复后重试一次", "Retry once after recovery", AppIconName.Cron),
    CANCEL_ARMED_RETRY("取消自动重试", "Cancel auto-retry", AppIconName.Close),
    SWITCH_MODEL("切换模型", "Switch Model", AppIconName.Sparkle),
    SWITCH_PROVIDER("切换提供商", "Switch Provider", AppIconName.Cloud),
    RELOGIN("重新登录 / 更新凭据", "Relogin", AppIconName.Shield),
    OPEN_PLAN_AND_QUOTA("查看套餐与额度", "Plan & Quota", AppIconName.Analytics),
    RECONNECT("刷新连接 / 重连", "Reconnect", AppIconName.Server),
    OPEN_LOGS("查看日志", "Open Logs", AppIconName.Source),
    RUN_DOCTOR("运行诊断 Doctor", "Run Doctor", AppIconName.Help),
    RECOVER_DRAFT("恢复草稿", "Recover Draft", AppIconName.Edit),
    INSPECT_PARTIAL_RESULTS("核对部分结果", "Inspect Partial Results", AppIconName.Search),
    COMPACT_CONTEXT("压缩上下文", "Compact Context", AppIconName.Archive),
    OPEN_ENDPOINT_SETTINGS("检查 Endpoint 配置", "Check Endpoint", AppIconName.Settings),
    RESTART_LOCAL_RUNTIME("重启本地运行时", "Restart Local Runtime", AppIconName.Refresh),
    FREE_STORAGE("清理存储空间", "Check Storage", AppIconName.Library),
    OPEN_PERMISSIONS_OR_GRANTS("检查权限与授权", "Check Permissions", AppIconName.Shield),
    START_NEW_CHAT("新建对话", "New Chat", AppIconName.NewChat),
}

@Immutable
internal data class ErrorRecoveryAction(
    val kind: ErrorRecoveryActionKind,
    val primary: Boolean = false,
    val labelOverride: String? = null,
    val detailHint: String? = null,
) {
    val label: String
        get() = labelOverride ?: kind.labelZh
}

@Immutable
internal data class StructuredErrorReport(
    val category: ErrorRecoveryCategory,
    val title: String,
    val cause: String,
    val attribution: ErrorAttribution,
    val partialState: ErrorPartialExecutionState,
    val retryPolicy: ErrorRetryPolicy,
    val retryAfter: CredibleRetryAfter? = null,
    val actions: List<ErrorRecoveryAction>,
    val httpStatus: Int? = null,
    val errorLayer: String? = null,
    val errorCode: String? = null,
    val technicalSummary: String? = null,
    val occurredAtMs: Long = System.currentTimeMillis(),
    val interruptedDuringModelWait: Boolean = false,
) {
    val primaryAction: ErrorRecoveryAction?
        get() = actions.firstOrNull { it.primary } ?: actions.firstOrNull()

    fun hasAction(kind: ErrorRecoveryActionKind): Boolean = actions.any { it.kind == kind }
}

/**
 * Unified input bag for classifying exceptions, gateway JSON error surfaces, HTTP status/headers,
 * tool failures, local runtime issues, and provider quota snapshots.
 */
internal data class ErrorSignal(
    val throwable: Throwable? = null,
    val errorSurfaceJson: JSONObject? = null,
    val httpStatus: Int? = null,
    val headers: Map<String, String> = emptyMap(),
    val errorLayer: String? = null,
    val errorCode: String? = null,
    val rawMessage: String? = null,
    val providerQuota: ProviderQuota? = null,
    val explicitRetryAfterEpochMs: Long? = null,
    val explicitRetryAfterDurationMs: Long? = null,
    val isLocalRuntime: Boolean = false,
    val isStreamingPhase: Boolean = false,
    val isCustomEndpoint: Boolean = false,
    val toolName: String? = null,
    val providerSlug: String? = null,
    val modelId: String? = null,
    val endpointHost: String? = null,
    val serverOrigin: String? = null,
    val accountId: String? = null,
    val botProfile: String? = null,
    val sessionId: String? = null,
    val requestId: String? = null,
    val partialState: ErrorPartialExecutionState? = null,
    val nowMs: Long = System.currentTimeMillis(),
)

/**
 * Classifies raw failures into [StructuredErrorReport] with concrete cause, source attribution,
 * credible `retryAfter` extraction, side-effect guards, and contextual recovery actions.
 */
internal object ErrorRecoveryClassifier {
    internal const val MAX_DISPLAY_RETRY_AFTER_MS = 366L * 86_400_000L
    internal const val MAX_AUTO_RETRY_HORIZON_MS = 7L * 86_400_000L

    private val AUTH_HEADER_PATTERN = Regex("""(?i)\b(bearer|basic)(\s+)[A-Za-z0-9\-._~+/]+=*""")
    private val QUOTED_OR_PLAIN_SECRET_PATTERN =
        Regex(
            "(?i)([\"']?(?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|" +
                "password|passwd|cookie|authorization)[\"']?\\s*[:=]\\s*)" +
                "(?:\"[^\"]*\"|'[^']*'|[^\\s,;'\"}]+)",
        )
    private val URL_USERINFO_PATTERN = Regex("""(://)([^/\s:@]+:[^/\s@]+)(@)""")
    private val URL_QUERY_SECRET_PATTERN =
        Regex("""(?i)([?&](?:api[_-]?key|key|token|access_token|secret|auth|password)=)[^&\s#]+""")
    private val RAW_KEY_PATTERNS =
        listOf(
            Regex("""\bsk-(?:live-|test-|proj-)?[A-Za-z0-9_\-]{12,}\b"""),
            Regex("""\bsk_(?:live|test)_[A-Za-z0-9_\-]{8,}\b"""),
            Regex("""\bgh[pousr]_[A-Za-z0-9]{16,}\b"""),
            Regex("""\bAIza[A-Za-z0-9_\-]{20,}\b"""),
        )

    private val FULL_DURATION_REGEX =
        Regex("""^(?:\d+(?:\.\d+)?\s*(?:ms|s|m|h|d)\s*)+$""", RegexOption.IGNORE_CASE)
    private val DURATION_PART_REGEX =
        Regex("""(\d+(?:\.\d+)?)\s*(ms|s|m|h|d)""", RegexOption.IGNORE_CASE)

    fun sanitizeErrorDetail(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        var sanitized = AUTH_HEADER_PATTERN.replace(trimmed) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]" }
        sanitized =
            QUOTED_OR_PLAIN_SECRET_PATTERN.replace(sanitized) { match ->
                val prefix = match.groupValues[1]
                val value = match.value.removePrefix(prefix)
                if (value.startsWith("\"") && value.endsWith("\"")) {
                    "$prefix\"[REDACTED]\""
                } else if (value.startsWith("'") && value.endsWith("'")) {
                    "$prefix'[REDACTED]'"
                } else {
                    "$prefix[REDACTED]"
                }
            }
        sanitized = URL_USERINFO_PATTERN.replace(sanitized) { "${it.groupValues[1]}[REDACTED]${it.groupValues[3]}" }
        sanitized = URL_QUERY_SECRET_PATTERN.replace(sanitized) { "${it.groupValues[1]}[REDACTED]" }
        for (pattern in RAW_KEY_PATTERNS) {
            sanitized = pattern.replace(sanitized, "[REDACTED]")
        }
        return sanitized.replace(Regex("""[\r\n]+"""), " ").take(240)
    }

    fun extractCredibleRetryAfter(
        signal: ErrorSignal,
        nowMs: Long = signal.nowMs,
    ): CredibleRetryAfter? {
        fun buildCredible(
            epochMs: Long,
            source: RetryAfterSource,
        ): CredibleRetryAfter? {
            if (epochMs <= nowMs) return null
            val delta = epochMs - nowMs
            if (delta > MAX_DISPLAY_RETRY_AFTER_MS) return null
            return CredibleRetryAfter(
                retryAtEpochMs = epochMs,
                observedAtEpochMs = nowMs,
                source = source,
                autoRetryEligible = delta <= MAX_AUTO_RETRY_HORIZON_MS,
            )
        }

        // 1. Explicit typed epoch / duration
        signal.explicitRetryAfterEpochMs?.let { epoch ->
            buildCredible(epoch, RetryAfterSource.EXPLICIT_TYPED)?.let { return it }
        }
        signal.explicitRetryAfterDurationMs?.takeIf { it > 0L }?.let { dur ->
            buildCredible(nowMs + dur, RetryAfterSource.EXPLICIT_TYPED)?.let { return it }
        }

        // 2. Gateway typed `error_surface` fields
        val surface =
            signal.errorSurfaceJson?.let { json ->
                json.optJSONObject("error_surface") ?: json
            }
        if (surface != null) {
            parseNumericOrIsoTimestamp(surface.opt("resets_at"), nowMs)?.let { epoch ->
                buildCredible(epoch, RetryAfterSource.ERROR_SURFACE_RESETS_AT)?.let { return it }
            }
            parseNumericOrIsoTimestamp(surface.opt("retry_at"), nowMs)?.let { epoch ->
                buildCredible(epoch, RetryAfterSource.ERROR_SURFACE_RETRY_AFTER)?.let { return it }
            }
            val retryAfterMs = (surface.opt("retry_after_ms") as? Number)?.toDouble()
            if (retryAfterMs != null && retryAfterMs.isFinite() && retryAfterMs > 0.0) {
                buildCredible(nowMs + ceil(retryAfterMs).toLong(), RetryAfterSource.ERROR_SURFACE_RETRY_AFTER)
                    ?.let { return it }
            }
            val retryAfterSec =
                (surface.opt("retry_after_seconds") as? Number)?.toDouble()
                    ?: (surface.opt("retry_after") as? Number)?.toDouble()
            if (retryAfterSec != null && retryAfterSec.isFinite() && retryAfterSec > 0.0) {
                buildCredible(
                    nowMs + ceil(retryAfterSec * 1_000.0).toLong(),
                    RetryAfterSource.ERROR_SURFACE_RETRY_AFTER,
                )?.let { return it }
            }
        }

        // 3. Standard HTTP headers
        if (signal.headers.isNotEmpty()) {
            val lowerHeaders = signal.headers.entries.associate { it.key.lowercase(Locale.ROOT) to it.value.trim() }

            lowerHeaders["retry-after-ms"]?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { ms ->
                buildCredible(nowMs + ceil(ms).toLong(), RetryAfterSource.HTTP_RETRY_AFTER_DELTA)?.let { return it }
            }

            lowerHeaders["retry-after"]?.takeIf(String::isNotBlank)?.let { raw ->
                val sec = raw.toDoubleOrNull()
                if (sec != null && sec.isFinite() && sec > 0.0) {
                    buildCredible(nowMs + ceil(sec * 1_000.0).toLong(), RetryAfterSource.HTTP_RETRY_AFTER_DELTA)
                        ?.let { return it }
                } else {
                    parseHttpDateEpochMs(raw)?.let { epoch ->
                        buildCredible(epoch, RetryAfterSource.HTTP_RETRY_AFTER_DATE)?.let { return it }
                    }
                }
            }

            val resetHeaderKeys =
                listOf(
                    "anthropic-ratelimit-requests-reset",
                    "anthropic-ratelimit-tokens-reset",
                    "x-ratelimit-reset-requests",
                    "x-ratelimit-reset-tokens",
                    "x-ratelimit-reset",
                )
            for (key in resetHeaderKeys) {
                val value = lowerHeaders[key]?.takeIf(String::isNotBlank) ?: continue
                parseDurationOrTimestampHeader(value, nowMs)?.let { epoch ->
                    buildCredible(epoch, RetryAfterSource.RATE_LIMIT_RESET_HEADER)?.let { return it }
                }
            }
        }

        // 4. ProviderQuota snapshot
        signal.providerQuota?.let { quota ->
            val candidates =
                buildList {
                    quota.last?.retry?.let(::add)
                    quota.accounts
                        .filter { it.state == "limited" }
                        .mapNotNull { it.reset }
                        .let(::addAll)
                    quota.windows
                        .filter { it.used >= 99.9 }
                        .mapNotNull { it.reset }
                        .let(::addAll)
                }.filter { it > nowMs }
            candidates.minOrNull()?.let { earliest ->
                buildCredible(earliest, RetryAfterSource.QUOTA_WINDOW_RESET)?.let { return it }
            }
        }

        return null
    }

    fun classify(signal: ErrorSignal): StructuredErrorReport {
        val surface =
            signal.errorSurfaceJson?.let { json ->
                json.optJSONObject("error_surface") ?: json
            }
        val layer =
            (signal.errorLayer ?: surface?.opt("layer") as? String)
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf(String::isNotEmpty)
        val code =
            (signal.errorCode ?: surface?.opt("code") as? String)
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf(String::isNotEmpty)
        val throwable = signal.throwable
        val apiException = throwable as? ApiException
        val rpcException = throwable as? NativeGatewayRpcException
        val httpStatus = signal.httpStatus ?: apiException?.httpCode?.takeIf { it > 0 }
        val rawDetail =
            listOfNotNull(
                signal.rawMessage,
                surface?.opt("message") as? String,
                rpcException?.reason,
                throwable?.message,
            ).firstOrNull { it.isNotBlank() }
                .orEmpty()
        val detailLower = rawDetail.lowercase(Locale.ROOT)

        val observedPartialState =
            signal.partialState ?: inferPartialState(
                throwable = throwable,
                layer = layer,
                code = code,
                isStreamingPhase = signal.isStreamingPhase,
            )

        val classified =
            classifyCore(
                signal = signal,
                throwable = throwable,
                layer = layer,
                code = code,
                httpStatus = httpStatus,
                detailLower = detailLower,
            )

        // This upstream message identifies when the interruption happened, not what caused it.
        // Never infer a broken gateway, a model outage, or a safely repeatable request.
        val interrupted =
            providerWaitInterrupted(rawDetail) &&
                classified.category in setOf(ErrorRecoveryCategory.GATEWAY, ErrorRecoveryCategory.PROVIDER)
        val classification =
            if (interrupted) {
                CoreClassification(
                    category = ErrorRecoveryCategory.PROVIDER,
                    sourceKind = ErrorAttributionSource.MODEL_API,
                    title = "任务已中断",
                    cause = "中断前，Hermes 正在等待模型服务恢复。",
                    deterministicNonRetryable = false,
                )
            } else {
                classified
            }
        val inferredPartialState =
            if (interrupted && !observedPartialState.hasPossibleSideEffects) {
                observedPartialState.copy(deliveryState = ErrorDeliveryState.MAYBE_ACCEPTED)
            } else {
                observedPartialState
            }
        val retryAfter = if (interrupted) null else extractCredibleRetryAfter(signal, signal.nowMs)
        val policy =
            buildRetryPolicy(
                category = classification.category,
                code = code,
                deterministicNonRetryable = classification.deterministicNonRetryable,
                partialState = inferredPartialState,
                retryAfter = retryAfter,
            )

        val actions =
            buildRecoveryActions(
                category = classification.category,
                code = code,
                policy = policy,
                partialState = inferredPartialState,
                retryAfter = retryAfter,
            )

        val attribution =
            ErrorAttribution(
                sourceKind = classification.sourceKind,
                serverOrigin = signal.serverOrigin,
                accountId = signal.accountId,
                botProfile = signal.botProfile,
                sessionId = signal.sessionId,
                providerSlug = signal.providerSlug,
                modelId = signal.modelId,
                toolName = signal.toolName,
                endpointHost = signal.endpointHost,
                requestId = signal.requestId,
            )

        return StructuredErrorReport(
            category = classification.category,
            title = classification.title,
            cause = classification.cause,
            attribution = attribution,
            partialState = inferredPartialState,
            retryPolicy = policy,
            retryAfter = retryAfter,
            actions = actions,
            httpStatus = httpStatus,
            errorLayer = layer,
            errorCode = code,
            technicalSummary = sanitizeErrorDetail(rawDetail),
            occurredAtMs = signal.nowMs,
            interruptedDuringModelWait = interrupted,
        )
    }

    private data class CoreClassification(
        val category: ErrorRecoveryCategory,
        val sourceKind: ErrorAttributionSource,
        val title: String,
        val cause: String,
        val deterministicNonRetryable: Boolean,
    )

    private fun classifyCore(
        signal: ErrorSignal,
        throwable: Throwable?,
        layer: String?,
        code: String?,
        httpStatus: Int?,
        detailLower: String,
    ): CoreClassification {
        // 1. Explicit Disk / Storage errors
        if (layer == "disk" ||
            layer == "storage" ||
            code in setOf("disk_full", "enospc", "storage_full", "read_only_fs", "io_disk_error") ||
            "no space left" in detailLower ||
            "enospc" in detailLower ||
            "disk full" in detailLower ||
            "storage full" in detailLower ||
            "空间不足" in detailLower
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.DISK,
                sourceKind = ErrorAttributionSource.ANDROID_DEVICE_STORAGE,
                title = "设备或工作区存储空间不足",
                cause = "写入缓存、附件或备份时磁盘空间不足或文件系统不可写，直接重试不会成功。",
                deterministicNonRetryable = true,
            )
        }

        // 2. Explicit Permission / Revoked Grant errors (never hijack HTTP 401 or layer="auth")
        val isExplicitAuthSignal =
            layer == "auth" ||
                httpStatus == 401 ||
                throwable is NativeSignInException ||
                code in
                setOf(
                    "auth",
                    "auth_permanent",
                    "invalid_api_key",
                    "token_expired",
                    "launch_credentials_unavailable",
                )
        val isPermissionSubstring =
            !isExplicitAuthSignal &&
                (
                    "permission denied" in detailLower ||
                        "grant revoked" in detailLower ||
                        "撤权" in detailLower ||
                        "无权" in detailLower ||
                        ("revoked" in detailLower && "token" !in detailLower && "oauth" !in detailLower)
                )
        if (throwable is SecurityException ||
            throwable is MissingMobileBinding ||
            layer == "permission" ||
            code in setOf("permission_denied", "forbidden", "grant_revoked", "access_denied", "workspace_readonly") ||
            httpStatus == 403 ||
            isPermissionSubstring
        ) {
            val isConnector = throwable is MissingMobileBinding || code == "grant_revoked" || "撤权" in detailLower
            return CoreClassification(
                category = ErrorRecoveryCategory.PERMISSION,
                sourceKind =
                    if (isConnector) {
                        ErrorAttributionSource.MOBILE_CONNECTOR
                    } else if (throwable is SecurityException) {
                        ErrorAttributionSource.ANDROID_OS_PERMISSION
                    } else {
                        ErrorAttributionSource.HERMES_GATEWAY
                    },
                title = if (isConnector) "授权已撤销或不在许可范围" else "缺少所需权限",
                cause =
                    if (isConnector) {
                        "相关能力授权已撤销或当前范围未放行，已停止执行；重新检查并确认权限前不会自动重发。"
                    } else {
                        "当前账号、工作区或系统权限不允许该操作，请先核对权限配置。"
                    },
                deterministicNonRetryable = true,
            )
        }

        // 3. Explicit Tool / MCP errors
        if (layer == "tool" ||
            layer == "mcp" ||
            !signal.toolName.isNullOrBlank() ||
            code in setOf("tool_error", "tool_timeout", "tool_failed", "mcp_error", "mcp_unavailable")
        ) {
            val toolDesc = signal.toolName?.let { "工具「$it」" } ?: "工具或 MCP 服务"
            return CoreClassification(
                category = ErrorRecoveryCategory.TOOL,
                sourceKind = ErrorAttributionSource.TOOL_OR_MCP,
                title = "$toolDesc 执行失败",
                cause = "外部工具或 MCP 后端返回错误或超时；如果涉及写入操作，请先核对已执行结果再决定是否重试。",
                deterministicNonRetryable = code == "tool_invalid_args",
            )
        }

        // 4. Local Android Runtime errors
        if (layer == "runtime" ||
            layer == "local_runtime" ||
            code in setOf("local_runtime_unavailable", "agent_init_failed", "proot_crashed", "runtime_corrupt") ||
            (signal.isLocalRuntime && (throwable is ConnectException || httpStatus in setOf(502, 503)))
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.LOCAL_RUNTIME,
                sourceKind = ErrorAttributionSource.LOCAL_ANDROID_RUNTIME,
                title = "本机 Hermes 运行时未就绪",
                cause =
                    if (code == "agent_init_failed") {
                        "本机代理初始化失败，请检查模型配置或运行本地诊断。"
                    } else {
                        "手机内嵌网关或 Python 运行时已停止或无响应，请先重启本地运行时再继续。"
                    },
                deterministicNonRetryable = code == "runtime_corrupt",
            )
        }

        // 5. Auth errors
        if (layer == "auth" ||
            code in
            setOf(
                "auth",
                "auth_permanent",
                "invalid_api_key",
                "token_expired",
                "launch_credentials_unavailable",
            ) ||
            httpStatus == 401 ||
            throwable is NativeSignInException ||
            "invalid_api_key" in detailLower ||
            "unauthorized" in detailLower ||
            "authentication" in detailLower
        ) {
            val credentialChanged = code == "launch_credentials_unavailable"
            return CoreClassification(
                category = ErrorRecoveryCategory.AUTH,
                sourceKind = ErrorAttributionSource.ACCOUNT_OR_BILLING,
                title = if (credentialChanged) "模型凭据已变更" else "认证已失效或密钥无效",
                cause =
                    if (credentialChanged) {
                        "当前会话绑定的模型账号或密钥已变更，原会话无法直接续跑，请核对凭据或新建对话。"
                    } else {
                        "登录态已过期或 API Key 无效，直接重试不会通过认证，请重新登录或更新提供商密钥。"
                    },
                deterministicNonRetryable = true,
            )
        }

        // 6. Account errors
        if (layer == "account" ||
            code in
            setOf(
                "account_suspended",
                "account_locked",
                "account_mismatch",
                "account_unverified",
                "device_unpaired",
            ) ||
            "account suspended" in detailLower ||
            "account locked" in detailLower ||
            "账号已变更" in detailLower
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.ACCOUNT,
                sourceKind = ErrorAttributionSource.ACCOUNT_OR_BILLING,
                title = "账号状态异常或身份不匹配",
                cause = "当前账号可能被限制、未验证或已切换，请前往账号与套餐页核对身份状态。",
                deterministicNonRetryable = true,
            )
        }

        // 7. Billing / Payment errors
        if ((layer == "billing" && code !in setOf("usage_window", "free_plan_limit")) ||
            code in
            setOf(
                "billing",
                "billing_unverified",
                "payment_required",
                "insufficient_balance",
                "spend_cap_reached",
            ) ||
            httpStatus == 402 ||
            "payment required" in detailLower ||
            "insufficient_quota" in detailLower &&
            "billing" in detailLower ||
            "credit balance" in detailLower ||
            "账单" in detailLower ||
            "余额不足" in detailLower
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.BILLING_PAYMENT,
                sourceKind = ErrorAttributionSource.ACCOUNT_OR_BILLING,
                title = "账单未结清或账户余额不足",
                cause = "模型服务或托管套餐未确认有效支付方式、余额不足或已触发月度支出上限，直接重试将持续失败。",
                deterministicNonRetryable = true,
            )
        }

        // 8. Quota exhausted errors
        if (layer == "quota" ||
            code in
            setOf(
                "usage_window",
                "free_plan_limit",
                "quota_exceeded",
                "daily_quota_exceeded",
                "monthly_quota_exceeded",
            ) ||
            "quota exceeded" in detailLower ||
            "usage_window" in detailLower ||
            "free_plan_limit" in detailLower ||
            "额度已达上限" in detailLower
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.QUOTA,
                sourceKind = ErrorAttributionSource.ACCOUNT_OR_BILLING,
                title = "当前模型或套餐额度已用完",
                cause = "当前时间窗口或套餐额度已耗尽，可等待恢复时间后重试一次、切换其他模型/提供商，或查看套餐与额度。",
                deterministicNonRetryable = false,
            )
        }

        // 9. Rate-Limit errors
        if (layer == "rate_limit" ||
            code in setOf("rate_limit", "free_tier_rate_limited", "too_many_requests", "rpm_limit", "tpm_limit") ||
            httpStatus == 429 ||
            "rate_limit" in detailLower ||
            "rate limit" in detailLower ||
            "too many requests" in detailLower ||
            "限流" in detailLower
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.RATE_LIMIT,
                sourceKind = ErrorAttributionSource.PROVIDER_SERVICE,
                title = "请求过于频繁，已触发限流",
                cause = "模型提供商暂时限制了并发或速率；若有明确恢复时间，可预约恢复后自动重试一次，或切换其他模型。",
                deterministicNonRetryable = false,
            )
        }

        // 10. Model-specific errors (checked before generic endpoint/provider fallback so
        // gateway `layer="endpoint", code="model_not_found"` classifies accurately as MODEL)
        val isModelCode =
            code in
                setOf(
                    "model_not_found",
                    "context_overflow",
                    "content_policy_blocked",
                    "guardrail_blocked",
                    "reasoning_configuration",
                    "empty_response",
                    "invalid_response",
                    "truncated",
                    "unsupported_media",
                )
        if (layer == "model" ||
            isModelCode ||
            httpStatus in setOf(413, 422) ||
            "context_overflow" in detailLower ||
            "context length" in detailLower ||
            "model_not_found" in detailLower
        ) {
            val titleAndCause =
                when (code) {
                    "context_overflow" ->
                        "上下文超出当前模型上限" to "当前对话或附件过长，超过模型上下文窗口，请先压缩上下文或切换到更大窗口模型。"
                    "model_not_found" ->
                        "找不到所选模型" to "该模型已下线、未开通或名称无效，请切换到其他可用模型。"
                    "reasoning_configuration" ->
                        "当前推理档位不受此模型支持" to "该模型不支持所选思考强度或极速参数，请调整参数或切换模型。"
                    "content_policy_blocked", "guardrail_blocked" ->
                        "请求被模型内容策略拦截" to "模型安全策略拒绝了本次请求，调整输入或切换模型前盲目重试无效。"
                    "truncated" ->
                        "模型回答未完整生成" to "输出达到长度上限或提前截断，请先查看已生成的局部结果。"
                    else ->
                        "模型请求失败" to "当前模型无法处理本次请求，请检查模型选择、上下文长度或附件大小。"
                }
            val nonRetryable = code !in setOf("empty_response", "invalid_response")
            return CoreClassification(
                category = ErrorRecoveryCategory.MODEL,
                sourceKind = ErrorAttributionSource.MODEL_API,
                title = titleAndCause.first,
                cause = titleAndCause.second,
                deterministicNonRetryable = nonRetryable,
            )
        }

        // 11. Endpoint errors (SSL, bad custom URL, 404/405 endpoint path mismatch)
        val isNonEndpointCode =
            code in
                setOf(
                    "timeout",
                    "overloaded",
                    "server_error",
                    "free_tier_at_capacity",
                    "free_tier_outage",
                    "invalid_provider",
                    "provider_policy_blocked",
                    "data_policy_denied",
                    "region_blocked",
                )
        if ((layer == "endpoint" && !isNonEndpointCode) ||
            throwable is SSLException ||
            code in setOf("ssl_cert_verification", "invalid_endpoint", "endpoint_not_found", "method_not_allowed") ||
            (signal.isCustomEndpoint && httpStatus in setOf(404, 405, 410)) ||
            "ssl" in detailLower &&
            "cert" in detailLower ||
            "certificate" in detailLower
        ) {
            val isSsl = throwable is SSLException || code == "ssl_cert_verification" || "cert" in detailLower
            return CoreClassification(
                category = ErrorRecoveryCategory.ENDPOINT,
                sourceKind = ErrorAttributionSource.ENDPOINT_CONFIG,
                title = if (isSsl) "服务端证书校验失败" else "自定义 Endpoint 地址或路径无效",
                cause =
                    if (isSsl) {
                        "无法验证服务端 TLS 证书，连接已被安全拦截，请检查服务器证书或 Endpoint 地址。"
                    } else {
                        "请求的 API 地址、版本或兼容模式不被服务端接受，请核对 Endpoint 与 API Mode 设置。"
                    },
                deterministicNonRetryable = true,
            )
        }

        // 12. Stream errors
        if (layer == "streaming" ||
            layer == "stream" ||
            code in setOf("stream_drop", "stream_closed", "sse_disconnect", "ws_stream_drop") ||
            (signal.isStreamingPhase && throwable is IOException)
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.STREAM,
                sourceKind = ErrorAttributionSource.HERMES_GATEWAY,
                title = "流式回复连接已中断",
                cause = "接收流式回复期间连接断开，服务端可能仍在执行或已完成部分操作，请先刷新连接并核对结果。",
                deterministicNonRetryable = false,
            )
        }

        // 13. Provider-level errors
        if (layer == "provider" ||
            code in
            setOf(
                "invalid_provider",
                "provider_policy_blocked",
                "data_policy_denied",
                "region_blocked",
                "free_tier_at_capacity",
                "free_tier_outage",
                "overloaded",
                "server_error",
            ) ||
            "overloaded" in detailLower ||
            "provider" in detailLower &&
            httpStatus in 500..599
        ) {
            val nonRetryable =
                code in setOf("invalid_provider", "provider_policy_blocked", "data_policy_denied", "region_blocked")
            return CoreClassification(
                category = ErrorRecoveryCategory.PROVIDER,
                sourceKind = ErrorAttributionSource.PROVIDER_SERVICE,
                title = if (nonRetryable) "提供商策略或配置受限" else "模型提供商暂时不可用",
                cause =
                    if (nonRetryable) {
                        "当前提供商配置无效或拒绝了地区/数据策略，请切换提供商或检查设置。"
                    } else {
                        "上游模型提供商负载过高或短暂故障，可稍后重试或临时切换至其他可用提供商。"
                    },
                deterministicNonRetryable = nonRetryable,
            )
        }

        // 14. Gateway errors
        if (layer == "gateway" ||
            throwable is NativeGatewayRpcException ||
            throwable is NativeReconnectNeeded ||
            throwable is NativeTurnUnconfirmed ||
            throwable is DesktopDeliveryUnknown ||
            code in
            setOf(
                "session_busy",
                "workspace_unavailable",
                "gateway_connection",
                "host_error",
                "interpreter_shutdown",
                "loop_error",
            ) ||
            httpStatus in setOf(502, 503, 504)
        ) {
            val busy = code == "session_busy"
            return CoreClassification(
                category = ErrorRecoveryCategory.GATEWAY,
                sourceKind = ErrorAttributionSource.HERMES_GATEWAY,
                title = if (busy) "当前会话正在处理上一条回复" else "Gateway 连接或执行中断",
                cause =
                    if (busy) {
                        "请等待正在运行的回合结束，或使用队列/插话功能，避免重复提交。"
                    } else {
                        "Hermes Gateway 断开、重启或执行异常，部分操作可能已经送达，请先重连并核对会话状态。"
                    },
                deterministicNonRetryable = false,
            )
        }

        // 15. Network errors (and fallback)
        if (layer == "network" ||
            throwable is UnknownHostException ||
            throwable is ConnectException ||
            throwable is SocketTimeoutException ||
            throwable is SocketException ||
            throwable is IOException ||
            httpStatus == 408 ||
            "timeout" in detailLower ||
            "network" in detailLower ||
            "offline" in detailLower
        ) {
            return CoreClassification(
                category = ErrorRecoveryCategory.NETWORK,
                sourceKind = ErrorAttributionSource.NETWORK_TRANSPORT,
                title = "网络连接不可达或请求超时",
                cause = "手机网络中断、DNS 无法解析或连接超时，请检查网络状态后刷新连接。",
                deterministicNonRetryable = false,
            )
        }

        return CoreClassification(
            category = ErrorRecoveryCategory.GATEWAY,
            sourceKind = ErrorAttributionSource.UNKNOWN,
            title = "本次请求未能完成",
            cause = "服务返回未分类异常，请查看日志或运行诊断后再决定是否重试。",
            deterministicNonRetryable = false,
        )
    }

    private fun inferPartialState(
        throwable: Throwable?,
        layer: String?,
        code: String?,
        isStreamingPhase: Boolean,
    ): ErrorPartialExecutionState {
        val maybeAccepted =
            (throwable as? ApiException)?.maybeAccepted == true ||
                throwable is NativeTurnUnconfirmed ||
                throwable is DesktopDeliveryUnknown
        val partial =
            isStreamingPhase ||
                layer == "streaming" ||
                layer == "stream" ||
                code in
                setOf(
                    "stream_drop",
                    "truncated",
                    "gateway_connection",
                    "host_error",
                    "interpreter_shutdown",
                    "loop_error",
                )
        val delivery =
            when {
                partial -> ErrorDeliveryState.PARTIAL_OUTPUT_OR_TOOLS_RAN
                maybeAccepted -> ErrorDeliveryState.MAYBE_ACCEPTED
                else -> ErrorDeliveryState.CONFIRMED_FAILED_NO_SIDE_EFFECTS
            }
        return ErrorPartialExecutionState(
            deliveryState = delivery,
            draftPreserved = true,
            hasPartialOutput = partial,
        )
    }

    private fun buildRetryPolicy(
        category: ErrorRecoveryCategory,
        code: String?,
        deterministicNonRetryable: Boolean,
        partialState: ErrorPartialExecutionState,
        retryAfter: CredibleRetryAfter?,
    ): ErrorRetryPolicy {
        if (deterministicNonRetryable ||
            category in
            setOf(
                ErrorRecoveryCategory.AUTH,
                ErrorRecoveryCategory.ACCOUNT,
                ErrorRecoveryCategory.BILLING_PAYMENT,
                ErrorRecoveryCategory.PERMISSION,
                ErrorRecoveryCategory.DISK,
                ErrorRecoveryCategory.ENDPOINT,
            )
        ) {
            return ErrorRetryPolicy(
                disposition = RetryDisposition.DO_NOT_RETRY_BLINDLY,
                allowBlindManualRetry = false,
                canArmAutoRetry = false,
                autoResendOnScreenReturn = false,
                suppressionReason = "该错误属于确定性配置、认证、账单或权限问题，盲目重试无法解决。",
            )
        }

        if (partialState.hasPossibleSideEffects || category == ErrorRecoveryCategory.STREAM) {
            return ErrorRetryPolicy(
                disposition = RetryDisposition.INSPECT_BEFORE_RETRY,
                allowBlindManualRetry = false,
                canArmAutoRetry = false,
                autoResendOnScreenReturn = false,
                suppressionReason = "原任务可能已送达或产生部分副作用，必须先核对结果，禁止自动重试。",
            )
        }

        val supportsRetryAfter =
            category in
                setOf(
                    ErrorRecoveryCategory.RATE_LIMIT,
                    ErrorRecoveryCategory.QUOTA,
                    ErrorRecoveryCategory.PROVIDER,
                ) ||
                code in setOf("overloaded", "free_tier_at_capacity", "free_tier_outage")

        if (supportsRetryAfter && retryAfter != null && retryAfter.autoRetryEligible) {
            return ErrorRetryPolicy(
                disposition = RetryDisposition.RETRY_AFTER_ELIGIBLE,
                allowBlindManualRetry = false,
                canArmAutoRetry = true,
                autoResendOnScreenReturn = false,
                suppressionReason = "服务已给出明确恢复时间，无需提前盲目重试，可预约恢复后重试一次。",
            )
        }

        if (category == ErrorRecoveryCategory.QUOTA && retryAfter == null) {
            return ErrorRetryPolicy(
                disposition = RetryDisposition.DO_NOT_RETRY_BLINDLY,
                allowBlindManualRetry = false,
                canArmAutoRetry = false,
                autoResendOnScreenReturn = false,
                suppressionReason = "额度已耗尽且无明确恢复时间，建议先切换模型或查看套餐额度。",
            )
        }

        return ErrorRetryPolicy(
            disposition = RetryDisposition.MANUAL_RETRY_SAFE,
            allowBlindManualRetry = true,
            canArmAutoRetry = false,
            autoResendOnScreenReturn = false,
        )
    }

    private fun buildRecoveryActions(
        category: ErrorRecoveryCategory,
        code: String?,
        policy: ErrorRetryPolicy,
        partialState: ErrorPartialExecutionState,
        retryAfter: CredibleRetryAfter?,
    ): List<ErrorRecoveryAction> {
        val list = mutableListOf<ErrorRecoveryAction>()

        fun add(
            kind: ErrorRecoveryActionKind,
            primary: Boolean = false,
            labelOverride: String? = null,
            detailHint: String? = null,
        ) {
            if (list.none { it.kind == kind }) {
                list +=
                    ErrorRecoveryAction(
                        kind = kind,
                        primary = primary && list.none { it.primary },
                        labelOverride = labelOverride,
                        detailHint = detailHint,
                    )
            }
        }

        when (category) {
            ErrorRecoveryCategory.MODEL -> {
                if (code == "context_overflow") {
                    add(ErrorRecoveryActionKind.COMPACT_CONTEXT, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                } else if (code == "truncated") {
                    add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                } else {
                    add(ErrorRecoveryActionKind.SWITCH_MODEL, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
                }
                if (policy.allowBlindManualRetry) add(ErrorRecoveryActionKind.RETRY_IN_PLACE)
            }

            ErrorRecoveryCategory.PROVIDER -> {
                if (partialState.hasPossibleSideEffects) add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, primary = true)
                if (policy.canArmAutoRetry && retryAfter != null) {
                    add(ErrorRecoveryActionKind.ARM_RETRY_AFTER, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                } else if (policy.allowBlindManualRetry) {
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER, primary = true)
                    add(ErrorRecoveryActionKind.RETRY_IN_PLACE)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                } else {
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                }
            }

            ErrorRecoveryCategory.ENDPOINT -> {
                add(ErrorRecoveryActionKind.OPEN_ENDPOINT_SETTINGS, primary = true)
                add(ErrorRecoveryActionKind.RUN_DOCTOR)
                add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
            }

            ErrorRecoveryCategory.AUTH -> {
                if (code == "launch_credentials_unavailable") {
                    add(ErrorRecoveryActionKind.START_NEW_CHAT, primary = true)
                    add(ErrorRecoveryActionKind.RELOGIN)
                } else {
                    add(ErrorRecoveryActionKind.RELOGIN, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
                }
            }

            ErrorRecoveryCategory.ACCOUNT -> {
                add(ErrorRecoveryActionKind.RELOGIN, primary = true)
                add(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA)
            }

            ErrorRecoveryCategory.BILLING_PAYMENT -> {
                add(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA, primary = true)
                add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
                add(ErrorRecoveryActionKind.SWITCH_MODEL)
            }

            ErrorRecoveryCategory.QUOTA -> {
                if (policy.canArmAutoRetry && retryAfter != null) {
                    add(ErrorRecoveryActionKind.ARM_RETRY_AFTER, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                    add(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA)
                } else {
                    add(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
                }
            }

            ErrorRecoveryCategory.RATE_LIMIT -> {
                if (policy.canArmAutoRetry && retryAfter != null) {
                    add(ErrorRecoveryActionKind.ARM_RETRY_AFTER, primary = true)
                    add(ErrorRecoveryActionKind.SWITCH_MODEL)
                    add(ErrorRecoveryActionKind.SWITCH_PROVIDER)
                    add(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA)
                } else {
                    add(ErrorRecoveryActionKind.SWITCH_MODEL, primary = true)
                    if (policy.allowBlindManualRetry) add(ErrorRecoveryActionKind.RETRY_IN_PLACE)
                    add(ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA)
                }
            }

            ErrorRecoveryCategory.NETWORK -> {
                if (partialState.hasPossibleSideEffects) {
                    add(ErrorRecoveryActionKind.RECONNECT, primary = true)
                    add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS)
                } else {
                    add(ErrorRecoveryActionKind.RECONNECT, primary = true)
                    add(ErrorRecoveryActionKind.RETRY_IN_PLACE)
                }
            }

            ErrorRecoveryCategory.STREAM -> {
                add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, primary = true)
                add(ErrorRecoveryActionKind.RECONNECT)
            }

            ErrorRecoveryCategory.GATEWAY -> {
                if (partialState.hasPossibleSideEffects) {
                    add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, primary = true)
                    add(ErrorRecoveryActionKind.RECONNECT)
                } else {
                    add(ErrorRecoveryActionKind.RECONNECT, primary = true)
                    if (policy.allowBlindManualRetry) add(ErrorRecoveryActionKind.RETRY_IN_PLACE)
                }
                add(ErrorRecoveryActionKind.RUN_DOCTOR)
            }

            ErrorRecoveryCategory.LOCAL_RUNTIME -> {
                add(ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME, primary = true)
                add(ErrorRecoveryActionKind.RUN_DOCTOR)
                add(ErrorRecoveryActionKind.OPEN_LOGS)
            }

            ErrorRecoveryCategory.DISK -> {
                add(ErrorRecoveryActionKind.FREE_STORAGE, primary = true)
                add(ErrorRecoveryActionKind.OPEN_LOGS)
            }

            ErrorRecoveryCategory.TOOL -> {
                if (partialState.hasPossibleSideEffects) {
                    add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS, primary = true)
                } else if (policy.allowBlindManualRetry) {
                    add(ErrorRecoveryActionKind.RETRY_IN_PLACE, primary = true)
                }
                add(ErrorRecoveryActionKind.OPEN_LOGS)
                add(ErrorRecoveryActionKind.RUN_DOCTOR)
            }

            ErrorRecoveryCategory.PERMISSION -> {
                add(ErrorRecoveryActionKind.OPEN_PERMISSIONS_OR_GRANTS, primary = true)
                add(ErrorRecoveryActionKind.RELOGIN)
            }
        }

        if (partialState.hasPossibleSideEffects) {
            add(ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS)
        }
        if (partialState.draftPreserved) {
            add(ErrorRecoveryActionKind.RECOVER_DRAFT)
        }
        add(ErrorRecoveryActionKind.OPEN_LOGS)
        add(ErrorRecoveryActionKind.RUN_DOCTOR)
        return list
    }

    private fun parseNumericOrIsoTimestamp(
        value: Any?,
        nowMs: Long,
    ): Long? {
        when (value) {
            is Number -> {
                val raw = value.toDouble()
                if (!raw.isFinite() || raw <= 0.0) return null
                // Values >= 1e12 are epoch milliseconds; smaller positive epoch values are seconds.
                val epochMs = if (raw >= 1_000_000_000_000.0) raw.toLong() else ceil(raw * 1_000.0).toLong()
                return epochMs.takeIf { it > nowMs }
            }
            is String -> {
                val trimmed = value.trim()
                if (trimmed.isEmpty()) return null
                trimmed.toDoubleOrNull()?.let { return parseNumericOrIsoTimestamp(it, nowMs) }
                return runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }
                    .getOrElse { runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull() }
                    ?.takeIf { it > nowMs }
            }
            else -> return null
        }
    }

    private fun parseHttpDateEpochMs(raw: String): Long? =
        runCatching {
            ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrNull()

    private fun parseDurationOrTimestampHeader(
        raw: String,
        nowMs: Long,
    ): Long? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        // 1. ISO timestamp
        runCatching { OffsetDateTime.parse(trimmed).toInstant().toEpochMilli() }.getOrNull()?.let { return it }
        runCatching { Instant.parse(trimmed).toEpochMilli() }.getOrNull()?.let { return it }
        // 2. Numeric epoch or delta seconds
        trimmed.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }?.let { num ->
            return when {
                num >= 1_000_000_000_000.0 -> num.toLong()
                num >= 1_500_000_000.0 -> ceil(num * 1_000.0).toLong()
                else -> nowMs + ceil(num * 1_000.0).toLong()
            }
        }
        // 3. Strictly anchored human duration tokens like "1m30s", "45s", "2h5m" (reject prose)
        if (!FULL_DURATION_REGEX.matches(trimmed)) return null
        val matches = DURATION_PART_REGEX.findAll(trimmed).toList()
        if (matches.isEmpty()) return null
        var totalMs = 0.0
        for (match in matches) {
            val amount = match.groupValues[1].toDoubleOrNull() ?: continue
            val unit = match.groupValues[2].lowercase(Locale.ROOT)
            totalMs +=
                when (unit) {
                    "ms" -> amount
                    "s" -> amount * 1_000.0
                    "m" -> amount * 60_000.0
                    "h" -> amount * 3_600_000.0
                    "d" -> amount * 86_400_000.0
                    else -> 0.0
                }
        }
        return if (totalMs > 0.0 && totalMs.isFinite()) nowMs + ceil(totalMs).toLong() else null
    }
}

@Immutable
internal data class RetryCountdownSnapshot(
    val retryAtEpochMs: Long,
    val remainingMs: Long,
    val localWallClockText: String,
    val remainingDurationText: String,
    val compactCountdownText: String,
    val isReady: Boolean,
)

/**
 * Formats local wall-clock recovery time, remaining duration, and tabular live countdown cleanly
 * with explicit `nowMs` and `zoneId` for deterministic testing across timezones and day rollovers.
 */
internal fun formatRetryCountdown(
    retryAtEpochMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): RetryCountdownSnapshot {
    val remainingMs = (retryAtEpochMs - nowMs).coerceAtLeast(0L)
    val nowZoned = Instant.ofEpochMilli(nowMs).atZone(zoneId)
    val targetZoned = Instant.ofEpochMilli(retryAtEpochMs).atZone(zoneId)
    val sameDay = nowZoned.toLocalDate() == targetZoned.toLocalDate()
    val wallClockPattern = if (sameDay) "HH:mm:ss" else "M月d日 HH:mm"
    val localWallClock = targetZoned.format(DateTimeFormatter.ofPattern(wallClockPattern, Locale.CHINA))

    val totalSeconds = ceil(remainingMs / 1_000.0).toLong().coerceAtLeast(0L)
    val days = totalSeconds / 86_400L
    val hours = (totalSeconds % 86_400L) / 3_600L
    val minutes = (totalSeconds % 3_600L) / 60L
    val seconds = totalSeconds % 60L

    val durationText =
        when {
            remainingMs <= 0L -> "已到可重试时间"
            days > 0L -> "$days 天 $hours 小时"
            hours > 0L -> "$hours 小时 ${String.format(Locale.US, "%02d", minutes)} 分"
            minutes > 0L -> "$minutes 分 ${String.format(Locale.US, "%02d", seconds)} 秒"
            else -> "$seconds 秒"
        }

    val compact =
        when {
            remainingMs <= 0L -> "00:00"
            days > 0L -> "${days}d ${String.format(Locale.US, "%02d:%02d", hours, minutes)}"
            hours > 0L -> String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
            else -> String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }

    return RetryCountdownSnapshot(
        retryAtEpochMs = retryAtEpochMs,
        remainingMs = remainingMs,
        localWallClockText = localWallClock,
        remainingDurationText = durationText,
        compactCountdownText = compact,
        isReady = remainingMs <= 0L,
    )
}
