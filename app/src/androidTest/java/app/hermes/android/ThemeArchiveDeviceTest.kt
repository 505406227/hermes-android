package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDarkBase
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperAreasState
import app.hermes.android.designsystem.HermesWallpaperKind
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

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
        ui.onNodeWithText("解析并应用").performScrollTo().performClick()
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
}
