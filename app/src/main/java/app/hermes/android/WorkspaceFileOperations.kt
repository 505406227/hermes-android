package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

private const val UNCONFIRMED_SAVE = "写入结果未确认。请核对原文件，避免再次覆盖。"
private const val UNCONFIRMED_EXPORT = "导出结果未确认。请先检查原文件旁的导出目录。"

internal data class WorkspaceFileReference(
    val entry: WorkspaceFileEntry,
    val lockedRoot: String? = null,
    val stat: WorkspaceFileStat? = null,
    val artifact: TrackedArtifact? = null,
    val isPublished: Boolean = false,
) {
    // A report opened from an export receipt is a pinned snapshot. Editing its
    // source remains available, as does opening the output via the ordinary file list.
    val reportVersion: String? get() =
        stat?.let {
            phoneTextDigest(taskKey("export", path, it.path, it.sizeBytes.toString(), it.stamp, it.mtimeMs?.toString())).take(24)
        }
    val savedVersion: String? get() =
        if (area == FileArea.Workspace) {
            reportVersion
        } else {
            entry.version?.let {
                phoneTextDigest(taskKey("managed", lockedRoot, path, size.toString(), it)).take(24)
            }
        }
    val path get() = entry.path
    val profile get() = entry.provenance.profile
    val sessionId get() = entry.provenance.sessionId
    val area get() = entry.area
    val resolvedPath get() = stat?.path ?: path
    val size get() = stat?.sizeBytes ?: entry.sizeBytes
    val canEdit get() =
        !isPublished &&
            entry.direct &&
            (
                path == resolvedPath ||
                    sessionId != null &&
                    path.startsWith("/workspace/") &&
                    resolvedPath.endsWith(path.removePrefix("/workspace"))
            )
    val mime get() =
        entry.mimeType.takeIf { it.matches(Regex("[a-zA-Z0-9.+_-]+/[a-zA-Z0-9.+_-]+")) }
            ?: generatedMime(entry.name) ?: "application/octet-stream"
}

internal data class FileSection(
    val start: Int,
    val end: Int,
    val prior: List<Int> = emptyList(),
)

internal data class WorkspaceDocument(
    val file: WorkspaceFileReference,
    val source: WorkspaceFileTextContent?,
    val draft: String = source?.text.orEmpty(),
    val preflight: WorkspaceReportExportPreflight? = null,
    val output: WorkspaceReportExportResult? = null,
    val exportedFile: WorkspaceFileReference? = null,
    val section: FileSection = FileSection(0, workspacePageEnd(draft, 0)),
) {
    val editable get() = file.canEdit && source?.editable == true
    val dirty get() = source != null && draft != source.text
    val canExport get() =
        file.area == FileArea.Workspace &&
            source?.markdown == true &&
            editable &&
            !dirty &&
            draft.isNotBlank()

    fun offered(format: ReportFormat): Boolean =
        canExport &&
            preflight?.formats?.singleOrNull { it.format == format.extension }?.available == true

    fun edit(value: String): WorkspaceDocument =
        if (!editable || draft == value) {
            this
        } else {
            copy(
                draft = value,
                preflight = null,
                output = null,
                exportedFile = null,
                section = FileSection(0, workspacePageEnd(value, 0)),
            )
        }

    fun replaceSection(value: String): WorkspaceDocument {
        if (!editable) return this
        val result = draft.replaceRange(section.start, section.end, value)
        return if (result == draft) {
            this
        } else {
            copy(
                draft = result,
                preflight = null,
                output = null,
                exportedFile = null,
                section = section.copy(end = section.start + value.length),
            )
        }
    }

    fun move(forward: Boolean): WorkspaceDocument {
        val start = section.start
        val end = section.end
        val prior = section.prior
        if (!forward) {
            val previous = prior.lastOrNull() ?: return this
            return copy(section = FileSection(previous, start, prior.dropLast(1)))
        }
        if (end >= draft.length) return this
        val history = if (end > start) prior + start else prior
        return copy(section = FileSection(end, workspacePageEnd(draft, end), history))
    }
}

private fun changed(): Nothing = throw ApiException(WORKSPACE_CHANGED)

/** Kept only while the editor is open. Reuse the read-text response and
 * existing source check, without downloading the attachment a second time. */
