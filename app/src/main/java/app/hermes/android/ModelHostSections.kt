package app.hermes.android

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.hermes.android.designsystem.HermesShimmerList

private fun modelFileSize(size: Long): String = if (size > 0) formatLocalModelBytes(size) else "大小未知"

private fun requireHostReceipt(confirmed: Boolean) {
    if (!confirmed) throw ApiException("操作未确认。请刷新后核对。", 502, maybeAccepted = true)
}

private fun ModelHost.activate(id: String) {
    ask(
        "设为 Bot 默认模型",
        "$id\n为 $bot 启用模型服务自动启动，更新新对话的默认模型。其他 Bot 的默认设置不变。",
        "设为默认",
        mayStartRuntime = true,
    ) {
        track(client.activateModel(id, guard))
    }
}

private fun ModelHost.release(id: String) {
    ask("从内存卸载模型", "$id\n会影响正在使用此模型的任务。模型文件保留在实例上。", "卸载", true) {
        requireHostReceipt(client.ejectModel(id, guard))
        "已请求卸载。请核对运行状态。"
    }
}

private fun ModelHost.quickstart(entry: LocalCatalogModel?) {
    val target = entry?.displayName ?: "由实例按硬件选择推荐模型"
    val size = entry?.let { modelFileSize(it.sizeBytes) } ?: "大小未知"
    ask(
        "安装并启用模型",
        "$target · $size\n实例将按需从 GitHub 和 Hugging Face 下载引擎、模型和配套文件，为 $bot 启用模型服务自动启动并更改新对话的默认模型。" +
            "可能消耗大量流量和磁盘空间。下载期间关闭此页不会取消任务。",
        "开始安装",
        mayStartRuntime = true,
    ) {
        val receipt = client.startQuickstart(entry?.id, guard)
        track(receipt.jobId)
    }
}

@Composable
internal fun ModelHostStatus(
    host: ModelHost,
    status: LocalModelsStatus,
) {
    ModelSettingNote("模型在 ${host.host} 上运行。文件和服务由该主机共享。")
    val service =
        when {
            !status.runtimeInstalled -> "尚未安装引擎"
            status.serverRunning -> "服务运行中"
            else -> "服务已停止"
        }
    SettingsControlSection(service) {
        val build =
            listOfNotNull(
                status.tag.takeIf { it.isNotBlank() },
                status.runtimeBackend,
                status.configuredTag.takeIf { status.updateAvailable && it.isNotBlank() }?.let { "可更新到 $it" },
            )
        if (build.isNotEmpty()) Text(build.joinToString(" · "))
        status.activeModelId?.let { Text("主机报告的默认模型 · $it") }
        ModelActions {
            if (!status.runtimeInstalled || status.updateAvailable) {
                val label = if (status.runtimeInstalled) "更新引擎" else "安装引擎"
                HermesButton(
                    label,
                    {
                        host.ask(
                            label,
                            "实例将按需从 GitHub 和 Hugging Face 下载引擎和配套文件，可能重启共享服务并中断任务。",
                            label,
                            mayStartRuntime = true,
                        ) { host.track(host.client.installRuntime(beforeSend = host.guard).jobId) }
                    },
                    enabled = host.writable,
                    leadingIcon = AppIconName.Server,
                    maxLines = 2,
                )
            }
            if (status.runtimeInstalled) {
                val stop = status.serverRunning
                val action = if (stop) LocalServerAction.STOP else LocalServerAction.START
                val label = if (stop) "停止服务" else "启动服务"
                TextButton(onClick = {
                    host.ask(
                        label,
                        if (stop) "将停止共享服务并关闭自动启动，正在使用它的任务会中断。" else "将启动共享服务并启用自动启动。",
                        label,
                        stop,
                        mayStartRuntime = !stop,
                    ) {
                        requireHostReceipt(host.client.controlServer(action, host.guard))
                        "已提交服务操作。请核对运行状态。"
                    }
                }, enabled = host.writable) { Text(label) }
            }
            if (status.models.isEmpty()) {
                TextButton({ host.quickstart(null) }, enabled = host.writable) { Text("安装推荐模型") }
            }
        }
    }
    host.hardware?.let { device ->
        SettingsControlSection("主机硬件") {
            device.gpuName?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
            if (device.uma) ModelSettingNote("使用统一内存")
            if (device.vramLabel.isNotBlank()) Text("显存预算 ${device.vramLabel}")
            if (device.ramTotalBytes > 0L) {
                Text("内存 ${formatLocalModelBytes(device.ramTotalBytes)}")
                if (device.ramAvailableBytes > 0L) ModelSettingNote("可用 ${formatLocalModelBytes(device.ramAvailableBytes)}")
            }
            device.gpuUtilPercent?.let { Text("GPU 使用率 $it%") }
            device.vramUsedBytes?.let { Text("已用显存 ${formatLocalModelBytes(it)}") }
        }
    }
    val inMemory = (status.loadedModels.keys + status.loading.keys).distinct()
    if (inMemory.isNotEmpty()) SettingsSectionHeader("内存中的模型")
    inMemory.forEach { id ->
        SettingsControlSection(id) {
            val progress = status.loading[id]
            val placement = status.placement[id]
            val label =
                when (status.loadedModels[id]) {
                    "loaded", "ready" -> "已加载"
                    "loading" -> "正在加载"
                    else -> if (progress != null) "正在加载" else "状态未知"
                }
            Text(listOfNotNull(label, progress?.percent?.let { "$it%" }).joinToString(" · "))
            (placement?.grantedWindowLabel ?: placement?.windowLabel)?.let { ModelSettingNote("上下文窗口 $it") }
            if (placement?.spilled == true) ModelSettingNote("部分模型使用系统内存。")
            if (id in status.loadedModels && isValidLocalModelId(id)) {
                TextButton({ host.release(id) }, enabled = host.writable) { Text("从内存卸载") }
            }
        }
    }
}

