package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal enum class ReportFormat(
    val extension: String,
    val label: String,
) {
    Markdown("md", "Markdown"),
    Word("docx", "Word"),
    Pdf("pdf", "PDF"),
}

internal class ReportPreview(
    val item: SafeLibraryArtifact,
    val lease: DeliveryLease,
    val content: String,
    val digest: String,
    val unavailable: Map<ReportFormat, String>,
    val truncated: Boolean = false,
)

private const val UNCERTAIN = "导出结果尚未确认，请先到原工作区核对，避免重复生成"
private const val UNSUPPORTED = "当前服务不支持报告导出"
private const val REJECTED = "无法核实报告格式"
private const val CHANGED_REPORT = "报告已变化，请重新打开预览"
private const val PENDING = "pending"
private val suffixPattern = Regex("(?:-[0-9a-f]{10})?")
private val reportAttempt = Regex("[0-9a-f]{32}")

internal data class VerifiedReportOutput(
    val path: String,
    val name: String,
    val suffix: String,
    val images: Int,
)

/** The snapshot hash belongs to the source, not to the generated document. Validate the
 * entire native receipt against the original read before offering the output for download. */
internal fun verifiedReportOutput(
    result: JSONObject,
    resolvedPath: String,
    snapshotDigest: String,
    format: ReportFormat,
): VerifiedReportOutput? {
    val key = format.extension
    val accepted = result.optJSONObject("formats")?.optJSONObject(key) ?: return null
    val requested = result.optJSONArray("requested") ?: return null
    val outputs = result.optJSONObject("outputs") ?: return null
    val output = outputs.optJSONObject(key) ?: return null
    if (result.opt("ok") != true ||
        result.opt("snapshot_sha256") != snapshotDigest ||
        requested.length() != 1 ||
        requested.opt(0) != key ||
        outputs.length() != 1 ||
        output.opt("verified") != true ||
        accepted.opt("available") != true ||
        accepted.has("reason")
    ) {
        return null
    }
    for (node in listOf(result, accepted, output)) {
        if (node.has("error") ||
            node.has("ref") ||
            listOf("ok", "accepted", "success", "verified").any { node.has(it) && node.opt(it) != true }
        ) {
            return null
        }
    }
    val stem = workspaceFileBasename(resolvedPath).substringBeforeLast('.')
    if (stem.isBlank()) return null
    val name = "$stem.$key"
    if (!isSafeWorkspaceLeafName(name)) return null
    val prefix = resolvedPath.substringBeforeLast('.') + "-export"
    val target = result.opt("out_dir") as? String ?: return null
    if (!target.startsWith(prefix) || !isValidWorkspaceRemotePath(target)) return null
    val suffix = target.removePrefix(prefix)
    if (!suffixPattern.matches(suffix)) return null
    val path = workspaceJoinPath(target, name)
    if (path != output.opt("path")) return null
    val images =
        if (format == ReportFormat.Markdown) {
            output.nativeInteger("images")?.takeIf { it in 0..Int.MAX_VALUE }?.toInt() ?: return null
        } else {
            0
        }
    return VerifiedReportOutput(path, name, suffix, images)
}

