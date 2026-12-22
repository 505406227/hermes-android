package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val MAX_WORKSPACE_JSON_BYTES: Long = 8L * 1024L * 1024L
internal const val MAX_WORKSPACE_TEXT_EDIT_BYTES: Int = 4 * 1024 * 1024
internal const val MAX_WORKSPACE_DOWNLOAD_BYTES: Long = 32L * 1024L * 1024L
internal const val MAX_WORKSPACE_UPLOAD_BYTES: Long = 32L * 1024L * 1024L

private val workspaceJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val workspaceBinaryMediaType = "application/octet-stream".toMediaType()

private val workspaceRuleFileNames =
    setOf(
        ".hermes.md",
        "HERMES.md",
        "AGENTS.override.md",
        "AGENTS.md",
        "agents.md",
        "CLAUDE.md",
        "claude.md",
        ".cursorrules",
    )

/** Explicit origin provenance for every remote/workspace file or artifact. */
@Immutable
internal data class WorkspaceFileProvenance(
    val serverOrigin: String,
    val serverLabel: String = "",
    val profile: String,
    val sessionId: String? = null,
    val path: String,
) {
    val displayServer: String get() = serverLabel.ifBlank { serverOrigin.removeSuffix("/") }
}

@Immutable
internal data class WorkspaceFileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val modifiedAtMs: Long = 0L,
    val mimeType: String = "",
    val isHidden: Boolean = name.startsWith('.'),
    val isRuleFile: Boolean = !isDirectory && name in workspaceRuleFileNames,
    val provenance: WorkspaceFileProvenance,
) {
    val extension: String
        get() =
            if (isDirectory) {
                ""
            } else {
                name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            }

    val isImage: Boolean
        get() =
            !isDirectory &&
                (
                    mimeType.startsWith("image/", ignoreCase = true) ||
                        extension in setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "bmp")
                )

    val isLikelyText: Boolean
        get() =
            !isDirectory &&
                (
                    mimeType.startsWith("text/", ignoreCase = true) ||
                        mimeType in setOf("application/json", "application/xml", "application/yaml", "application/javascript") ||
                        extension in
                        setOf(
                            "txt", "md", "markdown", "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx",
                            "json", "yaml", "yml", "toml", "xml", "html", "css", "sh", "bash", "zsh",
                            "rs", "go", "c", "cc", "cpp", "h", "hpp", "swift", "rb", "php", "sql",
                            "csv", "tsv", "env", "ini", "conf", "cfg", "properties", "gradle", "dockerfile",
                        )
                )
}

@Immutable
internal data class WorkspaceDirectoryListing(
    val path: String,
    val root: String?,
    val lockedRoot: String?,
    val canChangePath: Boolean,
    val parentPath: String?,
    val entries: List<WorkspaceFileEntry>,
    val truncated: Boolean = false,
)

@Immutable
internal data class WorkspaceFileTextContent(
    val path: String,
    val text: String,
    val binary: Boolean,
    val truncated: Boolean,
    val byteSize: Long,
    val encoding: String = "utf-8",
    val mtimeMs: Long? = null,
)

@Immutable
internal data class WorkspaceFileStat(
    val path: String,
    val sizeBytes: Long,
    val mtimeMs: Long?,
    val stamp: String,
    val isDirectory: Boolean,
    val mimeType: String = "",
)

@Immutable
internal data class WorkspaceFileDownload(
    val path: String,
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
)

@Immutable
internal data class WorkspaceFileTicket(
    val ticket: String,
    val url: String?,
    val expiresAtMs: Long?,
)

@Immutable
internal data class WorkspaceReportFormatStatus(
    val format: String,
    val available: Boolean,
    val reason: String? = null,
)

@Immutable
internal data class WorkspaceReportExportPreflight(
    val supported: Boolean,
    val formats: List<WorkspaceReportFormatStatus> = emptyList(),
)

