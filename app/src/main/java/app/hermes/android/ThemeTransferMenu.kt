package app.hermes.android

import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class ThemeExport(
    val snapshot: HermesThemePackSpec,
    val includePhoto: Boolean,
)

private fun Context.exportTheme(
    uri: Uri,
    request: ThemeExport,
) {
    require(uri.scheme == "content")
    val photo =
        if (request.includePhoto) {
            requireNotNull(wallpaperImages().verified(requireNotNull(request.snapshot.wallpaperSha256)))
        } else {
            null
        }
    val bytes = writeThemePack(request.snapshot, photo)
    requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
}

internal class ThemeImport(
    val snapshot: HermesThemePackSpec,
    val packs: List<HermesThemePackSpec>,
    val pending: PendingWallpaper?,
    val imageMissing: Boolean,
    val scope: ThemeApplyScope = ThemeApplyScope.FullPack,
    val origin: ThemeOrigin = ThemeOrigin(ThemeOriginKind.LocalPack),
) {
    val config: HermesThemePackSpec get() = previewConfig(snapshot, 0)

    fun previewConfig(
        base: HermesThemePackSpec,
        index: Int = 0,
    ): HermesThemePackSpec {
        val raw = packs[index.coerceIn(0, packs.lastIndex)]
        return when (scope) {
            ThemeApplyScope.ColorOnly -> raw.colorsOn(base)
            ThemeApplyScope.FullPack -> raw
        }
    }

    fun withSelectedFirst(index: Int): ThemeImport {
        val safe = index.coerceIn(0, packs.lastIndex)
        if (safe == 0) return this
        val reordered =
            buildList(packs.size) {
                add(packs[safe])
                packs.forEachIndexed { idx, item -> if (idx != safe) add(item) }
            }
        return ThemeImport(snapshot, reordered, pending, imageMissing, scope, origin)
    }

    fun toInstalledEntries(): List<InstalledThemeEntry> = packs.map { InstalledThemeEntry(it.forInstallation(scope), scope, origin) }
}

/** Decode and strip photo metadata before the preview, without saving any choices yet. */
internal fun Context.prepareThemeImport(
    archives: List<ThemeArchive>,
    snapshot: HermesThemePackSpec,
    scope: ThemeApplyScope = ThemeApplyScope.FullPack,
    origin: ThemeOrigin = ThemeOrigin(ThemeOriginKind.LocalPack),
): ThemeImport {
    require(archives.isNotEmpty()) { "未在所选文件中找到可用主题" }
    val pending = archives.singleOrNull()?.wallpaper?.let { wallpaperImages().importPhoto(it) }
    val packs =
        archives.map { archive ->
            val pack = archive.pack
            if (pending == null) pack else pack.copy(wallpaperSha256 = pending.id)
        }
    return ThemeImport(snapshot, packs, pending, archives.first().imageMissing, scope, origin)
}

internal fun Context.prepareThemeImport(
    parsed: ParsedThemeImport,
    snapshot: HermesThemePackSpec,
): ThemeImport = prepareThemeImport(parsed.archives, snapshot, parsed.scope, parsed.origin)

private fun Context.previewTheme(
    uri: Uri,
    snapshot: HermesThemePackSpec,
): ThemeImport {
    require(uri.scheme == "content")
    val (fileName, bytes) = readDocumentBytesBounded(this, uri, VSIX_MAX_ARCHIVE_BYTES)
    return prepareThemeImport(parseLocalThemeImport(fileName, bytes), snapshot)
}

