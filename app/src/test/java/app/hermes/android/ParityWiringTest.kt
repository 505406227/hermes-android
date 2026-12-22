package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParityWiringTest {
    @Test
    fun allChapter5ParityRoutesAreReachableGroupedAndSearchable() {
        val routes = PARITY_ROUTE_CATALOG.map { it.route }
        assertEquals("Catalog must not contain duplicate routes", routes.distinct().size, routes.size)
        val required =
            listOf(
                ParityRoute.AccountPlan,
                ParityRoute.GatewayConnections,
                ParityRoute.Providers,
                ParityRoute.ModelAdvanced,
                ParityRoute.LocalModels,
                ParityRoute.Plugins,
                ParityRoute.SkillCurator,
                ParityRoute.MemoryEditor,
                ParityRoute.StarMap,
                ParityRoute.HostedConnectors,
                ParityRoute.MessagingChannels,
                ParityRoute.TelegramQuickSetup,
                ParityRoute.CommandCenter,
                ParityRoute.Kanban,
                ParityRoute.RoutinesInbox,
                ParityRoute.Analytics,
                ParityRoute.TaskTemplates,
                ParityRoute.ForeignSessionImport,
                ParityRoute.ThemeGallery,
                ParityRoute.LanguageSettings,
                ParityRoute.AutoArchive,
                ParityRoute.MobileGrants,
                ParityRoute.OnboardingReplay,
                ParityRoute.WorkspaceFiles(),
                ParityRoute.LiveVoice,
                ParityRoute.GitReview,
                ParityRoute.Terminal,
                ParityRoute.BotScreen,
                ParityRoute.VaultAndConfig(),
                ParityRoute.SystemDiagnostics,
                ParityRoute.LogsViewer,
            )
        for (target in required) {
            assertTrue("Expected route $target in PARITY_ROUTE_CATALOG", target in routes)
        }
        val representedGroups = PARITY_ROUTE_CATALOG.map { it.group }.toSet()
        assertEquals(ParityRouteGroup.entries.toSet(), representedGroups)

        // Bilingual search reaches both Chinese and English queries
        assertTrue(filterParityRouteCatalog("terminal").any { it.route == ParityRoute.Terminal })
        assertTrue(filterParityRouteCatalog("星图").any { it.route == ParityRoute.StarMap })
        assertTrue(filterParityRouteCatalog("rtl").any { it.route == ParityRoute.LanguageSettings })
        assertTrue(filterParityRouteCatalog("git", ParityRouteGroup.DEVELOPER_TOOLS).any { it.route == ParityRoute.GitReview })
        assertTrue(filterParityRouteCatalog("git", ParityRouteGroup.ACCOUNT_AND_CONNECTION).isEmpty())
    }

    @Test
    fun commandPaletteRoutesAndSystemActionsMapCleanlyToParityRoutes() {
        for (settingRoute in CommandPaletteSettingRoute.entries) {
            val mapped = mapCommandPaletteSettingRoute(settingRoute)
            assertNotNull("Every CommandPaletteSettingRoute must map to a live ParityRoute", mapped)
        }
        assertEquals(ParityRoute.LogsViewer, mapCommandPaletteSystemAction(CommandPaletteSystemAction.OPEN_LOGS))
        assertEquals(ParityRoute.CommandCenter, mapCommandPaletteSystemAction(CommandPaletteSystemAction.OPEN_COMMAND_CENTER))
        assertEquals(ParityRoute.RoutinesInbox, mapCommandPaletteSystemAction(CommandPaletteSystemAction.OPEN_INBOX))
        assertEquals(ParityRoute.ThemeGallery, mapCommandPaletteSystemAction(CommandPaletteSystemAction.IMPORT_THEME))
        assertEquals(ParityRoute.ForeignSessionImport, mapCommandPaletteSystemAction(CommandPaletteSystemAction.IMPORT_AGENT))
        assertEquals(ParityRoute.SystemDiagnostics, mapCommandPaletteSystemAction(CommandPaletteSystemAction.RUN_DOCTOR))
    }

    @Test
    fun deepLinkInstallAndBlueprintIntentsStrictlyRequireConfirmationAndHandoffEnforcesAccountHash() {
        val pluginLink = requireNotNull(parseHermesDeepLink("hermes://plugin/install?name=web-search&repo=nous/web"))
        val pluginAction = ParityInboundAction.DeepLink(pluginLink)
        assertTrue(requiresParityConfirmation(pluginAction))
        assertNotNull(parityConfirmationSummary(pluginAction))

        val skillLink = requireNotNull(parseHermesDeepLink("hermes://skill/install?name=code-review&profile=rose"))
        val skillAction = ParityInboundAction.DeepLink(skillLink)
        assertTrue(requiresParityConfirmation(skillAction))
        assertNotNull(parityConfirmationSummary(skillAction))

        val blueprintLink = requireNotNull(parseHermesDeepLink("hermes://blueprint/morning-brief?profile=rose"))
        val blueprintAction = ParityInboundAction.DeepLink(blueprintLink)
        assertTrue(requiresParityConfirmation(blueprintAction))
        assertNotNull(parityConfirmationSummary(blueprintAction))

        val launchLink = requireNotNull(parseHermesDeepLink("hermes://launch?mode=voice&profile=rose"))
        assertFalse(requiresParityConfirmation(ParityInboundAction.DeepLink(launchLink)))
        assertNull(parityConfirmationSummary(ParityInboundAction.DeepLink(launchLink)))

        val connDone = requireNotNull(parseHermesDeepLink("hermes://connections/done?provider=github&status=ok"))
        assertFalse(requiresParityConfirmation(ParityInboundAction.DeepLink(connDone)))

        // External handoff MUST fail closed when account hash mismatches or is absent
        val expectedHash = requireNotNull(parityAccountHash("acct-primary"))
        val foreignHash = requireNotNull(parityAccountHash("acct-foreign"))
        assertNull(
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = ExternalHandoffSource.PROCESS_TEXT.wireValue,
                profileRaw = "rose",
                promptRaw = "Summarize this",
                accountHashRaw = foreignHash,
                expectedAccountHash = expectedHash,
            ),
        )
        val validHandoff =
            parseExternalHandoffParams(
                action = HERMES_ACTION_EXTERNAL_HANDOFF,
                sourceWire = ExternalHandoffSource.PROCESS_TEXT.wireValue,
                profileRaw = "rose",
                promptRaw = "Summarize this",
                accountHashRaw = expectedHash,
                expectedAccountHash = expectedHash,
            )
        assertNotNull(validHandoff)
        assertEquals("rose", validHandoff!!.profile)
    }

    @Test
    fun routinesInboxUnreadAndCombinedSnapshotsEnforceBotProfileIsolation() {
        val roseItem =
            RoutinesInboxItem(
                profile = "rose",
                sessionId = "s-rose-1",
                jobId = "j-1",
                jobName = "Morning Brief",
                preview = "All green",
                unread = true,
                running = false,
                deliveredAtEpochSec = 200L,
            )
        val lilyItem =
            RoutinesInboxItem(
                profile = "lily",
                sessionId = "s-lily-1",
                jobId = "j-2",
                jobName = "Foreign Brief",
                preview = "Secret",
                unread = true,
                running = false,
                deliveredAtEpochSec = 300L,
            )
        val snapshots =
            mapOf(
                "rose" to RoutinesInboxSnapshot(supported = true, items = listOf(roseItem)),
                "lily" to RoutinesInboxSnapshot(supported = true, items = listOf(lilyItem)),
            )
        assertEquals(1, countRoutinesInboxUnread(snapshots, setOf("rose")))
        val combined = combineRoutinesInboxSnapshots(snapshots, setOf("rose"))
        assertEquals(listOf("s-rose-1"), combined.items.map { it.sessionId })
        assertTrue(combined.supported)
    }

    @Test
    fun librarySanitizerAllowsWorkspaceApiFileUrlsWhileStillBlockingHostPathsAndFileScheme() {
        assertFalse(containsForbiddenHostPath("https://hermes.example.com/api/files/download?path=report.pdf"))
        assertFalse(containsForbiddenHostPath("https://hermes.example.com/api/fs/read-text?path=README.md"))
        assertTrue(containsForbiddenHostPath("file:///etc/passwd"))
        assertTrue(containsForbiddenHostPath("MEDIA:/tmp/secret.png"))
        assertTrue(containsForbiddenHostPath("Saved at /Users/alice/secret.txt"))
        assertTrue(containsForbiddenHostPath("Path C:\\Users\\alice\\key.pem"))
    }

    @Test
    fun themePackV2OverridesLegacySchemeWithOklchRetintAndPreservesDefaultFallback() {
        val defaultPack = ThemeV2Store.defaultThemePackV2()
        assertFalse(defaultPack.overridesLegacyColorSource())

        val catppuccinPack =
            ThemePackV2(
                id = ThemePresetCatalog.catppuccin.id,
                name = ThemePresetCatalog.catppuccin.name,
                presetId = ThemePresetCatalog.catppuccin.id,
                accent = AccentSelection.Preset(AccentSwatch.CYAN),
            )
        assertTrue(catppuccinPack.overridesLegacyColorSource())
        val v2Scheme =
            resolveColorScheme(
                context = null,
                colorSource = HermesColorSource.INDIGO,
                isDark = true,
                activeThemePackV2 = catppuccinPack,
            )
        val legacyScheme =
            resolveColorScheme(
                context = null,
                colorSource = HermesColorSource.INDIGO,
                isDark = true,
                activeThemePackV2 = null,
            )
        assertTrue("ThemePack v2 should apply distinct OKLCH retinted primary color", v2Scheme.primary != legacyScheme.primary)
    }

    @Test
    fun splitSecondaryPanesHaveZeroDeadPanesWhenCapabilitiesAreSupported() {
        val availability =
            resolveWorkspaceFeatureAvailability(
                loggedIn = true,
                kanbanAvailable = true,
                kanbanSupport = CapabilitySupport.SUPPORTED,
                routinesSnapshot = RoutinesInboxSnapshot(supported = true),
                routinesSupport = CapabilitySupport.SUPPORTED,
                isSessionAuthority = true,
                analyticsAvailable = true,
                foreignImportSupported = true,
                subagentAvailable = true,
            )
        assertEquals(SplitSecondaryPane.entries.toSet(), availability.splitPanes)
    }

    @Test
    fun parityToolsWorkspaceAccessAllowsVerifiedParityRpcsAndFailsClosedOtherwise() {
        val rose = NativeWorkspaceAccess.ParityTools("rose")

        // Verified parity WS RPC families pass for the bound profile
        assertTrue(rose.allows("billing.state", JSONObject()))
        assertTrue(rose.allows("subscription.upgrade", JSONObject().put("tier_id", "pro")))
        assertTrue(rose.allows("usage.bars", JSONObject().put("profile", "rose")))
        assertTrue(rose.allows("free_tier.status", JSONObject()))
        assertTrue(rose.allows("connectors.list", JSONObject().put("owner", JSONObject().put("type", "account"))))
        assertTrue(rose.allows("connectors.connect", JSONObject()))
        assertTrue(rose.allows("connection.respond", JSONObject()))
        assertTrue(rose.allows("display.status", JSONObject()))
        assertTrue(rose.allows("display.observe", JSONObject()))
        assertTrue(rose.allows("display.lease.acquire", JSONObject()))
        assertTrue(rose.allows("vault.list", JSONObject()))
        assertTrue(rose.allows("vault.unlock", JSONObject().put("passphrase", "demo")))
        assertTrue(rose.allows("rollback.list", JSONObject()))
        assertTrue(rose.allows("rollback.list", JSONObject().put("session_id", "sess-123")))
        assertTrue(rose.allows("rollback.restore", JSONObject().put("checkpoint_id", "cp-1").put("session_id", "sess-123")))
        assertTrue(rose.allows("skills.reload", JSONObject()))
        assertTrue(rose.allows("prompt.history.list", JSONObject()))
        assertTrue(rose.allows("prompt.history.add", JSONObject().put("text", "hello")))
        assertTrue(rose.allows("diagnostics.share_nous", JSONObject()))
        assertTrue(rose.allows("config.get", JSONObject().put("key", "busy")))
        assertTrue(rose.allows("config.set", JSONObject().put("key", "busy").put("value", "steer")))

        // Fail closed on chat, upload, phone-tool, or arbitrary methods
        assertFalse(rose.allows("prompt.submit", JSONObject()))
        assertFalse(rose.allows("file.attach", JSONObject()))
        assertFalse(rose.allows("media.attach_bytes", JSONObject()))
        assertFalse(rose.allows("session.create", JSONObject()))
        assertFalse(rose.allows("reload.mcp", JSONObject().put("confirm", true)))
        assertFalse(rose.allows("eval.arbitrary", JSONObject()))

        // Fail closed on foreign profiles, reserved profile names, bad config keys, and unexpected session_id
        assertFalse(rose.allows("billing.state", JSONObject().put("profile", "lily")))
        assertFalse(NativeWorkspaceAccess.ParityTools("all").allows("billing.state", JSONObject()))
        assertFalse(NativeWorkspaceAccess.ParityTools("current").allows("billing.state", JSONObject()))
        assertFalse(rose.allows("vault.list", JSONObject().put("session_id", "sess-123")))
        assertFalse(rose.allows("rollback.list", JSONObject().put("session_id", "bad\nid")))
        assertFalse(rose.allows("rollback.list", JSONObject().put("session_id", "   ")))
        assertFalse(rose.allows("config.get", JSONObject().put("key", "model")))
        assertFalse(rose.allows("config.set", JSONObject().put("key", "busy").put("value", "invalid_mode")))
        assertFalse(rose.allows("config.set", JSONObject().put("key", "busy").put("value", "queue").put("extra", true)))
    }

    @Test
    fun gitReviewRowKeySeparatesStagedAndUnstagedDiffsForSamePath() {
        val stagedKey =
            gitReviewRowKey(
                GitReviewScope.UNCOMMITTED,
                GitReviewFile(path = "src/App.kt", added = 5, removed = 1, status = "M", staged = true),
            )
        val unstagedKey =
            gitReviewRowKey(
                GitReviewScope.UNCOMMITTED,
                GitReviewFile(path = "src/App.kt", added = 2, removed = 0, status = "M", staged = false),
            )
        assertEquals("uncommitted:true:src/App.kt", stagedKey)
        assertEquals("uncommitted:false:src/App.kt", unstagedKey)
        assertNotEquals(stagedKey, unstagedKey)
    }

    @Test
    fun kanbanBoardsCapabilityCacheKeyMatchesKanbanClientAndWave2Controller() {
        val cache = GatewayCapabilityCache()
        val key =
            GatewayCapabilityKey(
                dashboardOrigin = "https://hermes.example.com/",
                accountKey = "acct-1",
                authGeneration = 3L,
                canonicalProfile = "kanban",
                connectionGeneration = 0L,
                methodOrEndpoint = "GET /api/plugins/kanban/boards",
            )
        cache.markSupported(key)
        assertEquals(CapabilitySupport.SUPPORTED, cache.support(key))
        assertEquals(
            CapabilitySupport.UNKNOWN,
            cache.support(key.copy(canonicalProfile = "default", methodOrEndpoint = "/api/kanban/boards")),
        )
    }
}
