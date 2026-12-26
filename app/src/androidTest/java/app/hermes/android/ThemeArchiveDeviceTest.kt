package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperAreasState
import app.hermes.android.designsystem.HermesWallpaperKind
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real Android preferences and JPEG codecs. No access to account preferences or the user's photo library. */
@RunWith(AndroidJUnit4::class)
class ThemeArchiveDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = "theme-test-${UUID.randomUUID()}"
    private val root = File(target.cacheDir, id).apply { check(mkdir()) }
    private val context =
        object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this

            override fun getNoBackupFilesDir(): File = root

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = target.getSharedPreferences("$id-$name", mode)
        }

    @After
    fun cleanUp() {
        target.deleteSharedPreferences("$id-${HermesThemePreferences.PREFS_NAME}")
        root.deleteRecursively()
    }

    private fun preparedPhoto(
        snapshot: HermesThemePackSpec,
        color: Int = Color.rgb(22, 87, 108),
    ): ThemeImport {
        val bitmap = Bitmap.createBitmap(96, 60, Bitmap.Config.ARGB_8888)
        val image =
            try {
                bitmap.eraseColor(color)
                context.wallpaperImages().prepare(bitmap)
            } finally {
                bitmap.recycle()
            }
        val pack =
            HermesThemePackSpec(
                themePack = HermesThemePack.Forest,
                themeMode = HermesThemeMode.Dark,
                darkBase = HermesDarkBase.PureBlack,
                botBubbleEnabled = true,
                fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                density = HermesDensity.Compact,
                bubbleShapeStyle = HermesBubbleShapeStyle.Tail,
                accent = AccentSelection.Custom("#327D6C"),
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = image.id,
                wallpaperAreas = HermesWallpaperAreasState(messages = false, settings = true),
                wallpaperBlur = 1,
                readingSize = HermesReadingSize.Roomy,
                wallpaperZoomPercent = 130,
                wallpaperFocusLeftPercent = 42,
                wallpaperFocusTopPercent = 85,
            )
        val archive = writeThemePack(pack, image.bytes)

        val imported = importThemePackFromBytes("local.zip", archive)
        return context.prepareThemeImport(imported, snapshot)
    }

    @Test
    fun galleryPreviewsThenAppliesAndReopensTheNormalizedPhotoAndFullTheme() {
        val preferences = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(preferences)
        val candidate = preparedPhoto(preferences.config)
        val imageId = requireNotNull(candidate.pending).id
        var visible by mutableStateOf(true)
        var notice by mutableStateOf("")
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                HermesAppTheme(preferences) {
                    if (visible) {
                        ThemeImportDialog(
                            candidate,
                            preferences.config,
                            onApply = { gallery.install(it.packs) },
                            onDismiss = { visible = false },
                            onNotice = { notice = it },
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("导入主题包").assertExists()
        assertNull(context.wallpaperImages().verified(imageId))
        assertTrue(gallery.installed.value.isEmpty())
        ui.onNodeWithText("应用").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { !visible }
        ui.runOnIdle {
            assertEquals("", notice)
            assertEquals(candidate.config.forInstallation(), preferences.config)
            assertEquals(preferences.config, gallery.installed.value.single())
            assertTrue(preferences.saveFavorite())
        }
        val restored = HermesThemePreferences.create(context)
        val installed = ThemeLibrary(restored).installed.value.single()
        assertEquals(candidate.config.forInstallation(), restored.config)
        assertEquals(restored.config, restored.favorite)
        assertEquals(restored.config, installed)
        assertEquals(imageId, installed.wallpaperSha256)
        assertNotNull(context.wallpaperImages().verified(imageId))
        val photo = requireNotNull(context.wallpaperImages().bitmap(imageId))
        try {
            assertEquals(96, photo.width)
            assertEquals(60, photo.height)
        } finally {
            photo.recycle()
        }
        assertFalse(
            restored.config
                .toManifestJson()
                .toString()
                .contains(imageId),
        )
    }

    @Test
    fun independentlyInstalledPicturesRemainReadableAfterReopenAndCleanup() {
        val preferences = HermesThemePreferences.create(context)
        val library = ThemeLibrary(preferences)
        val first = preparedPhoto(preferences.config)
        val second = preparedPhoto(preferences.config, Color.rgb(107, 48, 180))
        val images = context.wallpaperImages()
        for (candidate in listOf(first, second)) {
            images.save(requireNotNull(candidate.pending))
            assertTrue(library.install(candidate.packs))
        }
        val reopened = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(reopened)
        val installed = gallery.installed.value
        assertEquals(2, installed.size)
        val firstId = requireNotNull(first.pending).id
        val secondId = requireNotNull(second.pending).id
        assertFalse(firstId == secondId)
        images.prune(installed.mapNotNull { it.wallpaperSha256 }.toSet())
        assertNotNull(images.verified(firstId))
        assertNotNull(images.verified(secondId))
        assertTrue(gallery.select(installed.first()))
        assertTrue(gallery.removeInstalled(requireNotNull(installed.last().installedKey)))
        assertEquals(firstId, reopened.config.wallpaperSha256)
        assertNotNull(images.verified(firstId))
        assertEquals(reopened.config, HermesThemePreferences.create(context).config)
    }

    @Test
    fun pastedDarkThemeRetainsModeWhenReselectedFromGallery() {
        val preferences = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(preferences)
        val light = HermesThemePackSpec(themeMode = HermesThemeMode.Light)
        assertTrue(gallery.select(light))
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                HermesAppTheme(preferences, themeLibrary = gallery) {
                    val installed by gallery.installed.collectAsState()
                    ThemeGalleryScreen(
                        activePack = preferences.config,
                        installedPacks = installed,
                        onApplyPack = { gallery.select(it) },
                        onInstallPacks = { gallery.install(it) },
                        onRemoveInstalled = { gallery.removeInstalled(it) },
                        onBack = {},
                    )
                }
            }
        }
        ui.onNodeWithText("VS Code 商店").performClick()
        ui.onNodeWithText("粘贴主题 JSON").performClick()
        val raw = """{"name":"Test Night","type":"dark","colors":{"editor.background":"#151617"}}"""
        ui.onNodeWithTag("theme-paste-json").performTextReplacement(raw)
        ui.onNodeWithText("解析并预览").performScrollTo().performClick()
        ui.waitUntil(timeoutMillis = 10_000) {
            runCatching { ui.onNodeWithText("导入主题包").assertExists() }.isSuccess
        }
        assertTrue(gallery.installed.value.isEmpty())
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle {
            assertTrue(gallery.installed.value.isEmpty())
            assertEquals(light, preferences.config)
        }
        ui.onNodeWithText("解析并预览").performScrollTo().performClick()
        ui.waitUntil(timeoutMillis = 10_000) {
            runCatching { ui.onNodeWithText("导入主题包").assertExists() }.isSuccess
        }
        ui.onNodeWithText("应用").performClick()
        ui.waitUntil(timeoutMillis = 10_000) { gallery.installed.value.isNotEmpty() }
        val installed = gallery.installed.value.single()
        val row = ui.onNodeWithTag("theme-installed-${installed.installedKey}")
        row.performScrollTo().assertIsSelected()
        ui.runOnIdle {
            assertEquals(HermesThemeMode.Dark, preferences.config.themeMode)
            assertTrue(gallery.select(light))
        }
        row.assertIsNotSelected().performClick()
        ui.runOnIdle {
            assertEquals(HermesThemeMode.Dark, preferences.config.themeMode)
            assertEquals(installed, preferences.config)
        }
        assertEquals(installed, HermesThemePreferences.create(context).config)
    }

    @Test
    fun staleImportAndRejectedFormatNeverOverwriteTheNewerSelection() {
        val preferences = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(preferences)
        val candidate = preparedPhoto(preferences.config)
        var visible by mutableStateOf(true)
        var notice by mutableStateOf("")
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                HermesAppTheme(preferences) {
                    if (visible) {
                        ThemeImportDialog(
                            candidate,
                            preferences.config,
                            onApply = { gallery.install(it.packs) },
                            onDismiss = { visible = false },
                            onNotice = { notice = it },
                        )
                    }
                }
            }
        }
        ui.runOnIdle { preferences.useAppearance(HermesThemePackSpec(themePack = HermesThemePack.Paper)) }
        ui.onNodeWithText("应用").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { !visible }
        assertTrue(notice.contains("已变化"))
        val invalid =
            JSONObject()
                .put("format", "hermes-mobile-theme")
                .put("version", 1)
                .put("colors", JSONObject().put("editor.background", "#232323"))
                .toString()
        val error = runCatching { importThemePackFromBytes("old.json", invalid.encodeToByteArray()) }.exceptionOrNull()
        assertEquals(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, error?.message)
        assertEquals(HermesThemePack.Paper, HermesThemePreferences.create(context).config.themePack)
        assertTrue(gallery.installed.value.isEmpty())
        assertNull(context.wallpaperImages().verified(requireNotNull(candidate.pending).id))
    }

    @Test
    fun wallpaperEditorStaysOpenWhenExternalThemeChangesAndRefusesStaleApply() {
        val preferences = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(preferences)
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                HermesAppTheme(preferences, themeLibrary = gallery) {
                    ProfileSettingsAppearance(
                        onBack = {},
                        preferences = preferences,
                        themeLibrary = gallery,
                    )
                }
            }
        }
        ui.onNodeWithText("背景壁纸").performScrollTo().performClick()
        ui.onNodeWithText("应用").assertExists()
        ui.runOnIdle {
            assertTrue(preferences.useAppearance(HermesThemePackSpec(themePack = HermesThemePack.Paper)))
        }
        ui.onNodeWithText("应用").assertExists()
        ui.onNodeWithText("应用").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) {
            runCatching { ui.onNodeWithText("外观已变化或保存失败，请取消后重试").assertExists() }.isSuccess
        }
        assertEquals(HermesThemePack.Paper, preferences.config.themePack)
    }

    @Test
    fun colorOnlyThemePreservesEditedReadingAndWallpaperOnReselectAndSupportsSafeRemovalUndo() {
        val preferences = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(preferences)
        ui.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                HermesAppTheme(preferences, themeLibrary = gallery) {
                    ProfileSettingsAppearance(
                        onBack = {},
                        preferences = preferences,
                        themeLibrary = gallery,
                    )
                }
            }
        }
        ui.onNodeWithText("VS Code 商店").performClick()
        ui.onNodeWithText("粘贴主题 JSON").performClick()
        val raw = """{"name":"Night Ink","type":"dark","colors":{"editor.background":"#10131A","editor.foreground":"#E2E8F0"}}"""
        ui.onNodeWithTag("theme-paste-json").performTextReplacement(raw)
        ui.onNodeWithText("解析并预览").performScrollTo().performClick()
        ui.waitUntil(timeoutMillis = 10_000L) {
            runCatching { ui.onNodeWithText("来源：粘贴 JSON").assertExists() }.isSuccess
        }
        ui.onNodeWithText("仅应用配色与明暗模式，保留你的字号、字体、动效与壁纸。").assertExists()
        ui.onNodeWithText("应用").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { gallery.installedEntries.value.isNotEmpty() }
        val entry = gallery.installedEntries.value.single()
        assertEquals(ThemeApplyScope.ColorOnly, entry.scope)
        assertEquals(ThemeOrigin(ThemeOriginKind.PastedJson), entry.origin)

        ui.runOnIdle {
            assertTrue(
                preferences.useAppearance(
                    preferences.config.copy(
                        readingSize = HermesReadingSize.Large,
                        fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                        wallpaperKind = HermesWallpaperKind.Mist,
                    ),
                ),
            )
            assertTrue(gallery.select(preferences.config.withThemePack(HermesThemePack.Paper)))
        }
        ui.onNodeWithTag("theme-installed-${entry.key}").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(HermesThemeMode.Dark, preferences.config.themeMode)
            assertEquals(HermesReadingSize.Large, preferences.config.readingSize)
            assertEquals(HermesFontFamilyMode.NotoSerif, preferences.config.fontFamilyMode)
            assertEquals(HermesWallpaperKind.Mist, preferences.config.wallpaperKind)
        }

        ui.onNodeWithText("撤销").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(preferences.config.isBuiltin(HermesThemePack.Paper))
        }

        ui.onNodeWithTag("theme-installed-${entry.key}").performScrollTo().performClick()
        ui.onNodeWithText("移除").performScrollTo().performClick()
        ui.onNodeWithText("移除正在使用的主题").assertExists()
        ui.onNodeWithText("移除并切回窗光").performClick()
        ui.runOnIdle {
            assertTrue(gallery.installedEntries.value.isEmpty())
            assertTrue(preferences.config.isBuiltin(HermesThemePack.Window))
            assertEquals(HermesReadingSize.Large, preferences.config.readingSize)
            assertEquals(HermesWallpaperKind.Mist, preferences.config.wallpaperKind)
        }

        ui.onNodeWithText("撤销").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(entry), gallery.installedEntries.value)
            assertEquals(HermesThemeMode.Dark, preferences.config.themeMode)
            assertEquals(HermesReadingSize.Large, preferences.config.readingSize)
            assertEquals(HermesWallpaperKind.Mist, preferences.config.wallpaperKind)
        }
    }

    @Test
    fun marketplaceConcurrencyInvalidatesStaleSearchAndTabSwitchAndPreservesOfflineCache() {
        val preferences = HermesThemePreferences.create(context)
        val gallery = ThemeLibrary(preferences)
        val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
        val routes = MutableStateFlow(wifi)
        val services = ServiceAvailability(routes = routes)
        val requestCount = AtomicInteger(0)
        val tokyoEntered = CountDownLatch(1)
        val tokyoRelease = CountDownLatch(1)
        val holdNextSearch = AtomicInteger(0)
        val heldSearchEntered = CountDownLatch(1)
        val heldSearchRelease = CountDownLatch(1)
        val vsixEntered = CountDownLatch(1)
        val vsixRelease = CountDownLatch(1)
        val holdVsix = AtomicInteger(1)

        val multiVsixBytes =
            ByteArrayOutputStream()
                .also { out ->
                    ZipOutputStream(out).use { zip ->
                        zip.putNextEntry(ZipEntry("extension/package.json"))
                        zip.write(
                            """
                            {
                              "publisher": "dracula-theme",
                              "name": "theme-dracula",
                              "displayName": "Dracula Pack",
                              "contributes": {
                                "themes": [
                                  { "label": "Dracula Classic", "uiTheme": "vs-dark", "path": "./classic.json" },
                                  { "label": "Dracula Soft", "uiTheme": "vs-dark", "path": "./soft.json" }
                                ]
                              }
                            }
                            """.trimIndent().encodeToByteArray(),
                        )
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("extension/classic.json"))
                        zip.write("""{"colors":{"editor.background":"#282A36","editor.foreground":"#F8F8F2"}}""".encodeToByteArray())
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("extension/soft.json"))
                        zip.write("""{"colors":{"editor.background":"#2E303E","editor.foreground":"#F8F8F2"}}""".encodeToByteArray())
                        zip.closeEntry()
                    }
                }.toByteArray()

        fun galleryJson(
            id: String,
            name: String,
            publisher: String,
        ) = JSONObject()
            .put(
                "results",
                JSONArray().put(
                    JSONObject().put(
                        "extensions",
                        JSONArray().put(
                            JSONObject()
                                .put("extensionName", id)
                                .put("displayName", name)
                                .put("shortDescription", "Synthetic theme")
                                .put("publisher", JSONObject().put("publisherName", publisher))
                                .put(
                                    "versions",
                                    JSONArray().put(
                                        JSONObject()
                                            .put("version", "1.0.0")
                                            .put(
                                                "files",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("assetType", "Microsoft.VisualStudio.Services.VSIXPackage")
                                                        .put("source", "https://marketplace.test/theme.vsix"),
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                    ),
                ),
            ).toString()

        val fakeHttp =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    requestCount.incrementAndGet()
                    val url = chain.request().url.toString()
                    if (url.endsWith("/theme.vsix")) {
                        if (holdVsix.getAndSet(0) == 1) {
                            vsixEntered.countDown()
                            vsixRelease.await(5, TimeUnit.SECONDS)
                        }
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(multiVsixBytes.toResponseBody("application/octet-stream".toMediaType()))
                            .build()
                    } else {
                        val buffer = okio.Buffer()
                        chain.request().body?.writeTo(buffer)
                        val bodyText = buffer.readUtf8()
                        if (holdNextSearch.getAndSet(0) == 1) {
                            heldSearchEntered.countDown()
                            heldSearchRelease.await(5, TimeUnit.SECONDS)
                        }
                        val payload =
                            if (bodyText.contains("Tokyo")) {
                                tokyoEntered.countDown()
                                tokyoRelease.await(5, TimeUnit.SECONDS)
                                galleryJson("tokyo-night", "Tokyo Night", "enkia")
                            } else {
                                galleryJson("theme-dracula", "Dracula Pack", "dracula-theme")
                            }
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(payload.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }.build()

        val client =
            VsCodeMarketplaceClient(
                http = fakeHttp,
                galleryEndpoint = "https://marketplace.test/extensionquery".toHttpUrl(),
                services = services,
            )

        ui.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                HermesAppTheme(preferences, themeLibrary = gallery) {
                    val entries by gallery.installedEntries.collectAsState()
                    ThemeGalleryScreen(
                        activePack = preferences.config,
                        installedPacks = entries.map { it.spec },
                        installedEntries = entries,
                        onApplyPack = { gallery.select(it) },
                        onSelectEntry = { gallery.selectEntry(it) },
                        onInstallPacks = { gallery.install(it) },
                        onRemoveInstalled = { gallery.removeInstalled(it) },
                        onBack = {},
                        marketplaceClient = client,
                        services = services,
                    )
                }
            }
        }

        ui.onNodeWithText("VS Code 商店").performClick()
        val input = ui.onNodeWithTag("marketplace-search-input")
        input.performClick()
        input.performTextReplacement("draft")
        input.performImeAction()
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.runOnIdle { assertEquals(0, requestCount.get()) }
        // 1. Start search A ("Tokyo"), edit query to "Dracula" before A resolves -> A never overwrites UI.
        ui.onNodeWithTag("marketplace-search-input").performTextReplacement("Tokyo")
        ui.onNodeWithText("搜索").performClick()
        assertTrue(tokyoEntered.await(5, TimeUnit.SECONDS))
        assertEquals(1, requestCount.get())
        ui.onNodeWithTag("marketplace-search-input").performTextReplacement("Dracula")
        tokyoRelease.countDown()
        ui.waitForIdle()
        ui.onNodeWithText("Tokyo Night").assertDoesNotExist()

        // 2. Search "Dracula" succeeds with clear attribution.
        ui.onNodeWithText("搜索").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) {
            runCatching { ui.onNodeWithText("Dracula Pack").assertExists() }.isSuccess
        }
        ui.onNodeWithText("「Dracula」的搜索结果（1 项）").assertExists()

        // 3. While a new search is in flight, old result's Preview button is disabled.
        holdNextSearch.set(1)
        ui.onNodeWithText("搜索").performClick()
        assertTrue(heldSearchEntered.await(5, TimeUnit.SECONDS))
        ui.onNodeWithText("预览").assertIsNotEnabled()
        ui.onNodeWithText("取消搜索").performClick()
        heldSearchRelease.countDown()
        ui.onNodeWithText("预览").assertIsEnabled()

        // 4. Start VSIX download, switch to Paste JSON tab, release -> preview dialog must not leak onto Paste tab.
        ui.onNodeWithText("预览").performClick()
        assertTrue(vsixEntered.await(5, TimeUnit.SECONDS))
        ui.onNodeWithText("粘贴主题 JSON").performClick()
        vsixRelease.countDown()
        ui.waitForIdle()
        ui.onNodeWithText("导入主题包").assertDoesNotExist()

        // 5. Going offline preserves cached results with attribution; coming back online never auto-replays.
        ui.onNodeWithText("Marketplace 搜索").performClick()
        val countBeforeOffline = requestCount.get()
        ui.runOnIdle { routes.value = NetworkEnvironment(RouteKind.NONE) }
        ui.onNodeWithText("搜索").assertIsNotEnabled()
        ui.onNodeWithText("Dracula Pack").assertExists()
        ui.onNodeWithText("当前处于离线或商店异常，以下为上次「Dracula」的缓存结果（恢复联网后不会自动重发）。").assertExists()
        ui.runOnIdle { routes.value = wifi }
        ui.waitForIdle()
        assertEquals(countBeforeOffline, requestCount.get())

        // 6. Open multi-variant preview, cancel keeps Dracula results, then apply variant #2.
        ui.onNodeWithText("预览").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) {
            runCatching { ui.onNodeWithText("导入主题包").assertExists() }.isSuccess
        }
        ui.onNodeWithText("来源：商店 · dracula-theme").assertExists()
        ui.onNodeWithTag("theme-import-candidate-1").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("Dracula Pack").assertExists()
        assertTrue(gallery.installedEntries.value.isEmpty())

        ui.onNodeWithText("预览").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) {
            runCatching { ui.onNodeWithText("导入主题包").assertExists() }.isSuccess
        }
        ui.onNodeWithTag("theme-import-candidate-1").performClick()
        ui.onNodeWithText("应用").performClick()
        ui.waitUntil(timeoutMillis = 10_000L) { gallery.installedEntries.value.isNotEmpty() }
        assertEquals("Dracula Soft", preferences.config.displayName)
        assertEquals(
            ThemeOrigin(ThemeOriginKind.Marketplace, "dracula-theme"),
            gallery.installedEntries.value
                .first()
                .origin,
        )
    }

    @Test
    fun chatPreviewRespectsDisabledWallpaperAreaAndUsesRealCodeSyntax() {
        val plainSpec = HermesThemePackSpec(themePack = HermesThemePack.Window, wallpaperKind = HermesWallpaperKind.Plain)
        val disabledChatSpec =
            HermesThemePackSpec(
                themePack = HermesThemePack.Window,
                wallpaperKind = HermesWallpaperKind.Mist,
                wallpaperAreas = HermesWallpaperAreasState(chat = false, messages = true),
            )
        val rawCustomBg = 0xFFAA00FF.toInt()
        val customDarkTokens = HermesThemePack.Window.skin(true).copy(bgCode = rawCustomBg)
        val pureBlackSpec =
            HermesThemePackSpec(
                themePack = HermesThemePack.Window,
                themeMode = HermesThemeMode.Dark,
                darkBase = HermesDarkBase.PureBlack,
                customDark = customDarkTokens,
            )
        var showPureBlackCode by mutableStateOf(false)
        var expectedCodeBg = 0
        ui.setContent {
            if (!showPureBlackCode) {
                HermesTheme(plainSpec) {
                    Box(Modifier.size(320.dp, 260.dp)) {
                        AppearanceChatPreview(appearance = plainSpec, modifier = Modifier.testTag("preview-plain"))
                    }
                }
                HermesTheme(disabledChatSpec) {
                    Box(Modifier.size(320.dp, 260.dp)) {
                        AppearanceChatPreview(appearance = disabledChatSpec, modifier = Modifier.testTag("preview-disabled-chat"))
                    }
                }
            } else {
                HermesTheme(pureBlackSpec) {
                    val semantic = LocalHermesSemanticColors.current
                    SideEffect { expectedCodeBg = semantic.codeSyntax.container.toArgb() }
                    Box(Modifier.fillMaxWidth()) {
                        AppearanceChatPreview(appearance = pureBlackSpec, showCodeSample = true)
                    }
                }
            }
        }
        val plainBitmap = ui.onNodeWithTag("preview-plain").captureToImage().asAndroidBitmap()
        val disabledBitmap = ui.onNodeWithTag("preview-disabled-chat").captureToImage().asAndroidBitmap()
        assertEquals(plainBitmap.getPixel(16, 16), disabledBitmap.getPixel(16, 16))
        assertEquals(
            plainBitmap.getPixel(plainBitmap.width - 16, plainBitmap.height - 16),
            disabledBitmap.getPixel(disabledBitmap.width - 16, disabledBitmap.height - 16),
        )
        ui.onNodeWithText("已同步").assertDoesNotExist()

        ui.runOnIdle { showPureBlackCode = true }
        val codeBitmap = ui.onNodeWithTag("theme-preview-code").captureToImage().asAndroidBitmap()
        // Sample inside the 16.dp rounded corner (top-center padding band, clear of corner cutout and glyphs).
        val renderedBg = codeBitmap.getPixel(codeBitmap.width / 2, 4)
        assertEquals(expectedCodeBg, renderedBg)
        assertNotEquals(rawCustomBg, renderedBg)
        ui.onNodeWithText("已同步").assertDoesNotExist()
    }
}
