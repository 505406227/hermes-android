package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

class ThemePresetsV2Test {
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
        val baseDark = ThemePresetCatalog.github.dark
        val retintedDark = retintTheme(baseDark, AccentSelection.Preset(AccentSwatch.VIOLET), isDark = true)
        assertTrue(argbToOklch(retintedDark.bgPrimary).l < 0.25)
        assertTrue(contrastRatio(retintedDark.textPrimary, retintedDark.bgPrimary) >= 7.0)
        assertTrue(contrastRatio(retintedDark.accentOnPrimary, retintedDark.accentPrimary) >= 4.5)
        assertNotEquals(baseDark.accentPrimary, retintedDark.accentPrimary)

        val baseLight = ThemePresetCatalog.windowLight.light
        val retintedCustom = retintTheme(baseLight, AccentSelection.Custom("#0F766E"), isDark = false)
        assertTrue(argbToOklch(retintedCustom.bgPrimary).l > 0.90)
        assertTrue(contrastRatio(retintedCustom.textPrimary, retintedCustom.bgPrimary) >= 7.0)
        assertTrue(contrastRatio(retintedCustom.accentOnPrimary, retintedCustom.accentPrimary) >= 4.5)

        val monoDark = retintTheme(baseDark, AccentSelection.Preset(AccentSwatch.MONO), isDark = true)
        assertTrue(argbToOklch(monoDark.bgPrimary).c <= 0.01)
    }

    @Test
    fun allFourteenCuratedPresetsCoverElevenUpstreamThemesPlusMobileDefaults() {
        val requiredUpstream =
            setOf(
                "github",
                "nous",
                "catppuccin",
                "everforest",
                "solarized",
                "nous-alt",
                "midnight",
                "ember",
                "mono",
                "cyberpunk",
                "slate",
                "classic",
            )
        val ids = ThemePresetCatalog.all.map { it.id }.toSet()
        assertTrue("window_light" in ids)
        assertTrue("forest" in ids)
        for (up in requiredUpstream) {
            assertTrue("Missing upstream preset $up", up in ids)
        }
        assertEquals(14, ThemePresetCatalog.all.size)

        for (preset in ThemePresetCatalog.all) {
            assertTrue("Light bg should be light for ${preset.id}", argbToOklch(preset.light.bgPrimary).l > 0.85)
            assertTrue("Dark bg should be dark for ${preset.id}", argbToOklch(preset.dark.bgPrimary).l < 0.35)
            assertTrue(
                "Light text contrast low for ${preset.id}",
                contrastRatio(preset.light.textPrimary, preset.light.bgPrimary) >= 4.5,
            )
            assertTrue(
                "Dark text contrast low for ${preset.id}",
                contrastRatio(preset.dark.textPrimary, preset.dark.bgPrimary) >= 4.5,
            )
        }
    }

    @Test
    fun canonicalSkinHasExact42TokensAndRoundTripsYamlAndEnforcesCssCap() {
        assertEquals(42, ThemeColorTokens.CANONICAL_KEYS.size)
        assertEquals(42, ThemePresetCatalog.nous.dark.toTokenMap().size)

        val skin =
            CanonicalSkinDocument(
                name = "atelier",
                etag = "etag-v1",
                brandingTitle = "Atelier Studio",
                spinnerStyle = "dots",
                lightColors = ThemePresetCatalog.forest.light.toTokenMap(),
                darkColors = ThemePresetCatalog.forest.dark.toTokenMap(),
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
    fun themePackV2ZipRoundTripsAndStrictlyRejectsLegacyV1Format() {
        val pack =
            ThemePackV2(
                id = "custom-forest",
                name = "森林定制",
                presetId = "forest",
                themeMode = HermesThemeMode.DARK,
                accent = AccentSelection.Custom("#22C55E"),
                tintBackground = true,
                bubbleShape = BubbleShapePreset.SOFT,
                density = DensityPreset.COMPACT,
                layout = LayoutPreset.POWER,
                fontFamily = FontFamilyPreset.SERIF,
                fontScale = FontScalePreset.LARGE,
                reduceMotion = true,
                customDark = ThemePresetCatalog.forest.dark,
            )
        val wallpaper = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val zipBytes = writeThemePackV2Zip(pack, wallpaper)
        val decoded = readThemePackV2Zip(zipBytes)
        assertEquals(pack.name, decoded.pack.name)
        assertEquals(AccentSelection.Custom("#22C55E"), decoded.pack.accent)
        assertEquals(BubbleShapePreset.SOFT, decoded.pack.bubbleShape)
        assertEquals(DensityPreset.COMPACT, decoded.pack.density)
        assertEquals(LayoutPreset.POWER, decoded.pack.layout)
        assertEquals(FontFamilyPreset.SERIF, decoded.pack.fontFamily)
        assertEquals(FontScalePreset.LARGE, decoded.pack.fontScale)
        assertNotNull(decoded.wallpaper)
        assertEquals(imageDigest(wallpaper), decoded.pack.wallpaperSha256)

        // Legacy v1 JSON must be rejected — zero v1 decoder support.
        val legacyV1Json =
            JSONObject()
                .put("format", "hermes-mobile-theme")
                .put("version", 1)
                .put("color", "INDIGO")
                .put("brightness", "DARK")
                .put("reduceMotion", false)
                .toString()
        assertTrue(runCatching { decodeThemePackV2Json(legacyV1Json) }.isFailure)

        // Zip-slip archive must be rejected.
        val evilZip =
            ByteArrayOutputStream().also { out ->
                ZipOutputStream(out).use { z ->
                    z.putNextEntry(ZipEntry("../theme-v2.json"))
                    z.write(pack.toManifestJson().toString().encodeToByteArray())
                    z.closeEntry()
                }
            }.toByteArray()
        assertTrue(runCatching { readThemePackV2Zip(evilZip) }.isFailure)
    }

    @Test
    fun storePersistsActiveInstalledAndDeduplicatesSkinEtagSync() {
        val prefs = InMemoryThemePrefs()
        val store = ThemeV2Store(prefs)
        val skin =
            CanonicalSkinDocument(
                name = "company-skin",
                etag = "sha256:abc",
                brandingTitle = "Company Hermes",
                darkColors = ThemePresetCatalog.midnight.dark.toTokenMap(),
            )
        assertTrue(store.applySyncedSkin(skin))
        assertFalse(store.applySyncedSkin(skin))
        assertEquals("Company Hermes", store.active.value.name)

        // Cold restart reads persisted active + installed themes.
        val reopened = ThemeV2Store(prefs)
        assertEquals("Company Hermes", reopened.active.value.name)
        assertEquals(1, reopened.installed.value.size)

        // One-time legacy migration preserves dynamic color and theme mode.
        val migrated =
            migrateLegacyAppearanceToV2(
                HermesAppearanceConfig(
                    colorSource = HermesColorSource.DYNAMIC,
                    themeMode = HermesThemeMode.DARK,
                    reduceMotion = true,
                ),
            )
        assertTrue(migrated.useDynamicColor)
        assertEquals(HermesThemeMode.DARK, migrated.themeMode)
        assertTrue(migrated.reduceMotion)
    }

    private class InMemoryThemePrefs : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = data[key] as? String ?: defValue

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
