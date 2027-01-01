package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

internal const val FILE_ROUTE_CHANGED = "网络已切换。请重新核对来源。"
internal const val FILE_SOURCE_CHANGED = "来源或权限已变化。请返回原处核对。"
private const val UPLOAD_LIMIT = "实例最多接收 100 MiB。请先拆分文件。"

internal class WorkspaceFileBack {
    var dispatch: (() -> Unit)? = null
}

internal sealed interface FilePrompt {
    data class Actions(
        val entry: WorkspaceFileEntry,
    ) : FilePrompt

    data class Rename(
        val entry: WorkspaceFileEntry,
        val stat: WorkspaceFileStat?,
    ) : FilePrompt

    data class Remove(
        val entries: List<WorkspaceFileEntry>,
    ) : FilePrompt

    data class History(
        val artifact: TrackedArtifact,
    ) : FilePrompt

    data class Publish(
        val document: WorkspaceDocument,
        val format: ReportFormat,
        val uncertain: Boolean,
    ) : FilePrompt

    data class Overwrite(
        val document: WorkspaceDocument,
    ) : FilePrompt

    data class Copy(
        val document: WorkspaceDocument,
    ) : FilePrompt

    data class Picture(
        val document: WorkspaceDocument,
    ) : FilePrompt

    data class Stage(
        val parent: WorkspaceDirectoryListing,
        val name: String,
        val size: Long,
        val approval: CompletableDeferred<String?>,
    ) : FilePrompt

    data object NewFolder : FilePrompt

    data object GoToPath : FilePrompt

    data object Discard : FilePrompt

    data object Stop : FilePrompt

    data object AbandonSelection : FilePrompt

    data object Details : FilePrompt
}

internal class WorkspaceFolder(
    val area: FileArea,
    val requested: String? = null,
) {
    var listing by mutableStateOf<WorkspaceDirectoryListing?>(null)
    var query by mutableStateOf("")
    var sort by mutableStateOf(WorkspaceFileSortOrder.NAME_ASC)
    var hidden by mutableStateOf(false)
    var tools by mutableStateOf(false)
    val position = LazyGridState()
}

internal class SelectedWorkspaceUpload(
    val parent: WorkspaceDirectoryListing,
    val generation: Long,
    val routeEpoch: Long,
)

