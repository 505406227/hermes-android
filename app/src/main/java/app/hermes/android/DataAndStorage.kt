package app.hermes.android

import android.content.ContentResolver
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal class StorageAccess(
    val owner: String,
    val personal: PersonalSettingsStore,
    val search: LocalSessionSearch,
    val workbench: WorkspaceReadStores,
    val temporary: TemporaryFiles,
    val photos: SentPhotoStore? = null,
    val current: () -> Boolean,
)

internal fun ContentResolver.readSettingsDocument(uri: Uri): String {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val data = ByteArrayOutputStream()
    requireNotNull(openInputStream(uri)).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            require(size > 0 && data.size() + size <= MAX_PORTABLE_SETTINGS_BYTES)
            data.write(buffer, 0, size)
        }
    }
    return data.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

internal fun ContentResolver.writeSettingsDocument(
    uri: Uri,
    text: String,
) {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val bytes = text.encodeToByteArray()
    require(bytes.size in 1..MAX_PORTABLE_SETTINGS_BYTES)
    requireNotNull(openOutputStream(uri, "wt")).use { it.write(bytes) }
}

private class OfflineSummary(
    val chat: OfflineContent?,
    val workspaceRows: Int?,
    val temporary: TemporaryReview,
    val photos: PhotoReview?,
) {
    fun count(part: OfflinePart): Int? =
        when (part) {
            OfflinePart.Transcripts -> chat?.previews
            OfflinePart.Search -> chat?.bodies
            OfflinePart.Workspace -> workspaceRows
            OfflinePart.Photos -> photos?.count
        }
}

