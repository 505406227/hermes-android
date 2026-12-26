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
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Resume an approved export after the system picker recreates the activity without saving private text. */
internal fun exportProof(
    owner: String,
    contents: String,
) = phoneTextDigest("${owner.length}:$owner$contents")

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

internal fun TemporaryReview.selectedAreas(choices: List<String>?): Set<TemporaryArea> =
    groups.map { it.area }.filter { choices == null || it.name in choices }.toSet()

@Composable
private fun TemporaryFileRows(
    review: TemporaryReview,
    choices: List<String>?,
    choose: (List<String>) -> Unit,
    enabled: Boolean,
    reload: () -> Unit,
    remove: (Set<TemporaryArea>) -> Unit,
) {
    val context = LocalContext.current
    SettingsSectionHeader("临时文件")
    if (review.incomplete) {
        TextButton(onClick = reload, enabled = enabled) { Text("部分文件无法统计，重新计算") }
    }
    if (review.groups.isEmpty()) {
        if (!review.incomplete) Text("暂无可清理文件", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val selected = review.selectedAreas(choices)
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
            ) {
                val changed = if (checked) selected - group.area else selected + group.area
                choose(changed.map { it.name })
            }
        }
    }
    Text(
        "仅清理一天未使用的临时副本。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    HermesButton(
        text = "清理 ${Formatter.formatShortFileSize(context, bytes)}",
        onClick = { remove(selected) },
        enabled = enabled && bytes > 0,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun DataAndStorage(
    access: StorageAccess,
    onBack: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var report by remember(access) { mutableStateOf<String?>(null) }
    var busy by remember(access) { mutableStateOf(false) }
    var deleting by remember(access) { mutableStateOf<OfflinePart?>(null) }
    var summary by remember(access) { mutableStateOf<OfflineSummary?>(null) }
    var revision by remember(access) { mutableIntStateOf(0) }
    var choices by rememberSaveable(access.owner) { mutableStateOf<List<String>?>(null) }
    // Keep only the user-selected document in memory on rotation. Rebuild its review against the new store.
    var importSource by retain(access.owner) { mutableStateOf<String?>(null) }
    var review by remember(access) { mutableStateOf<ImportReview?>(null) }
    var inspecting by remember(access) { mutableStateOf<PersonalSettings?>(null) }
    val ownerProof = remember(access.owner) { phoneTextDigest(access.owner) }
    var fileOwner by rememberSaveable(ownerProof) { mutableStateOf<String?>(null) }
    var inspectedProof by rememberSaveable(access.owner) { mutableStateOf<String?>(null) }
    var checking by remember(access) { mutableStateOf(false) }
    val scroll = androidx.compose.foundation.rememberScrollState()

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
        if (!access.current()) return@LaunchedEffect
        checking = true
        try {
            val next =
                coroutineScope {
                    val chat = async { access.search.offlineContent() }
                    val count =
                        async(Dispatchers.IO) {
                            runCatching { access.workbench.savedPreviews().sumOf { it.offlineCount() } }.getOrNull()
                        }
                    val local =
                        async(Dispatchers.IO) {
                            runCatching { access.temporary.inspect() }.getOrElse { TemporaryReview(emptyList(), incomplete = true) }
                        }
                    val photos = async(Dispatchers.IO) { runCatching { access.photos?.review() }.getOrNull() }
                    OfflineSummary(chat.await(), count.await(), local.await(), photos.await())
                }
            if (access.current()) summary = next
        } finally {
            checking = false
        }
    }

    // Only re-open the review if its local inputs still match the exact version the reader saw.
    LaunchedEffect(access) {
        val source = importSource
        if (source != null && review == null && access.current()) {
            execute("请重新选择要导入的配置") {
                val restored = withContext(Dispatchers.IO) { access.personal.preview(source) }
                if (access.current() && source == importSource) review = restored
            }
            return@LaunchedEffect
        }
        val proof = inspectedProof ?: return@LaunchedEffect
        if (inspecting != null || !access.current()) return@LaunchedEffect
        val restored =
            withContext(Dispatchers.IO) {
                runCatching { access.personal.snapshot().takeIf { exportProof(access.owner, it.export()) == proof } }.getOrNull()
            }
        if (access.current() && inspectedProof == proof) {
            inspecting = restored
            if (restored == null) {
                inspectedProof = null
                report = "个人配置已变化，请重新确认"
            }
        }
    }

    val read =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val authorized = fileOwner == ownerProof
            fileOwner = null
            if (authorized && uri != null) {
                execute("无法读取个人配置，请检查文件类型、版本和内容。") {
                    val (source, parsed) =
                        withContext(Dispatchers.IO) {
                            val raw = resolver.readSettingsDocument(uri)
                            raw to access.personal.preview(raw)
                        }
                    if (access.current()) {
                        importSource = source
                        review = parsed
                    }
                }
            }
        }

    val write =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            val authorized = fileOwner == ownerProof
            val proof = inspectedProof
            fileOwner = null
            if (authorized && uri != null && proof != null) {
                execute("未确认保存，请重新检查所选文件。") {
                    val saved =
                        withContext(Dispatchers.IO) {
                            val text = access.personal.confirmedExport(access.owner, proof)
                            currentCoroutineContext().ensureActive()
                            if (text != null && access.current()) {
                                resolver.writeSettingsDocument(uri, text)
                                true
                            } else {
                                false
                            }
                        }
                    if (access.current()) {
                        inspecting = null
                        inspectedProof = null
                        if (!saved) report = "个人配置已变化，请重新确认"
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
            busy = busy || fileOwner != null,
            report = report,
            onBack = {
                if (busy) return@PersonalSettingsReview
                review = null
                importSource = null
                inspecting = null
                inspectedProof = null
                report = null
            },
            onConfirm = {
                if (busy || fileOwner != null || !access.current()) return@PersonalSettingsReview
                if (preview != null) {
                    execute("无法应用配置，请重新检查。") {
                        val done =
                            withContext(Dispatchers.IO) {
                                val job = currentCoroutineContext()
                                val publish =
                                    access.personal.applyDeferred(preview) {
                                        job.ensureActive()
                                        access.current()
                                    }
                                val saved = publish != null
                                if (saved) {
                                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                                        publish.invoke()
                                        if (access.current()) {
                                            if (preview.before.speech != preview.after.speech) {
                                                ListeningVoiceSettings.reloadPortable(context, access.owner)
                                            }
                                        }
                                    }
                                }
                                saved
                            }
                        if (access.current()) {
                            review = null
                            importSource = null
                            report = if (done) null else "设置已变化或未保存，请重新检查。"
                        }
                    }
                } else {
                    fileOwner = ownerProof
                    runCatching { write.launch("hermes-mobile-preferences.json") }
                        .onFailure {
                            fileOwner = null
                            report = "无法打开系统文件选择器"
                        }
                }
            },
        )
        return
    }
    ProfileSettingsLayout(
        "数据与存储",
        onBack,
        backEnabled = !busy,
        scrollState = scroll,
        refreshing = checking && summary != null,
        onRefresh = { if (!busy && !checking && deleting == null) revision++ },
    ) {
        report?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        val snapshot = summary
        if (snapshot == null) {
            HermesShimmerList(count = 4, lines = 2)
        } else if (busy) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        }
        if (snapshot != null) {
            TemporaryFileRows(snapshot.temporary, choices, { choices = it }, !busy && !checking, { revision++ }) { selected ->
                val reviewed = snapshot.temporary
                execute("无法确认清理结果，请重新计算。") {
                    val result =
                        withContext(Dispatchers.IO) {
                            access.temporary.remove(reviewed, selected, access.current)
                        }
                    if (access.current()) {
                        if (result.skipped > 0) report = "有 ${result.skipped} 项未清理"
                        revision++
                    }
                }
            }
            SettingsSectionHeader("离线内容")
            val rows = OfflinePart.entries.filter { (snapshot.count(it) ?: 0) > 0 }
            if (rows.isNotEmpty()) {
                SettingsSegmentedGroup {
                    rows.forEachIndexed { index, area ->
                        ProfileSettingsRow(
                            title = area.label,
                            value = "${snapshot.count(area)} 条",
                            index = index,
                            count = rows.size,
                            enabled = !busy && !checking,
                        ) { deleting = area }
                    }
                }
            } else if (snapshot.chat != null && snapshot.workspaceRows != null && (access.photos == null || snapshot.photos != null)) {
                Text("暂无可清理的离线记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (snapshot.chat == null || snapshot.workspaceRows == null || (access.photos != null && snapshot.photos == null)) {
                TextButton(onClick = { revision++ }, enabled = !busy && !checking) { Text("重新统计离线内容") }
            }
        }
        SettingsSectionHeader("个人配置")
        SettingsSegmentedGroup {
            ProfileSettingsRow("导出个人配置", enabled = !busy, index = 0, count = 2) {
                execute("无法读取当前模板，请先检查提示词库。") {
                    val (content, proof) =
                        withContext(Dispatchers.IO) {
                            val snapshot = access.personal.snapshot()
                            snapshot to exportProof(access.owner, snapshot.export())
                        }
                    if (access.current()) {
                        inspectedProof = proof
                        inspecting = content
                    }
                }
            }
            ProfileSettingsRow("导入个人配置", enabled = !busy, index = 1, count = 2) {
                report = null
                if (!access.current()) return@ProfileSettingsRow
                fileOwner = ownerProof
                runCatching { read.launch(arrayOf("application/json", "text/plain")) }.onFailure {
                    fileOwner = null
                    report = "无法打开系统文件选择器"
                }
            }
        }
    }

    deleting?.let { part ->
        val snapshot = summary ?: return@let
        SettingsConfirmDialog(
            title = "清理${part.label}？",
            impact = part.description,
            confirmLabel = "确认清理",
            destructive = true,
            onDismiss = { deleting = null },
            onConfirm = {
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
                        report = if (done) null else "部分记录未清理，请重试。"
                        revision++
                    }
                }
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
    SelfAppControlGuard.ProtectScreen()
    val before = review?.before
    val incoming = review != null
    val templates = review?.added ?: contents.templates
    val same = before == contents
    val scheme = MaterialTheme.colorScheme
    ProfileSettingsLayout(
        title = if (incoming) "检查导入内容" else "检查导出内容",
        onBack = onBack,
        backEnabled = !busy,
    ) {
        if (same) {
            val message = if (review?.skipped == 0) "与当前配置相同" else "没有可应用的更改"
            SettingsNoticeCard(message, tone = HermesBadgeTone.Neutral)
        }
        if (busy) HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        if (review != null && review.skipped > 0) {
            val reason = review.appearanceRejectedReason?.let { "外观保持不变。$it" }.orEmpty()
            SettingsNoticeCard("跳过 ${review.skipped} 项。$reason", tone = HermesBadgeTone.Warning)
        }
        if (review?.imageMissing == true) {
            SettingsNoticeCard("文件未附带壁纸原图，导入的外观使用纯色背景。", tone = HermesBadgeTone.Warning)
        }
        if (before == null || before.appearance != contents.appearance) {
            val now = contents.appearance
            SettingsControlSection("本机外观 · 所有账号") {
                before?.appearance?.let { Text("当前　${it.summary()} · ${it.readingSummary()}") }
                Text("${now.summary()} · ${now.readingSummary()}")
                if (before == null && now.wallpaperKind == HermesWallpaperKind.Photo) Text("个人配置不含壁纸原图。")
            }
        }
        if (before == null || before.runningInput != contents.runningInput || before.transcript != contents.transcript) {
            SettingsControlSection("当前账号的会话") {
                if (before?.runningInput != contents.runningInput) {
                    val old = before?.runningInput?.let { "${it.label} → " }.orEmpty()
                    Text("任务执行时发送消息　$old${contents.runningInput.label}")
                }
                if (before?.transcript != contents.transcript) {
                    val old = before?.transcript?.let { "${it.label} → " }.orEmpty()
                    Text("执行详情　$old${contents.transcript.label}")
                }
            }
        }
        if (contents.speech != null && before?.speech != contents.speech) {
            SettingsControlSection("朗读 · 当前账号默认设置") {
                val old = before?.speech?.let { "${it.summary} → " }.orEmpty()
                Text(old + contents.speech.summary)
            }
            if (incoming && !contents.speech.skipCode && before?.speech?.skipCode == true) {
                SettingsNoticeCard("以后朗读时将包含代码块。使用联网语音时，代码也会发给语音服务。", tone = HermesBadgeTone.Warning)
            }
        }
        if (templates.isNotEmpty()) {
            SettingsSectionHeader("模板与片段 · ${templates.size} 项")
            if (incoming) {
                Text("只添加到当前账号的提示词库。需要时可自行应用到助手。", color = scheme.onSurfaceVariant)
            } else {
                SettingsNoticeCard("文件为明文，请检查模板里是否有私人内容。", tone = HermesBadgeTone.Warning)
            }
            var selected by remember(contents, review) { mutableIntStateOf(-1) }
            SettingsSegmentedGroup {
                templates.forEachIndexed { index, item ->
                    ProfileSettingsRow(
                        title = item.name,
                        value = if (selected == index) "收起正文" else "查看正文",
                        index = index,
                        count = templates.size,
                        modifier = Modifier.testTag("settings-template-$index"),
                        showChevron = false,
                    ) { selected = if (selected == index) -1 else index }
                    if (selected == index) {
                        Column {
                            for (block in item.blocks) {
                                if (block.title.isNotBlank()) Text(block.title, color = scheme.primary)
                                if (!item.snippet) {
                                    Text(if (block.enabled) block.phase.label else "已停用 · ${block.phase.label}")
                                    if (block.group.isNotBlank()) Text("分组　${block.group}")
                                    if (block.conditions.isNotEmpty()) {
                                        val join = if (block.any) " 或 " else " 且 "
                                        Text(block.conditions.joinToString(join) { it.label })
                                    }
                                }
                                Text(block.body)
                                Spacer(Modifier.height(12.dp))
                            }
                        }
                    }
                }
            }
        }
        Text(
            "不含登录信息、聊天记录、权限、Bot 绑定和语音服务。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        if (report != null) SettingsNoticeCard(report, tone = HermesBadgeTone.Warning)
        HermesButton(
            text = if (incoming) "确认导入" else "选择保存位置",
            onClick = onConfirm,
            enabled = !busy && !same,
            modifier = Modifier.fillMaxWidth().testTag("settings-transfer-confirm"),
            maxLines = 2,
        )
    }
}