internal class WorkspaceFileController(
    private val scope: CoroutineScope,
    val owner: TaskOwner,
    val profileLabel: String,
    val serverLabel: String,
    val source: ArtifactSession?,
    private val tracker: ArtifactDiscoveryTracker,
    private val operations: WorkspaceFileOperations,
    private val permitted: DeliveryPermission,
    private val epoch: () -> Long,
    private val external: (String) -> Boolean,
    private val insertDraft: (String) -> Boolean,
    private val leave: () -> Unit,
    private val start: String? = null,
    private val canInsert: DeliveryPermission = { true },
    private val resources: (() -> Resources)? = null,
) {
    var folder by mutableStateOf(WorkspaceFolder(FileArea.Workspace, start))
        private set
    var artifacts by mutableStateOf(false)
        private set
    var reviewing by mutableStateOf(false)
        private set
    var selecting by mutableStateOf(false)
        private set
    var selected by mutableStateOf<Map<String, WorkspaceFileEntry>>(emptyMap())
        private set
    var failures by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var deferredFailures by mutableStateOf<Map<String, ServiceReadDeferred>>(emptyMap())
        private set
    var unknown by mutableStateOf<Set<String>>(emptySet())
        private set
    var document by mutableStateOf<WorkspaceDocument?>(null)
        private set
    var prompt by mutableStateOf<FilePrompt?>(null)
        private set
    var feedback by mutableStateOf<String?>(null)
    var problem by mutableStateOf<String?>(null)
        private set
    var deferredProblem by mutableStateOf<ServiceReadDeferred?>(null)
        private set

    @get:StringRes
    var deferredProblemPrefixRes: Int? by mutableStateOf(null)
        private set
    var operation by mutableStateOf<String?>(null)
        private set
    var sensitive by mutableStateOf(false)
        private set
    var transfer by mutableStateOf<Job?>(null)
    var transferProgress by mutableStateOf<String?>(null)
    var savedCopy by mutableStateOf<SavedDelivery?>(null)
    var pendingUpload by mutableStateOf<SelectedWorkspaceUpload?>(null)
        private set
    var showHiddenArtifacts by mutableStateOf(false)
    var artifactKind by mutableStateOf(ArtifactFilterKind.ALL)
    val artifactPosition = LazyGridState()

    private val parents = ArrayDeque<WorkspaceFolder>()
    private val generation = AtomicLong()
    private var active: Job? = null
    private var promptEpoch = 0L

    @Volatile private var closed = false
    private var loading: WorkspaceFolder? = null
    private var homeVisited = false
    private var firstArtifact: TrackedArtifact? = null
    private var refreshAfterEditor = false

    val busy get() = operation != null || transfer != null || pendingUpload != null
    val scopeLabel get(): String {
        val profile = if (profileLabel.isBlank() || profileLabel == owner.profile) owner.profile else "$profileLabel (${owner.profile})"
        val address = owner.server.removePrefix("https://").removePrefix("http://")
        val host = if (serverLabel.isBlank() || address.startsWith(serverLabel)) address else "$serverLabel · $address"
        return "$profile · $host"
    }
    val canInsertHere get() = current() && canInsert()
    val versionsChanged get() = tracker.revision
    val items get() = if (current() && source != null) tracker.artifactsForSession(source) else emptyList()

    fun current(): Boolean = !closed && permitted()

    fun current(item: TrackedArtifact?): Boolean =
        current() &&
            (item == null || item.scope == source && tracker.current(item, owner))

    fun dispose() {
        closed = true
        invalidate()
        transfer?.cancel()
        pendingUpload = null
        rejectPrompt()
        parents.clear()
    }

    private fun updateProblem(message: String?) {
        deferredProblem = null
        deferredProblemPrefixRes = null
        problem = message
    }

    private fun setDeferredProblem(
        error: ServiceReadDeferred,
        @StringRes prefixRes: Int? = null,
    ) {
        deferredProblem = error
        deferredProblemPrefixRes = prefixRes
        val res = resources?.invoke()
        val detail = workspaceOperationIssue(error, res)
        problem =
            if (prefixRes != null && res != null) {
                joinLocalizedPrefix(res, prefixRes, detail)
            } else {
                detail
            }
    }

    private fun invalidate() {
        generation.incrementAndGet()
        active?.cancel()
        active = null
        sensitive = false
        operation = null
        loading = null
    }

    private fun runAction(
        title: String,
        writing: Boolean = false,
        item: TrackedArtifact? = null,
        replaceRead: Boolean = false,
        action: suspend (() -> Unit) -> Unit,
    ) {
        if (busy && (!replaceRead || sensitive || pendingUpload != null || transfer != null)) return
        if (!current(item)) {
            updateProblem(FILE_SOURCE_CHANGED)
            return
        }
        invalidate()
        val request = generation.get()
        val route = epoch()
        updateProblem(null)
        feedback = null
        sensitive = writing
        operation = title
        active =
            scope.launch {
                val task = currentCoroutineContext()

                fun verify() {
                    task.ensureActive()
                    if (request != generation.get()) throw CancellationException()
                    if (!current(item)) throw ApiException(FILE_SOURCE_CHANGED, 403)
                    if (route != epoch()) throw ApiException(FILE_ROUTE_CHANGED)
                }
                try {
                    verify()
                    action(::verify)
                } catch (cancelled: CancellationException) {
                    if (request == generation.get() && current()) {
                        updateProblem(
                            if (writing) {
                                "操作已中断。请核对原目录。"
                            } else {
                                "读取已停止。"
                            },
                        )
                    }
                    throw cancelled
                } catch (error: Exception) {
                    if (request == generation.get() && current()) {
                        when {
                            route != epoch() && writing -> updateProblem("网络已切换。操作结果未确认，请核对原目录。")
                            route != epoch() -> updateProblem(FILE_ROUTE_CHANGED)
                            error is ServiceReadDeferred -> setDeferredProblem(error)
                            else -> updateProblem(workspaceOperationIssue(error, resources?.invoke()))
                        }
                        if (error is ApiException && error.httpCode in setOf(401, 403) && !writing && loading != null) {
                            if (folder === loading) folder.listing = null
                        }
                    }
                } finally {
                    if (request == generation.get()) {
                        operation = null
                        sensitive = false
                        loading = null
                    }
                }
            }
    }

    fun start(focus: RouteFocus.File?) {
        if (focus == null) {
            refresh()
        } else {
            artifacts = true
            firstArtifact = focus.artifact
            if (focus.history) showHistory(focus.artifact) else openArtifact(focus.artifact)
        }
    }

    fun refresh() {
        if (artifacts || document != null) return
        val target = folder
        if (loading === target) return
        loadFolder(target, reset = false)
    }

    private fun loadFolder(
        target: WorkspaceFolder,
        reset: Boolean,
        child: Boolean = false,
    ) {
        val old = folder
        if (busy && (sensitive || transfer != null || pendingUpload != null)) return
        if (reset) {
            parents.clear()
            folder = target
            artifacts = false
        }
        homeVisited = true
        runAction("正在读取目录", replaceRead = true) { verify ->
            loading = target
            val listing = operations.directory(target.area, target.listing?.path ?: target.requested, verify)
            verify()
            if (selecting && old.listing?.lockedRoot != listing.lockedRoot) throw ApiException(FILE_SOURCE_CHANGED)
            if (child) parents.addLast(old)
            target.listing = listing
            folder = target
        }
    }

    fun choose(area: FileArea) {
        if (document != null || selecting || busy && (sensitive || pendingUpload != null || transfer != null)) return
        firstArtifact = null
        if (artifacts && homeVisited && folder.area == area) {
            artifacts = false
            updateProblem(null)
            feedback = null
        } else if (!artifacts && folder.area == area && folder.listing != null) {
            return
        } else {
            loadFolder(WorkspaceFolder(area), reset = true)
        }
    }

    fun showArtifacts() {
        if (source == null || selecting || sensitive || pendingUpload != null || transfer != null || document != null) return
        invalidate()
        feedback = null
        updateProblem(null)
        artifacts = true
    }

    fun openDirectory(path: String) {
        if (artifacts || document != null || !isValidWorkspaceRemotePath(path)) return
        val list = folder.listing ?: return
        if (list.path == path) return
        val lock = list.lockedRoot
        if (lock != null && path != lock && workspaceParentPath(path, lock) == null) {
            updateProblem("请在当前授权目录内选择。")
            return
        }
        loadFolder(WorkspaceFolder(folder.area, path), reset = false, child = true)
    }

    fun up() {
        if (busy || artifacts || document != null) return
        val path = folder.listing?.parentPath ?: return
        if (parents.lastOrNull()?.listing?.path == path) {
            returnToParent()
        } else {
            loadFolder(WorkspaceFolder(folder.area, path), reset = false)
        }
    }

    private fun returnToParent() {
        folder = parents.removeLast()
        refresh()
    }

    private fun available(entry: WorkspaceFileEntry): Boolean =
        entry.area == folder.area &&
            folder.listing?.entries?.any { it === entry } == true &&
            entry.direct

    fun readAttributes(entries: List<WorkspaceFileEntry>) {
        val target = folder
        val listing = target.listing ?: return
        val files = entries.filter { available(it) && !it.isDirectory && !it.sizeKnown }
        if (target.area != FileArea.Workspace || files.isEmpty()) return
        runAction("正在读取文件属性") { verify ->
            val records = mutableMapOf<String, WorkspaceFileEntry>()
            for (entry in files) {
                verify()
                val stat = operations.reference(entry, null, verify).stat ?: continue
                records[entry.path] =
                    entry.copy(
                        sizeBytes = stat.sizeBytes,
                        modifiedAtMs = stat.mtimeMs ?: 0L,
                        version = stat.stamp,
                        sizeKnown = true,
                    )
                if (target !== folder) throw CancellationException()
                target.listing = listing.copy(entries = listing.entries.map { records[it.path] ?: it })
                operation = "已读取 ${records.size} / ${files.size} 项"
            }
        }
    }

    fun openLinkLocation(entry: WorkspaceFileEntry) {
        val target = entry.target ?: return
        if (entry.brokenLink || folder.listing?.entries?.any { it === entry } != true) return
        val path = if (entry.isDirectory) target else workspaceParentPath(target, folder.listing?.lockedRoot) ?: return
        openDirectory(path)
    }

    fun open(entry: WorkspaceFileEntry) {
        if (busy || !available(entry)) return
        if (entry.isDirectory) {
            openDirectory(entry.path)
            return
        }
        val root = folder.listing?.lockedRoot
        runAction("正在核对文件") { verify ->
            val file = operations.reference(entry, root, verify)
            val preview = operations.preview(file, verify)
            verify()
            document = preview
        }
    }

    fun startSelection(entry: WorkspaceFileEntry? = null) {
        if (busy || artifacts || folder.area != FileArea.Managed) return
        selecting = true
        if (entry != null) toggle(entry)
    }

    fun toggle(entry: WorkspaceFileEntry) {
        if (!selecting || busy || !available(entry)) return
        if (entry.path in selected) unselect(entry.path) else selected = selected + (entry.path to entry)
    }

    fun unselect(path: String) {
        if (busy) return
        selected = selected - path
        failures = failures - path
        deferredFailures = deferredFailures - path
        unknown = unknown - path
        if (selected.isEmpty()) reviewing = false
    }

    fun review() {
        if (!busy && selected.isNotEmpty()) reviewing = true
    }

    fun finishSelection() {
        if (failures.isNotEmpty()) ask(FilePrompt.AbandonSelection) else clearSelection()
    }

    fun clearSelection() {
        reviewing = false
        selecting = false
        selected = emptyMap()
        unknown = emptySet()
        failures = emptyMap()
        deferredFailures = emptyMap()
    }

    fun showHistory(item: TrackedArtifact) {
        if (!current(item)) updateProblem(FILE_SOURCE_CHANGED) else ask(FilePrompt.History(item))
    }

    fun dismissArtifact(item: TrackedArtifact) {
        if (!current(item)) {
            updateProblem(FILE_SOURCE_CHANGED)
            return
        }
        if (!tracker.setDismissed(item, item.isCardVisible)) {
            updateProblem("成果已变化或状态未保存。请重新核对。")
        } else {
            feedback = if (item.isCardVisible) "已隐藏。内容更新时会重新显示。" else "已恢复显示。"
        }
    }

    fun openArtifact(item: TrackedArtifact) {
        if (!current(item)) {
            updateProblem(FILE_SOURCE_CHANGED)
            return
        }
        when (val action = resolveArtifactOpenAction(item)) {
            is ArtifactOpenAction.OpenExternalUrl -> if (!external(action.url)) updateProblem("没有可用的浏览器。")
            is ArtifactOpenAction.Unavailable -> updateProblem(action.reason)
            else ->
                runAction("正在核对成果", item = item) { verify ->
                    val file = operations.locate(item, verify)
                    val preview = operations.preview(file, verify)
                    verify()
                    document = preview
                }
        }
    }

    fun readText() {
        val target = document ?: return
        if (target.source != null) return
        runAction("正在读取正文", item = target.file.artifact) { verify ->
            val preview = operations.preview(target.file, verify, asText = true)
            verify()
            document = preview
        }
    }

    fun edit(value: String) {
        val target = document ?: return
        if (busy || prompt != null) return
        savedCopy = null
        document = target.edit(value)
        feedback = null
    }

    fun editSection(
        original: WorkspaceDocument,
        value: String,
    ) {
        val target = document ?: return
        if (busy || prompt != null || target.file !== original.file || target.section.start != original.section.start) return
        document = target.replaceSection(value)
        savedCopy = null
        feedback = null
    }

    fun moveSection(
        original: WorkspaceDocument,
        forward: Boolean,
    ) {
        if (document === original && !busy) document = original.move(forward)
    }

    fun save(target: WorkspaceDocument) {
        if (target !== document || !target.editable || !target.dirty) return
        runAction("正在保存并核对", writing = true, item = target.file.artifact) { verify ->
            val saved = withContext(Dispatchers.Default) { operations.save(target, verify) }
            verify()
            if (target !== document) throw ApiException(WORKSPACE_CHANGED)
            val previous = target.file.artifact
            val edited =
                if (previous == null) {
                    null
                } else {
                    val digest = withContext(Dispatchers.Default) { phoneTextDigest(saved.draft) }
                    verify()
                    tracker.recordEdit(previous, digest, saved.file.size, saved.file.savedVersion)
                        ?: throw ApiException(FILE_SOURCE_CHANGED)
                }
            document = saved.copy(file = saved.file.copy(artifact = edited))
            feedback = "已保存并核对。"
            refreshAfterEditor = true
        }
    }

    fun formats() {
        val target = document ?: return
        if (!target.canExport) return
        runAction("正在检查导出格式", item = target.file.artifact) { verify ->
            val offered = operations.preflight(target, verify)
            verify()
            if (target === document) document = target.copy(preflight = offered)
        }
    }

    fun offer(format: ReportFormat) {
        val target = document ?: return
        if (target.offered(format)) ask(FilePrompt.Publish(target, format, operations.reportPending(target, format)))
    }

    fun publish(choice: FilePrompt.Publish) {
        val target = choice.document
        if (target !== document || !target.offered(choice.format)) return
        runAction("正在生成 ${choice.format.label}", writing = true, item = target.file.artifact) { verify ->
            val result = withContext(Dispatchers.Default) { operations.export(target, choice.format, choice.uncertain, verify) }
            verify()
            if (target !== document) throw ApiException(WORKSPACE_CHANGED)
            document = target.copy(output = result)
            refreshAfterEditor = true
            feedback = "已生成 ${result.outputName}"
            val receipt = operations.publishedFile(target, result, verify)
            verify()
            document = target.copy(output = result, exportedFile = receipt)
            // Only a report explicitly exported from a conversation belongs to that conversation.
            val original = target.file.artifact?.scope ?: return@runAction
            if (original != source || !current(target.file.artifact)) return@runAction
            tracker.recordCandidates(
                original,
                serverLabel,
                listOf(
                    DiscoveredArtifactCandidate(
                        slug = computeArtifactSlug(result.outputPath),
                        title = result.outputName,
                        kind = ArtifactFilterKind.FILE,
                        sourceKind = ArtifactSourceKind.REPORT_EXPORT,
                        path = result.outputPath,
                        mimeType = generatedMime(result.outputName).orEmpty(),
                        contentHash = requireNotNull(receipt.reportVersion),
                        summary = "导出 ${choice.format.label}",
                    ),
                ),
                source = target.file.artifact,
                retained = { current(target.file.artifact) },
            )
        }
    }

    fun openOutput() {
        val original = document ?: return
        savedCopy = null
        val file = original.exportedFile ?: return
        if (!original.canExport) return
        runAction("正在核对导出文件", item = original.file.artifact) { verify ->
            operations.verifyFile(file, verify)
            val preview = operations.preview(file, verify)
            verify()
            if (document === original) {
                parentDocument = original
                document = preview
            }
        }
    }

    private var parentDocument: WorkspaceDocument? = null

    fun insert() {
        val original = document ?: return
        if (original.dirty || original.file.area != FileArea.Workspace || !canInsertHere) return
        val reference = workspaceDraftReference(original.file.path)
        if (reference == null) {
            updateProblem("此名称无法用作文件引用。请先重命名。")
            return
        }
        runAction("正在核对文件", item = original.file.artifact) { verify ->
            operations.verifyFile(original.file, verify)
            if (source != null && original.file.sessionId == null) {
                val entry = original.file.entry
                val inSession =
                    operations.reference(
                        entry.copy(provenance = entry.provenance.copy(sessionId = source.sessionId)),
                        null,
                        verify,
                    )
                if (inSession.stat != original.file.stat) throw ApiException("此对话使用另一工作区。请从对话成果选择文件。")
            }
            verify()
            if (original === document && canInsertHere && insertDraft(reference)) {
                leave()
            } else {
                updateProblem("请打开原对话后再插入路径。")
            }
        }
    }

    fun requestRename(entry: WorkspaceFileEntry) {
        if (!available(entry) || entry.area != FileArea.Workspace) return
        if (entry.isDirectory) {
            ask(FilePrompt.Rename(entry, null))
        } else {
            runAction("正在核对文件") { verify ->
                val proof = operations.reference(entry, null, verify)
                verify()
                ask(FilePrompt.Rename(entry, proof.stat))
            }
        }
    }

    private suspend fun updateFolder(
        note: String,
        verify: () -> Unit,
    ) {
        verify()
        val listing = folder.listing ?: return
        val fresh =
            try {
                operations.directory(folder.area, listing.path, verify)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (error is ApiException && error.httpCode in setOf(401, 403)) folder.listing = null
                verify()
                if (error is ServiceReadDeferred) {
                    setDeferredProblem(error, prefixRes = R.string.workspace_folder_not_updated)
                } else {
                    val res = resources?.invoke()
                    val detail = workspaceOperationIssue(error, res)
                    updateProblem(
                        if (res != null) {
                            joinLocalizedPrefix(res, R.string.workspace_folder_not_updated, detail)
                        } else {
                            detail
                        },
                    )
                }
                null
            }
        verify()
        feedback = note
        if (fresh != null) folder.listing = fresh
    }

    fun create(name: String) {
        val parent = folder.listing ?: return
        if (folder.area != FileArea.Managed || !isSafeWorkspaceLeafName(name)) return
        runAction("正在新建文件夹", writing = true) { verify ->
            operations.create(parent, name, verify)
            updateFolder("已创建 $name", verify)
        }
    }

    fun rename(
        choice: FilePrompt.Rename,
        name: String,
    ) {
        if (!available(choice.entry) || !isSafeWorkspaceLeafName(name)) return
        runAction("正在重命名", writing = true) { verify ->
            operations.rename(choice.entry, name, choice.stat, verify)
            updateFolder("已改名为 $name", verify)
        }
    }

    fun remove(entries: List<WorkspaceFileEntry>) {
        val listing = folder.listing ?: return
        if (entries.isEmpty() ||
            folder.area != FileArea.Managed ||
            unknown.isNotEmpty() ||
            entries.any { if (selecting) selected[it.path] !== it else !available(it) }
        ) {
            return
        }
        runAction("正在逐项删除", writing = true) { verify ->
            val selectedNow = entries.associateBy { it.path }
            selecting = true
            selected = selectedNow
            reviewing = true
            val result = operations.delete(entries, listing.lockedRoot, verify)
            if (!current()) return@runAction
            selected = selectedNow - result.deletedPaths.toSet()
            failures = result.failedPaths
            deferredFailures = emptyMap()
            unknown = result.unconfirmedPaths
            val note =
                "已删除 ${result.deletedPaths.size} 项。" +
                    if (selected.isNotEmpty()) "保留 ${selected.size} 项待核对。" else ""
            if (selected.isEmpty()) clearSelection()
            feedback = note
            verify()
            updateFolder(note, verify)
        }
    }

    fun verifySelection() {
        val parent = folder.listing ?: return
        val choices = selected
        if (choices.isEmpty() || !selecting) return
        runAction("正在核对所选文件") { verify ->
            val unresolved = linkedMapOf<String, String>()
            val unresolvedDeferred = linkedMapOf<String, ServiceReadDeferred>()
            for ((path, entry) in choices) {
                try {
                    operations.verifyManaged(entry, parent.lockedRoot, verify)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (error is ServiceReadDeferred) {
                        unresolvedDeferred[path] = error
                    }
                    unresolved[path] = workspaceOperationIssue(error, resources?.invoke())
                }
                verify()
            }
            failures = unresolved
            deferredFailures = unresolvedDeferred
            unknown = unknown.intersect(unresolved.keys)
            feedback = if (unresolved.isEmpty()) "所选项目仍在原处，版本未变。" else "请先移除无法确认的项目。"
        }
    }

    fun beginUpload(): SelectedWorkspaceUpload? {
        val parent = folder.listing ?: return null
        if (!current() || busy || folder.area != FileArea.Managed || selecting) return null
        return SelectedWorkspaceUpload(parent, generation.get(), epoch()).also { pendingUpload = it }
    }

    fun uploadResult(
        ticket: SelectedWorkspaceUpload?,
        picked: WorkspaceUploadSource?,
        reason: String? = null,
    ) {
        if (ticket == null || pendingUpload !== ticket) return
        pendingUpload = null
        if (!current() ||
            ticket.generation != generation.get() ||
            ticket.parent !== folder.listing ||
            ticket.routeEpoch != epoch() ||
            folder.area != FileArea.Managed
        ) {
            updateProblem("上传位置已变化。请重新选取文件。")
            return
        }
        if (picked == null) {
            updateProblem(reason)
            return
        }
        runAction("正在核对手机文件") { verify ->
            val uploaded =
                picked.withSelection(verify) { name: String, size: Long, mime: String, checkedSource: suspend () -> InputStream ->
                    if (size > MAX_WORKSPACE_UPLOAD_BYTES) throw ApiException(UPLOAD_LIMIT)
                    val approval = CompletableDeferred<String?>()
                    val target =
                        withContext(Dispatchers.Main.immediate) {
                            verify()
                            ask(FilePrompt.Stage(ticket.parent, name, size, approval))
                            val destination = approval.await()
                            verify()
                            if (destination != null) {
                                operation = "正在上传"
                                sensitive = true
                            }
                            destination
                        } ?: return@withSelection null
                    val input = checkedSource()
                    operations.upload(ticket.parent, target, size, mime, { input }, verify)
                }
            if (uploaded != null) updateFolder("已上传 ${uploaded.name}", verify)
        }
    }

    suspend fun picture(value: FilePrompt.Picture): PhotoPixels {
        val task = currentCoroutineContext()
        return operations.picture(value.document.file) {
            task.ensureActive()
            if (prompt !== value || document !== value.document || !current(value.document.file.artifact) || epoch() != promptEpoch) {
                throw ApiException(FILE_SOURCE_CHANGED)
            }
        }
    }

    fun captureCopy(): DeliveryPermission? {
        val target = document ?: return null
        val network = epoch()
        val version = generation.get()
        return {
            document === target &&
                !target.dirty &&
                current(target.file.artifact) &&
                epoch() == network &&
                generation.get() == version
        }
    }

    suspend fun prepareCopy(
        source: WorkspaceDocument,
        cache: java.io.File,
        original: String,
        permission: DeliveryPermission,
        progress: (String, Long) -> Unit,
    ) = operations.prepareCopy(source, cache, original, permission, progress)

    fun ask(value: FilePrompt) {
        if (!current()) return
        promptEpoch = epoch()
        prompt = value
    }

    fun rejectPrompt() {
        val activePrompt = prompt
        prompt = null
        if (activePrompt is FilePrompt.Stage) activePrompt.approval.complete(null)
    }

    fun confirm(
        value: FilePrompt,
        action: () -> Unit,
    ) {
        if (prompt !== value) return
        if (!current() ||
            epoch() != promptEpoch &&
            value !in
            listOf<FilePrompt>(
                FilePrompt.Discard,
                FilePrompt.Stop,
                FilePrompt.AbandonSelection,
            )
        ) {
            rejectPrompt()
            updateProblem(FILE_ROUTE_CHANGED)
            return
        }
        prompt = null
        action()
    }

    fun stop() {
        val interrupted = sensitive || transfer != null
        invalidate()
        transfer?.cancel()
        pendingUpload = null
        if (interrupted && reviewing) {
            unknown = selected.keys
            failures = selected.mapValues { "删除结果未确认。请核对原目录。" }
            deferredFailures = emptyMap()
        }
        if (interrupted) updateProblem("操作已中断。请核对原文件和保存位置，避免重复操作。")
    }

    fun closeDocument() {
        savedCopy = null
        document = parentDocument
        parentDocument = null
        updateProblem(null)
        feedback = null
        if (document != null) return
        if (firstArtifact != null) {
            leave()
        } else if (refreshAfterEditor && !artifacts) {
            refreshAfterEditor = false
            refresh()
        }
    }

    fun back() {
        when {
            prompt != null -> rejectPrompt()
            sensitive || transfer != null -> ask(FilePrompt.Stop)
            busy -> stop()
            document?.dirty == true -> ask(FilePrompt.Discard)
            document != null -> closeDocument()
            reviewing -> reviewing = false
            selecting -> finishSelection()
            artifacts && homeVisited -> choose(folder.area)
            !artifacts && parents.isNotEmpty() -> returnToParent()
            else -> leave()
        }
    }
}

internal fun joinLocalizedPrefix(
    resources: Resources,
    @StringRes prefixRes: Int,
    body: String,
): String {
    val prefix = resources.getString(prefixRes)
    return if (prefix.endsWith('。')) "$prefix$body" else "$prefix $body"
}

/** Mirrors v1.0.8 _format_ref_value, including trailing punctuation and line ranges.
 * Decline a name that cannot be represented as one unambiguous reference. */
internal fun workspaceDraftReference(path: String): String? {
    if (!isValidWorkspaceRemotePath(path) ||
        Regex("(?<![\\w/])@(?:[A-Za-z][A-Za-z0-9_-]*:|(?:diff|staged)\\b)").containsMatchIn(path)
    ) {
        return null
    }
    val wrappers = listOf('`', '"', '\'')
    val quoted =
        path.any { it.isWhitespace() || it in "()[]{}<>" || it in wrappers } ||
            path.last() in ",.;!?" ||
            Regex(":\\d+(?:-\\d+)?$").containsMatchIn(path)
    if (!quoted) return "@file:$path"
    val quote = wrappers.firstOrNull { it !in path } ?: return null
    return "@file:$quote$path$quote"
}
