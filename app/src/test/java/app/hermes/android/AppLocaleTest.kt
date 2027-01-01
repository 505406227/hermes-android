package app.hermes.android

import androidx.compose.ui.unit.LayoutDirection
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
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
        var writeCalls = 0

        override fun readSelectedTag(): String? = savedTag

        override fun writeSelectedTag(tag: String?): Boolean {
            writeCalls++
            savedTag = tag
            return true
        }
    }

    @Test
    fun toolSheetKeepsDistinctActionsAndResolvesLabelsWhenTheLanguageChanges() {
        val expected =
            listOf(
                "Search this chat",
                "Share",
                "Reference a chat",
                "Related branches",
                "Invite a bot to the group",
                "Independent review",
                "Delegate a task",
                "View group members",
                "Rename group",
                "Stop all work in this group",
                "Disband group",
                "Context usage",
            )
        val ids = ConversationActionId.entries
        assertEquals(expected, ids.map { AppStrings.resolve(HermesLocale.EN, it.labelKey) })
        assertEquals(ConversationActionSection.Tools, defaultConversationActionSection(ConversationActionId.ContextUsage))
        assertEquals(R.drawable.ic_info, defaultConversationActionIcon(ConversationActionId.ContextUsage))
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
            val keys =
                ids.map { it.labelKey } +
                    ids.mapNotNull { it.subtitleKey } +
                    ConversationActionSection.entries.map { it.titleKey } +
                    TranscriptDisplayMode.entries.map { it.labelKey }
            for (key in keys) {
                val label = AppStrings.resolve(locale, key)
                assertTrue(label.isNotBlank())
                assertFalse(label.any { it in '一'..'龥' })
            }
            assertEquals(ids.size, ids.map { AppStrings.resolve(locale, it.labelKey) }.distinct().size)
        }
        assertEquals("high", reasoningEffortLabel(" HIGH ", HermesLocale.EN))
        assertEquals("极高", reasoningEffortLabel("xhigh"))
        assertEquals("مرتفع جدا", reasoningEffortLabel("xhigh", HermesLocale.AR))
        assertEquals("new-level", reasoningEffortLabel(" new-level ", HermesLocale.EN))
        assertEquals("\u2068new-level\u2069", reasoningEffortLabel("new-level", HermesLocale.AR))
    }

    @Test
    fun toolSheetNeverReportsUnknownOrEstimatedContextUseAsAnExactZero() {
        val measured = SessionContextSummary(250L, 1000L, percent = 0)
        val unknown = measured.copy(usageKnown = false)
        val en = HermesLocale.EN
        assertEquals("25% used · 250 / 1,000", measured.toolsUsageLabel(en))
        assertEquals("0% used · 0 / 1,000", measured.copy(usedTokens = 0L).toolsUsageLabel(en))
        assertEquals("About 25% used · 250 / 1,000", measured.copy(estimated = true).toolsUsageLabel(en))
        assertEquals("Usage unknown · Capacity 1,000", unknown.toolsUsageLabel(en))
        assertEquals("Usage unknown", unknown.copy(maxTokens = 0L).toolsUsageLabel(en))
        assertEquals("250 tokens used", measured.copy(maxTokens = 0L).toolsUsageLabel(en))
        assertEquals("About 250 tokens used", measured.copy(estimated = true, maxTokens = -1L).toolsUsageLabel(en))
        assertEquals("Usage unknown · Capacity 1,000", measured.copy(usedTokens = -1L).toolsUsageLabel(en))
        assertEquals("已用约 25% · 250 / 1,000", measured.copy(estimated = true).toolsUsageLabel(HermesLocale.ZH_CN))
        assertEquals("المستخدم \u206625%\u2069 · \u2066250 / 1,000\u2069", measured.toolsUsageLabel(HermesLocale.AR))
        assertFalse(unknown.toolsUsageLabel(HermesLocale.AR).contains("250"))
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
    fun firstUseDisclosureSharedCountAndServerRemovalKeepTheirMeaning() {
        val site = "https://fixture.invalid/a%20b"
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            for (key in listOf(AppStringKey.START_UNOFFICIAL, AppStringKey.START_UNOFFICIAL_SHORT)) {
                val label = AppStrings.resolve(locale, key)
                assertTrue(label, label.contains("Hermes Agent"))
                val independent =
                    when (locale) {
                        HermesLocale.ZH_CN -> "非官方"
                        HermesLocale.AR -> "غير رسمي"
                        else -> "unofficial"
                    }
                assertTrue(label, label.contains(independent))
            }
            val shared = AppStrings.resolve(locale, AppStringKey.START_SHARED_COUNT, 12)
            assertTrue(shared, shared.contains("12") || shared.contains("١٢"))
            val impact = serverRemovalExplanation(site, locale)
            assertTrue(impact, site in impact)
            assertFalse(impact, "%1\$s" in impact)
        }
        val en = serverRemovalExplanation(site, HermesLocale.EN)
        for (part in listOf("phone", "background", "folder", "drafts", "chats", "device registration")) {
            assertTrue(en, en.contains(part, ignoreCase = true))
        }
        val ar = serverRemovalExplanation(site, HermesLocale.AR)
        for (part in listOf("الهاتف", "الخلفية", "المجلدات", "المسودات", "المحادثات", "تسجيل الجهاز")) {
            assertTrue(ar, ar.contains(part))
        }
        assertEquals(
            "移除「$site」的地址和登录，并停用此账号的手机、后台和文件夹授权。保留草稿和会话。远端设备登记仍需在原站撤销。",
            serverRemovalExplanation(site, HermesLocale.ZH_CN),
        )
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
    fun coldStartAndResumeSyncSkipNoOpStoreWritesAndWriteOnceOnChange() {
        // System default already matching empty store -> 0 writes on cold start and repeated onResume sync.
        val systemBridge = FakeSystemLocaleBridge(appTags = emptyList(), system = listOf(Locale.SIMPLIFIED_CHINESE))
        val systemStore = InMemoryLocaleStore(savedTag = null)
        val systemManager = AppLocaleManager(systemBridge, systemStore)
        assertEquals(0, systemStore.writeCalls)
        systemManager.syncFromSystem()
        systemManager.syncFromSystem()
        assertEquals(0, systemStore.writeCalls)

        // Blank stored tag treated identically to system default -> 0 writes.
        val blankStore = InMemoryLocaleStore(savedTag = "   ")
        val blankManager = AppLocaleManager(systemBridge, blankStore)
        blankManager.syncFromSystem()
        assertEquals(0, blankStore.writeCalls)

        // Explicit OS tag already matching canonical stored tag (including region variant) -> 0 writes.
        val arBridge = FakeSystemLocaleBridge(appTags = listOf("ar-SA"), system = listOf(Locale.US))
        val arStore = InMemoryLocaleStore(savedTag = "ar")
        val arManager = AppLocaleManager(arBridge, arStore)
        assertEquals(0, arStore.writeCalls)
        arManager.syncFromSystem()
        arManager.syncFromSystem()
        assertEquals(0, arStore.writeCalls)

        // Actual OS change writes once, and subsequent identical syncs write 0 more times.
        arBridge.appTags = listOf("ja")
        assertEquals(HermesLocale.JA, arManager.syncFromSystem())
        assertEquals(1, arStore.writeCalls)
        assertEquals("ja", arStore.savedTag)
        arManager.syncFromSystem()
        assertEquals(1, arStore.writeCalls)

        // Clearing OS override writes null once, and repeated syncs stay at 2 writes.
        arBridge.appTags = emptyList()
        assertEquals(HermesLocale.EN, arManager.syncFromSystem())
        assertEquals(2, arStore.writeCalls)
        assertEquals(null, arStore.savedTag)
        arManager.syncFromSystem()
        assertEquals(2, arStore.writeCalls)

        // Cold start with stale store and empty OS override clears once, then stays quiet.
        val staleStore = InMemoryLocaleStore(savedTag = "ar")
        val staleManager = AppLocaleManager(systemBridge, staleStore)
        assertEquals(1, staleStore.writeCalls)
        assertEquals(null, staleStore.savedTag)
        staleManager.syncFromSystem()
        assertEquals(1, staleStore.writeCalls)

        // Unavailable OS bridge never writes during cold start or sync.
        val unavailableBridge = FakeSystemLocaleBridge(appTags = null, system = listOf(Locale.US))
        val unavailableStore = InMemoryLocaleStore(savedTag = "ar")
        val unavailableManager = AppLocaleManager(unavailableBridge, unavailableStore)
        unavailableManager.syncFromSystem()
        assertEquals(0, unavailableStore.writeCalls)
    }

    @Test
    fun pinnedResourceLocaleMapsEverySupportedLocaleToSingleFallbackTag() {
        assertEquals("zh-Hans-CN", HermesLocale.ZH_CN.pinnedResourceLocale().toLanguageTag())
        assertEquals("en", HermesLocale.EN.pinnedResourceLocale().toLanguageTag())
        assertEquals("ja", HermesLocale.JA.pinnedResourceLocale().toLanguageTag())
        assertEquals("ko", HermesLocale.KO.pinnedResourceLocale().toLanguageTag())
        assertEquals("de", HermesLocale.DE.pinnedResourceLocale().toLanguageTag())
        assertEquals("fr", HermesLocale.FR.pinnedResourceLocale().toLanguageTag())
        assertEquals("es", HermesLocale.ES.pinnedResourceLocale().toLanguageTag())
        assertEquals("pt-BR", HermesLocale.PT_BR.pinnedResourceLocale().toLanguageTag())
        assertEquals("ar", HermesLocale.AR.pinnedResourceLocale().toLanguageTag())
        assertEquals("en", HermesLocale.SYSTEM.pinnedResourceLocale().toLanguageTag())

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
        val arArchiveDays = AppStrings.resolve(HermesLocale.AR, AppStringKey.CHAT_AUTO_ARCHIVE_DAYS, 14)
        assertTrue(arArchiveDays.contains("14") || arArchiveDays.contains("١٤"))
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
    fun everyResolvedTemplateKeepsTheSameArgumentsAndUsesTheExpectedScript() {
        val pattern = Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?(?:[tT][a-zA-Z]|[a-zA-Z])""")

        fun arguments(text: String): List<String> =
            pattern
                .findAll(text.replace("%%", ""))
                .map { it.value }
                .sorted()
                .toList()

        fun sampleCount(text: String): Int {
            val matches = pattern.findAll(text.replace("%%", "")).toList()
            val maxIndexed = matches.mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull() ?: 0
            val unindexed = matches.count { it.groupValues[1].isEmpty() }
            return maxOf(maxIndexed, unindexed)
        }

        for (key in AppStringKey.entries) {
            val zhTemplate = AppStrings.resolve(HermesLocale.ZH_CN, key)
            val expected = arguments(zhTemplate)
            for (locale in HermesLocale.explicitLocales) {
                val text = AppStrings.resolve(locale, key)
                val context = "$locale $key"
                assertTrue(context, text.isNotBlank())
                assertEquals(context, expected, arguments(text))
                // Japanese labels legitimately share Han characters with Chinese.
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse(context, text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN })
                }
                val arity = sampleCount(zhTemplate)
                if (arity > 0) {
                    val samples = Array(arity) { (it + 1) * 17 }
                    val formatted = String.format(locale.toJavaLocale() ?: Locale.ROOT, text, *samples)
                    assertEquals(context, formatted, AppStrings.resolve(locale, key, *samples))
                }
            }
        }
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

        val enDefaultStrings = parseStringResources(File(resDir, "values/strings_parity.xml"))
        val zhStrings = parseStringResources(File(resDir, "values-b+zh+Hans/strings_parity.xml"))
        val enStrings = parseStringResources(File(resDir, "values-en/strings_parity.xml"))
        val arStrings = parseStringResources(File(resDir, "values-ar/strings_parity.xml"))

        val enumNames = AppStringKey.entries.map { it.resourceName }.toSet()
        assertEquals("default EN XML keys must match AppStringKey enum", enumNames, enDefaultStrings.keys)
        assertEquals("zh-Hans XML keys must match AppStringKey enum", enumNames, zhStrings.keys)
        assertEquals("en XML keys must match default EN keys", enDefaultStrings.keys, enStrings.keys)
        assertEquals("default EN XML must equal values-en XML", enDefaultStrings, enStrings)
        assertEquals("ar XML keys must match default EN keys", enDefaultStrings.keys, arStrings.keys)

        val generalPlaceholder = Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?(?:[tT][a-zA-Z]|[a-zA-Z])""")

        fun placeholderSet(value: String): List<String> =
            generalPlaceholder
                .findAll(value.replace("%%", ""))
                .map { it.value }
                .sorted()
                .toList()

        for (name in enDefaultStrings.keys) {
            val expectedSet = placeholderSet(enDefaultStrings.getValue(name))
            assertEquals("zh-Hans placeholders mismatch for $name", expectedSet, placeholderSet(zhStrings.getValue(name)))
            assertEquals("EN placeholders mismatch for $name", expectedSet, placeholderSet(enStrings.getValue(name)))
            assertEquals("AR placeholders mismatch for $name", expectedSet, placeholderSet(arStrings.getValue(name)))
        }

        // Verify all base XML files have EN defaults in values/, ZH in values-b+zh+Hans/, and zero MissingTranslation in EN/AR.
        val baseFiles =
            listOf(
                "strings.xml",
                "phone_assist_strings.xml",
                "workspace_widget.xml",
                "strings_backup_import.xml",
                "strings_dictation.xml",
            )
        val baseValues =
            baseFiles
                .flatMap { path -> parseStringResources(File(resDir, "values/$path")).entries }
                .associate { it.key to it.value }
        val baseTranslatable =
            baseFiles
                .flatMap { path -> parseTranslatableKeys(File(resDir, "values/$path")) }
                .toSet()
        val zhBaseAll =
            baseFiles
                .flatMap { path -> parseStringResources(File(resDir, "values-b+zh+Hans/$path")).entries }
                .associate { it.key to it.value }
        assertEquals("values-b+zh+Hans base keys mismatch", baseTranslatable, zhBaseAll.keys)
        for ((name, value) in baseValues) {
            assertFalse(
                "default values/$name leaked Han characters: $value",
                value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
            )
            val zhVal = zhBaseAll[name] ?: continue
            assertEquals("zh-Hans/$name placeholder mismatch", placeholderSet(value), placeholderSet(zhVal))
        }
        val enAll =
            File(resDir, "values-en")
                .listFiles { f -> f.extension == "xml" }
                .orEmpty()
                .flatMap { parseStringResources(it).entries }
                .associate { it.key to it.value }
        val arAll =
            File(resDir, "values-ar")
                .listFiles { f -> f.extension == "xml" }
                .orEmpty()
                .flatMap { parseStringResources(it).entries }
                .associate { it.key to it.value }
        val enBase = parseStringResources(File(resDir, "values-en/strings.xml")).keys
        val arBase = parseStringResources(File(resDir, "values-ar/strings.xml")).keys
        val legacyBaseTranslatable =
            listOf("strings.xml", "phone_assist_strings.xml", "workspace_widget.xml")
                .flatMap { path -> parseTranslatableKeys(File(resDir, "values/$path")) }
                .toSet()
        assertTrue(
            "values-en/strings.xml missing base keys: ${legacyBaseTranslatable - enBase}",
            enBase.containsAll(legacyBaseTranslatable),
        )
        assertTrue(
            "values-ar/strings.xml missing base keys: ${legacyBaseTranslatable - arBase}",
            arBase.containsAll(legacyBaseTranslatable),
        )
        assertTrue(
            "values-en missing translatable base keys: ${baseTranslatable - enAll.keys}",
            enAll.keys.containsAll(baseTranslatable),
        )
        assertTrue(
            "values-ar missing translatable base keys: ${baseTranslatable - arAll.keys}",
            arAll.keys.containsAll(baseTranslatable),
        )
        for ((localeDir, map) in listOf("values-en" to enAll, "values-ar" to arAll)) {
            for ((name, value) in map) {
                assertFalse(
                    "$localeDir/$name leaked Han characters: $value",
                    value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                )
                val baseVal = baseValues[name] ?: continue
                assertEquals("$localeDir/$name placeholder mismatch", placeholderSet(baseVal), placeholderSet(value))
            }
        }

        // Verify all 6 partial extra-locale XML catalogs match exact #1697 counts, placeholder sets, and AppStrings.kt parity.
        val keyByResource = AppStringKey.entries.associateBy { it.resourceName }
        val partialSpecs =
            listOf(
                Triple(HermesLocale.JA, "values-ja", 444),
                Triple(HermesLocale.KO, "values-ko", 384),
                Triple(HermesLocale.DE, "values-de", 384),
                Triple(HermesLocale.FR, "values-fr", 384),
                Triple(HermesLocale.ES, "values-es", 384),
                Triple(HermesLocale.PT_BR, "values-pt-rBR", 384),
            )
        var totalTranslatedPairs = enDefaultStrings.size + zhStrings.size + arStrings.size
        for ((locale, dirName, expectedCount) in partialSpecs) {
            val file = File(resDir, "$dirName/strings_parity.xml")
            assertTrue("Missing $dirName/strings_parity.xml", file.isFile)
            val entries = parseStringResources(file)
            assertEquals("$dirName key count mismatch", expectedCount, entries.size)
            for ((name, rawXml) in entries) {
                val enumKey = checkNotNull(keyByResource[name]) { "Unknown key $name in $dirName" }
                val unescaped = unescapeAndroidXml(rawXml)
                assertEquals(
                    "$dirName/$name drifted from AppStrings.resolve",
                    AppStrings.resolve(locale, enumKey),
                    unescaped,
                )
                assertEquals(
                    "$dirName/$name placeholder mismatch",
                    placeholderSet(enDefaultStrings.getValue(name)),
                    placeholderSet(unescaped),
                )
                if (locale != HermesLocale.JA) {
                    assertFalse(
                        "$dirName/$name leaked Han characters: $unescaped",
                        unescaped.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                }
            }
            totalTranslatedPairs += entries.size
        }
        assertEquals("Total translated key*locale pairs must match #1697", 4803, totalTranslatedPairs)
        val arRaw = File(resDir, "values-ar/strings_parity.xml").readText(Charsets.UTF_8)
        assertEquals("values-ar/strings_parity.xml must preserve both LRM marks", 2, arRaw.count { it == '\u200e' })
    }

    private fun unescapeAndroidXml(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                val nxt = value[i + 1]
                when (nxt) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    '\'', '"', '@', '?', '\\' -> out.append(nxt)
                    else -> {
                        out.append('\\')
                        out.append(nxt)
                    }
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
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

    private fun parseXml(file: File) = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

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

    @Test
    fun quickSettingsAndFirstUseHaveTheSameLabelsInTheCatalogAndInResources() {
        val base = locateResDir()
        val catalog =
            mapOf(
                HermesLocale.ZH_CN to "values-b+zh+Hans",
                HermesLocale.EN to "values-en",
                HermesLocale.AR to "values-ar",
            )
        val prefixes =
            listOf(
                "PRESET_",
                "MENU_",
                "START_",
                "GUIDE_",
                "SETUP_",
                "TOOLS_",
                "TOOL_",
                "SIDEBAR_",
                "EFFORT_",
                "TOP_",
                "FIND_",
                "SITE_",
                "CONTROL_",
                "SHARE_",
                "DELETE_",
                "KEYS_",
                "MODE_REVIEW_",
                "LANGUAGE_",
            )
        val placeholderRegex = Regex("%\\d+\\$[sd]")
        for ((locale, folder) in catalog) {
            val resources = parseStringResources(File(base, "$folder/strings_parity.xml"))
            val labels = AppStringKey.entries.filter { entry -> prefixes.any(entry.name::startsWith) }
            val names = labels.map { it.name }
            for (key in listOf("PRESET_LAYOUT_VALUE", "PRESET_SIMPLE", "START_CONNECT", "MENU_MORE", "SETUP_GENERAL")) {
                assertTrue("Missing $key for $locale", key in names)
            }
            for (key in labels) {
                val value = AppStrings.resolve(locale, key)
                assertEquals("$locale $key", resources[key.resourceName], value)
                assertTrue("$locale $key", value.isNotBlank())
                if (locale != HermesLocale.ZH_CN) assertFalse("$locale $key", value.any { it in '一'..'龥' })
                if (locale != HermesLocale.ZH_CN) {
                    val expectedTokens =
                        placeholderRegex
                            .findAll(AppStrings.resolve(HermesLocale.ZH_CN, key))
                            .map { it.value }
                            .sorted()
                            .toList()
                    val actualTokens =
                        placeholderRegex
                            .findAll(value)
                            .map { it.value }
                            .sorted()
                            .toList()
                    assertEquals("$locale $key placeholders", expectedTokens, actualTokens)
                }
            }
        }
        assertTrue(
            "Arabic CONTROL_SCOPE must state conditional activation",
            AppStrings.resolve(HermesLocale.AR, AppStringKey.CONTROL_SCOPE).startsWith("عند التفعيل"),
        )
        val blocked =
            SessionSidebarItem(
                key = "session:a:1",
                title = "Main",
                status = null,
                selected = false,
                lastActiveAt = 1L,
                onSelect = {},
                sessionIds = setOf("a:1"),
                reviewAliases = setOf("a:2"),
            ).withActivityGuards(emptySet(), running = setOf("a:2"), locale = HermesLocale.EN)
        assertEquals(
            AppStrings.resolve(HermesLocale.EN, AppStringKey.DELETE_BLOCKED_RELATED),
            blocked.deletionBlockedReason,
        )
        assertFalse(blocked.deletionBlockedReason.orEmpty().any { it in '一'..'龥' })
        val localFallback =
            resolveEffectiveSidebarServers(
                savedServers = emptyList(),
                serverName = "Local",
                serverHealth = null,
                currentServerOriginKey = phoneOrigin.toString(),
            ).single()
        assertTrue(localFallback.isLocal)
        val unverifiedLocalFallback =
            resolveEffectiveSidebarServers(
                savedServers = emptyList(),
                serverName = phoneOrigin.toString(),
                serverHealth = ServerHealthSnapshot(phoneOrigin.toString(), ServerHealthState.HEALTHY, checkedAt = 1L),
                currentServerOriginKey = null,
            ).single()
        assertFalse(unverifiedLocalFallback.isLocal)
        assertEquals(null, unverifiedLocalFallback.health)
    }

    @Test
    fun allThreeLayoutsAreFindableAfterALanguageChangeWithoutLosingOldSearchTerms() {
        val modes = listOf("简洁", "进阶", "完整", "新手", "会话菜单")
        for (
        (locale, terms) in
        listOf(
            HermesLocale.EN to listOf("Quick settings", "Menu layout", "Simple", "Full"),
            HermesLocale.AR to listOf("الإعدادات السريعة", "تخطيط القائمة", "مبسط", "متقدم", "كامل"),
        )
        ) {
            for (term in terms + modes) {
                val item = filterLocalSettingsEntries(term, locale).single { it.localPage == "preset" }
                assertEquals(AppStrings.resolve(locale, AppStringKey.PRESET_LAYOUT), item.title)
                assertEquals(AppStrings.resolve(locale, AppStringKey.SETUP_GENERAL), item.groupLabel)
            }
            val advanced = AppStrings.resolve(locale, AppStringKey.SETUP_ADVANCED)
            assertEquals("advanced", filterLocalSettingsEntries(advanced, locale).first().localPage)
        }
    }

    @Test
    fun extraLanguagesNameTheSameControlsInQuickStartAndTheLayoutPicker() {
        val settings =
            mapOf(
                HermesLocale.JA to "クイック設定",
                HermesLocale.KO to "빠른 설정",
                HermesLocale.DE to "Schnelleinstellungen",
                HermesLocale.FR to "Réglages rapides",
                HermesLocale.ES to "Ajustes rápidos",
                HermesLocale.PT_BR to "Configurações rápidas",
            )
        for ((locale, title) in settings) {
            fun label(key: AppStringKey): String = AppStrings.resolve(locale, key)
            assertEquals(title, label(AppStringKey.PRESET_QUICK))
            val labels = InterfaceMode.entries.map { label(it.labelKey) }
            assertEquals(3, labels.distinct().size)
            val descriptions = InterfaceMode.entries.map { label(it.descriptionKey) }
            assertEquals(3, descriptions.distinct().size)
            for (mode in InterfaceMode.entries) {
                val option = label(mode.labelKey)
                val value = AppStrings.resolve(locale, AppStringKey.PRESET_LAYOUT_VALUE, option)
                assertTrue(value, option in value && label(AppStringKey.PRESET_LAYOUT) in value && '%' !in value)
                assertTrue(option, option in label(AppStringKey.PRESET_SUMMARY))
                val detail = label(mode.descriptionKey)
                assertTrue(mode.name, detail.isNotBlank() && detail.length <= 42)
                assertTrue(mode.name, detail != AppStrings.resolve(HermesLocale.EN, mode.descriptionKey))
            }
            for (key in listOf(AppStringKey.NAV_SETTINGS, AppStringKey.START_GUIDE, AppStringKey.START_REVIEW_TIPS)) {
                assertTrue(key.name, label(key) in label(AppStringKey.START_REPLAY))
            }
            for (key in listOf(AppStringKey.START_CONNECT_HINT, AppStringKey.START_CHAT_HINT, AppStringKey.START_PHONE_HINT)) {
                assertTrue(key.name, label(key).isNotBlank() && label(key) != AppStrings.resolve(HermesLocale.EN, key))
            }
        }
    }

    @Test
    fun localizedChatWarningsAndGuideActionsKeepTheirUserTextAndScope() {
        val title = "Plan %1\$s · 75%"
        val assistant = "Helper %2\$s"
        val id = profileSessionKey("alpha", "doc")
        val item =
            SessionSidebarItem(
                key = "session:$id",
                title = title,
                status = null,
                selected = true,
                lastActiveAt = 3L,
                onSelect = { error("Preview must not open the chat") },
                sessionIds = setOf(id),
                profileName = "alpha",
                sourceChannel = "gateway",
            )
        val allowed = assessSessionDelete(item, null)
        val blocked = assessSessionDelete(item.copy(hasLocalDraft = true), null)
        assertTrue(allowed.canDelete)
        assertFalse(blocked.canDelete)
        for (locale in HermesLocale.explicitLocales) {
            fun label(key: AppStringKey): String = AppStrings.resolve(locale, key)
            val overwrite = AppStrings.resolve(locale, AppStringKey.TOP_OVERWRITE, title)
            assertTrue(overwrite, title in overwrite)
            if (locale != HermesLocale.EN) {
                for (key in listOf(AppStringKey.TOP_BACK, AppStringKey.TOP_SEARCH, AppStringKey.TOP_RENAME, AppStringKey.TOP_OPEN_SPLIT)) {
                    assertTrue(key.name, label(key) != AppStrings.resolve(HermesLocale.EN, key))
                }
            }
            val impact = allowed.warningText(locale)
            assertTrue(impact, title in impact)
            assertTrue(impact, blocked.warningText(locale).endsWith(label(AppStringKey.MENU_HANDLE_DRAFT)))
            val add = AppStrings.resolve(locale, AppStringKey.START_ADD_DRAFT, title, assistant)
            assertTrue(add, title in add && assistant in add)
            assertTrue(assistant, assistant in AppStrings.resolve(locale, AppStringKey.START_ACTIVE, assistant))
            assertTrue(locale.name, label(AppStringKey.START_ACTIVITY_HINT) != label(AppStringKey.START_ACTIVITY_RTL))
            for (mode in InterfaceMode.entries) {
                val term = label(mode.labelKey)
                assertTrue(term, filterLocalSettingsEntries(term, locale).any { it.localPage == "preset" })
            }
            if (locale != HermesLocale.EN) {
                assertFalse(locale.name, impact == allowed.warningText(HermesLocale.EN))
                assertFalse(locale.name, add == AppStrings.resolve(HermesLocale.EN, AppStringKey.START_ADD_DRAFT, title, assistant))
            }
        }
    }

    @Test
    fun starterMessagesKeepTheirIdentityAndNeverRequestImmediateScheduling() {
        val original = OnboardingDefaults.starterIdeas
        val english = OnboardingDefaults.starterIdeas(HermesLocale.EN)
        val arabic = OnboardingDefaults.starterIdeas(HermesLocale.AR)
        assertEquals(listOf("plan_day", "explain_code", "summarize_doc", "automate_routine"), original.map { it.id })
        for (locale in HermesLocale.entries) {
            val list = OnboardingDefaults.starterIdeas(locale)
            assertEquals(original.map { it.id }, list.map { it.id })
            assertEquals(4, list.map { it.prompt }.distinct().size)
            assertTrue(list.all { it.title.isNotBlank() && it.prompt.isNotBlank() })
        }
        assertEquals(original, OnboardingDefaults.starterIdeas(HermesLocale.SYSTEM))
        assertTrue(original.last().prompt.endsWith("暂不创建任务。"))
        assertTrue(english.last().prompt.endsWith("Do not create a task yet."))
        assertTrue(arabic.last().prompt.endsWith("ولا تنشئ مهمة الآن."))
        assertEquals("تخطيط القائمة · متقدم", AppStrings.resolve(HermesLocale.AR, AppStringKey.PRESET_LAYOUT_VALUE, "متقدم"))
    }

    @Test
    fun translatedExamplesKeepTheVisibleTitleAndTheExactDraftTogether() {
        fun verify(
            locale: HermesLocale,
            vararg expected: String,
        ) {
            val ideas = OnboardingDefaults.starterIdeas(locale)
            assertEquals(locale.name, expected.toList(), ideas.flatMap { listOf(it.title, it.prompt) })
        }

        verify(
            HermesLocale.JA,
            "今日の優先順位を決める",
            "まず今日やることを私に聞いてから、特に大切なことを3つ選ぶのを手伝ってください。",
            "技術用語を身近な例で理解する",
            "キャッシュとは何か、身近な例を使って説明してください。",
            "文書や表を要約する",
            "このあと資料を送ります。主な結論、リスク、次にやることをまとめてください。",
            "毎週のリマインダーを下書きする",
            "毎週月曜日にやることを知らせる文面を考えてください。まず下書きを見せてください。まだタスクは作成しないでください。",
        )
        verify(
            HermesLocale.KO,
            "오늘 할 일의 우선순위 정하기",
            "오늘 할 일이 무엇인지 먼저 물어본 다음, 가장 중요한 일 세 가지를 고를 수 있게 도와주세요.",
            "기술 개념 쉽게 이해하기",
            "캐시가 무엇인지 일상생활의 예를 들어 설명해 주세요.",
            "문서나 표 요약하기",
            "잠시 후에 자료를 보낼게요. 주요 결론과 위험 요소, 다음에 할 일을 정리해 주세요.",
            "주간 알림 초안 작성하기",
            "매주 월요일에 할 일을 알려 줄 알림 문구를 작성해 주세요. 먼저 초안을 보여 주세요. 아직 작업을 만들지 마세요.",
        )
        verify(
            HermesLocale.DE,
            "Meinen Tag planen",
            "Frag mich zuerst, was ich heute vorhabe. Hilf mir dann, die drei wichtigsten Aufgaben auszuwählen.",
            "Einen Fachbegriff verstehen",
            "Erkläre mir an einem Beispiel aus dem Alltag, was ein Cache ist.",
            "Ein Dokument oder eine Tabelle zusammenfassen",
            "Ich schicke dir gleich ein Dokument. Fasse bitte die wichtigsten Ergebnisse, Risiken und nächsten Schritte zusammen.",
            "Eine wöchentliche Erinnerung entwerfen",
            "Entwirf eine Erinnerung an meine Aufgaben für jeden Montag. Zeig mir zuerst den Entwurf. Lege noch keine Aufgabe an.",
        )
        verify(
            HermesLocale.FR,
            "Organiser ma journée",
            "Demandez-moi ce que je dois faire aujourd’hui, puis aidez-moi à choisir les trois tâches les plus importantes.",
            "Comprendre un terme technique",
            "Expliquez-moi ce qu’est un cache à l’aide d’un exemple de la vie quotidienne.",
            "Résumer un document ou un tableau",
            "Je vais vous envoyer un document. Résumez les principales conclusions, les risques et les prochaines étapes.",
            "Rédiger un rappel hebdomadaire",
            "Rédigez un rappel de mes tâches pour chaque lundi. Montrez-moi d’abord le brouillon. Ne créez pas encore de tâche.",
        )
        verify(
            HermesLocale.ES,
            "Organizar mi día",
            "Pregúntame qué tengo que hacer hoy y ayúdame a elegir las tres tareas más importantes.",
            "Entender un concepto técnico",
            "Explícame qué es una memoria caché con un ejemplo de la vida cotidiana.",
            "Resumir un documento o una tabla",
            "Enseguida te enviaré un documento. Resume las conclusiones principales, los riesgos y los próximos pasos.",
            "Redactar un recordatorio semanal",
            "Redacta un recordatorio de mis tareas para cada lunes. Muéstrame primero el borrador. No crees ninguna tarea todavía.",
        )
        verify(
            HermesLocale.PT_BR,
            "Planejar meu dia",
            "Primeiro, pergunte o que tenho para fazer hoje. Depois, me ajude a escolher as três tarefas mais importantes.",
            "Entender um conceito técnico",
            "Explique o que é memória cache com um exemplo do dia a dia.",
            "Resumir um documento ou uma tabela",
            "Vou enviar um documento em seguida. Resuma as principais conclusões, os riscos e os próximos passos.",
            "Esboçar um lembrete semanal",
            "Escreva um lembrete das minhas tarefas para toda segunda-feira. Mostre o rascunho primeiro. Ainda não crie nenhuma tarefa.",
        )
    }

    @Test
    fun deleteImpactPreservesTheLiteralTitleAndAllWarningsAcrossLocales() {
        val title = "Plan %1\$s · 75%"
        val item =
            SessionSidebarItem(
                key = "session:alpha:doc",
                title = title,
                status = null,
                selected = true,
                lastActiveAt = 3L,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("alpha", "doc")),
                profileName = "alpha",
                sourceChannel = "gateway",
            )
        val review = assessSessionDelete(item, null)
        assertTrue(review.canDelete)
        assertTrue(review.warningText.contains("永久删除「$title」"))
        assertTrue(review.warningText(HermesLocale.EN).contains("permanently deletes “$title”"))
        assertTrue(review.warningText(HermesLocale.AR).contains("\u2068${title}\u2069"))
        val blocked = assessSessionDelete(item.copy(hasLocalDraft = true), null)
        assertFalse(blocked.canDelete)
        assertTrue(blocked.warningText.endsWith("请先处理尚未发送的草稿。"))
        assertTrue(blocked.warningText(HermesLocale.EN).endsWith("Review your unsent draft first."))
        assertTrue(blocked.warningText(HermesLocale.AR).endsWith("راجع المسودة غير المرسلة أولا."))
    }

    @Test
    fun directoryFindsEveryDisplayedModuleNameAndPreservesItsGroupAndTarget() {
        val entries = filterParityRouteCatalog("")
        assertTrue(entries.any { it.route == ParityRoute.OnboardingReplay })
        assertTrue(entries.any { it.route == ParityRoute.SkillCurator })
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            for (entry in entries) {
                val placement = entry.route.placement()
                val name = placement.localizedTitle(locale)
                assertTrue(name.isNotBlank())
                if (locale != HermesLocale.ZH_CN) assertFalse(name, name.any { it in '一'..'龥' })
                assertTrue(name, entry in filterParityRouteCatalog("  $name  ", entry.group, locale))
                assertTrue(name, entry in filterParityRouteCatalog(placement.title, locale = locale))
                val other = ParityRouteGroup.entries.first { it != entry.group }
                assertFalse(name, entry in filterParityRouteCatalog(name, other, locale))
            }
        }
        val results = filterParityRouteCatalog("تثبيت المهارات وإدارتها", locale = HermesLocale.AR)
        assertEquals(ParityRoute.SkillCurator, results.single().route)
        val group = filterParityRouteCatalog("Memory and skills", locale = HermesLocale.EN)
        assertTrue(group.any { it.route == ParityRoute.SkillCurator })
        assertTrue(group.any { it.route == ParityRoute.MemoryEditor })
    }

    @Test
    fun guideProblemsKeepTheExactCauseAndRenderInTheCurrentLanguage() {
        assertEquals(null, guidanceReadKey(null))
        val keys = ServiceIssue.entries.map { requireNotNull(guidanceReadKey(it)) }
        assertEquals(ServiceIssue.entries.size, keys.toSet().size)
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            assertEquals(keys.size, keys.map { AppStrings.resolve(locale, it) }.toSet().size)
        }
        assertEquals(AppStringKey.GUIDE_OFFLINE, guidanceReadKey(ServiceIssue.OFFLINE))
        assertEquals(AppStringKey.GUIDE_APP_RESTRICTED, guidanceReadKey(ServiceIssue.APP_RESTRICTED))
        assertEquals(AppStringKey.GUIDE_PERMISSION, guidanceReadKey(ServiceIssue.PERMISSION))
        assertEquals(AppStringKey.GUIDE_AUTHENTICATION, guidanceReadKey(ServiceIssue.AUTHENTICATION))
        val session = SessionState("guide").apply { botProfile = "test" }
        val target = ExampleDestination(session, 1, "test", 9L)
        assertEquals(null, target.rejection(session, 1, "test", 9L, true))
        session.input = "keep"
        assertEquals(AppStringKey.GUIDE_DEST_DRAFT, target.rejection(session, 1, "test", 9L, true))
        assertEquals(AppStringKey.GUIDE_DEST_CHANGED, target.rejection(session, 1, "test", 10L, true))
        assertEquals("keep", session.input)
        session.input = ""
        session.forkQuarantined = true
        assertEquals(AppStringKey.GUIDE_DEST_READ_ONLY, target.rejection(session, 1, "test", 9L, true))
        assertTrue(session.input.isEmpty())
    }

    @Test
    fun menuUsesTheActiveLanguageForBuiltInThemesAndKeepsImportedNamesLiteral() {
        val theme = HermesThemePackSpec()
        val names = setOf("Window Light", "Hermes Warm Paper", "Forest", "Wallpaper colors")
        val modes = setOf("System default", "Light", "Dark")
        val all =
            HermesThemePack.entries.flatMap { palette ->
                HermesThemeMode.entries.map { mode -> theme.copy(themePack = palette, themeMode = mode) }
            }
        val expected = names.flatMap { name -> modes.map { "$name · $it" } }.toSet()
        assertEquals(expected, all.map { it.settingsAppearance(HermesLocale.EN) }.toSet())
        assertEquals(all.size, all.map { it.settingsAppearance(HermesLocale.AR) }.toSet().size)
        for (spec in all) {
            assertEquals("${spec.themePack.label} · ${spec.themeMode.label}", spec.settingsAppearance(HermesLocale.ZH_CN))
            assertFalse(spec.settingsAppearance(HermesLocale.AR).any { it in '一'..'龥' })
        }
        val custom = theme.copy(name = "Text size · 100% · 窗光", themeMode = HermesThemeMode.Dark)
        assertEquals("Text size · 100% · 窗光 · Dark", custom.settingsAppearance(HermesLocale.EN))
        assertEquals("\u2068Text size · 100% · 窗光\u2069 · داكن", custom.settingsAppearance(HermesLocale.AR))
        assertEquals("Text size · 100% · 窗光", custom.name)
    }

    @Test
    fun directoryKeepsTheTypedTitleAndTargetWhenTheDisplayLanguageChanges() {
        val languages = listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)
        for (source in HermesLocale.entries) {
            val settings = AppStrings.resolve(source, AppStringKey.NAV_SETTINGS)
            val pages = filterLocalSettingsEntries(settings, HermesLocale.AR).map { it.localPage }
            assertTrue(settings, "general" in pages && "advanced" in pages)
        }
        val modules = filterParityRouteCatalog("")
        for (typed in languages) {
            for (displayed in languages) {
                for (entry in modules) {
                    val name = entry.route.placement().localizedTitle(typed)
                    val hits = filterParityRouteCatalog("  $name  ", entry.group, displayed)
                    assertEquals("$typed → $displayed · $name", 1, hits.count { it.route == entry.route })
                    val other = ParityRouteGroup.entries.first { it != entry.group }
                    assertFalse(name, entry in filterParityRouteCatalog(name, other, displayed))
                }
                for (page in LOCAL_SETTINGS_SEARCH_ENTRIES) {
                    val name = AppStrings.resolve(typed, page.titleKey)
                    val hits = filterLocalSettingsEntries(" $name ", displayed)
                    val target = hits.single { it.localPage == page.localPage }
                    assertEquals("$typed → $displayed · $name", page.localPage, hits.first().localPage)
                    assertEquals(AppStrings.resolve(displayed, page.titleKey), target.title)
                    assertEquals(AppStrings.resolve(displayed, page.groupLabelKey), target.groupLabel)
                }
                val group = filterParityRouteCatalog(AppStrings.resolve(typed, AppStringKey.SETUP_MEMORY), locale = displayed)
                assertTrue(group.any { it.route == ParityRoute.SkillCurator })
                assertTrue(group.any { it.route == ParityRoute.MemoryEditor })
            }
        }
    }
}
