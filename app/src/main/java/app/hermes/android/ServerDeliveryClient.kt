package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit

private const val RESPONSE_LIMIT = 2 * 1024 * 1024
private const val CHANGED = "原文件已变化，请回到原消息核对"
private const val DENIED = "文件来源已不可访问"
private const val UNKNOWN = "导出结果尚未确认，请先在原工作区核对"

private fun Response.matchesFile(path: String): Boolean {
    val name = deliverySegments(path)?.lastOrNull() ?: return false
    return matchesAttachmentName(name) && body.contentType()?.subtype !in setOf("json", "html", "xml")
}

internal fun Response.matchesAttachmentName(name: String): Boolean {
    val header = headers("Content-Disposition").singleOrNull() ?: return false
    if (!header.substringBefore(';').trim().equals("attachment", true)) return false
    val parameter = header.substringAfter(';', "").trim()
    val returned =
        when {
            parameter.startsWith("filename*=utf-8''", true) ->
                runCatching { URLDecoder.decode(parameter.substringAfter("''").replace("+", "%2B"), "UTF-8") }.getOrNull()
            parameter.startsWith(
                "filename=",
                true,
            ) -> parameter.substringAfter('=').removeSurrounding("\"")
            else -> return false
        }
    return returned == name
}

internal class DeliveryLease(
    private val allowed: () -> Boolean,
) {
    fun verify() {
        if (!allowed()) throw ApiException(DENIED, 403)
    }

    fun current(): Boolean =
        try {
            allowed()
        } catch (_: ApiException) {
            false
        }
}