@Composable
private fun TemporaryFileRows(
    review: TemporaryReview?,
    enabled: Boolean,
    reload: () -> Unit,
    remove: (Set<TemporaryArea>) -> Unit,
) {
    val context = LocalContext.current
    SettingsSectionHeader("临时文件")
    if (review == null) {
        Text("正在计算临时文件…")
        return
    }
    if (review.incomplete) {
        TextButton(onClick = reload, enabled = enabled) { Text("部分文件无法统计，重新计算") }
    }
    if (review.groups.isEmpty()) {
        if (!review.incomplete) Text("暂无可清理文件", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    var selected by remember(review) { mutableStateOf(review.groups.map { it.area }.toSet()) }
    val bytes = review.groups.filter { it.area in selected }.sumOf { it.bytes }
    SettingsSegmentedGroup {
        review.groups.forEachIndexed { index, group ->
            val checked = group.area in selected
            ProfileSettingsRow(
                title = group.area.label,
                value = Formatter.formatShortFileSize(context, group.bytes),
                enabled = enabled,
                index = index,
                count = review.groups.size,
                showChevron = false,
                trailing = { Checkbox(checked, onCheckedChange = null, enabled = enabled) },
            ) { selected = if (checked) selected - group.area else selected + group.area }
        }
    }
    Text(
        "仅统计本机已闲置一天的临时副本。保留拍照、分享、待保存和使用中的文件。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = { remove(selected) }, enabled = enabled && bytes > 0, modifier = Modifier.fillMaxWidth()) {
        Text("清理 ${Formatter.formatShortFileSize(context, bytes)}")
    }
}

@Composable
internal fun DataAndStorage(
    access: StorageAccess,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var report by remember(access) { mutableStateOf<String?>(null) }
    var busy by remember(access) { mutableStateOf(false) }
    var deleting by remember(access) { mutableStateOf<OfflinePart?>(null) }
    var summary by remember(access) { mutableStateOf<OfflineSummary?>(null) }
    var revision by remember(access) { mutableIntStateOf(0) }
    var review by remember(access) { mutableStateOf<ImportReview?>(null) }
    var inspecting by remember(access) { mutableStateOf<PersonalSettings?>(null) }
    var fileOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by remember(access) { mutableStateOf<PersonalSettings?>(null) }

    fun execute(
        error: String,
        run: suspend () -> Unit,
    ) {
        if (busy || !access.current()) return
        busy = true
        report = null
        scope.launch {
            try {
                run()
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                if (access.current()) report = error
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(access, revision) {
        val chat = access.search.offlineContent()
        val count =
            withContext(Dispatchers.IO) {
                runCatching { access.workbench.savedPreviews().sumOf { it.offlineCount() } }.getOrNull()
            }
        val local =
            withContext(Dispatchers.IO) {
                runCatching { access.temporary.inspect() }.getOrElse { TemporaryReview(emptyList(), incomplete = true) }
            }
        val photos = withContext(Dispatchers.IO) { runCatching { access.photos?.review() }.getOrNull() }
        if (access.current()) summary = OfflineSummary(chat, count, local, photos)
    }

    val read =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val authorized = fileOwner == access.owner
            fileOwner = null
            if (authorized && uri != null) {
                execute("无法读取个人配置，请检查文件类型、版本和内容。") {
                    val parsed =
                        withContext(Dispatchers.IO) {
                            access.personal.preview(resolver.readSettingsDocument(uri))
                        }
                    if (access.current()) review = parsed
                }
            }
        }

    val write =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val selected = exporting.takeIf { fileOwner == access.owner }
            fileOwner = null
            exporting = null
            if (uri != null) {
                execute("未确认保存，请重新检查所选文件。") {
                    requireNotNull(selected)
                    withContext(Dispatchers.IO) {
                        val text = selected.export()
                        currentCoroutineContext().ensureActive()
                        check(access.current())
                        resolver.writeSettingsDocument(uri, text)
                    }
                    if (access.current()) {
                        inspecting = null
                        report = "已导出个人配置"
                    }
                }
            }
        }

    val preview = review
    val sent = inspecting
    if (preview != null || sent != null) {
        PersonalSettingsReview(
            contents = preview?.after ?: requireNotNull(sent),
            review = preview,
            busy = busy,
            report = report,
            onBack = {
                review = null
                inspecting = null
                report = null
            },
            onConfirm = {
                if (preview != null) {
                    execute("无法应用配置，请重新检查。") {
                        val done =
                            withContext(Dispatchers.IO) {
                                val saved = access.current() && access.personal.apply(preview)
                                if (saved) {
                                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                                        if (access.current()) {
                                            if (preview.before.speech != preview.after.speech) {
                                                ListeningVoiceSettings.reloadPortable(context, access.owner)
                                            }
                                            if (preview.before.assistMinutes != preview.after.assistMinutes) {
                                                PhoneAssist.applyTimeLimit(context, access.owner)
                                            }
                                        }
                                    }
                                }
                                saved
                            }
                        if (access.current()) {
                            review = null
                            report = if (done) "已导入个人配置" else "未能确认保存，或预览后设置已变化，请重新检查。"
                        }
                    }
                } else {
                    if (!access.current()) return@PersonalSettingsReview
                    fileOwner = access.owner
                    exporting = sent
                    runCatching { write.launch("hermes-mobile-preferences.json") }
                        .onFailure {
                            fileOwner = null
                            exporting = null
                            report = "无法打开系统文件选择器"
                        }
                }
            },
        )
        return
    }
    ProfileSettingsLayout("数据与存储", onBack, backEnabled = !busy) {
        if (busy) SettingsNoticeCard("正在处理…")
        report?.let { SettingsNoticeCard(it) }
        TemporaryFileRows(summary?.temporary, !busy, { revision++ }) { selected ->
            val reviewed = summary?.temporary ?: return@TemporaryFileRows
            execute("无法确认清理结果，请重新计算。") {
                val result =
                    withContext(Dispatchers.IO) {
                        access.temporary.remove(reviewed, selected, access.current)
                    }
                if (access.current()) {
                    val amount = Formatter.formatShortFileSize(context, result.removed)
                    report = if (result.skipped == 0) "已清理 $amount" else "已清理 $amount，跳过 ${result.skipped} 项"
                    revision++
                }
            }
        }
        SettingsSectionHeader("离线内容")
        val snapshot = summary
        if (snapshot == null) {
            Text("正在计算…")
        } else {
            val rows = OfflinePart.entries.filter { (snapshot.count(it) ?: 0) > 0 }
            if (rows.isNotEmpty()) {
                SettingsSegmentedGroup {
                    rows.forEachIndexed { index, area ->
                        ProfileSettingsRow(
                            title = area.label,
                            value = "${snapshot.count(area)} 条",
                            index = index,
                            count = rows.size,
                            enabled = !busy,
                        ) { deleting = area }
                    }
                }
            } else if (snapshot.chat != null && snapshot.workspaceRows != null && (access.photos == null || snapshot.photos != null)) {
                Text("暂无可清理的离线记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (snapshot.chat == null || snapshot.workspaceRows == null || (access.photos != null && snapshot.photos == null)) {
                Text("部分缓存暂时无法统计", color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { revision++ }, enabled = !busy) { Text("重新计算") }
            }
        }
        SettingsSectionHeader("个人配置")
        SettingsSegmentedGroup {
            ProfileSettingsRow("导出个人配置", "先检查模板正文和设置", enabled = !busy, index = 0, count = 2) {
                execute("无法读取当前模板，请先检查提示词库。") {
                    val content = withContext(Dispatchers.IO) { access.personal.snapshot().also { it.export() } }
                    if (access.current()) inspecting = content
                }
            }
            ProfileSettingsRow("导入个人配置", "选择 JSON 文件，确认后应用", enabled = !busy, index = 1, count = 2) {
                report = null
                if (!access.current()) return@ProfileSettingsRow
                fileOwner = access.owner
                runCatching { read.launch(arrayOf("application/json", "text/plain")) }.onFailure {
                    fileOwner = null
                    report = "无法打开系统文件选择器"
                }
            }
        }
        Text(
            "只处理本机数据。清理不会删除服务器会话、已保存的副本、草稿和待发消息。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }

    deleting?.let { part ->
        val snapshot = summary ?: return@let
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("清理${part.label}？") },
            text = { Text(part.description) },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    execute("清理未完成，请重新检查。") {
                        val done =
                            withContext(Dispatchers.IO) {
                                if (!access.current()) return@withContext false
                                when (part) {
                                    OfflinePart.Photos -> access.photos?.clear(requireNotNull(snapshot.photos)) == true
                                    OfflinePart.Workspace -> {
                                        val caches = access.workbench.savedPreviews()
                                        caches.sumOf { it.offlineCount() } == snapshot.workspaceRows &&
                                            caches.all { access.current() && it.clearOffline() }
                                    }
                                    else -> access.search.removeOffline(requireNotNull(snapshot.chat), part)
                                }
                            }
                        if (access.current()) {
                            report = if (done) "已清理${part.label}" else "清理未完成或记录已变化，请按最新数量重新检查。"
                            revision++
                        }
                    }
                }) { Text("确认清理") }
            },
        )
    }
}

