package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PaletteRoutingTest {
    private val owner = TaskOwner("https://hermes.invalid", "test", 1, 2, "rose", 7, 1L to 1L)
    private val audience = PaletteAudience(1, 2, mapOf("rose" to owner), null, 1)
    private val scope = CommandPaletteScope(owner.server, owner.account, owner.profile, audience = audience)
    private val tracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore())
    private val sent = mutableListOf<CommandPaletteItem>()
    private val palette =
        CommandPaletteController(
            tracker,
            context = TestXmlResources.multiLocaleContext(),
            onDispatchTarget = { _, item -> sent.add(item) },
        )

    private fun row(
        profile: String,
        id: String,
    ) = DirectorySession(profileSessionKey(profile, id), emptySet(), "相同的标题", 10, false)

    @Test
    fun menuPresetNeedsNoBotOwnerAndStaleSearchStillCannotDispatch() {
        val local = scope.copy(profileId = null, audience = audience.copy(owners = emptyMap()))
        palette.updateSnapshot(CommandPaletteDataSourceSnapshot(local, connected = false))
        palette.open("菜单布局", CommandPaletteCategory.SETTING)
        val item = palette.currentHits().single { it.item.id == "setting:interface_preset" }.item
        assertTrue(palette.submit(item) is CommandPaletteDispatchResult.Executed)
        val target = sent.single().target as CommandPaletteTarget.OpenSetting
        assertEquals(CommandPaletteSettingRoute.INTERFACE_PRESET, target.route)
        assertNull(target.profileId)
        palette.updateSnapshot(CommandPaletteDataSourceSnapshot(local.copy(accountId = "other"), connected = false))
        assertTrue(palette.submit(item) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertEquals(1, sent.size)
    }

    @Test
    fun crossDirectorySessionsStayReachableOfflineAndAreQualifiedOnlyOnce() {
        val first = row("rose", "42")
        val second = row("dawn", "42")
        val entries =
            (List(230) { row("rose", "recent-$it") } + first + second)
                .map { checkNotNull(it.paletteSession("同名", null)) }
        palette.updateSnapshot(CommandPaletteDataSourceSnapshot(scope, connected = false, sessions = entries))
        palette.open("相同的标题", CommandPaletteCategory.SESSION)
        val hits = palette.currentHits().map { it.item }
        assertEquals(entries.size, hits.size)
        val matches = hits.filter { (it.target as CommandPaletteTarget.OpenSession).sessionId == "42" }
        assertEquals(2, matches.map { it.id }.distinct().size)
        for (item in matches) {
            val target = item.target as CommandPaletteTarget.OpenSession
            val original = (item.proof as PaletteProof.Session).entry!!
            assertEquals(original.sessionId, profileSessionKey(target.profileId, target.sessionId))
        }
        assertNull(row("rose", first.sessionId).paletteSession(null, null))
        assertNull(first.copy(aliases = setOf(second.sessionId)).paletteSession(null, null))
        assertNull(first.copy(sessionId = "mo-bot/rose").paletteSession(null, null))
        assertNull(first.copy(sessionId = "42").paletteSession(null, null))
    }

    private fun tracked(rows: List<ChatMsg>): SessionState =
        SessionState("key").apply {
            botProfile = owner.profile
            sessionId = "logical"
            storedSessionId = "physical"
            messages = rows
        }

    private fun history(session: SessionState) =
        PaletteHistory(TaskLocation.capture(owner, session, 1), session.historyEpoch, "记录", session.messages)

    @Test
    fun oldLongMessagesAreRankedBeforeExcerptAndKeepPhysicalRowWithoutSearchHistory() =
        runBlocking {
            val original = ChatMsg("assistant", listOf(Part.Text("x".repeat(4096) + "蓝色钟楼")))
            val session = tracked(listOf(original) + List(140) { ChatMsg("user", listOf(Part.Text("新内容$it"))) })
            val history = history(session)
            val entries = history.messagesForSearch()
            assertEquals(141, entries.size)
            palette.updateSnapshot(CommandPaletteDataSourceSnapshot(scope, connected = false, messages = entries))
            palette.open("蓝色钟楼")
            val hit = palette.allDisplayHits().single { it.item.category == CommandPaletteCategory.MESSAGE }
            val proof = hit.item.proof as PaletteProof.Message
            assertEquals("physical", (hit.item.target as CommandPaletteTarget.JumpToMessage).sessionId)
            assertSame(original, proof.row)
            assertSame(original, session.locateHistoryMessage(proof.row)?.original)
            assertTrue(hit.item.title.contains("蓝色钟楼"))
            assertTrue(hit.item.title.length <= 140)
            assertTrue(hit.titleHighlights.all { it.endExclusive <= hit.item.title.length })
            assertTrue(palette.submit(hit.item) is CommandPaletteDispatchResult.Executed)
            assertEquals(1, sent.size)
            assertTrue(tracker.snapshot(scope.storageKey).isEmpty())
            session.storedSessionId = "another"
            assertFalse(history.location.identifies(session))
            session.storedSessionId = "physical"
            session.messages = emptyList()
            assertNull(session.locateHistoryMessage(proof.row))
        }

    @Test
    fun searchHonorsPublicBodyRedactionAndExcludesNonConversationEvents() {
        val original = ChatMsg("assistant", listOf(Part.Text("不能检索的内容")), structuredSearchText = "可见答案")
        val session =
            tracked(
                listOf(
                    original,
                    original.copy(structuredSearchText = ""),
                    original.copy(role = "tool", structuredSearchText = null),
                    original.copy(role = "system"),
                ),
            )
        val entries = history(session).messagesForSearch()
        assertEquals("可见答案", entries.single().snippet)
        assertSame(original, entries.single().proof?.row)
    }

    @Test
    fun ambiguousRemoteIdsAreNotCollapsedOrRedirectedToAnUnrelatedRow() {
        val first = ChatMsg("assistant", listOf(Part.Text("重复的行")), serverId = 9)
        val second = first.copy(parts = listOf(Part.Text("将要替换的行")))
        val session = tracked(listOf(first, second))
        val rows = history(session).messagesForSearch()
        val index =
            CommandPaletteIndexBuilder.buildItems(
                CommandPaletteDataSourceSnapshot(scope, messages = rows),
                TestXmlResources.multiLocaleContext(),
            )
        assertEquals(2, index.count { it.category == CommandPaletteCategory.MESSAGE })
        assertNull(session.locateHistoryMessage(first))
        assertNull(session.locateHistoryMessage(second))
        session.messages = listOf(second)
        assertNull(session.locateHistoryMessage(first))
        assertNotNull(session.locateHistoryMessage(second))
    }

    @Test
    fun oldResultCannotReuseASessionWithTheSameVisibleId() {
        val entry = row("rose", "42")

        fun snapshot(row: DirectorySession) =
            CommandPaletteDataSourceSnapshot(
                scope,
                sessions = listOf(checkNotNull(row.paletteSession(null, null))),
            )
        palette.updateSnapshot(snapshot(entry))
        palette.open("相同的标题", CommandPaletteCategory.SESSION)
        val hit = palette.currentHits().single().item
        palette.updateSnapshot(snapshot(entry.copy(storedSessionId = profileSessionKey("rose", "different"))))
        assertTrue(palette.submit(hit) is CommandPaletteDispatchResult.BlockedUnavailable)
        assertTrue(palette.visible)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun staleConfirmationCannotConsumeANewReviewOrSurviveRegrantAndFreshLogin() {
        val model = CommandPaletteModelEntry("model", "示例", "p", "供应商")
        val snapshot = CommandPaletteDataSourceSnapshot(scope, models = listOf(model))
        palette.updateSnapshot(snapshot)
        palette.open("示例", CommandPaletteCategory.MODEL)
        val item = palette.currentHits().single { it.item.target is CommandPaletteTarget.SelectModel }.item
        assertTrue(palette.submit(item) is CommandPaletteDispatchResult.NeedsConfirmation)
        val old = palette.confirmationNumber
        palette.dismissPendingConfirmation()
        palette.submit(item)
        assertNull(palette.confirmPending(item, old))
        assertNotNull(palette.pendingConfirmation)
        val revoked = audience.copy(owners = mapOf("rose" to owner.copy(grant = 8)))
        palette.updateSnapshot(snapshot.copy(scope = scope.copy(audience = revoked)))
        assertNull(palette.pendingConfirmation)
        assertTrue(palette.submit(item) is CommandPaletteDispatchResult.BlockedUnavailable)
        palette.updateSnapshot(snapshot.copy(scope = scope.copy(audience = audience.copy(login = 2))))
        assertEquals("", palette.query)
        assertNull(palette.selectedCategory)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun navigationRetainsTheFilterAndPositionOnlyForTheSameSearch() {
        val entry = row("rose", "42").paletteSession(null, null)!!
        palette.updateSnapshot(CommandPaletteDataSourceSnapshot(scope, sessions = listOf(entry)))
        palette.open("相同", CommandPaletteCategory.SESSION)
        palette.position = 13 to 16
        palette.submit(palette.currentHits().single().item)
        palette.open()
        assertEquals("相同", palette.query)
        assertEquals(CommandPaletteCategory.SESSION, palette.selectedCategory)
        assertEquals(13 to 16, palette.position)
        palette.onQueryChange("导出")
        assertEquals(0 to 0, palette.position)
        palette.close()
        palette.open()
        assertEquals("", palette.query)
        assertNull(palette.selectedCategory)
    }

    @Test
    fun pendingApprovalsLeadToTaskReviewAndDoNotAdvertiseTheScheduleOnlyInbox() {
        val items = CommandPaletteIndexBuilder.buildItems(CommandPaletteDataSourceSnapshot(scope), TestXmlResources.multiLocaleContext())
        val delivery = items.single { it.id == "action:open_inbox" }
        assertEquals("打开定时收件箱", delivery.title)
        assertFalse("审批" in delivery.aliases || "审批" in delivery.subtitle)
        assertTrue("审批" in items.single { it.id == "action:open_command_center" }.aliases)
        assertEquals(ParityRoute.RoutinesInbox, mapCommandPaletteSystemAction(CommandPaletteSystemAction.OPEN_INBOX))
        assertEquals(ParityRoute.CommandCenter, mapCommandPaletteSystemAction(CommandPaletteSystemAction.OPEN_COMMAND_CENTER))
    }

    @Test
    fun commandVocabularyMatchesTheComposerAndOnlyStopCanEnterTaskControls() {
        val ctx = TestXmlResources.multiLocaleContext()
        val index = CommandPaletteIndexBuilder.buildItems(CommandPaletteDataSourceSnapshot(scope), ctx)
        val quick = index.filter { it.category == CommandPaletteCategory.QUICK_COMMAND }
        val insertions = quick.mapNotNull { it.target as? CommandPaletteTarget.RunQuickCommand }
        val expected = SLASH_CATALOG.filter { it.id != SlashCommandId.Stop }
        assertEquals(expected.map { it.command }.toSet(), insertions.map { it.command }.toSet())
        assertTrue(insertions.all { it.insertOnly && it.slashId != null })
        assertTrue(quick.single { it.id == "cmd:/stop" }.target is CommandPaletteTarget.RunActiveRunAction)
        val full = CommandPaletteIndexBuilder.buildItems(CommandPaletteDataSourceSnapshot(scope, commandIssue = "已有草稿"), ctx)
        assertTrue(full.filter { it.target is CommandPaletteTarget.RunQuickCommand }.all { !it.isAvailable })
    }

    @Test
    fun offlineProviderCatalogRetainsEveryRouteWithoutGuessingCredentialsOrReplacingCustomIds() {
        val catalog = emptyList<CommandPaletteProviderEntry>().withLocalProviderCatalog()
        assertEquals(ProviderCatalog.entries.map { it.id }, catalog.map { it.slug })
        assertTrue(catalog.all { !it.configurationKnown })
        val options =
            listOf(
                catalog.first().copy(configurationKnown = true, authenticated = true),
                CommandPaletteProviderEntry("custom:lab", catalog.first().name),
            ).withLocalProviderCatalog()
        assertEquals(1, options.count { it.slug == catalog.first().slug })
        assertTrue(options.single { it.slug == catalog.first().slug }.authenticated)
        assertTrue(options.any { it.slug == "custom:lab" })
        val first = CustomEndpointEntry("first", "同名", "https://one.invalid", "model")
        val second = first.copy(id = "second")
        assertSame(second, listOf(first, second).requestedEndpoint("custom:second"))
        assertNull(listOf(first, second).requestedEndpoint("custom:同名"))
        assertNull(listOf(first, second, second.copy(id = "custom:second")).requestedEndpoint("custom:second"))
    }

    @Test
    fun modelSubpagesDiagnosticsAndTransfersCarrySpecificDestinations() {
        assertEquals(RouteFocus.ModelTab(ModelAdvancedTab.AUXILIARY), CommandPaletteSettingRoute.AUXILIARY_MODELS.focus())
        assertEquals(RouteFocus.ModelTab(ModelAdvancedTab.DELEGATION), CommandPaletteSettingRoute.SUBAGENT_MODELS.focus())
        assertEquals(RouteFocus.Diagnostics(DiagnosticSection.Checks), CommandPaletteSystemAction.RUN_DOCTOR.focus())
        assertEquals(RouteFocus.Diagnostics(DiagnosticSection.Backups), CommandPaletteSystemAction.CREATE_BACKUP.focus())
        assertEquals(RouteFocus.Diagnostics(DiagnosticSection.Share), CommandPaletteSystemAction.OPEN_DEBUG_SHARE.focus())
        assertEquals(RouteFocus.ThemeTransfer(true), CommandPaletteSystemAction.EXPORT_THEME.focus())
        assertEquals(RouteFocus.ThemeTransfer(false), CommandPaletteSystemAction.IMPORT_THEME.focus())
    }
}
