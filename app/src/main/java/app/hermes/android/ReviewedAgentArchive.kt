package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** An immutable review binds the exact payload to the source profile, destination and inspected manifest. */
internal class ReviewedAgentArchive private constructor(
    val profile: String,
    val preview: AgentImportPreview,
    val manifestOnly: Boolean,
    val report: ScrubReport?,
    private val payload: ByteArray?,
) {
    private val used = AtomicBoolean()
    val size: Int get() = payload?.size ?: 0
    val containsPersonal: Boolean get() =
        preview.containsPersonalMemory ||
            preview.containsUserProfile ||
            preview.containsSessions ||
            preview.includedEntries.any { it.substringBefore('/').lowercase() in PERSONAL_DATA_ROOT_NAMES }
    val containsActions: Boolean get() =
        preview.includedEntries.any {
            it.substringBefore('/').lowercase() in setOf("config.yaml", "mcp.json", "skills", "plugins", "cron", "hooks", "scripts")
        }
    val ready: Boolean get() = preview.canImport && payload != null && size in 1..AGENT_STAGE_LIMIT && !used.get()

    fun consume(
        profile: String,
        personal: Boolean,
        actions: Boolean,
    ): ByteArray {
        if (!ready ||
            profile != this.profile ||
            containsPersonal &&
            !personal ||
            containsActions &&
            !actions ||
            !used.compareAndSet(false, true)
        ) {
            throw AgentArchiveProblem("导入范围或确认已变化。请重新检查文件。")
        }
        return checkNotNull(payload).copyOf()
    }

    companion object {
        suspend fun prepare(
            profile: String,
            source: ByteArray,
            requested: String?,
            existing: Set<String>,
            version: String,
        ): ReviewedAgentArchive =
            withContext(Dispatchers.Default) {
                if (source.size !in 1..AGENT_STAGE_LIMIT || !nativeProfileName.matches(profile)) {
                    throw AgentArchiveProblem("请检查 Bot 和文件大小。仅支持 16 MiB 以内的归档。")
                }
                try {
                    val manifestOnly = source.size < 2 || source[0] != 0x1f.toByte() || source[1] != 0x8b.toByte()
                    val archive =
                        if (manifestOnly) {
                            if (source.size > 262144) throw AgentArchiveProblem("请选择 .tar.gz 归档，或不超过 256 KiB 的 YAML 清单。")
                            val manifest = source.decodeToString(throwOnInvalidSequence = true)
                            val first =
                                inspectDistributionYamlForImport(
                                    manifest,
                                    existingProfiles = existing,
                                    targetNameOverride = requested,
                                    currentHermesVersion = version,
                                )
                            if (!first.canImport) return@withContext ReviewedAgentArchive(profile, first, true, null, null)
                            val path = "${first.targetName}/$DISTRIBUTION_MANIFEST_FILENAME"
                            TarGzCodec.writeTarGz(listOf(TarArchiveEntry(path, '0'.code.toByte(), source)))
                        } else {
                            source.copyOf()
                        }
                    val preview = inspectTarGzForImport(archive, existing, requested, version)
                    if (!preview.canImport) return@withContext ReviewedAgentArchive(profile, preview, manifestOnly, null, null)
                    // Never pass a pasted path, a stale picker URI, the original PAX metadata, or a link to the importer.
                    val clean =
                        scrubProfileArchive(
                            archive,
                            AgentExportSelection(includePersonalMemory = true, includeUserProfile = true, includeSessions = true),
                            fallbackRootName = preview.targetName,
                        )
                    if (clean.report.includedFiles != preview.includedEntries || clean.report.excludedFiles.isNotEmpty()) {
                        throw AgentArchiveProblem("含受保护的文件或无法核对的文本。请从原 Bot 重新导出。")
                    }
                    if (clean.archiveBytes.size > AGENT_STAGE_LIMIT) throw AgentArchiveProblem("整理后的归档超过 16 MiB。请减少内容。")
                    val verified = inspectTarGzForImport(clean.archiveBytes, existing, requested, version)
                    if (verified != preview) throw AgentArchiveProblem("清单内容已变化。请检查敏感信息并重新导出。")
                    ReviewedAgentArchive(profile, verified, manifestOnly, clean.report, clean.archiveBytes)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (known: AgentArchiveProblem) {
                    throw known
                } catch (_: Exception) {
                    throw AgentArchiveProblem("无法读取归档或清单。请检查文件格式、清单字段和完整性。")
                }
            }
    }
}

internal fun acceptedAgentUpload(
    receipt: JSONObject,
    profile: String,
    fileName: String,
    expectedSize: Int,
): String {
    fun invalid(): Nothing = throw AgentArchiveProblem("未能核对上传回执。已停止导入，请检查服务器上的文件。")
    if (receipt.opt("ok") != true || receipt.nativeInteger("size") != expectedSize.toLong()) invalid()
    val rawPath = receipt.opt("path") as? String ?: invalid()
    val path = rawPath.replace('\\', '/')
    if ((!path.startsWith('/') && !Regex("^[a-zA-Z]:/").containsMatchIn(path)) ||
        path.any { it.isISOControl() } ||
        path.split('/').any { it == "." || it == ".." }
    ) {
        invalid()
    }
    val leaf = path.substringAfterLast('/')
    if (!Regex("web-[0-9a-f]{16}-" + Regex.escape(fileName)).matches(leaf)) invalid()
    val home = path.substringBeforeLast('/').removeSuffix("/uploads")
    if (home.isBlank() || path != "$home/uploads/$leaf") invalid()
    if (profile != "default" && !home.endsWith("/profiles/$profile")) invalid()
    if (receipt.has("staged_upload")) {
        val descriptor = receipt.optJSONObject("staged_upload") ?: invalid()
        val root = descriptor.opt("profile_home") as? String ?: invalid()
        if (descriptor.opt("path") != rawPath ||
            root.replace('\\', '/').trimEnd('/') != home ||
            (descriptor.opt("install_id") as? String).isNullOrBlank()
        ) {
            invalid()
        }
    }
    return rawPath
}

internal fun agentDistributionNotice(
    error: Exception,
    writing: Boolean,
): String =
    when {
        error is CancellationException -> throw error
        error is AgentArchiveProblem -> error.notice
        error is ApiException && error.httpCode == 413 -> "文件过大。请减少归档内容。"
        error is ApiException && error.httpCode == 429 -> "请求过多。请稍后再试。"
        error is ApiException && error.httpCode == 403 -> "当前账号无权操作。请检查 Bot 和文件权限。"
        error is ApiException && error.httpCode in setOf(404, 405) -> "请核对文件路径和当前实例支持的功能。"
        error is ApiException && error.httpCode == 401 -> LOGIN_EXPIRED_MESSAGE
        error is ApiException && error.httpCode == 409 -> "此名称已被占用。请选择其他 Bot ID。"
        writing -> "结果未确认。请刷新 Bot 列表，先核对目标，避免重复提交。"
        else -> "暂时无法读取。请检查连接后重试。"
    }
