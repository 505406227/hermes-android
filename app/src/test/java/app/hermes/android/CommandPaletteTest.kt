package app.hermes.android

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandPaletteTest {
    private fun sampleSnapshot(
        connected: Boolean = true,
        isRunning: Boolean = true,
        scope: CommandPaletteScope =
            CommandPaletteScope(
                serverOrigin = "https://hermes.example.test",
                accountId = "acct-alpha",
                profileId = "default",
                sessionId = "sess-1",
            ),
    ): CommandPaletteDataSourceSnapshot =
        CommandPaletteDataSourceSnapshot(
            scope = scope,
            connected = connected,
            currentModelLabel = "openai/gpt-5.4",
            defaultModelLabel = "anthropic/claude-opus-4-6",
            subagentModelLabel = "openai/gpt-5.4-mini",
            auxiliaryModelLabel = "google/gemini-2.5-flash",
            quotaSummary = "剩余 82% · 今日重置",
            usageSummary = "本月 1.2M tokens · $8.40",
            activeSessionId = "sess-1",
            activeProfileId = "default",
            sessions =
                listOf(
                    CommandPaletteSessionEntry(
                        sessionId = "sess-1",
                        title = "Android 14 架构迁移讨论",
                        preview = "检查最低版本和遗留分支",
                        profileId = "default",
                        profileLabel = "Hermes",
                        updatedAtMs = 1_700_000_000_000L,
                        pinned = true,
                    ),
                    CommandPaletteSessionEntry(
                        sessionId = "sess-2",
                        title = "Weekly Calendar Planning",
                        preview = "Schedule deep study blocks",
                        profileId = "planner",
                        profileLabel = "Planner",
                        updatedAtMs = 1_699_990_000_000L,
                    ),
                ),
            messages =
                listOf(
                    CommandPaletteMessageEntry(
                        messageId = "msg-42",
                        sessionId = "sess-1",
                        sessionTitle = "Android 14 架构迁移讨论",
                        snippet = "已经验证 API 34 权限回调与草稿保留",
                        role = "assistant",
                        profileId = "default",
                        sentAtMs = 1_700_000_000_000L,
                    ),
                ),
            agents =
                listOf(
                    CommandPaletteAgentEntry(
                        profileId = "default",
                        displayName = "Hermes 主助手",
                        description = "日常与工程协作",
                        currentModel = "openai/gpt-5.4",
                        isCurrent = true,
                    ),
                    CommandPaletteAgentEntry(
                        profileId = "researcher",
                        displayName = "Research Analyst",
                        description = "深度文献与代码研究",
                        currentModel = "anthropic/claude-opus-4-6",
                    ),
                ),
            workgroups =
                listOf(
                    CommandPaletteWorkgroupEntry(
                        workgroupId = "wg-release",
                        name = "Release Review 工作组",
                        membersSummary = "Hermes, Reviewer, QA",
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                ),
            projects =
                listOf(
                    CommandPaletteProjectEntry(
                        projectId = "proj-android",
                        name = "hermes-android",
                        pathOrSummary = "/workspace/hermes-android",
                        sharedBotCount = 2,
                    ),
                ),
            artifacts =
                listOf(
                    CommandPaletteArtifactEntry(
                        artifactId = "art-report-1",
                        title = "v1.0.8 验收报告.md",
                        kindLabel = "Markdown 报告",
                        profileId = "default",
                        updatedAtMs = 1_700_000_000_000L,
                    ),
                ),
            files =
                listOf(
                    CommandPaletteFileEntry(
                        path = "docs/desktop-feature-parity.md",
                        displayName = "desktop-feature-parity.md",
                        locationSummary = "hermes-android/docs",
                        projectId = "proj-android",
                    ),
                ),
            skills =
                listOf(
                    CommandPaletteSkillEntry(
                        skillId = "skill-code-review",
                        name = "Code Review Skill",
                        description = "系统审查变更、测试和回归",
                        enabled = true,
                        profileId = "default",
                    ),
                ),
            tools =
                listOf(
                    CommandPaletteToolEntry(
                        toolName = "calendar.list_events",
                        displayName = "日历事件查询",
                        description = "读取指定时间范围日程",
                        toolsetOrServer = "mobile-connector",
                        profileId = "default",
                    ),
                ),
            plugins =
                listOf(
                    CommandPalettePluginEntry(
                        pluginId = "plugin-telegram",
                        name = "Telegram Bridge",
                        description = "双向消息与扫码快速接入",
                        enabled = true,
                        profileId = "default",
                    ),
                ),
            models =
                listOf(
                    CommandPaletteModelEntry(
                        modelId = "openai/gpt-5.4",
                        displayName = "GPT-5.4",
                        providerSlug = "openai",
                        providerName = "OpenAI",
                        contextSummary = "256K ctx",
                        isFavorite = true,
                        isCurrent = true,
                        authenticated = true,
                    ),
                    CommandPaletteModelEntry(
                        modelId = "anthropic/claude-opus-4-6",
                        displayName = "Claude Opus 4.6",
                        providerSlug = "anthropic",
                        providerName = "Anthropic",
                        contextSummary = "200K ctx",
                        isDefault = true,
                        authenticated = false,
                    ),
                ),
            providers =
                listOf(
                    CommandPaletteProviderEntry(
                        slug = "openai",
                        name = "OpenAI",
                        authenticated = true,
                        quotaSummary = "剩余 82%",
                        modelCount = 12,
                    ),
                    CommandPaletteProviderEntry(
                        slug = "anthropic",
                        name = "Anthropic",
                        authenticated = false,
                        modelCount = 6,
                    ),
                ),
            scheduledTasks =
                listOf(
                    CommandPaletteScheduledTaskEntry(
                        taskId = "cron-weekly-report",
                        name = "每周一上午九点提交周报",
                        scheduleSummary = "每周一 09:00（跳过节假日）",
                        ownerProfileId = "default",
                        paused = false,
                    ),
                ),
            activeRun =
                CommandPaletteActiveRunSnapshot(
                    isRunning = isRunning,
                    runId = "run-99",
                    sessionId = "sess-1",
                    queuedCount = 2,
                    activeSubagentCount = 3,
                    pendingApprovalCount = 1,
                    pendingClarificationCount = 1,
                    hasActiveError = true,
                    statusSummary = "正在分析 3 个模块",
                ),
            slashCapabilities =
                SlashCommandCapabilities(
                    sessionAuthority = true,
                    isRunning = isRunning,
                    hasSession = true,
                ),
        )

    @Test
    fun unifiedIndexCoversAllSeventeenCategories() {
        val items = CommandPaletteIndexBuilder.buildItems(sampleSnapshot(), TestXmlResources.multiLocaleContext())
        val presentCategories = items.map { it.category }.toSet()
        for (category in CommandPaletteCategory.entries) {
            assertTrue(
                "Expected unified index to contain category $category",
                category in presentCategories,
            )
        }
    }

    @Test
    fun menuLayoutIsSearchableOfflineByPresetNameOrExperienceLevel() {
        val items = CommandPaletteIndexBuilder.buildItems(sampleSnapshot(connected = false), TestXmlResources.multiLocaleContext())
        val engine = CommandPaletteSearchEngine()
        val preset =
            items.single {
                (it.target as? CommandPaletteTarget.OpenSetting)?.route == CommandPaletteSettingRoute.INTERFACE_PRESET
            }
        assertEquals("菜单布局", preset.title)
        assertTrue(preset.isAvailable)
        assertEquals(CommandPaletteExecutionSafety.NAVIGATE_ONLY, preset.safety)
        assertEquals(CommandPaletteCategory.SETTING, preset.category)
        val queries =
            listOf("快捷设置", "菜单布局", "会话菜单", "新手", "简洁", "进阶", "完整功能", "常规设置", "高级设置", "quick settings", "menu layout", "preset")
        for (query in queries) {
            val hits = engine.search(items, query = query, includeUnavailable = false)
            assertEquals(query, 1, hits.count { it.item.id == preset.id })
        }
    }

    @Test
    fun offlineMenuAndTutorialQueriesDispatchLocalNavigationWithoutABot() {
        val scope =
            CommandPaletteScope(
                serverOrigin = "https://hermes.example.test",
                accountId = "alpha",
                audience = PaletteAudience(1, 2, emptyMap(), null, 1),
            )
        val snapshot = CommandPaletteDataSourceSnapshot(scope, connected = false)
        val sent = mutableListOf<CommandPaletteItem>()
        val ctx = TestXmlResources.multiLocaleContext()
        val palette =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context = ctx,
                onDispatchTarget = { _, item -> sent += item },
            )
        palette.updateSnapshot(snapshot)

        fun checkQuery(
            query: String,
            expected: CommandPaletteSettingRoute,
        ) {
            val before = sent.size
            palette.open(query)
            palette.retainFirstSubmission().invoke()
            assertEquals(query, before + 1, sent.size)
            val item = sent.last()
            assertEquals(query, CommandPaletteExecutionSafety.NAVIGATE_ONLY, item.safety)
            val target = item.target as CommandPaletteTarget.OpenSetting
            assertEquals(query, expected, target.route)
            assertNull(target.profileId)
        }

        for (query in listOf("完整功能设置", "进阶模式", "新手模式", "会话右上角菜单", "快捷设置", "右上角菜单", "kjsz")) {
            checkQuery(query, CommandPaletteSettingRoute.INTERFACE_PRESET)
        }
        val layoutQueries =
            listOf(
                "新手设置",
                "入门设置",
                "进阶设置",
                "完整设置",
                "新手布局",
                "进阶布局",
                "完整布局",
                "完整菜单",
                "简洁模式",
                "完整模式",
                "beginner settings",
                "advanced layout",
                "full menu",
                "ｍｅｎｕ　ｌａｙｏｕｔ",
                "إعدادات المبتدئين",
            )
        for (query in layoutQueries) {
            checkQuery(query, CommandPaletteSettingRoute.INTERFACE_PRESET)
            assertEquals(query, "preset", filterLocalSettingsEntries(query, ctx).first().localPage)
            assertFalse(query, filterLocalSettingsEntries(query, ctx).any { it.localPage == "mode" })
        }
        for (query in listOf("新手教程", "首次使用", "入门指南", "使用指南", "首次进入教程", "新手引导")) {
            checkQuery(query, CommandPaletteSettingRoute.USAGE_GUIDE)
            assertEquals(query, ParityRoute.OnboardingReplay, filterParityRouteCatalog(query, ctx).first().route)
            assertFalse(query, filterLocalSettingsEntries(query, ctx).any { it.localPage == "preset" })
        }
        val guide = sent.last()
        val route = mapCommandPaletteSettingRoute((guide.target as CommandPaletteTarget.OpenSetting).route)
        assertEquals(ParityRoute.OnboardingReplay, route)
        assertNull(CommandPaletteSettingRoute.USAGE_GUIDE.focus())
        val page = route.boundPage("default", true) { error("Unexpected Bot lookup") }
        assertEquals(ParityRoute.OnboardingReplay, page.route)
        assertNull(page.owner)
        assertNull(page.profile)
        assertNull(page.focus)
        assertFalse(page.awaitingRoster)
        val before = sent.size
        palette.open("新手教程")
        val retained = palette.retainFirstSubmission()
        palette.updateSnapshot(snapshot.copy(scope = scope.copy(accountId = "beta")))
        palette.open("新手教程")
        retained()
        assertEquals(before, sent.size)
        assertTrue(palette.submit(guide) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertEquals(before, sent.size)
    }

    @Test
    fun allSharedPhrasesRemainSearchableInThePaletteAndTheDirectory() {
        val ctx = TestXmlResources.multiLocaleContext()
        val snapshot = sampleSnapshot(connected = false)
        val items = CommandPaletteIndexBuilder.buildItems(snapshot, ctx)
        val engine = CommandPaletteSearchEngine(CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()))

        fun hits(query: String) =
            engine
                .search(items, query, snapshot.scope.storageKey, limit = Int.MAX_VALUE)
                .filter { it.item.isAvailable }
                .mapNotNull { (it.item.target as? CommandPaletteTarget.OpenSetting)?.route }

        for (word in InterfaceSearchTerms.preset(ctx) + InterfaceSearchTerms.presetKeywords(ctx)) {
            assertTrue(word, filterLocalSettingsEntries(word, ctx).any { it.localPage == "preset" })
            assertTrue(word, CommandPaletteSettingRoute.INTERFACE_PRESET in hits(word))
        }
        for (word in InterfaceSearchTerms.guide(ctx)) {
            assertTrue(word, filterParityRouteCatalog(word, ctx).any { it.route == ParityRoute.OnboardingReplay })
            assertTrue(word, CommandPaletteSettingRoute.USAGE_GUIDE in hits(word))
        }
    }

    @Test
    fun frequentMenuVisitsDoNotDisplaceExactSectionNames() {
        val snapshot = sampleSnapshot(connected = false)
        val items = CommandPaletteIndexBuilder.buildItems(snapshot, TestXmlResources.multiLocaleContext())
        val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
        val engine = CommandPaletteSearchEngine(tracker)
        val preset =
            items.single {
                (it.target as? CommandPaletteTarget.OpenSetting)?.route == CommandPaletteSettingRoute.INTERFACE_PRESET
            }
        val key = snapshot.scope.storageKey
        repeat(20) { tracker.recordUse(key, preset.id) }
        for (section in SettingsSectionLink.entries) {
            for (query in listOf(section.title, section.english)) {
                val hits = engine.search(items, query, key)
                assertEquals(query, CommandPaletteTarget.OpenSettingsSection(section), hits.first().item.target)
            }
            val related = engine.search(items, section.title, key).single { it.item.id == preset.id }
            assertEquals(20, related.usageCount)
        }
    }

    @Test
    fun exactSectionNamesOpenTheirOwnGroupsBeforeMenuPreferencesEvenOffline() {
        val ctx = TestXmlResources.multiLocaleContext()
        val items = CommandPaletteIndexBuilder.buildItems(sampleSnapshot(connected = false), ctx)
        val engine = CommandPaletteSearchEngine()
        for (section in SettingsSectionLink.entries) {
            assertEquals(section.page, filterLocalSettingsEntries(section.title, ctx).first().localPage)
            for (query in listOf(section.title, section.english)) {
                val first = engine.search(items, query = query, includeUnavailable = false).first().item
                assertEquals(query, CommandPaletteTarget.OpenSettingsSection(section), first.target)
                assertEquals(CommandPaletteExecutionSafety.NAVIGATE_ONLY, first.safety)
            }
        }
    }

    @Test
    fun modelSearchParityCoversAllSevenRequiredDestinationsInChineseAndEnglish() {
        val items = CommandPaletteIndexBuilder.buildItems(sampleSnapshot(), TestXmlResources.multiLocaleContext())
        val engine = CommandPaletteSearchEngine()
        val requiredSettingRoutes =
            setOf(
                CommandPaletteSettingRoute.CURRENT_MODEL,
                CommandPaletteSettingRoute.DEFAULT_MODEL,
                CommandPaletteSettingRoute.PROVIDERS,
                CommandPaletteSettingRoute.SUBAGENT_MODELS,
                CommandPaletteSettingRoute.AUXILIARY_MODELS,
                CommandPaletteSettingRoute.USAGE_AND_STATS,
                CommandPaletteSettingRoute.BALANCE_AND_QUOTA,
            )

        for (query in listOf("模型", "model", "models", "moxing")) {
            val hits = engine.search(items, query = query, limit = 100)
            val matchedRoutes =
                hits
                    .mapNotNull { (it.item.target as? CommandPaletteTarget.OpenSetting)?.route }
                    .toSet()
            for (route in requiredSettingRoutes) {
                assertTrue(
                    "Query '$query' must return setting route $route (got $matchedRoutes)",
                    route in matchedRoutes,
                )
            }
            assertTrue(
                "Query '$query' should also include dynamic model entries",
                hits.any { it.item.target is CommandPaletteTarget.SelectModel },
            )
            assertTrue(
                "Query '$query' should also include /model quick command",
                hits.any { (it.item.target as? CommandPaletteTarget.RunQuickCommand)?.command == "/model" },
            )
        }
    }

    @Test
    fun exportSearchParityCoversAllFiveRequiredActionsWithoutUnrelatedNoise() {
        val items = CommandPaletteIndexBuilder.buildItems(sampleSnapshot(), TestXmlResources.multiLocaleContext())
        val engine = CommandPaletteSearchEngine()
        val requiredActions =
            setOf(
                CommandPaletteSystemAction.EXPORT_SESSION,
                CommandPaletteSystemAction.EXPORT_AGENT,
                CommandPaletteSystemAction.EXPORT_MEMORY,
                CommandPaletteSystemAction.EXPORT_THEME,
                CommandPaletteSystemAction.CREATE_BACKUP,
            )

        for (query in listOf("导出", "export", "daochu")) {
            val hits = engine.search(items, query = query, limit = 100)
            val matchedActions =
                hits
                    .mapNotNull { (it.item.target as? CommandPaletteTarget.RunSystemAction)?.action }
                    .toSet()
            for (action in requiredActions) {
                assertTrue(
                    "Query '$query' must return action $action (got $matchedActions)",
                    action in matchedActions,
                )
            }
            // Must not accidentally pull in ordinary non-export chat sessions
            assertFalse(
                "Query '$query' should not match unrelated sessions",
                hits.any { it.item.id == "session:sess-2" },
            )
        }
    }

    @Test
    fun bilingualAliasFuzzySubsequenceAndTypoMatchingWorkCleanly() {
        val items = CommandPaletteIndexBuilder.buildItems(sampleSnapshot(), TestXmlResources.multiLocaleContext())
        val engine = CommandPaletteSearchEngine()

        // Cross-lingual query
        val logsHits = engine.search(items, "日志")
        assertTrue(logsHits.any { it.item.id == "setting:system_logs" || it.item.id == "action:open_logs" })

        val doctorHits = engine.search(items, "doctor")
        assertTrue(doctorHits.any { it.item.id == "action:run_doctor" })

        // Multi-token bilingual AND query
        val multiToken = engine.search(items, "导出 主题")
        assertEquals("action:export_theme", multiToken.firstOrNull()?.item?.id)

        val mixedLang = engine.search(items, "subagent 模型")
        assertEquals("setting:subagent_models", mixedLang.firstOrNull()?.item?.id)

        // Fuzzy subsequence initials
        val subseq = engine.search(items, "exag")
        assertTrue(subseq.any { it.item.id == "action:export_agent" })

        // Bounded Damerau-Levenshtein typo tolerance
        val typoModel = engine.search(items, "modle")
        assertTrue(typoModel.any { it.item.id == "setting:current_model" })

        val typoExport = engine.search(items, "exprot")
        assertTrue(typoExport.any { it.item.id == "action:export_session" })

        // Non-matching query stays empty
        assertTrue(engine.search(items, "zzzz-nonexistent-xyz").isEmpty())
    }

    @Test
    fun typoSearchKeepsTheOneAndTwoEditBoundariesAndRanksCloserMatchesFirst() {
        val engine = CommandPaletteSearchEngine()

        fun search(
            query: String,
            vararg words: String,
        ): List<CommandPaletteSearchHit> {
            val entries =
                words.map { word ->
                    CommandPaletteItem(
                        id = word,
                        category = CommandPaletteCategory.SETTING,
                        title = word,
                        target = CommandPaletteTarget.OpenSettingsSection(SettingsSectionLink.General),
                    )
                }
            return engine.search(entries, query)
        }

        val short = search("abcdef", "abcedf", "abcef", "abxdef", "xbydef", "abdcfe")
        assertEquals(setOf("abcedf", "abcef", "abxdef"), short.map { it.item.id }.toSet())
        assertTrue(short.all { it.matchedBy == "fuzzy_typo" })

        val long = search("abcdefg", "bacdefg", "abcdegf", "abdcfeg", "acdfg", "abxdcefg", "zbcdefh", "xbydezg", "abcd")
        assertEquals(setOf("bacdefg", "abcdegf"), long.take(2).map { it.item.id }.toSet())
        assertEquals(setOf("abdcfeg", "acdfg", "abxdcefg", "zbcdefh"), long.drop(2).map { it.item.id }.toSet())
        assertTrue(long.all { it.matchedBy == "fuzzy_typo" })
        assertTrue(long[1].score > long[2].score)
    }

    @Test
    fun aTypoNearTheEndOfALongPastedTitleKeepsTheOriginalSessionTarget() {
        val prefix = "q".repeat(4096)
        val sessions =
            listOf(
                CommandPaletteSessionEntry("one", prefix + "start", profileId = "default"),
                CommandPaletteSessionEntry("other", prefix + "zzzzz", profileId = "planner"),
            )
        val snapshot = sampleSnapshot(connected = false).copy(sessions = sessions)
        val items = CommandPaletteIndexBuilder.buildItems(snapshot, TestXmlResources.multiLocaleContext())
        val result = CommandPaletteSearchEngine().search(items, prefix + "strat", categoryFilter = CommandPaletteCategory.SESSION).single()
        assertEquals("fuzzy_typo", result.matchedBy)
        assertEquals(CommandPaletteExecutionSafety.NAVIGATE_ONLY, result.item.safety)
        assertEquals(CommandPaletteTarget.OpenSession("one", "default", snapshot.scope.serverOrigin), result.item.target)
        assertEquals(prefix + "start", result.item.title)
    }

    @Test
    fun recentAndFrequentUsageBoostsRankingAndIsolatesAcrossAccounts() {
        val prefs = SectionGhFakeSharedPreferences()
        val store = SharedPreferencesCommandPaletteUsageStore(prefs)
        var clock = 1_700_000_000_000L
        val tracker = CommandPaletteUsageTracker(store, nowProvider = { clock })
        val engine = CommandPaletteSearchEngine(tracker, nowProvider = { clock })

        val scopeA = CommandPaletteScope(serverOrigin = "https://a.test", accountId = "user-a")
        val scopeB = CommandPaletteScope(serverOrigin = "https://b.test", accountId = "user-b")
        val ctx = TestXmlResources.multiLocaleContext()
        val itemsA =
            CommandPaletteIndexBuilder.buildItems(
                sampleSnapshot(isRunning = false, scope = scopeA).copy(
                    activeRun = CommandPaletteActiveRunSnapshot(),
                ),
                ctx,
            )
        val itemsB =
            CommandPaletteIndexBuilder.buildItems(
                sampleSnapshot(isRunning = false, scope = scopeB).copy(
                    activeRun = CommandPaletteActiveRunSnapshot(),
                ),
                ctx,
            )

        repeat(4) {
            clock += 60_000L
            tracker.recordUse(scopeA.storageKey, "action:export_memory", clock)
        }

        // Reload fresh store from same SharedPreferences to verify persistence
        val reloadedTracker =
            CommandPaletteUsageTracker(
                SharedPreferencesCommandPaletteUsageStore(prefs),
                nowProvider = { clock },
            )
        val reloadedEngine = CommandPaletteSearchEngine(reloadedTracker, nowProvider = { clock })

        val emptyA = reloadedEngine.search(itemsA, query = "", scopeKey = scopeA.storageKey, nowMs = clock)
        assertEquals("action:export_memory", emptyA.first().item.id)
        assertEquals(4, emptyA.first().usageCount)

        // Account B must NOT see Account A's recent usage
        val emptyB = reloadedEngine.search(itemsB, query = "", scopeKey = scopeB.storageKey, nowMs = clock)
        assertTrue(emptyB.none { it.usageCount > 0 })

        // Usage also boosts tie-breaking within search results for Account A
        val exportHitsA = reloadedEngine.search(itemsA, query = "导出", scopeKey = scopeA.storageKey, nowMs = clock)
        assertEquals("action:export_memory", exportHitsA.first().item.id)
    }

    @Test
    fun controllerEnforcesDirectSafeVsConfirmationRequiredAndBlocksUnavailableItems() {
        val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
        val dispatched = mutableListOf<CommandPaletteTarget>()
        val controller =
            CommandPaletteController(
                usageTracker = tracker,
                context = TestXmlResources.multiLocaleContext(),
                onDispatchTarget = { target, _ -> dispatched += target },
            )
        controller.updateSnapshot(sampleSnapshot(connected = false, isRunning = true))
        controller.open()
        assertTrue(controller.visible)

        val allItems = controller.currentHits(limit = 200).map { it.item }

        // 1. DIRECT_SAFE item executes immediately and closes sheet
        val exportTheme = allItems.first { it.id == "action:export_theme" }
        val safeResult = controller.submit(exportTheme)
        assertTrue(safeResult is CommandPaletteDispatchResult.Executed)
        assertFalse(controller.visible)
        assertEquals(1, dispatched.size)

        // 2. CONFIRM_REQUIRED item requires explicit confirmation before executing
        controller.open()
        val backup = allItems.first { it.id == "action:create_backup" }
        val pending = controller.submit(backup)
        assertTrue(pending is CommandPaletteDispatchResult.NeedsConfirmation)
        assertEquals(backup, controller.pendingConfirmation)
        assertEquals(1, dispatched.size) // Not executed yet!

        controller.dismissPendingConfirmation()
        assertNull(controller.pendingConfirmation)
        assertEquals(1, dispatched.size)

        controller.submit(backup)
        val confirmed = controller.confirmPending()
        assertTrue(confirmed is CommandPaletteDispatchResult.Executed)
        assertEquals(2, dispatched.size)
        assertFalse(controller.visible)

        // 3. Unavailable item (offline doctor) is blocked and never dispatched
        controller.open()
        val offlineDoctor = allItems.first { it.id == "action:run_doctor" }
        assertFalse(offlineDoctor.isAvailable)
        val blocked = controller.submit(offlineDoctor)
        assertTrue(blocked is CommandPaletteDispatchResult.BlockedUnavailable)
        assertNotNull(controller.blockedNotice)
        assertEquals(2, dispatched.size)
        assertTrue(controller.visible)

        // 4. Unauthenticated model is also marked unavailable and blocked
        val unauthModel = allItems.first { it.id == "model:anthropic:anthropic/claude-opus-4-6" }
        assertFalse(unauthModel.isAvailable)
        val blockedModel = controller.submit(unauthModel)
        assertTrue(blockedModel is CommandPaletteDispatchResult.BlockedUnavailable)
        assertEquals(2, dispatched.size)
    }

    @Test
    fun groupingPutsActiveRunFirstOnEmptyQueryAndGroupsByCategoryOnSearch() {
        val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
        val engine = CommandPaletteSearchEngine(tracker)
        val snap = sampleSnapshot(isRunning = true)
        val items = CommandPaletteIndexBuilder.buildItems(snap, TestXmlResources.multiLocaleContext())
        tracker.recordUse(snap.scope.storageKey, "action:new_chat", 1_700_000_000_000L)

        val emptyHits = engine.search(items, "", scopeKey = snap.scope.storageKey, nowMs = 1_700_000_001_000L)
        val emptyGroups = groupCommandPaletteHits(emptyHits, queryBlank = true)
        assertEquals("当前运行动作", emptyGroups.first().title)
        assertTrue(emptyGroups.any { it.title == "最近与常用" })

        val searchHits = engine.search(items, "模型", scopeKey = snap.scope.storageKey)
        val searchGroups = groupCommandPaletteHits(searchHits, queryBlank = false)
        assertTrue(searchGroups.isNotEmpty())
        assertTrue(searchGroups.all { it.category != null })
    }

    @Test
    fun repeatedActionIdCannotRebindAStopOrSteerAfterTheReviewedTurnOrGrantChanges() {
        val fired = mutableListOf<CommandPaletteTarget>()
        val controller =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context = TestXmlResources.multiLocaleContext(),
                onDispatchTarget = { target, _ -> fired.add(target) },
            )
        val base = sampleSnapshot()
        val owner = TaskOwner("https://hermes.example.test", "acct-alpha", 1, 2, "default", 3, 4L to 5L)

        fun session() =
            SessionState("same-local-key").apply {
                botProfile = owner.profile
                sessionId = "sess-1"
                live = LiveTurn()
            }

        fun snapshot(
            session: SessionState,
            grant: Long,
        ) = base.copy(
            activeRun = base.activeRun.copy(location = TaskLocation.capture(owner.copy(grant = grant), session, 7)),
        )

        fun item(action: CommandPaletteActiveRunAction) =
            controller
                .currentHits(limit = 250)
                .single {
                    it.item.category == CommandPaletteCategory.ACTIVE_RUN &&
                        (it.item.target as? CommandPaletteTarget.RunActiveRunAction)?.action == action
                }.item

        controller.updateSnapshot(snapshot(session(), 3))
        controller.open()
        val original = item(CommandPaletteActiveRunAction.STOP_CURRENT_TURN)
        val steer = item(CommandPaletteActiveRunAction.STEER_ACTIVE_RUN)
        val broader = item(CommandPaletteActiveRunAction.STOP_ENTIRE_TASK)
        val shortcut = controller.currentHits(limit = 250).single { it.item.id == "cmd:/stop" }.item
        assertEquals(broader.target, shortcut.target)
        assertEquals(CommandPaletteExecutionSafety.NAVIGATE_ONLY, shortcut.safety)
        assertEquals(CommandPaletteExecutionSafety.NAVIGATE_ONLY, broader.safety)
        assertEquals(CommandPaletteExecutionSafety.NAVIGATE_ONLY, steer.safety)
        assertTrue(controller.submit(original) is CommandPaletteDispatchResult.NeedsConfirmation)
        val other = session()
        controller.updateSnapshot(snapshot(other, 3))
        assertNull(controller.pendingConfirmation)
        assertTrue(controller.submit(original) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertTrue(controller.submit(steer) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertTrue(controller.submit(shortcut) is CommandPaletteDispatchResult.BlockedUnavailable)
        val second = item(CommandPaletteActiveRunAction.STOP_CURRENT_TURN)
        controller.submit(second)
        assertNull(controller.confirmPending(original))
        assertEquals(second, controller.pendingConfirmation)
        controller.updateSnapshot(snapshot(other, 4))
        assertNull(controller.confirmPending())
        assertTrue(fired.isEmpty())
        val third = item(CommandPaletteActiveRunAction.STOP_CURRENT_TURN)
        controller.submit(third)
        assertTrue(controller.confirmPending(third) is CommandPaletteDispatchResult.Executed)
        assertEquals(third.target, fired.single())
    }

    @Test
    fun anApprovalShortcutCannotFollowAReusedRequestIntoAnotherSession() {
        val selected = mutableListOf<CommandPaletteTarget>()
        val controller =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context = TestXmlResources.multiLocaleContext(),
                onDispatchTarget = { target, _ -> selected.add(target) },
            )
        val first =
            CommandCenterSource(
                "server",
                "同名",
                "bot",
                "同名",
                sessionId = "A",
                sessionTitle = "旧会话",
                requestId = "reused",
            )
        val other = first.copy(sessionId = "B", sessionTitle = "另一会话")
        val base = sampleSnapshot()

        fun show(source: CommandCenterSource) {
            controller.updateSnapshot(base.copy(activeRun = base.activeRun.copy(pendingApprovalCount = 1, approval = source)))
        }

        fun choice() =
            controller
                .currentHits(limit = 250)
                .single {
                    (it.item.target as? CommandPaletteTarget.RunActiveRunAction)?.action ==
                        CommandPaletteActiveRunAction.REVIEW_PENDING_APPROVAL
                }.item
        show(first)
        controller.open()
        val original = choice()
        assertEquals(first.breadcrumb, original.subtitle)
        show(other)
        assertTrue(controller.submit(original) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertTrue(selected.isEmpty())
        val fresh = choice()
        assertEquals(other.breadcrumb, fresh.subtitle)
        assertTrue(controller.submit(fresh) is CommandPaletteDispatchResult.Executed)
        assertEquals(other, (selected.single() as CommandPaletteTarget.RunActiveRunAction).reviewed)
    }

    @Test
    fun anUnavailableTurnActionNeverDispatchesAnUnrelatedNavigationOrMutation() {
        val base = sampleSnapshot()
        val controller =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context = TestXmlResources.multiLocaleContext(),
                onDispatchTarget = { _, _ -> error("ineligible action") },
            )
        controller.updateSnapshot(
            base.copy(activeRun = base.activeRun.copy(stopUnavailable = "待核对", steerUnavailable = "请先审批")),
        )
        controller.open()
        val unavailable =
            controller.currentHits(limit = 250).filter {
                (it.item.target as? CommandPaletteTarget.RunActiveRunAction)?.action in
                    setOf(
                        CommandPaletteActiveRunAction.STOP_CURRENT_TURN,
                        CommandPaletteActiveRunAction.STEER_ACTIVE_RUN,
                    )
            }
        assertEquals(2, unavailable.size)
        for (hit in unavailable) {
            assertTrue(controller.submit(hit.item) is CommandPaletteDispatchResult.BlockedUnavailable)
            assertNull(controller.pendingConfirmation)
        }
    }

    @Test
    fun stalePendingConfirmationUnclippedCategoryCountsCheckUpdatesAndNormalizedOriginWork() {
        val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
        val dispatched = mutableListOf<CommandPaletteTarget>()
        val controller =
            CommandPaletteController(
                usageTracker = tracker,
                context = TestXmlResources.multiLocaleContext(),
                onDispatchTarget = { target, _ -> dispatched += target },
            )

        // Trailing slash normalization in CommandPaletteScope
        val scopeWithSlash = CommandPaletteScope("https://hermes.example.test/", "acct-1")
        val scopeWithoutSlash = CommandPaletteScope("https://hermes.example.test", "acct-1")
        assertEquals(scopeWithoutSlash.storageKey, scopeWithSlash.storageKey)
        assertTrue(scopeWithSlash.matchesAccount(scopeWithoutSlash))

        // CHECK_UPDATES action is indexed and searchable
        val initialSnap = sampleSnapshot(connected = true, isRunning = true, scope = scopeWithSlash)
        controller.updateSnapshot(initialSnap)
        val updateHits =
            controller.currentHits(limit = 200).filter {
                (it.item.target as? CommandPaletteTarget.RunSystemAction)?.action ==
                    CommandPaletteSystemAction.CHECK_UPDATES
            }
        assertEquals(1, updateHits.size)

        // Open confirmation for RESTART_HERMES, then disconnect before user confirms
        val restartItem = controller.currentHits(limit = 200).first { it.item.id == "action:restart_hermes" }.item
        assertTrue(controller.submit(restartItem) is CommandPaletteDispatchResult.NeedsConfirmation)
        assertNotNull(controller.pendingConfirmation)

        controller.updateSnapshot(initialSnap.copy(connected = false))
        assertNull(controller.pendingConfirmation)
        assertNull(controller.confirmPending())
        assertTrue(dispatched.isEmpty())

        // Account switch while confirmation is open clears pending confirmation
        controller.updateSnapshot(initialSnap)
        assertTrue(controller.submit(restartItem) is CommandPaletteDispatchResult.NeedsConfirmation)
        controller.updateSnapshot(
            initialSnap.copy(scope = CommandPaletteScope("https://hermes.example.test", "acct-2")),
        )
        assertNull(controller.pendingConfirmation)
        assertTrue(dispatched.isEmpty())

        // availableCategoryCounts does not truncate at 200 items
        val manySessions =
            (1..230).map { i ->
                CommandPaletteSessionEntry(sessionId = "bulk-$i", title = "Bulk Session $i")
            }
        controller.updateSnapshot(initialSnap.copy(sessions = manySessions))
        val counts = controller.availableCategoryCounts()
        assertEquals(230, counts[CommandPaletteCategory.SESSION])
    }

    @Test
    fun bothSearchSurfacesRecognizeTheSameArabicLabelsBeforeTheInterfaceIsSwitched() {
        val ctx = TestXmlResources.multiLocaleContext()
        val snapshot = sampleSnapshot(connected = false)
        val items = CommandPaletteIndexBuilder.buildItems(snapshot, ctx)
        val engine = CommandPaletteSearchEngine()
        val preset = CommandPaletteSettingRoute.INTERFACE_PRESET
        val guide = CommandPaletteSettingRoute.USAGE_GUIDE
        for (query in listOf("الإعدادات السريعة", "تخطيط القائمة", "مبسط", "متقدم", "كامل", "Simple", "新手模式")) {
            val hits = engine.search(items, query, limit = Int.MAX_VALUE)
            assertEquals(query, 1, hits.count { (it.item.target as? CommandPaletteTarget.OpenSetting)?.route == preset })
            assertTrue(query, filterLocalSettingsEntries(query, ctx).any { it.localPage == "preset" })
        }
        for (query in listOf("دليل الاستخدام", "مراجعة النصائح", "دليل البدء", "Quick start", "Getting started", "首次使用")) {
            val hits = engine.search(items, query, limit = Int.MAX_VALUE)
            assertEquals(query, 1, hits.count { (it.item.target as? CommandPaletteTarget.OpenSetting)?.route == guide })
            assertTrue(query, filterParityRouteCatalog(query, ctx).any { it.route == ParityRoute.OnboardingReplay })
        }
        val names = mapOf("الإعدادات العامة" to SettingsSectionLink.General, "الإعدادات المتقدمة" to SettingsSectionLink.Advanced)
        for ((query, section) in names) {
            assertEquals(query, section.page, filterLocalSettingsEntries(query, ctx).first().localPage)
            assertEquals(
                query,
                CommandPaletteTarget.OpenSettingsSection(section),
                engine
                    .search(items, query)
                    .first()
                    .item.target,
            )
        }
    }

    @Test
    fun aLanguageChangeRefreshesLabelsAndInvalidatesAnOldSubmitWithoutChangingTheQuery() {
        val sent = mutableListOf<CommandPaletteItem>()
        val scope = CommandPaletteScope(accountId = "local", audience = PaletteAudience(1, 2, emptyMap(), null, 1))
        var activeLocale = HermesLocale.AR
        val snapshot = CommandPaletteDataSourceSnapshot(scope = scope, connected = false, locale = activeLocale)
        val palette =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context = TestXmlResources.multiLocaleContext { activeLocale },
                onDispatchTarget = { _, item -> sent += item },
            )
        palette.updateSnapshot(snapshot)
        for (
        (query, title) in
        listOf(
            "Quick settings" to "تخطيط القائمة",
            "新手教程" to "دليل الاستخدام",
            "高级设置" to "الإعدادات المتقدمة",
            "General Settings" to "الإعدادات العامة",
        )
        ) {
            palette.open(query)
            val first = palette.currentHits().first().item
            assertEquals(query, title, first.title)
            assertFalse(query, first.subtitle.any { it in '一'..'龥' })
            assertEquals(query, CommandPaletteExecutionSafety.NAVIGATE_ONLY, first.safety)
        }
        palette.open("تخطيط القائمة")
        val previous = palette.retainFirstSubmission()
        val before = palette.currentHits().first().item
        assertEquals(CommandPaletteSettingRoute.INTERFACE_PRESET, (before.target as CommandPaletteTarget.OpenSetting).route)
        activeLocale = HermesLocale.EN
        palette.updateSnapshot(snapshot.copy(locale = activeLocale))
        previous()
        assertTrue(sent.isEmpty())
        assertEquals("تخطيط القائمة", palette.query)
        val after = palette.currentHits().first().item
        assertEquals(before.id, after.id)
        assertEquals(before.scope, after.scope)
        assertEquals(before.target, after.target)
        assertEquals("Menu layout", after.title)
        assertEquals("Menu layout · Simple, Advanced, Full", after.subtitle)
        palette.retainFirstSubmission().invoke()
        assertEquals(listOf(after), sent)
    }

    @Test
    fun localizedLayoutGuideAndSectionNamesStaySearchableOfflineAfterChangingLanguage() {
        val ctx = TestXmlResources.multiLocaleContext(HermesLocale.ZH_CN)
        val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
        val engine = CommandPaletteSearchEngine(tracker)
        val snapshot = sampleSnapshot(connected = false).copy(locale = HermesLocale.ZH_CN)
        val items = CommandPaletteIndexBuilder.buildItems(snapshot, ctx)

        fun route(query: String): CommandPaletteTarget {
            val first = engine.search(items, query, snapshot.scope.storageKey).first().item
            assertEquals(query, CommandPaletteExecutionSafety.NAVIGATE_ONLY, first.safety)
            return first.target
        }
        for (source in HermesLocale.explicitLocales) {
            for (section in SettingsSectionLink.entries) {
                val query = TestXmlResources.getString(source, section.titleRes)
                assertEquals(query, CommandPaletteTarget.OpenSettingsSection(section), route(query))
                assertEquals(query, section.page, filterLocalSettingsEntries(query, ctx).first().localPage)
            }
            for (resId in listOf(R.string.parity_preset_quick, R.string.parity_preset_layout)) {
                val query = TestXmlResources.getString(source, resId)
                val target = route(query) as CommandPaletteTarget.OpenSetting
                assertEquals(query, CommandPaletteSettingRoute.INTERFACE_PRESET, target.route)
                assertEquals(query, "preset", filterLocalSettingsEntries(query, ctx).first().localPage)
            }
            val guide = TestXmlResources.getString(source, R.string.parity_start_guide)
            val target = route(guide) as CommandPaletteTarget.OpenSetting
            assertEquals(guide, CommandPaletteSettingRoute.USAGE_GUIDE, target.route)
            assertEquals(guide, ParityRoute.OnboardingReplay, filterParityRouteCatalog(guide, ctx).first().route)
        }
        val chat = route("会话内的右上角菜单") as CommandPaletteTarget.OpenSetting
        assertEquals(CommandPaletteSettingRoute.INTERFACE_PRESET, chat.route)
        val introduction = route("首进入教程") as CommandPaletteTarget.OpenSetting
        assertEquals(CommandPaletteSettingRoute.USAGE_GUIDE, introduction.route)
    }

    @Test
    fun exactSectionNamesWinAfterRepeatedPresetVisitsInEverySupportedResourceLanguage() {
        val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
        val engine = CommandPaletteSearchEngine(tracker)
        for (locale in listOf(HermesLocale.EN, HermesLocale.AR, HermesLocale.ZH_CN, HermesLocale.JA)) {
            val ctx = TestXmlResources.multiLocaleContext(locale)
            val snapshot = sampleSnapshot(connected = false).copy(locale = locale)
            val items = CommandPaletteIndexBuilder.buildItems(snapshot, ctx)
            val key = snapshot.scope.storageKey
            repeat(15) { tracker.recordUse(key, "setting:interface_preset") }
            for (section in SettingsSectionLink.entries) {
                for (query in section.searchTitles(ctx)) {
                    val first = engine.search(items, query, key).first().item
                    assertEquals(query, CommandPaletteTarget.OpenSettingsSection(section), first.target)
                    assertEquals(query, TestXmlResources.getString(locale, section.titleRes), first.title)
                    assertEquals(query, TestXmlResources.getString(locale, section.summaryRes), first.subtitle)
                    assertEquals(query, section.page, filterLocalSettingsEntries(query, ctx, locale).first().localPage)
                }
            }
        }
    }
}