/** Bind the historical receipt, directory permission and every request to a single authorization generation. */
internal class ServerDeliveryClient(
    private val origin: HttpUrl,
    transport: OkHttpClient,
    private val expand: suspend (String, String, Long, () -> Unit) -> ExpandedMessageResult,
    private val permission: (String, String) -> DeliveryPermission,
    private val versions: DeliveryVersions,
    private val currentReceipt: (SafeLibraryArtifact) -> Boolean = { true },
    private val services: (() -> ServiceAvailability)? = null,
    private val pdfReader: (File) -> StagedPdfReader = ::AndroidReportPdf,
) {
    private val http =
        transport
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

    fun lease(
        item: SafeLibraryArtifact,
        allowed: () -> Boolean,
    ): DeliveryLease {
        val current = permission(item.profile, item.sessionId)
        val service = services?.invoke()
        val epoch = service?.routeEpoch
        return DeliveryLease {
            if (!current() || !allowed()) return@DeliveryLease false
            if (service != null &&
                (
                    services?.invoke() !== service ||
                        service.instancePath != ServicePath.LOOPBACK &&
                        service.routeEpoch != epoch
                )
            ) {
                throw ApiException(FILE_ROUTE_CHANGED)
            }
            if (!currentReceipt(item)) throw ApiException("同一路径已有较新的文件，请回原会话核对最新消息")
            true
        }.also { it.verify() }
    }

    suspend fun source(
        item: SafeLibraryArtifact,
        lease: DeliveryLease,
    ): ServerDelivery {
        lease.verify()
        if (item.deliveryReference() == null) throw ApiException("无效的文件来源")
        if (!currentReceipt(item)) throw ApiException("同一路径已有较新的文件，请回原会话核对最新消息")
        val result =
            expand(item.profile, item.sessionId, requireNotNull(item.messageId), lease::verify)
        lease.verify()
        val message =
            when (result) {
                is ExpandedMessageResult.Loaded -> result.message
                is ExpandedMessageResult.Denied, ExpandedMessageResult.Hidden -> throw ApiException(
                    DENIED,
                    403,
                )
                ExpandedMessageResult.NotFound -> throw ApiException("找不到原消息或当前服务无法核实来源", 404)
                ExpandedMessageResult.Unsupported -> throw ApiException("当前服务不支持核实文件来源", 405)
                is ExpandedMessageResult.Failure -> throw ApiException(
                    "无法核实原消息，请稍后重试",
                    retryable = result.retryable,
                )
            }
        val file =
            ServerDelivery.from(message)?.takeIf { it.matches(item) } ?: throw ApiException(CHANGED)
        if (!file.media) checkDirectory(item.profile, file.path, lease)
        lease.verify()
        return file
    }

    suspend fun download(
        item: SafeLibraryArtifact,
        allowed: () -> Boolean,
    ): ByteArray {
        if (item.deliveryReference()?.large == true) throw ApiException("大文件请从原消息或工作台选择分块另存")
        val lease = lease(item, allowed)
        val file = source(item, lease)
        return if (file.media) {
            val mime = requireNotNull(generatedMime(file.name))
            val bytes =
                request(mediaEndpoint(item, file), lease, body = null) { response ->
                    val output = ByteArrayOutputStream()
                    response.readGeneratedImage(mime, MAX_COMPOSER_ATTACHMENT_BYTES.toLong(), lease::verify) {
                        it.copyTo(output)
                    }
                    output.toByteArray().also { if (imageMime(it) != mime) throw ApiException("图片格式不匹配") }
                }
            verifyVersion(item, "source", bytes, lease)
            bytes
        } else {
            readFile(item, file.path, file.size, lease, file.completedAt)
        }
    }

    /** Do not ask the server to browse an agent-provided path. Resolve only its authenticated default scope. */
    private suspend fun checkDirectory(
        profile: String,
        path: String,
        lease: DeliveryLease,
    ) {
        val url = endpoint("/api/files").addQueryParameter("profile", profile).build()
        val info = json(url, lease, skipKeys = setOf("entries"))
        val rawRoot = info.nativeText("path")
        val root = trimTrailingDirectorySeparator(rawRoot)
        val locked = trimTrailingDirectorySeparator(info.nativeText("locked_root"))
        val reportedRoot = trimTrailingDirectorySeparator(info.nativeText("root"))
        val valid =
            when (info.opt("can_change_path")) {
                false -> locked.isNotEmpty() && sameDirectoryPath(locked, root) && sameDirectoryPath(reportedRoot, root)
                true ->
                    (!info.has("locked_root") || info.isNull("locked_root")) &&
                        (!info.has("root") || info.isNull("root") || sameDirectoryPath(reportedRoot, root))
                else -> false
            }
        val rootParts = deliverySegments(root)
        val pathParts = deliverySegments(path)
        val sameKind =
            (root.startsWith('/') && path.startsWith('/')) ||
                (isWindowsDrivePath(root) && isWindowsDrivePath(path) && root[0].equals(path[0], ignoreCase = true))
        val contained =
            sameKind &&
                rootParts != null &&
                pathParts != null &&
                pathParts.size > rootParts.size &&
                pathParts.take(rootParts.size) == rootParts
        if (!valid || !contained) {
            throw ApiException("文件不在已确认的受管目录内", 403)
        }
    }

    private fun isWindowsDrivePath(value: String): Boolean = value.length >= 3 && value[0].isLetter() && value[1] == ':' && value[2] == '\\'

    private fun trimTrailingDirectorySeparator(value: String): String =
        when {
            value.length > 1 && value.startsWith('/') && value.endsWith('/') -> value.dropLast(1)
            value.length > 3 && isWindowsDrivePath(value) && value.endsWith('\\') -> value.dropLast(1)
            else -> value
        }

    private fun sameDirectoryPath(
        first: String,
        second: String,
    ): Boolean =
        when {
            first == second -> true
            isWindowsDrivePath(first) && isWindowsDrivePath(second) ->
                first[0].equals(second[0], ignoreCase = true) && first.substring(1) == second.substring(1)
            else -> false
        }

    fun endpoint(route: String): HttpUrl.Builder = requireNotNull(origin.resolve(route)).newBuilder()

    private fun mediaEndpoint(
        item: SafeLibraryArtifact,
        file: ServerDelivery,
    ) = endpoint("/api/media")
        .addQueryParameter("profile", item.profile)
        .addQueryParameter("path", file.path)
        .build()

    fun scopedEndpoint(
        route: String,
        item: SafeLibraryArtifact,
        path: String,
    ): HttpUrl =
        endpoint(route)
            .addQueryParameter("profile", item.profile)
            .addQueryParameter("session_id", item.sessionId)
            .addQueryParameter("path", path)
            .build()

    private suspend fun stat(
        item: SafeLibraryArtifact,
        path: String,
        lease: DeliveryLease,
        limit: Long = MAX_COMPOSER_ATTACHMENT_BYTES.toLong(),
        completedAt: Long? = null,
    ): Pair<Long, String> {
        val result = json(scopedEndpoint("/api/fs/stat", item, path), lease)
        val size = result.nativeInteger("size") ?: throw ApiException(CHANGED)
        val stamp = result.nativeText("stamp")
        if (!sameDirectoryPath(result.nativeText("path"), path) || stamp.isBlank()) throw ApiException(CHANGED)
        // The local backend has a wall-clock mtime. SSH only supplies a stamp.
        // A later mtime disproves a bare receipt, an earlier one proves nothing.
        if (item.writeDigest == null && completedAt != null && result.has("mtimeMs")) {
            val modified = (result.opt("mtimeMs") as? Number)?.toDouble() ?: throw ApiException(CHANGED)
            if (!modified.isFinite() || modified < 0.0 || modified >= completedAt + 1000L) throw ApiException(CHANGED)
        }
        if (size !in 1L..limit) {
            throw ApiException("文件为空或超过手机可保存的大小")
        }
        return size to stamp
    }

    /** Pin the message, original grant and file stamp before the picker. Store no file path in saved state. */
    suspend fun prepareManagedSave(
        item: SafeLibraryArtifact,
        cache: File,
        allowed: DeliveryPermission,
    ): ManagedSave = prepareManagedSave(item, cache, allowed, null, null)

    suspend fun prepareReportSave(
        preview: ReportPreview,
        published: PublishedReport,
        cache: File,
        allowed: DeliveryPermission,
    ): ManagedSave = prepareManagedSave(preview.item, cache, allowed, published, preview.digest)

    private suspend fun prepareManagedSave(
        item: SafeLibraryArtifact,
        cache: File,
        allowed: DeliveryPermission,
        report: PublishedReport?,
        snapshot: String?,
    ): ManagedSave {
        val reference =
            item.deliveryReference()?.takeIf { if (report == null) it.canStage else it.mime == "text/markdown" }
                ?: throw ApiException("此文件不能分块另存，请在原会话核对大小和格式")
        val bound = lease(item, allowed)
        withContext(Dispatchers.IO) { cache.checkManagedSpace(if (reference.media || report != null) 1L else reference.size) }
        val original = source(item, bound)
        bound.verify()
        if (reference.media) {
            return ManagedSave(
                cache,
                reference.size,
                item.title,
                reference.mime,
                bound,
                recheck = { source(item, bound) },
                fetch = { consume ->
                    request(mediaEndpoint(item, original), bound, body = null, streaming = true) { response ->
                        response.readGeneratedImage(reference.mime, MAX_NATIVE_IMAGE_BYTES, bound::verify, consume)
                    }
                },
                pin = { versions.verifyDigest(item, "source", it, bound) },
            )
        }
        // The helper verifies the snapshot and the output path, but publishes
        // neither a size nor a content hash for DOCX/PDF. Bind stat before
        // the picker, then pin the first complete, format-checked transfer.
        val path = report?.resolve(original) ?: original.path
        val name = report?.name ?: item.title
        val mime = report?.mime ?: reference.mime
        if (deliverySegments(path)?.lastOrNull() != name) throw ApiException(CHANGED)
        val completed = if (report == null) original.completedAt else null
        val expected = stat(item, path, bound, if (report == null) reference.size else Long.MAX_VALUE, completed)
        val size = expected.first
        if (report == null && size != reference.size) throw ApiException(CHANGED)
        if (report?.format == ReportFormat.Markdown && size != reference.size) throw ApiException(CHANGED)
        if (report != null) withContext(Dispatchers.IO) { cache.checkManagedSpace(size) }
        val variant = if (report == null) "source" else "report:$snapshot:${report.format.extension}:${report.marker}"
        val endpoint = scopedEndpoint("/api/fs/download", item, path)
        bound.verify()
        return ManagedSave(
            cache,
            size,
            name,
            mime,
            bound,
            recheck = {
                val same = source(item, bound)
                if (same.path != original.path ||
                    same.completedAt != original.completedAt ||
                    stat(item, path, bound, size, completed) != expected
                ) {
                    throw ApiException(CHANGED)
                }
            },
            fetch = { consume ->
                request(endpoint, bound, body = null, streaming = true) { response ->
                    val body = response.body
                    if (!response.matchesFile(path) || !response.matchesManagedFormat(mime)) {
                        throw ApiException("服务未返回对应格式的附件，请在原会话核对文件")
                    }
                    val length = body.contentLength()
                    if (response.header("Content-Range") != null || length >= 0 && length != size) {
                        throw ApiException(CHANGED)
                    }
                    consume(body.byteStream())
                }
            },
            pin = { digest ->
                if (report?.format == ReportFormat.Markdown && digest != snapshot) throw ApiException(CHANGED)
                versions.verifyDigest(item, variant, digest, bound)
            },
            pdfReader = pdfReader.takeIf { report?.format == ReportFormat.Pdf },
        )
    }

    suspend fun reportSource(
        item: SafeLibraryArtifact,
        original: ServerDelivery,
        lease: DeliveryLease,
        stage: FileChannel? = null,
    ): ReportSnapshot {
        if (item.deliveryReference()?.mime != "text/markdown" || !original.matches(item)) throw ApiException(CHANGED)
        if (original.size > MAX_REPORT_SOURCE_BYTES) throw ApiException("报告超过 8 MiB，可直接保存原件")
        val path = original.path
        val before = stat(item, path, lease, MAX_REPORT_SOURCE_BYTES, original.completedAt)
        if (before.first != original.size) throw ApiException(CHANGED)
        val endpoint = scopedEndpoint("/api/fs/download", item, path)
        val snapshot =
            request(endpoint, lease, body = null, streaming = true) { response ->
                val length = response.body.contentLength()
                if (!response.matchesFile(path) ||
                    !response.matchesManagedFormat("text/markdown") ||
                    response.header("Content-Range") != null ||
                    length >= 0 &&
                    length != original.size
                ) {
                    throw ApiException(CHANGED)
                }
                response.body.byteStream().readReportSnapshot(original.size, lease, stage)
            }
        if (stat(item, path, lease, MAX_REPORT_SOURCE_BYTES, original.completedAt) != before) throw ApiException(CHANGED)
        withContext(Dispatchers.IO) { versions.verifyDigest(item, "source", snapshot.digest, lease) }
        lease.verify()
        return snapshot
    }

    private suspend fun readFile(
        item: SafeLibraryArtifact,
        path: String,
        expectedSize: Long,
        lease: DeliveryLease,
        completedAt: Long? = null,
    ): ByteArray {
        val before = stat(item, path, lease, completedAt = completedAt)
        if (before.first != expectedSize) throw ApiException(CHANGED)
        val endpoint = scopedEndpoint("/api/fs/download", item, path)
        val bytes =
            request(endpoint, lease, body = null) { response ->
                if (!response.matchesFile(path)) throw ApiException("服务未返回对应附件")
                val source = response.body.source()
                if (source.request(before.first + 1L)) throw ApiException(CHANGED)
                val bytes = source.readByteArray()
                if (bytes.size.toLong() != before.first) throw ApiException(CHANGED)
                val mime = generatedMime(path)
                if (mime?.startsWith("image/") == true &&
                    imageMime(bytes) != mime
                ) {
                    throw ApiException("图片格式不匹配")
                }
                bytes
            }
        if (stat(item, path, lease, completedAt = completedAt) != before) throw ApiException(CHANGED)
        verifyVersion(item, "source", bytes, lease)
        lease.verify()
        return bytes
    }

    /** Reuse the receipt established by a successful attachment preview or save.
     * An editor can never acquire a new attachment pin by reading a workspace file. */
    suspend fun editorDigest(
        item: SafeLibraryArtifact,
        current: DeliveryPermission,
    ): String =
        withContext(Dispatchers.IO) {
            versions.pinnedSource(item, lease(item, current))
        }

    private suspend fun verifyVersion(
        item: SafeLibraryArtifact,
        variant: String,
        bytes: ByteArray,
        lease: DeliveryLease,
    ) {
        lease.verify()
        if (!currentReceipt(item)) throw ApiException(CHANGED)
        versions.verify(item, variant, bytes, lease)
    }

    suspend fun json(
        url: HttpUrl,
        lease: DeliveryLease,
        body: RequestBody? = null,
        limit: Int = RESPONSE_LIMIT,
        skipKeys: Set<String> = emptySet(),
    ): JSONObject =
        request(url, lease, body) { response ->
            require(response.body.contentType()?.subtype == "json")
            val source = response.body.source()
            if (source.request(limit + 1L)) {
                throw ApiException("文件信息过长，无法核实来源")
            }
            val data = source.readByteArray().decodeToString(throwOnInvalidSequence = true)
            val result =
                StrictJsonReader(
                    data,
                    maxDepth = 32,
                    maxKeys = 256,
                    maxItems = 4096,
                    skipKeys = skipKeys,
                ).read() as JSONObject
            require(
                !result.has("error") &&
                    (!result.has("success") || result.opt("success") == true) &&
                    (!result.has("ok") || result.opt("ok") == true),
            )
            if (result.has("profile")) require(result.opt("profile") == url.queryParameter("profile"))
            if (result.has("session_id") && body == null) require(result.opt("session_id") == url.queryParameter("session_id"))
            if (result.has("ref")) {
                val ref = requireNotNull(result.optJSONObject("ref"))
                require(
                    !ref.has("ref") &&
                        !ref.has("error") &&
                        (!ref.has("ok") || ref.opt("ok") == true) &&
                        (!ref.has("profile") || ref.opt("profile") == url.queryParameter("profile")) &&
                        (!ref.has("session_id") || ref.opt("session_id") == url.queryParameter("session_id")) &&
                        (!ref.has("path") || ref.opt("path") == url.queryParameter("path")),
                )
            }
            result
        }

    private suspend fun <T> request(
        url: HttpUrl,
        lease: DeliveryLease,
        body: RequestBody?,
        streaming: Boolean = false,
        decode: (Response) -> T,
    ): T {
        lease.verify()
        val writing = body != null

        fun verifyResponse() {
            try {
                lease.verify()
            } catch (revoked: ApiException) {
                // The server may already have committed a write. A local access change is
                // never a confirmed rejection of an operation sent on the wire.
                if (writing) throw ApiException(UNKNOWN, maybeAccepted = true)
                throw revoked
            }
        }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Cache-Control", "no-store")
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(lease::verify))
                .apply { if (body != null) post(body) }
                .build()
        services?.invoke()?.let { it.requireRead(it.requestTarget(request), manual = true) }
        lease.verify()
        val result =
            suspendCancellableCoroutine<T> { continuation ->
                val client =
                    if (writing) {
                        http
                            .newBuilder()
                            .readTimeout(
                                310L,
                                TimeUnit.SECONDS,
                            ).callTimeout(310L, TimeUnit.SECONDS)
                            .build()
                    } else if (streaming) {
                        // Overall duration depends on file size. A stalled socket
                        // still times out and cancellation closes the actual call.
                        http
                            .newBuilder()
                            .callTimeout(0L, TimeUnit.SECONDS)
                            .readTimeout(60L, TimeUnit.SECONDS)
                            .build()
                    } else {
                        http
                    }
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            val error =
                                if (e is NativeWriteGuardAbortedException) {
                                    ApiException(
                                        DENIED,
                                        403,
                                    )
                                } else {
                                    readFailure(writing, e)
                                }
                            continuation.resumeWith(Result.failure(error))
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            val decoded =
                                runCatching {
                                    response.use {
                                        if (it.code != 200) throw responseError(it.code, writing)
                                        verifyResponse()
                                        decode(it)
                                    }
                                }.recoverCatching { throw (it as? ApiException ?: readFailure(writing)) }
                            continuation.resumeWith(decoded)
                        }
                    },
                )
            }
        verifyResponse()
        return result
    }

    private fun readFailure(
        writing: Boolean,
        error: IOException? = null,
    ) = if (writing) {
        ApiException(
            UNKNOWN,
            maybeAccepted = true,
        )
    } else {
        val reason = error?.let { transportIssue(it) }?.let(::connectionProblem) ?: "无法完整读取文件，请检查连接后重试"
        ApiException(reason, retryable = true)
    }

    private fun responseError(
        code: Int,
        writing: Boolean,
    ) = when (code) {
        401 -> ApiException("登录已失效。请重新连接。", code)
        403 -> ApiException(DENIED, code)
        429 -> ApiException(connectionProblem(ServiceIssue.RATE_LIMITED), code)
        404, 405, 501 -> ApiException("文件不存在或当前服务不支持此操作", code)
        409 -> ApiException("当前工作区不支持此操作", code)
        413 -> ApiException("文件超过大小限制，请在原会话让 Bot 压缩图片或拆分文件", code)
        422 -> ApiException("报告引用或格式无法导出，请先检查原文件", code)
        else -> readFailure(writing)
    }
}
