package app.hermes.android

import androidx.compose.runtime.Immutable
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

private const val MAX_LOCAL_MODELS_HTTP_BYTES: Long = 2L * 1024L * 1024L
private val LOCAL_MODELS_JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

private val localModelsSkippedKeys: Set<String> =
    setOf(
        "api_key",
        "token",
        "access_token",
        "refresh_token",
        "secret",
        "password",
        "authorization",
        "cookie",
    )

internal enum class LocalServerAction(
    val wireValue: String,
    val label: String,
) {
    START("start", "启动本地服务"),
    STOP("stop", "停止本地服务"),
}

internal enum class HfFitVerdict(
    val wireValue: String,
    val label: String,
) {
    FITS_GPU("fits-gpu", "适合显存"),
    NEEDS_RAM("needs-ram", "需系统内存"),
    TOO_BIG("too-big", "超出容量"),
    UNKNOWN("unknown", "待探测"),
    ;

    companion object {
        fun fromWire(value: String?): HfFitVerdict =
            when (value?.trim()?.lowercase()) {
                "fits-gpu" -> FITS_GPU
                "needs-ram" -> NEEDS_RAM
                "too-big" -> TOO_BIG
                else -> UNKNOWN
            }
    }
}

@Immutable
internal data class LocalModelLoadProgress(
    val stage: String,
    val value: Double? = null,
    val percent: Int? = null,
)

@Immutable
internal data class LocalModelPlacement(
    val window: Int? = null,
    val windowLabel: String? = null,
    val spilled: Boolean = false,
    val grantedWindow: Int? = null,
    val grantedWindowLabel: String? = null,
)

@Immutable
internal data class StagedLocalModel(
    val id: String,
    val sizeBytes: Long,
    val sizeLabel: String,
)

@Immutable
internal data class LocalModelsStatus(
    val supported: Boolean = true,
    val enabled: Boolean = false,
    val tag: String = "",
    val configuredTag: String = "",
    val updateAvailable: Boolean = false,
    val runtimeInstalled: Boolean = false,
    val runtimeBackend: String? = null,
    val serverRunning: Boolean = false,
    val serverBaseUrl: String? = null,
    val activeModelId: String? = null,
    val loadedModels: Map<String, String> = emptyMap(),
    val loading: Map<String, LocalModelLoadProgress> = emptyMap(),
    val placement: Map<String, LocalModelPlacement> = emptyMap(),
    val models: List<StagedLocalModel> = emptyList(),
    val modelsDir: String = "",
)

@Immutable
internal data class LocalModelsHardware(
    val uma: Boolean = false,
    val vramTotalBytes: Long = 0L,
    val vramUsableBytes: Long = 0L,
    val ramTotalBytes: Long = 0L,
    val ramAvailableBytes: Long = 0L,
    val vramLabel: String = "",
    val gpuName: String? = null,
    val gpuUtilPercent: Int? = null,
    val vramUsedBytes: Long? = null,
)

@Immutable
internal data class LocalCatalogModel(
    val id: String,
    val displayName: String,
    val description: String,
    val nativeContext: Int,
    val nativeContextLabel: String,
    val recommended: Boolean = false,
    val recommendedReason: String? = null,
    val downloaded: Boolean = false,
    val downloadedModelId: String? = null,
    val downloadedQuant: String? = null,
    val mtp: Boolean = false,
    val vision: Boolean = false,
    val needsEngine: Boolean = false,
    val minEngine: String? = null,
    val fits: Boolean = false,
    val modelId: String? = null,
    val quant: String? = null,
    val quantValidated: Boolean = false,
    val sizeBytes: Long = 0L,
    val sizeLabel: String = "",
    val variantCount: Int = 0,
    val quantReason: String? = null,
    val startWindow: Int? = null,
    val startWindowLabel: String? = null,
    val spilled: Boolean = false,
    val fitSummary: String = "",
    val fitDetail: String? = null,
)

@Immutable
internal data class LocalModelJob(
    val jobId: String,
    val kind: String,
    val target: String,
    val modelId: String? = null,
    val status: String,
    val phase: String,
    val detail: String = "",
    val totalBytes: Long? = null,
    val doneBytes: Long = 0L,
    val startedAt: Double = 0.0,
    val error: String? = null,
    val pauseRequested: Boolean = false,
    val canPause: Boolean = false,
    val canResume: Boolean = false,
    val percent: Int? = null,
    val bytesPerSec: Double? = null,
    val etaSeconds: Int? = null,
) {
    val isActive: Boolean
        get() = status == "running" || status == "paused"
}

