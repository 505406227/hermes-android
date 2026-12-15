package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
internal fun AppearanceSlider(
    value: Int,
    range: IntRange,
    steps: Int,
    label: String,
    onChange: (Int) -> Unit,
) {
    val state = remember(range, steps) { SliderState(value.toFloat(), steps, range.first.toFloat()..range.last.toFloat()) }
    SideEffect { state.value = value.toFloat() }
    Slider(
        state = state,
        onValueChange = { onChange(it.roundToInt()) },
        onValueChangeFinished = {},
        modifier = Modifier.semantics { contentDescription = label },
    )
}

@Composable
internal fun ProfileSettingsAppearance(
    onBack: () -> Unit,
    preferences: HermesThemePreferences? = LocalHermesThemePreferences.current,
) {
    val ambientAppearance = LocalHermesAppearance.current
    var fallbackConfig by remember(ambientAppearance) { mutableStateOf(ambientAppearance) }
    val supportsDynamic = preferences?.supportsDynamicColor ?: HermesAppearanceConfig.supportsDynamicColor()
    val activeConfig = preferences?.config ?: fallbackConfig
    val effectiveSource = preferences?.effectiveColorSource ?: activeConfig.effectiveColorSource()
    val reading = activeConfig.reading
    var undo by remember { mutableStateOf<HermesAppearanceConfig?>(null) }
    var feedback by remember { mutableStateOf("") }
    var editor by remember { mutableStateOf<HermesAppearanceConfig?>(null) }
    val app = LocalContext.current.applicationContext
    val favorite = preferences?.favorite
    val keep = setOfNotNull(reading.image, favorite?.reading?.image, undo?.reading?.image)
    LaunchedEffect(keep, app) {
        // Leave the current editing session's unsaved choices alone.
        withContext(Dispatchers.IO) { app.wallpaperImages().prune(keep, System.currentTimeMillis() - 24L * 3600 * 1000) }
    }

    fun applyTheme(
        next: HermesAppearanceConfig,
        allowUndo: Boolean = false,
    ): Boolean {
        if (preferences == null) {
            fallbackConfig = next
        } else if (!preferences.useAppearance(next)) {
            feedback = "未能保存更改，已保留之前的外观"
            return false
        }
        undo = activeConfig.takeIf { allowUndo && next != it }
        feedback = ""
        return true
    }

    fun applyReading(style: ReadingStyle) {
        applyTheme(activeConfig.copy(reading = style))
    }

    ProfileSettingsLayout("外观与主题", onBack) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SettingsSectionHeader("主题预设", Modifier.weight(1f))
            ThemeTransferMenu(activeConfig, onApply = { applyTheme(it, true) })
        }
        val base = activeConfig.copy(colorSource = HermesColorSource.INDIGO, reading = ReadingStyle(size = reading.size))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ThemeThumbnail("默认", base, activeConfig == base) { applyTheme(base) }
            if (favorite != null) {
                ThemeThumbnail("我的主题", favorite, activeConfig == favorite && activeConfig != base) {
                    applyTheme(favorite, true)
                }
            }
        }
        AppearanceChatPreview(activeConfig)
        SettingsControlSection("明暗外观") {
            SettingsChoiceLine(HermesThemeMode.entries, activeConfig.themeMode, { it.label }) {
                applyTheme(activeConfig.copy(themeMode = it))
            }
        }
        SettingsControlSection("主题色") {
            val sources = HermesColorSource.entries.filter { it != HermesColorSource.DYNAMIC || supportsDynamic }
            SettingsChoiceLine(sources, effectiveSource, { if (it == HermesColorSource.WARM_PAPER) "暖纸" else it.label }) {
                applyTheme(activeConfig.copy(colorSource = it))
            }
        }
        SettingsControlSection("消息字号") {
            val sizes = ReadingSize.entries
            AppearanceSlider(
                value = reading.size.ordinal,
                range = sizes.indices,
                steps = sizes.size - 2,
                label = "消息字号，${reading.size.label}",
            ) { applyReading(reading.copy(size = sizes[it])) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                sizes.forEach {
                    val tint = if (it == reading.size) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    Text(it.label, color = tint, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        ProfileSettingsRow("背景壁纸", reading.wall.label, onClick = { editor = activeConfig })
        ProfileSettingSwitch(
            title = "减少动态效果",
            checked = activeConfig.reduceMotion,
            onCheckedChange = { applyTheme(activeConfig.copy(reduceMotion = it)) },
            supporting = "头像保持静止，状态点和文字照常显示。",
        )
        if (preferences != null) {
            ProfileSettingsRow("保存为我的主题", showChevron = false) {
                feedback = if (preferences.saveFavorite()) "已保存当前外观" else "未能保存主题，请重试"
            }
        }
        if (feedback.isNotBlank()) Text(feedback, color = MaterialTheme.colorScheme.primary)
        ProfileSettingsRow("恢复默认外观", showChevron = false) { applyTheme(HermesAppearanceConfig(), true) }
        undo?.let { previous ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("已更换外观", Modifier.weight(1f))
                TextButton(onClick = { applyTheme(previous) }) { Text("撤销") }
            }
        }
    }
    editor?.let { original ->
        WallpaperEditor(
            original,
            onDismiss = { editor = null },
            onApply = { draft ->
                if (original == activeConfig && applyTheme(original.copy(reading = draft), true)) {
                    editor = null
                    true
                } else {
                    false
                }
            },
        )
    }
}

@Composable
private fun ThemeThumbnail(
    name: String,
    appearance: HermesAppearanceConfig,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val edge = if (selected) scheme.primary else scheme.outlineVariant
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .width(108.dp)
            .clip(shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .border(
                if (selected) 2.dp else 1.dp,
                edge,
                shape,
            ).padding(7.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HermesTheme(appearance.colorSource, appearance.themeMode, reading = appearance.reading) {
            val palette = MaterialTheme.colorScheme
            val shade =
                if (appearance.reading.wall ==
                    WallKind.Photo
                ) {
                    Modifier
                } else {
                    Modifier.readingWallpaper(WallArea.Chat, preview = true)
                }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surfaceContainer)
                    .then(shade)
                    .padding(7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.align(Alignment.End).size(40.dp, 11.dp).background(palette.primary, RoundedCornerShape(7.dp)))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppIcon(
                        if (appearance.reading.wall ==
                            WallKind.Photo
                        ) {
                            AppIconName.Photo
                        } else {
                            AppIconName.Robot
                        },
                        size = 17.dp,
                        tint = palette.primary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(43.dp, 4.dp).background(palette.onSurfaceVariant.copy(alpha = .65f), RoundedCornerShape(3.dp)))
                        Box(Modifier.size(28.dp, 4.dp).background(palette.onSurfaceVariant.copy(alpha = .4f), RoundedCornerShape(3.dp)))
                    }
                }
            }
        }
        Text(name, style = MaterialTheme.typography.labelLarge, color = if (selected) scheme.primary else scheme.onSurface)
    }
}

