package app.hermes.android

import androidx.compose.ui.text.font.FontFamily
import app.hermes.android.designsystem.HermesBubbleShapeStyle
import app.hermes.android.designsystem.HermesDensity
import app.hermes.android.designsystem.HermesFontFamilyMode
import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.hermesDimens
import app.hermes.android.designsystem.hermesTextStyles
import kotlinx.coroutines.runBlocking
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
        val ctx = TestXmlResources.multiLocaleContext()
        assertTrue(filterParityRouteCatalog("terminal", ctx).any { it.route == ParityRoute.Terminal })
        assertTrue(filterParityRouteCatalog("星图", ctx).any { it.route == ParityRoute.StarMap })
        assertTrue(filterParityRouteCatalog("rtl", ctx).any { it.route == ParityRoute.LanguageSettings })
        assertTrue(filterParityRouteCatalog("git", ctx, ParityRouteGroup.DEVELOPER_TOOLS).any { it.route == ParityRoute.GitReview })
        assertTrue(filterParityRouteCatalog("git", ctx, ParityRouteGroup.ACCOUNT_AND_CONNECTION).isEmpty())
        assertTrue(filterParityRouteCatalog("密钥", ctx).any { it.route == ParityRoute.Providers })
        assertTrue(filterParityRouteCatalog("账单", ctx).any { it.route == ParityRoute.Analytics })
        assertTrue(filterParityRouteCatalog("忘记", ctx).any { it.route == ParityRoute.MemoryEditor })
        assertTrue(filterParityRouteCatalog("黑夜", ctx).any { it.route == ParityRoute.ThemeGallery })
        assertTrue(filterParityRouteCatalog("调大字", ctx).any { it.route == ParityRoute.ThemeGallery })
        assertTrue(filterLocalSettingsEntries("没声音", ctx).any { it.localPage == "voice" })
        assertTrue(filterLocalSettingsEntries("文件夹", ctx).any { it.localPage == "assist" })
        val vaultTitle = TestXmlResources.getString(HermesLocale.ZH_CN, ParityRoute.VaultAndConfig().placement().titleRes)
        assertEquals("高级环境配置", vaultTitle)
        assertFalse(vaultTitle.contains("密钥"))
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
        assertNull(mapCommandPaletteSystemAction(CommandPaletteSystemAction.IMPORT_AGENT))
        assertNull(mapCommandPaletteSystemAction(CommandPaletteSystemAction.EXPORT_AGENT))
        assertNull(mapCommandPaletteSystemAction(CommandPaletteSystemAction.EXPORT_SESSION))
        assertNull(mapCommandPaletteSystemAction(CommandPaletteSystemAction.RECONNECT_SERVER))
        assertNull(mapCommandPaletteSystemAction(CommandPaletteSystemAction.CHECK_UPDATES))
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
    fun themeSpecDrivesBothMaterialAndWindowAppearance() {
        val spec =
            HermesThemePackSpec(
                themePack = HermesThemePack.Forest,
                themeMode = HermesThemeMode.Dark,
                accent = AccentSelection.Preset(AccentSwatch.CYAN),
            )
        val scheme = spec.resolveColorScheme(isDark = true)
        val bars = resolveWindowAppearance(null, spec, systemDark = false)
        assertTrue(bars.isDark)
        assertEquals(scheme.surface, bars.backgroundColor)
        assertNotEquals(HermesThemePackSpec().resolveColorScheme(true).primary, scheme.primary)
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
        assertFalse(rose.allows("rollback.list", JSONObject()))
        assertTrue(rose.allows("rollback.list", JSONObject().put("session_id", "sess-123")))
        assertFalse(rose.allows("rollback.diff", JSONObject().put("checkpoint_id", "cp-1").put("session_id", "sess-123")))
        assertTrue(rose.allows("rollback.diff", JSONObject().put("hash", "abc123").put("session_id", "sess-123")))
        assertFalse(rose.allows("rollback.restore", JSONObject().put("checkpoint_id", "cp-1").put("session_id", "sess-123")))
        assertFalse(
            rose.allows(
                "rollback.restore",
                JSONObject().put("hash", "abc123").put("session_id", "sess-123").put("confirm", true),
            ),
        )
        assertTrue(
            rose.allows(
                "rollback.restore",
                JSONObject().put("hash", "abc123").put("session_id", "sess-123").put("all", true),
            ),
        )
        assertFalse(
            rose.allows(
                "rollback.restore",
                JSONObject()
                    .put("hash", "abc123")
                    .put("session_id", "sess-123")
                    .put("file_path", "App.kt")
                    .put("all", true),
            ),
        )
        assertFalse(rose.allows("rollback.diff", JSONObject().put("hash", "abc\n123").put("session_id", "sess-123")))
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

    @Test
    fun parityAccountHashMatchesFull64CharExternalHandoffDigestAndHealthConnectIntentsRecognized() {
        val hash = requireNotNull(parityAccountHash("acct-primary"))
        assertEquals(64, hash.length)
        assertEquals(externalHandoffAccountHash("acct-primary"), hash)
        assertTrue(isHealthConnectPermissionsRationaleAction(ACTION_HEALTH_CONNECT_SHOW_PERMISSIONS_RATIONALE))
        assertTrue(isHealthConnectPermissionsRationaleAction(ACTION_HEALTH_CONNECT_VIEW_PERMISSION_USAGE))
        assertFalse(isHealthConnectPermissionsRationaleAction("android.intent.action.MAIN"))
        assertFalse(requiresParityConfirmation(ParityInboundAction.HealthConnectPermissionsRationale))
    }

    @Test
    fun parityToolsAllowsOnboardingStopQueueSubagentAndRewindBranchWhileFailingClosed() {
        val rose = NativeWorkspaceAccess.ParityTools("rose")
        assertTrue(rose.allows("onboarding.state", JSONObject()))
        assertTrue(rose.allows("onboarding.start", JSONObject().put("facts_source", "remote")))
        assertTrue(rose.allows("onboarding.set_run", JSONObject().put("run", false).put("sessionless", true)))
        assertTrue(rose.allows("onboarding.skip", JSONObject().put("session_id", "s-1")))
        assertTrue(rose.allows("session.interrupt", JSONObject().put("session_id", "s-1").put("hold_queue", true)))
        assertTrue(rose.allows("session.control", JSONObject().put("session_id", "s-1")))
        assertTrue(rose.allows("session.control.read", JSONObject().put("session_id", "s-1")))
        assertFalse(rose.allows("subagent.steer", JSONObject().put("session_id", "s-1").put("subagent_id", "sub-1")))
        assertTrue(rose.allows("subagent.steer", JSONObject().put("session_id", "s-1").put("subagent_id", "sub-1").put("text", "检查")))
        assertTrue(rose.allows("subagent.interrupt", JSONObject().put("session_id", "s-1").put("subagent_id", "sub-1")))
        assertTrue(rose.allows("subagent.tail", JSONObject().put("session_id", "s-1").put("subagent_id", "sub-1")))
        assertTrue(rose.allows("process.list", JSONObject().put("session_id", "s-1")))
        assertTrue(rose.allows("process.kill", JSONObject().put("session_id", "s-1").put("process_id", "p-1")))
        assertFalse(rose.allows("process.stop", JSONObject()))
        assertFalse(rose.allows("process.stop", JSONObject().put("session_id", "s-1")))
        assertFalse(rose.allows("approval.pending", JSONObject()))
        assertFalse(rose.allows("process.kill", JSONObject().put("session_id", "s-1")))
        assertFalse(rose.allows("subagent.interrupt", JSONObject().put("session_id", "s-1")))
        assertTrue(rose.allows("approval.pending", JSONObject().put("session_id", "s-1")))
        // Queue work now requires a session subscription, never a profile-wide tool socket.
        val session = JSONObject().put("session_id", "s-1")
        val admission = JSONObject(session.toString()).put("admission_id", "a-1")
        val claim = JSONObject(admission.toString()).put("execution_generation", 17)
        val calls =
            mapOf(
                "prompt.resume_queue" to session,
                "prompt.cancel" to admission,
                "prompt.resolve_unknown" to claim,
                "prompt.steer_queued" to admission,
                "prompt.replace_queued" to JSONObject(admission.toString()).put("text", "替换").put("submission_id", "new"),
            )
        calls.forEach { (method, params) ->
            assertFalse(rose.allows(method, params))
            assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, method, params))
            assertFalse(chatCallAllowed(NativeChatContract.PlainDesktop, method, params))
            assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, method, JSONObject(params.toString()).put("profile", "other")))
        }
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.resolve_unknown", admission))
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.resolve_unknown", claim.put("execution_generation", -1)))
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.cancel", session))
        assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.cancel", claim))
        assertTrue(rose.allows("session.mutate", JSONObject().put("session_id", "s-1").put("operation", "rewind")))
        assertTrue(rose.allows("session.mutate", JSONObject().put("session_id", "s-1").put("operation", "branch")))

        // Fail closed on forbidden session.mutate operations and non-allowlisted methods
        assertFalse(rose.allows("session.mutate", JSONObject().put("session_id", "s-1").put("operation", "delete")))
        assertFalse(rose.allows("session.mutate", JSONObject().put("session_id", "s-1")))
        assertFalse(rose.allows("process.stop", JSONObject().put("session_id", "bad\nid")))
        assertFalse(rose.allows("approval.pending", JSONObject().put("session_id", "   ")))
        assertFalse(rose.allows("billing.state", JSONObject().put("session_id", "s-1")))
    }

    @Test
    fun themeSpecDrivesNativeShapeDensityFontFamilyAndReadingScale() {
        val spec =
            HermesThemePackSpec(
                bubbleShapeStyle = HermesBubbleShapeStyle.Square,
                density = HermesDensity.Compact,
                fontFamilyMode = HermesFontFamilyMode.Monospace,
                readingSize = HermesReadingSize.Large,
            )
        val dimensions = hermesDimens(spec.density, spec.bubbleShapeStyle)
        assertNotEquals(hermesDimens().radii.userBubbleShape, dimensions.radii.userBubbleShape)
        assertTrue(dimensions.spacing.messageGap < hermesDimens().spacing.messageGap)
        val typography = hermesTextStyles(spec.readingSize, spec.fontFamilyMode)
        assertEquals(FontFamily.Monospace, typography.messageBody.fontFamily)
        assertTrue(typography.messageBody.fontSize > hermesTextStyles().messageBody.fontSize)
    }

    @Test
    fun fourTierStopBuilderEmitsAllFourGranularityTiersWithRealRpcSteps() {
        val goal =
            SessionGoalSnapshot(
                epoch = "ep-1",
                revision = "rev-2",
                goal =
                    SessionObjective(
                        title = "Ship release",
                        status = "active",
                        used = 1,
                        max = 5,
                        reason = "",
                        wait = "",
                        criteria = emptyList(),
                        details = emptyList(),
                    ),
                loop = null,
                heartbeat = null,
                updated = null,
            )
        val targets =
            buildGranularStopTargets(
                sessionId = "sess-42",
                turnRunning = true,
                executionGeneration = 7L,
                holdQueueOnTurnStop = true,
                activeGoal = goal,
                activeProcesses = listOf(ActiveStopProcess("proc-1", "pytest -q", running = true)),
                activeSubagents = listOf(ActiveStopSubagent("sub-1", "Code auditor", status = "running")),
            )
        assertEquals(
            setOf(
                StopGranularityTier.CURRENT_TURN,
                StopGranularityTier.ENTIRE_GOAL_OR_TASK,
                StopGranularityTier.BACKGROUND_PROCESS,
                StopGranularityTier.SPECIFIC_SUBAGENT,
            ),
            targets.map { it.tier }.toSet(),
        )
        assertTrue(targets.all { it.steps.isNotEmpty() })
    }

    @Test
    fun errorRecoveryActionDispatcherRoutesEveryRecoverableActionWithoutSilentDrop() {
        val hits = mutableListOf<String>()
        val dummyTask =
            ArmedRetryTask(
                taskId = "retry-1",
                idempotencyKey = "idem-1",
                scope = RetryExecutionScope("https://h.test", "acct", "rose", "s1", 1L),
                payloadDigest = "digest-1",
                errorCategory = ErrorRecoveryCategory.RATE_LIMIT,
                retryAtEpochMs = 9_999_999L,
                armedAtEpochMs = 1_000L,
            )
        val kinds =
            listOf(
                ErrorRecoveryActionKind.RETRY_IN_PLACE,
                ErrorRecoveryActionKind.ARM_RETRY_AFTER,
                ErrorRecoveryActionKind.CANCEL_ARMED_RETRY,
                ErrorRecoveryActionKind.RECOVER_DRAFT,
                ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS,
                ErrorRecoveryActionKind.COMPACT_CONTEXT,
                ErrorRecoveryActionKind.SWITCH_MODEL,
                ErrorRecoveryActionKind.RECONNECT,
                ErrorRecoveryActionKind.START_NEW_CHAT,
            )
        for (kind in kinds) {
            dispatchParityErrorRecoveryAction(
                action = ErrorRecoveryAction(kind),
                armedTask = dummyTask,
                onDismiss = { hits += "dismiss:$kind" },
                onRetryInPlace = { hits += "retry" },
                onArmRetryAfter = { hits += "arm" },
                onCancelArmedRetry = { hits += "cancel:$it" },
                onRestoreDraft = { hits += "draft" },
                onInspectPartialResults = {
                    hits += "partial"
                    true
                },
                onCompactContext = { hits += "compact" },
                onSessionModel = { hits += "sessionModel" },
                onOpenRoute = { hits += "route:$it" },
                onReconnectServer = { hits += "reconnect" },
                onSwitchServer = { hits += "switch" },
                onNewChat = { hits += "new_chat" },
            )
        }
        assertTrue("retry" in hits)
        assertTrue("arm" in hits)
        assertTrue("cancel:retry-1" in hits)
        assertTrue("draft" in hits)
        assertTrue("partial" in hits)
        assertTrue("dismiss:${ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS}" in hits)
        assertTrue("compact" in hits)
        assertEquals(1, hits.count { it == "sessionModel" })
        assertFalse(hits.any { it.startsWith("route:") })
        assertEquals(RouteFocus.ModelTab(ModelAdvancedTab.DELEGATION), CommandPaletteSettingRoute.SUBAGENT_MODELS.focus())
        assertEquals(RouteFocus.ModelTab(ModelAdvancedTab.AUXILIARY), CommandPaletteSettingRoute.AUXILIARY_MODELS.focus())
        assertTrue("reconnect" in hits)
        assertTrue("new_chat" in hits)
    }

    @Test
    fun armedRetryTriggerExecutesOnceWhenDueAndHonorsScopeAndPreflightGuards() =
        runBlocking {
            var fakeNow = 10_000L
            val store = InMemoryRetryAfterTaskStore()
            val backend = RecordingRetryAfterBackgroundBackend()
            val scheduler =
                RetryAfterScheduler(
                    store = store,
                    backend = backend,
                    nowProvider = { fakeNow },
                )
            val controller = ErrorRecoveryController(scheduler = scheduler, nowProvider = { fakeNow })
            val scope =
                RetryExecutionScope(
                    serverOrigin = "https://hermes.example.com",
                    accountId = "acct-1",
                    botProfile = "rose",
                    sessionId = "sess-1",
                    authEpoch = 7L,
                )
            val liveContext =
                RetryContextSnapshot(
                    activeServerOrigin = scope.serverOrigin,
                    activeAccountId = scope.accountId,
                    activeBotProfile = scope.botProfile,
                    activeSessionId = scope.sessionId,
                    currentAuthEpoch = scope.authEpoch,
                )
            val rateLimitSignal =
                ErrorSignal(
                    httpStatus = 429,
                    rawMessage = "rate limit exceeded",
                    headers = mapOf("Retry-After" to "5"),
                    nowMs = fakeNow,
                )

            // 1. Arming schedules WorkManager backend, does NOT fire early, and honors preflight side-effect guard
            controller.presentError(rateLimitSignal)
            val firstArm = controller.armRetryOnce(scope, turnOrRequestId = "turn-1", payloadText = "hello")
            assertTrue(firstArm is ArmRetryOutcome.Armed)
            assertEquals(1, backend.scheduled.size)

            var executions = 0
            val earlyOutcomes =
                triggerDueParityRetries(
                    controller = controller,
                    context = liveContext,
                    isTurnRunning = { false },
                    executeRetry = { executions++ },
                    nowMs = 12_000L,
                )
            assertTrue(earlyOutcomes.isEmpty())
            assertEquals(0, executions)

            val busyPreflightOutcomes =
                triggerDueParityRetries(
                    controller = controller,
                    context = liveContext,
                    isTurnRunning = { true },
                    executeRetry = { executions++ },
                    nowMs = 16_000L,
                )
            assertTrue(busyPreflightOutcomes.single() is RetryExecutionOutcome.Invalidated)
            assertEquals(0, executions)

            // 2. Auth epoch mismatch invalidates without executing
            fakeNow = 20_000L
            controller.presentError(rateLimitSignal.copy(nowMs = fakeNow))
            val secondArm = controller.armRetryOnce(scope, turnOrRequestId = "turn-2", payloadText = "hello 2")
            assertTrue(secondArm is ArmRetryOutcome.Armed)
            val authMismatch =
                triggerDueParityRetries(
                    controller = controller,
                    context = liveContext.copy(currentAuthEpoch = 8L),
                    isTurnRunning = { false },
                    executeRetry = { executions++ },
                    nowMs = 26_000L,
                )
            assertEquals(
                RetryInvalidationReason.AUTH_CHANGED,
                (authMismatch.single() as RetryExecutionOutcome.Invalidated).reason,
            )
            assertEquals(0, executions)

            // 3. Valid due task executes strictly once and dismisses active error report
            fakeNow = 30_000L
            controller.presentError(rateLimitSignal.copy(nowMs = fakeNow))
            val thirdArm = controller.armRetryOnce(scope, turnOrRequestId = "turn-3", payloadText = "hello 3")
            assertTrue(thirdArm is ArmRetryOutcome.Armed)
            val executed =
                triggerDueParityRetries(
                    controller = controller,
                    context = liveContext,
                    isTurnRunning = { false },
                    executeRetry = { executions++ },
                    nowMs = 36_000L,
                )
            assertTrue(executed.single() is RetryExecutionOutcome.ExecutedOnce)
            assertEquals(1, executions)
            assertNull(controller.activeReport)

            // Re-running after completion must never double-execute
            val secondPass =
                triggerDueParityRetries(
                    controller = controller,
                    context = liveContext,
                    isTurnRunning = { false },
                    executeRetry = { executions++ },
                    nowMs = 37_000L,
                )
            assertTrue(secondPass.isEmpty())
            assertEquals(1, executions)
        }

    @Test
    fun watchedSystemPermissionRequestsCoverAndroid14SpecialAndNotificationDestinations() {
        val destinations = PARITY_WATCHED_SYSTEM_PERMISSION_REQUESTS.map { it.destination }.toSet()
        assertTrue(SystemPermissionDestination.APP_NOTIFICATIONS in destinations)
        assertTrue(SystemPermissionDestination.EXACT_ALARM in destinations)
        assertTrue(SystemPermissionDestination.ALL_FILES_ACCESS in destinations)
        assertTrue(SystemPermissionDestination.OVERLAY in destinations)
        assertTrue(SystemPermissionDestination.ACCESSIBILITY in destinations)
        assertTrue(SystemPermissionDestination.UNKNOWN_APP_SOURCES in destinations)
        assertTrue(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS in destinations)
    }

    @Test
    fun unifiedAppearanceEntryAndTransferRoutesStayReachable() {
        val ctx = TestXmlResources.multiLocaleContext()
        assertEquals("外观与主题", TestXmlResources.getString(HermesLocale.ZH_CN, ParityRoute.ThemeGallery.placement().titleRes))
        assertTrue(filterParityRouteCatalog("外观", ctx).any { it.route == ParityRoute.ThemeGallery })
        assertTrue(filterParityRouteCatalog("主题库", ctx).any { it.route == ParityRoute.ThemeGallery })
        assertTrue(filterParityRouteCatalog("壁纸", ctx).any { it.route == ParityRoute.ThemeGallery })
        assertEquals(ParityRoute.ThemeGallery, mapCommandPaletteSettingRoute(CommandPaletteSettingRoute.APPEARANCE_AND_THEME))
        assertEquals(ParityRoute.ThemeGallery, mapCommandPaletteSystemAction(CommandPaletteSystemAction.EXPORT_THEME))
        assertEquals(ParityRoute.ThemeGallery, mapCommandPaletteSystemAction(CommandPaletteSystemAction.IMPORT_THEME))
    }

    @Test
    fun gatewayUnauthNoticesKeepCurrentSessionWithoutForcingServerPicker() {
        val remoteNotice = resolveGatewaySwitchUnauthNotice("家庭网关", isCloudAgent = false, "请先登录目标服务器。")
        assertNotNull(remoteNotice)
        assertTrue(remoteNotice!!.contains("家庭网关"))
        assertTrue(remoteNotice.contains("已保留当前连接"))
        val cloudNotice = resolveGatewaySwitchUnauthNotice("", isCloudAgent = true, "目标站登录已失效，请重新登录。")
        assertNotNull(cloudNotice)
        assertTrue(cloudNotice!!.contains("已添加云端实例"))
        assertTrue(cloudNotice.contains("已保留当前连接"))
        assertNull(resolveGatewaySwitchUnauthNotice("家庭网关", isCloudAgent = false, "目标服务器暂时冷却中"))
        assertTrue(resolveGatewayFallbackNotice("缺少有效地址").contains("已保留当前连接"))
    }

    @Test
    fun messagingWriteGuardsEnforceOwnerAndPageSeparatelySoCancelDeleteStillRuns() {
        // Owner-only guard (used for MessagingChannelsClient including cancel DELETE in onDispose)
        verifyMessagingChannelsWrite(
            hasIdentity = true,
            authMatches = true,
            ownerPresent = true,
            ownerRetained = true,
            requireCurrentPage = false,
            isCurrentPage = false,
        )
        // Page guard (used for foreground mutations) rejects off-page writes
        val offPage =
            runCatching {
                verifyMessagingChannelsWrite(
                    hasIdentity = true,
                    authMatches = true,
                    ownerPresent = true,
                    ownerRetained = true,
                    requireCurrentPage = true,
                    isCurrentPage = false,
                )
            }
        assertEquals(409, (offPage.exceptionOrNull() as? ApiException)?.httpCode)
        // Both guards reject revoked owner or changed auth generation
        val revoked =
            runCatching {
                verifyMessagingChannelsWrite(
                    hasIdentity = true,
                    authMatches = false,
                    ownerPresent = true,
                    ownerRetained = true,
                    requireCurrentPage = false,
                    isCurrentPage = true,
                )
            }
        assertEquals(403, (revoked.exceptionOrNull() as? ApiException)?.httpCode)
    }

    @Test
    fun clearedSearchDatabaseCleanupOnlyRemovesRetiredUuidsAndRetriesFailures() {
        val active = "11111111-1111-1111-1111-111111111111"
        val retiredOk = "22222222-2222-2222-2222-222222222222"
        val retiredFail = "33333333-3333-3333-3333-333333333333"
        val unreferenced = "44444444-4444-4444-4444-444444444444"
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        prefs
            .edit()
            .putString(KEY_OWNER, active)
            .putStringSet(KEY_CLEARED_OWNERS, setOf(active, retiredOk, retiredFail))
            .apply()
        val deletedCalls = mutableListOf<String>()
        val first =
            cleanupClearedSearchDatabases(
                prefs = prefs,
                lock = Any(),
                hasDatabaseFiles = { true },
                deleteDatabase = { id ->
                    deletedCalls += id
                    when (id) {
                        retiredOk -> true
                        retiredFail -> throw IllegalStateException("locked")
                        else -> error("Must never delete $id")
                    }
                },
            )
        assertEquals(setOf(retiredOk), first)
        assertEquals(setOf(retiredOk, retiredFail), deletedCalls.toSet())
        assertTrue(active !in deletedCalls)
        assertTrue(unreferenced !in deletedCalls)
        assertEquals(setOf(active, retiredFail), prefs.getStringSet(KEY_CLEARED_OWNERS, null))
        assertEquals(utf8ByteLength("aé中\uD83D\uDE00"), "aé中\uD83D\uDE00".encodeToByteArray().size)

        // commit() == false must return emptySet() without falsely reporting deletion.
        val seeded =
            ChatReadingPositionStoreTest.InMemoryReadingPrefs().apply {
                edit()
                    .putString(KEY_OWNER, active)
                    .putStringSet(KEY_CLEARED_OWNERS, setOf(retiredOk))
                    .commit()
            }
        val commitFailPrefs =
            object : android.content.SharedPreferences by seeded {
                override fun edit(): android.content.SharedPreferences.Editor =
                    object : android.content.SharedPreferences.Editor by seeded.edit() {
                        override fun commit(): Boolean = false
                    }
            }
        val notCommitted =
            cleanupClearedSearchDatabases(
                prefs = commitFailPrefs,
                lock = Any(),
                hasDatabaseFiles = { true },
                deleteDatabase = { true },
            )
        assertTrue(notCommitted.isEmpty())
        assertEquals(setOf(retiredOk), seeded.getStringSet(KEY_CLEARED_OWNERS, null))
    }

    @Test
    fun slashDraftRejectsCrossProfileEvenWhenPageProfileIsNullAndRevealsChatRoutes() {
        val page = NavigationOverlay.Page(ParityRoute.SkillCurator)
        assertNull(page.profile)

        assertTrue(
            isSlashDraftProfileAllowed(
                page = page,
                activeOverlay = page,
                editorOwnerProfile = "alpha",
                boundProfile = "alpha",
            ),
        )
        assertFalse(
            isSlashDraftProfileAllowed(
                page = page,
                activeOverlay = page,
                editorOwnerProfile = "beta",
                boundProfile = "alpha",
            ),
        )
        assertFalse(
            isSlashDraftProfileAllowed(
                page = page,
                activeOverlay = page,
                editorOwnerProfile = null,
                boundProfile = "alpha",
            ),
        )
        assertFalse(
            isSlashDraftProfileAllowed(
                page = page,
                activeOverlay = NavigationOverlay.Page(ParityRoute.SkillCurator),
                editorOwnerProfile = "alpha",
                boundProfile = "alpha",
            ),
        )

        assertTrue(shouldRevealChatForPreparedDraft(ParityRoute.WorkspaceFiles()))
        assertTrue(shouldRevealChatForPreparedDraft(ParityRoute.SkillCurator))
        assertTrue(shouldRevealChatForPreparedDraft(ParityRoute.Plugins))
        assertTrue(shouldRevealChatForPreparedDraft(ParityRoute.MemoryEditor))
        assertFalse(shouldRevealChatForPreparedDraft(ParityRoute.Kanban))
        assertFalse(shouldRevealChatForPreparedDraft(ParityRoute.Analytics))
        assertFalse(shouldRevealChatForPreparedDraft(null))
    }

    @Test
    fun slashDispatchFeedbackReportsHonestDraftAndCopyOutcomesWithoutDismissingOnFailure() {
        val inserted =
            resolveSlashDispatchFeedback(
                command = "/skills approve 7",
                onSendSlashCommand = { SlashDraftOutcome(inserted = true) },
                copyCommand = { error("Should not copy when draft callback is present") },
            )
        assertNotNull(inserted.notice)
        assertTrue(inserted.notice!!.contains("尚未执行"))
        assertNull(inserted.error)
        assertTrue(inserted.shouldDismiss)

        val rejectedWithReason =
            resolveSlashDispatchFeedback(
                command = "/skills reject 7",
                onSendSlashCommand = { SlashDraftOutcome(inserted = false, reason = "当前对话无法编辑") },
                copyCommand = { error("Should not copy when draft callback is present") },
            )
        assertNull(rejectedWithReason.notice)
        assertEquals("当前对话无法编辑", rejectedWithReason.error)
        assertFalse(rejectedWithReason.shouldDismiss)

        val rejectedFallback =
            resolveSlashDispatchFeedback(
                command = "/curator list-archived",
                onSendSlashCommand = { SlashDraftOutcome(inserted = false, reason = null) },
                copyCommand = { error("Should not copy when draft callback is present") },
                insertFailureFallback = "未能填入草稿，未执行任何审批操作",
            )
        assertNull(rejectedFallback.notice)
        assertEquals("未能填入草稿，未执行任何审批操作", rejectedFallback.error)
        assertFalse(rejectedFallback.shouldDismiss)

        val copiedOk =
            resolveSlashDispatchFeedback(
                command = "/skills diff 7",
                onSendSlashCommand = null,
                copyCommand = { true },
            )
        assertNotNull(copiedOk.notice)
        assertTrue(copiedOk.notice!!.contains("已复制命令（尚未执行）"))
        assertNull(copiedOk.error)
        assertFalse(copiedOk.shouldDismiss)

        val copiedFail =
            resolveSlashDispatchFeedback(
                command = "/skills pending",
                onSendSlashCommand = null,
                copyCommand = { false },
            )
        assertNull(copiedFail.notice)
        assertNotNull(copiedFail.error)
        assertTrue(copiedFail.error!!.contains("复制失败"))
        assertFalse(copiedFail.shouldDismiss)
    }
}