internal class PublishedReport private constructor(
    val folder: String,
    val name: String,
    val format: ReportFormat,
    val images: Int,
    val marker: String,
) {
    val mime = requireNotNull(generatedMime(name))

    fun resolve(source: ServerDelivery): String {
        val separator = if ('\\' in source.path) "\\" else "/"
        return source.path.removeSuffix(source.name) + folder + separator + name
    }

    companion object {
        /** Never persist or download an absolute path supplied by a helper. Reconstruct the
         * only permissible target from the newly verified source and a native folder suffix. */
        fun restore(
            item: SafeLibraryArtifact,
            format: ReportFormat,
            marker: String?,
        ): PublishedReport? {
            if (marker == null || item.deliveryReference()?.mime != "text/markdown") return null
            val parts = marker.split(':')
            val legacy = parts.size == 3 && parts[0] == "v1"
            val scoped = parts.size == 4 && parts[0] == "v2" && reportAttempt.matches(parts[3])
            if ((!legacy && !scoped) || !suffixPattern.matches(parts[1])) return null
            val images = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val stem = item.title.substringBeforeLast('.')
            val name = "$stem.${format.extension}"
            if (safeAttachmentBasename(name) != name) return null
            return PublishedReport("$stem-export${parts[1]}", name, format, images, marker)
        }

        fun verified(
            result: JSONObject,
            original: ServerDelivery,
            preview: ReportPreview,
            format: ReportFormat,
        ): PublishedReport? {
            if (!original.matches(preview.item)) return null
            val output = verifiedReportOutput(result, original.path, preview.digest, format) ?: return null
            val suffix = output.suffix
            val images = output.images
            // Removing an export directory can make the next native export reuse that path.
            // A newly confirmed export needs its own first-read fingerprint even in that case.
            val attempt =
                java.util.UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
            val receipt =
                restore(preview.item, format, "v2:$suffix:$images:$attempt") ?: return null
            return receipt.takeIf { it.resolve(original) == output.path }
        }
    }
}

/** Only source-bound digests and the verified native output suffix are retained per account. */
internal class ReportLedger(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean,
) {
    constructor(prefs: SharedPreferences) : this(
        read = { prefs.getString(it, null) },
        write = { key, value -> prefs.edit().putString(key, value).commit() },
    )

    fun key(
        preview: ReportPreview,
        format: ReportFormat,
    ): String {
        val item = preview.item
        val path = item.inIndexScope(item.deliveryReference()?.pathKey ?: item.id)
        return "report." +
            phoneTextDigest("$path:${item.messageId}:${preview.digest}:${format.extension}")
    }

    fun state(
        preview: ReportPreview,
        format: ReportFormat,
    ) = read(key(preview, format))

    fun matches(
        key: String,
        marker: String,
    ) = read(key) == marker

    suspend fun persist(
        key: String,
        value: String?,
    ) = withContext(Dispatchers.IO) {
        if (!write(key, value)) throw ApiException("无法保存导出记录，请检查手机存储空间")
    }
}

internal fun reportUnavailable(response: JSONObject): Map<ReportFormat, String> =
    buildMap {
        val formats = response.optJSONObject("formats")
        for (format in ReportFormat.entries) {
            val option = formats?.optJSONObject(format.extension)
            if (option?.opt("available") == true && !option.has("reason")) continue
            put(
                format,
                when (option?.nativeText("reason")) {
                    "remote_workspace" -> "当前远程工作区不支持导出"
                    "python_docx_missing", "needs_word", "documents_env_missing" -> "服务端缺少文档组件"
                    "libreoffice_missing" -> "服务端缺少 LibreOffice"
                    else -> if (option?.opt("available") == false) "当前格式不可用" else REJECTED
                },
            )
        }
    }