@Composable
internal fun AppearanceChatPreview(
    appearance: HermesAppearanceConfig,
    pending: PendingWallpaper? = null,
) {
    CompositionLocalProvider(LocalReduceMotion provides appearance.reduceMotion) {
        HermesTheme(appearance.colorSource, appearance.themeMode, reading = appearance.reading) {
            val scheme = MaterialTheme.colorScheme
            Surface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = scheme.surfaceContainerLow) {
                Column(
                    Modifier.fillMaxWidth().readingWallpaper(WallArea.Chat, preview = true, pending = pending).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "聊天外观预览",
                            Modifier.weight(1f),
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        AppIcon(AppIconName.Attach, size = 18.dp, tint = scheme.onSurfaceVariant)
                        AppIcon(AppIconName.Mic, size = 18.dp, tint = scheme.onSurfaceVariant)
                    }
                    ReadingDensity {
                        Surface(
                            modifier = Modifier.align(Alignment.End),
                            shape = RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp),
                            color = scheme.primaryContainer,
                        ) {
                            Text(
                                "周末想去江边走走。",
                                Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                color = scheme.onPrimaryContainer,
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                        Text(
                            "从老码头出发，沿江往西走半小时，刚好能赶上日落。回程可以穿过公园，顺路去街角的面包店。",
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    ResponseWaitingDots(LocalPalette.current)
                }
            }
        }
    }
}