@Immutable
internal data class WorkspaceReportExportResult(
    val format: String,
    val outputPath: String,
    val outputName: String,
    val digest: String?,
    val marker: String?,
)

@Immutable
internal data class WorkspaceBatchDeleteResult(
    val deletedPaths: List<String>,
    val failedPaths: Map<String, String>,
)

internal enum class WorkspaceFileSortOrder(
    val label: String,
) {
    NAME_ASC("名称"),
    MODIFIED_DESC("最近修改"),
    SIZE_DESC("大小"),
}

internal fun isSafeWorkspaceLeafName(name: String): Boolean {
    val trimmed = name.trim()
    if (trimmed.isEmpty() || trimmed.length > 255) return false
    if (trimmed == "." || trimmed == "..") return false
    if (trimmed.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return false
    return true
}

internal fun isValidWorkspaceRemotePath(path: String): Boolean {
    val trimmed = path.trim()
    if (trimmed.isEmpty() || trimmed.length > 4096) return false
    if (trimmed.any { it == '\u0000' || it.isISOControl() }) return false
    val segments = trimmed.replace('\\', '/').split('/')
    return segments.none { it == ".." }
}

internal fun workspaceParentPath(
    path: String,
    lockedRoot: String? = null,
): String? {
    val clean = path.trim()
    if (clean.isEmpty()) return null
    val sep = if (clean.startsWith('/') || '/' in clean) '/' else '\\'
    val normalized = clean.trimEnd(sep).ifEmpty { sep.toString() }
    val normalizedLock = lockedRoot?.trim()?.trimEnd(sep)?.ifEmpty { sep.toString() }
    if (normalizedLock != null && !isWithinLockedRoot(normalized, normalizedLock, sep)) return null
    if (normalizedLock != null && normalized == normalizedLock) return null
    if (normalized == "/" || (normalized.length == 2 && normalized[1] == ':')) return null
    val idx = normalized.lastIndexOf(sep)
    if (idx < 0) return null
    val parent =
        when {
            idx == 0 -> "/"
            idx == 2 && normalized[1] == ':' -> normalized.substring(0, 3)
            else -> normalized.substring(0, idx)
        }
    if (normalizedLock != null && !isWithinLockedRoot(parent, normalizedLock, sep)) return null
    return parent
}

private fun isWithinLockedRoot(
    candidate: String,
    normalizedLock: String,
    sep: Char,
): Boolean =
    candidate == normalizedLock ||
        normalizedLock == sep.toString() ||
        candidate.startsWith(normalizedLock + sep)

internal fun workspaceJoinPath(
    directory: String,
    leafName: String,
): String {
    require(isValidWorkspaceRemotePath(directory)) { "目录路径无效" }
    require(isSafeWorkspaceLeafName(leafName)) { "文件名无效" }
    val sep = if (directory.startsWith('/') || '/' in directory) '/' else '\\'
    val cleanDir = directory.trim().trimEnd(sep)
    return if (cleanDir.isEmpty()) "$sep${leafName.trim()}" else "$cleanDir$sep${leafName.trim()}"
}

internal fun workspaceFileBasename(path: String): String {
    val clean = path.trim().trimEnd('/', '\\')
    if (clean.isEmpty()) return ""
    val idx = maxOf(clean.lastIndexOf('/'), clean.lastIndexOf('\\'))
    return if (idx >= 0) clean.substring(idx + 1) else clean
}

internal fun filterAndSortWorkspaceEntries(
    entries: List<WorkspaceFileEntry>,
    query: String = "",
    sortOrder: WorkspaceFileSortOrder = WorkspaceFileSortOrder.NAME_ASC,
    showHidden: Boolean = false,
): List<WorkspaceFileEntry> {
    val needle = query.trim().lowercase(Locale.ROOT)
    val filtered =
        entries.filter { entry ->
            (showHidden || !entry.isHidden || entry.isRuleFile) &&
                (
                    needle.isEmpty() ||
                        entry.name.lowercase(Locale.ROOT).contains(needle) ||
                        entry.path.lowercase(Locale.ROOT).contains(needle) ||
                        entry.mimeType.lowercase(Locale.ROOT).contains(needle)
                )
        }
    val comparator =
        when (sortOrder) {
            WorkspaceFileSortOrder.NAME_ASC ->
                compareByDescending<WorkspaceFileEntry> { it.isDirectory }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            WorkspaceFileSortOrder.MODIFIED_DESC ->
                compareByDescending<WorkspaceFileEntry> { it.isDirectory }
                    .thenByDescending { it.modifiedAtMs }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
            WorkspaceFileSortOrder.SIZE_DESC ->
                compareByDescending<WorkspaceFileEntry> { it.isDirectory }
                    .thenByDescending { it.sizeBytes }
                    .thenBy { it.name.lowercase(Locale.ROOT) }
        }
    return filtered.sortedWith(comparator)
}

internal fun isAllowedWorkspaceOrigin(origin: HttpUrl): Boolean {
    if (origin.encodedPath != "/" || origin.query != null || origin.fragment != null) return false
    if (origin.username.isNotEmpty() || origin.password.isNotEmpty()) return false
    if (origin.isHttps) return true
    if (origin.scheme != "http") return false
    val host = origin.host.lowercase(Locale.ROOT)
    return host == "localhost" ||
        host == "127.0.0.1" ||
        host == "::1" ||
        host.endsWith(".ts.net") ||
        host.endsWith(".local") ||
        host.startsWith("10.") ||
        host.startsWith("192.168.") ||
        isCgnatOrRfc1918Ipv4(host)
}

private fun isCgnatOrRfc1918Ipv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    return (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 100 && octets[1] in 64..127)
}