internal fun ModelHost.confirmDeletion(file: StagedLocalModel) {
    ask(
        "永久删除模型文件",
        "${file.id} · ${modelFileSize(file.sizeBytes)}\n" +
            "将从主机共享目录移除模型及全部分片，可能中断其他 Bot 的任务。此操作无法撤销。",
        "永久删除",
        destructive = true,
        mayStartRuntime = true,
    ) {
        requireHostReceipt(client.deleteModel(file.id, guard))
        "实例已确认删除模型文件。"
    }
}

@Composable
internal fun HostInstalledModels(
    host: ModelHost,
    status: LocalModelsStatus,
) {
    if (status.models.isEmpty()) {
        ModelSettingNote("还没有模型。请到推荐模型或模型仓库下载，也可导入主机上的 GGUF 文件。")
    }
    status.models.forEach { file ->
        SettingsControlSection(file.id) {
            Text(file.sizeLabel.ifBlank { modelFileSize(file.sizeBytes) })
            // /status reports the host's main profile, not the selected Bot.
            if (file.id == status.activeModelId) ModelSettingNote("主机报告的默认模型")
            ModelActions {
                TextButton({ host.activate(file.id) }, enabled = host.writable) { Text("设为 Bot 默认") }
                if (file.id in status.loadedModels) {
                    TextButton({ host.release(file.id) }, enabled = host.writable) { Text("从内存卸载") }
                }
                TextButton(onClick = {
                    host.requestDeletionCheck(file)
                }, enabled = host.writable) { Text("删除文件") }
            }
        }
    }
}

