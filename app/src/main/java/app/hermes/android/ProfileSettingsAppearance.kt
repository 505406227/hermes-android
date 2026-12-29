package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

private data class AppearanceUndo(
    val previousConfig: HermesThemePackSpec,
    val removedEntry: InstalledThemeEntry? = null,
)

internal fun safeWallpaperPruneKeepSet(
    preferences: HermesThemePreferences?,
    themeLibrary: ThemeLibrary?,
    extraKeep: Set<String> = emptySet(),
): Set<String>? {
    if (preferences == null || themeLibrary == null) return null
    if (preferences.hasCorruptStoredManifest() || themeLibrary.hasCorruptInstalledManifest()) return null
    return buildSet {
        preferences.config.wallpaperSha256?.let(::add)
        preferences.favorite?.wallpaperSha256?.let(::add)
        themeLibrary.installedEntries.value.forEach { entry ->
            entry.spec.wallpaperSha256?.let(::add)
        }
        addAll(extraKeep)
    }
}

@Composable
internal fun ProfileSettingsAppearance(
    onBack: () -> Unit,
    preferences: HermesThemePreferences? = LocalHermesThemePreferences.current,
    themeLibrary: ThemeLibrary? = LocalThemeLibrary.current,
    transfer: RouteFocus.ThemeTransfer? = null,
    onCopyText: ((String) -> Unit)? = null,
    onOpenStorageUsage: (() -> Unit)? = null,
    marketplaceClient: VsCodeMarketplaceClient = VsCodeMarketplaceClient.shared,
) {
    val ambientAppearance = LocalHermesAppearance.current
    var fallbackConfig by remember(ambientAppearance) { mutableStateOf(ambientAppearance) }
    val activeConfig = preferences?.config ?: fallbackConfig
    var undo by retain { mutableStateOf<AppearanceUndo?>(null) }
    var feedback by remember { mutableStateOf("") }
    var showWallpaperEditor by rememberSaveable { mutableStateOf(false) }
    var wallpaperOriginal by retain { mutableStateOf<HermesThemePackSpec?>(null) }
    var importing by remember { mutableStateOf<HermesThemePackSpec?>(null) }
    var importPreview by remember { mutableStateOf<ThemeImport?>(null) }
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val publicServices = rememberPublicServices()
    val favorite = preferences?.favorite
    val installedEntries =
        themeLibrary
            ?.installedEntries
            ?.collectAsState()
            ?.value
            .orEmpty()
    val installed = remember(installedEntries) { installedEntries.map { it.spec } }
    val safeKeep =
        safeWallpaperPruneKeepSet(
            preferences = preferences,
            themeLibrary = themeLibrary,
            extraKeep =
                setOfNotNull(
                    activeConfig.wallpaperSha256,
                    favorite?.wallpaperSha256,
                    undo?.previousConfig?.wallpaperSha256,
                    undo?.removedEntry?.spec?.wallpaperSha256,
                ) + installed.mapNotNull { it.wallpaperSha256 },
        )
    LaunchedEffect(safeKeep, app) {
        if (safeKeep == null) return@LaunchedEffect
        // Leave the current editing session's unsaved choices alone.
        withContext(Dispatchers.IO) { app.wallpaperImages().prune(safeKeep, System.currentTimeMillis() - 24L * 3600 * 1000) }
    }

    fun currentConfig(): HermesThemePackSpec = preferences?.config ?: fallbackConfig

    fun applyTheme(
        next: HermesThemePackSpec,
        allowUndo: Boolean = true,
        install: Boolean = false,
    ): Boolean {
        val previous = currentConfig()
        if (next == previous && !install) return true
        if (preferences == null) {
            fallbackConfig = next
        } else {
            val saved = if (install && themeLibrary != null) themeLibrary.install(listOf(next)) else preferences.useAppearance(next)
            if (!saved) {
                feedback = "未能保存更改，已保留之前的外观"
                return false
            }
        }
        undo = if (allowUndo && currentConfig() != previous) AppearanceUndo(previous) else null
        feedback = ""
        return true
    }

    fun installImport(candidate: ThemeImport): Boolean {
        val entries = candidate.toInstalledEntries()
        if (entries.isEmpty()) return false
        val previous = currentConfig()
        val saved =
            if (preferences == null) {
                fallbackConfig = entries.first().applyTo(previous)
                true
            } else if (themeLibrary != null) {
                themeLibrary.installEntries(entries)
            } else {
                preferences.useAppearance(entries.first().applyTo(previous))
            }
        if (!saved) {
            feedback = "未能安装主题，已保留当前外观"
            return false
        }
        undo = if (currentConfig() != previous) AppearanceUndo(previous) else null
        feedback = "已导入并应用主题：${entries.first().spec.displayName}"
        return true
    }

    fun installPacks(packs: List<HermesThemePackSpec>): Boolean {
        if (packs.isEmpty()) return false
        return installImport(
            ThemeImport(
                snapshot = currentConfig(),
                packs = packs,
                pending = null,
                imageMissing = false,
                scope = ThemeApplyScope.FullPack,
                origin = ThemeOrigin(ThemeOriginKind.LocalPack),
            ),
        )
    }

    val hasActivityResultRegistry = LocalActivityResultRegistryOwner.current != null
    val importLauncher =
        if (hasActivityResultRegistry) {
            rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                val snapshot = importing
                if (uri == null || snapshot == null) {
                    importing = null
                    return@rememberLauncherForActivityResult
                }
                scope.launch {
                    try {
                        val candidate =
                            withContext(Dispatchers.IO) {
                                require(uri.scheme == "content")
                                val (fileName, bytes) = readDocumentBytesBounded(app, uri, VSIX_MAX_ARCHIVE_BYTES)
                                app.prepareThemeImport(parseLocalThemeImport(fileName, bytes), snapshot)
                            }
                        if (currentConfig() == snapshot) {
                            importPreview = candidate
                        } else {
                            feedback = "当前外观已变化，请重新导入"
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val unsupported = HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE
                        feedback = if (error.message == unsupported) unsupported else "无法导入主题，请检查文件格式及壁纸内容"
                    } finally {
                        importing = null
                    }
                }
            }
        } else {
            null
        }

    val startImportFile: () -> Unit = {
        if (importing == null && importPreview == null) {
            importing = currentConfig()
            val launcher = importLauncher
            if (launcher == null) {
                importing = null
                feedback = "当前设备无法打开系统文件选择器"
            } else {
                safeLaunchActivityContract(
                    onLaunch = { launcher.launch(arrayOf("*/*")) },
                    onUnavailable = {
                        importing = null
                        feedback = "当前设备无法打开系统文件选择器"
                    },
                )
            }
        }
    }

    val copyManifest: (HermesThemePackSpec) -> Unit = { spec ->
        val json = spec.toManifestJson().toString(2)
        if (onCopyText != null) {
            onCopyText(json)
            feedback = "已复制主题配置（不含图片）"
        } else {
            val copied =
                runCatching {
                    val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@runCatching false
                    manager.setPrimaryClip(ClipData.newPlainText("Hermes theme", json))
                    true
                }.getOrDefault(false)
            feedback = if (copied) "已复制主题配置（不含图片）" else "未能复制主题配置"
        }
    }

    ThemeGalleryScreen(
        activePack = activeConfig,
        installedPacks = installed,
        installedEntries = installedEntries,
        onApplyPack = { pack -> applyTheme(pack, allowUndo = true) },
        onSelectEntry = { entry -> applyTheme(entry.applyTo(currentConfig()), allowUndo = true) },
        onInstallPacks = { packs -> installPacks(packs) },
        onInstallPacksResult = ::installPacks,
        onInstallImport = ::installImport,
        onRemoveInstalled = { id ->
            val removed = installedEntries.firstOrNull { it.key == id }
            val previous = currentConfig()
            val wasActive = previous.installedKey == id
            if (themeLibrary?.removeInstalled(id) == true) {
                undo = AppearanceUndo(previous, removed)
                val name = removed?.spec?.displayName ?: "主题"
                feedback =
                    if (wasActive) {
                        "已移除「$name」，配色已切回「窗光」，可点撤销恢复"
                    } else {
                        "已移除「$name」，可点撤销恢复"
                    }
            } else {
                feedback = "未能移除主题"
            }
        },
        onBack = onBack,
        onExportThemePack = copyManifest,
        onImportThemePackFile = startImportFile,
        onOpenStorageUsage = onOpenStorageUsage,
        marketplaceClient = remember(marketplaceClient, publicServices) { marketplaceClient.withServices(publicServices) },
        transfer = transfer,
        favoritePack = favorite,
        canUndo = undo != null,
        feedback = feedback,
        onUndo = {
            val pending = undo ?: return@ThemeGalleryScreen
            val removed = pending.removedEntry
            if (removed != null && themeLibrary != null) {
                if (themeLibrary.restoreInstalled(removed, activeConfig = pending.previousConfig)) {
                    undo = null
                    feedback = "已恢复「${removed.spec.displayName}」"
                } else {
                    feedback = "未能恢复已移除的主题"
                }
            } else if (applyTheme(pending.previousConfig, allowUndo = false)) {
                feedback = "已撤销上次外观更改"
            }
        },
        onSaveFavorite =
            if (preferences != null) {
                {
                    feedback = if (preferences.saveFavorite()) "已保存为我的主题" else "未能保存主题，请重试"
                }
            } else {
                null
            },
        onResetDefault = { applyTheme(HermesThemePackSpec(), allowUndo = true) },
        onOpenWallpaper = {
            wallpaperOriginal = currentConfig()
            showWallpaperEditor = true
        },
        onFeedback = { feedback = it },
        services = publicServices,
    )

    if (showWallpaperEditor) {
        val original = wallpaperOriginal ?: activeConfig.also { wallpaperOriginal = it }
        WallpaperEditor(
            original = original,
            onDismiss = {
                showWallpaperEditor = false
                wallpaperOriginal = null
            },
            onApply = { draft ->
                if (original == currentConfig() && applyTheme(draft, allowUndo = true)) {
                    showWallpaperEditor = false
                    wallpaperOriginal = null
                    true
                } else {
                    false
                }
            },
        )
    }

    importPreview?.let { candidate ->
        ThemeImportDialog(
            candidate = candidate,
            active = activeConfig,
            onApply = { it.snapshot == currentConfig() && installImport(it) },
            onDismiss = { importPreview = null },
            onNotice = { feedback = it },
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
    val effectiveDark = spec.themeMode.resolveDark(isSystemInDarkTheme())
    SettingsControlSection("明暗模式") {
        SettingsChoiceLine(HermesThemeMode.entries, spec.themeMode, { it.label }) {
            apply(spec.copy(themeMode = it))
        }
    }
    SettingsControlSection("深色底色") {
        SettingsChoiceLine(HermesDarkBase.entries, spec.darkBase, { it.label }) {
            apply(spec.copy(darkBase = it))
        }
        if (!effectiveDark) {
            Text(
                text = "深色模式下生效",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun ThemeReadingControls(
    spec: HermesThemePackSpec,
    apply: (HermesThemePackSpec) -> Unit,
    includeReadingSize: Boolean = true,
    includeFontFamily: Boolean = true,
) {
    SettingsControlSection("内容密度") {
        SettingsChoiceLine(HermesDensity.entries, spec.density, { it.label }) {
            apply(spec.copy(density = it))
        }
    }
    if (includeFontFamily) {
        SettingsControlSection("字体") {
            SettingsChoiceLine(HermesFontFamilyMode.entries, spec.fontFamilyMode, { it.label }) {
                apply(spec.copy(fontFamilyMode = it))
            }
        }
    }
    if (includeReadingSize) {
        SettingsControlSection("消息字号") {
            ReadingSizePicker(spec.readingSize) { apply(spec.copy(readingSize = it)) }
        }
    }
    SettingsControlSection("气泡形状") {
        SettingsChoiceLine(HermesBubbleShapeStyle.entries, spec.bubbleShapeStyle, { it.label }) {
            apply(spec.copy(bubbleShapeStyle = it))
        }
    }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        ProfileSettingSwitch(
            title = "为助手回复显示气泡",
            checked = spec.botBubbleEnabled,
            onCheckedChange = { apply(spec.copy(botBubbleEnabled = it)) },
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        ProfileSettingSwitch(
            title = "减少动态效果",
            checked = spec.reduceMotion,
            onCheckedChange = { apply(spec.copy(reduceMotion = it)) },
        )
    }
}