@Immutable
internal data class RuntimeInstallReceipt(
    val jobId: String,
    val backend: String,
    val tag: String,
)

@Immutable
internal data class LocalModelDownloadReceipt(
    val jobId: String?,
    val modelId: String,
    val alreadyDownloaded: Boolean = false,
)

@Immutable
internal data class LocalModelsQuickstartReceipt(
    val jobId: String,
    val modelId: String,
    val displayName: String,
    val needsRuntime: Boolean,
    val needsDownload: Boolean,
    val downloadBytes: Long,
)

@Immutable
internal data class HfModelSearchHit(
    val repo: String,
    val downloads: Long,
    val likes: Long,
    val updated: String,
    val gated: Boolean,
)

@Immutable
internal data class HfRepoFileGroup(
    val label: String,
    val paths: List<String>,
    val totalBytes: Long,
    val fit: HfFitVerdict,
)

@Immutable
internal data class LocalModelSideloadResult(
    val ok: Boolean,
    val modelId: String,
    val alreadyPresent: Boolean = false,
    val companions: List<String> = emptyList(),
)

internal fun isValidLocalModelId(modelId: String): Boolean {
    val trimmed = modelId.trim()
    return trimmed.isNotEmpty() &&
        trimmed.length <= 256 &&
        trimmed != "." &&
        trimmed != ".." &&
        '/' !in trimmed &&
        '\\' !in trimmed &&
        trimmed.none(Char::isISOControl)
}

internal fun isValidLocalJobId(jobId: String): Boolean {
    val trimmed = jobId.trim()
    return trimmed.isNotEmpty() &&
        trimmed.length <= 64 &&
        trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' }
}

internal fun isValidHfRepoId(repo: String): Boolean {
    val trimmed = repo.trim()
    val parts = trimmed.split('/')
    return parts.size == 2 &&
        parts.all { part ->
            part.isNotEmpty() &&
                part != "." &&
                part != ".." &&
                part.none(Char::isISOControl) &&
                part.none(Char::isWhitespace)
        }
}

internal fun formatTransferRate(bytesPerSec: Double?): String? {
    val rate = bytesPerSec?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    return when {
        rate >= 1024.0 * 1024.0 -> String.format(java.util.Locale.US, "%.1f MB/s", rate / (1024.0 * 1024.0))
        rate >= 1024.0 -> String.format(java.util.Locale.US, "%.0f KB/s", rate / 1024.0)
        else -> String.format(java.util.Locale.US, "%.0f B/s", rate)
    }
}

internal fun formatEtaDuration(etaSeconds: Int?): String? {
    val total = etaSeconds?.takeIf { it >= 0 } ?: return null
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return when {
        hours > 0 -> "${hours}h ${minutes}m"
        minutes > 0 -> "${minutes}m ${seconds}s"
        else -> "${seconds}s"
    }
}

internal fun formatLocalModelBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val gib = 1024.0 * 1024.0 * 1024.0
    val mib = 1024.0 * 1024.0
    return when {
        bytes >= gib -> String.format(java.util.Locale.US, "%.1f GB", bytes / gib)
        bytes >= mib -> String.format(java.util.Locale.US, "%.1f MB", bytes / mib)
        else -> "${bytes / 1024L} KB"
    }
}

/**
 * Full client for upstream Hermes v1.0.8 `/api/local-models/{route}` (`hermes_cli/web_routers/local_models.py`):
 * managed `llama.cpp` runtime status, hardware budget, curated catalog, quickstart, download pause/resume,
 * server start/stop, model eject/activate/delete, Hugging Face GGUF search/files/download, and local sideload.
 */
