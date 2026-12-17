package app.hermes.android

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WallpaperEditor(
    original: HermesAppearanceConfig,
    onDismiss: () -> Unit,
    onApply: (ReadingStyle) -> Boolean,
) {
    // Keep an uncommitted picture through rotation, never put image bytes in saved state.
    var draft by retain(original) { mutableStateOf(original.reading) }
    var pending by retain(original) { mutableStateOf<PendingWallpaper?>(null) }
    var saving by remember { mutableStateOf(false) }
    val applyLatest by rememberUpdatedState(onApply)
    var reading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val app = LocalContext.current.applicationContext
    val picker =
        rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
            if (uri != null && !reading && !saving) {
                reading = true
                message = ""
                scope.launch {
                    try {
                        val selected = withContext(Dispatchers.IO) { app.wallpaperImages().fromPicker(app, uri) }
                        pending = selected
                        draft = draft.copy(wall = WallKind.Photo, image = selected.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        message = "图片无法读取，保留了原来的选择"
                    } finally {
                        reading = false
                    }
                }
            }
        }
    Dialog(onDismissRequest = { if (!saving) onDismiss() }) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp)) {
                Text("背景壁纸", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(vertical = 6.dp))
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        WallKind.entries.forEach { wall ->
                            FilterChip(
                                selected = draft.wall == wall,
                                enabled = !reading && !saving,
                                label = { Text(wall.label) },
                                onClick = {
                                    message = ""
                                    if (wall == WallKind.Photo) {
                                        try {
                                            picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                                        } catch (_: Exception) {
                                            message = "无法打开系统图片选择器"
                                        }
                                    } else {
                                        pending = null
                                        draft = draft.copy(wall = wall, image = "")
                                    }
                                },
                            )
                        }
                    }
                    AppearanceChatPreview(original.copy(reading = draft), pending)
                    if (draft.wall != WallKind.Plain) {
                        SettingsSectionHeader("显示位置")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            WallArea.entries.forEach { area ->
                                FilterChip(
                                    selected = draft.shows(area),
                                    label = { Text(area.label) },
                                    enabled = !saving,
                                    onClick = {
                                        val changed = draft.areas xor area.bit
                                        if (changed != 0) draft = draft.copy(areas = changed)
                                    },
                                )
                            }
                        }
                        WallSlider("不透明度", draft.opacity, 3..20, "%") { if (!saving) draft = draft.copy(opacity = it) }
                        WallSlider("深色时压暗", draft.dim, 0..100, "%") { if (!saving) draft = draft.copy(dim = it) }
                        if (draft.wall == WallKind.Photo) {
                            WallSlider("模糊", draft.blur, 0..4, "", 3) { if (!saving) draft = draft.copy(blur = it) }
                            WallSlider("缩放", draft.zoom, 100..250, "%") { if (!saving) draft = draft.copy(zoom = it) }
                            WallSlider("水平位置", draft.left, 0..100, "%") { if (!saving) draft = draft.copy(left = it) }
                            WallSlider("垂直位置", draft.top, 0..100, "%") { if (!saving) draft = draft.copy(top = it) }
                        }
                    }
                }
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error)
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") }
                    Button(
                        enabled = !reading && !saving,
                        onClick = {
                            if (reading || saving) return@Button
                            val selection = draft
                            val photo = pending
                            saving = true
                            scope.launch {
                                try {
                                    if (photo != null) {
                                        check(selection.image == photo.id)
                                        withContext(Dispatchers.IO) { app.wallpaperImages().save(photo) }
                                    }
                                    if (draft != selection || !applyLatest(selection)) message = "外观已变化或保存失败，请取消后重试"
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    message = "壁纸未保存，已保留当前外观"
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    ) {
                        Text(
                            if (reading) {
                                "正在读取"
                            } else if (saving) {
                                "正在保存"
                            } else {
                                "应用"
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WallSlider(
    title: String,
    value: Int,
    range: IntRange,
    unit: String,
    steps: Int = 0,
    onChange: (Int) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text("$value$unit", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        AppearanceSlider(value, range, steps, title, onChange)
    }
}