internal class LibraryEditProof(
    val item: SafeLibraryArtifact,
    val client: ServerDeliveryClient,
    val current: DeliveryPermission,
) {
    fun original(
        record: TrackedArtifact,
        message: SessionMessage,
    ): ServerDelivery {
        if (!current() ||
            record.profile != item.profile ||
            record.sessionId != item.sessionId ||
            record.area != FileArea.Workspace ||
            record.latest.sourceKind != ArtifactSourceKind.TOOL_OUTPUT ||
            record.latest.messageId != item.messageId
        ) {
            changed()
        }
        return ServerDelivery.from(message)?.takeIf { it.matches(item) && it.path == record.path } ?: changed()
    }

    fun checkVersion(
        record: ServerDelivery,
        file: WorkspaceFileReference,
    ) {
        val modified = file.stat?.mtimeMs
        val completed = record.completedAt
        if (file.size != record.size ||
            file.resolvedPath != record.path ||
            item.writeDigest == null &&
            completed != null &&
            modified != null &&
            modified >= completed + 1_000L
        ) {
            changed()
        }
    }
}

private fun WorkspaceFileReference.validates(text: WorkspaceFileTextContent): Boolean =
    text.path == path && text.area == area && text.byteSize == size && text.resolvedPath == resolvedPath

/** One owner per route. An instance listing is never evidence of a Bot workspace file, or
 * vice versa. A session can have its own /workspace, while list and rename take no session. */