@Composable
internal fun HostRecommendations(host: ModelHost) {
    ModelSettingNote("实例提供推荐，并可能从 GitHub 更新目录。搜索只在本页进行。")
    val catalog = host.catalog
    if (catalog == null) {
        TextButton(host::refresh, enabled = host.idle && !host.disconnected) { Text("读取推荐模型") }
        return
    }
    if (host.staleCatalog) ModelFeedback("显示上次读取的推荐。请刷新后再操作。", true)
    var query by remember { mutableStateOf("") }
    if (catalog.isEmpty()) {
        ModelSettingNote("主机未提供推荐模型。仍可在模型仓库查询文件。")
        return
    }
    OutlinedTextField(
        query,
        { query = it },
        Modifier.fillMaxWidth(),
        label = { Text("在推荐中查找") },
        singleLine = true,
    )
    val visible =
        catalog
            .filter {
                it.id.contains(query.trim(), true) ||
                    it.displayName.contains(query.trim(), true) ||
                    it.quant.orEmpty().contains(query.trim(), true)
            }.sortedByDescending { it.recommended }
    if (visible.isEmpty()) ModelSettingNote("没有匹配的模型。请换个名称。")
    val canChange = host.writable && !host.staleCatalog
    visible.forEach { item ->
        SettingsControlSection(item.displayName) {
            if (item.recommended) Text("主机推荐", color = MaterialTheme.colorScheme.primary)
            if (item.description.isNotBlank()) ModelSettingNote(item.description)
            val details =
                listOfNotNull(
                    item.sizeLabel.ifBlank { modelFileSize(item.sizeBytes) },
                    item.quant,
                    "图像".takeIf { item.vision },
                    "MTP".takeIf { item.mtp },
                    item.nativeContextLabel.takeIf(String::isNotBlank)?.let { "原生窗口 $it" },
                    item.startWindowLabel?.let { "起始窗口 $it" },
                )
            Text(details.joinToString(" · "))
            listOfNotNull(item.recommendedReason, item.fitSummary, item.fitDetail, item.quantReason)
                .filter(String::isNotBlank)
                .distinct()
                .forEach { ModelSettingNote(sanitizeLocalModelsErrorText(it)) }
            if (item.needsEngine) {
                ModelSettingNote("请先在运行服务中更新引擎。${item.minEngine.orEmpty()}")
            }
            val installed = item.downloadedModelId
            when {
                installed != null && isValidLocalModelId(installed) -> {
                    TextButton({ host.activate(installed) }, enabled = canChange) { Text("设为 Bot 默认") }
                }
                !item.fits -> ModelSettingNote("主机当前资源不足。请选较小的模型。")
                !item.needsEngine ->
                    ModelActions {
                        TextButton({
                            host.ask(
                                "下载到实例",
                                "${item.displayName} · ${modelFileSize(item.sizeBytes)}\n主机会从 Hugging Face 下载合适的版本和配套文件。可能刷新共享服务。默认模型不变。",
                                "下载",
                                mayStartRuntime = true,
                            ) { host.download(catalogId = item.id) { host.client.startDownload(item.id, host.guard) } }
                        }, enabled = canChange) { Text("仅下载") }
                        TextButton({ host.quickstart(item) }, enabled = canChange) { Text("下载并启用") }
                    }
            }
        }
    }
}