internal class ReportExports(
    private val files: ServerDeliveryClient,
    private val ledger: ReportLedger,
    private val cache: File,
) {
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    fun receipt(
        preview: ReportPreview,
        format: ReportFormat,
    ) = PublishedReport.restore(preview.item, format, ledger.state(preview, format))

    fun uncertain(
        preview: ReportPreview,
        format: ReportFormat,
    ) = ledger.state(preview, format) == PENDING

    suspend fun preview(
        item: SafeLibraryArtifact,
        allowed: () -> Boolean,
    ): ReportPreview {
        if (item.deliveryReference()?.mime != "text/markdown") throw ApiException("请选择 Markdown 报告")
        val lease = files.lease(item, allowed)
        val original = files.source(item, lease)
        val snapshot = files.reportSource(item, original, lease)
        val unavailable =
            try {
                val url = files.scopedEndpoint("/api/fs/export-report/preflight", item, original.path)
                reportUnavailable(files.json(url, lease))
            } catch (failure: ApiException) {
                if (failure.httpCode == 401 || failure.httpCode == 403) throw failure
                val reason =
                    if (failure.httpCode in
                        setOf(404, 405, 501)
                    ) {
                        UNSUPPORTED
                    } else {
                        "未能检查导出能力，请重试"
                    }
                ReportFormat.entries.associateWith { reason }
            }
        lease.verify()
        return ReportPreview(item, lease, snapshot.excerpt, snapshot.digest, unavailable, snapshot.truncated)
    }

    suspend fun export(
        preview: ReportPreview,
        format: ReportFormat,
        retryConfirmed: Boolean,
    ): PublishedReport {
        preview.lease.verify()
        preview.unavailable[format]?.let { throw ApiException(it) }
        val key = ledger.key(preview, format)
        if (!inFlight.add(key)) throw ApiException("正在导出，请稍候")
        try {
            if (!retryConfirmed) receipt(preview, format)?.let { return it }
            val previous = ledger.state(preview, format)
            if (previous == PENDING &&
                !retryConfirmed
            ) {
                throw ApiException(UNCERTAIN, maybeAccepted = true)
            }
            val item = preview.item
            val original = files.source(item, preview.lease)
            val url =
                files
                    .endpoint(
                        "/api/fs/export-report",
                    ).addQueryParameter("profile", item.profile)
                    .build()
            val result =
                try {
                    withContext(Dispatchers.IO) {
                        cache.checkManagedSpace(original.size)
                        cache.withDeliveryStage { stage, _ ->
                            val snapshot = files.reportSource(item, original, preview.lease, stage)
                            if (snapshot.digest != preview.digest) throw ApiException(CHANGED_REPORT)
                            val body = ReportRequestBody(original.path, item.sessionId, format, stage, snapshot, preview.lease)
                            preview.lease.verify()
                            ledger.persist(key, PENDING)
                            try {
                                files.json(url, preview.lease, body)
                            } catch (error: ApiException) {
                                if (error.maybeAccepted) throw ApiException(UNCERTAIN, maybeAccepted = true)
                                // An explicit denial cannot resolve an earlier lost receipt.
                                if (previous != PENDING) ledger.persist(key, previous)
                                throw error
                            }
                        }
                    }
                } catch (_: UnsupportedOperationException) {
                    throw ApiException("本机无法安全暂存报告，可直接保存原件")
                } catch (_: IOException) {
                    if (ledger.matches(key, PENDING)) throw ApiException(UNCERTAIN, maybeAccepted = true)
                    throw ApiException("无法暂存报告，请检查手机存储空间")
                }
            val delivered =
                PublishedReport.verified(result, original, preview, format)
                    ?: throw ApiException(UNCERTAIN, maybeAccepted = true)
            try {
                withContext(NonCancellable) {
                    preview.lease.verify()
                    ledger.persist(key, delivered.marker)
                    try {
                        preview.lease.verify()
                    } catch (revoked: ApiException) {
                        ledger.persist(key, PENDING)
                        throw revoked
                    }
                }
            } catch (error: ApiException) {
                throw ApiException(UNCERTAIN, maybeAccepted = true)
            }
            return delivered
        } finally {
            inFlight.remove(key)
        }
    }

    suspend fun prepareSave(
        preview: ReportPreview,
        report: PublishedReport,
        allowed: DeliveryPermission,
    ): ManagedSave {
        preview.lease.verify()
        val saved =
            receipt(preview, report.format)?.takeIf { it.marker == report.marker }
                ?: throw ApiException(CHANGED_REPORT)
        val key = ledger.key(preview, saved.format)
        return files.prepareReportSave(preview, saved, cache) {
            allowed() && preview.lease.current() && ledger.matches(key, saved.marker)
        }
    }
}
