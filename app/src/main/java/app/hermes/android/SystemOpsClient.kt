package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal const val DEBUG_SHARE_MAX_FILE_BYTES = 512_000
internal const val DEBUG_SHARE_PASTE_AUTO_DELETE_SECONDS = 21_600 // 6 hours
internal const val DEBUG_SHARE_PASTE_PRIMARY = "https://paste.rs/"
internal const val DEBUG_SHARE_PASTE_FALLBACK = "https://dpaste.com/api/"
internal const val LOGS_MAX_FETCH_LINES = 500
private const val MAX_SYSTEM_OPS_HTTP_BYTES: Long = 4L * 1024L * 1024L
private const val BACKUP_DOWNLOAD_PATH = "/api/ops/backup/download"
private const val MAX_BACKUP_DOWNLOAD_BYTES: Long = 256L * 1024L * 1024L
private val opsJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val zipMediaType = "application/zip".toMediaType()

internal enum class ServerLogFile(
    val wireKey: String,
    val displayName: String,
    val isLocal: Boolean = false,
) {
    AGENT("agent", "Agent"),
    ERRORS("errors", "Errors"),
    GATEWAY("gateway", "Gateway"),
    GUI("gui", "GUI"),
    DESKTOP("desktop", "Desktop"),
    UPDATE("update", "Update"),
    HANDOFF("handoff", "Handoff"),
    MCP("mcp", "MCP"),
    LOCAL_ANDROID("android", "Android 本机", isLocal = true),
}

internal enum class LogLevelFilter(
    val wireValue: String,
    val label: String,
    val rank: Int,
) {
    ALL("ALL", "全部", 0),
    DEBUG("DEBUG", "DEBUG", 1),
    INFO("INFO", "INFO", 2),
    WARNING("WARNING", "WARNING", 3),
    ERROR("ERROR", "ERROR", 4),
}

internal enum class DiagnosticSeverity(
    val label: String,
) {
    PASS("通过"),
    INFO("提示"),
    WARNING("警告"),
    ERROR("错误"),
    CRITICAL("严重"),
}

internal enum class DebugShareRecipient(
    val label: String,
    val retentionSummary: String,
) {
    NOUS_PRIVATE(
        label = "Nous 内部诊断存储（仅 Nous 支持人员经 Google 登录查看）",
        retentionSummary = "14 天自动删除（公共 paste 途径使用 paste.rs 6 小时自动删除 / dpaste.com 兜底 1 天）",
    ),
    PUBLIC_PASTE(
        label = "公共剪贴板（主: paste.rs，备选: dpaste.com）",
        retentionSummary = "paste.rs 6 小时（21600 秒）后自动删除；若回退 dpaste.com 则保留 1 天且无法手动删除",
    ),
}

@Immutable
internal data class DebugShareConsent(
    val recipient: DebugShareRecipient = DebugShareRecipient.NOUS_PRIVATE,
    val acknowledgedRedactionFailClosed: Boolean = false,
    val acknowledgedFileSizeLimit512Kb: Boolean = false,
    val acknowledgedRecipient: Boolean = false,
    val acknowledgedRetentionPolicy: Boolean = false,
    val confirmed: Boolean = false,
) {
    val isFullyGranted: Boolean
        get() =
            confirmed &&
                acknowledgedRedactionFailClosed &&
                acknowledgedFileSizeLimit512Kb &&
                acknowledgedRecipient &&
                acknowledgedRetentionPolicy
}

internal class DebugShareConsentRequiredException(
    message: String = "必须先完成知情同意确认（脱敏保护、512KB 限额、接收方与保留期限）后才能外发诊断包",
) : ApiException(message, httpCode = 400)

internal class RedactionFailClosedException(
    message: String,
) : ApiException(message, httpCode = 422)

@Immutable
internal data class SystemComponentHealth(
    val name: String,
    val status: String,
    val detail: String = "",
)

@Immutable
internal data class SystemStatusSnapshot(
    val version: String,
    val releaseDate: String,
    val overall: String,
    val gatewayRunning: Boolean,
    val gatewayState: String,
    val gatewayBusy: Boolean,
    val gatewayDrainable: Boolean,
    val gatewayMode: String,
    val gatewayExitReason: String?,
    val gatewayHeartbeatStaleSeconds: Int?,
    val gatewaySharedWith: List<String>,
    val activeAgents: Int,
    val activeSessions: Int,
    val configFileTooling: Boolean,
    val canUpdateHermes: Boolean,
    val authRequired: Boolean,
    val nousSessionValid: Boolean,
    val profiles: List<String>,
    val parkedProfiles: List<String>,
    val components: List<SystemComponentHealth>,
    val gatewayPlatforms: Map<String, String>,
)

@Immutable
internal data class SystemHealthSnapshot(
    val ok: Boolean,
    val version: String,
    val displayVersion: String,
    val commit: String,
    val authRequired: Boolean,
)

@Immutable
internal data class HostIdentitySnapshot(
    val ok: Boolean,
    val protocolVersion: Int,
    val pid: Int,
    val role: String,
    val servesSpa: Boolean,
)

@Immutable
internal data class SystemMemoryStats(
    val totalBytes: Long,
    val usedBytes: Long,
    val availableBytes: Long,
    val percent: Double,
)

@Immutable
internal data class SystemDiskStats(
    val totalBytes: Long,
    val usedBytes: Long,
    val freeBytes: Long,
    val percent: Double,
)

@Immutable
internal data class SystemProcessStats(
    val pid: Int,
    val rssBytes: Long,
    val createTimeSeconds: Long,
    val numThreads: Int,
)

@Immutable
internal data class SystemHostStats(
    val system: String,
    val release: String,
    val arch: String,
    val hostname: String,
    val pythonVersion: String,
    val hermesVersion: String,
    val cpuCount: Int?,
    val cpuPercent: Double?,
    val loadAvg: List<Double>,
    val uptimeSeconds: Long?,
    val memory: SystemMemoryStats?,
    val disk: SystemDiskStats?,
    val process: SystemProcessStats?,
    val psutilAvailable: Boolean,
)

@Immutable
internal data class SpawnedActionReceipt(
    val ok: Boolean,
    val pid: Int?,
    val name: String,
    val actionId: String? = null,
    val archive: String? = null,
    val replayed: Boolean = false,
    val uploadedBytes: Long? = null,
)

@Immutable
internal data class BackgroundActionStatus(
    val name: String,
    val running: Boolean,
    val exitCode: Int?,
    val pid: Int?,
    val actionId: String?,
    val lines: List<String>,
    val status: String = "",
    val interrupted: Boolean = false,
) {
    val isTerminalSuccess: Boolean
        get() =
            !running &&
                !interrupted &&
                exitCode == 0 &&
                status !in
                setOf(
                    "running",
                    "pending",
                    "queued",
                    "interrupted",
                    "cancelled",
                    "canceled",
                    "aborted",
                    "failed",
                    "error",
                    "timeout",
                    "timed_out",
                    "killed",
                )

    fun matchesReceipt(receipt: SpawnedActionReceipt): Boolean {
        val expectedActionId = receipt.actionId?.trim()?.takeIf { it.isNotEmpty() }
        val actualActionId = actionId?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedActionId != null && actualActionId != null && expectedActionId != actualActionId) {
            return false
        }
        if (receipt.pid != null && pid != null && receipt.pid != pid) {
            return false
        }
        if (receipt.pid != null && pid == null && expectedActionId == null) {
            return false
        }
        return true
    }
}

@Immutable
internal data class DiagnosticFinding(
    val severity: DiagnosticSeverity,
    val title: String,
    val detail: String,
    val fixHint: String? = null,
)

@Immutable
internal data class DebugShareOutcome(
    val ok: Boolean,
    val destination: String,
    val viewUrl: String?,
    val uploadId: String?,
    val expiresAt: String?,
    val redacted: Boolean,
    val pasteUrls: Map<String, String> = emptyMap(),
    val autoDeleteSeconds: Int? = null,
    val error: String? = null,
)

