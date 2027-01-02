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
        assertEquals(expected, ids.map { TestXmlResources.getString(HermesLocale.EN, it.labelRes) })
        assertEquals(ConversationActionSection.Tools, defaultConversationActionSection(ConversationActionId.ContextUsage))
        assertEquals(R.drawable.ic_info, defaultConversationActionIcon(ConversationActionId.ContextUsage))
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR)) {
            val resIds =
                ids.map { it.labelRes } +
                    ids.mapNotNull { it.subtitleRes } +
                    ConversationActionSection.entries.map { it.titleRes } +
                    TranscriptDisplayMode.entries.map { it.labelKey }
            for (resId in resIds) {
                val label = TestXmlResources.getString(locale, resId)
                assertTrue(label.isNotBlank())
                assertFalse(label.any { it in '一'..'龥' })
            }
            assertEquals(ids.size, ids.map { TestXmlResources.getString(locale, it.labelRes) }.distinct().size)
        }
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        assertEquals("high", reasoningEffortLabel(" HIGH ", enRes, HermesLocale.EN))
        assertEquals("极高", reasoningEffortLabel("xhigh", zhRes, HermesLocale.ZH_CN))
        assertEquals("مرتفع جدا", reasoningEffortLabel("xhigh", arRes, HermesLocale.AR))
        assertEquals("new-level", reasoningEffortLabel(" new-level ", enRes, HermesLocale.EN))
        assertEquals("\u2068new-level\u2069", reasoningEffortLabel("new-level", arRes, HermesLocale.AR))
    }

    @Test
    fun toolSheetNeverReportsUnknownOrEstimatedContextUseAsAnExactZero() {
        val measured = SessionContextSummary(250L, 1000L, percent = 0)
        val unknown = measured.copy(usageKnown = false)
        val en = HermesLocale.EN
        val enRes = TestXmlResources.resourcesFor(en)
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        assertEquals("25% used · 250 / 1,000", measured.toolsUsageLabel(enRes, en))
        assertEquals("0% used · 0 / 1,000", measured.copy(usedTokens = 0L).toolsUsageLabel(enRes, en))
        assertEquals("About 25% used · 250 / 1,000", measured.copy(estimated = true).toolsUsageLabel(enRes, en))
        assertEquals("Usage unknown · Capacity 1,000", unknown.toolsUsageLabel(enRes, en))
        assertEquals("Usage unknown", unknown.copy(maxTokens = 0L).toolsUsageLabel(enRes, en))
        assertEquals("250 tokens used", measured.copy(maxTokens = 0L).toolsUsageLabel(enRes, en))
        assertEquals("About 250 tokens used", measured.copy(estimated = true, maxTokens = -1L).toolsUsageLabel(enRes, en))
        assertEquals("Usage unknown · Capacity 1,000", measured.copy(usedTokens = -1L).toolsUsageLabel(enRes, en))
        assertEquals("已用约 25% · 250 / 1,000", measured.copy(estimated = true).toolsUsageLabel(zhRes, HermesLocale.ZH_CN))
        assertEquals("المستخدم \u206625%\u2069 · \u2066250 / 1,000\u2069", measured.toolsUsageLabel(arRes, HermesLocale.AR))
        assertFalse(unknown.toolsUsageLabel(arRes, HermesLocale.AR).contains("250"))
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
        val unofficialToken =
            mapOf(
                HermesLocale.ZH_CN to "非官方",
                HermesLocale.EN to "unofficial",
                HermesLocale.AR to "غير رسمي",
                HermesLocale.DE to "inoffiziell",
                HermesLocale.ES to "no oficial",
                HermesLocale.FR to "non officiel",
                HermesLocale.JA to "非公式",
                HermesLocale.KO to "비공식",
                HermesLocale.PT_BR to "não oficial",
            )
        for (locale in HermesLocale.explicitLocales) {
            for (resId in listOf(R.string.parity_start_unofficial, R.string.parity_start_unofficial_short)) {
                val label = TestXmlResources.getString(locale, resId)
                assertTrue(label, label.contains("Hermes Agent"))
                val independent = unofficialToken.getValue(locale)
                assertTrue(label, label.contains(independent))
            }
            val shared = TestXmlResources.getString(locale, R.string.parity_start_shared_count, 12)
            assertTrue(shared, shared.contains("12") || shared.contains("١٢"))
            val impact = serverRemovalExplanation(site, locale, TestXmlResources.resourcesFor(locale))
            assertTrue(impact, site in impact)
            assertFalse(impact, "%1\$s" in impact)
        }
        val en = serverRemovalExplanation(site, HermesLocale.EN, TestXmlResources.resourcesFor(HermesLocale.EN))
        for (part in listOf("phone", "background", "folder", "drafts", "chats", "device registration")) {
            assertTrue(en, en.contains(part, ignoreCase = true))
        }
        val ar = serverRemovalExplanation(site, HermesLocale.AR, TestXmlResources.resourcesFor(HermesLocale.AR))
        for (part in listOf("الهاتف", "الخلفية", "المجلدات", "المسودات", "المحادثات", "تسجيل الجهاز")) {
            assertTrue(ar, ar.contains(part))
        }
        assertEquals(
            "移除「$site」的地址和登录，并停用此账号的手机、后台和文件夹授权。保留草稿和会话。远端设备登记仍需在原站撤销。",
            serverRemovalExplanation(site, HermesLocale.ZH_CN, TestXmlResources.resourcesFor(HermesLocale.ZH_CN)),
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
        assertEquals(
            "Android App Language Settings",
            TestXmlResources.getString(HermesLocale.EN, R.string.parity_language_open_system_settings),
        )
        assertEquals(
            "إعدادات لغة التطبيق في Android",
            TestXmlResources.getString(HermesLocale.AR, R.string.parity_language_open_system_settings),
        )
        assertEquals(
            "Android アプリの言語設定",
            TestXmlResources.getString(HermesLocale.JA, R.string.parity_language_open_system_settings),
        )
    }

    @Test
    fun testXmlResourcesFormatsArabicNumeralsConsistentlyAcrossJdkCldr() {
        assertEquals("ar", HermesLocale.AR.pinnedResourceLocale().toLanguageTag())
        assertEquals(
            "٣ استدعاءات أدوات",
            TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 3, 3),
        )
        assertTrue(
            TestXmlResources
                .getString(HermesLocale.AR, R.string.sys_misc_weekly_review_holiday_pause, 2027)
                .contains("٢٠٢٧"),
        )
    }

    @Test
    fun xmlStringsResolveAllParityKeysAcrossZhCnEnArAndExtraLocalesWithoutFormatErrors() {
        val parityKeys = parseStringResources(File(TestXmlResources.resDir, "values/strings_parity.xml")).keys
        assertEquals(813, parityKeys.count { it.startsWith("parity_") })
        assertEquals(setOf("workspace_folder_not_updated"), parityKeys.filterNot { it.startsWith("parity_") }.toSet())
        for (name in parityKeys) {
            val zh = TestXmlResources.getStringByName(HermesLocale.ZH_CN, name)
            val en = TestXmlResources.getStringByName(HermesLocale.EN, name)
            val ar = TestXmlResources.getStringByName(HermesLocale.AR, name)
            assertTrue("Empty zh-CN for $name", zh.isNotBlank())
            assertTrue("Empty en for $name", en.isNotBlank())
            assertTrue("Empty ar for $name", ar.isNotBlank())
        }

        assertTrue(TestXmlResources.getString(HermesLocale.ZH_CN, R.string.parity_chat_auto_archive_days, 14).contains("14"))
        assertTrue(TestXmlResources.getString(HermesLocale.EN, R.string.parity_chat_auto_archive_days, 14).contains("14"))
        val arArchiveDays = TestXmlResources.getString(HermesLocale.AR, R.string.parity_chat_auto_archive_days, 14)
        assertTrue(arArchiveDays.contains("14") || arArchiveDays.contains("١٤"))
        assertTrue(
            TestXmlResources
                .getString(HermesLocale.EN, R.string.parity_error_retry_countdown, "3m 10s", "14:20")
                .contains("3m 10s"),
        )
        assertEquals("チャット", TestXmlResources.getString(HermesLocale.JA, R.string.parity_nav_chats))
        assertEquals("채팅", TestXmlResources.getString(HermesLocale.KO, R.string.parity_nav_chats))
        assertEquals("Einstellungen", TestXmlResources.getString(HermesLocale.DE, R.string.parity_nav_settings))
        assertEquals("Paramètres", TestXmlResources.getString(HermesLocale.FR, R.string.parity_nav_settings))
        assertEquals("Configuración", TestXmlResources.getString(HermesLocale.ES, R.string.parity_nav_settings))
        assertEquals("Configurações", TestXmlResources.getString(HermesLocale.PT_BR, R.string.parity_nav_settings))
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

        val parityKeys = parseStringResources(File(TestXmlResources.resDir, "values/strings_parity.xml")).keys
        for (name in parityKeys) {
            val zhTemplate = TestXmlResources.getStringByName(HermesLocale.ZH_CN, name)
            val expected = arguments(zhTemplate)
            for (locale in HermesLocale.explicitLocales) {
                val text = TestXmlResources.getStringByName(locale, name)
                val context = "$locale $name"
                assertTrue(context, text.isNotBlank())
                assertEquals(context, expected, arguments(text))
                // Japanese labels legitimately share Han characters with Chinese.
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse(context, text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN })
                }
                val arity = sampleCount(zhTemplate)
                if (arity > 0) {
                    val samples = Array(arity) { (it + 1) * 17 }
                    val formatted = String.format(TestXmlResources.formatLocaleFor(locale), text, *samples)
                    assertEquals(context, formatted, TestXmlResources.getStringByName(locale, name, *samples))
                }
            }
        }
    }

    @Test
    fun xmlResourceCatalogsAndLocalesConfigMaintainStrictKeyAndPlaceholderParity() {
        val resDir = TestXmlResources.resDir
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

        assertEquals(
            "default EN XML must contain exactly 813 parity_ keys",
            813,
            enDefaultStrings.keys.count { it.startsWith("parity_") },
        )
        assertEquals(
            "Non-parity_ keys in strings_parity.xml must match expected additions",
            setOf("workspace_folder_not_updated"),
            enDefaultStrings.keys.filterNot { it.startsWith("parity_") }.toSet(),
        )
        assertEquals("zh-Hans XML keys must match default EN keys", enDefaultStrings.keys, zhStrings.keys)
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

        // Verify all 14 base XML files maintain full 9-locale parity with zero MissingTranslation ignores.
        val legacyAggregatedFiles =
            listOf(
                "strings.xml",
                "phone_assist_strings.xml",
                "workspace_widget.xml",
            )
        val allBaseFiles =
            listOf(
                "strings.xml",
                "phone_assist_strings.xml",
                "workspace_widget.xml",
                "strings_parity.xml",
                "strings_composer.xml",
                "strings_transcript.xml",
                "strings_backup_import.xml",
                "strings_dictation.xml",
                "strings_progress.xml",
                "strings_sharing.xml",
                "strings_grants.xml",
                "strings_approval.xml",
                "strings_chat_misc.xml",
                "strings_sys_misc.xml",
            )
        val baseValuesByFile =
            allBaseFiles.associateWith { path -> parseStringResources(File(resDir, "values/$path")) }
        val baseTranslatableByFile =
            allBaseFiles.associateWith { path -> parseTranslatableKeys(File(resDir, "values/$path")) }
        val basePluralsByFile =
            allBaseFiles.associateWith { path -> parsePluralResources(File(resDir, "values/$path")) }
        val baseValues =
            baseValuesByFile.values
                .flatMap { it.entries }
                .associate { it.key to it.value }
        val baseTranslatable =
            baseTranslatableByFile.values
                .flatten()
                .toSet()
        val basePlurals =
            buildMap<String, Map<String, String>> {
                for ((fileName, map) in basePluralsByFile) {
                    for ((pname, items) in map) {
                        assertFalse("Duplicate default plural $pname in $fileName", containsKey(pname))
                        put(pname, items)
                    }
                }
            }
        assertEquals("Expected all 14 base XML files", 14, allBaseFiles.size)
        assertEquals("Expected all 34 base plural resources", 34, basePlurals.size)

        fun assertNoMissingTranslationIgnore(file: File) {
            val doc = parseXml(file)
            val elements = doc.getElementsByTagName("*")
            for (i in 0 until elements.length) {
                val el = elements.item(i) as Element
                assertFalse(
                    "Unexpected tools:ignore=MissingTranslation in ${file.path}",
                    el.getAttribute("tools:ignore").contains("MissingTranslation"),
                )
            }
        }

        fun assertPluralPlaceholders(
            dirName: String,
            pluralName: String,
            qty: String,
            rawXml: String,
            baseItems: Map<String, String>,
        ) {
            val baseOtherPh = placeholderSet(baseItems.getValue("other"))
            val actualPh = placeholderSet(TestXmlResources.unescapeAndroidXml(rawXml))
            if (dirName == "values-ar" && qty in setOf("zero", "one", "two")) {
                val allowed =
                    buildList {
                        add(baseOtherPh)
                        if ("%1\$d" in baseOtherPh) {
                            add(baseOtherPh.filterNot { it == "%1\$d" })
                        }
                    }
                assertTrue(
                    "$dirName plural $pluralName[$qty] placeholder mismatch: $actualPh not in $allowed ($rawXml)",
                    actualPh in allowed,
                )
                return
            }
            val expectedPh =
                when {
                    // CLDR maps both 0 and 1 to 'one' in fr/pt-BR; Android Lint ImpliedQuantity requires %1$d.
                    dirName in setOf("values-fr", "values-pt-rBR") && qty == "one" -> baseOtherPh
                    dirName != "values-ar" && qty == "one" -> placeholderSet(baseItems.getValue("one"))
                    else -> baseOtherPh
                }
            assertEquals(
                "$dirName plural $pluralName[$qty] placeholder mismatch ($rawXml)",
                expectedPh,
                actualPh,
            )
        }

        for (fileName in allBaseFiles) {
            assertNoMissingTranslationIgnore(File(resDir, "values/$fileName"))
        }
        for ((name, value) in baseValues) {
            assertFalse(
                "default values/$name leaked Han characters: $value",
                value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
            )
        }
        for ((pname, items) in basePlurals) {
            assertEquals("values plural $pname categories mismatch", setOf("one", "other"), items.keys)
            for ((qty, value) in items) {
                assertTrue("Empty values plural $pname[$qty]", value.isNotBlank())
                assertFalse(
                    "default values plural $pname[$qty] leaked Han characters: $value",
                    value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                )
                assertPluralPlaceholders("values", pname, qty, value, items)
            }
        }
        val enFiles =
            File(resDir, "values-en")
                .listFiles { f -> f.extension == "xml" }
                .orEmpty()
                .sortedBy { it.name }
        val arFiles =
            File(resDir, "values-ar")
                .listFiles { f -> f.extension == "xml" }
                .orEmpty()
                .sortedBy { it.name }
        val expectedAggregatedFileNames =
            (listOf("strings.xml") + allBaseFiles.filterNot { it in legacyAggregatedFiles }).toSet()
        assertEquals("values-en XML file list mismatch", expectedAggregatedFileNames, enFiles.map { it.name }.toSet())
        assertEquals("values-ar XML file list mismatch", expectedAggregatedFileNames, arFiles.map { it.name }.toSet())
        for (file in enFiles + arFiles) {
            assertNoMissingTranslationIgnore(file)
        }
        val legacyTranslatable =
            legacyAggregatedFiles
                .flatMap { path -> baseTranslatableByFile.getValue(path) }
                .toSet()
        val legacyPlurals =
            legacyAggregatedFiles
                .flatMap { path -> basePluralsByFile.getValue(path).keys }
                .toSet()
        val enAll = mutableMapOf<String, String>()
        val arAll = mutableMapOf<String, String>()
        val enAllPlurals = mutableMapOf<String, Map<String, String>>()
        val arAllPlurals = mutableMapOf<String, Map<String, String>>()
        for ((dirName, files, targetStrings, targetPlurals) in listOf(
            Quad("values-en", enFiles, enAll, enAllPlurals),
            Quad("values-ar", arFiles, arAll, arAllPlurals),
        )) {
            for (file in files) {
                val fileStrings = parseStringResources(file)
                val filePlurals = parsePluralResources(file)
                if (file.name == "strings.xml") {
                    assertEquals("$dirName/strings.xml key parity mismatch", legacyTranslatable, fileStrings.keys)
                    assertEquals("$dirName/strings.xml plural parity mismatch", legacyPlurals, filePlurals.keys)
                } else {
                    assertEquals(
                        "$dirName/${file.name} key parity mismatch",
                        baseTranslatableByFile.getValue(file.name),
                        fileStrings.keys,
                    )
                    assertEquals(
                        "$dirName/${file.name} plural parity mismatch",
                        basePluralsByFile.getValue(file.name).keys,
                        filePlurals.keys,
                    )
                }
                for ((key, value) in fileStrings) {
                    assertFalse("Duplicate string $key in $dirName", targetStrings.containsKey(key))
                    targetStrings[key] = value
                }
                for ((pname, items) in filePlurals) {
                    assertFalse("Duplicate plural $pname in $dirName", targetPlurals.containsKey(pname))
                    targetPlurals[pname] = items
                }
            }
        }
        assertEquals("values-en translatable base keys mismatch", baseTranslatable, enAll.keys)
        assertEquals("values-ar translatable base keys mismatch", baseTranslatable, arAll.keys)
        assertEquals("values-en plural keys mismatch", basePlurals.keys, enAllPlurals.keys)
        assertEquals("values-ar plural keys mismatch", basePlurals.keys, arAllPlurals.keys)
        for ((localeDir, map) in listOf("values-en" to enAll, "values-ar" to arAll)) {
            for ((name, value) in map) {
                assertFalse(
                    "$localeDir/$name leaked Han characters: $value",
                    value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                )
                val baseVal = baseValues.getValue(name)
                assertEquals("$localeDir/$name placeholder mismatch", placeholderSet(baseVal), placeholderSet(value))
            }
        }

        val expectedCategoriesByDir =
            mapOf(
                "values-b+zh+Hans" to setOf("other"),
                "values-en" to setOf("one", "other"),
                "values-ar" to setOf("zero", "one", "two", "few", "many", "other"),
                "values-de" to setOf("one", "other"),
                "values-es" to setOf("one", "many", "other"),
                "values-fr" to setOf("one", "many", "other"),
                "values-ja" to setOf("other"),
                "values-ko" to setOf("other"),
                "values-pt-rBR" to setOf("one", "many", "other"),
            )

        var totalPluralPairs = 0
        for ((dirName, pluralMap) in listOf("values-en" to enAllPlurals, "values-ar" to arAllPlurals)) {
            val expectedCategories = expectedCategoriesByDir.getValue(dirName)
            for ((pname, items) in pluralMap) {
                assertEquals("$dirName plural $pname categories mismatch", expectedCategories, items.keys)
                for ((qty, value) in items) {
                    assertTrue("Empty $dirName plural item $pname[$qty]", value.isNotBlank())
                    assertFalse(
                        "$dirName plural $pname[$qty] leaked Han: $value",
                        value.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                    assertPluralPlaceholders(dirName, pname, qty, value, basePlurals.getValue(pname))
                }
            }
            if (dirName == "values-ar") {
                for (jobPlural in listOf("approval_jobs_more_with_base", "approval_jobs_more_bubble_with_base")) {
                    for ((qty, value) in pluralMap.getValue(jobPlural)) {
                        assertEquals(
                            "values-ar $jobPlural[$qty] must preserve %1\$s and %2\$d",
                            listOf("%1\$s", "%2\$d"),
                            placeholderSet(TestXmlResources.unescapeAndroidXml(value)),
                        )
                    }
                }
            }
            totalPluralPairs += pluralMap.size
        }

        // Verify zh-Hans and all 6 completed extra-locale directories match exact per-file parity across all 14 XMLs.
        val perFileOverlaySpecs =
            listOf(
                HermesLocale.ZH_CN to "values-b+zh+Hans",
                HermesLocale.DE to "values-de",
                HermesLocale.ES to "values-es",
                HermesLocale.FR to "values-fr",
                HermesLocale.JA to "values-ja",
                HermesLocale.KO to "values-ko",
                HermesLocale.PT_BR to "values-pt-rBR",
            )
        var totalParityPairs = enStrings.size + arStrings.size
        var totalBasePairs = enAll.size + arAll.size
        for ((locale, dirName) in perFileOverlaySpecs) {
            val dirPlurals = mutableMapOf<String, Map<String, String>>()
            val expectedCategories = expectedCategoriesByDir.getValue(dirName)
            for (fileName in allBaseFiles) {
                val file = File(resDir, "$dirName/$fileName")
                assertTrue("Missing $dirName/$fileName", file.isFile)
                assertNoMissingTranslationIgnore(file)
                val entries = parseStringResources(file)
                assertEquals(
                    "$dirName/$fileName key parity mismatch",
                    baseTranslatableByFile.getValue(fileName),
                    entries.keys,
                )
                val defaultMap = baseValuesByFile.getValue(fileName)
                for ((name, rawXml) in entries) {
                    val unescaped = TestXmlResources.unescapeAndroidXml(rawXml)
                    assertEquals(
                        "$dirName/$fileName:$name placeholder mismatch",
                        placeholderSet(defaultMap.getValue(name)),
                        placeholderSet(unescaped),
                    )
                    if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                        assertFalse(
                            "$dirName/$fileName:$name leaked Han characters: $unescaped",
                            unescaped.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                        )
                    }
                }
                val filePlurals = parsePluralResources(file)
                assertEquals(
                    "$dirName/$fileName plural parity mismatch",
                    basePluralsByFile.getValue(fileName).keys,
                    filePlurals.keys,
                )
                for ((pname, items) in filePlurals) {
                    assertFalse("Duplicate plural $pname in $dirName", dirPlurals.containsKey(pname))
                    dirPlurals[pname] = items
                    assertEquals("$dirName/$fileName plural $pname categories mismatch", expectedCategories, items.keys)
                    for ((qty, rawXml) in items) {
                        assertTrue("Empty $dirName/$fileName plural $pname[$qty]", rawXml.isNotBlank())
                        if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                            assertFalse(
                                "$dirName/$fileName plural $pname[$qty] leaked Han: $rawXml",
                                rawXml.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                            )
                        }
                        assertPluralPlaceholders(dirName, pname, qty, rawXml, basePlurals.getValue(pname))
                    }
                }
                if (fileName == "strings_parity.xml") {
                    totalParityPairs += entries.size
                }
                totalBasePairs += entries.size
            }
            assertEquals("$dirName plural set mismatch", basePlurals.keys, dirPlurals.keys)
            totalPluralPairs += dirPlurals.size
        }
        assertEquals(
            "Total translated parity key*locale pairs mismatch",
            enDefaultStrings.size * HermesLocale.explicitLocales.size,
            totalParityPairs,
        )
        assertEquals(
            "Total translated base key*locale pairs mismatch",
            baseTranslatable.size * HermesLocale.explicitLocales.size,
            totalBasePairs,
        )
        assertEquals(
            "Total translated plural*locale pairs mismatch",
            basePlurals.size * HermesLocale.explicitLocales.size,
            totalPluralPairs,
        )
        val arRaw = File(resDir, "values-ar/strings_parity.xml").readText(Charsets.UTF_8)
        assertEquals("values-ar/strings_parity.xml must preserve both LRM marks", 2, arRaw.count { it == '\u200e' })

        // Verify runtime plural formatting across all 9 explicit locales for widget and Wave 11 plurals.
        for (locale in HermesLocale.explicitLocales) {
            for (n in listOf(0, 1, 2, 3, 11, 100, 1_000_000)) {
                val widgetFormatted =
                    TestXmlResources.getQuantityString(locale, R.plurals.workspace_widget_messages_unread, n, n)
                assertTrue("$locale widget plural blank for $n", widgetFormatted.isNotBlank())
                if (locale != HermesLocale.AR) {
                    assertTrue("$locale widget plural missing $n: $widgetFormatted", widgetFormatted.contains("$n"))
                }
                val toolFormatted =
                    TestXmlResources.getQuantityString(locale, R.plurals.progress_tool_calls, n, n)
                assertTrue("$locale tool plural blank for $n", toolFormatted.isNotBlank())
                if (locale != HermesLocale.AR) {
                    assertTrue("$locale tool plural missing $n: $toolFormatted", toolFormatted.contains("$n"))
                }
                val jobsFormatted =
                    TestXmlResources.getQuantityString(
                        locale,
                        R.plurals.approval_jobs_more_with_base,
                        n,
                        "Cron",
                        n,
                    )
                assertTrue("$locale jobs plural missing base: $jobsFormatted", jobsFormatted.contains("Cron"))
                if (locale != HermesLocale.AR) {
                    assertTrue("$locale jobs plural missing $n: $jobsFormatted", jobsFormatted.contains("$n"))
                }
            }
        }
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )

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

    private fun parsePluralResources(file: File): Map<String, Map<String, String>> {
        assertTrue("Missing XML resource file: ${file.path}", file.isFile)
        val doc = parseXml(file)
        val nodes = doc.getElementsByTagName("plurals")
        return buildMap {
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                val name = el.getAttribute("name")
                assertTrue("Blank plurals name in ${file.path}", name.isNotBlank())
                assertFalse("Duplicate plurals $name in ${file.path}", containsKey(name))
                val items = el.getElementsByTagName("item")
                put(
                    name,
                    buildMap {
                        for (j in 0 until items.length) {
                            val item = items.item(j) as Element
                            put(item.getAttribute("quantity"), item.textContent.orEmpty())
                        }
                    },
                )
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
        val base = TestXmlResources.resDir
        val catalog =
            mapOf(
                HermesLocale.ZH_CN to "values-b+zh+Hans",
                HermesLocale.EN to "values-en",
                HermesLocale.AR to "values-ar",
            )
        val prefixes =
            listOf(
                "parity_preset_",
                "parity_menu_",
                "parity_start_",
                "parity_guide_",
                "parity_setup_",
                "parity_tools_",
                "parity_tool_",
                "parity_sidebar_",
                "parity_effort_",
                "parity_top_",
                "parity_find_",
                "parity_site_",
                "parity_control_",
                "parity_share_",
                "parity_delete_",
                "parity_keys_",
                "parity_mode_review_",
                "parity_language_",
            )
        val placeholderRegex = Regex("%\\d+\\$[sd]")
        val zhAll = parseStringResources(File(base, "values-b+zh+Hans/strings_parity.xml"))
        for ((locale, folder) in catalog) {
            val resources = parseStringResources(File(base, "$folder/strings_parity.xml"))
            val labels = resources.keys.filter { name -> prefixes.any(name::startsWith) }
            for (name in listOf(
                "parity_preset_layout_value",
                "parity_preset_simple",
                "parity_start_connect",
                "parity_menu_more",
                "parity_setup_general",
            )) {
                assertTrue("Missing $name for $locale", name in labels)
            }
            for (name in labels) {
                val value = TestXmlResources.getStringByName(locale, name)
                assertEquals("$locale $name", TestXmlResources.unescapeAndroidXml(resources.getValue(name)), value)
                assertTrue("$locale $name", value.isNotBlank())
                if (locale != HermesLocale.ZH_CN) assertFalse("$locale $name", value.any { it in '一'..'龥' })
                if (locale != HermesLocale.ZH_CN) {
                    val expectedTokens =
                        placeholderRegex
                            .findAll(zhAll.getValue(name))
                            .map { it.value }
                            .sorted()
                            .toList()
                    val actualTokens =
                        placeholderRegex
                            .findAll(value)
                            .map { it.value }
                            .sorted()
                            .toList()
                    assertEquals("$locale $name placeholders", expectedTokens, actualTokens)
                }
            }
        }
        assertTrue(
            "Arabic CONTROL_SCOPE must state conditional activation",
            TestXmlResources.getString(HermesLocale.AR, R.string.parity_control_scope).startsWith("عند التفعيل"),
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
            ).withActivityGuards(emptySet(), running = setOf("a:2"))
        assertEquals(R.string.parity_delete_blocked_related, blocked.deletionBlockedReasonRes)
        assertFalse(TestXmlResources.getString(HermesLocale.EN, blocked.deletionBlockedReasonRes!!).any { it in '一'..'龥' })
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
            val ctx = TestXmlResources.multiLocaleContext(locale)
            for (term in terms + modes) {
                val item = filterLocalSettingsEntries(term, ctx, locale).single { it.localPage == "preset" }
                assertEquals(R.string.parity_preset_layout, item.titleRes)
                assertEquals(R.string.parity_setup_general, item.groupLabelRes)
            }
            val advanced = TestXmlResources.getString(locale, R.string.parity_setup_advanced)
            assertEquals("advanced", filterLocalSettingsEntries(advanced, ctx, locale).first().localPage)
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
            fun label(resId: Int): String = TestXmlResources.getString(locale, resId)
            assertEquals(title, label(R.string.parity_preset_quick))
            val labels = InterfaceMode.entries.map { label(it.labelKey) }
            assertEquals(3, labels.distinct().size)
            val descriptions = InterfaceMode.entries.map { label(it.descriptionKey) }
            assertEquals(3, descriptions.distinct().size)
            for (mode in InterfaceMode.entries) {
                val option = label(mode.labelKey)
                val value = TestXmlResources.getString(locale, R.string.parity_preset_layout_value, option)
                assertTrue(value, option in value && label(R.string.parity_preset_layout) in value && '%' !in value)
                assertTrue(option, option in label(R.string.parity_preset_summary))
                val detail = label(mode.descriptionKey)
                assertTrue(mode.name, detail.isNotBlank() && detail.length <= 42)
                assertTrue(mode.name, detail != TestXmlResources.getString(HermesLocale.EN, mode.descriptionKey))
            }
            for (resId in listOf(R.string.parity_nav_settings, R.string.parity_start_guide, R.string.parity_start_review_tips)) {
                assertTrue("$resId", label(resId) in label(R.string.parity_start_replay))
            }
            for (resId in listOf(R.string.parity_start_connect_hint, R.string.parity_start_chat_hint, R.string.parity_start_phone_hint)) {
                assertTrue("$resId", label(resId).isNotBlank() && label(resId) != TestXmlResources.getString(HermesLocale.EN, resId))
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
            val res = TestXmlResources.resourcesFor(locale)
            val ctx = TestXmlResources.multiLocaleContext(locale)

            fun label(resId: Int): String = TestXmlResources.getString(locale, resId)
            val overwrite = TestXmlResources.getString(locale, R.string.parity_top_overwrite, title)
            assertTrue(overwrite, title in overwrite)
            if (locale != HermesLocale.EN) {
                for (resId in listOf(
                    R.string.parity_top_back,
                    R.string.parity_top_search,
                    R.string.parity_top_rename,
                    R.string.parity_top_open_split,
                )) {
                    assertTrue("$resId", label(resId) != TestXmlResources.getString(HermesLocale.EN, resId))
                }
            }
            val impact = allowed.warningText(res, locale)
            assertTrue(impact, title in impact)
            assertTrue(impact, blocked.warningText(res, locale).endsWith(label(R.string.parity_menu_handle_draft)))
            val add = TestXmlResources.getString(locale, R.string.parity_start_add_draft, title, assistant)
            assertTrue(add, title in add && assistant in add)
            assertTrue(assistant, assistant in TestXmlResources.getString(locale, R.string.parity_start_active, assistant))
            assertTrue(locale.name, label(R.string.parity_start_activity_hint) != label(R.string.parity_start_activity_rtl))
            for (mode in InterfaceMode.entries) {
                val term = label(mode.labelKey)
                assertTrue(term, filterLocalSettingsEntries(term, ctx, locale).any { it.localPage == "preset" })
            }
            if (locale != HermesLocale.EN) {
                val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
                assertFalse(locale.name, impact == allowed.warningText(enRes, HermesLocale.EN))
                assertFalse(
                    locale.name,
                    add ==
                        TestXmlResources.getString(
                            HermesLocale.EN,
                            R.string.parity_start_add_draft,
                            title,
                            assistant,
                        ),
                )
            }
        }
    }

    @Test
    fun starterMessagesKeepTheirIdentityAndNeverRequestImmediateScheduling() {
        val original = OnboardingDefaults.starterIdeas
        assertEquals(listOf("plan_day", "explain_code", "summarize_doc", "automate_routine"), original.map { it.id })
        for (locale in HermesLocale.entries) {
            val prompts = original.map { TestXmlResources.getString(locale, it.promptRes) }
            val titles = original.map { TestXmlResources.getString(locale, it.titleRes) }
            assertEquals(4, prompts.distinct().size)
            assertTrue(titles.all { it.isNotBlank() } && prompts.all { it.isNotBlank() })
        }
        assertTrue(TestXmlResources.getString(HermesLocale.ZH_CN, original.last().promptRes).endsWith("暂不创建任务。"))
        assertTrue(TestXmlResources.getString(HermesLocale.EN, original.last().promptRes).endsWith("Do not create a task yet."))
        assertTrue(TestXmlResources.getString(HermesLocale.AR, original.last().promptRes).endsWith("ولا تنشئ مهمة الآن."))
        assertEquals("تخطيط القائمة · متقدم", TestXmlResources.getString(HermesLocale.AR, R.string.parity_preset_layout_value, "متقدم"))
    }

    @Test
    fun translatedExamplesKeepTheVisibleTitleAndTheExactDraftTogether() {
        fun verify(
            locale: HermesLocale,
            vararg expected: String,
        ) {
            val actual =
                OnboardingDefaults.starterIdeas.flatMap {
                    listOf(
                        TestXmlResources.getString(locale, it.titleRes),
                        TestXmlResources.getString(locale, it.promptRes),
                    )
                }
            assertEquals(locale.name, expected.toList(), actual)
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
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        assertTrue(review.warningText(zhRes, HermesLocale.ZH_CN).contains("永久删除「$title」"))
        assertTrue(review.warningText(enRes, HermesLocale.EN).contains("permanently deletes “$title”"))
        assertTrue(review.warningText(arRes, HermesLocale.AR).contains("\u2068${title}\u2069"))
        val blocked = assessSessionDelete(item.copy(hasLocalDraft = true), null)
        assertFalse(blocked.canDelete)
        assertTrue(blocked.warningText(zhRes, HermesLocale.ZH_CN).endsWith("请先处理尚未发送的草稿。"))
        assertTrue(blocked.warningText(enRes, HermesLocale.EN).endsWith("Review your unsent draft first."))
        assertTrue(blocked.warningText(arRes, HermesLocale.AR).endsWith("راجع المسودة غير المرسلة أولا."))
    }

    @Test
    fun directoryFindsEveryDisplayedModuleNameAndPreservesItsGroupAndTarget() {
        val entries = filterParityRouteCatalog("", TestXmlResources.multiLocaleContext())
        assertTrue(entries.any { it.route == ParityRoute.OnboardingReplay })
        assertTrue(entries.any { it.route == ParityRoute.SkillCurator })
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            val ctx = TestXmlResources.multiLocaleContext(locale)
            for (entry in entries) {
                val placement = entry.route.placement()
                val name = TestXmlResources.getString(locale, placement.titleRes)
                val zhName = TestXmlResources.getString(HermesLocale.ZH_CN, placement.titleRes)
                assertTrue(name.isNotBlank())
                if (locale != HermesLocale.ZH_CN) assertFalse(name, name.any { it in '一'..'龥' })
                assertTrue(name, entry in filterParityRouteCatalog("  $name  ", ctx, entry.group, locale))
                assertTrue(name, entry in filterParityRouteCatalog(zhName, ctx, locale = locale))
                val other = ParityRouteGroup.entries.first { it != entry.group }
                assertFalse(name, entry in filterParityRouteCatalog(name, ctx, other, locale))
            }
        }
        val results =
            filterParityRouteCatalog(
                "تثبيت المهارات وإدارتها",
                TestXmlResources.multiLocaleContext(HermesLocale.AR),
                locale = HermesLocale.AR,
            )
        assertEquals(ParityRoute.SkillCurator, results.single().route)
        val group =
            filterParityRouteCatalog(
                "Memory and skills",
                TestXmlResources.multiLocaleContext(HermesLocale.EN),
                locale = HermesLocale.EN,
            )
        assertTrue(group.any { it.route == ParityRoute.SkillCurator })
        assertTrue(group.any { it.route == ParityRoute.MemoryEditor })
    }

    @Test
    fun guideProblemsKeepTheExactCauseAndRenderInTheCurrentLanguage() {
        assertEquals(null, guidanceReadKey(null))
        val keys = ServiceIssue.entries.map { requireNotNull(guidanceReadKey(it)) }
        assertEquals(ServiceIssue.entries.size, keys.toSet().size)
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)) {
            assertEquals(keys.size, keys.map { TestXmlResources.getString(locale, it) }.toSet().size)
        }
        assertEquals(R.string.parity_guide_offline, guidanceReadKey(ServiceIssue.OFFLINE))
        assertEquals(R.string.parity_guide_app_restricted, guidanceReadKey(ServiceIssue.APP_RESTRICTED))
        assertEquals(R.string.parity_guide_permission, guidanceReadKey(ServiceIssue.PERMISSION))
        assertEquals(R.string.parity_guide_authentication, guidanceReadKey(ServiceIssue.AUTHENTICATION))
        val session = SessionState("guide").apply { botProfile = "test" }
        val target = ExampleDestination(session, 1, "test", 9L)
        assertEquals(null, target.rejection(session, 1, "test", 9L, true))
        session.input = "keep"
        assertEquals(R.string.parity_guide_dest_draft, target.rejection(session, 1, "test", 9L, true))
        assertEquals(R.string.parity_guide_dest_changed, target.rejection(session, 1, "test", 10L, true))
        assertEquals("keep", session.input)
        session.input = ""
        session.forkQuarantined = true
        assertEquals(R.string.parity_guide_dest_read_only, target.rejection(session, 1, "test", 9L, true))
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
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)
        val arRes = TestXmlResources.resourcesFor(HermesLocale.AR)
        assertEquals(expected, all.map { it.settingsAppearance(enRes, HermesLocale.EN) }.toSet())
        assertEquals(all.size, all.map { it.settingsAppearance(arRes, HermesLocale.AR) }.toSet().size)
        for (spec in all) {
            assertEquals("${spec.themePack.label} · ${spec.themeMode.label}", spec.settingsAppearance(zhRes, HermesLocale.ZH_CN))
            assertFalse(spec.settingsAppearance(arRes, HermesLocale.AR).any { it in '一'..'龥' })
        }
        val custom = theme.copy(name = "Text size · 100% · 窗光", themeMode = HermesThemeMode.Dark)
        assertEquals("Text size · 100% · 窗光 · Dark", custom.settingsAppearance(enRes, HermesLocale.EN))
        assertEquals("\u2068Text size · 100% · 窗光\u2069 · داكن", custom.settingsAppearance(arRes, HermesLocale.AR))
        assertEquals("Text size · 100% · 窗光", custom.name)
    }

    @Test
    fun directoryKeepsTheTypedTitleAndTargetWhenTheDisplayLanguageChanges() {
        val languages = listOf(HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)
        for (source in HermesLocale.entries) {
            val settings = TestXmlResources.getString(source, R.string.parity_nav_settings)
            val pages =
                filterLocalSettingsEntries(
                    settings,
                    TestXmlResources.multiLocaleContext(HermesLocale.AR),
                    HermesLocale.AR,
                ).map { it.localPage }
            assertTrue(settings, "general" in pages && "advanced" in pages)
        }
        val modules = filterParityRouteCatalog("", TestXmlResources.multiLocaleContext())
        for (typed in languages) {
            for (displayed in languages) {
                val ctx = TestXmlResources.multiLocaleContext(displayed)
                for (entry in modules) {
                    val name = TestXmlResources.getString(typed, entry.route.placement().titleRes)
                    val hits = filterParityRouteCatalog("  $name  ", ctx, entry.group, displayed)
                    assertEquals("$typed → $displayed · $name", 1, hits.count { it.route == entry.route })
                    val other = ParityRouteGroup.entries.first { it != entry.group }
                    assertFalse(name, entry in filterParityRouteCatalog(name, ctx, other, displayed))
                }
                for (page in LOCAL_SETTINGS_SEARCH_ENTRIES) {
                    val name = TestXmlResources.getString(typed, page.titleRes)
                    val hits = filterLocalSettingsEntries(" $name ", ctx, displayed)
                    val target = hits.single { it.localPage == page.localPage }
                    assertEquals("$typed → $displayed · $name", page.localPage, hits.first().localPage)
                    assertEquals(page.titleRes, target.titleRes)
                    assertEquals(page.groupLabelRes, target.groupLabelRes)
                }
                val group =
                    filterParityRouteCatalog(
                        TestXmlResources.getString(typed, R.string.parity_setup_memory),
                        ctx,
                        locale = displayed,
                    )
                assertTrue(group.any { it.route == ParityRoute.SkillCurator })
                assertTrue(group.any { it.route == ParityRoute.MemoryEditor })
            }
        }
    }

    @Test
    fun multiLocaleContextDispatchesByRequestedLocaleWithoutStackCyclingOrSystemNpe() {
        val ctx = TestXmlResources.multiLocaleContext(HermesLocale.ZH_CN)
        val enFirst = ctx.forHermesLocale(HermesLocale.EN).resources.getString(R.string.parity_setup_general)
        val enSecond = ctx.forHermesLocale(HermesLocale.EN).resources.getString(R.string.parity_setup_general)
        assertEquals("General settings", enFirst)
        assertEquals("General settings", enSecond)
        assertEquals(
            TestXmlResources.getString(HermesLocale.AR, R.string.parity_setup_general),
            ctx.forHermesLocale(HermesLocale.AR).resources.getString(R.string.parity_setup_general),
        )
        assertTrue(
            ctx
                .forHermesLocale(HermesLocale.SYSTEM)
                .resources
                .getString(R.string.parity_setup_general)
                .isNotBlank(),
        )
    }

    @Test
    fun pluralCategoriesMatchCldrRulesAcrossAllNineLocalesIncludingRomanceManyAndArabicSixForms() {
        for (locale in listOf(HermesLocale.ZH_CN, HermesLocale.SYSTEM, HermesLocale.JA, HermesLocale.KO)) {
            for (n in listOf(0, 1, 2, 3, 11, 100, 1_000_000)) {
                assertEquals("$locale/$n", "other", TestXmlResources.pluralCategory(locale, n))
            }
        }
        for (locale in listOf(HermesLocale.EN, HermesLocale.DE)) {
            assertEquals("$locale/0", "other", TestXmlResources.pluralCategory(locale, 0))
            assertEquals("$locale/1", "one", TestXmlResources.pluralCategory(locale, 1))
            assertEquals("$locale/2", "other", TestXmlResources.pluralCategory(locale, 2))
            assertEquals("$locale/1000000", "other", TestXmlResources.pluralCategory(locale, 1_000_000))
        }
        for (locale in listOf(HermesLocale.FR, HermesLocale.PT_BR)) {
            assertEquals("$locale/0", "one", TestXmlResources.pluralCategory(locale, 0))
            assertEquals("$locale/1", "one", TestXmlResources.pluralCategory(locale, 1))
            assertEquals("$locale/2", "other", TestXmlResources.pluralCategory(locale, 2))
            assertEquals("$locale/1000000", "many", TestXmlResources.pluralCategory(locale, 1_000_000))
            assertEquals("$locale/2000000", "many", TestXmlResources.pluralCategory(locale, 2_000_000))
            assertEquals("$locale/1000001", "other", TestXmlResources.pluralCategory(locale, 1_000_001))
        }
        assertEquals("ES/0", "other", TestXmlResources.pluralCategory(HermesLocale.ES, 0))
        assertEquals("ES/1", "one", TestXmlResources.pluralCategory(HermesLocale.ES, 1))
        assertEquals("ES/2", "other", TestXmlResources.pluralCategory(HermesLocale.ES, 2))
        assertEquals("ES/1000000", "many", TestXmlResources.pluralCategory(HermesLocale.ES, 1_000_000))
        assertEquals("ES/1000001", "other", TestXmlResources.pluralCategory(HermesLocale.ES, 1_000_001))

        val arCases =
            listOf(
                0 to "zero",
                1 to "one",
                2 to "two",
                3 to "few",
                10 to "few",
                11 to "many",
                99 to "many",
                100 to "other",
                101 to "other",
                103 to "few",
                111 to "many",
                1_000_000 to "other",
            )
        for ((n, expected) in arCases) {
            assertEquals("AR/$n", expected, TestXmlResources.pluralCategory(HermesLocale.AR, n))
        }

        // Verify French and Portuguese 0->one and Spanish 0->other in progress_tool_calls.
        assertTrue(TestXmlResources.getQuantityString(HermesLocale.FR, R.plurals.progress_tool_calls, 0, 0).contains("appel d’outil"))
        assertTrue(TestXmlResources.getQuantityString(HermesLocale.FR, R.plurals.progress_tool_calls, 2, 2).contains("appels d’outils"))
        assertTrue(
            TestXmlResources
                .getQuantityString(HermesLocale.PT_BR, R.plurals.progress_tool_calls, 0, 0)
                .contains("chamada de ferramenta"),
        )
        assertTrue(
            TestXmlResources
                .getQuantityString(HermesLocale.PT_BR, R.plurals.progress_tool_calls, 2, 2)
                .contains("chamadas de ferramentas"),
        )
        assertTrue(
            TestXmlResources
                .getQuantityString(HermesLocale.ES, R.plurals.progress_tool_calls, 0, 0)
                .contains("llamadas a herramientas"),
        )
        assertTrue(
            TestXmlResources
                .getQuantityString(HermesLocale.ES, R.plurals.progress_tool_calls, 1, 1)
                .contains("llamada a herramienta"),
        )
        assertEquals("لا توجد استدعاءات أدوات", TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 0, 0))
        assertEquals("استدعاء أداة واحد", TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 1, 1))
        assertEquals("استدعاءا أداة", TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 2, 2))
        assertTrue(TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 3, 3).contains("استدعاءات أدوات"))
        assertTrue(TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 11, 11).contains("استدعاء أداة"))
        assertTrue(TestXmlResources.getQuantityString(HermesLocale.AR, R.plurals.progress_tool_calls, 100, 100).contains("استدعاء أداة"))
    }

    @Test
    fun unsupportedSystemLocaleFallsBackToEnglishLtrWithoutCrashingOrChineseBleed() {
        val svLocale = Locale.forLanguageTag("sv-SE")
        assertEquals(HermesLocale.EN, resolveHermesLocale(svLocale.toLanguageTag()))
        assertEquals(HermesLocale.EN, resolveEffectiveLocale(HermesLocale.SYSTEM, listOf(svLocale)))
        assertEquals(LayoutDirection.Ltr, resolveLayoutDirection(HermesLocale.SYSTEM, listOf(svLocale)))

        val bridge = FakeSystemLocaleBridge(appTags = emptyList(), system = listOf(svLocale))
        val store = InMemoryLocaleStore()
        val manager = AppLocaleManager(bridge, store)
        assertEquals(HermesLocale.SYSTEM, manager.currentSelection.value)
        assertEquals(HermesLocale.EN, manager.effectiveLocale.value)
        assertEquals(LayoutDirection.Ltr, manager.layoutDirection.value)
        assertFalse(manager.isRtl.value)
    }

    @Test
    fun wave11StringsAndAgentProgressCopyResolveAcrossAllNineLocalesAndDynamicSwitches() {
        val wave11ResIds =
            listOf(
                R.string.progress_channel_name,
                R.string.sharing_action_deny,
                R.string.grants_phone_running_manage,
                R.string.approval_title_edit,
                R.string.chat_misc_sidebar_tab_private,
                R.string.sys_misc_share_title,
            )
        val leadEntry =
            AgentProgressEntry(
                profileKey = "default",
                agentLabel = "Hermes",
                sessionKey = "s1",
                stage = AgentLiveStage.TOOL,
                toolCalls = 2,
                attentionNeeded = false,
                fromRelay = false,
                stoppable = true,
            )
        val enValues = wave11ResIds.map { TestXmlResources.getString(HermesLocale.EN, it) }
        for (locale in HermesLocale.explicitLocales) {
            val ctx = TestXmlResources.contextFor(locale)
            val resolved = wave11ResIds.map { TestXmlResources.getString(locale, it) }
            for ((idx, text) in resolved.withIndex()) {
                assertTrue("$locale res#$idx blank", text.isNotBlank())
                if (locale != HermesLocale.EN) {
                    assertFalse("$locale res#$idx matched EN: $text", text == enValues[idx])
                }
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse(
                        "$locale res#$idx leaked Han: $text",
                        text.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                    )
                }
            }
            val expectedDirection = if (locale == HermesLocale.AR) LayoutDirection.Rtl else LayoutDirection.Ltr
            assertEquals("$locale direction", expectedDirection, resolveLayoutDirection(locale, listOf(Locale.US)))

            val channel = AgentProgressCopy.channelName(locale, ctx)
            val title = AgentProgressCopy.title(leadEntry, 0, 1, locale, ctx)
            val toolCalls = AgentProgressCopy.toolCallsLabel(2, locale, ctx)
            assertEquals(TestXmlResources.getString(locale, R.string.progress_channel_name), channel)
            assertTrue("$locale title missing Hermes: $title", title.startsWith("Hermes"))
            assertTrue("$locale toolCalls blank", toolCalls.isNotBlank())
            if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                assertFalse(
                    "$locale title leaked Han: $title",
                    title.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN },
                )
            }
        }

        // Dynamic switching sequence: ZH_CN -> AR -> DE -> FR -> JA -> EN.
        var active = HermesLocale.ZH_CN
        val dynamicCtx = TestXmlResources.multiLocaleContext { active }
        val sequence =
            listOf(
                HermesLocale.ZH_CN,
                HermesLocale.AR,
                HermesLocale.DE,
                HermesLocale.FR,
                HermesLocale.JA,
                HermesLocale.EN,
            )
        for (locale in sequence) {
            active = locale
            val localized = dynamicCtx.forHermesLocale(locale)
            assertEquals(
                TestXmlResources.getString(locale, R.string.progress_channel_name),
                AgentProgressCopy.channelName(locale, localized),
            )
            for (resId in wave11ResIds) {
                assertEquals(TestXmlResources.getString(locale, resId), localized.resources.getString(resId))
            }
            assertEquals(
                locale == HermesLocale.AR,
                resolveLayoutDirection(locale, listOf(Locale.US)) == LayoutDirection.Rtl,
            )
        }
    }
}
