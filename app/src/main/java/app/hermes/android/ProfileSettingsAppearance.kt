package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesPeekHorizontalRow
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperKind
import app.hermes.android.designsystem.ensureMinimumContrast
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
    var delivered by remember(range, steps, value) { mutableIntStateOf(value) }
    SideEffect { if (state.value.roundToInt() != value) state.value = value.toFloat() }
    Slider(
        state = state,
        onValueChange = {
            state.value = it
            val next = it.roundToInt()
            if (next != delivered) {
                delivered = next
                onChange(next)
            }
        },
        onValueChangeFinished = { state.value = state.value.roundToInt().toFloat() },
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
    val activeConfig = preferences?.config ?: fallbackConfig
    var undo by retain { mutableStateOf<HermesThemePackSpec?>(null) }
    var feedback by remember { mutableStateOf("") }
    val themeId = remember(activeConfig) { phoneTextDigest(activeConfig.toString()) }
    var editor by rememberSaveable { mutableStateOf<String?>(null) }
    val app = LocalContext.current.applicationContext
    val favorite = preferences?.favorite
    val library = LocalThemeLibrary.current
    val installed =
        library
            ?.installed
            ?.collectAsState()
            ?.value
            .orEmpty()
    val keep =
        setOfNotNull(activeConfig.wallpaperSha256, favorite?.wallpaperSha256, undo?.wallpaperSha256) +
            installed.mapNotNull { it.wallpaperSha256 }
    LaunchedEffect(keep, app) {
        // Leave the current editing session's unsaved choices alone.
        withContext(Dispatchers.IO) { app.wallpaperImages().prune(keep, System.currentTimeMillis() - 24L * 3600 * 1000) }
    }

    fun applyTheme(
        next: HermesThemePackSpec,
        allowUndo: Boolean = false,
        install: Boolean = false,
    ): Boolean {
        if (next == activeConfig && !install) return true
        if (preferences == null) {
            fallbackConfig = next
        } else {
            val saved = if (install && library != null) library.install(listOf(next)) else preferences.useAppearance(next)
            if (!saved) {
                feedback = "未能保存更改，已保留之前的外观"
                return false
            }
        }
        undo = activeConfig.takeIf { allowUndo && next != it }
        feedback = ""
        return true
    }

    ProfileSettingsLayout("外观与主题", onBack) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SettingsSectionHeader("主题预设", Modifier.weight(1f))
            ThemeTransferMenu(activeConfig, onApply = { applyTheme(it, allowUndo = true, install = true) })
        }
        val base = HermesThemePackSpec()
        HermesPeekHorizontalRow(itemSpacing = 10.dp, contentPadding = PaddingValues(end = 16.dp)) {
            ThemeThumbnail("默认", base, activeConfig == base) { applyTheme(base) }
            if (favorite != null) {
                ThemeThumbnail("我的主题", favorite, activeConfig == favorite && activeConfig != base) {
                    applyTheme(favorite, true)
                }
            }
        }
        AppearanceChatPreview(activeConfig)
        ThemeModeControls(activeConfig) { applyTheme(it) }
        SettingsControlSection("主题色") {
            HermesPeekHorizontalRow(contentPadding = PaddingValues(end = 12.dp)) {
                for (pack in HermesThemePack.entries) {
                    FilterChip(
                        selected = activeConfig.isBuiltin(pack),
                        onClick = { applyTheme(activeConfig.withThemePack(pack)) },
                        label = { Text(pack.label) },
                    )
                }
            }
        }
        ThemeReadingControls(activeConfig) { applyTheme(it) }
        ProfileSettingsRow("背景壁纸", activeConfig.wallpaperKind.label, onClick = { editor = themeId })
        if (preferences != null) {
            ProfileSettingsRow("保存为我的主题", enabled = favorite != activeConfig, showChevron = false) {
                feedback = if (preferences.saveFavorite()) "" else "未能保存主题，请重试"
            }
        }
        if (feedback.isNotBlank()) Text(feedback, color = MaterialTheme.colorScheme.error)
        ProfileSettingsRow("恢复默认外观", showChevron = false) { applyTheme(HermesThemePackSpec(), true) }
        undo?.let { previous ->
            TextButton(onClick = { applyTheme(previous) }) { Text("撤销外观更改") }
        }
    }
    if (editor == themeId) {
        val original = activeConfig
        WallpaperEditor(
            original,
            onDismiss = { editor = null },
            onApply = { draft ->
                if (original == activeConfig && applyTheme(draft, true)) {
                    editor = null
                    true
                } else {
                    false
                }
            },
        )
    }
}

