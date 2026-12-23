package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.ui.graphics.toArgb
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
import app.hermes.android.designsystem.resolveHermesColorScheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

class ThemeLibraryTest {
    @Test
    fun oklchRoundTripPreservesSrgbColorsWithinOneBit() {
        val samples =
            listOf(
                0xFF000000.toInt(),
                0xFFFFFFFF.toInt(),
                0xFF7F7F7F.toInt(),
                0xFF2B59C3.toInt(),
                0xFFC04D26.toInt(),
                0xFF236B43.toInt(),
                0xFF8839EF.toInt(),
                0xFFF59E0B.toInt(),
                0xFF1E1E2E.toInt(),
            )
        for (argb in samples) {
            val back = oklchToArgb(argbToOklch(argb))
            val dr = abs(((argb ushr 16) and 0xFF) - ((back ushr 16) and 0xFF))
            val dg = abs(((argb ushr 8) and 0xFF) - ((back ushr 8) and 0xFF))
            val db = abs((argb and 0xFF) - (back and 0xFF))
            assertTrue("R delta $dr for ${formatHexRgb(argb)} -> ${formatHexRgb(back)}", dr <= 1)
            assertTrue("G delta $dg for ${formatHexRgb(argb)} -> ${formatHexRgb(back)}", dg <= 1)
            assertTrue("B delta $db for ${formatHexRgb(argb)} -> ${formatHexRgb(back)}", db <= 1)
        }
    }

    @Test
    fun retintThemeShiftsHuePreservesPolarityAndEnforcesContrast() {
        val baseDark = HermesThemePack.Window.skin(true)
        val retintedDark = retintTheme(baseDark, AccentSelection.Preset(AccentSwatch.VIOLET), isDark = true)
        assertTrue(argbToOklch(retintedDark.bgPrimary).l < 0.25)
        assertTrue(contrastRatio(retintedDark.textPrimary, retintedDark.bgPrimary) >= 7.0)
        assertTrue(contrastRatio(retintedDark.accentOnPrimary, retintedDark.accentPrimary) >= 4.5)
        assertNotEquals(baseDark.accentPrimary, retintedDark.accentPrimary)

        val baseLight = HermesThemePack.Window.skin(false)
        val retintedCustom = retintTheme(baseLight, AccentSelection.Custom("#0F766E"), isDark = false)
        assertTrue(argbToOklch(retintedCustom.bgPrimary).l > 0.90)
        assertTrue(contrastRatio(retintedCustom.textPrimary, retintedCustom.bgPrimary) >= 7.0)
        assertTrue(contrastRatio(retintedCustom.accentOnPrimary, retintedCustom.accentPrimary) >= 4.5)

        val monoDark = retintTheme(baseDark, AccentSelection.Preset(AccentSwatch.MONO), isDark = true)
        assertTrue(argbToOklch(monoDark.bgPrimary).c <= 0.01)
    }

    @Test
    fun onlyTheFourDesignPalettesSupplyNativeAndCustomColorDefaults() {
        assertEquals(listOf("window", "paper", "forest", "dynamic"), HermesThemePack.entries.map { it.tokenKey })
        for (palette in HermesThemePack.entries) {
            val light = palette.skin(false)
            val dark = palette.skin(true)
            assertTrue("Light bg should be light for $palette", argbToOklch(light.bgPrimary).l > 0.85)
            assertTrue("Dark bg should be dark for $palette", argbToOklch(dark.bgPrimary).l < 0.35)
            assertTrue("Light text contrast low for $palette", contrastRatio(light.textPrimary, light.bgPrimary) >= 4.5)
            assertTrue("Dark text contrast low for $palette", contrastRatio(dark.textPrimary, dark.bgPrimary) >= 4.5)
        }
    }