@Composable
internal fun ThemeImportDialog(
    candidate: ThemeImport,
    active: HermesThemePackSpec,
    onApply: (ThemeImport) -> Boolean,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val current by rememberUpdatedState(active)
    val applyLatest by rememberUpdatedState(onApply)
    val scope = rememberCoroutineScope()
    var busy by remember(candidate) { mutableStateOf(false) }
    var selectedIndex by remember(candidate) { mutableIntStateOf(0) }
    val previewSpec = candidate.previewConfig(current, selectedIndex)
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = { Text("导入主题包", style = MaterialTheme.typography.titleMedium, color = scheme.onSurface) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (candidate.packs.size > 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        candidate.packs.forEachIndexed { index, pack ->
                            FilterChip(
                                selected = selectedIndex == index,
                                enabled = !busy,
                                onClick = { selectedIndex = index },
                                label = { Text(pack.displayName) },
                                modifier = Modifier.testTag("theme-import-candidate-$index"),
                            )
                        }
                    }
                }
                AppearanceChatPreview(
                    appearance = previewSpec,
                    pending = candidate.pending,
                    title = previewSpec.displayName,
                    showCodeSample = true,
                )
                Text(previewSpec.summary())
                Text(previewSpec.readingSummary())
                Text(
                    "来源：${candidate.origin.label()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    if (candidate.scope == ThemeApplyScope.ColorOnly) {
                        "仅应用配色与明暗模式，保留你的字号、字体、动效与壁纸。"
                    } else {
                        "完整主题包，将同时应用其中的阅读样式与壁纸设置。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (candidate.packs.size > 1) {
                    Text(
                        "共 ${candidate.packs.size} 套候选，确认后将安装全部并应用当前预览的「${previewSpec.displayName}」。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (candidate.imageMissing) Text("包中未附壁纸，应用后将使用纯色背景。")
            }
        },
        confirmButton = {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (busy) "正在保存" else "应用",
                    enabled = !busy,
                    onClick = {
                        if (busy) return@HermesButton
                        val chosen = candidate.withSelectedFirst(selectedIndex)
                        busy = true
                        scope.launch {
                            try {
                                if (chosen.snapshot == current) {
                                    chosen.pending?.let { withContext(Dispatchers.IO) { context.wallpaperImages().save(it) } }
                                }
                                if (chosen.snapshot != current) {
                                    onNotice("当前外观已变化，请重新导入")
                                } else if (!applyLatest(chosen)) {
                                    onNotice("未能保存主题，已保留当前外观")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                onNotice("未能保存壁纸，已保留当前外观")
                            } finally {
                                busy = false
                                onDismiss()
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}

@Composable
internal fun ThemeTransferMenu(
    active: HermesThemePackSpec,
    onApply: ((HermesThemePackSpec) -> Boolean)? = null,
    onApplyImport: ((ThemeImport) -> Boolean)? = null,
    onImportFile: (() -> Unit)? = null,
    onCopyManifest: ((HermesThemePackSpec) -> Unit)? = null,
    onFeedback: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current.applicationContext
    val current by rememberUpdatedState(active)
    val feedbackLatest by rememberUpdatedState(onFeedback)
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var askExport by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf<ThemeExport?>(null) }
    var importing by remember { mutableStateOf<HermesThemePackSpec?>(null) }
    var preview by remember { mutableStateOf<ThemeImport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
    val save =
        if (hasActivityResultRegistry) {
            rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
                val request = exporting
                exporting = null
                if (uri != null && request != null) {
                    if (request.snapshot != current) {
                        val message = "当前外观已变化，请重新导出"
                        feedbackLatest?.invoke(message) ?: run { notice = message }
                    } else {
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { context.exportTheme(uri, request) }
                                val done =
                                    if (request.includePhoto) {
                                        "已导出主题包（含本机壁纸）"
                                    } else {
                                        "已导出主题包（不含图片）"
                                    }
                                feedbackLatest?.invoke(done) ?: run { notice = done }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                val message = "导出未完成，请检查壁纸和保存位置"
                                feedbackLatest?.invoke(message) ?: run { notice = message }
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
            }
        } else {
            null
        }
    val open =
        if (hasActivityResultRegistry) {
            rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                val snapshot = importing
                if (uri == null || snapshot == null) {
                    importing = null
                } else {
                    busy = true
                    scope.launch {
                        try {
                            val candidate = withContext(Dispatchers.IO) { context.previewTheme(uri, snapshot) }
                            if (current == snapshot) {
                                preview = candidate
                            } else {
                                val message = "当前外观已变化，请重新导入"
                                feedbackLatest?.invoke(message) ?: run { notice = message }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (error: Exception) {
                            val message =
                                if (error.message == HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE) {
                                    HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
                                } else {
                                    "无法读取，请重新选择主题包"
                                }
                            feedbackLatest?.invoke(message) ?: run { notice = message }
                        } finally {
                            busy = false
                            if (preview == null) importing = null
                        }
                    }
                }
            }
        } else {
            null
        }

    val exportOnly = onApply == null && onApplyImport == null && onImportFile == null && onCopyManifest == null
    if (exportOnly) {
        TextButton(onClick = { askExport = true }, enabled = !busy && exporting == null) { Text("导出主题包") }
    } else {
        Box {
            IconButton(onClick = { expanded = true }, enabled = !busy && importing == null && exporting == null) {
                AppIcon(AppIconName.More, contentDescription = "管理主题包")
            }
            ContextActionMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (onImportFile != null || onApply != null || onApplyImport != null) {
                    ContextActionItem("导入主题包或 .vsix", R.drawable.ic_download, onClick = {
                        expanded = false
                        if (onImportFile != null) {
                            onImportFile()
                        } else {
                            importing = current
                            val openLauncher = open
                            if (openLauncher == null) {
                                importing = null
                                val message = "无法打开文件选择器"
                                feedbackLatest?.invoke(message) ?: run { notice = message }
                            } else {
                                safeLaunchActivityContract(
                                    onLaunch = { openLauncher.launch(arrayOf("*/*")) },
                                    onUnavailable = {
                                        importing = null
                                        val message = "无法打开文件选择器"
                                        feedbackLatest?.invoke(message) ?: run { notice = message }
                                    },
                                )
                            }
                        }
                    })
                }
                ContextActionItem("导出主题包", R.drawable.ic_share, onClick = {
                    expanded = false
                    askExport = true
                })
                if (onCopyManifest != null) {
                    ContextActionItem("复制主题配置", simpleIcon(AppIconName.Copy), onClick = {
                        expanded = false
                        onCopyManifest(current)
                    })
                }
            }
        }
    }
    if (askExport) {
        var include by remember(active) { mutableStateOf(false) }
        SettingsConfirmDialog(
            title = "导出主题包",
            confirmLabel = "导出",
            onConfirm = {
                askExport = false
                exporting = ThemeExport(active, include)
                val saveLauncher = save
                if (saveLauncher == null) {
                    exporting = null
                    val message = "无法选择保存位置"
                    feedbackLatest?.invoke(message) ?: run { notice = message }
                } else {
                    safeLaunchActivityContract(
                        onLaunch = { saveLauncher.launch("Hermes-theme.zip") },
                        onUnavailable = {
                            exporting = null
                            val message = "无法选择保存位置"
                            feedbackLatest?.invoke(message) ?: run { notice = message }
                        },
                    )
                }
            },
            onDismiss = { askExport = false },
            body = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(active.summary())
                    Text(active.readingSummary())
                    if (active.wallpaperSha256 != null) {
                        ProfileSettingSwitch(
                            "附带本机壁纸",
                            include,
                            { include = it },
                            supporting = "包含裁剪范围以外的画面。",
                        )
                    }
                }
            },
        )
    }
    if (onApply != null || onApplyImport != null) {
        preview?.let { candidate ->
            ThemeImportDialog(
                candidate = candidate,
                active = active,
                onApply = { onApplyImport?.invoke(it) ?: onApply?.invoke(it.config) ?: false },
                onDismiss = {
                    importing = null
                    preview = null
                },
                onNotice = { message ->
                    feedbackLatest?.invoke(message) ?: run { notice = message }
                },
            )
        }
    }

    if (notice.isNotBlank()) {
        val scheme = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = { notice = "" },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            text = { Text(notice, color = scheme.onSurface) },
            confirmButton = { HermesButton("知道了", onClick = { notice = "" }) },
        )
    }
}