@Composable
internal fun PersonalSettingsReview(
    contents: PersonalSettings,
    review: ImportReview?,
    busy: Boolean,
    report: String?,
    onBack: () -> Unit,
    onConfirm: () -> Unit,
) {
    val before = review?.before
    val incoming = review != null
    val templates = review?.added ?: contents.templates
    val same = before == contents
    val scheme = MaterialTheme.colorScheme
    ProfileSettingsLayout(
        title = if (incoming) "检查导入内容" else "检查导出内容",
        onBack = onBack,
        backEnabled = !busy,
        action = {
            TextButton(enabled = !busy && !same, onClick = onConfirm) {
                Text(if (incoming) "确认导入" else "选择保存位置")
            }
        },
    ) {
        Text("个人配置 · 版本 1", color = scheme.primary)
        if (report != null) SettingsNoticeCard(report)
        if (same) SettingsNoticeCard("没有可以应用的变化")
        if (busy) SettingsNoticeCard("正在处理…")
        if (review != null && review.skipped > 0) SettingsNoticeCard("${review.skipped} 个不支持的项目将跳过")
        if (review?.wallpaperFallback == true) SettingsNoticeCard("此设备不支持动态配色，将使用靛蓝。")
        if (review?.imageMissing == true) SettingsNoticeCard("个人配置没有附带图片，应用后将使用纯色背景。")
        if (before == null || before.appearance != contents.appearance) {
            SettingsSectionHeader("本机外观 · 所有账号")
            val now = contents.appearance
            val values =
                if (before == null) {
                    now.summary()
                } else {
                    "${before.appearance.summary()} → ${now.summary()}"
                }
            Text(values)
            Text(now.reading.summary())
            if (before == null && now.reading.wall == WallKind.Photo) Text("个人配置不含壁纸原图。")
        }
        if (before == null || before.runningInput != contents.runningInput || before.transcript != contents.transcript) {
            SettingsSectionHeader("当前账号的会话")
            if (before?.runningInput != contents.runningInput) {
                val old = before?.runningInput?.let { "${it.label} → " }.orEmpty()
                Text("任务执行时发送消息　$old${contents.runningInput.label}")
            }
            if (before?.transcript != contents.transcript) {
                val old = before?.transcript?.let { "${it.label} → " }.orEmpty()
                Text("执行详情　$old${contents.transcript.label}")
            }
        }
        if (contents.speech != null && before?.speech != contents.speech) {
            SettingsSectionHeader("朗读 · 全局默认")
            val old = before?.speech?.let { "${it.summary} → " }.orEmpty()
            Text(old + contents.speech.summary)
            if (incoming && !contents.speech.skipCode && before?.speech?.skipCode == true) {
                SettingsNoticeCard("以后朗读时将包含代码块。使用联网语音时，代码也会发给语音服务。", tone = HermesBadgeTone.Warning)
            }
        }
        if (contents.assistMinutes != null && before?.assistMinutes != contents.assistMinutes) {
            SettingsSectionHeader("手机协助")
            val old = before?.assistMinutes?.let { "$it 分钟 → " }.orEmpty()
            Text("单次时长　$old${contents.assistMinutes} 分钟")
        }
        if (templates.isNotEmpty()) {
            SettingsSectionHeader("模板与片段 · ${templates.size} 项")
            Text(
                if (incoming) "同名项目已自动改名。保存到提示词库后，需手动应用到 Bot。" else "文件为明文，请检查模板里是否有私人内容。",
                color = scheme.onSurfaceVariant,
            )
            var selected by remember(templates) { mutableIntStateOf(-1) }
            templates.forEachIndexed { index, item ->
                ProfileSettingsRow(
                    title = item.name,
                    value = if (selected == index) "收起正文" else "查看正文",
                    showChevron = false,
                ) { selected = if (selected == index) -1 else index }
                if (selected == index) {
                    Column {
                        for (block in item.blocks) {
                            if (block.title.isNotBlank()) Text(block.title, color = scheme.primary)
                            Text(block.body)
                            Spacer(Modifier.height(12.dp))
                        }
                    }
                }
            }
        }
        Text(
            "不迁移登录信息、聊天记录、Bot 绑定、审批、语音服务、本机音色和设备授权。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}
