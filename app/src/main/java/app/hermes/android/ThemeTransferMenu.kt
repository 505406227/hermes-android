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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class ThemeExport(
    val snapshot: HermesAppearanceConfig,
    val includePhoto: Boolean,
)

private fun Context.exportTheme(
    uri: Uri,
    request: ThemeExport,
) {
    require(uri.scheme == "content")
    val photo =
        if (request.includePhoto) {
            requireNotNull(wallpaperImages().verified(request.snapshot.reading.image))
        } else {
            null
        }
    val bytes = writeThemePack(request.snapshot, photo)
    requireNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
}

private class ThemeImport(
    val config: HermesAppearanceConfig,
    val pending: PendingWallpaper?,
    val imageMissing: Boolean,
)

private fun Context.previewTheme(uri: Uri): ThemeImport {
    require(uri.scheme == "content")
    val bytes = requireNotNull(contentResolver.openInputStream(uri)).use { it.boundedBytes(MAX_THEME_BYTES) }
    val preview = readThemePack(bytes)
    val pending = preview.picture?.let { wallpaperImages().importPhoto(it) }
    val config = if (pending == null) preview.config else preview.config.copy(reading = preview.config.reading.copy(image = pending.id))
    return ThemeImport(config, pending, preview.imageMissing)
}

@Composable
internal fun ThemeTransferMenu(
    active: HermesAppearanceConfig,
    onApply: (HermesAppearanceConfig) -> Boolean,
) {
    val context = LocalContext.current.applicationContext
    val current by rememberUpdatedState(active)
    val applyLatest by rememberUpdatedState(onApply)
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var askExport by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf<ThemeExport?>(null) }
    var importing by remember { mutableStateOf<HermesAppearanceConfig?>(null) }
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
                            notice = if (request.includePhoto) "已导出主题和壁纸" else "已导出主题，未包含本机图片"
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
                        val candidate = withContext(Dispatchers.IO) { context.previewTheme(uri) }
                        if (current == snapshot) preview = candidate else notice = "当前外观已变化，请重新导入"
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        notice = "无法读取主题包，请检查格式、完整性和图片大小"
                    } finally {
                        busy = false
                        if (preview == null) importing = null
                    }
                }
            }
        }

    Box {
        IconButton(onClick = { expanded = true }, enabled = !busy && importing == null && exporting == null) {
            AppIcon(AppIconName.More, contentDescription = "管理主题包")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("导入主题包") }, onClick = {
                expanded = false
                importing = current
                try {
                    open.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"))
                } catch (_: Exception) {
                    importing = null
                    notice = "无法打开文件选择器"
                }
            })
            DropdownMenuItem(text = { Text("导出主题包") }, onClick = {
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
                    Text(active.reading.summary())
                    if (active.reading.wall == WallKind.Photo) {
                        ProfileSettingSwitch(
                            "附带本机壁纸",
                            include,
                            { include = it },
                            supporting = "会带上整张缩放后的图片，包括裁切区域以外的部分。",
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
    preview?.let { candidate ->
        val clear = {
            importing = null
            preview = null
        }
        AlertDialog(
            onDismissRequest = { if (!busy) clear() },
            title = { Text("导入主题包") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppearanceChatPreview(candidate.config, candidate.pending)
                    Text(candidate.config.summary())
                    Text(candidate.config.reading.summary())
                    if (candidate.imageMissing) Text("包中未附壁纸，应用后将使用纯色背景。")
                    if (candidate.config.effectiveColorSource() != candidate.config.colorSource) Text("此设备不支持动态色，将使用青屿。")
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    if (busy) return@TextButton
                    busy = true
                    scope.launch {
                        try {
                            if (importing == current) {
                                candidate.pending?.let { withContext(Dispatchers.IO) { context.wallpaperImages().save(it) } }
                            }
                            if (importing != current) {
                                notice = "当前外观已变化，请重新导入"
                            } else if (!applyLatest(candidate.config)) {
                                notice = "未能保存主题，已保留当前外观"
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            notice = "未能保存壁纸，已保留当前外观"
                        } finally {
                            busy = false
                            clear()
                        }
                    }
                }) { Text(if (busy) "正在保存" else "应用") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = clear) { Text("取消") } },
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