internal class LocalModelsClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val profile: String? = null,
) {
    init {
        val loopback = origin.host in setOf("127.0.0.1", "localhost", "::1", "[::1]")
        require((origin.isHttps || loopback) && origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(origin.username.isEmpty() && origin.password.isEmpty())
    }

    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    suspend fun fetchStatus(beforeSend: () -> Unit = {}): LocalModelsStatus {
        val raw = getJsonOrNullIfUnsupported("/api/local-models/status", beforeSend = beforeSend)
            ?: return LocalModelsStatus(supported = false)
        return parseLocalModelsStatus(raw)
    }

    suspend fun fetchHardware(beforeSend: () -> Unit = {}): LocalModelsHardware {
        val raw = getJson("/api/local-models/hardware", beforeSend = beforeSend)
        return parseLocalModelsHardware(raw)
    }

    suspend fun fetchCatalog(beforeSend: () -> Unit = {}): List<LocalCatalogModel> {
        val raw = getJson("/api/local-models/catalog", beforeSend = beforeSend)
        val array = raw.optJSONArray("models") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { add(parseLocalCatalogModel(it)) }
            }
        }
    }

    suspend fun installRuntime(
        backend: String? = null,
        beforeSend: () -> Unit = {},
    ): RuntimeInstallReceipt {
        val body =
            JSONObject().apply {
                backend?.trim()?.takeIf { it.isNotEmpty() }?.let { put("backend", it) }
            }
        val raw =
            postJson(
                path = "/api/local-models/runtime/install",
                body = body,
                includeProfile = true,
                beforeSend = beforeSend,
            )
        return RuntimeInstallReceipt(
            jobId = raw.requireNonBlankString("job_id"),
            backend = raw.optString("backend").trim(),
            tag = raw.optString("tag").trim(),
        )
    }

    suspend fun startDownload(
        modelId: String,
        beforeSend: () -> Unit = {},
    ): LocalModelDownloadReceipt {
        val trimmed = modelId.trim()
        require(isValidLocalModelId(trimmed)) { "模型标识无效" }
        val raw =
            postJson(
                path = "/api/local-models/download",
                body = JSONObject().put("model_id", trimmed),
                beforeSend = beforeSend,
            )
        return LocalModelDownloadReceipt(
            jobId = raw.optStringOrNull("job_id"),
            modelId = raw.optString("model_id").ifBlank { trimmed },
            alreadyDownloaded = raw.optBoolean("already_downloaded", false),
        )
    }

    suspend fun pauseDownload(
        jobId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val trimmed = jobId.trim()
        require(isValidLocalJobId(trimmed)) { "任务标识无效" }
        val raw =
            postJson(
                path = "/api/local-models/download/pause",
                body = JSONObject().put("job_id", trimmed),
                beforeSend = beforeSend,
            )
        return raw.optBoolean("paused", false)
    }

    suspend fun resumeDownload(
        jobId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val trimmed = jobId.trim()
        require(isValidLocalJobId(trimmed)) { "任务标识无效" }
        val raw =
            postJson(
                path = "/api/local-models/download/resume",
                body = JSONObject().put("job_id", trimmed),
                beforeSend = beforeSend,
            )
        return raw.optBoolean("resumed", false)
    }

    suspend fun deleteModel(
        modelId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val trimmed = modelId.trim()
        require(isValidLocalModelId(trimmed)) { "模型标识无效" }
        val url =
            origin
                .newBuilder()
                .addPathSegments("api/local-models/models")
                .addPathSegment(trimmed)
                .build()
        val raw = executeJson(method = "DELETE", url = url, body = null, beforeSend = beforeSend)
        return raw.optBoolean("ok", true)
    }

    suspend fun startQuickstart(
        modelId: String? = null,
        beforeSend: () -> Unit = {},
    ): LocalModelsQuickstartReceipt {
        val cleanId = modelId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanId != null) require(isValidLocalModelId(cleanId)) { "模型标识无效" }
        val body =
            JSONObject().apply {
                if (cleanId != null) put("model_id", cleanId)
            }
        val raw =
            postJson(
                path = "/api/local-models/quickstart",
                body = body,
                includeProfile = true,
                beforeSend = beforeSend,
            )
        return LocalModelsQuickstartReceipt(
            jobId = raw.requireNonBlankString("job_id"),
            modelId = raw.optString("model_id").ifBlank { cleanId.orEmpty() },
            displayName = raw.optString("display_name"),
            needsRuntime = raw.optBoolean("needs_runtime", false),
            needsDownload = raw.optBoolean("needs_download", false),
            downloadBytes = raw.optLong("download_bytes", 0L).coerceAtLeast(0L),
        )
    }

    suspend fun controlServer(
        action: LocalServerAction,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val raw =
            postJson(
                path = "/api/local-models/server",
                body = JSONObject().put("action", action.wireValue),
                beforeSend = beforeSend,
            )
        return raw.optBoolean("ok", false)
    }

    suspend fun ejectModel(
        modelId: String,
        beforeSend: () -> Unit = {},
    ): Boolean {
        val trimmed = modelId.trim()
        require(isValidLocalModelId(trimmed)) { "模型标识无效" }
        val raw =
            postJson(
                path = "/api/local-models/eject",
                body = JSONObject().put("model_id", trimmed),
                beforeSend = beforeSend,
            )
        return raw.optBoolean("ok", false)
    }

    suspend fun activateModel(
        modelId: String,
        beforeSend: () -> Unit = {},
    ): String {
        val trimmed = modelId.trim()
        require(isValidLocalModelId(trimmed)) { "模型标识无效" }
        val raw =
            postJson(
                path = "/api/local-models/activate",
                body = JSONObject().put("model_id", trimmed),
                includeProfile = true,
                beforeSend = beforeSend,
            )
        return raw.requireNonBlankString("job_id")
    }

    suspend fun fetchJobs(beforeSend: () -> Unit = {}): List<LocalModelJob> {
        val raw = getJson("/api/local-models/jobs", beforeSend = beforeSend)
        val array = raw.optJSONArray("jobs") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.let { add(parseLocalModelJob(it)) }
            }
        }
    }

    suspend fun fetchJob(
        jobId: String,
        beforeSend: () -> Unit = {},
    ): LocalModelJob {
        val trimmed = jobId.trim()
        require(isValidLocalJobId(trimmed)) { "任务标识无效" }
        val url =
            origin
                .newBuilder()
                .addPathSegments("api/local-models/jobs")
                .addPathSegment(trimmed)
                .build()
        return parseLocalModelJob(executeJson(method = "GET", url = url, body = null, beforeSend = beforeSend))
    }

    suspend fun searchHuggingFace(
        query: String,
        limit: Int = 20,
        beforeSend: () -> Unit = {},
    ): List<HfModelSearchHit> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return emptyList()
        val url =
            origin
                .newBuilder()
                .addPathSegments("api/local-models/search")
                .addQueryParameter("q", trimmed)
                .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
                .build()
        val raw = executeJson(method = "GET", url = url, body = null, beforeSend = beforeSend)
        val array = raw.optJSONArray("hits") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val repo = item.optString("repo").trim()
                if (repo.isEmpty()) continue
                add(
                    HfModelSearchHit(
                        repo = repo,
                        downloads = item.optLong("downloads", 0L).coerceAtLeast(0L),
                        likes = item.optLong("likes", 0L).coerceAtLeast(0L),
                        updated = item.optString("updated"),
                        gated = item.optBoolean("gated", false),
                    ),
                )
            }
        }
    }

    suspend fun fetchHuggingFaceRepoFiles(
        repo: String,
        beforeSend: () -> Unit = {},
    ): List<HfRepoFileGroup> {
        val trimmed = repo.trim()
        require(isValidHfRepoId(trimmed)) { "Hugging Face 仓库格式无效" }
        val url =
            origin
                .newBuilder()
                .addPathSegments("api/local-models/search/files")
                .addQueryParameter("repo", trimmed)
                .build()
        val raw = executeJson(method = "GET", url = url, body = null, beforeSend = beforeSend)
        val array = raw.optJSONArray("files") ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val pathsArray = item.optJSONArray("paths") ?: continue
                val paths =
                    buildList(pathsArray.length()) {
                        for (i in 0 until pathsArray.length()) {
                            pathsArray.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                        }
                    }
                if (paths.isEmpty()) continue
                add(
                    HfRepoFileGroup(
                        label = item.optString("label").ifBlank { paths.first() },
                        paths = paths,
                        totalBytes = item.optLong("total_bytes", 0L).coerceAtLeast(0L),
                        fit = HfFitVerdict.fromWire(item.optString("fit")),
                    ),
                )
            }
        }
    }

    suspend fun downloadBrowsedModel(
        repo: String,
        paths: List<String>,
        beforeSend: () -> Unit = {},
    ): LocalModelDownloadReceipt {
        val trimmedRepo = repo.trim()
        require(isValidHfRepoId(trimmedRepo)) { "Hugging Face 仓库格式无效" }
        val ggufPaths =
            paths
                .map(String::trim)
                .filter { it.lowercase().endsWith(".gguf") && !it.startsWith("/") && ".." !in it.split('/') }
        require(ggufPaths.isNotEmpty()) { "至少选择一个 .gguf 模型文件" }
        val body =
            JSONObject()
                .put("repo", trimmedRepo)
                .put("paths", JSONArray(ggufPaths))
        val raw =
            postJson(
                path = "/api/local-models/download-browsed",
                body = body,
                beforeSend = beforeSend,
            )
        return LocalModelDownloadReceipt(
            jobId = raw.optStringOrNull("job_id"),
            modelId = raw.optString("model_id"),
            alreadyDownloaded = raw.optBoolean("already_downloaded", false),
        )
    }

    suspend fun sideloadModel(
        path: String,
        beforeSend: () -> Unit = {},
    ): LocalModelSideloadResult {
        val trimmed = path.trim()
        require(trimmed.lowercase().endsWith(".gguf") && trimmed.none(Char::isISOControl)) {
            "请提供有效的 .gguf 文件路径"
        }
        val raw =
            postJson(
                path = "/api/local-models/sideload",
                body = JSONObject().put("path", trimmed),
                beforeSend = beforeSend,
            )
        val companionsArray = raw.optJSONArray("companions")
        val companions =
            buildList {
                if (companionsArray != null) {
                    for (index in 0 until companionsArray.length()) {
                        companionsArray.optString(index).trim().takeIf { it.isNotEmpty() }?.let(::add)
                    }
                }
            }
        return LocalModelSideloadResult(
            ok = raw.optBoolean("ok", true),
            modelId = raw.optString("model_id"),
            alreadyPresent = raw.optBoolean("already_present", false),
            companions = companions,
        )
    }

    private suspend fun getJson(
        path: String,
        beforeSend: () -> Unit,
    ): JSONObject {
        val url = requireNotNull(origin.resolve(path))
        return executeJson(method = "GET", url = url, body = null, beforeSend = beforeSend)
    }

    private suspend fun getJsonOrNullIfUnsupported(
        path: String,
        beforeSend: () -> Unit,
    ): JSONObject? {
        val url = requireNotNull(origin.resolve(path))
        return try {
            executeJson(method = "GET", url = url, body = null, beforeSend = beforeSend)
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405, 501)) null else throw error
        }
    }

    private suspend fun postJson(
        path: String,
        body: JSONObject,
        includeProfile: Boolean = false,
        beforeSend: () -> Unit,
    ): JSONObject {
        val base = requireNotNull(origin.resolve(path))
        val url =
            if (includeProfile) {
                base
                    .newBuilder()
                    .apply {
                        profile?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("profile", it) }
                    }.build()
            } else {
                base
            }
        return executeJson(method = "POST", url = url, body = body, beforeSend = beforeSend)
    }

    private suspend fun executeJson(
        method: String,
        url: HttpUrl,
        body: JSONObject?,
        beforeSend: () -> Unit,
    ): JSONObject {
        val requestBody = body?.let { OneShotRequestBody(it.toString().encodeToByteArray(), LOCAL_MODELS_JSON_MEDIA_TYPE) }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        beforeSend()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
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
                            Result.failure(
                                ApiException(
                                    message = "无法连接本地模型服务",
                                    retryable = method == "GET",
                                    maybeAccepted = method != "GET",
                                ),
                            ),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { res ->
                                    val rawText = readBoundedUtf8(res)
                                    if (!res.isSuccessful) {
                                        val detail = extractLocalModelsErrorDetail(rawText)
                                        throw ApiException(
                                            message = detail ?: localModelsHttpErrorMessage(res.code),
                                            httpCode = res.code,
                                            retryable = res.code == 429 || res.code in 500..599,
                                        )
                                    }
                                    if (res.code == 204 || (method == "DELETE" && rawText.isBlank())) {
                                        return@use JSONObject().put("ok", true)
                                    }
                                    StrictJsonReader(rawText, skipKeys = localModelsSkippedKeys).read() as? JSONObject
                                        ?: throw ApiException("本地模型响应格式无效", 502)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("本地模型响应格式无效", 502)
                                    is IOException -> throw ApiException("读取本地模型响应失败", 503, retryable = method == "GET")
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private fun readBoundedUtf8(response: Response): String {
        val source = response.body.source()
        if (response.body.contentLength() > MAX_LOCAL_MODELS_HTTP_BYTES ||
            source.request(MAX_LOCAL_MODELS_HTTP_BYTES + 1)
        ) {
            throw ApiException("本地模型响应过大", 502)
        }
        return Charsets.UTF_8
            .newDecoder()
            .decode(ByteBuffer.wrap(source.readByteArray()))
            .toString()
    }
}

private val LOCAL_MODELS_HOST_PATH_REGEX =
    Regex("""(?:[A-Za-z]:\\[^\s"']+|/(?:home|Users|root|var|tmp|opt|etc|srv|mnt)/[^\s"']+)""")
private val LOCAL_MODELS_SECRET_REGEX =
    Regex("""(?i)(?:bearer\s+[A-Za-z0-9._\-+/=]+|(?:api[_-]?key|token|secret|password)\s*[:=]\s*["']?[^\s"',;]+["']?)""")

internal fun sanitizeLocalModelsErrorText(raw: String): String =
    raw
        .trim()
        .replace(LOCAL_MODELS_SECRET_REGEX, "[REDACTED]")
        .replace(LOCAL_MODELS_HOST_PATH_REGEX, "<path>")
        .take(300)

private fun extractLocalModelsErrorDetail(raw: String): String? =
    runCatching {
        val json = StrictJsonReader(raw, skipKeys = localModelsSkippedKeys).read() as? JSONObject
        val detail =
            json?.optString("detail")?.trim()?.takeIf { it.isNotEmpty() }
                ?: json?.optString("error")?.trim()?.takeIf { it.isNotEmpty() }
        detail?.let(::sanitizeLocalModelsErrorText)
    }.getOrNull()

private fun localModelsHttpErrorMessage(code: Int): String =
    when (code) {
        400, 422 -> "请求参数无效"
        401 -> "登录状态已失效，请重新登录"
        403 -> "当前账号无权管理本地模型"
        404 -> "未找到对应的本地模型或任务"
        409 -> "当前状态不允许执行此操作"
        502, 503 -> "本地模型服务暂不可用"
        else -> "本地模型请求失败（HTTP $code）"
    }

internal fun parseLocalModelsStatus(json: JSONObject): LocalModelsStatus {
    val loadedObj = json.optJSONObject("loaded_models")
    val loaded =
        buildMap {
            if (loadedObj != null) {
                val keys = loadedObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, loadedObj.optString(key, "unknown"))
                }
            }
        }
    val loadingObj = json.optJSONObject("loading")
    val loading =
        buildMap {
            if (loadingObj != null) {
                val keys = loadingObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = loadingObj.optJSONObject(key) ?: continue
                    put(
                        key,
                        LocalModelLoadProgress(
                            stage = item.optString("stage"),
                            value = item.optDoubleOrNull("value"),
                            percent = item.optIntOrNull("percent"),
                        ),
                    )
                }
            }
        }
    val placementObj = json.optJSONObject("placement")
    val placement =
        buildMap {
            if (placementObj != null) {
                val keys = placementObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = placementObj.optJSONObject(key) ?: continue
                    put(
                        key,
                        LocalModelPlacement(
                            window = item.optIntOrNull("window"),
                            windowLabel = item.optStringOrNull("window_label"),
                            spilled = item.optBoolean("spilled", false),
                            grantedWindow = item.optIntOrNull("granted_window"),
                            grantedWindowLabel = item.optStringOrNull("granted_window_label"),
                        ),
                    )
                }
            }
        }
    val modelsArray = json.optJSONArray("models")
    val models =
        buildList {
            if (modelsArray != null) {
                for (index in 0 until modelsArray.length()) {
                    val item = modelsArray.optJSONObject(index) ?: continue
                    val id = item.optString("id").trim()
                    if (id.isEmpty()) continue
                    add(
                        StagedLocalModel(
                            id = id,
                            sizeBytes = item.optLong("size_bytes", 0L).coerceAtLeast(0L),
                            sizeLabel = item.optString("size_label"),
                        ),
                    )
                }
            }
        }
    return LocalModelsStatus(
        supported = true,
        enabled = json.optBoolean("enabled", false),
        tag = json.optString("tag"),
        configuredTag = json.optString("configured_tag"),
        updateAvailable = json.optBoolean("update_available", false),
        runtimeInstalled = json.optBoolean("runtime_installed", false),
        runtimeBackend = json.optStringOrNull("runtime_backend"),
        serverRunning = json.optBoolean("server_running", false),
        serverBaseUrl = json.optStringOrNull("server_base_url"),
        activeModelId = json.optStringOrNull("active_model_id"),
        loadedModels = loaded,
        loading = loading,
        placement = placement,
        models = models,
        modelsDir = json.optString("models_dir"),
    )
}

