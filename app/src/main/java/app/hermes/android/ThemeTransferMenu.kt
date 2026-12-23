package app.hermes.android

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
) {
    val config = packs.first()
}

/** Decode and strip photo metadata before the preview, without saving any choices yet. */
internal fun Context.prepareThemeImport(
    archives: List<ThemeArchive>,
    snapshot: HermesThemePackSpec,
): ThemeImport {
    require(archives.isNotEmpty()) { "未在所选文件中找到可用主题" }
    val pending = archives.singleOrNull()?.wallpaper?.let { wallpaperImages().importPhoto(it) }
    val packs =
        archives.map { archive ->
            val pack = archive.pack
            if (pending == null) pack else pack.copy(wallpaperSha256 = pending.id)
        }
    return ThemeImport(snapshot, packs, pending, archives.first().imageMissing)
}

private fun Context.previewTheme(
    uri: Uri,
    snapshot: HermesThemePackSpec,
): ThemeImport {
    require(uri.scheme == "content")
    val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { it.boundedBytes(MAX_THEME_BYTES) }
    return prepareThemeImport(listOf(readThemePack(bytes)), snapshot)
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
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("导入主题包") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppearanceChatPreview(candidate.config, candidate.pending)
                Text(candidate.config.summary())
                Text(candidate.config.readingSummary())
                if (candidate.packs.size > 1) Text("将安装 ${candidate.packs.size} 套主题并应用第一套。")
                if (candidate.imageMissing) Text("包中未附壁纸，应用后将使用纯色背景。")
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                if (busy) return@TextButton
                busy = true
                scope.launch {
                    try {
                        if (candidate.snapshot == current) {
                            candidate.pending?.let { withContext(Dispatchers.IO) { context.wallpaperImages().save(it) } }
                        }
                        if (candidate.snapshot != current) {
                            onNotice("当前外观已变化，请重新导入")
                        } else if (!applyLatest(candidate)) {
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
            }) { Text(if (busy) "正在保存" else "应用") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ThemeTransferMenu(
    active: HermesThemePackSpec,
    onApply: ((HermesThemePackSpec) -> Boolean)? = null,
) {
    val context = LocalContext.current.applicationContext
    val current by rememberUpdatedState(active)
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var askExport by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf<ThemeExport?>(null) }
    var importing by remember { mutableStateOf<HermesThemePackSpec?>(null) }
    var preview by remember { mutableStateOf<ThemeImport?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val save =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            val request = exporting
            exporting = null
            if (uri != null && request != null) {
                if (request.snapshot != current) {
                    notice = "当前外观已变化，请重新导出"
                } else {
                    busy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { context.exportTheme(uri, request) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            notice = "导出未完成，请检查壁纸和保存位置"
                        } finally {
                            busy = false
                        }
                    }
                }
            }
        }
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val snapshot = importing
            if (uri == null || snapshot == null) {
                importing = null
            } else {
                busy = true
                scope.launch {
                    try {
                        val candidate = withContext(Dispatchers.IO) { context.previewTheme(uri, snapshot) }
                        if (current == snapshot) preview = candidate else notice = "当前外观已变化，请重新导入"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (error: Exception) {
                        notice =
                            if (error.message == HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE) {
                                HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
                            } else {
                                "无法读取，请重新选择主题包"
                            }
                    } finally {
                        busy = false
                        if (preview == null) importing = null
                    }
                }
            }
        }

    if (onApply == null) {
        TextButton(onClick = { askExport = true }, enabled = !busy && exporting == null) { Text("导出主题包") }
    } else Box {
        IconButton(onClick = { expanded = true }, enabled = !busy && importing == null && exporting == null) {
            AppIcon(AppIconName.More, contentDescription = "管理主题包")
        }
        ContextActionMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            ContextActionItem("导入主题包", R.drawable.ic_download, onClick = {
                expanded = false
                importing = current
                try {
                    open.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                } catch (_: Exception) {
                    importing = null
                    notice = "无法打开文件选择器"
                }
            })
            ContextActionItem("导出主题包", R.drawable.ic_share, onClick = {
                expanded = false
                askExport = true
            })
        }
    }
    if (askExport) {
        var include by remember(active) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { askExport = false },
            title = { Text("导出主题包") },
            text = {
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
            confirmButton = {
                TextButton(onClick = {
                    askExport = false
                    exporting = ThemeExport(active, include)
                    try {
                        save.launch("Hermes-theme.zip")
                    } catch (_: Exception) {
                        exporting = null
                        notice = "无法选择保存位置"
                    }
                }) { Text("导出") }
            },
            dismissButton = { TextButton(onClick = { askExport = false }) { Text("取消") } },
        )
    }
    if (onApply != null) preview?.let { candidate ->
        ThemeImportDialog(
            candidate = candidate,
            active = active,
            onApply = { onApply(it.config) },
            onDismiss = {
                importing = null
                preview = null
            },
            onNotice = { notice = it },
        )
    }

    if (notice.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { notice = "" },
            text = { Text(notice) },
            confirmButton = { TextButton(onClick = { notice = "" }) { Text("知道了") } },
        )
    }
}