internal fun HermesThemePackSpec.isBuiltin(pack: HermesThemePack): Boolean =
    installedKey == null && themePack == pack && customLight == null && customDark == null

@Composable
internal fun ThemeModeControls(
    spec: HermesThemePackSpec,
    apply: (HermesThemePackSpec) -> Unit,
) {
    SettingsControlSection("明暗模式") {
        SettingsChoiceLine(HermesThemeMode.entries, spec.themeMode, { it.label }) {
            apply(spec.copy(themeMode = it))
        }
    }
    SettingsControlSection("深色底色") {
        SettingsChoiceLine(HermesDarkBase.entries, spec.darkBase, { it.label }) {
            apply(spec.copy(darkBase = it))
        }
    }
}

@Composable
internal fun ThemeReadingControls(
    spec: HermesThemePackSpec,
    apply: (HermesThemePackSpec) -> Unit,
) {
    SettingsControlSection("内容密度") {
        SettingsChoiceLine(HermesDensity.entries, spec.density, { it.label }) {
            apply(spec.copy(density = it))
        }
    }
    SettingsControlSection("字体") {
        SettingsChoiceLine(HermesFontFamilyMode.entries, spec.fontFamilyMode, { it.label }) {
            apply(spec.copy(fontFamilyMode = it))
        }
    }
    SettingsControlSection("消息字号") {
        ReadingSizePicker(spec.readingSize) { apply(spec.copy(readingSize = it)) }
    }
    SettingsControlSection("气泡形状") {
        SettingsChoiceLine(HermesBubbleShapeStyle.entries, spec.bubbleShapeStyle, { it.label }) {
            apply(spec.copy(bubbleShapeStyle = it))
        }
    }
    ProfileSettingSwitch(
        title = "为助手回复显示气泡",
        checked = spec.botBubbleEnabled,
        onCheckedChange = { apply(spec.copy(botBubbleEnabled = it)) },
    )
    ProfileSettingSwitch(
        title = "减少动态效果",
        checked = spec.reduceMotion,
        onCheckedChange = { apply(spec.copy(reduceMotion = it)) },
    )
}

@Composable
private fun ThemeThumbnail(
    name: String,
    appearance: HermesThemePackSpec,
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
        HermesTheme(appearance) {
            val palette = MaterialTheme.colorScheme
            val shade =
                if (appearance.wallpaperKind ==
                    HermesWallpaperKind.Photo
                ) {
                    Modifier
                } else {
                    Modifier.readingWallpaper(HermesWallpaperArea.Chat, preview = true)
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
                        if (appearance.wallpaperKind ==
                            HermesWallpaperKind.Photo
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
    appearance: HermesThemePackSpec,
    pending: PendingWallpaper? = null,
    modifier: Modifier = Modifier,
    title: String = "聊天外观预览",
    codeSample: ThemeColorTokens? = null,
) {
    HermesTheme(appearance) {
        val scheme = MaterialTheme.colorScheme
        val spacing = HermesDesign.dimens.spacing
        Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = scheme.surfaceContainerLow) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .readingWallpaper(
                        HermesWallpaperArea.Chat,
                        preview = true,
                        pending = pending,
                    ).padding(spacing.cardPadding),
                verticalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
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
                        shape = userMessageShape(),
                        color = scheme.primaryContainer,
                    ) {
                        Text(
                            "周末想去江边走走。",
                            Modifier.padding(horizontal = spacing.bubbleHorizontal, vertical = spacing.bubbleVertical),
                            color = scheme.onPrimaryContainer,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    Text(
                        "从老码头出发，沿江往西走半小时，刚好能赶上日落。回程可以穿过公园，顺路去街角的面包店。",
                        modifier = Modifier.assistantReadingSurface(),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
                if (codeSample != null) {
                    Text(
                        "val theme = retintTheme(base, accent)",
                        color = ensureMinimumContrast(codeSample.syntaxKeyword.toComposeColor(), codeSample.bgCode.toComposeColor()),
                        style = HermesDesign.textStyles.codeBlock,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .background(codeSample.bgCode.toComposeColor(), RoundedCornerShape(HermesDesign.dimens.radii.codeBlock))
                                .padding(spacing.sm),
                    )
                    HermesTonalBadge(text = "已同步", tone = HermesBadgeTone.Success)
                } else {
                    ResponseWaitingDots(LocalPalette.current)
                }
            }
        }
    }
}
