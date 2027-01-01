package app.hermes.android

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal enum class LocalModelsTab(
    val label: String,
    val icon: AppIconName,
) {
    STATUS("运行服务", AppIconName.Server),
    CATALOG("推荐模型", AppIconName.Library),
    INSTALLED("已下载", AppIconName.Attachment),
    HUB("模型仓库", AppIconName.Search),
    SIDELOAD("导入文件", AppIconName.Attach),
    JOBS("下载任务", AppIconName.Inbox),
}

internal const val MODEL_ADOPTION_NOTE =
    "Hermes 可能把此主机上各 Bot 旧模型目录中的 GGUF 模型和配套文件移到主机共享目录。其他 Bot 也可使用这些文件。"

internal class ModelHostAction(
    val title: String,
    val description: String,
    val label: String,
    val destructive: Boolean,
    val jobOnly: Boolean,
    val perform: suspend () -> String,
)

/** Data lives only as long as the original instance/profile grant. Failed reads
 * preserve same-owner results, but never enable a write based on a default value. */
internal class ModelHost(
    val client: LocalModelsClient,
    private val scope: CoroutineScope,
    val guard: () -> Unit,
    private val resources: (() -> Resources)? = null,
) {
    val host = client.access?.hostLabel ?: "当前实例"
    val bot = client.access?.profile ?: "当前 Bot"
    var status by mutableStateOf<LocalModelsStatus?>(null)
    var hardware by mutableStateOf<LocalModelsHardware?>(null)
    var catalog by mutableStateOf<List<LocalCatalogModel>?>(null)
    var jobs by mutableStateOf<List<LocalModelJob>?>(null)
    var tab by mutableStateOf(LocalModelsTab.STATUS)
    var loading by mutableStateOf(false)
    var writing by mutableStateOf(false)
    var revoked by mutableStateOf(false)
    var needsReview by mutableStateOf(false)
    var action by mutableStateOf<ModelHostAction?>(null)
    var readingConsent by mutableStateOf(false)
        private set
    var deletionCheck by mutableStateOf<StagedLocalModel?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)
    var progressIssue by mutableStateOf<String?>(null)
    var acceptedId by mutableStateOf<String?>(null)
    private val transfers = linkedMapOf<String, Pair<ModelDownloadEvidence, LocalModelDownloadReceipt>>()
    var verified by mutableStateOf(emptyMap<String, ServiceTarget>())
        private set
    private var readRevision = 0
    var staleStatus by mutableStateOf(false)
    var staleCatalog by mutableStateOf(false)
    var staleJobs by mutableStateOf(false)
    var disconnected by mutableStateOf(false)
        private set

    var query by mutableStateOf("")
    var lastQuery by mutableStateOf<String?>(null)
    var requestedHits by mutableStateOf(20)
        private set
    var hits by mutableStateOf<List<HfModelSearchHit>>(emptyList())
    var selectedRepo by mutableStateOf<String?>(null)
    var filesFor by mutableStateOf<String?>(null)
    var files by mutableStateOf<List<HfRepoFileGroup>>(emptyList())
    var searching by mutableStateOf(false)
    var searchProblem by mutableStateOf<String?>(null)
    var sideload by mutableStateOf("")
    var jobDetail by mutableStateOf<LocalModelJob?>(null)
    private var request: Job? = null
    private var searchTicket = 0

    val idle get() = !revoked && !loading && !writing && !searching
    val writable get() = idle && !needsReview && !staleStatus && !disconnected && status?.supported == true
    val jobWritable get() = idle && !needsReview && !staleJobs && !disconnected && jobs != null
    val running get() = jobs.orEmpty().any { it.status == "running" }
    val title get() = "$host · Bot $bot"

    fun stopIfRevoked(error: Exception): Boolean {
        if ((error as? ApiException)?.httpCode !in setOf(401, 403)) return false
        revoked = true
        cancelSearch()
        status = null
        hardware = null
        catalog = null
        jobs = null
        jobDetail = null
        acceptedId = null
        transfers.clear()
        verified = emptyMap()
        sideload = ""
        query = ""
        lastQuery = null
        hits = emptyList()
        filesFor = null
        selectedRepo = null
        files = emptyList()
        notice = null
        progressIssue = null
        searchProblem = null
        action = null
        cancelRead()
        problem = "登录或访问权限已变化。请重新打开。"
        return true
    }

    private suspend fun snapshot(readModels: Boolean) {
        val errors = mutableListOf<String>()

        suspend fun read(
            label: String,
            action: suspend () -> Unit,
        ): Boolean =
            try {
                action()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (stopIfRevoked(error)) throw error
                errors.add("$label · " + providerOperationProblem(error, "读取失败。请刷新。", resources?.invoke()))
                false
            }
        if (readModels) {
            // Only an explicit approval for THIS read reaches the migration-capable endpoint.
            staleStatus = !read("服务") { status = client.readStatusAndAdoptLegacyModels(guard) }
            if (status?.supported == false || status == null) {
                if (status?.supported == false) {
                    hardware = null
                    catalog = null
                    jobs = null
                    jobDetail = null
                    acceptedId = null
                }
                problem = errors.firstOrNull()
                return
            }
        }
        progressIssue = null
        staleJobs = !read("任务") { readJobs() }
        if (readModels || tab == LocalModelsTab.CATALOG) {
            read("硬件") { hardware = client.fetchHardware(guard) }
        }
        if (!readModels && tab == LocalModelsTab.CATALOG) {
            staleCatalog = !read("推荐模型") { catalog = client.fetchCatalog(guard) }
        }
        if (readModels && !staleStatus && !staleJobs) {
            confirmFiles()
            needsReview = false
        }
        problem = errors.joinToString("\n").ifBlank { null }
    }

    fun networkChanged(offline: Boolean) {
        disconnected = offline
        if (offline) {
            cancelSearch()
            action = null
            cancelRead()
            readRevision++
            staleStatus = true
            staleJobs = true
            staleCatalog = true
        }
    }

    fun requestRead() {
        if (idle && !disconnected && action == null && !readingConsent) readingConsent = true
    }

    fun requestDeletionCheck(file: StagedLocalModel) {
        if (!writable ||
            readingConsent ||
            action != null ||
            status?.models?.singleOrNull { it.id == file.id } != file
        ) {
            return
        }
        deletionCheck = file
        readingConsent = true
    }

    fun cancelRead() {
        readingConsent = false
        deletionCheck = null
    }

    fun refresh() {
        if (!idle || disconnected) return
        if (tab == LocalModelsTab.CATALOG || tab == LocalModelsTab.JOBS) {
            load(false)
        } else {
            requestRead()
        }
    }

    fun consentToReadModels() {
        if (!readingConsent) return
        val check = deletionCheck
        cancelRead()
        load(true, check)
    }

    private fun load(
        readModels: Boolean,
        check: StagedLocalModel? = null,
    ) {
        if (!idle || disconnected) return
        val originalDirectory = status?.modelsDir
        val ticket = ++readRevision
        loading = true
        problem = null
        scope.launch {
            try {
                snapshot(readModels)
                if (ticket != readRevision) {
                    staleStatus = true
                    staleJobs = true
                    staleCatalog = true
                    return@launch
                }
                // Approval to read can only prepare a second, independent confirmation.
                // A changed directory, file or owner must never retarget an old action.
                if (check != null && !staleStatus && status?.supported == true && !needsReview) {
                    if (status?.modelsDir != originalDirectory ||
                        status?.models?.singleOrNull { it.id == check.id } != check
                    ) {
                        problem = "模型文件已变化。请重新选择。"
                    } else {
                        loading = false
                        confirmDeletion(check)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!stopIfRevoked(error)) problem = providerOperationProblem(error, "请刷新实例状态。", resources?.invoke())
            } finally {
                loading = false
            }
        }
    }

    fun visit(destination: LocalModelsTab) {
        if (writing || loading || tab == destination) return
        cancelSearch()
        tab = destination
        jobDetail = null
        if (!disconnected && (destination == LocalModelsTab.JOBS || destination == LocalModelsTab.CATALOG)) load(false)
    }

    private suspend fun readJobs() {
        val revision = readRevision
        val response = client.fetchJobs(guard)
        if (revision != readRevision || revoked) return
        val waiting = acceptedId
        val known = response.firstOrNull { it.jobId == waiting }
        val all =
            if (waiting != null && known == null) {
                // The host truncates recent history. Look up only our own receipt.
                try {
                    listOf(client.fetchJob(waiting, guard)) + response
                } catch (e: ApiException) {
                    if (revision != readRevision || revoked) return
                    if (e.httpCode !in setOf(404, 405)) throw e
                    acceptedId = null
                    notice = "实例已不再列出该任务。请检查已下载的模型和服务。"
                    response
                }
            } else {
                response
            }
        if (revision != readRevision || revoked) return
        val matching = all.firstOrNull { it.jobId == waiting }
        if (matching != null && !matching.isActive) {
            acceptedId = null
            notice =
                when (matching.status) {
                    "done" -> "任务已完成。请核对模型和服务状态。"
                    "error", "failed" -> null
                    else -> "请查看任务状态。"
                }
            if (matching.status in setOf("error", "failed")) progressIssue = "任务失败。请查看下载任务。"
        }
        jobs = all
        staleJobs = false
    }

    /** Called only in STARTED. No polling paused-only jobs, no POST on recovery. */
    suspend fun poll() {
        var wait = 1_500L
        while (running && !revoked && !loading && !writing) {
            delay(wait)
            try {
                client.awaitJobRead()
                if (writing || loading || revoked) return
                val previous = jobs.orEmpty().filter { it.status == "running" }.map { it.jobId }
                readJobs()
                if (writing || loading || revoked) return
                val changed = jobs.orEmpty().filter { it.jobId in previous && it.status != "running" }
                progressIssue =
                    if (changed.any { it.status == "error" || it.status == "failed" }) {
                        "任务失败。请查看下载任务。"
                    } else {
                        null
                    }
                if (changed.isNotEmpty() || previous.any { id -> jobs.orEmpty().none { it.jobId == id } }) {
                    // Finishing a job does not authorize adopting legacy files.
                    // Keep the last snapshot visible until the user requests a new one.
                    staleStatus = true
                    staleCatalog = true
                }
                wait = 1_500L
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (stopIfRevoked(error)) return
                staleJobs = true
                progressIssue = providerOperationProblem(error, "进度暂时无法更新。请稍后刷新。", resources?.invoke())
                wait = (wait * 2).coerceAtMost(45_000L)
            }
        }
    }

    fun ask(
        title: String,
        message: String,
        label: String,
        destructive: Boolean = false,
        jobOnly: Boolean = false,
        mayStartRuntime: Boolean = false,
        perform: suspend () -> String,
    ) {
        if (!readingConsent && action == null && (if (jobOnly) jobWritable else writable)) {
            val extra = if (mayStartRuntime) "\n启动或重载服务时，$MODEL_ADOPTION_NOTE" else ""
            action = ModelHostAction(title, "${this.title}\n$message$extra", label, destructive, jobOnly, perform)
        }
    }

    fun run(expected: ModelHostAction) {
        if (expected !== action || !(if (expected.jobOnly) jobWritable else writable)) {
            action = null
            return
        }
        action = null
        notice = null
        problem = null
        readRevision++
        writing = true
        scope.launch {
            try {
                client.access?.verify()
                guard()
                notice = expected.perform()
                if (!expected.jobOnly) {
                    staleStatus = true
                    staleCatalog = true
                }
                // The receipt permits checking transfer progress only. Never
                // repeat GET /status or initiate a catalog refresh here.
                try {
                    readJobs()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (!stopIfRevoked(error)) {
                        staleJobs = true
                        progressIssue = providerOperationProblem(error, "进度暂时无法更新。请刷新下载任务。", resources?.invoke())
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!stopIfRevoked(error)) {
                    needsReview = (error as? ApiException)?.maybeAccepted == true
                    if (needsReview || (error as? ApiException)?.httpCode == 409) staleStatus = true
                    problem = providerOperationProblem(error, "操作失败。请刷新后核对。", resources?.invoke())
                }
            } finally {
                writing = false
            }
        }
    }

    fun track(job: String): String {
        acceptedId = job
        return "实例已接收。请在下载任务中查看进度。"
    }

    suspend fun download(
        catalogId: String? = null,
        repo: String? = null,
        parts: List<String> = emptyList(),
        request: suspend () -> LocalModelDownloadReceipt,
    ): String {
        val sample = client.access?.let { ModelDownloadEvidence(it, catalogId, repo, parts) }
        val receipt = request()
        if (receipt.alreadyDownloaded) return "实例上已有同名模型。请核对文件来源和版本。"
        val id = checkNotNull(receipt.jobId)
        if (sample != null) {
            if (transfers.size >= 32) transfers.remove(transfers.keys.first())
            transfers[id] = sample to receipt
        }
        return track(id)
    }

    private fun confirmFiles() {
        val current = status ?: return
        val listed = jobs.orEmpty().associateBy { it.jobId }
        verified = verified.filterKeys { it in listed }
        for ((id, transfer) in transfers.toMap()) {
            val job = listed[id]
            if (job?.isActive == true) continue
            transfers.remove(id)
            if (job != null && transfer.first.confirm(transfer.second, job, current)) {
                verified = verified + (id to transfer.first.target)
            }
        }
    }

    fun cancelSearch() {
        searchTicket++
        searchProblem = null
        request?.cancel()
        searching = false
    }

    private fun browse(action: suspend (Int) -> Unit) {
        if (!idle || disconnected) return
        val id = ++searchTicket
        searching = true
        searchProblem = null
        request =
            scope.launch {
                try {
                    action(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (id == searchTicket && !stopIfRevoked(error)) {
                        searchProblem = providerOperationProblem(error, "仓库查询失败。请检查实例的网络。", resources?.invoke())
                    }
                } finally {
                    if (id == searchTicket) searching = false
                }
            }
    }

    fun search(limit: Int = 20) {
        val term = query.trim()
        if (term.isBlank() || !idle) return
        selectedRepo = null
        browse { id ->
            val rows = client.searchHuggingFace(term, limit, beforeSend = guard)
            if (id == searchTicket && term == query.trim()) {
                requestedHits = limit
                lastQuery = term
                hits = rows
            }
        }
    }

    fun inspect(repo: String) {
        if (!idle) return
        selectedRepo = repo
        browse { id ->
            val rows = client.fetchHuggingFaceRepoFiles(repo, guard)
            if (id == searchTicket && selectedRepo == repo) {
                filesFor = repo
                files = rows
            }
        }
    }

    fun inspectJob(id: String) {
        browse { ticket ->
            val updated = client.fetchJob(id, guard)
            if (ticket == searchTicket) jobDetail = updated
        }
    }
}

@Composable
internal fun LocalModelsScreen(
    client: LocalModelsClient,
    onBack: () -> Unit,
    beforeSend: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val page = modelPageGate(client.access, "实例模型", onBack) ?: return
    key(client) {
        val scope = rememberCoroutineScope()
        val appContext = LocalContext.current.applicationContext
        val scroll = rememberScrollState()
        val host = remember { ModelHost(client, scope, beforeSend) { appContext.currentHermesResources() } }
        var restoredTab by rememberSaveable { mutableStateOf(LocalModelsTab.STATUS) }
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val offline = !page.remote
        LaunchedEffect(host) { host.tab = restoredTab }
        LaunchedEffect(host, offline) { host.networkChanged(offline) }
        val active = host.running
        LaunchedEffect(host, lifecycle, host.loading, host.writing, host.revoked, offline) {
            if (offline) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                androidx.compose.runtime.snapshotFlow { host.running }.collect { pending ->
                    if (pending && !host.loading && !host.writing && !host.revoked) host.poll()
                }
            }
        }

        fun visit(next: LocalModelsTab) {
            restoredTab = next
            host.visit(next)
            scope.launch { scroll.scrollTo(0) }
        }
        ProfileSettingsLayout(
            title = "实例模型",
            onBack = onBack,
            scrollState = scroll,
            refreshing = host.loading,
            onRefresh = if (host.idle && !offline) host::refresh else null,
            action = {
                val label =
                    when (host.tab) {
                        LocalModelsTab.CATALOG -> "更新推荐模型"
                        LocalModelsTab.JOBS -> "刷新下载任务"
                        else -> "查看实例模型"
                    }
                HermesIconButton(AppIconName.Refresh, label, host::refresh, enabled = host.idle && !offline)
            },
        ) {
            ModelWorkspaceSections(
                client.access,
                LocalModelsTab.entries.map { it.icon to it.label },
                host.tab.ordinal,
                enabled = !host.writing && !host.loading && !host.revoked,
            ) { visit(LocalModelsTab.entries[it]) }
            if (host.loading && host.status == null) {
                HermesShimmerList(count = 3, lines = 2)
            } else if (host.loading || host.writing) {
                HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
            }
            ModelAccessNotice(client.access, page)
            host.problem?.let { ModelFeedback(it, true) }
            host.progressIssue?.let { ModelFeedback(it, true) }
            host.notice?.let { ModelFeedback(it) }
            if (host.tab != LocalModelsTab.JOBS && (active || host.acceptedId != null)) {
                TextButton({ visit(LocalModelsTab.JOBS) }, enabled = !host.writing && !host.loading) { Text("查看下载任务") }
            }
            val status = host.status
            if (!host.revoked &&
                (status == null || host.staleStatus || host.needsReview) &&
                (host.tab != LocalModelsTab.JOBS || host.needsReview)
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text =
                            if (status == null) {
                                "查看共享服务和模型文件后，才可更改实例模型。"
                            } else {
                                "实例状态可能已变化。请重新读取，再更改模型或服务。"
                            },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HermesButton(
                        text = "查看实例模型",
                        style = HermesButtonStyle.Tonal,
                        enabled = host.idle && !offline,
                        onClick = host::requestRead,
                    )
                }
            }
            when {
                host.revoked -> Unit
                status?.supported == false -> ModelFeedback("此实例不支持管理本地模型。请检查 Hermes 版本。")
                else ->
                    when (host.tab) {
                        LocalModelsTab.STATUS -> status?.let { ModelHostStatus(host, it) }
                        LocalModelsTab.CATALOG -> HostRecommendations(host)
                        LocalModelsTab.INSTALLED -> status?.let { HostInstalledModels(host, it) }
                        LocalModelsTab.HUB -> HostModelRepository(host)
                        LocalModelsTab.SIDELOAD -> HostImport(host)
                        LocalModelsTab.JOBS -> HostTransfers(host)
                    }
            }
        }
        if (host.readingConsent) {
            val file = host.deletionCheck
            val purpose = file?.let { "核对 ${it.id}。删除需要另行确认。\n" }.orEmpty()
            ModelDecision(
                if (file == null) "核对共享范围" else "删除前核对文件",
                "${host.title}\n${purpose}读取时，$MODEL_ADOPTION_NOTE",
                if (file == null) "读取实例模型" else "读取并核对",
                host::cancelRead,
            ) { host.consentToReadModels() }
        }
        host.action?.let { pending ->
            ModelDecision(
                pending.title,
                pending.description,
                pending.label,
                { host.action = null },
                destructive = pending.destructive,
            ) { host.run(pending) }
        }
    }
}
