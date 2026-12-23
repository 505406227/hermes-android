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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Portrait-first theme gallery and customization screen.
 *
 * Uses horizontal peeking cards (never a persistent traditional scrollbar), live OKLCH preview,
 * bubble shape, reading size, density and typography, VS Code Marketplace `.vsix` search/install, raw JSON
 * paste, and unified Hermes 主题包 export/import hooks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ThemeGalleryScreen(
    activePack: HermesThemePackSpec,
    installedPacks: List<HermesThemePackSpec>,
    onApplyPack: (HermesThemePackSpec) -> Unit,
    onInstallPacks: (List<HermesThemePackSpec>) -> Unit,
    onRemoveInstalled: (String) -> Unit,
    onBack: () -> Unit,
    onExportThemePack: ((HermesThemePackSpec) -> Unit)? = null,
    onImportThemePackFile: (() -> Unit)? = null,
    marketplaceClient: VsCodeMarketplaceClient = VsCodeMarketplaceClient.shared,
    transfer: RouteFocus.ThemeTransfer? = null,
) {
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = activePack.themeMode.resolveDark(systemDark)
    val context = LocalContext.current
    val previewTokens = remember(context, activePack, effectiveDark) { activePack.resolveTokens(effectiveDark, context) }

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
        if (transfer != null) {
            SettingsControlSection(activePack.displayName) {
                if (transfer.export) {
                    ThemeTransferMenu(activePack)
                } else if (onImportThemePackFile != null) {
                    OutlinedButton(onClick = onImportThemePackFile, modifier = Modifier.fillMaxWidth()) {
                        Text("选择主题包或 .vsix")
                    }
                    Text("先预览，再决定是否应用。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        AppearanceChatPreview(
            appearance = activePack,
            title = activePack.displayName,
            modifier = Modifier.testTag("theme-preview"),
            codeSample = previewTokens,
        )

        ThemeModeControls(activePack, onApplyPack)

        SettingsSectionHeader("内置主题")
        LazyRow(
            modifier = Modifier.fillMaxWidth().testTag("theme-preset-row"),
            contentPadding = PaddingValues(end = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(HermesThemePack.entries, key = { it.tokenKey }) { preset ->
                val selected = activePack.isBuiltin(preset)
                val card =
                    remember(preset, activePack) {
                        if (selected) activePack else activePack.withThemePack(preset)
                    }
                val tokens = remember(card, context, effectiveDark) { card.resolveTokens(effectiveDark, context) }
                ThemePresetPeekCard(
                    name = preset.label,
                    subtitle = preset.description,
                    tokens = tokens,
                    selected = selected,
                    onClick = { onApplyPack(activePack.withThemePack(preset)) },
                )
            }
        }

        if (installedPacks.isNotEmpty()) {
            SettingsSectionHeader("已安装与同步主题（${installedPacks.size}）")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val repeatedNames = remember(installedPacks) { installedPacks.groupingBy { it.displayName }.eachCount() }
                for (installed in installedPacks) {
                    val key = installed.installedKey ?: continue
                    val isCurrent = activePack.installedKey == key
                    val dark = installed.themeMode.resolveDark(systemDark)
                    val tokens = remember(installed, dark, context) { installed.resolveTokens(dark, context) }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .testTag("theme-installed-$key")
                                .semantics { selected = isCurrent }
                                .clickable { onApplyPack(installed) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ThemeSwatchMiniBadge(tokens = tokens)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text =
                                    if (repeatedNames.getValue(installed.displayName) > 1) {
                                        installed.displayName + " · " + installed.themeMode.label + " · " + key.take(6)
                                    } else {
                                        installed.displayName
                                    },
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
                                        else -> "Hermes 主题包"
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
                        TextButton(onClick = { onRemoveInstalled(key) }) {
                            Text("移除")
                        }
                    }
                }
            }
        }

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
        }

        ThemeReadingControls(activePack, onApplyPack)

        SettingsControlSection("主题导入与分享") {
            Text(
                "导入 VS Code 主题时只读取配色，不执行脚本。复制的配置不含图片，可在外观设置中导出带壁纸的主题包。",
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
                        Text("复制主题配置")
                    }
                }
            }
            if (onImportThemePackFile != null && transfer?.export != false) {
                OutlinedButton(
                    onClick = onImportThemePackFile,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("从本地导入主题包或 .vsix")
                }
            }
        }
    }

    if (showMarketplaceSheet) {
        VsCodeMarketplaceSheet(
            client = marketplaceClient,
            activePack = activePack,
            onDismiss = { showMarketplaceSheet = false },
            onImported = { packs ->
                onInstallPacks(packs)
                showMarketplaceSheet = false
            },
        )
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
                }.clickable(role = Role.RadioButton, onClick = onClick)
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
    activePack: HermesThemePackSpec,
    client: VsCodeMarketplaceClient,
    onDismiss: () -> Unit,
    onImported: (List<HermesThemePackSpec>) -> Unit,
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
                                        .onSuccess { imported -> onImported(imported.foldedPacks.map { it.colorsOn(activePack) }) }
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
                    label = { Text("粘贴 Hermes 或 VS Code 主题 JSON") },
                    minLines = 6,
                    maxLines = 10,
                    modifier = Modifier.fillMaxWidth().testTag("theme-paste-json"),
                )
                Button(
                    enabled = rawJson.isNotBlank() && installingId == null,
                    onClick = {
                        val text = rawJson
                        installingId = "paste"
                        errorText = null
                        scope.launch {
                            try {
                                val specs =
                                    withContext(Dispatchers.Default) {
                                        importThemePackFromBytes("theme.json", text.encodeToByteArray(), activePack).map { it.pack }
                                    }
                                onImported(specs)
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                errorText = error.message ?: HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
                            } finally {
                                installingId = null
                            }
                        }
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