internal sealed interface GatewayRecoveryState {
    data object Idle : GatewayRecoveryState

    data object Restarting : GatewayRecoveryState

    data class WaitingForHealth(
        val attempt: Int,
    ) : GatewayRecoveryState

    data class Recovered(
        val status: SystemStatusSnapshot,
    ) : GatewayRecoveryState

    data class TimedOut(
        val message: String,
    ) : GatewayRecoveryState

    data class Failed(
        val message: String,
    ) : GatewayRecoveryState
}

@Immutable
internal data class ParsedLogEntry(
    val index: Int,
    val timestamp: String?,
    val level: LogLevelFilter,
    val component: String?,
    val relatedTaskRef: String?,
    val message: String,
    val rawLine: String,
)

@Immutable
internal data class LogBatchResult(
    val file: ServerLogFile,
    val entries: List<ParsedLogEntry>,
    val availableComponents: List<String>,
)

/**
 * Fail-closed redaction utility for client-side log sharing, copying, export, and AI analysis.
 * Never returns raw unredacted text if a redaction stage fails.
 */
internal object LocalLogRedactor {
    private val secretPatterns: List<Pair<Regex, String>> =
        listOf(
            Regex("""(?i)(authorization\s*[:=]\s*bearer\s+)[^\s"']+""") to "$1[REDACTED]",
            Regex("""(?i)(x-hermes-gateway-ticket\s*[:=]\s*)[^\s"']+""") to "$1[REDACTED]",
            Regex("""(?i)(bearer\s+)[A-Za-z0-9._\-+/=]{12,}""") to "$1[REDACTED]",
            Regex("""\bsk-(?:proj-|ant-oat\d*-|ant-|live-|test-)?[A-Za-z0-9_\-]{16,}\b""") to "[REDACTED_KEY]",
            Regex("""\beyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\b""") to "[REDACTED_JWT]",
            Regex("""\b\d{8,12}:[A-Za-z0-9_\-]{30,}\b""") to "[REDACTED_BOT_TOKEN]",
            Regex("""\bgh[pousr]_[A-Za-z0-9_]{20,}\b""") to "[REDACTED_GH_TOKEN]",
            Regex("""\bxox[baprs]-[A-Za-z0-9\-]{12,}\b""") to "[REDACTED_SLACK_TOKEN]",
            Regex("""\bAIza[0-9A-Za-z\-_]{25,}\b""") to "[REDACTED_GOOGLE_KEY]",
            Regex("""\bAKIA[0-9A-Z]{16}\b""") to "[REDACTED_AWS_KEY]",
            Regex("""(https?://)([^/\s:@]+):([^/\s@]+)@""") to "$1[REDACTED]:[REDACTED]@",
            Regex(
                """(?i)\b(api[_-]?key|access[_-]?token|refresh[_-]?token|secret|password|passwd|session[_-]?token|cookie)""" +
                    """\s*([=:])\s*["']?[^\s"',;}{]+["']?""",
            ) to
                "$1$2[REDACTED]",
            Regex("""-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----""") to
                "[REDACTED_PRIVATE_KEY]",
        )

    private const val REDACTION_BANNER =
        "[hermes-android fail-closed redaction applied; max 512KB/file]\n"

    fun redactFailClosed(
        raw: String,
        maxBytes: Int = DEBUG_SHARE_MAX_FILE_BYTES,
        includeBanner: Boolean = false,
    ): String {
        val scrubbed =
            try {
                var current = raw
                for ((regex, replacement) in secretPatterns) {
                    current = regex.replace(current, replacement)
                }
                current
            } catch (err: Exception) {
                throw RedactionFailClosedException("脱敏处理失败，已按 fail-closed 策略中止输出：${err.message.orEmpty()}")
            }
        val capped = truncateUtf8Tail(scrubbed, maxBytes.coerceAtLeast(1024))
        return if (includeBanner) REDACTION_BANNER + capped else capped
    }

    private fun truncateUtf8Tail(
        text: String,
        maxBytes: Int,
    ): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        val start = bytes.size - maxBytes
        val sliced = bytes.copyOfRange(start, bytes.size).decodeToString()
        val newline = sliced.indexOf('\n')
        val cleanTail =
            if (newline >= 0 && newline + 1 < sliced.length) {
                sliced.substring(newline + 1)
            } else {
                sliced.trimStart('\uFFFD')
            }
        return "[... truncated to last ${maxBytes / 1024}KB ...]\n$cleanTail"
    }
}

/**
 * Thread-safe local Android diagnostic ring buffer surfaced alongside the 8 server logs.
 */
internal class LocalAndroidLogBuffer(
    private val maxEntries: Int = 2000,
) {
    private val lock = Any()
    private val buffer = ArrayDeque<String>(maxEntries.coerceAtMost(256))
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun record(
        level: LogLevelFilter,
        component: String,
        message: String,
        taskRef: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val safeLevel = if (level == LogLevelFilter.ALL) LogLevelFilter.INFO else level
        val safeMsg = LocalLogRedactor.redactFailClosed(message.replace('\n', ' '))
        val stamp = synchronized(dateFormat) { dateFormat.format(Date(timestampMs)) }
        val refPart = if (!taskRef.isNullOrBlank()) " [$taskRef]" else ""
        val line = "$stamp ${safeLevel.wireValue}$refPart $component: $safeMsg"
        synchronized(lock) {
            if (buffer.size >= maxEntries) buffer.removeFirst()
            buffer.addLast(line)
        }
    }

    fun query(
        lines: Int = 200,
        level: LogLevelFilter = LogLevelFilter.ALL,
        component: String? = null,
        search: String? = null,
    ): LogBatchResult {
        val snapshot = synchronized(lock) { buffer.toList() }
        val parsed = parseLogLines(snapshot)
        val filtered =
            parsed
                .filter { entry ->
                    val levelOk = level == LogLevelFilter.ALL || entry.level.rank >= level.rank
                    val compOk = component.isNullOrBlank() || entry.component?.contains(component, ignoreCase = true) == true
                    val searchOk = search.isNullOrBlank() || entry.rawLine.contains(search, ignoreCase = true)
                    levelOk && compOk && searchOk
                }.takeLast(lines.coerceIn(1, LOGS_MAX_FETCH_LINES))
        val components = parsed.mapNotNull { it.component }.distinct().sorted()
        return LogBatchResult(file = ServerLogFile.LOCAL_ANDROID, entries = filtered, availableComponents = components)
    }

    fun clear() {
        synchronized(lock) { buffer.clear() }
    }
}

/**
 * Client for Section S (Hermes v1.0.8 System Status, Health, Stats, Host Identity,
 * Gateway Start/Stop/Restart/Drain, Doctor, Security Audit, Backup/Download/Import,
 * Fail-Closed Debug Share, and Live Filtered Logs across all 8 server log files).
 */
