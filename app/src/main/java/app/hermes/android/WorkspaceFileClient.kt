package app.hermes.android

import android.content.res.Resources
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val MAX_WORKSPACE_JSON_BYTES: Long = 8L * 1024L * 1024L

// hermes_cli/web_routers/files.py limits previews and UTF-8 writes to 8 MiB.
// hermes_cli/web_server.py limits the managed upload-stream route to 100 MiB.
internal const val MAX_WORKSPACE_TEXT_EDIT_BYTES: Int = 8 * 1024 * 1024
internal const val MAX_WORKSPACE_UPLOAD_BYTES: Long = 100L * 1024L * 1024L

private val workspaceJsonMediaType = "application/json; charset=utf-8".toMediaType()
private val workspaceBinaryMediaType = "application/octet-stream".toMediaType()

private val workspaceDirectionOverride = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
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
    val area: FileArea = FileArea.Workspace,
    val target: String? = null,
    val brokenLink: Boolean = false,
    val sizeKnown: Boolean = true,
    val version: String? = null,
) {
    val direct get() = target == null && !brokenLink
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
                            "txt",
                            "md",
                            "markdown",
                            "kt",
                            "kts",
                            "java",
                            "py",
                            "js",
                            "ts",
                            "tsx",
                            "jsx",
                            "json",
                            "yaml",
                            "yml",
                            "toml",
                            "xml",
                            "html",
                            "css",
                            "sh",
                            "bash",
                            "zsh",
                            "rs",
                            "go",
                            "c",
                            "cc",
                            "cpp",
                            "h",
                            "hpp",
                            "swift",
                            "rb",
                            "php",
                            "sql",
                            "csv",
                            "tsv",
                            "env",
                            "ini",
                            "conf",
                            "cfg",
                            "properties",
                            "gradle",
                            "dockerfile",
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
    val resolvedPath: String = path,
    val area: FileArea = FileArea.Workspace,
) {
    val markdown get() = path.endsWith(".md", true) || path.endsWith(".markdown", true)
    val editable get() =
        !binary &&
            !truncated &&
            byteSize <= MAX_WORKSPACE_TEXT_EDIT_BYTES &&
            encoding.equals("utf-8", true) &&
            '\uFFFD' !in text
}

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
    val snapshotDigest: String,
    val images: Int,
)

@Immutable
internal data class WorkspaceBatchDeleteResult(
    val deletedPaths: List<String>,
    val failedPaths: Map<String, String>,
    val unconfirmedPaths: Set<String> = emptySet(),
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
    if (trimmed != name || trimmed.isEmpty() || trimmed.length > 255 || workspaceDirectionOverride.containsMatchIn(name)) return false
    if (trimmed == "." || trimmed == "..") return false
    if (trimmed.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) return false
    return true
}

internal fun isValidWorkspaceRemotePath(path: String): Boolean {
    val trimmed = path.trim()
    if (trimmed != path ||
        trimmed.isEmpty() ||
        trimmed.length > 4096 ||
        "://" in trimmed ||
        workspaceDirectionOverride.containsMatchIn(path) ||
        Regex("^[a-zA-Z][a-zA-Z0-9+.-]+:").containsMatchIn(trimmed) ||
        trimmed.startsWith("file:", true) ||
        trimmed.startsWith("//") ||
        trimmed.startsWith("\\\\")
    ) {
        return false
    }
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
    val sep = if ('\\' in directory && '/' !in directory) '\\' else '/'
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
        isCgnatOrRfc1918Ipv4(host)
}

private fun isCgnatOrRfc1918Ipv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull() ?: return false }
    if (octets.any { it !in 0..255 }) return false
    return octets[0] == 10 ||
        (octets[0] == 192 && octets[1] == 168) ||
        (octets[0] == 172 && octets[1] in 16..31) ||
        (octets[0] == 100 && octets[1] in 64..127)
}

private const val WRITE_UNCONFIRMED = "操作结果未确认。请先刷新原目录，避免重复操作。"
internal const val WORKSPACE_CHANGED = "文件已变化。请重新打开后核对。"
internal const val UNSAFE_FILE_VERSION = "当前内容不完整，不能覆盖或导出。请保存原件。"