    @Test
    fun canonicalSkinHasExact42TokensAndRoundTripsYamlAndEnforcesCssCap() {
        assertEquals(42, ThemeColorTokens.CANONICAL_KEYS.size)
        assertEquals(
            42,
            HermesThemePack.Paper
                .skin(true)
                .toTokenMap()
                .size,
        )

        val skin =
            CanonicalSkinDocument(
                name = "atelier",
                etag = "etag-v1",
                brandingTitle = "Atelier Studio",
                spinnerStyle = "dots",
                lightColors = HermesThemePack.Forest.skin(false).toTokenMap(),
                darkColors = HermesThemePack.Forest.skin(true).toTokenMap(),
                customCss = ".chat { letter-spacing: 0.01em; }",
            )
        val yaml = skin.toCanonicalYaml()
        val parsed = CanonicalSkinDocument.parseYaml(yaml)
        assertEquals("atelier", parsed.name)
        assertEquals("etag-v1", parsed.etag)
        assertEquals("Atelier Studio", parsed.brandingTitle)
        assertEquals(42, parsed.lightColors.size)
        assertEquals(42, parsed.darkColors.size)
        assertEquals(skin.darkColors["accent_primary"], parsed.darkColors["accent_primary"])
        assertTrue(parsed.customCss.orEmpty().contains("letter-spacing"))

        val oversizedCss = "a".repeat(MAX_SKIN_CUSTOM_CSS_BYTES + 1)
        val failed = runCatching { CanonicalSkinDocument(name = "big", etag = null, customCss = oversizedCss) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun officialPalettesAndAllDarkBasesUseTheSameSchemeInGalleryAndInTheApp() {
        for (palette in HermesThemePack.entries) {
            for (darkBase in HermesDarkBase.entries) {
                val spec = HermesThemePackSpec(themePack = palette, darkBase = darkBase, botBubbleEnabled = true)
                assertEquals(spec, decodeThemeManifest(spec.toManifestJson()))
                for (dark in listOf(false, true)) {
                    val expected = resolveHermesColorScheme(null, palette, dark, darkBase)
                    val actual = spec.resolveColorScheme(dark)
                    assertEquals(expected.surface, actual.surface)
                    assertEquals(expected.primary, actual.primary)
                    assertEquals(expected.surface.toArgb(), spec.resolveTokens(dark).bgPrimary)
                    assertEquals(expected.primary.toArgb(), spec.resolveTokens(dark).accentPrimary)
                }
            }
        }
    }

    @Test
    fun composeManifestPreservesNativeTypographyBubblesAndWallpaperAreas() {
        for (shape in HermesBubbleShapeStyle.entries) {
            for (font in HermesFontFamilyMode.entries) {
                val spec =
                    HermesThemePackSpec(
                        name = "自定义阅读",
                        themePack = HermesThemePack.Forest,
                        accent = AccentSelection.Preset(AccentSwatch.PINK),
                        tintBackground = false,
                        themeMode = HermesThemeMode.Dark,
                        darkBase = HermesDarkBase.WarmBlack,
                        botBubbleEnabled = true,
                        readingSize = HermesReadingSize.Large,
                        wallpaperKind = HermesWallpaperKind.Mist,
                        wallpaperAreas = HermesWallpaperAreasState(workbench = true, settings = true),
                        wallpaperBlur = 4,
                        wallpaperOpacityPercent = 17,
                        wallpaperDimPercent = 63,
                        wallpaperZoomPercent = 215,
                        wallpaperFocusLeftPercent = 34,
                        wallpaperFocusTopPercent = 91,
                        bubbleShapeStyle = shape,
                        density = HermesDensity.Roomy,
                        fontFamilyMode = font,
                        customLight = HermesThemePack.Window.skin(false),
                        customDark = HermesThemePack.Forest.skin(true),
                        source = "canonical-skin",
                        skinEtag = "etag-test",
                    )
                val manifest = spec.toManifestJson()
                assertEquals("hermes-compose-theme-pack", manifest.getString("format"))
                assertEquals(1, manifest.getInt("specVersion"))
                assertFalse(manifest.has("version"))
                assertFalse(manifest.has("id"))
                assertFalse(manifest.has("presetId"))
                assertEquals("warm-black", manifest.getString("darkBase"))
                assertTrue(manifest.getBoolean("botBubbleEnabled"))
                assertEquals(4, spec.wallpaperAreas.activeCount)
                assertEquals(spec, decodeThemeManifest(readThemeManifest(manifest.toString())))
                assertEquals(spec, readThemePack(writeThemePack(spec, null)).pack)
            }
        }
    }

    private fun photoSpec(bytes: ByteArray) =
        HermesThemePackSpec(
            wallpaperKind = HermesWallpaperKind.Photo,
            wallpaperSha256 = imageDigest(bytes),
            themeMode = HermesThemeMode.Dark,
            accent = AccentSelection.Custom("#22C55E"),
            density = HermesDensity.Compact,
            fontFamilyMode = HermesFontFamilyMode.NotoSerif,
            bubbleShapeStyle = HermesBubbleShapeStyle.Tail,
            reduceMotion = true,
        )

    @Test
    fun photoSharingRequiresExplicitInclusionAndMatchingImageDigest() {
        val photo = byteArrayOf(12, 34, 56)
        val spec = photoSpec(photo)
        val archive = importThemePackFromBytes("gallery.zip", writeThemePack(spec, photo)).single()
        assertTrue(photo.contentEquals(archive.wallpaper))
        assertEquals(spec, archive.pack)
        val copied = archive.pack.forInstallation().toManifestJson()
        assertTrue(copied.getBoolean("photoOmitted"))
        assertFalse(copied.has("installedKey"))
        assertFalse(copied.toString().contains(imageDigest(photo)))
        val noPhoto = readThemePack(writeThemePack(spec, null))
        assertTrue(noPhoto.imageMissing)
        assertEquals(HermesWallpaperKind.Plain, noPhoto.pack.wallpaperKind)
        assertEquals(null, noPhoto.pack.wallpaperSha256)
        assertEquals(noPhoto.pack, readThemeText(copied.toString()).pack)
        val withPhoto = spec.toManifestJson(includePhoto = true)
        assertTrue(runCatching { readThemePack(themeZip("theme.json", withPhoto, null)) }.isFailure)
        assertTrue(runCatching { readThemePack(themeZip("theme.json", withPhoto, byteArrayOf(7))) }.isFailure)
        assertTrue(runCatching { readThemePack(themeZip("../theme.json", withPhoto, photo)) }.isFailure)
        assertTrue(runCatching { decodeThemeManifest(withPhoto) }.isFailure)
    }

    @Test
    fun sameBaseImportsAreIndependentAfterRestartAndRemovalCannotResetAnotherSelection() {
        val prefs = InMemoryThemePrefs()
        val preferences = HermesThemePreferences(prefs) { true }
        val gallery = ThemeLibrary(preferences)
        val firstBytes = byteArrayOf(1, 2)
        val secondBytes = byteArrayOf(2, 3)
        val first = importThemePackFromBytes("first.zip", writeThemePack(photoSpec(firstBytes), firstBytes)).single().pack
        val second = importThemePackFromBytes("next.zip", writeThemePack(photoSpec(secondBytes), secondBytes)).single().pack
        val third = second.copy(density = HermesDensity.Roomy)
        assertTrue(gallery.install(listOf(first)))
        assertTrue(gallery.install(listOf(second, third)))
        assertTrue(gallery.install(listOf(second)))
        assertEquals(3, gallery.installed.value.size)
        val keys = gallery.installed.value.map { requireNotNull(it.installedKey) }
        assertEquals(3, keys.distinct().size)
        assertTrue(gallery.installed.value.none { it.isBuiltin(HermesThemePack.Window) })
        val writes = prefs.commitCount
        val reopened = HermesThemePreferences(prefs) { true }
        val library = ThemeLibrary(reopened)
        assertEquals(gallery.installed.value, library.installed.value)
        assertEquals(second.forInstallation(), reopened.config)
        assertEquals(writes, prefs.commitCount)
        assertTrue(library.select(library.installed.value.first()))
        assertEquals(first.forInstallation(), reopened.config)
        assertTrue(library.removeInstalled(keys[1]))
        assertEquals(first.forInstallation(), reopened.config)
        assertTrue(library.select(library.installed.value.last()))
        assertEquals(third.forInstallation(), reopened.config)
        val builtin = reopened.config.withThemePack(HermesThemePack.Window)
        assertTrue(library.select(builtin))
        assertTrue(reopened.config.isBuiltin(HermesThemePack.Window))
        assertEquals(null, reopened.config.installedKey)
        assertTrue(library.removeInstalled(keys.first()))
        assertEquals(builtin, reopened.config)
        assertFalse(library.removeInstalled("window"))
        assertEquals(third.forInstallation(), library.installed.value.single())
        assertEquals(builtin, HermesThemePreferences(prefs) { true }.config)
    }

    @Test
    fun rejectedThemesCannotBeReinterpretedAsVsCodeOrOverrideExistingState() {
        val prefs = InMemoryThemePrefs()
        val store = ThemeLibrary(HermesThemePreferences(prefs))
        val before = HermesThemePackSpec(themePack = HermesThemePack.Forest)
        assertTrue(store.select(before))
        val saved = prefs.all
        val rejected =
            listOf(
                JSONObject().put("format", "hermes-mobile-theme").put("version", 1),
                JSONObject().put("format", "hermes-theme-pack").put("version", 2),
                JSONObject().put("format", "unrecognized").put("specVersion", 1),
                before.toManifestJson().put("specVersion", "1"),
                before.toManifestJson().put("specVersion", 99),
            )
        for (manifest in rejected) {
            manifest.put("colors", JSONObject().put("editor.background", "#002244"))
            val json = manifest.toString()
            val raw = runCatching { importThemePackFromBytes("test.json", json.encodeToByteArray()) }
            val archive = runCatching { importThemePackFromBytes("test.zip", themeZip("theme.json", manifest, null)) }
            assertEquals(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, raw.exceptionOrNull()?.message)
            assertEquals(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, archive.exceptionOrNull()?.message)
            assertTrue(runCatching { importRawVsCodeThemeJson(json) }.isFailure)
            assertTrue(runCatching { importThemePackFromBytes("test.yaml", json.encodeToByteArray()) }.isFailure)
            assertTrue(runCatching { importThemePackFromBytes("test.zip", themeZip("theme-v2.json", manifest, null)) }.isFailure)
            assertTrue(runCatching { importThemePackFromBytes("test.vsix", themeZip("theme.json", manifest, null)) }.isFailure)
        }
        val invalid =
            listOf(
                before.toManifestJson().put("installedKey", "f".repeat(64)),
                before.toManifestJson().put("density", "bad"),
                before.toManifestJson().put("wallpaperBlur", 30),
                before.toManifestJson().put("lightColors", JSONObject().put("bg_primary", "#ZZZZZZ")),
                before.toManifestJson().put("wallpaperSha256", "a".repeat(64)),
                before.toManifestJson().put("wallpaperAreas", JSONObject().put("chat", false).put("messages", false)),
                before.toManifestJson().put("unknown", true),
                before.toManifestJson().put("botBubbleEnabled", "true"),
            )
        for (obj in invalid) {
            assertTrue(runCatching { importThemePackFromBytes("bad.json", obj.toString().encodeToByteArray()) }.isFailure)
            assertTrue(runCatching { readThemePack(themeZip("theme.json", obj, null)) }.isFailure)
        }
        assertTrue(runCatching { importRawVsCodeThemeJson("{}") }.isFailure)
        assertTrue(runCatching { importThemePackFromBytes("unknown.yaml", "name: test".encodeToByteArray()) }.isFailure)
        assertTrue(runCatching { readThemeManifest("""{"format":"first","format":"last"}""") }.isFailure)
        assertTrue(runCatching { readThemePack(themeZip("theme.json", before.toManifestJson(), byteArrayOf(1))) }.isFailure)
        assertTrue(runCatching { readThemePack(themeZip("theme.json", before.toManifestJson(), ByteArray(MAX_WALL_IMAGE + 1))) }.isFailure)
        assertEquals(saved, prefs.all)
        assertEquals(before, HermesThemePreferences(prefs).config)
    }

    @Test
    fun unrelatedStoredValuesAreNeverConsultedOrRewritten() {
        val prefs = InMemoryThemePrefs()
        prefs
            .edit()
            .putString("color_source", "WARM_PAPER")
            .putString("theme_mode", "DARK")
            .putBoolean("reduce_motion", true)
            .putString("active_theme_v2", """{"wallpaperSha256":"${"a".repeat(64)}"}""")
            .putString("favorite_appearance", "private")
            .putString("installed_themes_v2", "[{}]")
            .putString("reading_style", "independent")
            .commit()
        val unrelated = prefs.all
        val preferences = HermesThemePreferences(prefs)
        assertEquals(HermesThemePackSpec(), preferences.config)
        assertEquals(null, preferences.favorite)
        assertTrue(ThemeLibrary(preferences).installed.value.isEmpty())
        assertTrue(prefs.readKeys.intersect(unrelated.keys).isEmpty())
        assertEquals(unrelated, prefs.all)
        val selected =
            HermesThemePackSpec(
                themePack = HermesThemePack.Forest,
                darkBase = HermesDarkBase.PureBlack,
                botBubbleEnabled = true,
                fontFamilyMode = HermesFontFamilyMode.Monospace,
                density = HermesDensity.Roomy,
            )
        assertTrue(preferences.useAppearance(selected))
        assertTrue(preferences.saveFavorite())
        val writes = prefs.commitCount
        repeat(2) {
            val reopened = HermesThemePreferences(prefs)
            assertEquals(selected, reopened.config)
            assertEquals(selected, reopened.favorite)
            assertTrue(ThemeLibrary(reopened).installed.value.isEmpty())
        }
        assertEquals(writes, prefs.commitCount)
        assertEquals(unrelated, prefs.all.filterKeys { it in unrelated })
        assertTrue(prefs.readKeys.intersect(unrelated.keys).isEmpty())
    }

    @Test
    fun missingLocalImageCannotBecomeAnActiveOrInstalledPhotoReference() {
        val prefs = InMemoryThemePrefs()
        val active = HermesThemePreferences(prefs) { true }
        val photo = photoSpec(byteArrayOf(2, 3, 4))
        assertTrue(ThemeLibrary(active).install(listOf(photo)))
        assertTrue(active.saveFavorite())
        val reopened = HermesThemePreferences(prefs) { false }
        val fallback = photo.copy(wallpaperKind = HermesWallpaperKind.Plain, wallpaperSha256 = null)
        assertEquals(fallback, reopened.config)
        assertEquals(fallback, reopened.favorite)
        assertEquals(fallback.forInstallation(), ThemeLibrary(reopened).installed.value.single())
    }

    @Test
    fun explicitModesAndSingleSidedColorImportsSurviveRestartAndReselection() {
        for (mode in listOf(HermesThemeMode.Light, HermesThemeMode.Dark)) {
            val opposingMode = if (mode == HermesThemeMode.Light) HermesThemeMode.Dark else HermesThemeMode.Light
            val base = HermesThemePackSpec(themeMode = opposingMode, readingSize = HermesReadingSize.Large)
            val spec = HermesThemePackSpec(themePack = HermesThemePack.Paper, themeMode = mode)
            val background = if (mode == HermesThemeMode.Light) "#FFFFFF" else "#141516"
            val raw = """{"type":"${mode.tokenKey}","colors":{"editor.background":"$background"}}"""
            val examples =
                listOf(
                    importRawVsCodeThemeJson(raw).colorsOn(base),
                    importThemePackFromBytes("theme.json", raw.encodeToByteArray(), base).single().pack,
                    importThemePackFromBytes("theme.json", spec.toManifestJson().toString().encodeToByteArray(), base).single().pack,
                    importThemePackFromBytes("theme.zip", writeThemePack(spec, null), base).single().pack,
                )
            for (item in examples) {
                assertEquals(mode, item.themeMode)
                if (item.source == "vscode-json") {
                    assertEquals(base.readingSize, item.readingSize)
                    assertEquals(background, formatHexRgb(item.resolveTokens(mode.resolveDark(false)).bgPrimary))
                } else {
                    assertEquals(spec, item)
                }
                val prefs = InMemoryThemePrefs()
                val gallery = ThemeLibrary(HermesThemePreferences(prefs))
                assertTrue(gallery.install(listOf(item)))
                assertTrue(gallery.select(base))
                val restored = HermesThemePreferences(prefs)
                val library = ThemeLibrary(restored)
                assertTrue(library.select(library.installed.value.single()))
                assertEquals(item.forInstallation(), restored.config)
                assertEquals(mode, HermesThemePreferences(prefs).config.themeMode)
            }
        }
    }

    @Test
    fun failedSelectionDoesNotPublishOrLeaveAPartiallyInstalledSkin() {
        val prefs = InMemoryThemePrefs()
        val preferences = HermesThemePreferences(prefs)
        val store = ThemeLibrary(preferences)
        assertTrue(store.install(listOf(HermesThemePackSpec(themePack = HermesThemePack.Forest))))
        val previous = preferences.config
        val installed = store.installed.value
        val saved = prefs.all
        assertTrue(runCatching { HermesThemePackSpec(name = "bad".repeat(64)) }.isFailure)
        assertEquals(previous, preferences.config)
        prefs.failNextCommit = true
        assertFalse(store.install(listOf(HermesThemePackSpec(themePack = HermesThemePack.Paper))))
        assertEquals(previous, preferences.config)
        assertEquals(installed, store.installed.value)
        assertEquals(saved, prefs.all)
        assertEquals(previous, HermesThemePreferences(prefs).config)
    }

    @Test
    fun personalSettingsKeepUnrelatedChoicesAndDoNotExportImageDigests() {
        val prefs = InMemoryThemePrefs()
        val preferences = HermesThemePreferences(prefs) { true }
        val store = PersonalSettingsStore(BotProfilePreferences(prefs, "synthetic"), TranscriptDisplaySettings(prefs), preferences)
        val advanced =
            photoSpec(byteArrayOf(4, 5, 6)).copy(
                darkBase = HermesDarkBase.WarmBlack,
                botBubbleEnabled = true,
                readingSize = HermesReadingSize.Large,
                customDark = HermesThemePack.Forest.skin(true),
            )
        assertTrue(preferences.useAppearance(advanced))
        val prompt = SavedPrompt("测试", listOf(PromptBlock(body = "合成片段")), snippet = true)
        val partial =
            JSONObject()
                .put("format", "hermes-mobile-preferences")
                .put("version", 1)
                .put("templates", encodePromptItems(listOf(prompt)))
        val review = store.preview(partial.toString())
        assertEquals(advanced, review.after.appearance)
        assertTrue(store.apply(review))
        assertEquals(advanced, preferences.config)
        assertEquals(listOf(prompt), store.snapshot().templates)
        val exported = store.snapshot().export()
        assertFalse(exported.contains(requireNotNull(advanced.wallpaperSha256)))
        assertTrue(exported.contains(HermesThemePackSpec.FORMAT_ID))
        val restored = store.preview(exported)
        assertTrue(restored.imageMissing)
        assertEquals(advanced.copy(wallpaperKind = HermesWallpaperKind.Plain, wallpaperSha256 = null), restored.after.appearance)
        assertEquals(advanced, preferences.config)
    }

    @Test
    fun yamlSkinImportsWithAll42TokensAndPreservesReadingAcrossReselection() {
        val skin =
            CanonicalSkinDocument(
                name = "studio",
                etag = "test",
                lightColors = HermesThemePack.Window.skin(false).toTokenMap(),
                darkColors = HermesThemePack.Forest.skin(true).toTokenMap(),
            )
        val yaml = skin.toCanonicalYaml().encodeToByteArray()
        val base = HermesThemePackSpec(readingSize = HermesReadingSize.Compact, wallpaperKind = HermesWallpaperKind.Mist)
        val pack = importThemePackFromBytes("studio.yaml", yaml, base).single().pack
        assertEquals(HermesThemePack.Window.skin(false), pack.customLight)
        assertEquals(HermesThemePack.Forest.skin(true), pack.customDark)
        val prefs = InMemoryThemePrefs()
        val preferences = HermesThemePreferences(prefs)
        val store = ThemeLibrary(preferences)
        assertTrue(store.install(listOf(pack)))
        assertEquals(base.readingSize, preferences.config.readingSize)
        assertEquals(base.wallpaperKind, preferences.config.wallpaperKind)
        assertFalse(store.applySyncedSkin(skin))
        assertTrue(store.applySyncedSkin(skin.copy(etag = "next")))
        val reopened = HermesThemePreferences(prefs)
        assertEquals(preferences.config, reopened.config)
        val library = ThemeLibrary(reopened)
        assertEquals(2, library.installed.value.size)
        assertTrue(library.removeInstalled(requireNotNull(reopened.config.installedKey)))
        assertEquals(base, reopened.config)
    }

    private fun themeZip(
        name: String,
        manifest: JSONObject,
        photo: ByteArray?,
    ): ByteArray =
        ByteArrayOutputStream()
            .also { out ->
                ZipOutputStream(out).use { zip ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(manifest.toString().encodeToByteArray())
                    zip.closeEntry()
                    if (photo != null) {
                        zip.putNextEntry(ZipEntry("wallpaper.jpg"))
                        zip.write(photo)
                        zip.closeEntry()
                    }
                }
            }.toByteArray()

    private class InMemoryThemePrefs : SharedPreferences {
        val readKeys = mutableSetOf<String>()
        var commitCount = 0
        var failNextCommit = false
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? {
            if (key != null) readKeys += key
            return data[key] as? String ?: defValue
        }

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? = defValues

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = data[key] as? Int ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = data[key] as? Long ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = data[key] as? Float ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = data[key] as? Boolean ?: defValue

        override fun contains(key: String?): Boolean = key in data

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removals = mutableSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply { if (key != null) pending[key] = values }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?) = apply { if (key != null) removals.add(key) }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    data.putAll(pending)
                    commitCount++
                    if (failNextCommit) {
                        failNextCommit = false
                        return false
                    }
                    return true
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
