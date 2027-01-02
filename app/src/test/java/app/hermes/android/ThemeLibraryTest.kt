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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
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
    fun themeLibraryDefersInstalledSpecsDecodeAndWallpaperStatsUntilFirstAccess() {
        val prefs = InMemoryThemePrefs()
        val first = photoSpec(byteArrayOf(11, 12))
        val second = photoSpec(byteArrayOf(13, 14))
        val third = photoSpec(byteArrayOf(15, 16))
        val seedPrefs = HermesThemePreferences(prefs) { true }
        val seedLibrary = ThemeLibrary(seedPrefs)
        assertTrue(seedLibrary.install(listOf(first, second)))

        prefs.readKeys.clear()
        val checkedWallpapers = mutableListOf<String>()
        val reopened =
            HermesThemePreferences(prefs) { sha ->
                checkedWallpapers += sha
                true
            }
        assertTrue("active_spec" in prefs.readKeys)
        assertFalse("installed_specs" in prefs.readKeys)
        val checksForActive = checkedWallpapers.size

        // Construction alone must not read installed_specs or stat installed wallpapers.
        val lazyLibrary = ThemeLibrary(reopened)
        assertFalse("installed_specs" in prefs.readKeys)
        assertEquals(checksForActive, checkedWallpapers.size)

        // First access decodes installed_specs, checks wallpapers, and returns stable StateFlow instances.
        val entriesFlow = lazyLibrary.installedEntries
        val specsFlow = lazyLibrary.installed
        assertTrue("installed_specs" in prefs.readKeys)
        assertEquals(2, entriesFlow.value.size)
        assertEquals(2, specsFlow.value.size)
        assertEquals(checksForActive + 2, checkedWallpapers.size)

        // Subsequent reads reuse the loaded state without re-decoding or re-statting.
        prefs.readKeys.clear()
        val checksAfterLoad = checkedWallpapers.size
        assertTrue(lazyLibrary.installedEntries === entriesFlow)
        assertTrue(lazyLibrary.installed === specsFlow)
        assertFalse("installed_specs" in prefs.readKeys)
        assertEquals(checksAfterLoad, checkedWallpapers.size)

        // Mutating before first read still loads existing entries first so nothing is lost.
        val beforeReadInstall = ThemeLibrary(HermesThemePreferences(prefs) { true })
        assertTrue(beforeReadInstall.install(listOf(third)))
        assertEquals(3, beforeReadInstall.installed.value.size)

        val beforeReadRemove = ThemeLibrary(HermesThemePreferences(prefs) { true })
        val removedKey = requireNotNull(first.forInstallation().installedKey)
        assertTrue(beforeReadRemove.removeInstalled(removedKey))
        assertEquals(2, beforeReadRemove.installed.value.size)
        assertTrue(beforeReadRemove.installed.value.none { it.installedKey == removedKey })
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

    @Test
    fun minimalModeSimplifiesDecorativeEffectsWithoutLosingAccessibilityOrWritingBack() {
        val prefs = InMemoryThemePrefs()
        val preferences = HermesThemePreferences(prefs) { true }
        val photoBytes = byteArrayOf(7, 8, 9)
        val full =
            HermesThemePackSpec(
                name = "夜间精读",
                themePack = HermesThemePack.Paper,
                themeMode = HermesThemeMode.Dark,
                darkBase = HermesDarkBase.PureBlack,
                fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                readingSize = HermesReadingSize.Large,
                density = HermesDensity.Roomy,
                bubbleShapeStyle = HermesBubbleShapeStyle.Tail,
                botBubbleEnabled = true,
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = imageDigest(photoBytes),
                wallpaperAreas = HermesWallpaperAreasState(chat = true, messages = false, workbench = true, settings = true),
                wallpaperDimPercent = 55,
                wallpaperBlur = 3,
                wallpaperOpacityPercent = 18,
                wallpaperZoomPercent = 160,
                wallpaperFocusLeftPercent = 25,
                wallpaperFocusTopPercent = 75,
                reduceMotion = false,
                accent = AccentSelection.Preset(AccentSwatch.CYAN),
                tintBackground = false,
                customLight = HermesThemePack.Paper.skin(false),
                customDark = HermesThemePack.Forest.skin(true),
                source = "canonical-skin",
                skinEtag = "etag-minimal",
            )
        assertTrue(preferences.useAppearance(full))
        val commitsBeforeMinimal = prefs.commitCount

        assertEquals(full, preferences.config.forMode(false))
        val minimal = preferences.config.forMode(true)
        assertTrue(minimal.reduceMotion)
        assertEquals(HermesWallpaperKind.Plain, minimal.wallpaperKind)
        assertNull(minimal.wallpaperSha256)
        assertEquals(full.themePack, minimal.themePack)
        assertEquals(full.themeMode, minimal.themeMode)
        assertEquals(HermesDarkBase.PureBlack, minimal.darkBase)
        assertEquals(HermesFontFamilyMode.NotoSerif, minimal.fontFamilyMode)
        assertEquals(HermesReadingSize.Large, minimal.readingSize)
        assertEquals(HermesDensity.Roomy, minimal.density)
        assertEquals(HermesBubbleShapeStyle.Tail, minimal.bubbleShapeStyle)
        assertTrue(minimal.botBubbleEnabled)
        assertEquals(full.accent, minimal.accent)
        assertEquals(full.tintBackground, minimal.tintBackground)
        assertEquals(full.customLight, minimal.customLight)
        assertEquals(full.customDark, minimal.customDark)
        assertEquals(minimal, minimal.forMode(true))

        val darkScheme = minimal.resolveColorScheme(isDark = true)
        assertEquals(0xFF000000.toInt(), darkScheme.surface.toArgb())
        val window = resolveWindowAppearance(context = null, config = minimal, systemDark = false)
        assertTrue(window.isDark)
        assertEquals(0xFF000000.toInt(), window.backgroundArgb)
        assertFalse(window.lightStatusBars)
        assertFalse(window.lightNavigationBars)

        // Switching to minimal projection never mutates or writes back preferences, and full settings survive restart.
        assertEquals(commitsBeforeMinimal, prefs.commitCount)
        assertEquals(full, preferences.config)
        val reopened = HermesThemePreferences(prefs) { true }
        assertEquals(full, reopened.config)
        assertEquals(HermesWallpaperKind.Photo, reopened.config.wallpaperKind)
        assertEquals(imageDigest(photoBytes), reopened.config.wallpaperSha256)
        assertFalse(reopened.config.reduceMotion)
    }

    @Test
    fun accentSelectionStrictlyRejectsLegacyUnprefixedAndCorruptedValues() {
        assertEquals(AccentSelection.ThemeDefault, AccentSelection.parseOrNull("default"))
        assertEquals(AccentSelection.ThemeDefault, AccentSelection.decode("default"))
        for (swatch in AccentSwatch.entries) {
            val encoded = AccentSelection.Preset(swatch).encode()
            assertEquals("preset:${swatch.id}", encoded)
            assertEquals(AccentSelection.Preset(swatch), AccentSelection.parseOrNull(encoded))
            assertEquals(AccentSelection.Preset(swatch), AccentSelection.decode(encoded))
            // Legacy unprefixed swatch IDs are strictly eliminated.
            assertNull(AccentSelection.parseOrNull(swatch.id))
            assertEquals(AccentSelection.ThemeDefault, AccentSelection.decode(swatch.id))
        }
        assertEquals(AccentSelection.Custom("#22C55E"), AccentSelection.parseOrNull("custom:#22C55E"))
        assertEquals(AccentSelection.Custom("#22C55E"), AccentSelection.parseOrNull("custom:#22c55e"))
        assertEquals(AccentSelection.Custom("#22C55E"), AccentSelection.decode("custom:#22c55e"))
        assertTrue(runCatching { AccentSelection.Custom(" #22C55E ") }.isFailure)

        val rejectedAccents =
            listOf(
                null,
                "",
                "   ",
                "DEFAULT",
                " default ",
                "green",
                "mono",
                "#22C55E",
                "#0f766e",
                "preset:",
                "preset:unknown",
                "preset:GREEN",
                "preset: green",
                "custom:",
                "custom:22C55E",
                "custom:#FFF",
                "custom:#22C55EFF",
                "custom:#ZZZZZZ",
                "custom: #22C55E",
                "custom:#22C55E ",
            )
        val baseManifest = HermesThemePackSpec(themePack = HermesThemePack.Forest).toManifestJson()
        for (raw in rejectedAccents) {
            assertNull("Expected parseOrNull to reject '$raw'", AccentSelection.parseOrNull(raw))
            assertEquals(AccentSelection.ThemeDefault, AccentSelection.decode(raw))
            if (raw != null) {
                val manifest = JSONObject(baseManifest.toString()).put("accent", raw)
                val decoded = runCatching { decodeThemeManifest(manifest) }
                assertTrue("Expected decodeThemeManifest to reject accent '$raw'", decoded.isFailure)
                assertNotEquals(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, decoded.exceptionOrNull()?.message)
                assertTrue(runCatching { readThemeText(manifest.toString()) }.isFailure)
                assertTrue(runCatching { readThemePack(themeZip("theme.json", manifest, null)) }.isFailure)
            }
        }

        // Corrupted or legacy stored theme records are safely rejected on restart without migration or writeback.
        val validInstalled = HermesThemePackSpec(themePack = HermesThemePack.Paper, accent = AccentSelection.Preset(AccentSwatch.VIOLET))
        val legacyActive = JSONObject().put("format", "hermes-mobile-theme").put("version", 1).put("themeMode", "dark")
        val corruptFavorite = JSONObject(baseManifest.toString()).put("accent", "green")
        val corruptInstalled = JSONObject(baseManifest.toString()).put("accent", "#22C55E")
        val prefs = InMemoryThemePrefs()
        prefs
            .edit()
            .putString("active_spec", legacyActive.toString())
            .putString("favorite_spec", corruptFavorite.toString())
            .putString(
                "installed_specs",
                JSONArray()
                    .put(validInstalled.forInstallation().toManifestJson(local = true))
                    .put(legacyActive)
                    .put(corruptInstalled)
                    .toString(),
            ).commit()
        val commitsBeforeLoad = prefs.commitCount
        val reopened = HermesThemePreferences(prefs)
        val library = ThemeLibrary(reopened)
        assertEquals(HermesThemePackSpec(), reopened.config)
        assertNull(reopened.favorite)
        assertEquals(listOf(validInstalled.forInstallation()), library.installed.value)
        assertEquals(commitsBeforeLoad, prefs.commitCount)
    }

    @Test
    fun personalSettingsSafelyRejectsLegacyAndUnrecognizedAppearanceWithoutDamagingValidSettings() {
        val accountPrefs = InMemoryThemePrefs()
        val themePrefs = InMemoryThemePrefs()
        accountPrefs.edit().putString("private_profile_note", "keep-private").commit()
        themePrefs.edit().putString("legacy_theme_v1", "untouched").commit()

        val theme = HermesThemePreferences(themePrefs) { true }
        val existingAppearance =
            photoSpec(byteArrayOf(9, 10, 11)).copy(
                themePack = HermesThemePack.Forest,
                themeMode = HermesThemeMode.Dark,
                darkBase = HermesDarkBase.PureBlack,
                fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                readingSize = HermesReadingSize.Large,
                botBubbleEnabled = true,
            )
        assertTrue(theme.useAppearance(existingAppearance))

        val store = PersonalSettingsStore(BotProfilePreferences(accountPrefs, "synthetic"), TranscriptDisplaySettings(accountPrefs), theme)
        val initial = store.snapshot()
        val nextRunningInput = RunningInput.entries.first { it != initial.runningInput }
        val nextTranscript = TranscriptDisplayMode.entries.first { it != initial.transcript }
        val prompt = SavedPrompt("保留模板", listOf(PromptBlock(body = "非主题配置内容")), snippet = true)
        val themeCommitsBefore = themePrefs.commitCount

        // 1. Legacy appearance in preferences is rejected per-item with feedback while valid non-theme settings apply.
        val withLegacyAppearance =
            JSONObject()
                .put("format", "hermes-mobile-preferences")
                .put("version", 1)
                .put("appearance", JSONObject().put("format", "hermes-mobile-theme").put("version", 1).put("themeMode", "light"))
                .put("runningInput", nextRunningInput.name)
                .put("transcript", nextTranscript.name)
                .put("templates", encodePromptItems(listOf(prompt)))
        val legacyReview = store.preview(withLegacyAppearance.toString())
        assertEquals(1, legacyReview.skipped)
        assertFalse(legacyReview.imageMissing)
        assertEquals(HermesThemePackSpec.UNSUPPORTED_FORMAT_MESSAGE, legacyReview.appearanceRejectedReason)
        assertEquals(existingAppearance, legacyReview.after.appearance)
        assertEquals(nextRunningInput, legacyReview.after.runningInput)
        assertEquals(nextTranscript, legacyReview.after.transcript)
        assertEquals(listOf(prompt), legacyReview.after.templates)
        assertTrue(store.apply(legacyReview))
        assertEquals(themeCommitsBefore, themePrefs.commitCount)

        // Verify both unchanged PureBlack+Large+Photo appearance and applied non-theme settings across restart.
        val reopenedTheme = HermesThemePreferences(themePrefs) { true }
        val reopenedStore =
            PersonalSettingsStore(BotProfilePreferences(accountPrefs, "synthetic"), TranscriptDisplaySettings(accountPrefs), reopenedTheme)
        val afterRestart = reopenedStore.snapshot()
        assertEquals(existingAppearance, afterRestart.appearance)
        assertEquals(nextRunningInput, afterRestart.runningInput)
        assertEquals(nextTranscript, afterRestart.transcript)
        assertEquals(listOf(prompt), afterRestart.templates)
        assertEquals("keep-private", accountPrefs.getString("private_profile_note", null))
        assertEquals("untouched", themePrefs.getString("legacy_theme_v1", null))

        // 2. Unrecognized appearance fields, legacy unprefixed accent, leaked installedKey, and wrong types are safely rejected per-item.
        val invalidAppearances: List<Any> =
            listOf(
                HermesThemePackSpec(themePack = HermesThemePack.Paper)
                    .toManifestJson()
                    .put("photoOmitted", true)
                    .put("unknownAppearanceField", true),
                HermesThemePackSpec(themePack = HermesThemePack.Paper).toManifestJson().put("accent", "green"),
                HermesThemePackSpec(themePack = HermesThemePack.Paper).toManifestJson().put("accent", "#22C55E"),
                HermesThemePackSpec(themePack = HermesThemePack.Paper)
                    .toManifestJson()
                    .put("wallpaperAreas", JSONObject().put("chat", true).put("futureArea", true)),
                HermesThemePackSpec(themePack = HermesThemePack.Paper)
                    .toManifestJson()
                    .put("installedKey", "a".repeat(64)),
                JSONObject().put("colorSource", "WARM_PAPER").put("themeMode", "DARK"),
                "dark",
            )
        for ((index, badAppearance) in invalidAppearances.withIndex()) {
            val extraPrompt = SavedPrompt("片段$index", listOf(PromptBlock(body = "合法内容$index")), snippet = true)
            val payload =
                JSONObject()
                    .put("format", "hermes-mobile-preferences")
                    .put("version", 1)
                    .put("legacyTopLevelTheme", "warm_paper")
                    .put("appearance", badAppearance)
                    .put("templates", encodePromptItems(listOf(extraPrompt)))
            val review = reopenedStore.preview(payload.toString())
            assertEquals("Expected top-level + appearance skip for case $index", 2, review.skipped)
            assertFalse("Rejected appearance must not report imageMissing for case $index", review.imageMissing)
            assertNotNull("Expected rejection feedback for case $index", review.appearanceRejectedReason)
            assertEquals(existingAppearance, review.after.appearance)
            assertEquals(listOf(extraPrompt), review.added)
        }

        // 3. Appearance-only rejected payload produces no-op review and zero writes.
        val onlyRejectedAppearance =
            JSONObject()
                .put("format", "hermes-mobile-preferences")
                .put("version", 1)
                .put("appearance", HermesThemePackSpec().toManifestJson().put("unknownKey", 1))
        val noOpReview = reopenedStore.preview(onlyRejectedAppearance.toString())
        assertEquals(1, noOpReview.skipped)
        assertEquals(noOpReview.before, noOpReview.after)
        assertNotNull(noOpReview.appearanceRejectedReason)
        val accountCommitsBeforeNoOp = accountPrefs.commitCount
        assertFalse(reopenedStore.apply(noOpReview))
        assertEquals(accountCommitsBeforeNoOp, accountPrefs.commitCount)
        assertEquals(themeCommitsBefore, themePrefs.commitCount)

        // 4. Valid current PureBlack + Large + NotoSerif + Cyan accent round-trips and survives restart.
        val validPortable =
            HermesThemePackSpec(
                themePack = HermesThemePack.Paper,
                themeMode = HermesThemeMode.Dark,
                darkBase = HermesDarkBase.PureBlack,
                fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                readingSize = HermesReadingSize.Large,
                accent = AccentSelection.Preset(AccentSwatch.CYAN),
                botBubbleEnabled = true,
            )
        val validPayload =
            JSONObject()
                .put("format", "hermes-mobile-preferences")
                .put("version", 1)
                .put("appearance", validPortable.toManifestJson())
        val validReview = reopenedStore.preview(validPayload.toString())
        assertEquals(0, validReview.skipped)
        assertNull(validReview.appearanceRejectedReason)
        assertEquals(validPortable, validReview.after.appearance)
        assertTrue(reopenedStore.apply(validReview))
        assertEquals(validPortable, HermesThemePreferences(themePrefs) { true }.config)
        assertEquals(nextRunningInput, reopenedStore.snapshot().runningInput)
        assertEquals(nextTranscript, reopenedStore.snapshot().transcript)
    }

    @Test
    fun colorOnlyThemesDeduplicateByPaletteAndPreserveNewUserPreferencesOnReselect() {
        val prefs = InMemoryThemePrefs()
        val preferences = HermesThemePreferences(prefs) { true }
        val library = ThemeLibrary(preferences)
        val rawVsCode =
            """{"name":"Ocean Dark","type":"dark","colors":""" +
                """{"editor.background":"#0F172A","editor.foreground":"#E2E8F0","button.background":"#38BDF8"}}"""
        val parsed = parsePastedThemeImport(rawVsCode)
        assertEquals(ThemeApplyScope.ColorOnly, parsed.scope)
        assertEquals(ThemeOriginKind.PastedJson, parsed.origin.kind)
        val initialEntry =
            InstalledThemeEntry(
                spec = parsed.archives.single().pack,
                scope = ThemeApplyScope.ColorOnly,
                origin = ThemeOrigin(ThemeOriginKind.Marketplace, "enkia"),
            )
        assertTrue(library.installEntries(listOf(initialEntry)))
        val installedKey = requireNotNull(preferences.config.installedKey)
        assertEquals(1, library.installedEntries.value.size)
        assertEquals(
            installedKey,
            library.installedEntries.value
                .single()
                .key,
        )

        // User edits reading size, font, motion, dark base and wallpaper after installing the color skin.
        val customized =
            preferences.config.copy(
                readingSize = HermesReadingSize.Large,
                fontFamilyMode = HermesFontFamilyMode.NotoSerif,
                reduceMotion = true,
                darkBase = HermesDarkBase.PureBlack,
                wallpaperKind = HermesWallpaperKind.Mist,
            )
        assertTrue(preferences.useAppearance(customized))
        assertEquals(installedKey, preferences.config.installedKey)

        // Re-importing the exact same palette from another reading state deduplicates cleanly.
        val reimported =
            InstalledThemeEntry(
                spec =
                    parsed.archives
                        .single()
                        .pack
                        .copy(readingSize = HermesReadingSize.Compact),
                scope = ThemeApplyScope.ColorOnly,
                origin = ThemeOrigin(ThemeOriginKind.Marketplace, "enkia"),
            )
        assertTrue(library.installEntries(listOf(reimported)))
        assertEquals(1, library.installedEntries.value.size)
        assertEquals(
            installedKey,
            library.installedEntries.value
                .single()
                .key,
        )

        // Switching away and reselecting after restart must apply colors without reverting reading/wallpaper/motion.
        val paper = preferences.config.withThemePack(HermesThemePack.Paper)
        assertTrue(library.select(paper))
        val reopened = HermesThemePreferences(prefs) { true }
        val reopenedLibrary = ThemeLibrary(reopened)
        val savedEntry = reopenedLibrary.installedEntries.value.single()
        assertEquals(ThemeApplyScope.ColorOnly, savedEntry.scope)
        assertEquals(ThemeOrigin(ThemeOriginKind.Marketplace, "enkia"), savedEntry.origin)
        assertTrue(reopenedLibrary.selectEntry(savedEntry))
        assertEquals(HermesThemeMode.Dark, reopened.config.themeMode)
        assertEquals(HermesReadingSize.Large, reopened.config.readingSize)
        assertEquals(HermesFontFamilyMode.NotoSerif, reopened.config.fontFamilyMode)
        assertTrue(reopened.config.reduceMotion)
        assertEquals(HermesDarkBase.PureBlack, reopened.config.darkBase)
        assertEquals(HermesWallpaperKind.Mist, reopened.config.wallpaperKind)
        assertEquals(installedKey, reopened.config.installedKey)

        // Removal falls back to Window colors while keeping user preferences; restore recovers both atomically.
        val beforeRemove = reopened.config
        assertTrue(reopenedLibrary.removeInstalled(installedKey))
        assertTrue(reopenedLibrary.installedEntries.value.isEmpty())
        assertTrue(reopened.config.isBuiltin(HermesThemePack.Window))
        assertEquals(HermesReadingSize.Large, reopened.config.readingSize)
        assertEquals(HermesWallpaperKind.Mist, reopened.config.wallpaperKind)
        assertTrue(reopenedLibrary.restoreInstalled(savedEntry, activeConfig = beforeRemove))
        assertEquals(listOf(savedEntry), reopenedLibrary.installedEntries.value)
        assertEquals(beforeRemove, reopened.config)
    }

    @Test
    fun parserBranchesDetermineScopeAndOriginWithoutTrustingManifestSource() {
        val spoofedPack =
            HermesThemePackSpec(themePack = HermesThemePack.Forest, source = "vscode-marketplace")
                .toManifestJson()
                .toString()
        val parsedLocalPack = parseLocalThemeImport("spoofed.json", spoofedPack.encodeToByteArray())
        assertEquals(ThemeApplyScope.FullPack, parsedLocalPack.scope)
        assertEquals(ThemeOrigin(ThemeOriginKind.LocalPack), parsedLocalPack.origin)
        assertEquals("本地主题包", parsedLocalPack.origin.label())

        val noSourceManifest =
            HermesThemePackSpec(themePack = HermesThemePack.Paper)
                .toManifestJson()
                .apply { remove("source") }
        val decodedExternal = decodeThemeManifest(noSourceManifest)
        assertNotEquals("builtin", decodedExternal.source)

        val vsixBytes =
            ByteArrayOutputStream()
                .also { out ->
                    ZipOutputStream(out).use { zip ->
                        zip.putNextEntry(ZipEntry("extension/package.json"))
                        zip.write(
                            """{"publisher":"acme","name":"duo","contributes":{"themes":[{"label":"Dark","uiTheme":"vs-dark","path":"./d.json"}]}}"""
                                .encodeToByteArray(),
                        )
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("extension/d.json"))
                        zip.write("""{"colors":{"editor.background":"#181818"}}""".encodeToByteArray())
                        zip.closeEntry()
                    }
                }.toByteArray()
        val parsedVsix = parseLocalThemeImport("duo.vsix", vsixBytes)
        assertEquals(ThemeApplyScope.ColorOnly, parsedVsix.scope)
        assertEquals(ThemeOrigin(ThemeOriginKind.LocalVsix), parsedVsix.origin)
        assertEquals("本地 VSIX", parsedVsix.origin.label())

        val pastedVsCode =
            parsePastedThemeImport("""{"name":"Fake","source":"builtin","type":"dark","colors":{"editor.background":"#111213"}}""")
        assertEquals(ThemeApplyScope.ColorOnly, pastedVsCode.scope)
        assertEquals(ThemeOrigin(ThemeOriginKind.PastedJson), pastedVsCode.origin)
        assertEquals("粘贴 JSON", pastedVsCode.origin.label())

        val pastedHermes = parsePastedThemeImport(spoofedPack)
        assertEquals(ThemeApplyScope.FullPack, pastedHermes.scope)
        assertEquals(ThemeOrigin(ThemeOriginKind.PastedJson), pastedHermes.origin)
        assertEquals("粘贴 JSON", pastedHermes.origin.label())

        val withLocalScope = JSONObject(spoofedPack).put("applyScope", "color-only")
        val withLocalOrigin = JSONObject(spoofedPack).put("originKind", "marketplace")
        assertTrue(runCatching { decodeThemeManifest(withLocalScope) }.isFailure)
        assertTrue(runCatching { decodeThemeManifest(withLocalOrigin) }.isFailure)
    }

    @Test
    fun wrongTypedManifestKeysFallBackSafelyAcrossAllFiveNonStringTypesWithoutWritesOrDeletingSiblings() {
        val activeSha = "a".repeat(64)
        val favoriteSha = "b".repeat(64)
        val installedSha = "c".repeat(64)
        val validActive =
            HermesThemePackSpec(
                name = "有效当前",
                themePack = HermesThemePack.Dynamic,
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = activeSha,
            )
        val validFavorite =
            HermesThemePackSpec(
                name = "有效收藏",
                themePack = HermesThemePack.Paper,
                themeMode = HermesThemeMode.Dark,
                wallpaperKind = HermesWallpaperKind.Photo,
                wallpaperSha256 = favoriteSha,
            )
        val validInstalled =
            InstalledThemeEntry(
                spec =
                    HermesThemePackSpec(
                        name = "有效已装",
                        themePack = HermesThemePack.Forest,
                        wallpaperKind = HermesWallpaperKind.Photo,
                        wallpaperSha256 = installedSha,
                    ).forInstallation(ThemeApplyScope.FullPack),
                scope = ThemeApplyScope.FullPack,
                origin = ThemeOrigin(ThemeOriginKind.LocalPack),
            )
        val activeJson = validActive.toManifestJson(local = true).toString()
        val favoriteJson = validFavorite.toManifestJson(local = true).toString()
        val installedJson = JSONArray().put(validInstalled.toLocalJson()).toString()
        val healedTheme =
            HermesThemePackSpec(
                themePack = HermesThemePack.Forest,
                themeMode = HermesThemeMode.Dark,
                darkBase = HermesDarkBase.WarmBlack,
            )
        val wrongValues: List<Pair<String, Any>> =
            listOf(
                "int" to 42,
                "long" to 99L,
                "boolean" to true,
                "float" to 1.5f,
                "stringSet" to linkedSetOf("bad-a", "bad-b"),
            )
        val manifestKeys = listOf("active_spec", "favorite_spec", "installed_specs")

        for ((label, wrongValue) in wrongValues) {
            for (badKey in manifestKeys) {
                val prefs = StrictThemePrefs(mutateMemoryOnFailedCommit = true)
                prefs.seedRaw("active_spec", activeJson)
                prefs.seedRaw("favorite_spec", favoriteJson)
                prefs.seedRaw("installed_specs", installedJson)
                prefs.seedRaw("legacy_theme_v1", "untouched")
                prefs.seedRaw(badKey, wrongValue)
                val beforeAll = prefs.all.toMap()
                val commitsBefore = prefs.commitCount

                // Two consecutive reopens without edits: zero crash, zero writes, fail-closed prune guard.
                repeat(2) { attempt ->
                    val ctx = "$badKey/$label/reopen#$attempt"
                    val reopened = HermesThemePreferences(prefs) { true }
                    val library = ThemeLibrary(reopened)

                    when (badKey) {
                        "active_spec" -> {
                            assertEquals(ctx, HermesThemePackSpec(), reopened.config)
                            assertEquals(ctx, validFavorite, reopened.favorite)
                            assertEquals(ctx, listOf(validInstalled), library.installedEntries.value)
                            assertTrue(ctx, reopened.hasCorruptStoredManifest())
                            assertFalse(ctx, library.hasCorruptInstalledManifest())
                        }
                        "favorite_spec" -> {
                            assertEquals(ctx, validActive, reopened.config)
                            assertNull(ctx, reopened.favorite)
                            assertEquals(ctx, listOf(validInstalled), library.installedEntries.value)
                            assertTrue(ctx, reopened.hasCorruptStoredManifest())
                            assertFalse(ctx, library.hasCorruptInstalledManifest())
                        }
                        "installed_specs" -> {
                            assertEquals(ctx, validActive, reopened.config)
                            assertEquals(ctx, validFavorite, reopened.favorite)
                            assertTrue(ctx, library.installedEntries.value.isEmpty())
                            assertTrue(ctx, library.installed.value.isEmpty())
                            assertFalse(ctx, reopened.hasCorruptStoredManifest())
                            assertTrue(ctx, library.hasCorruptInstalledManifest())
                        }
                    }

                    assertNull(ctx, safeWallpaperPruneKeepSet(reopened, library))
                    assertEquals(ctx, commitsBefore, prefs.commitCount)
                    val storedBad = prefs.rawValue(badKey)
                    assertEquals(ctx, wrongValue, storedBad)
                    assertEquals(ctx, wrongValue::class.java, storedBad?.javaClass)
                    assertEquals(ctx, beforeAll, prefs.all)
                    assertEquals(ctx, "untouched", prefs.getString("legacy_theme_v1", null))
                    if (badKey != "active_spec") assertEquals(ctx, activeJson, prefs.getString("active_spec", null))
                    if (badKey != "favorite_spec") assertEquals(ctx, favoriteJson, prefs.getString("favorite_spec", null))
                    if (badKey != "installed_specs") assertEquals(ctx, installedJson, prefs.getString("installed_specs", null))
                }

                // For active_spec, verify failed-commit rollback restores the bad key and explicit save heals ONLY it.
                if (badKey == "active_spec") {
                    val activePrefs = HermesThemePreferences(prefs) { true }
                    val activeLibrary = ThemeLibrary(activePrefs)

                    prefs.failNextCommit = true
                    assertFalse("rollback/$label", activePrefs.useAppearance(healedTheme))
                    assertEquals("rollback/$label", HermesThemePackSpec(), activePrefs.config)
                    val rolledBack = prefs.rawValue("active_spec")
                    assertEquals("rollback/$label", wrongValue, rolledBack)
                    assertEquals("rollback/$label", wrongValue::class.java, rolledBack?.javaClass)
                    assertTrue("rollback/$label", activePrefs.hasCorruptStoredManifest())
                    assertNull("rollback/$label", safeWallpaperPruneKeepSet(activePrefs, activeLibrary))
                    assertEquals("rollback/$label", favoriteJson, prefs.getString("favorite_spec", null))
                    assertEquals("rollback/$label", installedJson, prefs.getString("installed_specs", null))
                    assertEquals("rollback/$label", "untouched", prefs.getString("legacy_theme_v1", null))

                    assertTrue("heal/$label", activePrefs.useAppearance(healedTheme))
                    assertEquals("heal/$label", healedTheme, activePrefs.config)
                    assertTrue("heal/$label", prefs.rawValue("active_spec") is String)
                    assertFalse("heal/$label", activePrefs.hasCorruptStoredManifest())
                    assertFalse("heal/$label", activeLibrary.hasCorruptInstalledManifest())
                    assertEquals(
                        "heal/$label",
                        setOf(favoriteSha, installedSha),
                        safeWallpaperPruneKeepSet(activePrefs, activeLibrary),
                    )
                    assertEquals("heal/$label", favoriteJson, prefs.getString("favorite_spec", null))
                    assertEquals("heal/$label", installedJson, prefs.getString("installed_specs", null))
                    assertEquals("heal/$label", "untouched", prefs.getString("legacy_theme_v1", null))

                    val commitsAfterHeal = prefs.commitCount
                    val afterHeal = HermesThemePreferences(prefs) { true }
                    val afterHealLibrary = ThemeLibrary(afterHeal)
                    assertEquals("post-heal/$label", healedTheme, afterHeal.config)
                    assertEquals("post-heal/$label", validFavorite, afterHeal.favorite)
                    assertEquals("post-heal/$label", listOf(validInstalled), afterHealLibrary.installedEntries.value)
                    assertFalse("post-heal/$label", afterHeal.hasCorruptStoredManifest())
                    assertFalse("post-heal/$label", afterHealLibrary.hasCorruptInstalledManifest())
                    assertEquals("post-heal/$label", commitsAfterHeal, prefs.commitCount)
                    assertEquals("post-heal/$label", "untouched", prefs.getString("legacy_theme_v1", null))
                }
            }
        }
    }

    @Test
    fun wrongTypedActiveSpecInStageTransferCallbackDoesNotPublishStaleConfig() {
        val prefs = StrictThemePrefs()
        val preferences = HermesThemePreferences(prefs) { true }
        val changes = PreferenceChanges()
        val nextTheme = HermesThemePackSpec(themePack = HermesThemePack.Forest)

        preferences.stageTransfer(changes, nextTheme)
        prefs.onAfterCommit = { prefs.seedRaw("active_spec", 77) }

        assertTrue(changes.save())
        assertEquals(HermesThemePackSpec(), preferences.config)
        assertEquals(77, prefs.rawValue("active_spec"))
    }

    @Test
    fun nonClassCastFailureFromManifestStoragePropagatesFromAllFiveReadSites() {
        val boom = IllegalStateException("storage-io-failure")

        fun throwingPrefs(shouldThrow: (String?) -> Boolean): Pair<StrictThemePrefs, SharedPreferences> {
            val backing = StrictThemePrefs()
            val wrapped =
                object : SharedPreferences by backing {
                    override fun getString(
                        key: String?,
                        defValue: String?,
                    ): String? {
                        if (shouldThrow(key)) throw boom
                        return backing.getString(key, defValue)
                    }
                }
            return backing to wrapped
        }

        // 1. HermesThemePreferences.load(KEY_ACTIVE)
        val (_, loadPrefs) = throwingPrefs { it == "active_spec" }
        assertTrue(boom === assertThrows(IllegalStateException::class.java) { HermesThemePreferences(loadPrefs) })

        // 2. HermesThemePreferences.hasCorruptStoredManifest()
        var throwOnFavorite = false
        val (_, corruptPrefs) = throwingPrefs { throwOnFavorite && it == "favorite_spec" }
        val themeForCorruptCheck = HermesThemePreferences(corruptPrefs)
        throwOnFavorite = true
        assertTrue(boom === assertThrows(IllegalStateException::class.java) { themeForCorruptCheck.hasCorruptStoredManifest() })

        // 3. HermesThemePreferences.stageTransfer() callback
        var throwOnActive = false
        val (stageBacking, stagePrefs) = throwingPrefs { throwOnActive && it == "active_spec" }
        val themeForStage = HermesThemePreferences(stagePrefs)
        val changes = PreferenceChanges()
        themeForStage.stageTransfer(changes, HermesThemePackSpec(themePack = HermesThemePack.Paper))
        stageBacking.onAfterCommit = { throwOnActive = true }
        assertTrue(boom === assertThrows(IllegalStateException::class.java) { changes.save() })

        // 4. ThemeLibrary.hasCorruptInstalledManifest()
        val (_, corruptLibPrefs) = throwingPrefs { it == "installed_specs" }
        val corruptLibrary = ThemeLibrary(HermesThemePreferences(corruptLibPrefs))
        assertTrue(boom === assertThrows(IllegalStateException::class.java) { corruptLibrary.hasCorruptInstalledManifest() })

        // 5. ThemeLibrary.loadInstalledEntries()
        val (_, loadLibPrefs) = throwingPrefs { it == "installed_specs" }
        val loadLibrary = ThemeLibrary(HermesThemePreferences(loadLibPrefs))
        assertTrue(boom === assertThrows(IllegalStateException::class.java) { loadLibrary.installed.value })
    }

    @Test
    fun partiallyReadableInstalledManifestPreservesCorruptEntriesAndWallpaperFilesAcrossInstallRemoveAndRestore() {
        val wallDir = Files.createTempDirectory("hermes-partial-manifest-").toFile()
        try {
            val images = WallpaperImages(wallDir)
            val validSha = "a".repeat(64)
            val newSha = "b".repeat(64)
            val corruptSha = "d".repeat(64)
            val validFile = File(wallDir, "$validSha.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val newFile = File(wallDir, "$newSha.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val corruptFile = File(wallDir, "$corruptSha.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }

            val validEntry =
                InstalledThemeEntry(
                    spec =
                        HermesThemePackSpec(
                            name = "可读主题",
                            themePack = HermesThemePack.Paper,
                            wallpaperKind = HermesWallpaperKind.Photo,
                            wallpaperSha256 = validSha,
                        ).forInstallation(ThemeApplyScope.FullPack),
                    scope = ThemeApplyScope.FullPack,
                    origin = ThemeOrigin(ThemeOriginKind.LocalPack),
                )
            val newEntry =
                InstalledThemeEntry(
                    spec =
                        HermesThemePackSpec(
                            name = "新增主题",
                            themePack = HermesThemePack.Forest,
                            wallpaperKind = HermesWallpaperKind.Photo,
                            wallpaperSha256 = newSha,
                        ).forInstallation(ThemeApplyScope.FullPack),
                    scope = ThemeApplyScope.FullPack,
                    origin = ThemeOrigin(ThemeOriginKind.LocalPack),
                )
            val corruptObject =
                JSONObject()
                    .put("format", HermesThemePackSpec.FORMAT_ID)
                    .put("specVersion", 99)
                    .put("wallpaperKind", HermesWallpaperKind.Photo.tokenKey)
                    .put("wallpaperSha256", corruptSha)
            val rawToken = "unparseable-entry-token"
            val seededInstalled =
                JSONArray()
                    .put(validEntry.toLocalJson())
                    .put(corruptObject)
                    .put(rawToken)
                    .toString()

            val prefs = StrictThemePrefs(mutateMemoryOnFailedCommit = true)
            prefs.seedRaw("installed_specs", seededInstalled)
            val preferences = HermesThemePreferences(prefs, images::contains)
            val library = ThemeLibrary(preferences)

            assertEquals(listOf(validEntry), library.installedEntries.value)
            assertTrue(library.hasCorruptInstalledManifest())
            assertNull(safeWallpaperPruneKeepSet(preferences, library))

            // Failed commit on install must roll back without dropping corrupt entries.
            prefs.failNextCommit = true
            assertFalse(library.installEntries(listOf(newEntry)))
            assertEquals(seededInstalled, prefs.getString("installed_specs", null))
            assertEquals(listOf(validEntry), library.installedEntries.value)

            // Installing a new item preserves unreadable entries and keeps pruning blocked.
            assertTrue(library.installEntries(listOf(newEntry)))
            assertEquals(listOf(validEntry, newEntry), library.installedEntries.value)
            assertTrue(library.hasCorruptInstalledManifest())
            val afterInstallKeep = safeWallpaperPruneKeepSet(preferences, library)
            assertNull(afterInstallKeep)
            afterInstallKeep?.let(images::prune)
            assertTrue(corruptFile.exists())
            assertTrue(validFile.exists())
            assertTrue(newFile.exists())

            val afterInstallArray = JSONArray(requireNotNull(prefs.getString("installed_specs", null)))
            assertEquals(4, afterInstallArray.length())
            assertEquals(99, afterInstallArray.getJSONObject(2).getInt("specVersion"))
            assertEquals(corruptSha, afterInstallArray.getJSONObject(2).getString("wallpaperSha256"))
            assertEquals(rawToken, afterInstallArray.getString(3))

            // Removing an existing readable item keeps unreadable entries and blocks pruning.
            assertTrue(library.removeInstalled(validEntry.key))
            assertEquals(listOf(newEntry), library.installedEntries.value)
            assertTrue(library.hasCorruptInstalledManifest())
            val afterRemoveOneKeep = safeWallpaperPruneKeepSet(preferences, library)
            assertNull(afterRemoveOneKeep)
            afterRemoveOneKeep?.let(images::prune)
            assertTrue(corruptFile.exists())
            assertTrue(validFile.exists())
            assertTrue(newFile.exists())

            // Removing the last readable item never writes an empty array or enables pruning.
            assertTrue(library.removeInstalled(newEntry.key))
            assertTrue(library.installedEntries.value.isEmpty())
            assertTrue(library.hasCorruptInstalledManifest())
            val afterRemoveAllArray = JSONArray(requireNotNull(prefs.getString("installed_specs", null)))
            assertEquals(2, afterRemoveAllArray.length())
            assertEquals(corruptSha, afterRemoveAllArray.getJSONObject(0).getString("wallpaperSha256"))
            assertEquals(rawToken, afterRemoveAllArray.getString(1))
            val afterRemoveAllKeep = safeWallpaperPruneKeepSet(preferences, library)
            assertNull(afterRemoveAllKeep)
            afterRemoveAllKeep?.let(images::prune)
            assertTrue(corruptFile.exists())

            // Restoring a readable item also retains unreadable entries and keeps pruning blocked.
            assertTrue(library.restoreInstalled(validEntry))
            assertEquals(listOf(validEntry), library.installedEntries.value)
            assertTrue(library.hasCorruptInstalledManifest())
            assertNull(safeWallpaperPruneKeepSet(preferences, library))

            // Reopen sees the same corrupt guard and preserved wallpaper reference.
            val reopenedPrefs = HermesThemePreferences(prefs, images::contains)
            val reopenedLibrary = ThemeLibrary(reopenedPrefs)
            assertEquals(listOf(validEntry), reopenedLibrary.installedEntries.value)
            assertTrue(reopenedLibrary.hasCorruptInstalledManifest())
            val reopenedKeep = safeWallpaperPruneKeepSet(reopenedPrefs, reopenedLibrary)
            assertNull(reopenedKeep)
            reopenedKeep?.let(images::prune)
            assertTrue(corruptFile.exists())
            val reopenedArray = JSONArray(requireNotNull(prefs.getString("installed_specs", null)))
            assertEquals(3, reopenedArray.length())
            assertEquals(corruptSha, reopenedArray.getJSONObject(1).getString("wallpaperSha256"))
            assertEquals(rawToken, reopenedArray.getString(2))
        } finally {
            wallDir.deleteRecursively()
        }
    }

    @Test
    fun whollyUnreadableInstalledManifestRefusesInstallRemoveAndRestoreWithoutOverwriting() {
        val wallDir = Files.createTempDirectory("hermes-unreadable-manifest-").toFile()
        try {
            val images = WallpaperImages(wallDir)
            val corruptSha = "e".repeat(64)
            val newSha = "f".repeat(64)
            val corruptFile = File(wallDir, "$corruptSha.jpg").apply { writeBytes(byteArrayOf(7, 8, 9)) }
            val newFile = File(wallDir, "$newSha.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val candidate =
                InstalledThemeEntry(
                    spec =
                        HermesThemePackSpec(
                            name = "候选主题",
                            themePack = HermesThemePack.Forest,
                            wallpaperKind = HermesWallpaperKind.Photo,
                            wallpaperSha256 = newSha,
                        ).forInstallation(ThemeApplyScope.FullPack),
                    scope = ThemeApplyScope.FullPack,
                    origin = ThemeOrigin(ThemeOriginKind.LocalPack),
                )
            val unreadableCases: List<Pair<String, Any>> =
                listOf(
                    "badJson" to "{not-valid-json",
                    "objectNotArray" to """{"wallpaperSha256":"$corruptSha"}""",
                    "int" to 42,
                    "stringSet" to linkedSetOf("bad"),
                )

            for ((label, rawBad) in unreadableCases) {
                val prefs = StrictThemePrefs()
                prefs.seedRaw("installed_specs", rawBad)
                val commitsBefore = prefs.commitCount
                val preferences = HermesThemePreferences(prefs, images::contains)
                val library = ThemeLibrary(preferences)

                assertTrue(label, library.installedEntries.value.isEmpty())
                assertTrue(label, library.hasCorruptInstalledManifest())
                assertFalse(label, library.installEntries(listOf(candidate)))
                assertFalse(label, library.install(listOf(candidate.spec)))
                assertFalse(label, library.removeInstalled(candidate.key))
                assertFalse(label, library.restoreInstalled(candidate))
                assertEquals(label, commitsBefore, prefs.commitCount)
                assertEquals(label, HermesThemePackSpec(), preferences.config)

                val stored = prefs.rawValue("installed_specs")
                assertEquals(label, rawBad, stored)
                assertEquals(label, rawBad::class.java, stored?.javaClass)
                assertTrue(label, library.hasCorruptInstalledManifest())

                val keep = safeWallpaperPruneKeepSet(preferences, library)
                assertNull(label, keep)
                keep?.let(images::prune)
                assertTrue(label, corruptFile.exists())
                assertTrue(label, newFile.exists())
            }
        } finally {
            wallDir.deleteRecursively()
        }
    }

    @Test
    fun applySyncedSkinRefusesToOverwriteCorruptOrWrongTypedActiveSpec() {
        val wallDir = Files.createTempDirectory("hermes-synced-skin-corrupt-").toFile()
        try {
            val images = WallpaperImages(wallDir)
            val corruptSha = "f".repeat(64)
            val corruptFile = File(wallDir, "$corruptSha.jpg").apply { writeBytes(byteArrayOf(3, 1, 4)) }
            val corruptActiveManifest =
                JSONObject()
                    .put("format", HermesThemePackSpec.FORMAT_ID)
                    .put("specVersion", 99)
                    .put("wallpaperKind", HermesWallpaperKind.Photo.tokenKey)
                    .put("wallpaperSha256", corruptSha)
                    .toString()
            val skin =
                CanonicalSkinDocument(
                    name = "synced",
                    etag = "etag-sync-1",
                    lightColors = HermesThemePack.Window.skin(false).toTokenMap(),
                    darkColors = HermesThemePack.Forest.skin(true).toTokenMap(),
                )
            val cases: List<Triple<String, String, Any>> =
                listOf(
                    Triple("futureActive", "active_spec", corruptActiveManifest),
                    Triple("malformedActive", "active_spec", "{bad-active"),
                    Triple("intActive", "active_spec", 42),
                    Triple("corruptFavorite", "favorite_spec", corruptActiveManifest),
                )

            for ((label, key, rawBad) in cases) {
                val prefs = StrictThemePrefs()
                prefs.seedRaw(key, rawBad)
                prefs.seedRaw("legacy_theme_v1", "untouched")
                val commitsBefore = prefs.commitCount
                val preferences = HermesThemePreferences(prefs, images::contains)
                val library = ThemeLibrary(preferences)

                assertTrue(label, preferences.hasCorruptStoredManifest())
                assertFalse(label, library.applySyncedSkin(skin))
                assertEquals(label, commitsBefore, prefs.commitCount)
                assertEquals(label, HermesThemePackSpec(), preferences.config)
                assertTrue(label, library.installedEntries.value.isEmpty())
                val stored = prefs.rawValue(key)
                assertEquals(label, rawBad, stored)
                assertEquals(label, rawBad::class.java, stored?.javaClass)
                assertEquals(label, "untouched", prefs.getString("legacy_theme_v1", null))
                assertTrue(label, preferences.hasCorruptStoredManifest())

                val keep = safeWallpaperPruneKeepSet(preferences, library)
                assertNull(label, keep)
                keep?.let(images::prune)
                assertTrue(label, corruptFile.exists())
            }

            // Clean stored manifests still accept synced skins as before.
            val cleanPrefs = StrictThemePrefs()
            val cleanTheme = HermesThemePreferences(cleanPrefs, images::contains)
            val cleanLibrary = ThemeLibrary(cleanTheme)
            assertFalse(cleanTheme.hasCorruptStoredManifest())
            assertTrue(cleanLibrary.applySyncedSkin(skin))
            assertEquals("etag-sync-1", cleanTheme.config.skinEtag)
            assertEquals(1, cleanLibrary.installedEntries.value.size)
        } finally {
            wallDir.deleteRecursively()
        }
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

    private class StrictThemePrefs(
        private val mutateMemoryOnFailedCommit: Boolean = true,
    ) : SharedPreferences {
        val readKeys = mutableSetOf<String>()
        var commitCount = 0
        var failNextCommit = false
        var onAfterCommit: (() -> Unit)? = null
        private val data = linkedMapOf<String, Any?>()

        fun seedRaw(
            key: String,
            value: Any?,
        ) {
            if (value == null) {
                data.remove(key)
            } else {
                data[key] = if (value is Set<*>) LinkedHashSet(value) else value
            }
        }

        fun rawValue(key: String): Any? = data[key]

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? {
            if (key != null) readKeys += key
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is String) throw ClassCastException("Expected String for $key, got ${value::class.java.name}")
            return value
        }

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? {
            if (key != null) readKeys += key
            if (key == null || !data.containsKey(key)) return defValues
            val value = data[key] ?: return defValues
            if (value !is Set<*>) throw ClassCastException("Expected Set for $key, got ${value::class.java.name}")
            return LinkedHashSet(value as Set<String>)
        }

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int {
            if (key != null) readKeys += key
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Int) throw ClassCastException("Expected Int for $key, got ${value::class.java.name}")
            return value
        }

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long {
            if (key != null) readKeys += key
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Long) throw ClassCastException("Expected Long for $key, got ${value::class.java.name}")
            return value
        }

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float {
            if (key != null) readKeys += key
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Float) throw ClassCastException("Expected Float for $key, got ${value::class.java.name}")
            return value
        }

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean {
            if (key != null) readKeys += key
            if (key == null || !data.containsKey(key)) return defValue
            val value = data[key] ?: return defValue
            if (value !is Boolean) throw ClassCastException("Expected Boolean for $key, got ${value::class.java.name}")
            return value
        }

        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = linkedMapOf<String, Any?>()
                private val removals = linkedSetOf<String>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply {
                    if (key != null) {
                        if (value == null) {
                            pending.remove(key)
                            removals.add(key)
                        } else {
                            removals.remove(key)
                            pending[key] = value
                        }
                    }
                }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = apply {
                    if (key != null) {
                        if (values == null) {
                            pending.remove(key)
                            removals.add(key)
                        } else {
                            removals.remove(key)
                            pending[key] = LinkedHashSet(values)
                        }
                    }
                }

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply {
                    if (key != null) {
                        removals.remove(key)
                        pending[key] = value
                    }
                }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply {
                    if (key != null) {
                        removals.remove(key)
                        pending[key] = value
                    }
                }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply {
                    if (key != null) {
                        removals.remove(key)
                        pending[key] = value
                    }
                }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply {
                    if (key != null) {
                        removals.remove(key)
                        pending[key] = value
                    }
                }

                override fun remove(key: String?) =
                    apply {
                        if (key != null) {
                            pending.remove(key)
                            removals.add(key)
                        }
                    }

                override fun clear() =
                    apply {
                        cleared = true
                        pending.clear()
                        removals.clear()
                    }

                private fun flush() {
                    if (cleared) data.clear()
                    removals.forEach(data::remove)
                    data.putAll(pending)
                }

                override fun commit(): Boolean {
                    commitCount++
                    val shouldFail = failNextCommit
                    if (shouldFail) failNextCommit = false
                    if (!shouldFail || mutateMemoryOnFailedCommit) {
                        flush()
                    }
                    if (!shouldFail) {
                        val callback = onAfterCommit
                        onAfterCommit = null
                        callback?.invoke()
                    }
                    return !shouldFail
                }

                override fun apply() {
                    commit()
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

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