/**
 * Full Section K workspace & remote file client implementing Hermes v1.0.8
 * `/api/files/{op}` and `/api/fs/{op}` routes with provenance, search, upload, download,
 * text editing, rename, mkdir, delete, multi-select batch helpers, and report export.
 */
internal class WorkspaceFileClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val serverLabel: String = "",
) {
    init {
        require(isAllowedWorkspaceOrigin(origin)) { "工作区服务地址无效" }
    }

    private val http =
        authenticatedClient
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

    // GET /api/files?profile=&path=&search=
    suspend fun listFiles(
        profile: String,
        path: String? = null,
        search: String? = null,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceDirectoryListing {
        validateProfile(profile)
        path?.takeIf { it.isNotBlank() }?.let { require(isValidWorkspaceRemotePath(it)) { "目录路径无效" } }
        val url =
            endpoint("/api/files")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .apply {
                    path?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("path", it) }
                    search?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("search", it) }
                }.build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return parseDirectoryListing(obj, profile, sessionId, fallbackPath = path.orEmpty())
    }

    // GET /api/fs/list?profile=&path=
    suspend fun listFs(
        profile: String,
        path: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceDirectoryListing {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "目录路径无效" }
        val url =
            endpoint("/api/fs/list")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", path.trim())
                .build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return parseDirectoryListing(obj, profile, sessionId, fallbackPath = path.trim())
    }

    // GET /api/fs/default-cwd?profile=
    suspend fun getDefaultCwd(
        profile: String,
        beforeSend: () -> Unit = {},
    ): String {
        validateProfile(profile)
        val url =
            endpoint("/api/fs/default-cwd")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return obj.wsString("cwd") ?: obj.wsString("path") ?: ""
    }

    // GET /api/fs/read-text?profile=&path=
    suspend fun readText(
        profile: String,
        path: String,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileTextContent {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        val url =
            endpoint("/api/fs/read-text")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", path.trim())
                .build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return parseTextContent(obj, path.trim())
    }

    // GET /api/files/read?profile=&path=
    suspend fun readFileApi(
        profile: String,
        path: String,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileTextContent {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        val url =
            endpoint("/api/files/read")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", path.trim())
                .build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return parseTextContent(obj, path.trim())
    }

    // POST /api/fs/write-text?profile=
    suspend fun writeText(
        profile: String,
        path: String,
        text: String,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileStat {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        require('\u0000' !in text) { "文本不能包含空字节" }
        val encoded = text.encodeToByteArray()
        require(encoded.size <= MAX_WORKSPACE_TEXT_EDIT_BYTES) { "文本大小超出 4 MiB 编辑上限" }
        val url =
            endpoint("/api/fs/write-text")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        val body =
            JSONObject()
                .put("path", path.trim())
                .put("text", text)
                .put("content", text)
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return WorkspaceFileStat(
            path = obj.wsString("path") ?: path.trim(),
            sizeBytes = obj.wsLong("byteSize") ?: obj.wsLong("size") ?: encoded.size.toLong(),
            mtimeMs = obj.wsLong("mtimeMs") ?: obj.wsLong("modifiedAt"),
            stamp = obj.wsString("stamp").orEmpty(),
            isDirectory = false,
            mimeType = obj.wsString("mimeType") ?: "text/plain",
        )
    }

    // POST /api/fs/rename?profile=
    suspend fun rename(
        profile: String,
        fromPath: String,
        toPath: String,
        beforeSend: () -> Unit = {},
    ): String {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(fromPath) && isValidWorkspaceRemotePath(toPath)) { "重命名路径无效" }
        val cleanFrom = fromPath.trim()
        val cleanTo = toPath.trim()
        require(cleanFrom != cleanTo) { "新旧路径相同" }
        val url =
            endpoint("/api/fs/rename")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        val body =
            JSONObject()
                .put("from", cleanFrom)
                .put("to", cleanTo)
                .put("path", cleanFrom)
                .put("newPath", cleanTo)
                .put("new_name", workspaceFileBasename(cleanTo))
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return obj.wsString("path") ?: obj.wsString("to") ?: obj.wsString("newPath") ?: cleanTo
    }

    // GET /api/fs/stat?profile=&path=
    suspend fun stat(
        profile: String,
        path: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileStat {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        val url =
            endpoint("/api/fs/stat")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", path.trim())
                .apply {
                    sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("session_id", it) }
                }.build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return WorkspaceFileStat(
            path = obj.wsString("path") ?: path.trim(),
            sizeBytes = obj.wsLong("size") ?: obj.wsLong("byteSize") ?: 0L,
            mtimeMs = obj.wsLong("mtimeMs") ?: obj.wsLong("modifiedAt"),
            stamp = obj.wsString("stamp").orEmpty(),
            isDirectory = obj.optBoolean("isDirectory", obj.optBoolean("is_dir", false)),
            mimeType = obj.wsString("mimeType") ?: obj.wsString("mime") ?: "",
        )
    }

    // GET /api/fs/read-data-url?profile=&path=
    suspend fun readDataUrl(
        profile: String,
        path: String,
        beforeSend: () -> Unit = {},
    ): String {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        val url =
            endpoint("/api/fs/read-data-url")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", path.trim())
                .build()
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return obj.wsString("dataUrl") ?: obj.wsString("data_url")
            ?: throw ApiException("服务端未返回有效的数据预览", 502)
    }

    // POST /api/files/mkdir?profile=
    suspend fun makeDirectory(
        profile: String,
        parentPath: String,
        folderName: String,
        beforeSend: () -> Unit = {},
    ): String {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(parentPath)) { "父目录路径无效" }
        require(isSafeWorkspaceLeafName(folderName)) { "文件夹名称不合法" }
        val targetPath = workspaceJoinPath(parentPath, folderName)
        val url =
            endpoint("/api/files/mkdir")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        val body =
            JSONObject()
                .put("path", targetPath)
                .put("parent", parentPath.trim())
                .put("name", folderName.trim())
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return obj.wsString("path") ?: targetPath
    }

    // POST /api/files/upload?profile=&path=
    suspend fun uploadFile(
        profile: String,
        directoryPath: String,
        fileName: String,
        bytes: ByteArray,
        mimeType: String = "application/octet-stream",
        beforeSend: () -> Unit = {},
    ): WorkspaceFileEntry {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(directoryPath)) { "上传目录路径无效" }
        require(isSafeWorkspaceLeafName(fileName)) { "上传文件名不合法" }
        require(bytes.size.toLong() <= MAX_WORKSPACE_UPLOAD_BYTES) { "上传文件超过 32 MiB 上限" }
        val safeFileName = fileName.trim()
        val mediaType = runCatching { mimeType.toMediaType() }.getOrDefault(workspaceBinaryMediaType)
        val multipart =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("path", directoryPath.trim())
                .addFormDataPart("file", safeFileName, bytes.toRequestBody(mediaType))
                .build()
        val url =
            endpoint("/api/files/upload")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", directoryPath.trim())
                .build()
        val obj = executeJson(Request.Builder().url(url).post(multipart), beforeSend)
        val resolvedPath = obj.wsString("path") ?: workspaceJoinPath(directoryPath, safeFileName)
        return WorkspaceFileEntry(
            name = obj.wsString("name") ?: safeFileName,
            path = resolvedPath,
            isDirectory = false,
            sizeBytes = obj.wsLong("size") ?: bytes.size.toLong(),
            modifiedAtMs = obj.wsLong("mtimeMs") ?: System.currentTimeMillis(),
            mimeType = obj.wsString("mimeType") ?: mimeType,
            provenance =
                WorkspaceFileProvenance(
                    serverOrigin = origin.toString(),
                    serverLabel = serverLabel,
                    profile = profile,
                    path = resolvedPath,
                ),
        )
    }

    // GET /api/files/download or /api/fs/download
    suspend fun downloadFile(
        profile: String,
        path: String,
        useFsRoute: Boolean = false,
        sessionId: String? = null,
        maxBytes: Long = MAX_WORKSPACE_DOWNLOAD_BYTES,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileDownload {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "下载路径无效" }
        val route = if (useFsRoute) "/api/fs/download" else "/api/files/download"
        val url =
            endpoint(route)
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", path.trim())
                .apply {
                    sessionId?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("session_id", it) }
                }.build()
        return executeBytes(Request.Builder().url(url).get(), path.trim(), maxBytes, beforeSend)
    }

    // POST /api/files/ticket?profile=
    suspend fun createFileTicket(
        profile: String,
        path: String,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileTicket {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        val url =
            endpoint("/api/files/ticket")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        val body = JSONObject().put("path", path.trim())
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        return WorkspaceFileTicket(
            ticket = obj.wsString("ticket") ?: throw ApiException("未返回有效文件票据", 502),
            url = obj.wsString("url"),
            expiresAtMs = obj.wsLong("expires_at") ?: obj.wsLong("expiresAt"),
        )
    }

    fun buildStreamUrl(
        profile: String,
        path: String,
        ticket: String? = null,
    ): HttpUrl {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "文件路径无效" }
        return endpoint("/api/files/stream")
            .newBuilder()
            .addQueryParameter("profile", profile)
            .addQueryParameter("path", path.trim())
            .apply { ticket?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("ticket", it) } }
            .build()
    }

    // DELETE /api/files?profile=&path=
    suspend fun deleteFile(
        profile: String,
        path: String,
        lockedRoot: String? = null,
        beforeSend: () -> Unit = {},
    ): Boolean {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(path)) { "删除路径无效" }
        val clean = path.trim()
        require(clean != "/" && clean != lockedRoot?.trim()) { "不能删除工作区根目录" }
        val url =
            endpoint("/api/files")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", clean)
                .build()
        val obj = executeJson(Request.Builder().url(url).delete(), beforeSend)
        return obj.optBoolean("ok", obj.optBoolean("deleted", true))
    }

    suspend fun deleteBatch(
        profile: String,
        paths: List<String>,
        lockedRoot: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceBatchDeleteResult {
        val deleted = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        for (path in paths.distinct()) {
            try {
                if (deleteFile(profile, path, lockedRoot, beforeSend)) {
                    deleted.add(path)
                } else {
                    failed[path] = "服务端未确认删除"
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed[path] = error.message ?: "删除失败"
            }
        }
        return WorkspaceBatchDeleteResult(deletedPaths = deleted, failedPaths = failed)
    }

    // GET /api/fs/export-report/preflight?profile=
    suspend fun preflightReportExport(
        profile: String,
        beforeSend: () -> Unit = {},
    ): WorkspaceReportExportPreflight {
        validateProfile(profile)
        val url =
            endpoint("/api/fs/export-report/preflight")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        return try {
            val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
            val formatsObj = obj.optJSONObject("formats")
            val formats =
                buildList {
                    if (formatsObj != null) {
                        val keys = formatsObj.keys()
                        while (keys.hasNext()) {
                            val fmt = keys.next()
                            val detail = formatsObj.optJSONObject(fmt)
                            if (detail != null) {
                                add(
                                    WorkspaceReportFormatStatus(
                                        format = fmt,
                                        available = detail.optBoolean("available", false),
                                        reason = detail.wsString("reason") ?: detail.wsString("error"),
                                    ),
                                )
                            } else {
                                add(
                                    WorkspaceReportFormatStatus(
                                        format = fmt,
                                        available = formatsObj.optBoolean(fmt, false),
                                    ),
                                )
                            }
                        }
                    } else {
                        for (fmt in listOf("markdown", "docx", "pdf")) {
                            if (obj.has(fmt)) {
                                add(WorkspaceReportFormatStatus(fmt, obj.optBoolean(fmt, false)))
                            }
                        }
                    }
                }
            WorkspaceReportExportPreflight(supported = true, formats = formats)
        } catch (error: ApiException) {
            if (error.httpCode in setOf(404, 405, 501)) {
                WorkspaceReportExportPreflight(supported = false)
            } else {
                throw error
            }
        }
    }

    // POST /api/fs/export-report?profile=
    suspend fun exportMarkdownReport(
        profile: String,
        sessionId: String,
        sourcePath: String,
        markdownContent: String,
        format: String,
        beforeSend: () -> Unit = {},
    ): WorkspaceReportExportResult {
        validateProfile(profile)
        require(isValidWorkspaceRemotePath(sourcePath)) { "报告源路径无效" }
        val cleanFormat = format.trim().lowercase(Locale.ROOT)
        require(cleanFormat in setOf("docx", "pdf", "markdown", "md")) { "不支持的导出格式: $format" }
        val url =
            endpoint("/api/fs/export-report")
                .newBuilder()
                .addQueryParameter("profile", profile)
                .build()
        val body =
            JSONObject()
                .put("profile", profile)
                .put("session_id", sessionId)
                .put("path", sourcePath.trim())
                .put("format", cleanFormat)
                .put("content", markdownContent)
        val obj = executeJson(Request.Builder().url(url).post(oneShotJson(body)), beforeSend)
        val outputPath = obj.wsString("output_path") ?: obj.wsString("path") ?: ""
        return WorkspaceReportExportResult(
            format = obj.wsString("format") ?: cleanFormat,
            outputPath = outputPath,
            outputName = obj.wsString("name") ?: workspaceFileBasename(outputPath),
            digest = obj.wsString("digest") ?: obj.wsString("sha256"),
            marker = obj.wsString("marker"),
        )
    }

    private fun parseDirectoryListing(
        obj: JSONObject,
        profile: String,
        sessionId: String?,
        fallbackPath: String,
    ): WorkspaceDirectoryListing {
        val errorCode = obj.wsString("error")
        if (errorCode != null) {
            val msg =
                when (errorCode) {
                    "ENOENT" -> "目录不存在或已移除"
                    "EACCES" -> "没有权限访问此目录"
                    else -> "无法列出目录: $errorCode"
                }
            throw ApiException(msg, 403)
        }
        val currentPath = obj.wsString("path") ?: fallbackPath
        val root = obj.wsString("root")
        val lockedRoot = obj.wsString("locked_root")
        val canChangePath = obj.optBoolean("can_change_path", lockedRoot == null)
        val arr = obj.optJSONArray("entries") ?: obj.optJSONArray("files") ?: obj.optJSONArray("items")
        val entries =
            buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONObject(i) ?: continue
                        val name = row.wsString("name") ?: continue
                        val resolved =
                            row.wsString("path")
                                ?: if (currentPath.isNotEmpty()) workspaceJoinPath(currentPath, name) else name
                        val isDir =
                            row.optBoolean(
                                "isDirectory",
                                row.optBoolean("is_dir", row.wsString("type") == "directory"),
                            )
                        val size = row.wsLong("size") ?: row.wsLong("byteSize") ?: 0L
                        val modified =
                            row.wsLong("mtimeMs")
                                ?: row.wsLong("modifiedAt")
                                ?: row.wsLong("mtime")?.let { if (it < 10_000_000_000L) it * 1000L else it }
                                ?: 0L
                        val mime = row.wsString("mimeType") ?: row.wsString("mime") ?: ""
                        add(
                            WorkspaceFileEntry(
                                name = name,
                                path = resolved,
                                isDirectory = isDir,
                                sizeBytes = size.coerceAtLeast(0L),
                                modifiedAtMs = modified.coerceAtLeast(0L),
                                mimeType = mime,
                                provenance =
                                    WorkspaceFileProvenance(
                                        serverOrigin = origin.toString(),
                                        serverLabel = serverLabel,
                                        profile = profile,
                                        sessionId = sessionId,
                                        path = resolved,
                                    ),
                            ),
                        )
                    }
                }
            }
        return WorkspaceDirectoryListing(
            path = currentPath,
            root = root,
            lockedRoot = lockedRoot,
            canChangePath = canChangePath,
            parentPath = workspaceParentPath(currentPath, lockedRoot),
            entries = entries,
            truncated = obj.optBoolean("truncated", false),
        )
    }

    private fun parseTextContent(
        obj: JSONObject,
        fallbackPath: String,
    ): WorkspaceFileTextContent {
        val errorCode = obj.wsString("error")
        if (errorCode != null) {
            throw ApiException("无法读取文件: $errorCode", 400)
        }
        val binary = obj.optBoolean("binary", false)
        val text = (obj.opt("text") as? String) ?: (obj.opt("content") as? String) ?: ""
        val byteSize = obj.wsLong("byteSize") ?: obj.wsLong("size") ?: text.encodeToByteArray().size.toLong()
        return WorkspaceFileTextContent(
            path = obj.wsString("path") ?: fallbackPath,
            text = text,
            binary = binary,
            truncated = obj.optBoolean("truncated", false),
            byteSize = byteSize.coerceAtLeast(0L),
            encoding = obj.wsString("encoding") ?: "utf-8",
            mtimeMs = obj.wsLong("mtimeMs") ?: obj.wsLong("modifiedAt"),
        )
    }

    private fun validateProfile(profile: String) {
        require(nativeProfileName.matches(profile) && profile !in setOf("all", "current")) {
            "无效的 Agent 名称"
        }
    }

    private fun endpoint(route: String): HttpUrl = requireNotNull(origin.resolve(route))

    private fun oneShotJson(body: JSONObject): RequestBody =
        OneShotRequestBody(body.toString().encodeToByteArray(), workspaceJsonMediaType)

    private suspend fun executeJson(
        builder: Request.Builder,
        beforeSend: () -> Unit,
    ): JSONObject {
        val request =
            builder
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        val isWrite = request.method in setOf("POST", "PUT", "DELETE", "PATCH")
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
                                    message = if (isWrite) "文件写操作结果尚未确认，请刷新核对" else "工作区文件服务暂不可用",
                                    retryable = !isWrite,
                                    maybeAccepted = isWrite,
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
                                response.use { resp ->
                                    if (!resp.isSuccessful) {
                                        val errText = runCatching { resp.peekBody(8192L).string() }.getOrDefault("")
                                        throw parseWorkspaceError(resp.code, errText)
                                    }
                                    val source = resp.body.source()
                                    if (resp.body.contentLength() > MAX_WORKSPACE_JSON_BYTES ||
                                        source.request(MAX_WORKSPACE_JSON_BYTES + 1)
                                    ) {
                                        throw ApiException("文件服务返回体积超过 8 MiB 上限", 503, retryable = true)
                                    }
                                    val raw =
                                        Charsets.UTF_8
                                            .newDecoder()
                                            .decode(ByteBuffer.wrap(source.readByteArray()))
                                            .toString()
                                    if (raw.isBlank()) {
                                        JSONObject().put("ok", true)
                                    } else {
                                        StrictJsonReader(raw).read() as? JSONObject
                                            ?: throw ApiException("文件服务返回格式无效", 502)
                                    }
                                }
                            }.recoverCatching { err ->
                                when (err) {
                                    is ApiException -> throw err
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("文件服务返回格式无效", 502)
                                    is IOException -> throw ApiException("读取文件服务响应失败", 503, retryable = true)
                                    else -> throw err
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private suspend fun executeBytes(
        builder: Request.Builder,
        path: String,
        maxBytes: Long,
        beforeSend: () -> Unit,
    ): WorkspaceFileDownload {
        val request =
            builder
                .header("Cache-Control", "no-store")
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
                        continuation.resumeWith(Result.failure(ApiException("下载文件失败，请检查连接", retryable = true)))
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use { resp ->
                                    if (!resp.isSuccessful) {
                                        val errText = runCatching { resp.peekBody(8192L).string() }.getOrDefault("")
                                        throw parseWorkspaceError(resp.code, errText)
                                    }
                                    val source = resp.body.source()
                                    if (resp.body.contentLength() > maxBytes || source.request(maxBytes + 1)) {
                                        throw ApiException("文件超过可下载体积上限", 413)
                                    }
                                    val bytes = source.readByteArray()
                                    val mime =
                                        resp.body.contentType()?.let { "${it.type}/${it.subtype}" }
                                            ?: "application/octet-stream"
                                    WorkspaceFileDownload(
                                        path = path,
                                        fileName = workspaceFileBasename(path).ifBlank { "download" },
                                        mimeType = mime,
                                        bytes = bytes,
                                    )
                                }
                            }.recoverCatching { err ->
                                when (err) {
                                    is ApiException -> throw err
                                    is IOException -> throw ApiException("读取下载数据失败", 503, retryable = true)
                                    else -> throw err
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private fun parseWorkspaceError(
        code: Int,
        body: String,
    ): ApiException {
        val detail =
            runCatching {
                val obj = StrictJsonReader(body).read() as? JSONObject
                obj?.wsString("detail") ?: obj?.wsString("error") ?: obj?.wsString("message")
            }.getOrNull()
        return ApiException(
            message = detail?.let(::sanitizeFreeTextHostPaths)?.takeIf { it.isNotBlank() }?.take(240) ?: httpMessage(code),
            httpCode = code,
            retryable = code == 429 || (code in 500..599 && code != 501),
        )
    }
}

private fun JSONObject.wsString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key) as? String ?: return null
    return raw.trim().takeIf { it.isNotEmpty() }
}

private fun JSONObject.wsLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val raw = opt(key)
    return when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Double -> if (raw.isFinite()) raw.toLong() else null
        is Number -> raw.toLong()
        else -> null
    }
}
