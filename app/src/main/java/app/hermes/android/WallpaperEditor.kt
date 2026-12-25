package app.hermes.android

import androidx.activity.compose.LocalActivityResultRegistryOwner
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WallpaperEditor(
    original: HermesThemePackSpec,
    onDismiss: () -> Unit,
    onApply: (HermesThemePackSpec) -> Boolean,
    pickPhoto: (suspend () -> PendingWallpaper?)? = null,
) {
    // Keep an uncommitted picture through rotation, never put image bytes in saved state.
    var draft by retain(original) { mutableStateOf(original) }
    var pending by retain(original) { mutableStateOf<PendingWallpaper?>(null) }
    var rememberedPhotoId by retain(original) { mutableStateOf(original.wallpaperSha256) }
    var saving by remember { mutableStateOf(false) }
    val applyLatest by rememberUpdatedState(onApply)
    val pickPhotoLatest by rememberUpdatedState(pickPhoto)
    var reading by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var diskPhotoReadable by remember(original) { mutableStateOf(true) }
    var checkingPhoto by remember(original) { mutableStateOf(false) }
    var invalidPhotoIds by remember(original) { mutableStateOf(emptySet<String>()) }
    val scope = rememberCoroutineScope()
    val app = LocalContext.current.applicationContext
    val activePhotoId = draft.wallpaperSha256
    val activePhotoBackedByPending = activePhotoId != null && pending?.id == activePhotoId
    LaunchedEffect(app, activePhotoId, activePhotoBackedByPending) {
        if (activePhotoId == null || activePhotoBackedByPending) {
            diskPhotoReadable = true
            checkingPhoto = false
        } else {
            checkingPhoto = true
            val ok = withContext(Dispatchers.IO) { app.wallpaperImages().isReadable(activePhotoId, pending) }
            diskPhotoReadable = ok
            if (!ok) invalidPhotoIds = invalidPhotoIds + activePhotoId
            checkingPhoto = false
        }
    }
    val currentPhotoMissing =
        draft.wallpaperKind == HermesWallpaperKind.Photo &&
            !activePhotoBackedByPending &&
            !checkingPhoto &&
            !diskPhotoReadable

    fun loadSelectedPhoto(load: suspend () -> PendingWallpaper?) {
        if (reading || saving) return
        reading = true
        message = ""
        scope.launch {
            try {
                val selected = withContext(Dispatchers.IO) { load() }
                if (selected != null) {
                    pending = selected
                    rememberedPhotoId = selected.id
                    invalidPhotoIds = invalidPhotoIds - selected.id
                    diskPhotoReadable = true
                    draft = draft.copy(wallpaperKind = HermesWallpaperKind.Photo, wallpaperSha256 = selected.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                message = "图片访问权限已撤回，保留了原来的选择"
            } catch (_: Exception) {
                message = "图片无法读取，保留了原来的选择"
            } finally {
                reading = false
            }
        }
    }

    val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
    val picker =
        if (hasActivityResultRegistry) {
            rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
                if (uri != null) {
                    loadSelectedPhoto { app.wallpaperImages().fromPicker(app, uri) }
                }
            }
        } else {
            null
        }

    fun launchPhotoPicker() {
        if (reading || saving) return
        message = ""
        val customPick = pickPhotoLatest
        if (customPick != null) {
            loadSelectedPhoto(customPick)
        } else {
            val activePicker = picker
            if (activePicker == null) {
                message = "无法打开系统图片选择器"
            } else {
                try {
                    activePicker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
                } catch (_: Exception) {
                    message = "无法打开系统图片选择器"
                }
            }
        }
    }

    Dialog(onDismissRequest = { if (!saving) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp)) {
                Text("背景壁纸", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(vertical = 6.dp))
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HermesWallpaperKind.entries.forEach { wall ->
                            FilterChip(
                                selected = draft.wallpaperKind == wall,
                                enabled = !reading && !saving,
                                label = { Text(wall.label) },
                                onClick = {
                                    message = ""
                                    if (wall == HermesWallpaperKind.Photo) {
                                        if (draft.wallpaperKind == HermesWallpaperKind.Photo) {
                                            launchPhotoPicker()
                                        } else {
                                            val candidateId = rememberedPhotoId
                                            val canRestore =
                                                candidateId != null &&
                                                    candidateId !in invalidPhotoIds &&
                                                    (pending?.id == candidateId || app.wallpaperImages().contains(candidateId))
                                            val restored =
                                                if (canRestore) {
                                                    switchWallpaperKind(draft, HermesWallpaperKind.Photo, candidateId)
                                                } else {
                                                    null
                                                }
                                            if (restored != null) {
                                                draft = restored
                                            } else {
                                                launchPhotoPicker()
                                            }
                                        }
                                    } else {
                                        if (draft.wallpaperSha256 != null) {
                                            rememberedPhotoId = draft.wallpaperSha256
                                        }
                                        draft = requireNotNull(switchWallpaperKind(draft, wall, rememberedPhotoId))
                                    }
                                },
                            )
                        }
                        if (draft.wallpaperKind == HermesWallpaperKind.Photo) {
                            TextButton(
                                enabled = !reading && !saving,
                                onClick = ::launchPhotoPicker,
                            ) {
                                Text(if (currentPhotoMissing) "重新选择图片" else "更换图片")
                            }
                        }
                    }
                    if (currentPhotoMissing && message.isEmpty()) {
                        Text(
                            "当前壁纸原图无法读取，可重新选择图片或改用纯色/晨雾",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    AppearanceChatPreview(draft, pending)
                    if (draft.wallpaperKind != HermesWallpaperKind.Plain) {
                        SettingsSectionHeader("显示位置")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            HermesWallpaperArea.entries.forEach { area ->
                                FilterChip(
                                    selected = draft.shows(area),
                                    label = { Text(area.label) },
                                    enabled = !saving,
                                    onClick = {
                                        val changed = draft.wallpaperAreas.toggleOrNull(area)
                                        if (changed == null) {
                                            message = "至少保留一个壁纸显示位置"
                                        } else {
                                            message = ""
                                            draft = draft.copy(wallpaperAreas = changed)
                                        }
                                    },
                                )
                            }
                        }
                        WallSlider("不透明度", draft.wallpaperOpacityPercent, 3..20, "%") {
                            if (!saving) {
                                draft =
                                    draft.copy(wallpaperOpacityPercent = it)
                            }
                        }
                        WallSlider("深色时压暗", draft.wallpaperDimPercent, 0..100, "%") {
                            if (!saving) {
                                draft =
                                    draft.copy(wallpaperDimPercent = it)
                            }
                        }
                        if (draft.wallpaperKind == HermesWallpaperKind.Photo) {
                            WallSlider("模糊", draft.wallpaperBlur, 0..4, "", 3) { if (!saving) draft = draft.copy(wallpaperBlur = it) }
                            WallSlider("缩放", draft.wallpaperZoomPercent, 100..250, "%") {
                                if (!saving) {
                                    draft =
                                        draft.copy(wallpaperZoomPercent = it)
                                }
                            }
                            WallSlider("水平位置", draft.wallpaperFocusLeftPercent, 0..100, "%") {
                                if (!saving) {
                                    draft =
                                        draft.copy(wallpaperFocusLeftPercent = it)
                                }
                            }
                            WallSlider("垂直位置", draft.wallpaperFocusTopPercent, 0..100, "%") {
                                if (!saving) {
                                    draft =
                                        draft.copy(wallpaperFocusTopPercent = it)
                                }
                            }
                        }
                    }
                }
                if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error)
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (draft != original) {
                        TextButton(
                            enabled = !reading && !saving,
                            onClick = {
                                message = ""
                                draft = original
                                if (original.wallpaperSha256 != null) {
                                    rememberedPhotoId = original.wallpaperSha256
                                }
                            },
                        ) { Text("还原") }
                    }
                    TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") }
                    HermesButton(
                        text =
                            if (reading) {
                                "正在读取"
                            } else if (saving) {
                                "正在保存"
                            } else {
                                "应用"
                            },
                        enabled = !reading && !saving && !currentPhotoMissing,
                        onClick = {
                            if (reading || saving || currentPhotoMissing) return@HermesButton
                            val selection = draft
                            val photo = pending
                            saving = true
                            message = ""
                            scope.launch {
                                try {
                                    val photoReady =
                                        if (selection.wallpaperKind != HermesWallpaperKind.Photo) {
                                            true
                                        } else {
                                            val sha = requireNotNull(selection.wallpaperSha256)
                                            withContext(Dispatchers.IO) {
                                                if (photo != null && photo.id == sha) {
                                                    app.wallpaperImages().save(photo)
                                                    true
                                                } else {
                                                    app.wallpaperImages().isReadable(sha)
                                                }
                                            }
                                        }
                                    if (!photoReady) {
                                        selection.wallpaperSha256?.let { invalidPhotoIds = invalidPhotoIds + it }
                                        diskPhotoReadable = false
                                        message = "当前壁纸原图无法读取，请重新选择图片或改用纯色/晨雾"
                                    } else if (draft != selection || !applyLatest(selection)) {
                                        message = "外观已变化或保存失败，请取消后重试"
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    message = "壁纸未保存，已保留当前外观"
                                } finally {
                                    saving = false
                                }
                            }
                        },
                    )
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
