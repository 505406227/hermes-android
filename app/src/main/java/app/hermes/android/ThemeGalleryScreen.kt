package app.hermes.android

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val COLLAPSED_INSTALLED_LIMIT = 4

/**
 * Unified portrait-first Appearance & Theme screen.
 *
 * Keeps reading size and font right next to the live preview, light/dark & dark base, skins & favorites,
 * and wallpaper entry above the installed list. Advanced accent/OKLCH tuning and density/bubbles expand on demand.
 * All imports (local archive, `.vsix`, Marketplace, pasted JSON) enter a cancellable preview before apply.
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
    favoritePack: HermesThemePackSpec? = null,
    canUndo: Boolean = false,
    feedback: String = "",
    onUndo: (() -> Unit)? = null,
    onSaveFavorite: (() -> Unit)? = null,
    onResetDefault: (() -> Unit)? = null,
    onOpenWallpaper: (() -> Unit)? = null,
    onPreviewImport: ((ThemeImport) -> Unit)? = null,
    onInstallPacksResult: ((List<HermesThemePackSpec>) -> Boolean)? = null,
    onFeedback: ((String) -> Unit)? = null,
    services: ServiceAvailability? = null,
    installedEntries: List<InstalledThemeEntry>? = null,
    onSelectEntry: ((InstalledThemeEntry) -> Unit)? = null,
    onInstallImport: ((ThemeImport) -> Boolean)? = null,
) {
    val systemDark = isSystemInDarkTheme()
    val effectiveDark = activePack.themeMode.resolveDark(systemDark)
    val context = LocalContext.current
    val localLibrary = LocalThemeLibrary.current
    val ambientEntries =
        if (installedEntries == null && localLibrary != null) {
            localLibrary.installedEntries.collectAsState().value
        } else {
            emptyList()
        }
    val effectiveEntries =
        remember(installedEntries, ambientEntries, installedPacks) {
            when {
                installedEntries != null -> installedEntries
                localLibrary != null -> ambientEntries
                else ->
                    installedPacks.mapNotNull { spec ->
                        spec.installedKey?.let {
                            InstalledThemeEntry(
                                spec = spec,
                                scope = ThemeApplyScope.FullPack,
                                origin = ThemeOrigin(ThemeOriginKind.LocalPack),
                            )
                        }
                    }
            }
        }

    var showMarketplaceSheet by rememberSaveable { mutableStateOf(false) }
    var showAccentAdvanced by rememberSaveable { mutableStateOf(false) }
    var showReadingAdvanced by rememberSaveable { mutableStateOf(false) }
    var showAllInstalled by rememberSaveable { mutableStateOf(false) }
    var pendingRemove by remember { mutableStateOf<InstalledThemeEntry?>(null) }
    var localNotice by remember { mutableStateOf("") }
    var sheetPreview by remember { mutableStateOf<ThemeImport?>(null) }
    var customHexInput by rememberSaveable(activePack.accent) {
        mutableStateOf(
            when (val a = activePack.accent) {
                is AccentSelection.Custom -> a.hex
                else -> "#3B82F6"
            },
        )
    }
    var customHexError by remember { mutableStateOf<String?>(null) }

    val reportFeedback: (String) -> Unit = { message ->
        if (onFeedback != null) onFeedback(message) else localNotice = message
    }
    val applyImport: (ThemeImport) -> Boolean = { pendingImport ->
        when {
            onInstallImport != null -> onInstallImport(pendingImport)
            localLibrary != null -> localLibrary.installEntries(pendingImport.toInstalledEntries())
            onInstallPacksResult != null -> onInstallPacksResult(pendingImport.packs)
            else -> {
                onInstallPacks(pendingImport.packs)
                true
            }
        }
    }

    val accentSummary =
        when (val accent = activePack.accent) {
            AccentSelection.ThemeDefault -> "主题原色"
            is AccentSelection.Preset -> accent.swatch.label
            is AccentSelection.Custom -> accent.hex
        }
    val readingSummary =
        "${activePack.density.label} · ${activePack.bubbleShapeStyle.label}" +
            if (activePack.reduceMotion) " · 减少动态效果" else ""

    ProfileSettingsLayout(
        title = "外观与主题",
        onBack = onBack,
        action = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showMarketplaceSheet = true }) {
                    Text("VS Code 商店")
                }
                ThemeTransferMenu(
                    active = activePack,
                    onImportFile = onImportThemePackFile,
                    onApplyImport = if (onImportThemePackFile == null) applyImport else null,
                    onCopyManifest = onExportThemePack,
                    onFeedback = reportFeedback,
                )
            }
        },
    ) {
        if (transfer != null) {
            SettingsControlSection(activePack.displayName) {
                if (transfer.export) {
                    ThemeTransferMenu(activePack, onFeedback = reportFeedback)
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
            showCodeSample = false,
        )
        ThemeQuickStatusBar(
            summary = "${activePack.summary()} · ${activePack.readingSummary()}",
            canUndo = canUndo && onUndo != null,
            feedback = feedback.ifBlank { localNotice },
            onUndo = { onUndo?.invoke() },
        )

        SettingsSectionHeader("阅读字号与字体")
        ReadingSizePicker(activePack.readingSize) { onApplyPack(activePack.copy(readingSize = it)) }
        SettingsChoiceLine(HermesFontFamilyMode.entries, activePack.fontFamilyMode, { it.label }) {
            onApplyPack(activePack.copy(fontFamilyMode = it))
        }

        ThemeModeControls(activePack, onApplyPack)

        SettingsSectionHeader("主题与皮肤")
        LazyRow(
            modifier = Modifier.fillMaxWidth().testTag("theme-preset-row"),
            contentPadding = PaddingValues(end = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (favoritePack != null) {
                item(key = "favorite-theme") {
                    ThemeThumbnail(
                        name = "我的主题",
                        appearance = favoritePack,
                        selected = activePack == favoritePack,
                        onClick = { onApplyPack(favoritePack) },
                    )
                }
            }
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

        if (onOpenWallpaper != null) {
            ProfileSettingsRow("背景壁纸", activePack.wallpaperKind.label, onClick = onOpenWallpaper)
        }

        if (effectiveEntries.isNotEmpty()) {
            val visibleEntries =
                remember(effectiveEntries, showAllInstalled, activePack.installedKey) {
                    if (showAllInstalled || effectiveEntries.size <= COLLAPSED_INSTALLED_LIMIT) {
                        effectiveEntries
                    } else {
                        val top = effectiveEntries.take(COLLAPSED_INSTALLED_LIMIT).toMutableList()
                        val activeIndex = effectiveEntries.indexOfFirst { it.key == activePack.installedKey }
                        if (activeIndex >= COLLAPSED_INSTALLED_LIMIT) {
                            top[COLLAPSED_INSTALLED_LIMIT - 1] = effectiveEntries[activeIndex]
                        }
                        top
                    }
                }
            SettingsSectionHeader("已安装与同步主题（${effectiveEntries.size}）")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val repeatedNames = remember(effectiveEntries) { effectiveEntries.groupingBy { it.spec.displayName }.eachCount() }
                for (entry in visibleEntries) {
                    val key = entry.key
                    val installed = entry.spec
                    val isCurrent = activePack.installedKey == key
                    val dark = installed.themeMode.resolveDark(systemDark)
                    val tokens = remember(installed, dark, context) { installed.resolveTokens(dark, context) }
                    val scopeSuffix = if (entry.scope == ThemeApplyScope.ColorOnly) " · 仅配色" else " · 完整包"
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .testTag("theme-installed-$key")
                                .semantics { selected = isCurrent }
                                .clickable {
                                    if (onSelectEntry != null) {
                                        onSelectEntry(entry)
                                    } else {
                                        onApplyPack(entry.applyTo(activePack))
                                    }
                                }.padding(horizontal = 14.dp, vertical = 10.dp),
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
                                text = entry.origin.label() + scopeSuffix,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (isCurrent) {
                            Text(
                                text = "使用中",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        TextButton(
                            onClick = {
                                if (isCurrent) {
                                    pendingRemove = entry
                                } else {
                                    onRemoveInstalled(key)
                                }
                            },
                        ) {
                            Text("移除")
                        }
                    }
                }
                if (effectiveEntries.size > COLLAPSED_INSTALLED_LIMIT) {
                    TextButton(
                        onClick = { showAllInstalled = !showAllInstalled },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (showAllInstalled) "收起已安装主题" else "展开全部（${effectiveEntries.size} 套）")
                    }
                }
            }
        }

        CollapsibleAppearanceSection(
            title = "强调色与润色",
            summary = if (activePack.tintBackground) "$accentSummary · OKLCH 已开启" else accentSummary,
            expanded = showAccentAdvanced,
            onToggle = { showAccentAdvanced = !showAccentAdvanced },
        ) {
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

        CollapsibleAppearanceSection(
            title = "密度、气泡与动效",
            summary = readingSummary,
            expanded = showReadingAdvanced,
            onToggle = { showReadingAdvanced = !showReadingAdvanced },
        ) {
            ThemeReadingControls(
                spec = activePack,
                apply = onApplyPack,
                includeReadingSize = false,
                includeFontFamily = false,
            )
        }

        if (onSaveFavorite != null || onResetDefault != null || onImportThemePackFile != null) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onSaveFavorite != null) {
                    OutlinedButton(
                        onClick = onSaveFavorite,
                        enabled = favoritePack != activePack,
                    ) {
                        Text("保存为我的主题")
                    }
                }
                if (onImportThemePackFile != null) {
                    OutlinedButton(onClick = onImportThemePackFile) {
                        Text("本地导入")
                    }
                }
                if (onResetDefault != null) {
                    TextButton(
                        onClick = onResetDefault,
                        enabled = activePack != HermesThemePackSpec(),
                    ) {
                        Text("恢复默认外观")
                    }
                }
            }
        }
        Text(
            "导入 VS Code 主题时只读取配色，不执行脚本。所有导入先预览再应用，可在右上角菜单导出含本机壁纸的主题包。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    pendingRemove?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("移除正在使用的主题") },
            text = {
                Text(
                    "移除「${target.spec.displayName}」后，配色将切回「窗光（默认）」，你的字号、字体、动效与壁纸偏好会保留。移除后可点击「撤销」恢复。",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingRemove = null
                        onRemoveInstalled(target.key)
                    },
                ) {
                    Text("移除并切回窗光")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemove = null }) {
                    Text("取消")
                }
            },
        )
    }

    if (showMarketplaceSheet) {
        VsCodeMarketplaceSheet(
            client = marketplaceClient,
            activePack = activePack,
            services = services,
            onDismiss = { showMarketplaceSheet = false },
            onPreviewReady = { candidate ->
                if (onPreviewImport != null) {
                    onPreviewImport(candidate)
                    showMarketplaceSheet = false
                } else {
                    sheetPreview = candidate
                }
            },
        )
    }

    sheetPreview?.let { candidate ->
        ThemeImportDialog(
            candidate = candidate,
            active = activePack,
            onApply = { pendingImport ->
                val saved = pendingImport.snapshot == activePack && applyImport(pendingImport)
                if (saved) showMarketplaceSheet = false
                saved
            },
            onDismiss = { sheetPreview = null },
            onNotice = reportFeedback,
        )
    }
}

@Composable
private fun CollapsibleAppearanceSection(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClick = onToggle)
                    .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AppIcon(
                if (expanded) AppIconName.ChevronDown else AppIconName.ChevronRight,
                contentDescription = if (expanded) "收起$title" else "展开$title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                content()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VsCodeMarketplaceSheet(
    activePack: HermesThemePackSpec,
    client: VsCodeMarketplaceClient,
    services: ServiceAvailability?,
    onDismiss: () -> Unit,
    onPreviewReady: (ThemeImport) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val fallbackServices =
        if (services == null && client === VsCodeMarketplaceClient.shared) {
            rememberPublicServices()
        } else {
            null
        }
    val boundServices = services ?: fallbackServices ?: client.services
    val effectiveClient = remember(client, boundServices) { client.withServices(boundServices) }
    val galleryState = rememberServiceState(boundServices, effectiveClient.galleryTarget)
    val latestActivePack by rememberUpdatedState(activePack)

    var tabPaste by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<VsCodeMarketplaceThemeItem>>(emptyList()) }
    var cachedQuery by rememberSaveable { mutableStateOf<String?>(null) }
    var lastSearchFailed by remember { mutableStateOf(false) }
    var searching by remember { mutableStateOf(false) }
    var installingId by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var statusHint by remember { mutableStateOf<String?>(null) }
    var rawJson by rememberSaveable { mutableStateOf("") }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var searchSeq by remember { mutableIntStateOf(0) }
    var installJob by remember { mutableStateOf<Job?>(null) }
    var installSeq by remember { mutableIntStateOf(0) }

    val canSearch = boundServices.mayRead(effectiveClient.galleryTarget, manual = true)

    fun invalidateSearch() {
        searchSeq++
        searchJob?.cancel()
        searchJob = null
        searching = false
    }

    fun invalidateInstall() {
        installSeq++
        installJob?.cancel()
        installJob = null
        installingId = null
    }

    fun cancelAllAndDismiss() {
        invalidateSearch()
        invalidateInstall()
        onDismiss()
    }

    DisposableEffect(Unit) {
        onDispose {
            searchJob?.cancel()
            installJob?.cancel()
        }
    }

    ModalBottomSheet(
        onDismissRequest = ::cancelAllAndDismiss,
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
                    onClick = {
                        if (tabPaste) {
                            invalidateSearch()
                            invalidateInstall()
                            errorText = null
                            statusHint = null
                            tabPaste = false
                        }
                    },
                    label = { Text("Marketplace 搜索") },
                )
                FilterChip(
                    selected = tabPaste,
                    onClick = {
                        if (!tabPaste) {
                            invalidateSearch()
                            invalidateInstall()
                            errorText = null
                            statusHint = null
                            tabPaste = true
                        }
                    },
                    label = { Text("粘贴主题 JSON") },
                )
            }

            if (!tabPaste && (galleryState.issue != null || !canSearch)) {
                val base =
                    serverRetryHint(galleryState.retryAtMs)
                        ?: connectionProblem(galleryState.issue ?: ServiceIssue.CONNECTION)
                Text(
                    text = "$base 恢复联网后不会自动重发。",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            if (errorText != null) {
                Text(
                    text = errorText.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            } else if (statusHint != null) {
                Text(
                    text = statusHint.orEmpty(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
                        onValueChange = { next ->
                            if (next != query && searching) {
                                invalidateSearch()
                                statusHint = null
                            }
                            query = next
                        },
                        label = { Text("搜索主题（如 Tokyo Night、Dracula）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("marketplace-search-input"),
                    )
                    if (searching) {
                        OutlinedButton(
                            onClick = {
                                invalidateSearch()
                                statusHint = "已取消搜索"
                            },
                        ) {
                            Text("取消搜索")
                        }
                    } else {
                        Button(
                            enabled = canSearch && installingId == null,
                            onClick = {
                                val requestedQuery = query.trim()
                                val seq = ++searchSeq
                                searchJob?.cancel()
                                searching = true
                                errorText = null
                                statusHint = null
                                searchJob =
                                    scope.launch {
                                        try {
                                            val found = effectiveClient.searchThemes(requestedQuery, manual = true)
                                            if (!tabPaste && seq == searchSeq) {
                                                results = found
                                                cachedQuery = requestedQuery
                                                lastSearchFailed = false
                                                statusHint = if (found.isEmpty()) "未找到匹配的主题" else null
                                            }
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (error: Exception) {
                                            if (!tabPaste && seq == searchSeq) {
                                                lastSearchFailed = true
                                                errorText = error.message ?: "搜索失败，已保留之前的结果"
                                            }
                                        } finally {
                                            if (seq == searchSeq) {
                                                searching = false
                                                searchJob = null
                                            }
                                        }
                                    }
                            },
                        ) {
                            Text("搜索")
                        }
                    }
                }
                if (searching) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                    }
                }
                if (results.isNotEmpty()) {
                    val label = cachedQuery.orEmpty().ifBlank { "热门主题" }
                    val attribution =
                        when {
                            !canSearch || galleryState.issue != null || lastSearchFailed ->
                                "当前处于离线或商店异常，以下为上次「$label」的缓存结果（恢复联网后不会自动重发）。"
                            cachedQuery != null && cachedQuery != query.trim() ->
                                "当前仍显示「$label」的搜索结果，点「搜索」更新为新关键词。"
                            else ->
                                "「$label」的搜索结果（${results.size} 项）"
                        }
                    Text(
                        text = attribution,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                for (item in results) {
                    val itemTarget = remember(effectiveClient, item) { effectiveClient.downloadTarget(item) }
                    val itemState = rememberServiceState(boundServices, itemTarget)
                    val canDownload = boundServices.mayRead(itemTarget, manual = true)
                    val busy = installingId == item.extensionId
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 1)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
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
                            if (busy) {
                                OutlinedButton(
                                    onClick = {
                                        invalidateInstall()
                                        statusHint = "已取消下载，当前外观未变更"
                                    },
                                ) {
                                    Text("取消")
                                }
                            } else {
                                OutlinedButton(
                                    enabled = !searching && installingId == null && canDownload,
                                    onClick = {
                                        val snapshot = latestActivePack
                                        val seq = ++installSeq
                                        installJob?.cancel()
                                        installingId = item.extensionId
                                        errorText = null
                                        statusHint = null
                                        installJob =
                                            scope.launch {
                                                try {
                                                    val imported = effectiveClient.downloadAndImport(item, manual = true)
                                                    if (!tabPaste && seq == installSeq) {
                                                        if (latestActivePack != snapshot) {
                                                            errorText = "当前外观已变化，请重新获取预览"
                                                        } else {
                                                            onPreviewReady(
                                                                ThemeImport(
                                                                    snapshot = snapshot,
                                                                    packs = imported.foldedPacks,
                                                                    pending = null,
                                                                    imageMissing = false,
                                                                    scope = ThemeApplyScope.ColorOnly,
                                                                    origin = ThemeOrigin(ThemeOriginKind.Marketplace, item.publisher),
                                                                ),
                                                            )
                                                        }
                                                    }
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (error: Exception) {
                                                    if (!tabPaste && seq == installSeq) {
                                                        errorText = error.message ?: "下载或解析失败"
                                                    }
                                                } finally {
                                                    if (seq == installSeq) {
                                                        installingId = null
                                                        installJob = null
                                                    }
                                                }
                                            }
                                    },
                                ) {
                                    Text("预览")
                                }
                            }
                        }
                        if (itemState.issue != null && !canDownload) {
                            Text(
                                text = serverRetryHint(itemState.retryAtMs) ?: connectionProblem(itemState.issue),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
                if (installingId == "paste") {
                    OutlinedButton(
                        onClick = {
                            invalidateInstall()
                            statusHint = "已取消解析"
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("取消解析")
                    }
                } else {
                    Button(
                        enabled = rawJson.isNotBlank() && installingId == null,
                        onClick = {
                            val text = rawJson
                            val snapshot = latestActivePack
                            val seq = ++installSeq
                            installJob?.cancel()
                            installingId = "paste"
                            errorText = null
                            statusHint = null
                            installJob =
                                scope.launch {
                                    try {
                                        val parsed =
                                            withContext(Dispatchers.Default) {
                                                parsePastedThemeImport(text)
                                            }
                                        if (tabPaste && seq == installSeq) {
                                            if (latestActivePack != snapshot) {
                                                errorText = "当前外观已变化，请重新解析预览"
                                            } else {
                                                onPreviewReady(
                                                    ThemeImport(
                                                        snapshot = snapshot,
                                                        packs = parsed.archives.map { it.pack },
                                                        pending = null,
                                                        imageMissing = parsed.archives.first().imageMissing,
                                                        scope = parsed.scope,
                                                        origin = parsed.origin,
                                                    ),
                                                )
                                            }
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (error: Exception) {
                                        if (tabPaste && seq == installSeq) {
                                            errorText = error.message ?: HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
                                        }
                                    } finally {
                                        if (seq == installSeq) {
                                            installingId = null
                                            installJob = null
                                        }
                                    }
                                }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("解析并预览")
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
