package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class LocalModelsTab(
    val label: String,
) {
    CATALOG("推荐目录"),
    INSTALLED("已安装"),
    HUGGING_FACE("Hugging Face"),
    SIDELOAD("导入文件"),
}

/**
 * Portrait-first managed local `llama.cpp` runtime & Hugging Face GGUF management screen.
 * Binds directly to [LocalModelsClient] with explicit confirmation for server stop / model delete.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LocalModelsScreen(
    client: LocalModelsClient,
    onBack: () -> Unit,
    beforeSend: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(LocalModelsTab.CATALOG) }
    var status by remember { mutableStateOf<LocalModelsStatus?>(null) }
    var hardware by remember { mutableStateOf<LocalModelsHardware?>(null) }
    var catalog by remember { mutableStateOf<List<LocalCatalogModel>>(emptyList()) }
    var jobs by remember { mutableStateOf<List<LocalModelJob>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busyAction by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    var searchQuery by remember { mutableStateOf("") }
    var searchHits by remember { mutableStateOf<List<HfModelSearchHit>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var selectedRepo by remember { mutableStateOf<String?>(null) }
    var repoFiles by remember { mutableStateOf<List<HfRepoFileGroup>>(emptyList()) }
    var loadingRepoFiles by remember { mutableStateOf(false) }

    var sideloadPath by remember { mutableStateOf("") }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var confirmStopServer by remember { mutableStateOf(false) }
    var pollAuthHalted by remember { mutableStateOf(false) }
    var trackedActiveJobIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    suspend fun refreshAll() {
        error = null
        pollAuthHalted = false
        try {
            val nextStatus = client.fetchStatus(beforeSend)
            status = nextStatus
            if (!nextStatus.supported) {
                hardware = null
                catalog = emptyList()
                jobs = emptyList()
                trackedActiveJobIds = emptySet()
                return
            }
            val partialErrors = mutableListOf<String>()
            hardware =
                try {
                    client.fetchHardware(beforeSend)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    partialErrors += e.message ?: "硬件信息读取失败"
                    hardware
                }
            catalog =
                try {
                    client.fetchCatalog(beforeSend)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    partialErrors += e.message ?: "模型目录读取失败"
                    catalog
                }
            jobs =
                try {
                    client.fetchJobs(beforeSend)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    partialErrors += e.message ?: "任务列表读取失败"
                    jobs
                }
            trackedActiveJobIds = jobs.filter(LocalModelJob::isActive).mapTo(mutableSetOf()) { it.jobId }
            if (partialErrors.isNotEmpty()) error = partialErrors.first()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if ((e as? ApiException)?.httpCode in setOf(401, 403)) pollAuthHalted = true
            error = e.message ?: "无法加载本地模型状态"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(client) {
        loading = true
        refreshAll()
    }

    val hasActiveJobs = jobs.any(LocalModelJob::isActive)
    LaunchedEffect(client, hasActiveJobs, pollAuthHalted) {
        while (hasActiveJobs && !pollAuthHalted) {
            delay(1500L)
            try {
                val previousIds = trackedActiveJobIds
                val nextJobs = client.fetchJobs(beforeSend)
                val nextActiveIds = nextJobs.filter(LocalModelJob::isActive).mapTo(mutableSetOf()) { it.jobId }
                jobs = nextJobs
                trackedActiveJobIds = nextActiveIds
                val finishedIds = previousIds - nextActiveIds
                if (finishedIds.isNotEmpty()) {
                    val failed =
                        nextJobs.firstOrNull {
                            it.jobId in finishedIds && (it.status == "error" || it.status == "failed")
                        }
                    if (failed != null) {
                        error = failed.error?.takeIf { it.isNotBlank() } ?: "${failed.target} 执行失败"
                    }
                    status = client.fetchStatus(beforeSend)
                    catalog = client.fetchCatalog(beforeSend)
                    hardware = client.fetchHardware(beforeSend)
                } else {
                    status = client.fetchStatus(beforeSend)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val code = (e as? ApiException)?.httpCode
                error = e.message ?: "同步下载进度失败"
                if (code == 401 || code == 403) {
                    pollAuthHalted = true
                    break
                }
            }
        }
    }

    fun runAction(
        successMessage: String? = null,
        block: suspend () -> String?,
    ) {
        if (busyAction) return
        busyAction = true
        error = null
        notice = null
        scope.launch {
            try {
                val customMessage = block()
                refreshAll()
                val finalMessage = customMessage ?: successMessage
                if (finalMessage != null) notice = finalMessage
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                if ((e as? ApiException)?.httpCode in setOf(401, 403)) pollAuthHalted = true
                error = e.message ?: "操作失败，请重试"
            } finally {
                busyAction = false
            }
        }
    }

    ProfileSettingsLayout(
        title = "本地模型（llama.cpp）",
        onBack = onBack,
        refreshing = loading,
        onRefresh = {
            scope.launch {
                loading = true
                refreshAll()
            }
        },
    ) {
        if (error != null) SettingsNoticeCard(error.orEmpty(), tone = HermesBadgeTone.Danger)
        if (notice != null) SettingsNoticeCard(notice.orEmpty(), tone = HermesBadgeTone.Success)

        val currentStatus = status
        if (loading && currentStatus == null) {
            SettingsProgress()
            return@ProfileSettingsLayout
        }
        if (currentStatus != null && !currentStatus.supported) {
            SettingsNoticeCard("当前服务器未启用托管本地 llama.cpp 运行时（/api/local-models 不可用）。")
            return@ProfileSettingsLayout
        }

        if (currentStatus != null) {
            LocalRuntimeStatusCard(
                status = currentStatus,
                hardware = hardware,
                busy = busyAction,
                onInstallOrUpdate = {
                    runAction("已开始安装或更新本地运行时") {
                        client.installRuntime(beforeSend = beforeSend)
                        null
                    }
                },
                onToggleServer = {
                    if (currentStatus.serverRunning) {
                        confirmStopServer = true
                    } else {
                        runAction("本地模型服务已启动") {
                            client.controlServer(LocalServerAction.START, beforeSend)
                            null
                        }
                    }
                },
                onQuickstart = {
                    runAction("已开始一键准备推荐模型") {
                        client.startQuickstart(beforeSend = beforeSend)
                        null
                    }
                },
                onEject = { modelId ->
                    runAction("已释放 $modelId 占用的显存") {
                        client.ejectModel(modelId, beforeSend)
                        null
                    }
                },
            )
        }

        val activeJobs = jobs.filter(LocalModelJob::isActive)
        if (activeJobs.isNotEmpty()) {
            SettingsControlSection("进行中的任务") {
                activeJobs.forEach { job ->
                    LocalModelJobRow(
                        job = job,
                        busy = busyAction,
                        onPause = {
                            runAction {
                                client.pauseDownload(job.jobId, beforeSend)
                                null
                            }
                        },
                        onResume = {
                            runAction {
                                client.resumeDownload(job.jobId, beforeSend)
                                null
                            }
                        },
                    )
                }
            }
        }
        val recentFailedJobs = jobs.filter { it.status == "error" || it.status == "failed" }.take(3)
        if (recentFailedJobs.isNotEmpty()) {
            SettingsControlSection("最近失败的任务") {
                recentFailedJobs.forEach { failed ->
                    Text(
                        "${failed.target}：${failed.error?.takeIf { it.isNotBlank() } ?: "执行失败"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        SettingsChoiceLine(
            items = LocalModelsTab.entries,
            current = tab,
            title = { it.label },
        ) { tab = it }

        when (tab) {
            LocalModelsTab.CATALOG -> {
                if (catalog.isEmpty()) {
                    SettingsNoticeCard("暂无可用推荐模型。")
                } else {
                    catalog.forEach { entry ->
                        LocalCatalogModelCard(
                            model = entry,
                            activeModelId = currentStatus?.activeModelId,
                            busy = busyAction,
                            onDownload = {
                                runAction("已开始下载 ${entry.displayName}") {
                                    client.startDownload(entry.id, beforeSend)
                                    null
                                }
                            },
                            onActivate = { targetId ->
                                runAction("正在将 ${entry.displayName} 设为默认模型") {
                                    client.activateModel(targetId, beforeSend)
                                    null
                                }
                            },
                            onQuickstart = {
                                runAction("已开始一键配置 ${entry.displayName}") {
                                    client.startQuickstart(entry.id, beforeSend)
                                    null
                                }
                            },
                        )
                    }
                }
            }

            LocalModelsTab.INSTALLED -> {
                val staged = currentStatus?.models.orEmpty()
                if (staged.isEmpty()) {
                    SettingsNoticeCard("尚未下载本地 GGUF 模型。")
                } else {
                    staged.forEach { item ->
                        val isActive = currentStatus?.activeModelId == item.id
                        val loadState = currentStatus?.loadedModels?.get(item.id)
                        val placement = currentStatus?.placement?.get(item.id)
                        SettingsControlSection(item.id) {
                            Text(
                                text =
                                    buildList {
                                        add(item.sizeLabel.ifBlank { formatLocalModelBytes(item.sizeBytes) })
                                        if (isActive) add("默认模型")
                                        if (loadState != null) add("内存状态：$loadState")
                                        placement?.grantedWindowLabel?.let { add("上下文 $it") }
                                        if (placement?.spilled == true) add("已溢出至系统内存")
                                    }.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!isActive) {
                                    FilledTonalButton(
                                        enabled = !busyAction,
                                        onClick = {
                                            runAction("正在设为默认模型") {
                                                client.activateModel(item.id, beforeSend)
                                                null
                                            }
                                        },
                                    ) { Text("设为默认") }
                                }
                                if (loadState != null) {
                                    OutlinedButton(
                                        enabled = !busyAction,
                                        onClick = {
                                            runAction("已卸载模型内存") {
                                                client.ejectModel(item.id, beforeSend)
                                                null
                                            }
                                        },
                                    ) { Text("卸载显存") }
                                }
                                TextButton(
                                    enabled = !busyAction,
                                    onClick = { pendingDeleteId = item.id },
                                ) {
                                    Text("删除", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }

            LocalModelsTab.HUGGING_FACE -> {
                SettingsControlSection("搜索 Hugging Face GGUF") {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text("模型关键词或仓库名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !searching && searchQuery.isNotBlank(),
                        onClick = {
                            searching = true
                            error = null
                            selectedRepo = null
                            repoFiles = emptyList()
                            scope.launch {
                                try {
                                    searchHits = client.searchHuggingFace(searchQuery, beforeSend = beforeSend)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    error = e.message ?: "搜索失败"
                                } finally {
                                    searching = false
                                }
                            }
                        },
                    ) { Text(if (searching) "搜索中…" else "搜索 GGUF") }
                }
                searchHits.forEach { hit ->
                    SettingsControlSection(hit.repo) {
                        Text(
                            text = "下载 ${hit.downloads} · 点赞 ${hit.likes}" + if (hit.gated) " · 受限仓库" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            enabled = !loadingRepoFiles && !hit.gated,
                            onClick = {
                                selectedRepo = hit.repo
                                loadingRepoFiles = true
                                error = null
                                scope.launch {
                                    try {
                                        repoFiles = client.fetchHuggingFaceRepoFiles(hit.repo, beforeSend)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (e: Exception) {
                                        error = e.message ?: "无法列出仓库文件"
                                    } finally {
                                        loadingRepoFiles = false
                                    }
                                }
                            },
                        ) { Text(if (selectedRepo == hit.repo) "刷新量化版本" else "查看量化与适配评估") }

                        if (selectedRepo == hit.repo) {
                            if (loadingRepoFiles) {
                                SettingsProgress()
                            } else {
                                repoFiles.forEach { group ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(Modifier.weight(1f)) {
                                            Text(group.label, fontWeight = FontWeight.Medium)
                                            Text(
                                                "${formatLocalModelBytes(group.totalBytes)} · ${group.fit.label} · ${group.paths.size} 个分片",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        FilledTonalButton(
                                            enabled = !busyAction,
                                            onClick = {
                                                runAction("已开始下载 ${group.label}") {
                                                    client.downloadBrowsedModel(hit.repo, group.paths, beforeSend)
                                                    null
                                                }
                                            },
                                        ) { Text("下载") }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            LocalModelsTab.SIDELOAD -> {
                SettingsControlSection("导入服务器已有 GGUF") {
                    Text(
                        "仅在服务端托管目录中建立链接（不移动原文件）；删除时只移除 Hermes 链接。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = sideloadPath,
                        onValueChange = { sideloadPath = it },
                        label = { Text("服务器上的 .gguf 绝对路径") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        enabled = !busyAction && sideloadPath.trim().lowercase().endsWith(".gguf"),
                        onClick = {
                            val target = sideloadPath.trim()
                            runAction(successMessage = null) {
                                val res = client.sideloadModel(target, beforeSend)
                                sideloadPath = ""
                                if (res.alreadyPresent) {
                                    "模型 ${res.modelId} 已在托管目录中"
                                } else {
                                    "已导入 ${res.modelId}"
                                }
                            }
                        },
                    ) { Text("注册到托管目录") }
                }
            }
        }
    }

    pendingDeleteId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { pendingDeleteId = null },
            title = { Text("删除本地模型？") },
            text = { Text("将从服务器托管目录移除 $targetId 的全部 GGUF 分片与配套资源，并刷新运行中的本地服务。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeleteId = null
                    runAction("已删除 $targetId") {
                        client.deleteModel(targetId, beforeSend)
                        null
                    }
                }) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteId = null }) { Text("取消") }
            },
        )
    }

    if (confirmStopServer) {
        AlertDialog(
            onDismissRequest = { confirmStopServer = false },
            title = { Text("停止本地 llama.cpp 服务？") },
            text = { Text("将释放全部已加载模型占用的显存，并关闭本地服务自启动，直到你手动重新开启。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmStopServer = false
                    runAction("本地模型服务已停止") {
                        client.controlServer(LocalServerAction.STOP, beforeSend)
                        null
                    }
                }) { Text("确认停止", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmStopServer = false }) { Text("取消") }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalRuntimeStatusCard(
    status: LocalModelsStatus,
    hardware: LocalModelsHardware?,
    busy: Boolean,
    onInstallOrUpdate: () -> Unit,
    onToggleServer: () -> Unit,
    onQuickstart: () -> Unit,
    onEject: (String) -> Unit,
) {
    SettingsControlSection("运行时与硬件预算") {
        val stateLabel =
            when {
                !status.runtimeInstalled -> "未安装 llama.cpp 运行时"
                status.serverRunning -> "运行中（${status.runtimeBackend ?: "auto"} · ${status.tag}）"
                else -> "已安装未启动（${status.runtimeBackend ?: "auto"} · ${status.tag}）"
            }
        Text(stateLabel, style = MaterialTheme.typography.titleSmall)
        if (hardware != null) {
            val gpuLine =
                buildList {
                    hardware.gpuName?.let(::add)
                    if (hardware.vramLabel.isNotBlank()) add("显存预算 ${hardware.vramLabel}")
                    if (hardware.ramTotalBytes > 0L) add("内存 ${formatLocalModelBytes(hardware.ramTotalBytes)}")
                    hardware.gpuUtilPercent?.let { add("GPU $it%") }
                }.joinToString(" · ")
            if (gpuLine.isNotBlank()) {
                Text(gpuLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        status.activeModelId?.let { active ->
            Text(
                "当前默认模型：$active",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!status.runtimeInstalled || status.updateAvailable) {
                Button(enabled = !busy, onClick = onInstallOrUpdate) {
                    Text(if (status.runtimeInstalled) "更新引擎至 ${status.configuredTag}" else "安装本地引擎")
                }
            }
            if (status.runtimeInstalled) {
                FilledTonalButton(enabled = !busy, onClick = onToggleServer) {
                    Text(if (status.serverRunning) "停止服务" else "启动服务")
                }
            }
            if (status.models.isEmpty()) {
                OutlinedButton(enabled = !busy, onClick = onQuickstart) { Text("一键配置推荐模型") }
            }
        }
        if (status.loadedModels.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            status.loadedModels.forEach { (modelId, loadState) ->
                val placement = status.placement[modelId]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(modelId, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                        Text(
                            buildList {
                                add("状态：$loadState")
                                placement?.grantedWindowLabel?.let { add("窗口 $it") }
                                if (placement?.spilled == true) add("已溢出 RAM")
                            }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(enabled = !busy, onClick = { onEject(modelId) }) { Text("释放显存") }
                }
            }
        }
    }
}

@Composable
private fun LocalModelJobRow(
    job: LocalModelJob,
    busy: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("${job.target} · ${job.phase}", fontWeight = FontWeight.Medium)
        if (job.detail.isNotBlank()) {
            Text(job.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val pct = job.percent
        if (pct != null) {
            LinearProgressIndicator(progress = { (pct / 100f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val metrics =
                buildList {
                    pct?.let { add("$it%") }
                    formatTransferRate(job.bytesPerSec)?.let(::add)
                    formatEtaDuration(job.etaSeconds)?.let { add("剩余 $it") }
                }.joinToString(" · ")
            Text(metrics, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (job.canPause) TextButton(enabled = !busy, onClick = onPause) { Text("暂停") }
                if (job.canResume) TextButton(enabled = !busy, onClick = onResume) { Text("继续") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalCatalogModelCard(
    model: LocalCatalogModel,
    activeModelId: String?,
    busy: Boolean,
    onDownload: () -> Unit,
    onActivate: (String) -> Unit,
    onQuickstart: () -> Unit,
) {
    SettingsControlSection(model.displayName) {
        if (model.description.isNotBlank()) {
            Text(model.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (model.recommended) SuggestionChip(onClick = {}, label = { Text("本机推荐") })
            if (model.sizeLabel.isNotBlank()) SuggestionChip(onClick = {}, label = { Text(model.sizeLabel) })
            model.quant?.let { SuggestionChip(onClick = {}, label = { Text(it) }) }
            if (model.vision) SuggestionChip(onClick = {}, label = { Text("视觉") })
            if (model.mtp) SuggestionChip(onClick = {}, label = { Text("MTP") })
        }
        if (model.fitSummary.isNotBlank()) {
            Text(
                model.fitSummary,
                style = MaterialTheme.typography.bodySmall,
                color = if (model.fits) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
        }
        model.fitDetail?.let { detail ->
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (model.needsEngine) {
            Text(
                "需要更新 llama.cpp 至 ${model.minEngine.orEmpty()} 及以上版本。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        val installedId = model.downloadedModelId
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                installedId != null && installedId == activeModelId -> {
                    Text("当前默认模型", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                }
                installedId != null -> {
                    FilledTonalButton(enabled = !busy, onClick = { onActivate(installedId) }) { Text("设为默认") }
                }
                model.fits && !model.needsEngine -> {
                    Button(enabled = !busy, onClick = onDownload) { Text("下载") }
                    OutlinedButton(enabled = !busy, onClick = onQuickstart) { Text("下载并启用") }
                }
            }
        }
    }
}