internal class SystemOpsClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val localLogs: LocalAndroidLogBuffer = LocalAndroidLogBuffer(),
    private val writeGuard: NativeWriteGuard? = null,
    private val services: ServiceAvailability? = null,
) {
    init {
        require(origin.isHttps && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()

    suspend fun getStatus(profile: String? = null): SystemStatusSnapshot {
        val builder = endpoint("/api/status").newBuilder()
        if (!profile.isNullOrBlank()) builder.addQueryParameter("profile", profile.trim())
        val obj = parseStrictObject(executeString(Request.Builder().url(builder.build()).get()))
        return parseSystemStatus(obj)
    }

    suspend fun getHealth(): SystemHealthSnapshot {
        val obj = parseStrictObject(executeString(Request.Builder().url(endpoint("/api/health")).get()))
        return SystemHealthSnapshot(
            ok = obj.optBoolean("ok", false),
            version = (obj.opt("version") as? String).orEmpty(),
            displayVersion = (obj.opt("displayVersion") as? String).orEmpty(),
            commit = (obj.opt("commit") as? String).orEmpty(),
            authRequired = obj.optBoolean("auth_required", false),
        )
    }

    suspend fun getSystemStats(): SystemHostStats {
        val obj = parseStrictObject(executeString(Request.Builder().url(endpoint("/api/system/stats")).get()))
        return parseSystemHostStats(obj)
    }

    suspend fun getHostIdentity(): HostIdentitySnapshot {
        val obj = parseStrictObject(executeString(Request.Builder().url(endpoint("/api/host/identity")).get()))
        return HostIdentitySnapshot(
            ok = obj.optBoolean("ok", false),
            protocolVersion = obj.nativeInteger("protocolVersion")?.toInt() ?: 1,
            pid = obj.nativeInteger("pid")?.toInt() ?: 0,
            role = (obj.opt("role") as? String).orEmpty(),
            servesSpa = obj.optBoolean("servesSpa", false),
        )
    }

    suspend fun startGateway(profile: String? = null): SpawnedActionReceipt {
        val url = withProfile(endpoint("/api/gateway/start"), profile)
        val obj = parseStrictObject(executeString(Request.Builder().url(url).post(OneShotRequestBody()), isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "gateway-start")
    }

    suspend fun stopGateway(
        profile: String? = null,
        interrupt: Boolean = false,
    ): SpawnedActionReceipt {
        val builder = endpoint("/api/gateway/stop").newBuilder().addQueryParameter("interrupt", interrupt.toString())
        if (!profile.isNullOrBlank()) builder.addQueryParameter("profile", profile.trim())
        val raw = executeString(Request.Builder().url(builder.build()).post(OneShotRequestBody()), isWrite = true)
        val obj = parseStrictObject(raw, isWrite = true)
        return parseActionReceipt(obj, defaultName = "gateway-stop")
    }

    suspend fun restartGateway(profile: String? = null): SpawnedActionReceipt {
        val url = withProfile(endpoint("/api/gateway/restart"), profile)
        val obj = parseStrictObject(executeString(Request.Builder().url(url).post(OneShotRequestBody()), isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "gateway-restart")
    }

    suspend fun setGatewayDrain(action: String): Boolean {
        require(action == "drain" || action == "cancel") { "action must be drain or cancel" }
        val payload = JSONObject().put("action", action)
        val req = Request.Builder().url(endpoint("/api/gateway/drain")).post(oneShotJson(payload))
        val obj = parseStrictObject(executeString(req, isWrite = true), isWrite = true)
        return obj.optBoolean("ok", true)
    }

    /**
     * Polls `/api/health` and `/api/status` after a Hermes restart until healthy or timed out.
     */
    suspend fun awaitGatewayRecovery(
        profile: String? = null,
        maxAttempts: Int = 20,
        pollIntervalMs: Long = 1000L,
        onState: (GatewayRecoveryState) -> Unit = {},
    ): GatewayRecoveryState {
        val cleanProfile = profile?.trim()?.takeIf(String::isNotEmpty)
        val healthTarget = services?.rest("/api/health", "GET")
        val statusTarget = services?.rest("/api/status", "GET", cleanProfile)

        fun serverDelayMs(): Long {
            val owner = services ?: return 0L
            val healthDelay =
                if (healthTarget != null && owner.isServerDelayed(healthTarget)) {
                    owner.remainingRetryAfterMs(healthTarget) ?: 0L
                } else {
                    0L
                }
            val statusDelay =
                if (statusTarget != null && owner.isServerDelayed(statusTarget)) {
                    owner.remainingRetryAfterMs(statusTarget) ?: 0L
                } else {
                    0L
                }
            return maxOf(healthDelay, statusDelay)
        }
        val safePollMs = pollIntervalMs.coerceAtLeast(0L)
        val maxSingleWaitMs = maxOf(60_000L, safePollMs)
        val maxTotalWaitMs = maxOf(120_000L, maxAttempts.coerceAtLeast(1).toLong().coerceAtMost(3_600L) * safePollMs)
        var totalWaitMs = 0L

        fun waitExceededFailure(delayMs: Long): GatewayRecoveryState.Failed {
            val message =
                if (delayMs > 0L) {
                    val waitSeconds = ((delayMs + 999L) / 1_000L).coerceAtLeast(1L)
                    "服务要求约 $waitSeconds 秒后再试，已暂停自动等待恢复"
                } else {
                    "等待 Hermes 恢复已超出上限，请稍后手动刷新状态"
                }
            return GatewayRecoveryState.Failed(message)
        }
        onState(GatewayRecoveryState.Restarting)
        for (attempt in 1..maxAttempts.coerceAtLeast(1)) {
            onState(GatewayRecoveryState.WaitingForHealth(attempt))
            val delayBefore = serverDelayMs()
            if (delayBefore > maxSingleWaitMs) {
                val failed = waitExceededFailure(delayBefore)
                onState(failed)
                return failed
            }
            if (delayBefore > 0L) {
                if (attempt < maxAttempts) {
                    val waitMs = maxOf(safePollMs, delayBefore)
                    if (totalWaitMs + waitMs > maxTotalWaitMs) {
                        val failed = waitExceededFailure(delayBefore)
                        onState(failed)
                        return failed
                    }
                    totalWaitMs += waitMs
                    delay(waitMs)
                }
                continue
            }
            val health =
                try {
                    if (services != null && healthTarget != null) {
                        services.requireRead(healthTarget, manual = false)
                    }
                    getHealth()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (backoff: AuthRefreshBackoffException) {
                    val failed = GatewayRecoveryState.Failed(backoff.message ?: "Hermes 暂时无法续期登录，请稍后重试")
                    onState(failed)
                    return failed
                } catch (backoff: AuthRefreshBackoffApiException) {
                    val failed = GatewayRecoveryState.Failed(backoff.message ?: "Hermes 暂时无法续期登录，请稍后重试")
                    onState(failed)
                    return failed
                } catch (err: ApiException) {
                    if (err.httpCode == 401 || err.httpCode == 403) {
                        val failed = GatewayRecoveryState.Failed("登录态已失效或权限不足，请重新认证")
                        onState(failed)
                        return failed
                    }
                    null
                } catch (_: Exception) {
                    null
                }
            if (health?.ok == true) {
                val status =
                    try {
                        if (services != null && statusTarget != null) {
                            services.requireRead(statusTarget, manual = false)
                        }
                        getStatus(cleanProfile)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (backoff: AuthRefreshBackoffException) {
                        val failed = GatewayRecoveryState.Failed(backoff.message ?: "Hermes 暂时无法续期登录，请稍后重试")
                        onState(failed)
                        return failed
                    } catch (backoff: AuthRefreshBackoffApiException) {
                        val failed = GatewayRecoveryState.Failed(backoff.message ?: "Hermes 暂时无法续期登录，请稍后重试")
                        onState(failed)
                        return failed
                    } catch (err: ApiException) {
                        if (err.httpCode == 401 || err.httpCode == 403) {
                            val failed = GatewayRecoveryState.Failed("登录态已失效或权限不足，请重新认证")
                            onState(failed)
                            return failed
                        }
                        null
                    } catch (_: Exception) {
                        null
                    }
                if (status != null && status.gatewayRunning) {
                    val recovered = GatewayRecoveryState.Recovered(status)
                    onState(recovered)
                    return recovered
                }
            }
            val delayAfter = serverDelayMs()
            if (delayAfter > maxSingleWaitMs) {
                val failed = waitExceededFailure(delayAfter)
                onState(failed)
                return failed
            }
            if (attempt < maxAttempts) {
                val nextDelay = maxOf(safePollMs, delayAfter)
                if (nextDelay > 0L) {
                    if (totalWaitMs + nextDelay > maxTotalWaitMs) {
                        val failed = waitExceededFailure(delayAfter)
                        onState(failed)
                        return failed
                    }
                    totalWaitMs += nextDelay
                    delay(nextDelay)
                }
            }
        }
        val timedOut = GatewayRecoveryState.TimedOut("等待 Hermes 重启恢复超时，请手动刷新状态")
        onState(timedOut)
        return timedOut
    }

    suspend fun runDoctor(profile: String? = null): SpawnedActionReceipt {
        val url = withProfile(endpoint("/api/ops/doctor"), profile)
        val obj = parseStrictObject(executeString(Request.Builder().url(url).post(OneShotRequestBody()), isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "doctor")
    }

    suspend fun runSecurityAudit(profile: String? = null): SpawnedActionReceipt {
        val url = withProfile(endpoint("/api/ops/security-audit"), profile)
        val obj = parseStrictObject(executeString(Request.Builder().url(url).post(OneShotRequestBody()), isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "security-audit")
    }

    suspend fun pollActionStatus(
        name: String,
        lines: Int = 200,
        actionId: String? = null,
        profile: String? = null,
    ): BackgroundActionStatus {
        val cleanName = name.trim()
        require(Regex("^[a-z0-9][a-z0-9_-]{0,63}$").matches(cleanName)) { "invalid action name" }
        val builder =
            endpoint("/api/actions")
                .newBuilder()
                .addPathSegment(cleanName)
                .addPathSegment("status")
                .addQueryParameter("lines", lines.coerceIn(1, 2000).toString())
        if (!actionId.isNullOrBlank()) builder.addQueryParameter("action_id", actionId.trim())
        if (!profile.isNullOrBlank()) builder.addQueryParameter("profile", profile.trim())
        val obj = parseStrictObject(executeString(Request.Builder().url(builder.build()).get()))
        val rawLines = obj.optJSONArray("lines").toOpsStringList()
        val actionStatus = (obj.opt("status") as? String)?.trim()?.lowercase().orEmpty()
        val interrupted =
            obj.optBoolean("interrupted", false) ||
                actionStatus in setOf("interrupted", "cancelled", "canceled", "aborted", "stopped")
        return BackgroundActionStatus(
            name = (obj.opt("name") as? String).orEmpty().ifEmpty { cleanName },
            running = obj.optBoolean("running", false),
            exitCode = obj.nativeInteger("exit_code")?.toInt(),
            pid = obj.nativeInteger("pid")?.toInt(),
            actionId = (obj.opt("action_id") as? String)?.trim()?.takeIf { it.isNotEmpty() },
            lines = rawLines,
            status = actionStatus,
            interrupted = interrupted,
        )
    }

    suspend fun createBackup(
        profile: String? = null,
        output: String? = null,
        routinesPaused: Boolean = false,
    ): SpawnedActionReceipt {
        val url = withProfile(endpoint("/api/ops/backup"), profile)
        val payload = JSONObject().put("routines_paused", routinesPaused)
        if (!output.isNullOrBlank()) payload.put("output", output.trim())
        val req = Request.Builder().url(url).post(oneShotJson(payload))
        val obj = parseStrictObject(executeString(req, isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "backup")
    }

    private fun backupTarget(profile: String?) = services?.rest(BACKUP_DOWNLOAD_PATH, profile = profile?.trim()?.ifBlank { null })

    fun requireBackupDownload(profile: String?) {
        backupTarget(profile)?.let { services?.requireRead(it, manual = true) }
    }

    suspend fun downloadBackup(
        archive: String,
        destination: OutputStream,
        profile: String? = null,
        verifyAccess: () -> Unit = {},
    ): Long {
        if (archive.isBlank()) throw ApiException("备份路径不能为空", 400)
        val target = backupTarget(profile)
        val job = currentCoroutineContext().job
        val guard =
            NativeWriteGuard {
                job.ensureActive()
                verifyAccess()
                if (target != null) services?.requireRead(target, manual = true)
            }
        guard.verify()
        val builder = endpoint(BACKUP_DOWNLOAD_PATH).newBuilder().addQueryParameter("archive", archive)
        if (!profile.isNullOrBlank()) builder.addQueryParameter("profile", profile.trim())
        val request =
            Request
                .Builder()
                .url(builder.build())
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, guard)
                .get()
                .build()
        return coroutineScope {
            val ownerJob = currentCoroutineContext().job
            val call = http.newCall(request)
            val finished = AtomicBoolean(false)
            // Cancel ONLY this OkHttp Call promptly off the main thread when the caller cancels.
            val cancelWatcher =
                launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finished.get()) call.cancel()
                    }
                }
            try {
                // Single owning IO thread handles read, write, and flush; caller closes destination
                // strictly after this returns. runInterruptible unblocks interruptible writes
                // immediately; non-cooperative providers still finish the single in-flight write
                // before returning so destination is never closed concurrently with an active write.
                runInterruptible(Dispatchers.IO) {
                    ownerJob.ensureActive()
                    guard.verify()
                    call.executeUnwrappingDeferred().use { resp ->
                        if (!resp.isSuccessful) {
                            val retryAfter =
                                if (resp.code == 429 || resp.code == 503) {
                                    dateAdjustedRetryAfterHeader(resp.header("Retry-After"), resp.header("Date"))
                                } else {
                                    null
                                }
                            throw ApiException(
                                httpMessage(resp.code),
                                httpCode = resp.code,
                                retryable = resp.code == 429 || (resp.code in 500..599 && resp.code != 501),
                                retryAfterHeader = retryAfter,
                            )
                        }
                        guard.verify()
                        val expectedLen = resp.body.contentLength()
                        if (expectedLen > MAX_BACKUP_DOWNLOAD_BYTES) {
                            throw ApiException("备份文件超过下载大小限制", 502)
                        }
                        if (expectedLen in 0..21) {
                            throw ApiException("下载的备份不是有效的 ZIP 文件", 502)
                        }
                        val stream = resp.body.byteStream()
                        val buffer = ByteArray(16 * 1024)
                        val header = ByteArray(4)
                        var headerLen = 0
                        var headerVerified = false
                        // Retain up to 512 KiB of the archive tail to inspect EOCD and central directory entries.
                        val tailCap = 512 * 1024
                        val tailRing = ByteArray(tailCap)
                        var tailPos = 0
                        var tailSize = 0
                        val cdTracker = ZipCentralDirStreamTracker()
                        var total = 0L

                        fun appendTail(
                            src: ByteArray,
                            offset: Int,
                            length: Int,
                        ) {
                            if (length <= 0) return
                            cdTracker.feed(src, offset, length)
                            if (length >= tailCap) {
                                System.arraycopy(src, offset + length - tailCap, tailRing, 0, tailCap)
                                tailPos = 0
                                tailSize = tailCap
                                return
                            }
                            val firstPart = minOf(length, tailCap - tailPos)
                            System.arraycopy(src, offset, tailRing, tailPos, firstPart)
                            val remaining = length - firstPart
                            if (remaining > 0) {
                                System.arraycopy(src, offset + firstPart, tailRing, 0, remaining)
                            }
                            tailPos = (tailPos + length) % tailCap
                            tailSize = minOf(tailCap, tailSize + length)
                        }

                        fun snapshotTail(): ByteArray {
                            val out = ByteArray(tailSize)
                            val start = if (tailSize < tailCap) 0 else tailPos
                            val firstPart = minOf(tailSize, tailCap - start)
                            System.arraycopy(tailRing, start, out, 0, firstPart)
                            val remaining = tailSize - firstPart
                            if (remaining > 0) {
                                System.arraycopy(tailRing, 0, out, firstPart, remaining)
                            }
                            return out
                        }

                        while (true) {
                            ownerJob.ensureActive()
                            val read = stream.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            ownerJob.ensureActive()
                            total += read
                            if (total > MAX_BACKUP_DOWNLOAD_BYTES) {
                                throw ApiException("备份文件超过下载大小限制", 502)
                            }
                            if (!headerVerified) {
                                val take = minOf(4 - headerLen, read)
                                System.arraycopy(buffer, 0, header, headerLen, take)
                                headerLen += take
                                if (headerLen < 4) continue
                                if (!isValidZipHeader(header)) {
                                    throw ApiException("下载的备份不是有效的 ZIP 文件", 502)
                                }
                                headerVerified = true
                                ownerJob.ensureActive()
                                guard.verify()
                                destination.write(header, 0, 4)
                                appendTail(header, 0, 4)
                                val remainder = read - take
                                if (remainder > 0) {
                                    ownerJob.ensureActive()
                                    verifyAccess()
                                    destination.write(buffer, take, remainder)
                                    appendTail(buffer, take, remainder)
                                }
                            } else {
                                ownerJob.ensureActive()
                                verifyAccess()
                                destination.write(buffer, 0, read)
                                appendTail(buffer, 0, read)
                            }
                        }
                        ownerJob.ensureActive()
                        if (!headerVerified || total == 0L) {
                            throw ApiException("下载的备份文件为空或无效", 502)
                        }
                        if (expectedLen >= 0L && total != expectedLen) {
                            throw ApiException("下载的备份文件不完整", 502)
                        }
                        if (!hasValidZipStructure(snapshotTail(), total, cdTracker)) {
                            throw ApiException("下载的备份文件不完整或已损坏", 502)
                        }
                        verifyAccess()
                        destination.flush()
                        total
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (backoff: AuthRefreshBackoffException) {
                throw backoff
            } catch (blocked: NativeWriteGuardAbortedException) {
                throw blocked.originalCause
            } catch (e: IOException) {
                if (!ownerJob.isActive) throw CancellationException("下载备份已取消", e)
                throw ApiException("下载备份失败", retryable = true)
            } finally {
                finished.set(true)
                cancelWatcher.cancel()
            }
        }
    }

    private fun isValidZipHeader(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (
                (header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                    (header[2] == 0x05.toByte() && header[3] == 0x06.toByte())
            )

    private data class ZipCdChain(
        val startOffset: Long,
        val count: Int,
        val maxLocalOffset: Long,
    )

    /**
     * Streaming central-directory chain validator with no size ceiling so valid >512 KiB
     * central directories are verified entry-by-entry without buffering the whole archive.
     */
    private class ZipCentralDirStreamTracker {
        private val overlap = ByteArray(45)
        private var overlapLen = 0
        private var overlapStartOffset = 0L
        private val activeChains = TreeMap<Long, MutableList<ZipCdChain>>()
        private var scanBuf = ByteArray(16 * 1024 + 45)

        fun feed(
            src: ByteArray,
            offset: Int,
            length: Int,
        ) {
            if (length <= 0) return
            val scanLen = overlapLen + length
            if (scanBuf.size < scanLen) {
                scanBuf = ByteArray(scanLen)
            }
            if (overlapLen > 0) {
                System.arraycopy(overlap, 0, scanBuf, 0, overlapLen)
            }
            System.arraycopy(src, offset, scanBuf, overlapLen, length)
            if (scanLen >= 46) {
                val lastStart = scanLen - 46
                for (idx in 0..lastStart) {
                    if (scanBuf[idx] != 0x50.toByte() ||
                        scanBuf[idx + 1] != 0x4B.toByte() ||
                        scanBuf[idx + 2] != 0x01.toByte() ||
                        scanBuf[idx + 3] != 0x02.toByte()
                    ) {
                        continue
                    }
                    val pos = overlapStartOffset + idx
                    val diskStart = readU16(scanBuf, idx + 34)
                    val localOffset = readU32(scanBuf, idx + 42)
                    if (diskStart != 0 || localOffset >= pos) continue
                    val nameLen = readU16(scanBuf, idx + 28)
                    val extraLen = readU16(scanBuf, idx + 30)
                    val commentLen = readU16(scanBuf, idx + 32)
                    val nextOffset = pos + 46L + nameLen + extraLen + commentLen
                    val nextList = activeChains.getOrPut(nextOffset) { mutableListOf() }
                    val continuing = activeChains.remove(pos)
                    if (continuing != null) {
                        for (chain in continuing) {
                            if (nextList.size < 8) {
                                nextList.add(
                                    ZipCdChain(
                                        startOffset = chain.startOffset,
                                        count = chain.count + 1,
                                        maxLocalOffset = maxOf(chain.maxLocalOffset, localOffset),
                                    ),
                                )
                            }
                        }
                    }
                    if (nextList.size < 8 && nextList.none { it.startOffset == pos }) {
                        nextList.add(ZipCdChain(startOffset = pos, count = 1, maxLocalOffset = localOffset))
                    }
                }
            }
            val nextOverlapLen = minOf(45, scanLen)
            System.arraycopy(scanBuf, scanLen - nextOverlapLen, overlap, 0, nextOverlapLen)
            overlapStartOffset += (scanLen - nextOverlapLen)
            overlapLen = nextOverlapLen
            // Keep chains ending within the max ZIP comment + EOCD window (65,557 bytes).
            val pruneBefore = overlapStartOffset - 65_557L
            if (pruneBefore > 0L) {
                activeChains.headMap(pruneBefore, false).clear()
            }
        }

        fun matches(
            cdOffset: Long,
            eocdPos: Long,
            totalEntries: Int,
        ): Boolean =
            activeChains[eocdPos]?.any { chain ->
                chain.startOffset == cdOffset &&
                    chain.count == totalEntries &&
                    chain.maxLocalOffset < cdOffset
            } == true

        private fun readU16(
            bytes: ByteArray,
            offset: Int,
        ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        private fun readU32(
            bytes: ByteArray,
            offset: Int,
        ): Long =
            (bytes[offset].toLong() and 0xFFL) or
                ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
                ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
                ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
    }

    private fun hasValidZipStructure(
        tail: ByteArray,
        totalSize: Long,
        cdTracker: ZipCentralDirStreamTracker,
    ): Boolean {
        if (totalSize < 22L || tail.size < 22) return false
        val tailStart = totalSize - tail.size
        for (i in (tail.size - 22) downTo 0) {
            if (tail[i] != 0x50.toByte() ||
                tail[i + 1] != 0x4B.toByte() ||
                tail[i + 2] != 0x05.toByte() ||
                tail[i + 3] != 0x06.toByte()
            ) {
                continue
            }
            val commentLen = readZipU16(tail, i + 20)
            if (commentLen != tail.size - (i + 22)) continue
            val diskNo = readZipU16(tail, i + 4)
            val cdDiskNo = readZipU16(tail, i + 6)
            val entriesOnDisk = readZipU16(tail, i + 8)
            val totalEntries = readZipU16(tail, i + 10)
            val cdSize = readZipU32(tail, i + 12)
            val cdOffset = readZipU32(tail, i + 16)
            val eocdPos = tailStart + i
            if (cdSize == 0xFFFF_FFFFL || cdOffset == 0xFFFF_FFFFL || totalEntries == 0xFFFF) {
                return i >= 20 &&
                    tail[i - 20] == 0x50.toByte() &&
                    tail[i - 19] == 0x4B.toByte() &&
                    tail[i - 18] == 0x06.toByte() &&
                    tail[i - 17] == 0x07.toByte()
            }
            if (diskNo != 0 || cdDiskNo != 0 || entriesOnDisk != totalEntries) return false
            if (cdOffset > eocdPos || cdSize != eocdPos - cdOffset) return false
            if (cdSize == 0L) return totalEntries == 0
            if (totalEntries <= 0) return false
            if (cdOffset >= tailStart) {
                var cursor = (cdOffset - tailStart).toInt()
                repeat(totalEntries) {
                    if (cursor + 46 > i) return false
                    if (tail[cursor] != 0x50.toByte() ||
                        tail[cursor + 1] != 0x4B.toByte() ||
                        tail[cursor + 2] != 0x01.toByte() ||
                        tail[cursor + 3] != 0x02.toByte()
                    ) {
                        return false
                    }
                    val nameLen = readZipU16(tail, cursor + 28)
                    val extraLen = readZipU16(tail, cursor + 30)
                    val entryCommentLen = readZipU16(tail, cursor + 32)
                    val localOffset = readZipU32(tail, cursor + 42)
                    if (localOffset >= cdOffset) return false
                    if (localOffset >= tailStart) {
                        val localIdx = (localOffset - tailStart).toInt()
                        if (localIdx + 30 > cursor) return false
                        if (tail[localIdx] != 0x50.toByte() ||
                            tail[localIdx + 1] != 0x4B.toByte() ||
                            tail[localIdx + 2] != 0x03.toByte() ||
                            tail[localIdx + 3] != 0x04.toByte()
                        ) {
                            return false
                        }
                    }
                    cursor += 46 + nameLen + extraLen + entryCommentLen
                    if (cursor > i) return false
                }
                return cursor == i
            }
            return cdTracker.matches(cdOffset = cdOffset, eocdPos = eocdPos, totalEntries = totalEntries)
        }
        return false
    }

    private fun readZipU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readZipU32(
        bytes: ByteArray,
        offset: Int,
    ): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)

    suspend fun importBackupByPath(
        archive: String,
        profile: String? = null,
        force: Boolean = true,
        keepHost: Boolean = false,
        requestKey: String = Api.newIdempotencyKey(),
    ): SpawnedActionReceipt {
        if (archive.isBlank()) throw ApiException("备份路径不能为空", 400)
        val url = withProfile(endpoint("/api/ops/import"), profile)
        val payload =
            JSONObject()
                .put("archive", archive)
                .put("force", force)
                .put("keep_host", keepHost)
                .put("request_key", requestKey)
        val req = Request.Builder().url(url).post(oneShotJson(payload))
        val obj = parseStrictObject(executeString(req, isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "import")
    }

    suspend fun importBackupUpload(
        filename: String,
        zipBytes: ByteArray,
        profile: String? = null,
        force: Boolean = true,
        keepHost: Boolean = false,
        requestKey: String = Api.newIdempotencyKey(),
    ): SpawnedActionReceipt {
        if (zipBytes.size < 4 || zipBytes[0] != 'P'.code.toByte() || zipBytes[1] != 'K'.code.toByte()) {
            throw ApiException("上传的文件不是有效的 ZIP 备份压缩包", 400)
        }
        val safeName = filename.trim().ifEmpty { "hermes-backup.zip" }
        val multipart =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", safeName, zipBytes.toRequestBody(zipMediaType))
                .addFormDataPart("force", force.toString())
                .addFormDataPart("keep_host", keepHost.toString())
                .addFormDataPart("request_key", requestKey)
                .build()
        val url = withProfile(endpoint("/api/ops/import-upload"), profile)
        val req = Request.Builder().url(url).post(OneShotMultipartBody(multipart))
        val obj = parseStrictObject(executeString(req, isWrite = true), isWrite = true)
        return parseActionReceipt(obj, defaultName = "import")
    }

    /**
     * Fail-closed Debug Share over `POST /api/ops/debug-share`.
     * Refuses locally before any network call unless every informed-consent disclosure is confirmed.
     */
    suspend fun shareDebugReport(
        consent: DebugShareConsent,
        lines: Int = 200,
        profile: String? = null,
    ): DebugShareOutcome {
        if (!consent.isFullyGranted) {
            throw DebugShareConsentRequiredException()
        }
        val url = withProfile(endpoint("/api/ops/debug-share"), profile)
        val payload =
            JSONObject()
                .put("nous_consent", true)
                .put("lines", lines.coerceIn(10, 2000))
        val req = Request.Builder().url(url).post(oneShotJson(payload))
        val obj = parseStrictObject(executeString(req, isWrite = true), isWrite = true)
        return parseDebugShareOutcome(obj)
    }

    /**
     * Fetches filtered logs from any of the 8 official server log files (`GET /api/logs`)
     * or from the local Android diagnostic ring buffer (`ServerLogFile.LOCAL_ANDROID`).
     */
    suspend fun fetchLogs(
        file: ServerLogFile = ServerLogFile.AGENT,
        lines: Int = 200,
        level: LogLevelFilter = LogLevelFilter.ALL,
        component: String? = null,
        search: String? = null,
        profile: String? = null,
    ): LogBatchResult {
        val safeLines = lines.coerceIn(1, LOGS_MAX_FETCH_LINES)
        if (file.isLocal) {
            return localLogs.query(lines = safeLines, level = level, component = component, search = search)
        }
        val builder =
            endpoint("/api/logs")
                .newBuilder()
                .addQueryParameter("file", file.wireKey)
                .addQueryParameter("lines", safeLines.toString())
        if (level != LogLevelFilter.ALL) {
            builder.addQueryParameter("level", level.wireValue)
        }
        if (!component.isNullOrBlank() && !component.equals("all", ignoreCase = true)) {
            builder.addQueryParameter("component", component.trim())
        }
        if (!search.isNullOrBlank()) {
            builder.addQueryParameter("search", search.trim())
        }
        if (!profile.isNullOrBlank()) {
            builder.addQueryParameter("profile", profile.trim())
        }
        val obj = parseStrictObject(executeString(Request.Builder().url(builder.build()).get()))
        val rawLines = obj.optJSONArray("lines").toOpsStringList()
        val entries = parseLogLines(rawLines)
        val discoveredComponents = entries.mapNotNull { it.component }.distinct().sorted()
        return LogBatchResult(file = file, entries = entries, availableComponents = discoveredComponents)
    }

    private fun endpoint(route: String): HttpUrl = requireNotNull(origin.resolve(route))

    private fun withProfile(
        url: HttpUrl,
        profile: String?,
    ): HttpUrl =
        if (profile.isNullOrBlank()) {
            url
        } else {
            url.newBuilder().addQueryParameter("profile", profile.trim()).build()
        }

    private fun oneShotJson(payload: JSONObject): OneShotRequestBody =
        OneShotRequestBody(payload.toString().toByteArray(Charsets.UTF_8), opsJsonMediaType)

    private class OneShotMultipartBody(
        private val delegate: MultipartBody,
    ) : RequestBody() {
        override fun isOneShot(): Boolean = true

        override fun contentType(): MediaType = delegate.contentType()

        override fun contentLength(): Long = delegate.contentLength()

        override fun writeTo(sink: BufferedSink) {
            delegate.writeTo(sink)
        }
    }

    private suspend fun executeString(
        builder: Request.Builder,
        isWrite: Boolean = false,
    ): String {
        val guard = if (isWrite) writeGuard else null
        guard?.verify?.invoke()
        val reqBuilder =
            builder
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
        if (guard != null) {
            reqBuilder.tag(NativeWriteGuard::class.java, guard)
        }
        val request = reqBuilder.build()
        return http.newCall(request).awaitResponse(
            onFailure = { error ->
                if (error is AuthRefreshBackoffException) {
                    error
                } else {
                    ApiException(
                        "系统管理服务暂不可用",
                        retryable = !isWrite,
                        maybeAccepted = isWrite,
                    )
                }
            },
        ) { resp ->
            val uncertainWrite =
                isWrite &&
                    (
                        resp.code in 200..299 ||
                            resp.code == 408 ||
                            (resp.code in 500..599 && resp.code != 501)
                    )
            val retryAfter =
                if (resp.code == 429 || resp.code == 503) {
                    dateAdjustedRetryAfterHeader(resp.header("Retry-After"), resp.header("Date"))
                } else {
                    null
                }
            try {
                val source = resp.body.source()
                val tooLarge =
                    resp.body.contentLength() > MAX_SYSTEM_OPS_HTTP_BYTES ||
                        source.request(MAX_SYSTEM_OPS_HTTP_BYTES + 1)
                if (tooLarge) {
                    throw ApiException(
                        "响应数据超过 4 MiB 上限",
                        503,
                        retryable = !isWrite,
                        maybeAccepted = uncertainWrite,
                        retryAfterHeader = retryAfter,
                    )
                }
                val text =
                    Charsets.UTF_8
                        .newDecoder()
                        .decode(ByteBuffer.wrap(source.readByteArray()))
                        .toString()
                if (!resp.isSuccessful) {
                    val detail = extractFastApiDetail(text)?.let(::sanitizeOpsErrorText)
                    throw ApiException(
                        detail?.takeIf { it.isNotBlank() } ?: httpMessage(resp.code),
                        httpCode = resp.code,
                        retryable = resp.code == 429 || (!isWrite && resp.code in 500..599 && resp.code != 501),
                        maybeAccepted = isWrite && (resp.code == 408 || (resp.code in 500..599 && resp.code != 501)),
                        retryAfterHeader = retryAfter,
                    )
                }
                text
            } catch (err: Exception) {
                // A failed body read cannot turn a confirmed access denial into a transient error.
                if ((resp.code == 401 || resp.code == 403) &&
                    (err is IOException || err is ApiException && err.httpCode != resp.code)
                ) {
                    throw ApiException(httpMessage(resp.code), resp.code)
                }
                when (err) {
                    is ApiException -> throw err
                    is CharacterCodingException ->
                        throw ApiException(
                            "响应编码无效",
                            502,
                            retryable = !isWrite,
                            maybeAccepted = uncertainWrite,
                        )
                    is IOException ->
                        throw ApiException(
                            "读取响应失败",
                            503,
                            retryable = !isWrite,
                            maybeAccepted = uncertainWrite,
                        )
                    else -> throw err
                }
            }
        }
    }

    private fun sanitizeOpsErrorText(raw: String): String {
        val pathCleaned = sanitizeFreeTextHostPaths(raw)
        return runCatching { LocalLogRedactor.redactFailClosed(pathCleaned, maxBytes = 4096) }
            .getOrDefault(pathCleaned)
            .take(500)
    }

    private fun parseStrictObject(
        raw: String,
        isWrite: Boolean = false,
    ): JSONObject =
        try {
            StrictJsonReader(raw).read() as? JSONObject
                ?: throw ApiException(
                    "服务器返回的数据格式无效",
                    502,
                    retryable = !isWrite,
                    maybeAccepted = isWrite,
                )
        } catch (err: ApiException) {
            throw err
        } catch (_: JSONException) {
            throw ApiException(
                "服务器返回的数据格式无效",
                502,
                retryable = !isWrite,
                maybeAccepted = isWrite,
            )
        } catch (_: IllegalArgumentException) {
            throw ApiException(
                "服务器返回的数据格式无效",
                502,
                retryable = !isWrite,
                maybeAccepted = isWrite,
            )
        }

    private fun extractFastApiDetail(raw: String): String? =
        runCatching {
            val obj = StrictJsonReader(raw).read() as? JSONObject ?: return null
            when (val d = obj.opt("detail")) {
                is String -> d.trim().takeIf { it.isNotEmpty() }
                is JSONObject -> (d.opt("message") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            }
        }.getOrNull()
}

internal fun buildDiagnosticsShareNousRpc(
    consent: DebugShareConsent,
    errorContext: String? = null,
    extraFiles: Map<String, String> = emptyMap(),
    logLines: Int = 200,
): JSONObject {
    if (!consent.isFullyGranted) {
        throw DebugShareConsentRequiredException()
    }
    val params = JSONObject().put("log_lines", logLines.coerceIn(10, 2000))
    if (!errorContext.isNullOrBlank()) {
        params.put("error_context", LocalLogRedactor.redactFailClosed(errorContext, maxBytes = 32_000))
    }
    if (extraFiles.isNotEmpty()) {
        val filesObj = JSONObject()
        extraFiles.forEach { (name, body) ->
            filesObj.put(
                name,
                LocalLogRedactor.redactFailClosed(body, maxBytes = DEBUG_SHARE_MAX_FILE_BYTES, includeBanner = true),
            )
        }
        params.put("extra_files", filesObj)
    }
    return JSONObject()
        .put("method", "diagnostics.share_nous")
        .put("params", params)
}

internal fun parseDiagnosticsShareNousResult(obj: JSONObject): DebugShareOutcome =
    DebugShareOutcome(
        ok = obj.optBoolean("ok", false),
        destination = "nous",
        viewUrl = (obj.opt("view_url") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        uploadId = (obj.opt("upload_id") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        expiresAt = (obj.opt("expires_at") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        redacted = true,
        error = (obj.opt("error") as? String)?.trim()?.takeIf { it.isNotEmpty() },
    )

internal fun parseDebugShareOutcome(obj: JSONObject): DebugShareOutcome {
    val urlsObj = obj.optJSONObject("urls")
    val pasteUrls =
        buildMap {
            if (urlsObj != null) {
                val keys = urlsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = (urlsObj.opt(k) as? String)?.trim()
                    if (!v.isNullOrEmpty()) put(k, v)
                }
            }
        }
    return DebugShareOutcome(
        ok = obj.optBoolean("ok", true),
        destination = (obj.opt("destination") as? String)?.trim().orEmpty().ifEmpty { "nous" },
        viewUrl = (obj.opt("view_url") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        uploadId = (obj.opt("upload_id") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        expiresAt = (obj.opt("expires_at") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        redacted = obj.optBoolean("redacted", true),
        pasteUrls = pasteUrls,
        autoDeleteSeconds = obj.nativeInteger("auto_delete_seconds")?.toInt(),
        error = (obj.opt("error") as? String)?.trim()?.takeIf { it.isNotEmpty() },
    )
}

internal fun parseSystemStatus(obj: JSONObject): SystemStatusSnapshot {
    val compObj = obj.optJSONObject("components")
    val components =
        buildList {
            if (compObj != null) {
                val keys = compObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = compObj.optJSONObject(key) ?: continue
                    val status = (item.opt("status") as? String).orEmpty().ifEmpty { "unknown" }
                    val detail = (item.opt("detail") as? String) ?: (item.opt("message") as? String) ?: ""
                    add(SystemComponentHealth(name = key, status = status, detail = detail))
                }
            }
        }.sortedBy { it.name }
    val platObj = obj.optJSONObject("gateway_platforms")
    val platforms =
        buildMap {
            if (platObj != null) {
                val keys = platObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val raw = platObj.opt(key)
                    val state =
                        when (raw) {
                            is String -> raw
                            is JSONObject -> (raw.opt("state") as? String) ?: (raw.opt("status") as? String) ?: "configured"
                            is Boolean -> if (raw) "connected" else "off"
                            else -> "unknown"
                        }
                    put(key, state)
                }
            }
        }
    return SystemStatusSnapshot(
        version = (obj.opt("version") as? String).orEmpty(),
        releaseDate = (obj.opt("release_date") as? String).orEmpty(),
        overall = (obj.opt("overall") as? String).orEmpty().ifEmpty { "unknown" },
        gatewayRunning = obj.optBoolean("gateway_running", false),
        gatewayState = (obj.opt("gateway_state") as? String).orEmpty(),
        gatewayBusy = obj.optBoolean("gateway_busy", false),
        gatewayDrainable = obj.optBoolean("gateway_drainable", false),
        gatewayMode = (obj.opt("gateway_mode") as? String).orEmpty(),
        gatewayExitReason = (obj.opt("gateway_exit_reason") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        gatewayHeartbeatStaleSeconds = obj.nativeInteger("gateway_heartbeat_stale_s")?.toInt(),
        gatewaySharedWith = obj.optJSONArray("gateway_shared_with").toOpsStringList(),
        activeAgents = obj.nativeInteger("active_agents")?.toInt() ?: 0,
        activeSessions = obj.nativeInteger("active_sessions")?.toInt() ?: 0,
        configFileTooling = obj.optBoolean("config_file_tooling", true),
        canUpdateHermes = obj.optBoolean("can_update_hermes", false),
        authRequired = obj.optBoolean("auth_required", false),
        nousSessionValid = obj.optBoolean("nous_session_valid", false),
        profiles = obj.optJSONArray("profiles").toOpsStringList(),
        parkedProfiles = obj.optJSONArray("parked_profiles").toOpsStringList(),
        components = components,
        gatewayPlatforms = platforms,
    )
}

internal fun parseSystemHostStats(obj: JSONObject): SystemHostStats {
    val memObj = obj.optJSONObject("memory")
    val memory =
        memObj?.let {
            SystemMemoryStats(
                totalBytes = it.nativeInteger("total") ?: 0L,
                usedBytes = it.nativeInteger("used") ?: 0L,
                availableBytes = it.nativeInteger("available") ?: 0L,
                percent = (it.opt("percent") as? Number)?.toDouble() ?: 0.0,
            )
        }
    val diskObj = obj.optJSONObject("disk")
    val disk =
        diskObj?.let {
            SystemDiskStats(
                totalBytes = it.nativeInteger("total") ?: 0L,
                usedBytes = it.nativeInteger("used") ?: 0L,
                freeBytes = it.nativeInteger("free") ?: 0L,
                percent = (it.opt("percent") as? Number)?.toDouble() ?: 0.0,
            )
        }
    val procObj = obj.optJSONObject("process")
    val process =
        procObj?.let {
            SystemProcessStats(
                pid = it.nativeInteger("pid")?.toInt() ?: 0,
                rssBytes = it.nativeInteger("rss") ?: 0L,
                createTimeSeconds = it.nativeInteger("create_time") ?: 0L,
                numThreads = it.nativeInteger("num_threads")?.toInt() ?: 0,
            )
        }
    val loadArr = obj.optJSONArray("load_avg")
    val loadAvg =
        buildList {
            if (loadArr != null) {
                for (i in 0 until loadArr.length()) {
                    val v = (loadArr.opt(i) as? Number)?.toDouble()
                    if (v != null && v.isFinite()) add(v)
                }
            }
        }
    return SystemHostStats(
        system = (obj.opt("system") as? String).orEmpty(),
        release = (obj.opt("release") as? String).orEmpty(),
        arch = (obj.opt("arch") as? String).orEmpty(),
        hostname = (obj.opt("hostname") as? String).orEmpty(),
        pythonVersion = (obj.opt("python_version") as? String).orEmpty(),
        hermesVersion = (obj.opt("hermes_version") as? String).orEmpty(),
        cpuCount = obj.nativeInteger("cpu_count")?.toInt(),
        cpuPercent = (obj.opt("cpu_percent") as? Number)?.toDouble()?.takeIf { it.isFinite() },
        loadAvg = loadAvg,
        uptimeSeconds = obj.nativeInteger("uptime_seconds"),
        memory = memory,
        disk = disk,
        process = process,
        psutilAvailable = obj.optBoolean("psutil", false),
    )
}

private fun parseActionReceipt(
    obj: JSONObject,
    defaultName: String,
): SpawnedActionReceipt =
    SpawnedActionReceipt(
        ok = obj.optBoolean("ok", true),
        pid = obj.nativeInteger("pid")?.toInt(),
        name = (obj.opt("name") as? String).orEmpty().ifEmpty { defaultName },
        actionId = (obj.opt("action_id") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        archive = (obj.opt("archive") as? String)?.trim()?.takeIf { it.isNotEmpty() },
        replayed = obj.optBoolean("replayed", false),
        uploadedBytes = obj.nativeInteger("uploaded_bytes"),
    )

internal fun parseDiagnosticFindings(lines: List<String>): List<DiagnosticFinding> =
    lines
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .mapNotNull { line ->
            val lower = line.lowercase(Locale.US)
            val severity =
                when {
                    line.startsWith("✗") || "[fail]" in lower || "[error]" in lower || "critical" in lower ->
                        if ("critical" in lower) DiagnosticSeverity.CRITICAL else DiagnosticSeverity.ERROR
                    line.startsWith("⚠") || "[warn]" in lower || "warning:" in lower -> DiagnosticSeverity.WARNING
                    line.startsWith("✓") || "[ok]" in lower || "[pass]" in lower -> DiagnosticSeverity.PASS
                    else -> DiagnosticSeverity.INFO
                }
            if (severity == DiagnosticSeverity.INFO && line.length < 4) return@mapNotNull null
            val hint =
                when {
                    "permission" in lower || "chmod" in lower -> "检查配置文件或密钥文件权限（建议 0600）"
                    "api_key" in lower || "not configured" in lower -> "在模型提供商设置中补全或验证凭据"
                    "gateway" in lower && "not running" in lower -> "尝试在服务控制区启动或重启 Hermes Gateway"
                    else -> null
                }
            DiagnosticFinding(
                severity = severity,
                title = line.take(80),
                detail = line,
                fixHint = hint,
            )
        }

private val logTsRegex = Regex("""(\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(?:[.,]\d+)?)""")
private val logLevelRegex = Regex("""\s(DEBUG|INFO|WARNING|ERROR|CRITICAL)\s""")
private val logComponentRegex = Regex("""\s(?:DEBUG|INFO|WARNING|ERROR|CRITICAL)(?:\s+\[[^\]]*])?\s+([^\s:]+):""")
private val logTaskRefRegex = Regex("""\[((?:sess|job|run|cron|task)[_\-A-Za-z0-9]+)]""")

internal fun parseLogLines(rawLines: List<String>): List<ParsedLogEntry> {
    var carryLevel = LogLevelFilter.INFO
    var carryComponent: String? = null
    var carryTaskRef: String? = null
    return rawLines.mapIndexed { idx, raw ->
        val clean = raw.trimEnd('\r', '\n')
        val ts = logTsRegex.find(clean)?.groupValues?.get(1)
        val levelMatch = logLevelRegex.find(clean)?.groupValues?.get(1)
        val level =
            when (levelMatch) {
                "DEBUG" -> LogLevelFilter.DEBUG
                "INFO" -> LogLevelFilter.INFO
                "WARNING" -> LogLevelFilter.WARNING
                "ERROR", "CRITICAL" -> LogLevelFilter.ERROR
                else -> if (ts != null) LogLevelFilter.INFO else carryLevel
            }
        val comp = logComponentRegex.find(clean)?.groupValues?.get(1) ?: if (ts == null) carryComponent else null
        val ref = logTaskRefRegex.find(clean)?.groupValues?.get(1) ?: if (ts == null) carryTaskRef else null
        if (ts != null) {
            carryLevel = level
            carryComponent = comp
            carryTaskRef = ref
        }
        ParsedLogEntry(
            index = idx,
            timestamp = ts,
            level = level,
            component = comp,
            relatedTaskRef = ref,
            message = clean,
            rawLine = clean,
        )
    }
}

internal fun formatLogEntriesForAiAnalysis(
    file: ServerLogFile,
    entries: List<ParsedLogEntry>,
): String {
    val rawBody = entries.joinToString("\n") { it.rawLine }
    val redacted = LocalLogRedactor.redactFailClosed(rawBody, maxBytes = 64_000, includeBanner = true)
    return buildString {
        appendLine("请帮我分析以下来自 `${file.displayName}` 日志的脱敏片段，定位报错原因并给出修复建议：")
        appendLine()
        appendLine("```log")
        appendLine(redacted)
        appendLine("```")
    }.trim()
}

internal fun formatByteSize(bytes: Long?): String {
    if (bytes == null || bytes < 0L) return "暂无"
    return when {
        bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

private fun JSONArray?.toOpsStringList(): List<String> {
    if (this == null) return emptyList()
    return buildList {
        for (i in 0 until length()) {
            val v = (opt(i) as? String)
            if (v != null) add(v)
        }
    }
}