internal fun workspaceOperationIssue(
    error: Throwable,
    resources: Resources? = null,
): String =
    when (error) {
        is ServiceReadDeferred ->
            if (resources != null) {
                error.localizedMessage(resources)
            } else {
                error.message ?: error.issue.name
            }
        is ApiException ->
            error.message ?: transportIssue(error).let { issue ->
                resources?.let { connectionProblem(it, issue) } ?: issue?.name ?: ServiceIssue.CONNECTION.name
            }
        is SecurityException -> "文件权限已变化。请重新选择。"
        is IllegalArgumentException -> "请检查文件名和路径。"
        is IOException -> "读取失败。请确认文件仍可访问。"
        else -> "操作未完成。请刷新后核对。"
    }

private fun invalidResponse(writing: Boolean = false): Nothing =
    throw if (writing) ApiException(WRITE_UNCONFIRMED, maybeAccepted = true) else ApiException("无法核实文件信息。请刷新。", 502)

private fun requireWorkspaceSession(sessionId: String?) {
    if (sessionId == null) return
    require(
        validatePhysicalSessionIdForMutation(sessionId) == null &&
            !sessionId.startsWith("group:") &&
            sessionId.sessionProfile() == null,
    )
}

/** Check every supplied identity and negative signal. Omission is allowed only where the
 * native contract does not echo the field. Keep the operation-specific positive proof below. */
private fun JSONObject.checkFileEnvelope(
    profile: String,
    sessionId: String?,
    writing: Boolean,
) {
    if (has("ref") && optJSONObject("ref") == null) invalidResponse(writing)
    for (node in listOfNotNull(this, optJSONObject("ref"))) {
        if (node !== this && node.has("ref")) invalidResponse(writing)
        for (key in listOf("profile", "profile_name")) {
            if (node.has(key) && node.opt(key) != profile) invalidResponse(writing)
        }
        if (node.has("session_id") && node.opt("session_id") != sessionId) invalidResponse(writing)
        for (key in listOf("ok", "success", "accepted", "verified", "deleted", "saved", "written")) {
            if (node.has(key) && node.opt(key) != true) invalidResponse(writing)
        }
        if (node.has("error") && !node.isNull("error") && node.opt("error") != false) {
            if (!writing) {
                when (node.opt("error")) {
                    "ENOENT" -> throw ApiException("目录不存在。请返回上一级。", 404)
                    "EACCES" -> throw ApiException("没有查看此目录的权限。", 403)
                }
            }
            invalidResponse(writing)
        }
        if (node.has("status") && node.opt("status") !in setOf("ok", "done", "success", "completed")) invalidResponse(writing)
    }
    if (writing && opt("ok") != true) invalidResponse(true)
}

private fun JSONObject.verifyReturnedPath(expected: String) {
    if (opt("path") != expected || optJSONObject("ref")?.let { it.has("path") && it.opt("path") != expected } == true) {
        invalidResponse(true)
    }
}

private fun JSONObject.exactLong(key: String): Long? =
    when (val value = opt(key)) {
        is Long -> value
        is Int -> value.toLong()
        else -> null
    }

private fun HttpUrl.withSource(
    profile: String,
    path: String?,
    sessionId: String? = null,
): HttpUrl {
    require(nativeProfileName.matches(profile) && profile !in setOf("all", "current")) { "请先选择 Bot。" }
    require(path == null || isValidWorkspaceRemotePath(path))
    requireWorkspaceSession(sessionId)
    return newBuilder()
        .addQueryParameter("profile", profile)
        .apply {
            path?.let { addQueryParameter("path", it) }
            sessionId?.let { addQueryParameter("session_id", it) }
        }.build()
}

