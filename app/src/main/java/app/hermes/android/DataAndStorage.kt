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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Resume an approved export after the system picker recreates the activity without saving private text. */
internal fun exportProof(
    owner: String,
    contents: String,
) = phoneTextDigest("${owner.length}:$owner$contents")

// Login counters restart when a new workspace is created. Rotation retains the DashboardAccount,
// while a new login or process must never inherit a picker result from the previous one.
internal class SettingsFileGrant(
    owner: String,
    login: Any,
    pageAuth: Int,
    gatewayAuth: Long,
) {
    private companion object {
        val sessions = WeakHashMap<Any, UUID>()
    }

    private val session = synchronized(sessions) { sessions.getOrPut(login) { UUID.randomUUID() } }
    val scope = phoneTextDigest("$session:$pageAuth:$gatewayAuth:$owner")
    val read = "read:$scope"
    val write = "write:$scope"

    fun mayReportTo(visible: SettingsFileGrant): Boolean = visible.scope == scope
}

internal class StorageAccess(
    val owner: String,
    val personal: PersonalSettingsStore,
    val search: LocalSessionSearch,
    val workbench: WorkspaceReadStores,
    val temporary: TemporaryFiles,
    val photos: SentPhotoStore? = null,
    val grant: SettingsFileGrant = SettingsFileGrant(owner, personal, 0, 0L),
    val legacyRecords: LegacyRecordsCleaner? = null,
    val current: () -> Boolean,
)

internal fun ContentResolver.readSettingsDocument(uri: Uri): String {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    return readReviewedSettings({}) { openInputStream(uri) }
}

internal fun readReviewedSettings(
    checkCurrent: () -> Unit,
    open: () -> InputStream?,
): String {
    val data = ByteArrayOutputStream()
    checkCurrent()
    requireNotNull(open()).use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            checkCurrent()
            val size = input.read(buffer)
            if (size < 0) break
            require(size > 0 && data.size() + size <= MAX_PORTABLE_SETTINGS_BYTES)
            data.write(buffer, 0, size)
        }
    }
    checkCurrent()
    return data.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

internal fun ContentResolver.writeSettingsDocument(
    uri: Uri,
    text: String,
) {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val bytes = settingsDocumentBytes(text)
    requireNotNull(openOutputStream(uri, "wt")).use { it.write(bytes) }
}

private fun settingsDocumentBytes(text: String): ByteArray =
    text.encodeToByteArray().also { require(it.size in 1..MAX_PORTABLE_SETTINGS_BYTES) }

internal enum class SettingsExportResult(
    val warning: String?,
) {
    Saved(null),
    Changed("个人配置已变化，请重新确认"),
    Unconfirmed("未确认保存。所选文件可能已清空或只写入了一部分，请检查文件后再导出。"),
}

/** The provider may block during open, any write or close. Opening in wt mode may already truncate the file. */
internal suspend fun writeReviewedSettings(
    current: () -> Boolean,
    confirmed: () -> String?,
    open: () -> OutputStream?,
): SettingsExportResult {
    val context = currentCoroutineContext()

    fun authorized(): Boolean {
        context.ensureActive()
        return current().also { context.ensureActive() }
    }

    if (!authorized()) return SettingsExportResult.Changed
    val text = confirmed() ?: return SettingsExportResult.Changed
    val bytes = settingsDocumentBytes(text)
    if (!authorized()) return SettingsExportResult.Changed
    try {
        val stream = open() ?: return SettingsExportResult.Unconfirmed
        stream.use {
            if (!authorized() || confirmed() != text) return SettingsExportResult.Unconfirmed
            var offset = 0
            while (offset < bytes.size) {
                val count = minOf(DEFAULT_BUFFER_SIZE, bytes.size - offset)
                if (!authorized()) return SettingsExportResult.Unconfirmed
                it.write(bytes, offset, count)
                offset += count
            }
        }
    } catch (stop: CancellationException) {
        throw stop
    } catch (_: Exception) {
        context.ensureActive()
        return SettingsExportResult.Unconfirmed
    }
    return if (authorized()) SettingsExportResult.Saved else SettingsExportResult.Unconfirmed
}