@Composable
internal fun HostModelRepository(host: ModelHost) {
    ModelSettingNote("提交后由 ${host.host} 查询 Hugging Face。结果可能来自缓存，下载时仍需连接仓库。")
    OutlinedTextField(
        host.query,
        {
            host.cancelSearch()
            host.query = it
            host.selectedRepo = null
            host.searchProblem = null
        },
        Modifier.fillMaxWidth().testTag("model-hub-query"),
        label = { Text("模型名称或仓库") },
        singleLine = true,
        enabled = !host.writing,
    )
    val term = host.query.trim()
    val known = host.lastQuery == term
    val current = host.selectedRepo
    ModelActions {
        HermesButton(
            "搜索",
            { host.search() },
            Modifier.testTag("model-hub-search"),
            maxLines = 2,
            leadingIcon = AppIconName.Search,
            enabled = term.isNotEmpty() && host.idle && !host.disconnected,
        )
        if (current != null) {
            TextButton({
                host.cancelSearch()
                host.selectedRepo = null
                host.searchProblem = null
            }) { Text("返回结果") }
        }
        if (host.searching) TextButton(host::cancelSearch) { Text("停止查询") }
    }
    if (host.searching) HermesShimmerList(count = 3, lines = 2)
    host.searchProblem?.let { ModelFeedback(it, true) }
    if (!known) return
    val chosen = host.hits.singleOrNull { it.repo == current }
    if (chosen == null) {
        if (host.hits.isEmpty()) ModelSettingNote("没有找到模型。请试试其他名称。")
        if (host.hits.size >= host.requestedHits) {
            if (host.requestedHits < 50) {
                TextButton({ host.search(50) }, enabled = host.idle && !host.disconnected) { Text("查看前 50 项") }
            } else {
                ModelSettingNote("已显示下载量靠前的 50 项。请缩小搜索范围。")
            }
        }
        host.hits.forEach { hit ->
            SettingsControlSection(hit.repo) {
                Text("下载 ${hit.downloads} 次 · 收藏 ${hit.likes}")
                if (hit.updated.isNotBlank()) ModelSettingNote("更新 ${hit.updated}")
                if (hit.gated) ModelSettingNote("该仓库可能要求账号授权。")
                TextButton(
                    onClick = { host.inspect(hit.repo) },
                    enabled = host.idle && (!host.disconnected || host.filesFor == hit.repo),
                ) { Text("查看文件") }
            }
        }
        return
    }
    SettingsSectionHeader(chosen.repo)
    if (chosen.gated) ModelSettingNote("此仓库可能要求主机账号获准访问。")
    TextButton({ host.inspect(chosen.repo) }, enabled = host.idle && !host.disconnected) { Text("更新文件列表") }
    if (host.filesFor != chosen.repo) return
    if (host.files.isEmpty()) ModelSettingNote("此仓库没有可用的 GGUF 文件。")
    host.files.forEach { entry ->
        SettingsControlSection(entry.label) {
            Text("${modelFileSize(entry.totalBytes)} · ${entry.paths.size} 个文件 · ${entry.fit.label}")
            entry.paths.forEach { ModelSettingNote(it) }
            val complete = validModelParts(entry.paths)
            if (!complete) ModelFeedback("分片不完整。请更新列表或选择其他版本。", true)
            TextButton(
                {
                    val fit = if (entry.fit == HfFitVerdict.TOO_BIG) "模型可能超出主机容量。\n" else ""
                    host.ask(
                        "从 Hugging Face 下载",
                        "${chosen.repo}\n${entry.label} · ${modelFileSize(entry.totalBytes)}\n$fit" +
                            "主机将下载全部 ${entry.paths.size} 个文件，可能同时获取配套文件。请核对来源、许可和磁盘空间。",
                        "确认下载",
                        mayStartRuntime = true,
                    ) {
                        host.download(repo = chosen.repo, parts = entry.paths) {
                            host.client.downloadBrowsedModel(chosen.repo, entry.paths, host.guard)
                        }
                    }
                },
                enabled = host.writable && complete && !host.searching && host.searchProblem == null,
            ) { Text("下载到实例") }
        }
    }
}

@Composable
internal fun HostImport(host: ModelHost) {
    ModelSettingNote("导入 ${host.host} 已能读取的 GGUF 文件。请填写那台主机上的路径。")
    val path = host.sideload.trim()
    val valid = path.endsWith(".gguf", true) && path.none(Char::isISOControl)
    OutlinedTextField(
        host.sideload,
        { host.sideload = it },
        Modifier.fillMaxWidth().testTag("model-import-path"),
        label = { Text("主机文件路径") },
        enabled = !host.writing,
        singleLine = true,
    )
    if (path.isNotEmpty() && !valid) ModelFeedback("请选择扩展名为 .gguf 的文件。", true)
    HermesButton(
        "导入文件",
        {
            host.ask(
                "导入到实例",
                "${path.substringAfterLast('/').substringAfterLast('\\')}\n主机将链接或复制此文件，登记配套文件并刷新共享服务。原文件保留。",
                "确认导入",
                mayStartRuntime = true,
            ) {
                val result = host.client.sideloadModel(path, host.guard)
                host.sideload = ""
                if (result.alreadyPresent) {
                    "实例已有同名文件。请核对版本。"
                } else {
                    "已导入 ${result.modelId}，包含 ${result.companions.size} 个配套文件。"
                }
            }
        },
        enabled = host.writable && valid,
        leadingIcon = AppIconName.Attachment,
        maxLines = 2,
    )
}

