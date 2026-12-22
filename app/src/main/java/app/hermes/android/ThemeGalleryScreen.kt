package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * Portrait-first Theme Engine v2 Gallery & Customization Screen.
 *
 * Uses horizontal peeking cards (never a persistent traditional scrollbar), live OKLCH preview,
 * bubble/density/layout/typography presets, VS Code Marketplace `.vsix` search/install, raw JSON
 * paste, and unified ThemePack v2 export/import hooks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThemeGalleryScreen(
    activePack: ThemePackV2,
    installedPacks: List<ThemePackV2>,
    onApplyPack: (ThemePackV2) -> Unit,
    onInstallPack: (ThemePackV2) -> Unit,
    onRemoveInstalled: (String) -> Unit,
    onBack: () -> Unit,
    onExportThemePack: ((ThemePackV2) -> Unit)? = null,
    onImportThemePackFile: (() -> Unit)? = null,
    marketplaceClient: VsCodeMarketplaceClient = VsCodeMarketplaceClient.shared,
) {
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = activePack.themeMode.resolveDark(systemDark)
    val previewTokens = remember(activePack, effectiveDark) { activePack.resolveTokens(effectiveDark) }

    var showMarketplaceSheet by rememberSaveable { mutableStateOf(false) }
    var customHexInput by rememberSaveable(activePack.accent) {
        mutableStateOf(
            when (val a = activePack.accent) {
                is AccentSelection.Custom -> a.hex
                else -> "#3B82F6"
            },
        )
    }
    var customHexError by remember { mutableStateOf<String?>(null) }

    ProfileSettingsLayout(
        title = "主题与外观",
        onBack = onBack,
        action = {
            TextButton(onClick = { showMarketplaceSheet = true }) {
                Text("VS Code 商店")
            }
        },
    ) {
        // 1. Live Chat & OKLCH Tinting Preview
        ThemeV2LivePreviewCard(pack = activePack, tokens = previewTokens)

        // 2. Brightness Mode
        SettingsControlSection("明暗模式") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (mode in HermesThemeMode.entries) {
                    FilterChip(
                        selected = activePack.themeMode == mode,
                        onClick = { onApplyPack(activePack.copy(themeMode = mode)) },
                        label = { Text(mode.label) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 3. Curated Presets (14 themes: Window Light, Forest + all 11 upstream + Classic)
        // Horizontal LazyRow with end content padding creates a peeking next-card cue without scrollbars.
        SettingsSectionHeader("精选主题（${ThemePresetCatalog.all.size} 套）")
        LazyRow(
            modifier = Modifier.fillMaxWidth().testTag("theme-v2-preset-row"),
            contentPadding = PaddingValues(end = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(ThemePresetCatalog.all, key = { it.id }) { preset ->
                val isSelected = activePack.presetId == preset.id && activePack.customLight == null && activePack.customDark == null
                val cardTokens = remember(preset, isSelected, effectiveDark, activePack.accent, activePack.tintBackground) {
                    val base = if (effectiveDark) preset.dark else preset.light
                    if (isSelected) retintTheme(base, activePack.accent, effectiveDark, activePack.tintBackground) else base
                }
                ThemePresetPeekCard(
                    name = preset.name,
                    subtitle = preset.subtitle,
                    tokens = cardTokens,
                    selected = isSelected,
                    onClick = {
                        onApplyPack(
                            activePack.copy(
                                id = preset.id,
                                name = preset.name,
                                presetId = preset.id,
                                customLight = null,
                                customDark = null,
                                source = "builtin",
                            ),
                        )
                    },
                )
            }
        }

        // 4. Installed Custom / VS Code / Canonical Skin Themes
        if (installedPacks.isNotEmpty()) {
            SettingsSectionHeader("已安装与同步主题（${installedPacks.size}）")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (installed in installedPacks) {
                    val isCurrent = activePack.id == installed.id
                    val tokens = remember(installed, effectiveDark) { installed.resolveTokens(effectiveDark) }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .clickable { onApplyPack(installed.copy(themeMode = activePack.themeMode)) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ThemeSwatchMiniBadge(tokens = tokens)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = installed.name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text =
                                    when (installed.source) {
                                        "vscode-marketplace" -> "VS Code Marketplace"
                                        "vscode-json" -> "VS Code JSON"
                                        "canonical-skin" -> "同步皮肤 ${installed.skinEtag.orEmpty()}".trim()
                                        else -> "ThemePack v2"
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (isCurrent) {
                            Text(
                                text = "使用中",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        TextButton(onClick = { onRemoveInstalled(installed.id) }) {
                            Text("移除")
                        }
                    }
                }
            }
        }

        // 5. Upstream 8 Accent Swatches + Custom #RRGGBB + OKLCH Tinting
        SettingsControlSection("强调色与 OKLCH 背景润色") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = activePack.accent == AccentSelection.ThemeDefault,
                    onClick = { onApplyPack(activePack.copy(accent = AccentSelection.ThemeDefault)) },
                    label = { Text("主题原色") },
                )
                for (swatch in AccentSwatch.entries) {
                    val isSelected = activePack.accent == AccentSelection.Preset(swatch)
                    val swatchColor = (parseHexArgb(swatch.hex(effectiveDark)) ?: 0xFF3B82F6.toInt()).toComposeColor()
                    FilterChip(
                        selected = isSelected,
                        onClick = { onApplyPack(activePack.copy(accent = AccentSelection.Preset(swatch))) },
                        leadingIcon = {
                            Box(
                                modifier =
                                    Modifier
                                        .size(12.dp)
                                        .clip(CircleShape)
                                        .background(swatchColor),
                            )
                        },
                        label = { Text(swatch.label) },
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = customHexInput,
                    onValueChange = {
                        customHexInput = it.take(7)
                        customHexError = null
                    },
                    label = { Text("自定义颜色 (#RRGGBB)") },
                    singleLine = true,
                    isError = customHexError != null,
                    supportingText = customHexError?.let { msg -> { Text(msg) } },
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        val candidate = customHexInput.trim().uppercase()
                        if (isValidHexRgb(candidate)) {
                            customHexError = null
                            onApplyPack(activePack.copy(accent = AccentSelection.Custom(candidate)))
                        } else {
                            customHexError = "请输入 6 位十六进制色值"
                        }
                    },
                ) {
                    Text("应用")
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("OKLCH 背景与表面润色", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "保持明暗对比度不变，让背景与卡片随强调色自然协调",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = activePack.tintBackground,
                    onCheckedChange = { onApplyPack(activePack.copy(tintBackground = it)) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("跟随 Android 系统动态配色", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Android 14+ 根据系统壁纸自动派生 Material You 调色板",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = activePack.useDynamicColor,
                    onCheckedChange = { onApplyPack(activePack.copy(useDynamicColor = it)) },
                )
            }
        }

        // 6. Bubble Shape, Density, Layout & Typography
        SettingsControlSection("气泡、密度与排版") {
            Text("气泡形状", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (shape in BubbleShapePreset.entries) {
                    FilterChip(
                        selected = activePack.bubbleShape == shape,
                        onClick = { onApplyPack(activePack.copy(bubbleShape = shape)) },
                        label = { Text(shape.label) },
                    )
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("内容密度", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (density in DensityPreset.entries) {
                    FilterChip(
                        selected = activePack.density == density,
                        onClick = { onApplyPack(activePack.copy(density = density)) },
                        label = { Text(density.label) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("界面布局预设", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (layout in LayoutPreset.entries) {
                    FilterChip(
                        selected = activePack.layout == layout,
                        onClick = { onApplyPack(activePack.copy(layout = layout)) },
                        label = { Text(layout.label) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Text("字体与字号", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (family in FontFamilyPreset.entries) {
                    FilterChip(
                        selected = activePack.fontFamily == family,
                        onClick = { onApplyPack(activePack.copy(fontFamily = family)) },
                        label = { Text(family.label) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (scale in FontScalePreset.entries) {
                    FilterChip(
                        selected = activePack.fontScale == scale,
                        onClick = { onApplyPack(activePack.copy(fontScale = scale)) },
                        label = { Text(scale.label) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 7. ThemePack v2 Import/Export & VS Code Marketplace
        SettingsControlSection("主题生态与 ThemePack v2") {
            Text(
                "支持纯 ZIP 解析 VS Code Marketplace 主题（不执行任何脚本），以及统一 ThemePack v2 导出分享。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { showMarketplaceSheet = true },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("浏览 VS Code 主题")
                }
                if (onExportThemePack != null) {
                    OutlinedButton(
                        onClick = { onExportThemePack(activePack) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("导出主题包 v2")
                    }
                }
            }
            if (onImportThemePackFile != null) {
                OutlinedButton(
                    onClick = onImportThemePackFile,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("从本地导入 ThemePack v2 / .vsix")
                }
            }
        }
    }

    if (showMarketplaceSheet) {
        VsCodeMarketplaceSheet(
            client = marketplaceClient,
            onDismiss = { showMarketplaceSheet = false },
            onImported = { packs ->
                packs.forEach(onInstallPack)
                packs.firstOrNull()?.let { first ->
                    onApplyPack(first.copy(themeMode = activePack.themeMode))
                }
                showMarketplaceSheet = false
            },
        )
    }
}

@Composable
private fun ThemeV2LivePreviewCard(
    pack: ThemePackV2,
    tokens: ThemeColorTokens,
) {
    val fontFamily =
        when (pack.fontFamily) {
            FontFamilyPreset.SYSTEM -> FontFamily.SansSerif
            FontFamilyPreset.SERIF -> FontFamily.Serif
            FontFamilyPreset.MONO -> FontFamily.Monospace
        }
    val bubbleShape =
        RoundedCornerShape(
            topStart = pack.bubbleShape.cornerRadius,
            topEnd = pack.bubbleShape.cornerRadius,
            bottomStart = pack.bubbleShape.cornerRadius,
            bottomEnd = pack.bubbleShape.tailCornerRadius,
        )
    val assistantShape = RoundedCornerShape(pack.bubbleShape.cornerRadius)

    Surface(
        modifier =
            Modifier
                .fillMaxWidth()
                .border(1.dp, tokens.borderDefault.toComposeColor(), RoundedCornerShape(20.dp))
                .testTag("theme-v2-preview"),
        shape = RoundedCornerShape(20.dp),
        color = tokens.bgPrimary.toComposeColor(),
    ) {
        Column(
            modifier = Modifier.padding(pack.density.horizontalPadding),
            verticalArrangement = Arrangement.spacedBy(pack.density.messageSpacing),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = pack.name,
                    color = tokens.textPrimary.toComposeColor(),
                    fontFamily = fontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = (15f * pack.fontScale.multiplier).sp,
                )
                Box(
                    modifier =
                        Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(tokens.accentSoft.toComposeColor())
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = pack.layout.label,
                        color = tokens.accentPrimary.toComposeColor(),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Box(
                    modifier =
                        Modifier
                            .clip(bubbleShape)
                            .background(tokens.bgUserBubble.toComposeColor())
                            .padding(horizontal = 14.dp, vertical = pack.density.bubbleVerticalPadding),
                ) {
                    Text(
                        text = "帮我总结本周代码评审要点",
                        color = tokens.textPrimary.toComposeColor(),
                        fontFamily = fontFamily,
                        fontSize = (13.5f * pack.fontScale.multiplier).sp,
                    )
                }
            }
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(assistantShape)
                        .background(tokens.bgAssistantBubble.toComposeColor())
                        .border(1.dp, tokens.borderSubtle.toComposeColor(), assistantShape)
                        .padding(horizontal = 14.dp, vertical = pack.density.bubbleVerticalPadding),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "已定位 3 处关键变更，OKLCH 表面对比度达标。",
                        color = tokens.textPrimary.toComposeColor(),
                        fontFamily = fontFamily,
                        fontSize = (13.5f * pack.fontScale.multiplier).sp,
                    )
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(tokens.bgCode.toComposeColor())
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = "val theme = retintTheme(base, accent)",
                            color = tokens.syntaxKeyword.toComposeColor(),
                            fontFamily = FontFamily.Monospace,
                            fontSize = (12f * pack.fontScale.multiplier).sp,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {},
                            enabled = false,
                            colors =
                                ButtonDefaults.buttonColors(
                                    disabledContainerColor = tokens.accentPrimary.toComposeColor(),
                                    disabledContentColor = tokens.accentOnPrimary.toComposeColor(),
                                ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("主按钮", fontSize = 12.sp)
                        }
                        Box(
                            modifier =
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(tokens.statusSuccessBg.toComposeColor())
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            Text("已同步", color = tokens.statusSuccess.toComposeColor(), fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemePresetPeekCard(
    name: String,
    subtitle: String,
    tokens: ThemeColorTokens,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val borderColor = if (selected) tokens.accentPrimary.toComposeColor() else tokens.borderDefault.toComposeColor()
    val borderWidth = if (selected) 2.dp else 1.dp
    Column(
        modifier =
            Modifier
                .width(136.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(tokens.bgPrimary.toComposeColor())
                .border(borderWidth, borderColor, RoundedCornerShape(16.dp))
                .semantics {
                    this.selected = selected
                    contentDescription = "$name：$subtitle"
                }
                .clickable(role = Role.RadioButton, onClick = onClick)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(tokens.accentPrimary.toComposeColor()))
            Box(Modifier.size(14.dp).clip(CircleShape).background(tokens.accentSecondary.toComposeColor()))
            Box(Modifier.size(14.dp).clip(CircleShape).background(tokens.bgSecondary.toComposeColor()))
        }
        Text(
            text = name,
            color = tokens.textPrimary.toComposeColor(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            color = tokens.textMuted.toComposeColor(),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ThemeSwatchMiniBadge(tokens: ThemeColorTokens) {
    Box(
        modifier =
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tokens.bgPrimary.toComposeColor())
                .border(1.dp, tokens.borderDefault.toComposeColor(), RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(tokens.accentPrimary.toComposeColor()),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VsCodeMarketplaceSheet(
    client: VsCodeMarketplaceClient,
    onDismiss: () -> Unit,
    onImported: (List<ThemePackV2>) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var tabPaste by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<VsCodeMarketplaceThemeItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var installingId by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var rawJson by rememberSaveable { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("VS Code 主题生态", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !tabPaste,
                    onClick = { tabPaste = false },
                    label = { Text("Marketplace 搜索") },
                )
                FilterChip(
                    selected = tabPaste,
                    onClick = { tabPaste = true },
                    label = { Text("粘贴主题 JSON") },
                )
            }

            if (errorText != null) {
                Text(
                    text = errorText.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            if (!tabPaste) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text("搜索主题（如 Tokyo Night、Dracula）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        enabled = !searching,
                        onClick = {
                            searching = true
                            errorText = null
                            scope.launch {
                                runCatching { client.searchThemes(query) }
                                    .onSuccess { results = it }
                                    .onFailure { errorText = it.message ?: "搜索失败" }
                                searching = false
                            }
                        },
                    ) {
                        Text("搜索")
                    }
                }
                if (searching) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                    }
                }
                for (item in results) {
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(item.displayName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text(
                                "${item.publisher} · v${item.version} · ${item.installCount} 次安装",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (item.description.isNotBlank()) {
                                Text(
                                    item.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        val busy = installingId == item.extensionId
                        OutlinedButton(
                            enabled = installingId == null,
                            onClick = {
                                installingId = item.extensionId
                                errorText = null
                                scope.launch {
                                    runCatching { client.downloadAndImport(item) }
                                        .onSuccess { imported -> onImported(imported.foldedPacks) }
                                        .onFailure { errorText = it.message ?: "导入失败" }
                                    installingId = null
                                }
                            },
                        ) {
                            Text(if (busy) "解析中..." else "安装")
                        }
                    }
                }
            } else {
                OutlinedTextField(
                    value = rawJson,
                    onValueChange = { rawJson = it },
                    label = { Text("粘贴 VS Code colorTheme JSON / JSONC") },
                    minLines = 6,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = rawJson.isNotBlank(),
                    onClick = {
                        errorText = null
                        runCatching { importRawVsCodeThemeJson(rawJson) }
                            .onSuccess { pack -> onImported(listOf(pack)) }
                            .onFailure { errorText = it.message ?: "主题 JSON 解析失败" }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("解析并应用")
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