private class OfflineSummary(
    val chat: OfflineContent?,
    val workspaceRows: Int?,
    val temporary: TemporaryReview,
    val photos: PhotoReview?,
    val legacyRecords: LegacyRecordsReview?,
) {
    fun count(part: OfflinePart): Int? =
        when (part) {
            OfflinePart.Transcripts -> chat?.previews
            OfflinePart.Search -> chat?.bodies
            OfflinePart.Workspace -> workspaceRows
            OfflinePart.Photos -> photos?.count
        }
}

internal suspend fun clearOfflinePart(
    part: OfflinePart,
    chat: OfflineContent?,
    workspaceRows: Int?,
    photos: PhotoReview?,
    search: LocalSessionSearch,
    workbench: WorkspaceReadStores,
    photoStore: SentPhotoStore?,
    current: () -> Boolean,
): Boolean {
    if (!current()) return false
    return when (part) {
        OfflinePart.Photos -> photoStore?.clear(requireNotNull(photos), current = current) == true
        OfflinePart.Workspace -> {
            val caches = workbench.savedPreviews()
            caches.sumOf { it.offlineCount() } == workspaceRows &&
                caches.all { it.clearOffline(current = current) }
        }
        else -> search.removeOffline(requireNotNull(chat), part, current = current)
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

internal enum class SettingsImportStatus(
    val notice: String,
    val tone: HermesBadgeTone = HermesBadgeTone.Warning,
) {
    Applying("正在导入个人配置…", HermesBadgeTone.Waiting),
    Applied("个人配置已导入。", HermesBadgeTone.Success),
    RefreshFailed("个人配置已保存，但界面未完整刷新。请重新打开应用，无需再次导入。"),
    Failed("设置已变化或保存失败。请先核对当前配置，避免重复导入。"),
    Unconfirmed("未能确认个人配置是否已保存。请先核对当前配置，避免重复导入。"),
}

/** Only an unconfirmed document may be previewed again after recreation. Never retain the store or review. */
internal class SettingsImportSession {
    var source by mutableStateOf<String?>(null)
    var status by mutableStateOf<SettingsImportStatus?>(null)
        private set

    fun clearNotice() {
        if (status != SettingsImportStatus.Applying) status = null
    }

    // Called on Main. Consume the preview before dispatching any work, even if the next frame rotates.
    suspend fun submit(
        commit: (checkActive: () -> Unit) -> (() -> Unit)?,
        onPublished: () -> Unit,
    ) {
        if (source == null || status == SettingsImportStatus.Applying) return
        source = null
        status = SettingsImportStatus.Applying
        var publish: (() -> Unit)? = null
        var result = SettingsImportStatus.Unconfirmed
        try {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                publish = commit { job.ensureActive() }
                if (publish == null) result = SettingsImportStatus.Failed
            }
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
            result = SettingsImportStatus.Unconfirmed
        } finally {
            // Prompt cancellation may discard the dispatcher return value after a successful disk write.
            // Publish synchronously on the calling Main thread even when the old composition was disposed.
            publish?.let { apply ->
                result =
                    try {
                        apply()
                        onPublished()
                        SettingsImportStatus.Applied
                    } catch (_: Exception) {
                        SettingsImportStatus.RefreshFailed
                    }
            }
            status = result
        }
    }
}

internal const val STORAGE_USAGE_PAGE = "storage-usage"
internal const val STORAGE_LEGACY_PAGE = "storage-legacy"

internal enum class StorageSection {
    STORAGE_USAGE,
    LEGACY_RECORDS,
}

private const val LEGACY_RECORDS_SCOPE_NOTE =
    "仅清理当前账号中已不再使用的本机旧记录。聊天、当前草稿、待发消息、归档和服务器记录都会保留。"

internal fun formatLegacyRecordsSizeSummary(
    itemCount: Int,
    fileBytes: Long,
    logicalBytes: Long,
    formatFileSize: (Long) -> String,
): String =
    when {
        fileBytes > 0L -> "$itemCount 项 · 约 ${formatFileSize(fileBytes)}"
        logicalBytes > 0L -> "$itemCount 条 · 数据约 $logicalBytes 字节"
        else -> "$itemCount 项"
    }

@Composable
private fun LegacyRecordsRows(
    review: LegacyRecordsReview?,
    enabled: Boolean,
    reload: () -> Unit,
    onRequestClean: (LegacyRecordsReview) -> Unit,
    resultNotice: String? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    Column(modifier = modifier.fillMaxWidth()) {
        SettingsSectionHeader("升级遗留旧记录")
        if (review == null || review.incomplete) {
            TextButton(onClick = reload, enabled = enabled) { Text("部分旧记录无法统计，重新计算") }
        }
        if (review != null && review.hasItems) {
            SettingsSegmentedGroup {
                review.groups.forEachIndexed { index, group ->
                    val valueText =
                        formatLegacyRecordsSizeSummary(
                            itemCount = group.itemCount,
                            fileBytes = group.fileBytes,
                            logicalBytes = group.logicalBytes,
                            formatFileSize = { Formatter.formatShortFileSize(context, it) },
                        )
                    ProfileSettingsRow(
                        title = group.category.label,
                        value = valueText,
                        enabled = enabled,
                        index = index,
                        count = review.groups.size,
                        showChevron = false,
                        onClick = null,
                    )
                }
            }
            Text(
                LEGACY_RECORDS_SCOPE_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HermesButton(
                text = "清理旧记录",
                onClick = { onRequestClean(review) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().testTag("legacy-records-clean-button"),
            )
        } else if (review != null && !review.incomplete) {
            Text(
                "暂无可清理的旧记录",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("legacy-records-empty"),
            )
            HermesButton(
                text = "清理旧记录",
                onClick = {},
                enabled = false,
                modifier = Modifier.fillMaxWidth().testTag("legacy-records-clean-button"),
            )
        }
        resultNotice?.let { notice ->
            Spacer(Modifier.height(8.dp))
            SettingsNoticeCard(
                text = notice,
                tone = HermesBadgeTone.Warning,
                modifier = Modifier.testTag("legacy-records-result"),
            )
        }
    }
}

internal fun formatLegacyRecordsPreviewText(
    groups: List<LegacyRecordGroup>,
    formatFileSize: (Long) -> String,
): String =
    buildString {
        appendLine("将清理当前账号以下已不再使用的本机旧记录：")
        for (group in groups) {
            append("• ")
            append(group.category.label)
            append("：")
            append(group.itemCount)
            when {
                group.fileBytes > 0L -> {
                    append(" 项（约 ")
                    append(formatFileSize(group.fileBytes))
                    appendLine("）")
                }
                group.logicalBytes > 0L -> {
                    append(" 条（数据约 ")
                    append(group.logicalBytes)
                    appendLine(" 字节）")
                }
                else -> appendLine(" 项")
            }
        }
        appendLine("以上大小仅统计所选条目或文件本身，不承诺系统等量释放可用空间。")
        val includesCopies = groups.any { it.category == LegacyRecordCategory.DamagedDraftCopies }
        if (includesCopies) {
            appendLine("损坏的草稿副本可能仍有文字和附件记录。清理后，这些副本无法找回。")
        }
        val drafts = if (includesCopies) "当前草稿" else "草稿"
        append(
            "不会删除正常聊天、旧版会话、$drafts、待发消息、只读归档、" +
                "登录账号、其他账号或助手数据，也不会影响服务器记录。",
        )
    }

private fun formatLegacyRecordsPreview(
    context: android.content.Context,
    review: LegacyRecordsReview,
): String = formatLegacyRecordsPreviewText(review.groups) { Formatter.formatShortFileSize(context, it) }

@Composable
internal fun DataAndStorage(
    access: StorageAccess,
    initialSection: StorageSection? = null,
    onBack: () -> Unit,
) {
    key(access.grant.scope) { StorageContent(access, initialSection, onBack) }
}

@Composable
private fun StorageContent(
    access: StorageAccess,
    initialSection: StorageSection? = null,
    onBack: () -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    val latestAccess by rememberUpdatedState(access)
    var report by remember { mutableStateOf<String?>(null) }
    var legacyReport by remember(access) { mutableStateOf<String?>(null) }
    val usageBringIntoView = remember { BringIntoViewRequester() }
    val legacyBringIntoView = remember { BringIntoViewRequester() }
    val importing = retain(access.grant.scope) { SettingsImportSession() }
    var working by remember { mutableStateOf(false) }
    val busy = working || importing.status == SettingsImportStatus.Applying
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (!busy && exporting == access.grant.write) {
            exporting = null
            report = SettingsExportResult.Unconfirmed.warning
        }
    }
    var deleting by remember(access) { mutableStateOf<OfflinePart?>(null) }
    var confirmingLegacyCleanup by remember(access) { mutableStateOf<LegacyRecordsReview?>(null) }
    var summary by remember(access) { mutableStateOf<OfflineSummary?>(null) }
    var revision by remember(access) { mutableIntStateOf(0) }
    var choices by rememberSaveable(access.owner) { mutableStateOf<List<String>?>(null) }
    var review by remember(access) { mutableStateOf<ImportReview?>(null) }
    var inspecting by remember(access) { mutableStateOf<PersonalSettings?>(null) }
    var fileOwner by rememberSaveable(access.grant.scope) { mutableStateOf<String?>(null) }
    var inspectedProof by rememberSaveable(access.grant.scope) { mutableStateOf<String?>(null) }
    var checking by remember(access) { mutableStateOf(false) }
    val scroll = androidx.compose.foundation.rememberScrollState()
    LaunchedEffect(importing.status) {
        if (importing.status != null) scroll.scrollTo(0)
    }

    fun execute(
        error: String,
        run: suspend () -> Unit,
    ) {
        if (working || importing.status == SettingsImportStatus.Applying || !access.current()) return
        importing.clearNotice()
        working = true
        report = null
        scope.launch {
            try {
                run()
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                if (access.current()) report = error
            } finally {
                working = false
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
                            try {
                                access.workbench.savedPreviews().sumOf { it.offlineCount() }
                            } catch (stop: CancellationException) {
                                throw stop
                            } catch (_: Exception) {
                                null
                            }
                        }
                    val local =
                        async(Dispatchers.IO) {
                            try {
                                access.temporary.inspect()
                            } catch (stop: CancellationException) {
                                throw stop
                            } catch (_: Exception) {
                                TemporaryReview(emptyList(), incomplete = true)
                            }
                        }
                    val photos =
                        async(Dispatchers.IO) {
                            try {
                                access.photos?.review()
                            } catch (stop: CancellationException) {
                                throw stop
                            } catch (_: Exception) {
                                null
                            }
                        }
                    val legacy =
                        async(Dispatchers.IO) {
                            try {
                                access.legacyRecords?.inspect()
                            } catch (stop: CancellationException) {
                                throw stop
                            } catch (_: Exception) {
                                LegacyRecordsReview.incompleteReview()
                            }
                        }
                    OfflineSummary(chat.await(), count.await(), local.await(), photos.await(), legacy.await())
                }
            if (access.current()) summary = next
        } finally {
            checking = false
        }
    }

    // Only re-open the review if its local inputs still match the exact version the reader saw.
    LaunchedEffect(access) {
        val source = importing.source
        if (source != null && review == null && access.current()) {
            execute("请重新选择要导入的配置") {
                val restored = withContext(Dispatchers.IO) { access.personal.preview(source) }
                if (latestAccess === access && access.current() && source == importing.source) review = restored
            }
            return@LaunchedEffect
        }
        val proof = inspectedProof ?: return@LaunchedEffect
        if (inspecting != null || !access.current()) return@LaunchedEffect
        val restored =
            withContext(Dispatchers.IO) {
                try {
                    access.personal.snapshot().takeIf { exportProof(access.grant.scope, it.export()) == proof }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (_: Exception) {
                    null
                }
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
            if (fileOwner != access.grant.read) return@rememberLauncherForActivityResult
            fileOwner = null
            if (uri != null) {
                execute("无法读取个人配置，请检查文件类型、版本和内容。") {
                    val (source, parsed) =
                        withContext(Dispatchers.IO) {
                            val job = currentCoroutineContext()
                            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                            val raw =
                                readReviewedSettings(
                                    checkCurrent = {
                                        job.ensureActive()
                                        check(latestAccess === access && access.current())
                                    },
                                    open = { resolver.openInputStream(uri) },
                                )
                            raw to access.personal.preview(raw)
                        }
                    if (latestAccess === access && access.current()) {
                        importing.source = source
                        review = parsed
                    }
                }
            }
        }

    val write =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (fileOwner != access.grant.write) return@rememberLauncherForActivityResult
            val proof = inspectedProof
            fileOwner = null
            if (uri != null && proof != null) {
                if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
                    report = "无法导出到所选位置，请重新选择。"
                    return@rememberLauncherForActivityResult
                }
                execute("未确认保存，请重新检查所选文件。") {
                    val streamOpened = AtomicBoolean(false)
                    exporting = access.grant.write
                    val result =
                        try {
                            withContext(Dispatchers.IO) {
                                writeReviewedSettings(
                                    current = { latestAccess === access && access.current() },
                                    confirmed = { access.personal.confirmedExport(access.grant.scope, proof) },
                                    open = {
                                        streamOpened.set(true)
                                        resolver.openOutputStream(uri, "wt")
                                    },
                                )
                            }
                        } catch (stop: CancellationException) {
                            throw stop
                        } catch (err: Exception) {
                            if (!streamOpened.get()) exporting = null
                            throw err
                        }
                    val visible = latestAccess
                    if (access.grant.mayReportTo(visible.grant) && visible.current()) {
                        exporting = null
                        inspecting = null
                        inspectedProof = null
                        report = result.warning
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
                importing.source = null
                inspecting = null
                inspectedProof = null
                report = null
            },
            onConfirm = {
                if (busy || fileOwner != null || !access.current()) return@PersonalSettingsReview
                if (preview != null) {
                    if (latestAccess !== access || review !== preview) return@PersonalSettingsReview
                    execute("无法确认导入结果，请先核对当前配置。") {
                        if (latestAccess !== access || !access.current() || review !== preview) return@execute
                        review = null
                        importing.submit(
                            commit = { checkActive ->
                                access.personal.applyDeferred(preview) {
                                    checkActive()
                                    latestAccess === access && access.current()
                                }
                            },
                            onPublished = {
                                if (access.current() && preview.before.speech != preview.after.speech) {
                                    ListeningVoiceSettings.reloadPortable(context, access.owner)
                                }
                            },
                        )
                    }
                } else {
                    fileOwner = access.grant.write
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
        onRefresh = { if (!busy && !checking && deleting == null && confirmingLegacyCleanup == null) revision++ },
    ) {
        importing.status?.let { SettingsNoticeCard(it.notice, tone = it.tone) }
        report?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
        val snapshot = summary
        if (snapshot == null) {
            HermesShimmerList(count = 4, lines = 2)
        } else if (busy) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth().height(6.dp))
        }
        if (snapshot != null) {
            LaunchedEffect(initialSection, snapshot) {
                when (initialSection) {
                    StorageSection.STORAGE_USAGE -> usageBringIntoView.bringIntoView()
                    StorageSection.LEGACY_RECORDS -> legacyBringIntoView.bringIntoView()
                    null -> Unit
                }
            }
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .bringIntoViewRequester(usageBringIntoView)
                        .testTag("storage-section-usage"),
            ) {
                SettingsSectionHeader("存储空间占用")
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
                if (access.legacyRecords != null) {
                    LegacyRecordsRows(
                        review = snapshot.legacyRecords,
                        enabled = !busy && !checking,
                        reload = { revision++ },
                        onRequestClean = { confirmingLegacyCleanup = it },
                        resultNotice = legacyReport,
                        modifier =
                            Modifier
                                .bringIntoViewRequester(legacyBringIntoView)
                                .testTag("storage-section-legacy"),
                    )
                }
            }
        }
        SettingsSectionHeader("个人配置")
        SettingsSegmentedGroup {
            ProfileSettingsRow("导出个人配置", enabled = !busy, index = 0, count = 2) {
                execute("无法读取当前模板，请先检查提示词库。") {
                    val (content, proof) =
                        withContext(Dispatchers.IO) {
                            val snapshot = access.personal.snapshot()
                            snapshot to exportProof(access.grant.scope, snapshot.export())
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
                importing.clearNotice()
                fileOwner = access.grant.read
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
                            clearOfflinePart(
                                part = part,
                                chat = snapshot.chat,
                                workspaceRows = snapshot.workspaceRows,
                                photos = snapshot.photos,
                                search = access.search,
                                workbench = access.workbench,
                                photoStore = access.photos,
                                current = access.current,
                            )
                        }
                    if (access.current()) {
                        report = if (done) null else "部分记录未清理，请重试。"
                        revision++
                    }
                }
            },
        )
    }

    confirmingLegacyCleanup?.let { reviewed ->
        val cleaner = access.legacyRecords ?: return@let
        SettingsConfirmDialog(
            title = "清理旧记录？",
            impact = formatLegacyRecordsPreview(context, reviewed),
            confirmLabel = "确认清理",
            destructive = true,
            onDismiss = { confirmingLegacyCleanup = null },
            onConfirm = {
                confirmingLegacyCleanup = null
                execute("清理未完成，请重新检查。") {
                    val result =
                        try {
                            withContext(Dispatchers.IO) {
                                cleaner.clean(reviewed, access.current)
                            }
                        } finally {
                            if (access.current()) revision++
                        }
                    if (access.current()) {
                        val removedDetail =
                            when {
                                result.removedFileBytes > 0L && result.removedLogicalBytes > 0L ->
                                    "（文件约 ${Formatter.formatShortFileSize(context, result.removedFileBytes)}，" +
                                        "数据约 ${result.removedLogicalBytes} 字节；实际可用空间以系统为准）"
                                result.removedFileBytes > 0L ->
                                    "（文件约 ${Formatter.formatShortFileSize(context, result.removedFileBytes)}；" +
                                        "实际可用空间以系统为准）"
                                result.removedLogicalBytes > 0L ->
                                    "（数据约 ${result.removedLogicalBytes} 字节）"
                                else -> ""
                            }
                        legacyReport =
                            when {
                                result.removedItems == 0 &&
                                    result.protectedOrChangedItems == 0 &&
                                    result.failedItems == 0 ->
                                    "暂无可清理的旧记录"
                                else ->
                                    buildList {
                                        if (result.removedItems > 0) add("已清理 ${result.removedItems} 项旧记录$removedDetail")
                                        if (result.protectedOrChangedItems > 0) {
                                            add("保留 ${result.protectedOrChangedItems} 项（已变化或受保护）")
                                        }
                                        if (result.failedItems > 0) add("${result.failedItems} 项删除失败，请重试")
                                    }.joinToString("；") + "。"
                            }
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
            val message = if (review.skipped == 0) "与当前配置相同" else "没有可应用的更改"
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
                    val old = before?.transcript?.let { "${stringResource(it.labelKey)} → " }.orEmpty()
                    Text("执行详情　$old${stringResource(contents.transcript.labelKey)}")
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
        if (!incoming) {
            Text(
                "开始保存后若中断，所选文件可能变空或不完整。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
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
