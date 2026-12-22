package app.hermes.android

import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class AppLocaleTest {
    private class FakeSystemLocaleBridge(
        var appTags: List<String>? = emptyList(),
        var system: List<Locale> = listOf(Locale.SIMPLIFIED_CHINESE),
    ) : SystemLocaleBridge {
        var setCalls = 0

        override fun getApplicationLocaleTags(): List<String>? = appTags

        override fun setApplicationLocaleTags(tags: List<String>): Boolean {
            setCalls++
            appTags = tags
            return true
        }

        override fun getSystemLocales(): List<Locale> = system
    }

    private class InMemoryLocaleStore(
        var savedTag: String? = null,
    ) : LocalePreferenceStore {
        override fun readSelectedTag(): String? = savedTag

        override fun writeSelectedTag(tag: String?): Boolean {
            savedTag = tag
            return true
        }
    }

    @Test
    fun resolveHermesLocaleMapsOfficialTagsVariantsAndSystem() {
        assertEquals(HermesLocale.SYSTEM, resolveHermesLocale(null))
        assertEquals(HermesLocale.SYSTEM, resolveHermesLocale(""))
        assertEquals(HermesLocale.SYSTEM, resolveHermesLocale("system"))
        assertEquals(HermesLocale.ZH_CN, resolveHermesLocale("zh-CN"))
        assertEquals(HermesLocale.ZH_CN, resolveHermesLocale("zh_Hans_SG"))
        assertEquals(HermesLocale.EN, resolveHermesLocale("en-US"))
        assertEquals(HermesLocale.JA, resolveHermesLocale("ja-JP"))
        assertEquals(HermesLocale.KO, resolveHermesLocale("ko-KR"))
        assertEquals(HermesLocale.DE, resolveHermesLocale("de-AT"))
        assertEquals(HermesLocale.FR, resolveHermesLocale("fr-CA"))
        assertEquals(HermesLocale.ES, resolveHermesLocale("es-419"))
        assertEquals(HermesLocale.PT_BR, resolveHermesLocale("pt_BR"))
        assertEquals(HermesLocale.PT_BR, resolveHermesLocale("pt-PT"))
        assertEquals(HermesLocale.AR, resolveHermesLocale("ar-EG"))
        // Unknown languages fall back deterministically to English.
        assertEquals(HermesLocale.EN, resolveHermesLocale("sw-KE"))
    }

    @Test
    fun rtlDetectionAndLayoutDirectionMirrorArabicAndRtlSystemLocales() {
        assertTrue(HermesLocale.AR.isRtl)
        assertTrue(isRtlLocale(Locale.forLanguageTag("ar-SA")))
        assertTrue(isRtlLocale(Locale.forLanguageTag("he-IL")))
        assertTrue(isRtlLocale(Locale.forLanguageTag("fa-IR")))
        assertTrue(isRtlLocale(Locale.forLanguageTag("ur-PK")))
        assertFalse(isRtlLocale(Locale.SIMPLIFIED_CHINESE))
        assertFalse(isRtlLocale(Locale.US))
        assertFalse(isRtlLocale(Locale.JAPAN))

        assertEquals(LayoutDirection.Rtl, resolveLayoutDirection(HermesLocale.AR, listOf(Locale.US)))
        assertEquals(LayoutDirection.Ltr, resolveLayoutDirection(HermesLocale.EN, listOf(Locale.forLanguageTag("ar"))))
        assertEquals(LayoutDirection.Rtl, resolveLayoutDirection(HermesLocale.SYSTEM, listOf(Locale.forLanguageTag("ar-AE"))))
        assertEquals(LayoutDirection.Rtl, resolveLayoutDirection(HermesLocale.SYSTEM, listOf(Locale.forLanguageTag("he-IL"))))
        assertEquals(LayoutDirection.Ltr, resolveLayoutDirection(HermesLocale.SYSTEM, listOf(Locale.SIMPLIFIED_CHINESE)))
    }

    @Test
    fun appLocaleManagerPersistsAppliesNativelyAndSyncsExternalOsChanges() {
        val bridge = FakeSystemLocaleBridge(appTags = emptyList(), system = listOf(Locale.SIMPLIFIED_CHINESE))
        val store = InMemoryLocaleStore()
        val manager = AppLocaleManager(bridge, store)

        assertEquals(HermesLocale.SYSTEM, manager.currentSelection.value)
        assertEquals(HermesLocale.ZH_CN, manager.effectiveLocale.value)
        assertEquals(LayoutDirection.Ltr, manager.layoutDirection.value)
        assertFalse(manager.isRtl.value)
        assertEquals("zh-CN,en;q=0.8", manager.acceptLanguageHeader())

        val toArabic = manager.selectLocale(HermesLocale.AR)
        assertTrue(toArabic.appliedToSystem)
        assertEquals(listOf("ar"), bridge.appTags)
        assertEquals("ar", store.savedTag)
        assertEquals(HermesLocale.AR, manager.effectiveLocale.value)
        assertEquals(LayoutDirection.Rtl, manager.layoutDirection.value)
        assertTrue(manager.isRtl.value)
        assertEquals("ar,en;q=0.8", manager.acceptLanguageHeader())

        // External change from Android 14 System Settings -> App Languages to Japanese.
        bridge.appTags = listOf("ja")
        val syncedJa = manager.syncFromSystem()
        assertEquals(HermesLocale.JA, syncedJa)
        assertEquals(HermesLocale.JA, manager.currentSelection.value)
        assertEquals("ja", store.savedTag)
        assertEquals(LayoutDirection.Ltr, manager.layoutDirection.value)

        // Back to system default clears per-app override cleanly.
        val backSystem = manager.selectLocale(HermesLocale.SYSTEM)
        assertEquals(emptyList<String>(), bridge.appTags)
        assertEquals(null, store.savedTag)
        assertEquals(HermesLocale.ZH_CN, backSystem.effective)
        assertEquals(LayoutDirection.Ltr, backSystem.layoutDirection)
    }

    @Test
    fun coldStartTreatsOsEmptyLocaleManagerAsSystemAndClearsStaleStore() {
        // User previously picked Arabic, then reset Hermes to System Default in Android 14 Settings before cold start.
        val bridgeOsEmpty = FakeSystemLocaleBridge(appTags = emptyList(), system = listOf(Locale.US))
        val staleStore = InMemoryLocaleStore(savedTag = "ar")
        val managerOsWins = AppLocaleManager(bridgeOsEmpty, staleStore)
        assertEquals(HermesLocale.SYSTEM, managerOsWins.currentSelection.value)
        assertEquals(HermesLocale.EN, managerOsWins.effectiveLocale.value)
        assertEquals(LayoutDirection.Ltr, managerOsWins.layoutDirection.value)
        assertEquals(null, staleStore.savedTag)

        // Only when LocaleManager bridge is unavailable (null) does cold start fall back to stored preference.
        val bridgeUnavailable = FakeSystemLocaleBridge(appTags = null, system = listOf(Locale.US))
        val fallbackStore = InMemoryLocaleStore(savedTag = "ar")
        val managerFallback = AppLocaleManager(bridgeUnavailable, fallbackStore)
        assertEquals(HermesLocale.AR, managerFallback.currentSelection.value)
        assertEquals(HermesLocale.AR, managerFallback.effectiveLocale.value)
        assertEquals(LayoutDirection.Rtl, managerFallback.layoutDirection.value)
        assertEquals("ar", fallbackStore.savedTag)
    }

    @Test
    fun resourceBucketCheckPreventsChineseFallbackOnUnsupportedOsLocalesOrStaleConfig() {
        // Exact XML bucket matches use Android Resources.
        assertTrue(shouldUseAndroidResourcesForLocale(HermesLocale.ZH_CN, Locale.SIMPLIFIED_CHINESE))
        assertTrue(shouldUseAndroidResourcesForLocale(HermesLocale.EN, Locale.US))
        assertTrue(shouldUseAndroidResourcesForLocale(HermesLocale.EN, Locale.UK))
        assertTrue(shouldUseAndroidResourcesForLocale(HermesLocale.AR, Locale.forLanguageTag("ar-SA")))

        // Unsupported OS locales (th-TH, vi-VN, pl-PL) resolve effective=EN -> must NOT read default zh XML!
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.EN, Locale.forLanguageTag("th-TH")))
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.EN, Locale.forLanguageTag("vi-VN")))
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.EN, Locale.forLanguageTag("pl-PL")))

        // Pre-recreation mismatch (effective switched to AR/EN while Configuration is still zh-CN) -> use in-memory catalog!
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.EN, Locale.SIMPLIFIED_CHINESE))
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.AR, Locale.SIMPLIFIED_CHINESE))
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.JA, Locale.JAPAN))
        assertFalse(shouldUseAndroidResourcesForLocale(HermesLocale.EN, null))

        // Localized system-settings CTA exists across EN/AR/JA/etc.
        assertEquals("Android App Language Settings", AppStrings.resolve(HermesLocale.EN, AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS))
        assertEquals("إعدادات لغة التطبيق في Android", AppStrings.resolve(HermesLocale.AR, AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS))
        assertEquals("Android アプリの言語設定", AppStrings.resolve(HermesLocale.JA, AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS))
    }

    @Test
    fun appStringsResolvesAllKeysAcrossZhCnEnArAndExtraLocalesWithoutFormatErrors() {
        for (key in AppStringKey.entries) {
            val zh = AppStrings.resolve(HermesLocale.ZH_CN, key)
            val en = AppStrings.resolve(HermesLocale.EN, key)
            val ar = AppStrings.resolve(HermesLocale.AR, key)
            assertTrue("Empty zh-CN for $key", zh.isNotBlank())
            assertTrue("Empty en for $key", en.isNotBlank())
            assertTrue("Empty ar for $key", ar.isNotBlank())
        }

        assertTrue(AppStrings.resolve(HermesLocale.ZH_CN, AppStringKey.CHAT_AUTO_ARCHIVE_DAYS, 14).contains("14"))
        assertTrue(AppStrings.resolve(HermesLocale.EN, AppStringKey.CHAT_AUTO_ARCHIVE_DAYS, 14).contains("14"))
        assertTrue(AppStrings.resolve(HermesLocale.AR, AppStringKey.CHAT_AUTO_ARCHIVE_DAYS, 14).contains("14"))
        assertTrue(
            AppStrings
                .resolve(HermesLocale.EN, AppStringKey.ERROR_RETRY_COUNTDOWN, "3m 10s", "14:20")
                .contains("3m 10s"),
        )
        assertEquals("チャット", AppStrings.resolve(HermesLocale.JA, AppStringKey.NAV_CHATS))
        assertEquals("채팅", AppStrings.resolve(HermesLocale.KO, AppStringKey.NAV_CHATS))
        assertEquals("Einstellungen", AppStrings.resolve(HermesLocale.DE, AppStringKey.NAV_SETTINGS))
        assertEquals("Paramètres", AppStrings.resolve(HermesLocale.FR, AppStringKey.NAV_SETTINGS))
        assertEquals("Configuración", AppStrings.resolve(HermesLocale.ES, AppStringKey.NAV_SETTINGS))
        assertEquals("Configurações", AppStrings.resolve(HermesLocale.PT_BR, AppStringKey.NAV_SETTINGS))
    }

    @Test
    fun xmlResourceCatalogsAndLocalesConfigMaintainStrictKeyAndPlaceholderParity() {
        val resDir = locateResDir()
        val localesConfig = File(resDir, "xml/locales_config.xml")
        assertTrue("Missing res/xml/locales_config.xml", localesConfig.isFile)
        val configDoc = parseXml(localesConfig)
        val localeNodes = configDoc.getElementsByTagName("locale")
        val declaredTags =
            (0 until localeNodes.length).map { idx ->
                (localeNodes.item(idx) as Element).getAttribute("android:name")
            }
        assertEquals(HermesLocale.explicitLocales.map { it.bcp47Tag }, declaredTags)

        val zhStrings = parseStringResources(File(resDir, "values/strings_parity.xml"))
        val enStrings = parseStringResources(File(resDir, "values-en/strings_parity.xml"))
        val arStrings = parseStringResources(File(resDir, "values-ar/strings_parity.xml"))

        val enumNames = AppStringKey.entries.map { it.resourceName }.toSet()
        assertEquals("zh-CN XML keys must match AppStringKey enum", enumNames, zhStrings.keys)
        assertEquals("en XML keys must match zh-CN keys", zhStrings.keys, enStrings.keys)
        assertEquals("ar XML keys must match zh-CN keys", zhStrings.keys, arStrings.keys)

        val placeholderRegex = Regex("""%\d+\$[sd]""")
        for (name in zhStrings.keys) {
            val zhPlaceholders = placeholderRegex.findAll(zhStrings.getValue(name)).map { it.value }.toList()
            val enPlaceholders = placeholderRegex.findAll(enStrings.getValue(name)).map { it.value }.toList()
            val arPlaceholders = placeholderRegex.findAll(arStrings.getValue(name)).map { it.value }.toList()
            assertEquals("EN placeholders mismatch for $name", zhPlaceholders, enPlaceholders)
            assertEquals("AR placeholders mismatch for $name", zhPlaceholders, arPlaceholders)
        }

        // Verify all existing translatable base strings are translated in values-en and values-ar (zero MissingTranslation).
        val baseTranslatable =
            listOf("values/strings.xml", "values/phone_assist_strings.xml", "values/workspace_widget.xml")
                .flatMap { path -> parseTranslatableKeys(File(resDir, path)) }
                .toSet()
        val enBase = parseStringResources(File(resDir, "values-en/strings.xml")).keys
        val arBase = parseStringResources(File(resDir, "values-ar/strings.xml")).keys
        assertTrue("values-en/strings.xml missing base keys: ${baseTranslatable - enBase}", enBase.containsAll(baseTranslatable))
        assertTrue("values-ar/strings.xml missing base keys: ${baseTranslatable - arBase}", arBase.containsAll(baseTranslatable))
    }

    private fun locateResDir(): File {
        val candidates =
            listOf(
                File("src/main/res"),
                File("app/src/main/res"),
            )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/main/res from ${File(".").absolutePath}")
    }

    private fun parseXml(file: File) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

    private fun parseStringResources(file: File): Map<String, String> {
        assertTrue("Missing XML resource file: ${file.path}", file.isFile)
        val doc = parseXml(file)
        val nodes = doc.getElementsByTagName("string")
        return buildMap {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                val name = el.getAttribute("name")
                assertTrue("Blank string name in ${file.path}", name.isNotBlank())
                assertFalse("Duplicate key $name in ${file.path}", containsKey(name))
                put(name, el.textContent.orEmpty())
            }
        }
    }

    private fun parseTranslatableKeys(file: File): Set<String> {
        if (!file.isFile) return emptySet()
        val doc = parseXml(file)
        val nodes = doc.getElementsByTagName("string")
        return buildSet {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                if (!el.getAttribute("translatable").equals("false", ignoreCase = true)) {
                    add(el.getAttribute("name"))
                }
            }
        }
    }
}