internal fun parseLocalModelsHardware(json: JSONObject): LocalModelsHardware =
    LocalModelsHardware(
        uma = json.optBoolean("uma", false),
        vramTotalBytes = json.optLong("vram_total_bytes", 0L).coerceAtLeast(0L),
        vramUsableBytes = json.optLong("vram_usable_bytes", 0L).coerceAtLeast(0L),
        ramTotalBytes = json.optLong("ram_total_bytes", 0L).coerceAtLeast(0L),
        ramAvailableBytes = json.optLong("ram_available_bytes", 0L).coerceAtLeast(0L),
        vramLabel = json.optString("vram_label"),
        gpuName = json.optStringOrNull("gpu_name"),
        gpuUtilPercent = json.optIntOrNull("gpu_util_percent"),
        vramUsedBytes = json.optLongOrNull("vram_used_bytes"),
    )

internal fun parseLocalCatalogModel(json: JSONObject): LocalCatalogModel =
    LocalCatalogModel(
        id = json.optString("id"),
        displayName = json.optString("display_name").ifBlank { json.optString("id") },
        description = json.optString("description"),
        nativeContext = json.optInt("native_context", 0),
        nativeContextLabel = json.optString("native_context_label"),
        recommended = json.optBoolean("recommended", false),
        recommendedReason = json.optStringOrNull("recommended_reason"),
        downloaded = json.optBoolean("downloaded", false),
        downloadedModelId = json.optStringOrNull("downloaded_model_id"),
        downloadedQuant = json.optStringOrNull("downloaded_quant"),
        mtp = json.optBoolean("mtp", false),
        vision = json.optBoolean("vision", false),
        needsEngine = json.optBoolean("needs_engine", false),
        minEngine = json.optStringOrNull("min_engine"),
        fits = json.optBoolean("fits", false),
        modelId = json.optStringOrNull("model_id"),
        quant = json.optStringOrNull("quant"),
        quantValidated = json.optBoolean("quant_validated", false),
        sizeBytes = json.optLong("size_bytes", 0L).coerceAtLeast(0L),
        sizeLabel = json.optString("size_label"),
        variantCount = json.optInt("variant_count", 0),
        quantReason = json.optStringOrNull("quant_reason"),
        startWindow = json.optIntOrNull("start_window"),
        startWindowLabel = json.optStringOrNull("start_window_label"),
        spilled = json.optBoolean("spilled", false),
        fitSummary = json.optString("fit_summary"),
        fitDetail = json.optStringOrNull("fit_detail"),
    )