internal class WorkspaceFileOperations(
    private val client: WorkspaceFileClient,
    private val owner: TaskOwner,
    private val label: String,
    private val ledger: ReportLedger,
    private val library: LibraryEditProof? = null,
    private val routeEpoch: () -> Long = { 0L },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val expand: suspend (String, String, Long, () -> Unit) -> ExpandedMessageResult,
) {
    private val profile get() = owner.profile
    private var deferredDefaultCwd: String? = null
    private var deferredDefaultCwdEpoch: Long? = null
    private var deferredDefaultCwdUntilMs: Long? = null

    private fun clearDeferredDefaultCwd() {
        deferredDefaultCwd = null
        deferredDefaultCwdEpoch = null
        deferredDefaultCwdUntilMs = null
    }

    suspend fun directory(
        area: FileArea,
        path: String?,
        verify: () -> Unit,
    ): WorkspaceDirectoryListing =
        when (area) {
            FileArea.Managed -> client.listFiles(profile, path, verify)
            FileArea.Workspace -> {
                val currentEpoch = routeEpoch()
                val now = nowMs()
                val targetPath =
                    if (path != null) {
                        path
                    } else {
                        val cached =
                            deferredDefaultCwd?.takeIf {
                                deferredDefaultCwdEpoch == currentEpoch &&
                                    deferredDefaultCwdUntilMs?.let { until -> now < until } == true
                            }
                        if (cached != null) {
                            cached
                        } else {
                            clearDeferredDefaultCwd()
                            client.getDefaultCwd(profile, verify)
                        }
                    }
                try {
                    client.listFs(profile, targetPath, beforeSend = verify).also {
                        clearDeferredDefaultCwd()
                    }
                } catch (deferred: ServiceReadDeferred) {
                    if (path == null && routeEpoch() == currentEpoch && deferred.retryAtMs != null) {
                        deferredDefaultCwd = targetPath
                        deferredDefaultCwdEpoch = currentEpoch
                        deferredDefaultCwdUntilMs = deferred.retryAtMs
                    } else {
                        clearDeferredDefaultCwd()
                    }
                    throw deferred
                } catch (error: Exception) {
                    clearDeferredDefaultCwd()
                    throw error
                }
            }
        }

    private fun checkEntry(entry: WorkspaceFileEntry) {
        if (!entry.direct ||
            entry.provenance.profile != profile ||
            entry.provenance.serverOrigin.trimEnd('/') != owner.server.trimEnd('/') ||
            entry.path != entry.provenance.path ||
            workspaceFileBasename(entry.path) != entry.name
        ) {
            changed()
        }
    }

    suspend fun verifyManaged(
        entry: WorkspaceFileEntry,
        root: String?,
        verify: () -> Unit,
    ) {
        checkEntry(entry)
        if (entry.area != FileArea.Managed || entry.provenance.sessionId != null || entry.version == null) changed()
        val parent = workspaceParentPath(entry.path, root) ?: changed()
        val latest = client.listFiles(profile, parent, verify)
        if (latest.lockedRoot != root || latest.entries.singleOrNull { it.path == entry.path } != entry) changed()
    }

    /** A cached discovery is not authority to access a file. The original authenticated
     * row must still identify the same tool result or visible assistant link. */
    private suspend fun confirmSource(
        item: TrackedArtifact,
        verify: () -> Unit,
    ): ServerDelivery? {
        verify()
        if (!item.scope.ownedBy(owner) || !item.scope.valid) changed()
        if (item.latest.sourceKind == ArtifactSourceKind.REPORT_EXPORT) return null
        val row = item.latest.messageId?.takeIf { it > 0L } ?: changed()
        val response = expand(profile, item.sessionId, row, verify)
        verify()
        val original =
            when (response) {
                is ExpandedMessageResult.Loaded -> response.message
                is ExpandedMessageResult.Denied, ExpandedMessageResult.Hidden -> throw ApiException(FILE_SOURCE_CHANGED, 403)
                ExpandedMessageResult.NotFound -> throw ApiException("找不到原消息。请回到原对话核对。", 404)
                ExpandedMessageResult.Unsupported -> throw ApiException("服务无法核对原消息。请从原目录选择文件。", 405)
                is ExpandedMessageResult.Failure -> throw ApiException("未能核对原消息。请检查连接后重试。")
            }
        if (original.serverId != row ||
            original.isInternalNotification ||
            original.truncated ||
            original.toolDevice != null ||
            original.toolFailed == true ||
            (original.toolStatus != null && original.toolStatus != "completed") ||
            original.delegationNotice != null
        ) {
            changed()
        }
        val message = mapHistory(listOf(original)).singleOrNull()?.takeIf { it.role == "assistant" } ?: changed()
        // This row had already passed the full-history device check at discovery.
        // A one-row lookup is always "leading" and cannot reproduce the preceding call.
        val tools = message.parts.filterIsInstance<Part.Tool>().map { it.copy(awaitsDevice = false) }
        val found = discoverArtifactsFromMessage(message.plainText, tools, row, item.scope)
        if (found.none {
                it.slug == item.slug &&
                    it.path == item.path &&
                    it.area == item.area &&
                    it.sourceKind == item.latest.sourceKind &&
                    it.contentHash == (item.latest.originHash ?: item.latest.contentHash)
            }
        ) {
            changed()
        }
        return library?.original(item, original)
    }

    /** A tracked path is opened only after the user chooses the current file. Version history
     * is evidence of past messages, never a copy of the bytes or permission to browse a parent. */
    suspend fun locate(
        artifact: TrackedArtifact,
        verify: () -> Unit,
    ): WorkspaceFileReference {
        if (library != null && !artifact.latest.edited) {
            verify()
            library.client.editorDigest(library.item, library.current)
            verify()
        }
        val original = confirmSource(artifact, verify)
        val path = artifact.path ?: changed()
        val current =
            when (artifact.area) {
                FileArea.Managed -> {
                    val list = client.listFiles(profile, workspaceParentPath(path) ?: changed(), verify)
                    val entry = list.entries.singleOrNull { it.path == path && it.direct && !it.isDirectory } ?: changed()
                    WorkspaceFileReference(entry, list.lockedRoot, artifact = artifact)
                }
                FileArea.Workspace -> {
                    val entry =
                        WorkspaceFileEntry(
                            workspaceFileBasename(path),
                            path,
                            false,
                            provenance = WorkspaceFileProvenance(owner.server, label, profile, artifact.sessionId, path),
                            mimeType = artifact.mimeType,
                            sizeKnown = false,
                        )
                    val file = reference(entry, null, verify)
                    val report = artifact.latest.sourceKind == ArtifactSourceKind.REPORT_EXPORT
                    if (report && artifact.latest.contentHash != file.reportVersion) changed()
                    file.copy(artifact = artifact, isPublished = report)
                }
            }
        if (artifact.latest.edited && (current.savedVersion == null || current.savedVersion != artifact.latest.savedVersion)) {
            changed()
        }
        if (!artifact.latest.edited && original != null) library?.checkVersion(original, current)
        return current
    }

    suspend fun publishedFile(
        original: WorkspaceDocument,
        result: WorkspaceReportExportResult,
        verify: () -> Unit,
    ): WorkspaceFileReference {
        val path = result.outputPath
        val entry =
            WorkspaceFileEntry(
                result.outputName,
                path,
                false,
                provenance = WorkspaceFileProvenance(owner.server, label, profile, original.file.sessionId, path),
                mimeType = generatedMime(result.outputName).orEmpty(),
                sizeKnown = false,
            )
        return reference(entry, null, verify).copy(isPublished = true)
    }

    suspend fun reference(
        entry: WorkspaceFileEntry,
        root: String?,
        verify: () -> Unit,
    ): WorkspaceFileReference {
        checkEntry(entry)
        if (entry.isDirectory) changed()
        return when (entry.area) {
            FileArea.Managed -> {
                verifyManaged(entry, root, verify)
                WorkspaceFileReference(entry, root)
            }
            FileArea.Workspace -> {
                val stat = client.stat(profile, entry.path, entry.provenance.sessionId, verify)
                if (entry.version != null && stat.stamp != entry.version) changed()
                if (stat.path != entry.path && !isScopedResolution(entry.path, stat.path, entry.provenance.sessionId)) changed()
                WorkspaceFileReference(entry, stat = stat)
            }
        }
    }

    private fun isScopedResolution(
        path: String,
        result: String,
        sessionId: String?,
    ): Boolean {
        if (sessionId == null) return false
        if (path.startsWith("/workspace/")) return result.endsWith(path.removePrefix("/workspace"))
        return !path.startsWith('/') && ':' !in path && '\\' !in path && result.endsWith("/$path")
    }

    suspend fun verifyFile(
        file: WorkspaceFileReference,
        verify: () -> Unit,
    ) {
        verify()
        checkEntry(file.entry)
        file.artifact?.let { confirmSource(it, verify) }
        when (file.area) {
            FileArea.Managed -> verifyManaged(file.entry, file.lockedRoot, verify)
            FileArea.Workspace -> if (client.stat(profile, file.path, file.sessionId, verify) != file.stat) changed()
        }
        verify()
    }

    private suspend fun read(
        file: WorkspaceFileReference,
        verify: () -> Unit,
    ): WorkspaceFileTextContent {
        val content =
            if (file.area == FileArea.Workspace) {
                client.readText(profile, file.path, file.sessionId, verify)
            } else {
                client.readManagedText(file.entry, verify)
            }
        if (!file.validates(content)) changed()
        verifyFile(file, verify)
        return content
    }

    suspend fun preview(
        file: WorkspaceFileReference,
        verify: () -> Unit,
        asText: Boolean = false,
    ): WorkspaceDocument {
        val entry = file.entry
        val limit = MAX_WORKSPACE_TEXT_EDIT_BYTES.toLong()
        val fromPreview = library != null && file.artifact?.latest?.sourceKind == ArtifactSourceKind.TOOL_OUTPUT
        if ((!asText && !fromPreview && !entry.isLikelyText && !entry.isRuleFile) || file.size > limit) {
            if (fromPreview) changed()
            return WorkspaceDocument(file, null)
        }
        val content = read(file, verify)
        val edition = file.artifact?.latest
        if (edition?.edited == true) {
            val digest = withContext(Dispatchers.Default) { phoneTextDigest(content.text) }
            if (!content.editable || digest != edition.contentHash) changed()
            verify()
        } else if (fromPreview && library != null) {
            if (!content.editable) changed()
            val digest = withContext(Dispatchers.Default) { phoneTextDigest(content.text) }
            verify()
            if (digest != library.client.editorDigest(library.item, library.current)) changed()
            verify()
        }
        return WorkspaceDocument(file, content)
    }

    private suspend fun ensureOriginal(
        document: WorkspaceDocument,
        verify: () -> Unit,
    ) {
        verifyFile(document.file, verify)
        if (read(document.file, verify) != document.source) changed()
        verify()
    }

    suspend fun save(
        document: WorkspaceDocument,
        verify: () -> Unit,
    ): WorkspaceDocument {
        if (!document.editable || !document.dirty) throw ApiException(UNSAFE_FILE_VERSION)
        val file = document.file
        val draft = document.draft
        checkWorkspaceDraft(draft)
        ensureOriginal(document, verify)
        val stored =
            when (file.area) {
                FileArea.Managed -> {
                    val parent = workspaceParentPath(file.path, file.lockedRoot) ?: changed()
                    val bytes = draft.encodeToByteArray()
                    val result =
                        client.uploadStream(profile, parent, file.entry.name, bytes.size.toLong(), file.mime, true, verify) {
                            bytes.inputStream()
                        }
                    file.copy(entry = result)
                }
                FileArea.Workspace -> {
                    client.writeText(profile, file.path, draft, file.sessionId, file.resolvedPath, verify)
                    file.copy(entry = file.entry.copy(version = null), stat = null)
                }
            }
        // v1.0.8 has no compare-and-swap write. Reopen the exact saved path, including
        // the session resolver, and never mark an editor clean on an ambiguous response.
        return try {
            val next = reference(stored.entry, stored.lockedRoot, verify).copy(artifact = file.artifact)
            if (next.resolvedPath != file.resolvedPath) changed()
            val content = read(next, verify)
            if (!content.editable || content.text != draft) changed()
            WorkspaceDocument(next, content, section = document.section)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw ApiException(UNCONFIRMED_SAVE, maybeAccepted = true)
        }
    }

    suspend fun preflight(
        document: WorkspaceDocument,
        verify: () -> Unit,
    ): WorkspaceReportExportPreflight {
        if (!document.canExport) throw ApiException(UNSAFE_FILE_VERSION)
        verifyFile(document.file, verify)
        return client.reportPreflight(profile, document.file.path, document.file.sessionId, verify)
    }

    private fun reportKey(
        document: WorkspaceDocument,
        format: ReportFormat,
    ): String =
        "workspace." +
            phoneTextDigest(
                taskKey(
                    owner.account,
                    owner.server,
                    profile,
                    document.file.sessionId,
                    document.file.path,
                    document.file.resolvedPath,
                    format.extension,
                    phoneTextDigest(document.draft),
                ),
            )

    fun reportPending(
        document: WorkspaceDocument,
        format: ReportFormat,
    ) = ledger.matches(reportKey(document, format), "pending")

    suspend fun export(
        document: WorkspaceDocument,
        format: ReportFormat,
        checkedUncertain: Boolean,
        verify: () -> Unit,
    ): WorkspaceReportExportResult {
        if (!document.offered(format)) throw ApiException(UNSAFE_FILE_VERSION)
        val key = reportKey(document, format)
        if (!inFlight.add(key)) throw ApiException("正在导出。请稍候。")
        try {
            val previousPending = ledger.matches(key, "pending")
            if (previousPending && !checkedUncertain) throw ApiException(UNCONFIRMED_EXPORT)
            val choice = preflight(document, verify).formats.singleOrNull { it.format == format.extension }
            if (choice?.available != true) throw ApiException(choice?.reason ?: "此格式不可用。请重新检查。")
            ensureOriginal(document, verify)
            ledger.persist(key, "pending")
            val result =
                try {
                    verify()
                    client.exportReport(profile, requireNotNull(document.source), format, document.file.sessionId, verify)
                } catch (error: ApiException) {
                    if (error.maybeAccepted) throw ApiException(UNCONFIRMED_EXPORT, maybeAccepted = true)
                    if (!previousPending) withContext(NonCancellable) { ledger.persist(key, null) }
                    throw error
                }
            verify()
            ledger.persist(key, null)
            return result
        } finally {
            inFlight.remove(key)
        }
    }

    suspend fun rename(
        entry: WorkspaceFileEntry,
        newName: String,
        proof: WorkspaceFileStat?,
        verify: () -> Unit,
    ): String {
        checkEntry(entry)
        if (entry.area != FileArea.Workspace || entry.provenance.sessionId != null) changed()
        val parent = workspaceParentPath(entry.path) ?: changed()
        val target = workspaceJoinPath(parent, newName)
        val listing = client.listFs(profile, parent, beforeSend = verify)
        if (listing.entries.singleOrNull { it.path == entry.path }?.let {
                it.direct && it.isDirectory == entry.isDirectory && it.name == entry.name
            } != true
        ) {
            changed()
        }
        if (listing.entries.any { it.path == target }) throw ApiException("同名项目已存在。请换一个名称。")
        if (!entry.isDirectory) {
            val file = reference(entry, null, verify)
            if (file.stat != proof || file.resolvedPath != entry.path) changed()
        }
        return client.rename(profile, entry.path, target, verify)
    }

    suspend fun delete(
        entries: List<WorkspaceFileEntry>,
        root: String?,
        verify: () -> Unit,
    ): WorkspaceBatchDeleteResult {
        val selected = entries.associateBy { it.path }
        if (selected.size != entries.size || selected.isEmpty()) changed()
        for (entry in entries) {
            checkEntry(entry)
            if (entry.area != FileArea.Managed || workspaceParentPath(entry.path, root) == null) changed()
        }
        return client.deleteBatch(
            profile,
            selected.keys.toList(),
            root,
            verifyTarget = { path -> verifyManaged(selected.getValue(path), root, verify) },
            beforeSend = verify,
        )
    }

    suspend fun create(
        parent: WorkspaceDirectoryListing,
        name: String,
        verify: () -> Unit,
    ) {
        verifyParent(parent, name, verify)
        client.makeDirectory(profile, parent.path, name, verify)
    }

    suspend fun upload(
        parent: WorkspaceDirectoryListing,
        name: String,
        size: Long?,
        mime: String,
        open: () -> InputStream,
        verify: () -> Unit,
    ): WorkspaceFileEntry {
        verifyParent(parent, name, verify)
        return client.uploadStream(profile, parent.path, name, size, mime, false, verify, open)
    }

    private suspend fun verifyParent(
        parent: WorkspaceDirectoryListing,
        name: String,
        verify: () -> Unit,
    ) {
        val locked = client.listFiles(profile, parent.path, verify)
        if (locked.lockedRoot != parent.lockedRoot) changed()
        if (locked.entries.any { it.name == name }) throw ApiException("同名项目已存在。请换一个名称。")
    }

    suspend fun picture(
        file: WorkspaceFileReference,
        verify: () -> Unit,
    ): PhotoPixels {
        if (!file.entry.isImage || file.size !in 1..MAX_WORKSPACE_TEXT_EDIT_BYTES.toLong()) changed()
        verifyFile(file, verify)
        val data = ByteArray(file.size.toInt())
        client.streamDownload(profile, file.path, file.area, file.sessionId, file.size, verify) { input ->
            var offset = 0
            while (offset < data.size) {
                verify()
                val read = input.read(data, offset, minOf(32 * 1024, data.size - offset))
                if (read <= 0) changed()
                offset += read
            }
            if (input.read() != -1) changed()
        }
        verifyFile(file, verify)
        return PhotoPixels.fromLibrary(data)
    }

    suspend fun prepareCopy(
        document: WorkspaceDocument,
        cache: File,
        original: String,
        permitted: DeliveryPermission,
        progress: (String, Long) -> Unit,
    ): PendingDelivery {
        if (document.dirty) changed()
        val file = document.file
        val lease = DeliveryLease(permitted)
        lease.verify()
        val text = document.source?.takeIf { it.editable }
        val digest = if (text != null) withContext(Dispatchers.Default) { phoneTextDigest(text.text) } else null
        verifyFile(file, lease::verify)
        val size = file.size
        if (size == 0L) {
            client.streamDownload(profile, file.path, file.area, file.sessionId, 0, lease::verify) {
                if (it.read() != -1) changed()
            }
            return PendingDelivery(original, byteArrayOf(), permitted) { verifyFile(file, lease::verify) }
        }
        withContext(Dispatchers.IO) { cache.checkManagedSpace(size) }
        val transfer =
            ManagedSave(
                cache,
                size,
                file.entry.name,
                file.mime,
                lease,
                recheck = { verifyFile(file, lease::verify) },
                fetch = { consume ->
                    client.streamDownload(profile, file.path, file.area, file.sessionId, size, lease::verify, consume)
                },
                pin = { actual ->
                    lease.verify()
                    if (digest != null && digest != actual) changed()
                },
                rawWorkspaceCopy = true,
            )
        return PendingDelivery(original, transfer, permitted, progress)
    }

    private companion object {
        val inFlight =
            java.util.concurrent.ConcurrentHashMap
                .newKeySet<String>()
    }
}