internal class SectionGhFakeSharedPreferences : SharedPreferences {
    private val map = linkedMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = map.toMutableMap()

    override fun getString(
        key: String?,
        defValue: String?,
    ): String? = map[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(
        key: String?,
        defValues: MutableSet<String>?,
    ): MutableSet<String>? = (map[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(
        key: String?,
        defValue: Int,
    ): Int = map[key] as? Int ?: defValue

    override fun getLong(
        key: String?,
        defValue: Long,
    ): Long = map[key] as? Long ?: defValue

    override fun getFloat(
        key: String?,
        defValue: Float,
    ): Float = map[key] as? Float ?: defValue

    override fun getBoolean(
        key: String?,
        defValue: Boolean,
    ): Boolean = map[key] as? Boolean ?: defValue

    override fun contains(key: String?): Boolean = map.containsKey(key)

    var commitCount: Int = 0
        private set

    override fun edit(): SharedPreferences.Editor =
        object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearRequested = false

            override fun putString(
                key: String?,
                value: String?,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putStringSet(
                key: String?,
                values: MutableSet<String>?,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }

            override fun putInt(
                key: String?,
                value: Int,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putLong(
                key: String?,
                value: Long,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putFloat(
                key: String?,
                value: Float,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun putBoolean(
                key: String?,
                value: Boolean,
            ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }

            override fun clear(): SharedPreferences.Editor = apply { clearRequested = true }

            override fun commit(): Boolean {
                commitCount++
                if (clearRequested) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }

            override fun apply() {
                if (clearRequested) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            }
        }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}