internal fun parseLocalModelJob(json: JSONObject): LocalModelJob =
    LocalModelJob(
        jobId = json.optString("job_id"),
        kind = json.optString("kind"),
        target = json.optString("target"),
        modelId = json.optStringOrNull("model_id"),
        status = json.optString("status", "running"),
        phase = json.optString("phase"),
        detail = json.optString("detail"),
        totalBytes = json.optLongOrNull("total_bytes"),
        doneBytes = json.optLong("done_bytes", 0L).coerceAtLeast(0L),
        startedAt = json.optDouble("started_at", 0.0).takeIf(Double::isFinite) ?: 0.0,
        error = json.optStringOrNull("error"),
        pauseRequested = json.optBoolean("pause_requested", false),
        canPause = json.optBoolean("can_pause", false),
        canResume = json.optBoolean("can_resume", false),
        percent = json.optIntOrNull("percent"),
        bytesPerSec = json.optDoubleOrNull("bytes_per_sec"),
        etaSeconds = json.optIntOrNull("eta_seconds"),
    )

private fun JSONObject.optStringOrNull(key: String): String? {
    if (isNull(key)) return null
    return optString(key).trim().takeIf { it.isNotEmpty() }
}

private fun JSONObject.requireNonBlankString(key: String): String =
    optStringOrNull(key) ?: throw ApiException("响应缺少字段 $key", 502)

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (isNull(key) || !has(key)) null else opt(key)?.let { (it as? Number)?.toInt() }

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (isNull(key) || !has(key)) null else opt(key)?.let { (it as? Number)?.toLong() }

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (isNull(key) || !has(key)) null else opt(key)?.let { (it as? Number)?.toDouble()?.takeIf(Double::isFinite) }