private class WorkspaceUpload(
    private val length: Long?,
    private val mime: String,
    private val guard: () -> Unit,
    private val open: () -> InputStream,
) : RequestBody() {
    @Volatile var bytes = 0L
        private set

    override fun isOneShot() = true

    override fun contentLength() = length ?: -1L

    override fun contentType() = runCatching { mime.toMediaType() }.getOrDefault(workspaceBinaryMediaType)

    override fun writeTo(sink: BufferedSink) {
        try {
            guard()
            open().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    guard()
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0 || bytes + read > (length ?: MAX_WORKSPACE_UPLOAD_BYTES)) throw IOException("文件大小已变化")
                    guard()
                    sink.write(buffer, 0, read)
                    bytes += read
                }
            }
            guard()
            if (length != null && bytes != length) throw IOException("文件大小已变化")
        } catch (error: Exception) {
            throw IOException("上传中断", error)
        }
    }
}

/** Keep the two native namespaces separate. Managed files are on the instance running the
 * dashboard, even if the selected Bot's working directory is on a different SSH host. */
internal class WorkspaceFileClient(
    private val origin: HttpUrl,
    authenticatedClient: OkHttpClient,
    private val serverLabel: String = "",
    private val services: ServiceAvailability? = null,
    private val stillAllowed: DeliveryPermission = { true },
    private val resources: (() -> Resources)? = null,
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

    private fun endpoint(route: String): HttpUrl = requireNotNull(origin.resolve(route))

    private fun checked() {
        if (!stillAllowed()) throw ApiException(CHANGED_ROUTE_OWNER, 403)
    }

    suspend fun listFiles(
        profile: String,
        path: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceDirectoryListing {
        val url = endpoint("/api/files").withSource(profile, path)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return parseDirectoryListing(obj, profile, null, path, FileArea.Managed)
    }

    suspend fun listFs(
        profile: String,
        path: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceDirectoryListing {
        requireWorkspaceSession(sessionId)
        val url = endpoint("/api/fs/list").withSource(profile, path)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return parseDirectoryListing(obj, profile, sessionId, path, FileArea.Workspace)
    }

    suspend fun getDefaultCwd(
        profile: String,
        beforeSend: () -> Unit = {},
    ): String {
        val url = endpoint("/api/fs/default-cwd").withSource(profile, null)
        return executeJson(Request.Builder().url(url).get(), beforeSend)
            .wsString("cwd")
            ?.takeIf(::isValidWorkspaceRemotePath) ?: invalidResponse()
    }

    suspend fun readText(
        profile: String,
        path: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileTextContent {
        val url = endpoint("/api/fs/read-text").withSource(profile, path, sessionId)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        val resolved = (obj.opt("path") as? String)?.takeIf(::isValidWorkspaceRemotePath) ?: invalidResponse()
        val binary = obj.opt("binary") as? Boolean ?: invalidResponse()
        val truncated = obj.opt("truncated") as? Boolean ?: invalidResponse()
        val text = obj.opt("text") as? String ?: invalidResponse()
        val size = obj.exactLong("byteSize")?.takeIf { it >= 0L } ?: invalidResponse()
        val incomplete = truncated || size > MAX_WORKSPACE_TEXT_EDIT_BYTES || text.encodeToByteArray().size.toLong() != size
        return WorkspaceFileTextContent(
            path,
            text,
            binary || '\u0000' in text,
            incomplete,
            size,
            encoding = obj.wsString("encoding") ?: "utf-8",
            resolvedPath = resolved,
        )
    }

    suspend fun writeText(
        profile: String,
        path: String,
        text: String,
        sessionId: String? = null,
        expectedPath: String = path,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileStat {
        require(isValidWorkspaceRemotePath(path) && isValidWorkspaceRemotePath(expectedPath))
        requireWorkspaceSession(sessionId)
        checkWorkspaceDraft(text)
        val size = text.encodeToByteArray().size.toLong()
        val url = endpoint("/api/fs/write-text").withSource(profile, null)
        val body =
            JSONObject()
                .put("path", path)
                .put("content", text)
                .apply { if (sessionId != null) put("session_id", sessionId) }
        val request =
            Request
                .Builder()
                .url(url)
                .forServiceObject(path, sessionId)
                .post(oneShotJson(body))
        val obj = executeJson(request, beforeSend, sessionId)
        obj.verifyReturnedPath(expectedPath)
        if (obj.exactLong("byteSize") != size) invalidResponse(true)
        return WorkspaceFileStat(
            expectedPath,
            size,
            obj.exactLong("mtimeMs"),
            obj.wsString("stamp").orEmpty(),
            false,
            obj.wsString("mimeType") ?: "text/plain",
        )
    }

    suspend fun rename(
        profile: String,
        fromPath: String,
        toPath: String,
        beforeSend: () -> Unit = {},
    ): String {
        require(isValidWorkspaceRemotePath(fromPath) && isValidWorkspaceRemotePath(toPath))
        val name = workspaceFileBasename(toPath)
        val parent = workspaceParentPath(fromPath) ?: throw ApiException("不能重命名根目录。")
        require(fromPath != toPath && workspaceJoinPath(parent, name) == toPath)
        val url = endpoint("/api/fs/rename").withSource(profile, null)
        val body = JSONObject().put("path", fromPath).put("name", name)
        val request =
            Request
                .Builder()
                .url(url)
                .forServiceObject(fromPath, toPath)
                .post(oneShotJson(body))
        executeJson(request, beforeSend).verifyReturnedPath(toPath)
        return toPath
    }

    suspend fun stat(
        profile: String,
        path: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceFileStat {
        val url = endpoint("/api/fs/stat").withSource(profile, path, sessionId)
        val obj = executeJson(Request.Builder().url(url).get(), beforeSend)
        return WorkspaceFileStat(
            (obj.opt("path") as? String)?.takeIf(::isValidWorkspaceRemotePath) ?: invalidResponse(),
            obj.exactLong("size")?.takeIf { it >= 0L } ?: invalidResponse(),
            (obj.opt("mtimeMs") as? Number)?.toLong(),
            obj.wsString("stamp") ?: invalidResponse(),
            false,
            obj.wsString("mimeType").orEmpty(),
        )
    }

    suspend fun makeDirectory(
        profile: String,
        parentPath: String,
        folderName: String,
        beforeSend: () -> Unit = {},
    ): String {
        val target = workspaceJoinPath(parentPath, folderName)
        val url = endpoint("/api/files/mkdir").withSource(profile, null)
        val body = JSONObject().put("path", target)
        val request =
            Request
                .Builder()
                .url(url)
                .forServiceObject(target, null)
                .post(oneShotJson(body))
        val obj = executeJson(request, beforeSend)
        obj.verifyReturnedPath(target)
        val entry = obj.optJSONObject("entry") ?: invalidResponse(true)
        if (runCatching { entry.checkFileEnvelope(profile, null, false) }.isFailure) invalidResponse(true)
        if (entry.opt("is_directory") != true || entry.opt("path") != target || entry.opt("name") != folderName) invalidResponse(true)
        return target
    }

    suspend fun uploadFile(
        profile: String,
        directoryPath: String,
        fileName: String,
        bytes: ByteArray,
        mimeType: String = "application/octet-stream",
        beforeSend: () -> Unit = {},
    ): WorkspaceFileEntry =
        uploadStream(
            profile,
            directoryPath,
            fileName,
            bytes.size.toLong(),
            mimeType,
            false,
            beforeSend,
        ) { bytes.inputStream() }

    suspend fun uploadStream(
        profile: String,
        directoryPath: String,
        fileName: String,
        size: Long?,
        mimeType: String,
        overwrite: Boolean,
        beforeSend: () -> Unit = {},
        open: () -> InputStream,
    ): WorkspaceFileEntry {
        if (size != null && size !in 0..MAX_WORKSPACE_UPLOAD_BYTES) throw ApiException("实例最多接收 100 MiB。请先拆分文件。", 413)
        val target = workspaceJoinPath(directoryPath, fileName)
        val url = endpoint("/api/files/upload-stream").withSource(profile, null)
        val upload =
            WorkspaceUpload(size, mimeType, {
                checked()
                beforeSend()
            }, open)
        val multipart =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("path", target)
                .addFormDataPart("overwrite", overwrite.toString())
                .addFormDataPart("file", fileName, upload)
                .build()
        val body =
            object : RequestBody() {
                override fun isOneShot() = true

                override fun contentLength() = multipart.contentLength()

                override fun contentType() = multipart.contentType()

                override fun writeTo(sink: BufferedSink) = multipart.writeTo(sink)
            }
        val obj =
            executeJson(
                Request
                    .Builder()
                    .url(url)
                    .forServiceObject(target, null)
                    .post(body),
                beforeSend,
            )
        obj.verifyReturnedPath(target)
        val entry = obj.optJSONObject("entry") ?: invalidResponse(true)
        if (entry.opt("name") != fileName ||
            entry.opt("is_directory") != false ||
            entry.opt("path") != target ||
            entry.exactLong("size") != upload.bytes ||
            entry.opt("broken_link") == true ||
            runCatching { entry.checkFileEnvelope(profile, null, false) }.isFailure
        ) {
            invalidResponse(true)
        }
        return try {
            parseEntry(entry, directoryPath, profile, null, FileArea.Managed)
        } catch (_: ApiException) {
            invalidResponse(true)
        }
    }

    suspend fun deleteFile(
        profile: String,
        path: String,
        lockedRoot: String? = null,
        beforeSend: () -> Unit = {},
    ): Boolean {
        require(isValidWorkspaceRemotePath(path) && workspaceParentPath(path, lockedRoot) != null)
        val url = endpoint("/api/files").withSource(profile, null)
        val payload = JSONObject().put("path", path).put("recursive", false)
        val request =
            Request
                .Builder()
                .url(url)
                .forServiceObject(path, null)
                .delete(oneShotJson(payload))
        val obj = executeJson(request, beforeSend)
        obj.verifyReturnedPath(path)
        return true
    }

    suspend fun deleteBatch(
        profile: String,
        paths: List<String>,
        lockedRoot: String? = null,
        verifyTarget: suspend (String) -> Unit = {},
        beforeSend: () -> Unit = {},
    ): WorkspaceBatchDeleteResult {
        val deleted = mutableListOf<String>()
        val failed = linkedMapOf<String, String>()
        val unknown = linkedSetOf<String>()
        var stop: String? = null
        for (path in paths.distinct()) {
            if (stop != null) {
                failed[path] = stop
                continue
            }
            try {
                checked()
                beforeSend()
                verifyTarget(path)
                deleteFile(profile, path, lockedRoot, beforeSend)
                deleted.add(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed[path] = workspaceOperationIssue(error, resources?.invoke())
                if (error is ApiException && error.maybeAccepted) unknown.add(path)
                if (error is ServiceReadDeferred ||
                    error is ApiException &&
                    (error.maybeAccepted || error.httpCode in setOf(401, 403, 429) || error.httpCode >= 500)
                ) {
                    stop = "未执行。请核对未完成项。"
                }
            }
        }
        return WorkspaceBatchDeleteResult(deleted, failed, unknown)
    }

    suspend fun reportPreflight(
        profile: String,
        path: String,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceReportExportPreflight {
        val url = endpoint("/api/fs/export-report/preflight").withSource(profile, path, sessionId)
        val result = executeJson(Request.Builder().url(url).get(), beforeSend)
        if (result.optJSONObject("formats") == null || result.has("path") && result.opt("path") != path) invalidResponse()
        val blocked = reportUnavailable(result)
        val choices =
            ReportFormat.entries.map { format ->
                WorkspaceReportFormatStatus(format.extension, format !in blocked, blocked[format])
            }
        return WorkspaceReportExportPreflight(choices.any { it.available }, choices)
    }

    suspend fun exportReport(
        profile: String,
        source: WorkspaceFileTextContent,
        format: ReportFormat,
        sessionId: String? = null,
        beforeSend: () -> Unit = {},
    ): WorkspaceReportExportResult {
        requireWorkspaceSession(sessionId)
        require(
            source.area == FileArea.Workspace &&
                isValidWorkspaceRemotePath(source.path) &&
                isValidWorkspaceRemotePath(source.resolvedPath),
        )
        if (!source.markdown || !source.editable || source.text.isBlank()) throw ApiException(UNSAFE_FILE_VERSION)
        checkWorkspaceDraft(source.text)
        val url = endpoint("/api/fs/export-report").withSource(profile, null)
        val body =
            JSONObject()
                .put("path", source.path)
                .put("content", source.text)
                .put("formats", JSONArray().put(format.extension))
                .apply { if (sessionId != null) put("session_id", sessionId) }
        val request =
            Request
                .Builder()
                .url(url)
                .forServiceObject(source.path, sessionId)
                .post(oneShotJson(body))
        val result = executeJson(request, beforeSend, sessionId)
        val digest = phoneTextDigest(source.text)
        val output = verifiedReportOutput(result, source.resolvedPath, digest, format) ?: invalidResponse(true)
        return WorkspaceReportExportResult(format.extension, output.path, output.name, digest, output.images)
    }

    suspend fun streamDownload(
        profile: String,
        path: String,
        area: FileArea,
        sessionId: String?,
        expectedSize: Long,
        beforeSend: () -> Unit,
        consume: (InputStream) -> Unit,
    ) {
        val url =
            when (area) {
                FileArea.Workspace -> endpoint("/api/fs/download").withSource(profile, path, sessionId)
                FileArea.Managed -> endpoint("/api/files/download").withSource(profile, path)
            }
        execute(Request.Builder().url(url).get(), beforeSend, streaming = true) { response ->
            val size = response.body.contentLength()
            if (expectedSize < 0 ||
                size >= 0 &&
                size != expectedSize ||
                !response.matchesAttachmentName(workspaceFileBasename(path))
            ) {
                throw ApiException(WORKSPACE_CHANGED)
            }
            consume(response.body.byteStream())
        }
    }

    suspend fun readManagedText(
        entry: WorkspaceFileEntry,
        beforeSend: () -> Unit,
    ): WorkspaceFileTextContent {
        require(entry.area == FileArea.Managed && entry.direct && entry.sizeKnown && !entry.isDirectory)
        val size = entry.sizeBytes
        if (size > MAX_WORKSPACE_TEXT_EDIT_BYTES) throw ApiException("文件超过 8 MiB。请保存原件后打开。")
        val data = ByteArray(size.toInt())
        streamDownload(entry.provenance.profile, entry.path, FileArea.Managed, null, size, beforeSend) { input ->
            var offset = 0
            while (offset < data.size) {
                checked()
                beforeSend()
                val n = input.read(data, offset, data.size - offset)
                if (n <= 0) throw ApiException(WORKSPACE_CHANGED)
                offset += n
            }
            if (input.read() != -1) throw ApiException(WORKSPACE_CHANGED)
        }
        val text = data.decodeToString()
        return WorkspaceFileTextContent(
            entry.path,
            text,
            '\u0000' in text,
            false,
            size,
            mtimeMs = entry.modifiedAtMs,
            area = FileArea.Managed,
        )
    }

    private fun parseEntry(
        entry: JSONObject,
        parent: String,
        profile: String,
        sessionId: String?,
        area: FileArea,
    ): WorkspaceFileEntry {
        entry.checkFileEnvelope(profile, sessionId, false)
        val name = (entry.opt("name") as? String)?.takeIf(::isSafeWorkspaceLeafName) ?: invalidResponse()
        val path = workspaceJoinPath(parent, name)
        val resolved = (entry.opt("path") as? String)?.takeIf(::isValidWorkspaceRemotePath) ?: invalidResponse()
        val dir = entry.opt(if (area == FileArea.Managed) "is_directory" else "isDirectory") as? Boolean ?: invalidResponse()
        val broken = entry.opt("broken_link") == true
        val size = entry.exactLong("size")?.takeIf { it >= 0L }
        val modified = (entry.opt("mtime") as? Number)?.toDouble()?.takeIf { it.isFinite() }
        if (area == FileArea.Managed && !broken && !dir && (size == null || modified == null)) invalidResponse()
        return WorkspaceFileEntry(
            name = name,
            path = path,
            isDirectory = dir,
            sizeBytes = size ?: 0L,
            modifiedAtMs = ((modified ?: 0.0) * 1000.0).toLong(),
            mimeType = entry.wsString("mime_type").orEmpty(),
            provenance = WorkspaceFileProvenance(origin.toString(), serverLabel, profile, sessionId, path),
            area = area,
            target = resolved.takeUnless { it == path },
            brokenLink = broken,
            sizeKnown = size != null,
            version = modified?.toString(),
        )
    }

    private fun parseDirectoryListing(
        obj: JSONObject,
        profile: String,
        sessionId: String?,
        requested: String?,
        area: FileArea,
    ): WorkspaceDirectoryListing {
        val entries = obj.optJSONArray("entries") ?: invalidResponse()
        val path =
            (obj.opt("path") as? String ?: requested?.takeIf { area == FileArea.Workspace })
                ?.takeIf(::isValidWorkspaceRemotePath) ?: invalidResponse()
        val locked = obj.opt("locked_root") as? String
        val flexible =
            when (area) {
                FileArea.Managed -> obj.opt("can_change_path") as? Boolean ?: invalidResponse()
                FileArea.Workspace -> true
            }
        if (requested != null && !path.trimEnd('/', '\\').equals(requested.trimEnd('/', '\\'))) {
            throw ApiException("目录指向了其他位置。请核对完整路径。")
        }
        if (area == FileArea.Managed) {
            if (flexible) {
                if (obj.opt("locked_root") != JSONObject.NULL || obj.opt("root") != JSONObject.NULL) invalidResponse()
            } else if (locked == null ||
                !isValidWorkspaceRemotePath(locked) ||
                obj.opt("root") != locked ||
                locked != path &&
                workspaceParentPath(path, locked) == null
            ) {
                invalidResponse()
            }
        }
        val parent = workspaceParentPath(path, locked)
        if (obj.has("parent") && !obj.isNull("parent") && obj.opt("parent") != parent) invalidResponse()
        val files = ArrayList<WorkspaceFileEntry>(entries.length())
        val seen = hashSetOf<String>()
        for (i in 0 until entries.length()) {
            val entry = parseEntry(entries.optJSONObject(i) ?: invalidResponse(), path, profile, sessionId, area)
            if (!seen.add(entry.path)) invalidResponse()
            files.add(entry)
        }
        return WorkspaceDirectoryListing(path, locked, locked, flexible, parent, files, obj.opt("truncated") == true)
    }

    private fun oneShotJson(payload: JSONObject): RequestBody =
        OneShotRequestBody(payload.toString().encodeToByteArray(), workspaceJsonMediaType)

    private suspend fun executeJson(
        builder: Request.Builder,
        beforeSend: () -> Unit,
        sessionId: String? = null,
    ): JSONObject =
        execute(builder, beforeSend) { response ->
            val request = response.request
            val writing = request.method != "GET"
            val max =
                if (request.url.encodedPath == "/api/fs/read-text") {
                    // An escaped control character occupies six JSON bytes.
                    6L * MAX_WORKSPACE_TEXT_EDIT_BYTES + 64L * 1024L
                } else {
                    MAX_WORKSPACE_JSON_BYTES
                }
            val source = response.body.source()
            if (response.body.contentLength() > max || source.request(max + 1)) invalidResponse(writing)
            val parsed =
                try {
                    StrictJsonReader(source.readByteArray().decodeToString(throwOnInvalidSequence = true)).read() as? JSONObject
                } catch (_: Exception) {
                    null
                } ?: invalidResponse(writing)
            parsed.checkFileEnvelope(
                requireNotNull(request.url.queryParameter("profile")),
                sessionId ?: request.url.queryParameter("session_id"),
                writing,
            )
            parsed
        }

    private suspend fun <T> execute(
        builder: Request.Builder,
        beforeSend: () -> Unit,
        streaming: Boolean = false,
        parse: (Response) -> T,
    ): T {
        fun verify() {
            checked()
            beforeSend()
        }
        verify()
        val request = builder.tag(NativeWriteGuard::class.java, NativeWriteGuard(::verify)).build()
        val writing = request.method != "GET"
        val route = request.url.encodedPath
        val client =
            when {
                route == "/api/fs/export-report" ->
                    http
                        .newBuilder()
                        .callTimeout(330, TimeUnit.SECONDS)
                        .readTimeout(320, TimeUnit.SECONDS)
                        .build()
                streaming || route == "/api/files/upload-stream" ->
                    http
                        .newBuilder()
                        .callTimeout(0, TimeUnit.SECONDS)
                        .readTimeout(45, TimeUnit.SECONDS)
                        .writeTimeout(45, TimeUnit.SECONDS)
                        .build()
                else -> http
            }
        services?.let { it.requireRead(it.requestTarget(request), manual = true) }
        verify()
        try {
            return client.newCall(request).consumeRead { response ->
                fun checkResponse() {
                    try {
                        verify()
                    } catch (error: ApiException) {
                        if (writing && response.isSuccessful) invalidResponse(true)
                        throw error
                    }
                }
                checkResponse()
                val code = response.code
                if (response.request.url != request.url || response.request.method != request.method) invalidResponse(writing)
                if (code != 200) {
                    if (writing && (code in 200..399 || code == 408 || code >= 500 && code != 501)) invalidResponse(true)
                    if (!writing && (code == 429 || code == 503)) {
                        val now = services?.elapsed?.invoke() ?: (System.nanoTime() / 1_000_000L)
                        val headerRetryAt =
                            retryAfterMillis(response.header("Retry-After"), response.header("Date"))?.let { now + it }
                        val serviceRetryAt = services?.state(services.requestTarget(request))?.retryAtMs
                        val retryAtMs =
                            when {
                                headerRetryAt != null && serviceRetryAt != null -> maxOf(headerRetryAt, serviceRetryAt)
                                else -> headerRetryAt ?: serviceRetryAt
                            }
                        if (code == 429 || retryAtMs != null) {
                            throw ServiceReadDeferred(httpIssue(code), retryAtMs)
                        }
                    }
                    val reason =
                        when (code) {
                            400, 422 -> "请核对目录、名称和文件内容。"
                            401 -> "登录已失效。请重新连接。"
                            403 -> "没有操作权限。请核对目录和 Bot。"
                            404 -> "文件或服务不存在。请刷新原目录。"
                            409 -> "目标已存在或目录非空。请先刷新。"
                            413 -> "文件过大。请拆分后再操作。"
                            501 -> "服务不支持安全重命名。请保留原名。"
                            else ->
                                httpIssue(code).let { issue ->
                                    resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue.name
                                }
                        }
                    throw ApiException(reason, code)
                }
                parse(response).also { checkResponse() }
            }
        } catch (aborted: NativeWriteGuardAbortedException) {
            throw aborted.originalCause
        } catch (error: IOException) {
            if (writing) invalidResponse(true)
            throw ApiException(
                transportIssue(error).let { issue ->
                    resources?.invoke()?.let { connectionProblem(it, issue) }
                        ?: issue?.name
                        ?: ServiceIssue.CONNECTION.name
                },
                retryable = true,
            )
        }
    }
}

internal fun checkWorkspaceDraft(text: String) {
    if ('\u0000' in text || '\uFFFD' in text) throw ApiException(UNSAFE_FILE_VERSION)
    if (text.length > MAX_WORKSPACE_TEXT_EDIT_BYTES || text.encodeToByteArray().size > MAX_WORKSPACE_TEXT_EDIT_BYTES) {
        throw ApiException("正文超过 8 MiB。请缩短后保存。")
    }
    try {
        text.encodeToByteArray(throwOnInvalidSequence = true)
    } catch (_: java.nio.charset.CharacterCodingException) {
        throw ApiException(UNSAFE_FILE_VERSION)
    }
}

private fun JSONObject.wsString(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotBlank() && it.trim() == it }