@Composable
internal fun HostTransfers(host: ModelHost) {
    val jobs = host.jobs
    if (jobs == null) {
        TextButton(host::refresh, enabled = host.idle && !host.disconnected) { Text("读取下载任务") }
        return
    }
    if (host.searching) HermesShimmerList(count = 3, lines = 2)
    host.searchProblem?.let { ModelFeedback(it, true) }
    if (host.staleJobs) ModelFeedback("任务状态可能已变化。请刷新下载任务。", true)
    if (jobs.isEmpty()) ModelSettingNote("没有近期任务。安装和下载进度会显示在这里。")
    val detail = host.jobDetail
    if (detail != null) {
        ModelEditorPane("任务详情", { host.jobDetail = null }) {
            TransferProgress(detail)
            TextButton({ host.jobDetail = null }) { Text("关闭") }
        }
    }
    jobs.forEach { job ->
        SettingsControlSection(sanitizeLocalModelsErrorText(job.target).ifBlank { job.modelId ?: "模型任务" }) {
            TransferProgress(job)
            val signal = host.verified[job.jobId]
            val owner = host.client.access
            if (signal != null &&
                owner != null &&
                rememberServiceState(owner.services, signal).status == ServiceStatus.AVAILABLE
            ) {
                ModelSettingNote("完成时已核对实例上的模型文件。")
            }
            ModelActions {
                TextButton(
                    { host.inspectJob(job.jobId) },
                    enabled = host.idle && !host.disconnected,
                ) { Text("任务详情") }
                if (job.canPause && job.status == "running") {
                    TextButton(
                        {
                            host.ask("暂停下载", "仅暂停当前任务的下载阶段，已下载的文件保留。", "暂停", jobOnly = true) {
                                if (host.client.pauseDownload(job.jobId, host.guard)) {
                                    "已请求暂停。请查看进度。"
                                } else {
                                    "任务已不在可暂停的阶段。"
                                }
                            }
                        },
                        enabled = host.jobWritable && !job.pauseRequested,
                    ) { Text(if (job.pauseRequested) "暂停中" else "暂停下载") }
                }
                if (job.canResume && job.status == "paused") {
                    TextButton(
                        {
                            host.ask(
                                "继续下载",
                                "主机将恢复这项任务并继续使用网络和磁盘。",
                                "继续",
                                jobOnly = true,
                                mayStartRuntime = true,
                            ) {
                                if (host.client.resumeDownload(job.jobId, host.guard)) {
                                    host.track(job.jobId)
                                } else {
                                    "任务已不在可继续的阶段。"
                                }
                            }
                        },
                        enabled = host.jobWritable,
                    ) { Text("继续下载") }
                }
            }
        }
    }
}

@Composable
private fun TransferProgress(job: LocalModelJob) {
    val label =
        when (job.status) {
            "done" -> "已完成"
            "error", "failed" -> "未完成"
            "paused" -> "已暂停"
            "running" -> if (job.pauseRequested) "正在暂停" else "正在执行"
            else -> "请刷新后核对状态"
        }
    val phase = sanitizeLocalModelsErrorText(job.phase)
    Text(listOf(label, phase).filter(String::isNotBlank).joinToString(" · "))
    if (job.detail.isNotBlank()) ModelSettingNote(job.detail)
    job.percent?.coerceIn(0, 100)?.let { pct ->
        LinearProgressIndicator(
            progress = { pct / 100f },
            modifier = Modifier.fillMaxWidth(),
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        Text("$pct%")
    }
    val metrics =
        listOfNotNull(
            job.totalBytes?.takeIf { it > 0 }?.let { "${formatLocalModelBytes(job.doneBytes)} / ${formatLocalModelBytes(it)}" },
            formatTransferRate(job.bytesPerSec),
            formatEtaDuration(job.etaSeconds)?.let { "剩余约 $it" },
        )
    if (metrics.isNotEmpty()) ModelSettingNote(metrics.joinToString(" · "))
    if (job.status == "error" || job.status == "failed") {
        ModelFeedback(job.error?.takeIf(String::isNotBlank) ?: "请核对主机网络和磁盘空间，再决定是否重试。", true)
    }
}
