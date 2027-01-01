package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Synthetic accounts only. No external service, device picker, microphone or production storage. */
class RoutingDeliveryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun typingStaysLocalAndAFilterWithNoMatchesReleasesTheRestOfTheResults() {
        val dispatched = mutableListOf<CommandPaletteTarget>()
        val searches = mutableListOf<String>()
        val controller =
            CommandPaletteController(
                usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                context =
                    androidx.test.platform.app.InstrumentationRegistry
                        .getInstrumentation()
                        .targetContext,
                onDispatchTarget = { target, _ -> dispatched.add(target) },
            )
        val model = CommandPaletteModelEntry("private-model", "银河", "demo", "示例")
        controller.updateSnapshot(CommandPaletteDataSourceSnapshot(models = listOf(model)))
        controller.open()
        ui.setContent {
            HermesTheme {
                CommandPaletteSheet(
                    controller,
                    scopeLabel = "本机已打开的消息",
                    onSearchHistory = { value ->
                        searches.add(value)
                        true
                    },
                )
            }
        }
        val input = ui.onNodeWithTag("command-palette-input")
        input.performImeAction()
        ui.runOnIdle { assertTrue(dispatched.isEmpty() && searches.isEmpty()) }
        input.performTextReplacement("银河")
        ui.runOnIdle { controller.selectCategory(CommandPaletteCategory.MODEL) }
        ui.waitUntil(10_000) { ui.onAllNodes(hasText("银河", substring = true)).fetchSemanticsNodes().size > 1 }
        assertEquals(CommandPaletteCategory.MODEL, controller.selectedCategory)
        input.performTextReplacement("导出")
        ui.waitUntil(10_000) { controller.selectedCategory == null }
        ui.runOnIdle {
            assertTrue(controller.currentHits().any { it.item.category != CommandPaletteCategory.MODEL })
            assertTrue(dispatched.isEmpty() && searches.isEmpty())
        }
        ui
            .onNodeWithText("查本机和当前实例中的对话")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle {
            assertEquals(listOf("导出"), searches)
            assertTrue(dispatched.isEmpty())
            assertFalse(controller.visible)
        }
    }

    @Test
    fun incomingSelectionMarksExcessLengthAndNeverRetainsHalfASurrogatePair() {
        val input = "x".repeat(MAX_PROCESS_TEXT_CHARS - 1) + "🙂"
        val request =
            checkNotNull(
                parseProcessTextOrAssistIntent(
                    Intent(Intent.ACTION_PROCESS_TEXT)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT, input)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false),
                ),
            )
        assertTrue(request.truncated)
        assertEquals(MAX_PROCESS_TEXT_CHARS - 1, request.text.length)
        assertFalse(request.toString().contains("xxxx"))
    }

    @Test
    fun editingAnExternalSelectionRejectsAnOversizedPasteAndReturnsOnlyTheCompleteUntrimmedText() {
        val initial = "  行一\r\n  行二 \n"
        val request =
            checkNotNull(
                parseProcessTextOrAssistIntent(
                    Intent(Intent.ACTION_PROCESS_TEXT)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT, initial)
                        .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false),
                ),
            )
        assertEquals(initial, request.text)
        val output = mutableListOf<String>()
        val prompts = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProcessTextFields(
                        request,
                        ProcessTextPreset.EXPLAIN,
                        ready = true,
                        onReplace = { output.add(it) },
                        onReview = { prompts.add(it) },
                    )
                }
            }
        }
        val editor = ui.onNodeWithTag("handoff-selection")
        val instruction = ui.onNodeWithTag("handoff-instruction")
        val replace = ui.onNodeWithText("回填文本")
        val review = ui.onNodeWithText("检查草稿")
        editor.performTextReplacement("x".repeat(MAX_PROCESS_TEXT_CHARS - 1) + "🙂")
        ui.onNodeWithText("文字过长，内容未改。请分段粘贴。").performScrollTo().assertIsDisplayed()
        replace.assertIsNotEnabled()
        review.assertIsNotEnabled()
        ui.onNodeWithText(initial).assertExists()
        val revised = "  首行\n\t内容🙂\n"
        editor.performTextReplacement(revised)
        instruction.performTextReplacement("x".repeat(MAX_PROCESS_TEXT_CHARS + 1))
        review.assertIsNotEnabled()
        replace.performScrollTo().assertIsEnabled().performClick()
        instruction.performTextReplacement("  翻译  ")
        review.performScrollTo().assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(listOf(revised), output)
            assertEquals(listOf("翻译\n\n首行\n\t内容🙂"), prompts)
        }
    }

    private class IsolatedContext : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        private val prefix = "routing-" + UUID.randomUUID()
        private val files = File(baseContext.cacheDir, prefix).apply { check(mkdir()) }
        private val names = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val key = "$prefix-$name"
            synchronized(names) { names.add(key) }
            return baseContext.getSharedPreferences(key, mode)
        }

        fun finish() {
            synchronized(names) { names.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            check(files.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && files.canonicalFile.name == prefix)
            if (files.exists()) check(files.deleteRecursively())
        }
    }

    private inner class RoutingSession : AutoCloseable {
        val app = IsolatedContext()
        val prefs = app.getSharedPreferences("chat", 0)
        val drafts = ComposerDraftStore(prefs)
        val state =
            ChatState(drafts).apply {
                logged = true
                queueRestoreReady = true
            }
        val inbox = SharedContentInbox(app, prefs, state.appScope)
        val files = ComposerAttachmentStore(app)
        val intake = AttachmentIntake(state, files) { _, _ -> error("No file selected") }
        val origin = "https://127.0.0.1/".toHttpUrl()
        private val transport = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
        private val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, "test")
        val api =
            Api(
                origin,
                transport,
                HermesNativeAuth(
                    origin,
                    transport,
                    object : NativeCredentialStore {
                        override fun read() = credentials

                        override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
                    },
                ),
            )
        var roster = NativeProfileDirectory("rose", listOf("rose", "dawn"))
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                loadDirectory = { roster },
            )
        val sprint =
            SprintWorkspaceController(
                app,
                api,
                checkNotNull(api.taskAccountKey()),
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        val access = TaskAccess(api, state, profiles, sprint)
        val first = state.trackSession("same", "rose", fromNativeCreate = true).apply { title = "原对话" }
        val other = state.trackSession("same", "dawn", fromNativeCreate = true).apply { title = "另一个 Bot" }
        val showing = mutableStateOf(true)

        init {
            state.currentKey = first.key
            runBlocking { profiles.refreshDirectory() }
        }

        fun importText() {
            val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "/stop")
            ui.runOnIdle { assertTrue(inbox.receive(intent, "one")) }
            ui.waitUntil(10_000) { inbox.batches.isNotEmpty() && !inbox.importing }
            assertEquals(1, inbox.batches.size)
        }

        override fun close() {
            ui.runOnIdle { showing.value = false }
            ui.waitForIdle()
            profiles.close()
            state.appScope.cancel()
            api.deactivate()
            app.finish()
        }
    }

    @Test
    fun everyAccountShortcutExpiresAfterSwitchingEvenWhenTheBotNameIsAbsent() {
        for (kind in LauncherShortcutKind.entries) {
            val intent =
                Intent(ACTION_HERMES_LAUNCHER_SHORTCUT)
                    .putExtra(EXTRA_SHORTCUT_KIND, kind.wireValue)
                    .putExtra(EXTRA_SHORTCUT_ACCOUNT_HASH, "old")
            if (kind == LauncherShortcutKind.OPEN_BOT) intent.putExtra(EXTRA_SHORTCUT_BOT_PROFILE, "rose")
            assertEquals(kind, parseLauncherShortcutIntent(intent, "old")?.kind)
            assertNull(parseLauncherShortcutIntent(intent, null))
            assertNull(parseLauncherShortcutIntent(intent, "new"))
            intent.putExtra(EXTRA_SHORTCUT_ACCOUNT_HASH, " ")
            assertNull(parseLauncherShortcutIntent(intent, "new"))
            intent.removeExtra(EXTRA_SHORTCUT_ACCOUNT_HASH)
            assertEquals(kind != LauncherShortcutKind.OPEN_BOT, parseLauncherShortcutIntent(intent, "new") != null)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aPendingShareBlocksFocusedSendAndGlobalSearchUntilReviewEnds() {
        RoutingSession().use { f ->
            val owner = UUID.randomUUID().toString()
            val results = ResultInboxStore.get(f.app, owner)
            val reads = ConversationReads(results, MessageReadState(f.prefs, owner)) { true }
            val navigation = MobileNavigation(HomePage.Chat, owner)
            val guide = GuidanceHost(OnboardingStore(f.prefs, owner), { !f.inbox.receiverVisible(false) })
            val sent = mutableListOf<String>()
            var opened = 0
            f.first.input = "保留我的草稿"
            try {
                ui.setContent {
                    if (f.showing.value) {
                        HermesTheme {
                            WorkspaceShell(
                                profiles = f.profiles,
                                library = null,
                                mobileActions = null,
                                guidance = guide,
                                navigation = navigation,
                                reads = reads,
                                motion = rememberSlidingMotion(navigation.tab.ordinal),
                                covered = false,
                                onSelect = {},
                                onSearch = { opened++ },
                                onDirectory = {},
                                allowShortcuts = { guide.eligible() },
                            ) {
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = f.first,
                                    queue = f.first.queue,
                                    actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                                    runningInput = RunningInput.Queue,
                                    onSend = { sent.add(it) },
                                    onStop = { error("不能停止对话") },
                                    keyboardSubmissionAllowed = { guide.eligible() },
                                )
                            }
                        }
                    }
                }
                val editor = ui.onNodeWithTag("composer-text")
                editor.performClick()

                fun press(key: Key) {
                    editor.performKeyInput {
                        keyDown(Key.CtrlLeft)
                        keyDown(key)
                        advanceEventTime(950)
                        keyUp(key)
                        keyUp(Key.CtrlLeft)
                    }
                }
                // Keep the editor focused to exercise the race before the new window receives focus.
                f.importText()
                press(Key.K)
                press(Key.Enter)
                ui.runOnIdle {
                    assertTrue(sent.isEmpty())
                    assertEquals(0, opened)
                    assertEquals("保留我的草稿", f.first.input)
                    assertFalse(guide.eligible())
                    assertTrue(
                        f.inbox.discard(
                            f.inbox.batches
                                .single()
                                .id,
                        ),
                    )
                    assertTrue(f.inbox.saveFirstQuestion(null, "稍后再问"))
                    assertTrue(f.inbox.receiverVisible(true))
                    assertFalse(f.inbox.receiverVisible(false))
                }
                press(Key.K)
                press(Key.Enter)
                ui.runOnIdle {
                    assertEquals(1, opened)
                    assertEquals(listOf("保留我的草稿"), sent)
                }
            } finally {
                ui.runOnIdle { f.showing.value = false }
                ui.waitForIdle()
                results.deactivate()
            }
        }
    }

    private fun showShare(
        f: RoutingSession,
        inbox: SharedContentInbox = f.inbox,
        onSnapshot: (ShareDirectorySnapshot) -> Unit = {},
        onDirectory: ((DirectorySession, SharedContentBatch) -> Unit)? = null,
    ) {
        var latest: ShareDirectorySnapshot? = null
        ui.setContent {
            if (f.showing.value) {
                HermesTheme {
                    SharedContentDestination(
                        inbox = inbox,
                        page = null,
                        state = f.state,
                        store = f.files,
                        rooms = emptyList(),
                        currentRoom = null,
                        currentDirectory = {
                            ShareDirectorySnapshot(f.state).also {
                                latest = it
                                onSnapshot(it)
                            }
                        },
                        canEdit = { _, snapshot ->
                            assertSame(latest, snapshot)
                            true
                        },
                        canDisplayProfile = { p -> p != null && f.access.owner(p) != null },
                        canUseEntry = { _, snapshot ->
                            assertSame(latest, snapshot)
                            onDirectory != null
                        },
                        newDrafts = emptyList(),
                        access = f.access,
                        intake = f.intake,
                        groupScope = { error("No workgroups") },
                        server = "测试实例",
                        onNew = { _, _ -> error("No new editor") },
                        onLocal = { target, batch -> assertTrue(inbox.place(batch, f.state, target)) },
                        onRemote = onDirectory ?: { _, _ -> error("No directory read") },
                        onGroup = { _, _ -> error("No workgroups") },
                    )
                }
            }
        }
    }

    @Test
    fun sharingChecksOneFreshDirectoryAtConfirmationEvenBeforeTheRowsRecompose() {
        RoutingSession().use { f ->
            val targets =
                List(6) { i ->
                    val key = profileSessionKey("rose", "other-$i")
                    DirectorySession(key, setOf(key), "目标 $i", 8L - i, false, source = "cli")
                }
            ui.runOnIdle {
                f.state.directory = SessionDirectory(stored = targets)
                assertTrue(f.inbox.saveFirstQuestion(null, "暂存问题"))
            }
            val pending = requireNotNull(f.inbox.firstQuestion)
            val snapshots = mutableListOf<ShareDirectorySnapshot>()
            showShare(f, onSnapshot = { snapshots += it }) { _, _ -> error("Archived before confirmation") }
            ui.onNodeWithText("目标 0").performScrollTo().performClick()
            val confirm = ui.onNodeWithText("加入草稿").assertIsEnabled()
            val click = requireNotNull(confirm.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                val last = snapshots.last()
                snapshots.clear()
                f.state.directory = SessionDirectory(stored = listOf(targets.first().copy(archived = true)) + targets.drop(1))
                assertTrue(click())
                assertFalse(last === snapshots.single())
                assertEquals(pending, f.inbox.firstQuestion)
                assertTrue(f.first.input.isEmpty())
            }
            ui.onNodeWithText("原目标已变化。请重新选择。").performScrollTo().assertIsDisplayed()
            confirm.assertIsNotEnabled()
        }
    }

    private fun firstQuestionOnBranch(loseLink: Boolean) {
        RoutingSession().use { f ->
            val parentKey = profileSessionKey("rose", "same")
            val childKey = profileSessionKey("rose", "tip")
            val ids = setOf(parentKey, childKey)
            val parent = DirectorySession(parentKey, ids, "原对话", 4L, false)
            val child = DirectorySession(childKey, ids, "独立分支", 2L, false, lineageRootId = parentKey)
            val link = SessionForkLink(parentKey, childKey, parent.title, child.title)
            val editor =
                ui.runOnIdle {
                    val target = f.state.trackSession("tip", "rose", fromNativeCreate = true, exactSlotOnly = true)
                    assertTrue(f.first.appendToDraft("父草稿"))
                    assertTrue(target.appendToDraft("子草稿"))
                    f.state.directory = SessionDirectory(stored = listOf(parent, child))
                    f.state.knownForkLinks = listOf(link)
                    assertTrue(f.inbox.saveFirstQuestion(null, "第一次提问"))
                    target
                }
            val pending = requireNotNull(f.inbox.firstQuestion)
            val opened = mutableListOf<String>()
            showShare(f) { row, batch ->
                assertEquals(child, row)
                assertEquals(pending, batch)
                opened += row.storedSessionId
                assertTrue(f.inbox.place(batch, f.state, editor))
            }
            val save = ui.onNodeWithText("加入草稿")
            save.assertIsNotEnabled()
            ui.onNodeWithText("独立分支").performScrollTo().performClick()
            save.assertIsEnabled()
            if (loseLink) {
                ui.runOnIdle { f.state.knownForkLinks = emptyList() }
                ui.onNodeWithText("原目标已变化。请重新选择。").performScrollTo().assertIsDisplayed()
                save.assertIsNotEnabled()
                ui.runOnIdle {
                    assertEquals(pending, f.inbox.firstQuestion)
                    assertEquals("父草稿", f.first.input)
                    assertEquals("子草稿", editor.input)
                    assertTrue(opened.isEmpty())
                    f.state.knownForkLinks = listOf(link)
                }
                save.assertIsNotEnabled()
                ui.onNodeWithText("独立分支").performScrollTo().performClick()
            }
            save.assertIsEnabled().performClick()
            ui.runOnIdle {
                assertEquals(listOf(childKey), opened)
                assertNull(f.inbox.firstQuestion)
                assertTrue(SharedContentLedger.read(f.prefs).batches.isEmpty())
                assertEquals("父草稿", f.first.input)
                assertEquals("父草稿", f.drafts.read(f.first.composerSlot))
                assertEquals("子草稿\n第一次提问", editor.input)
                assertEquals(editor.input, f.drafts.read(editor.composerSlot))
                assertEquals("", f.other.input)
                for (target in listOf(f.first, f.other, editor)) {
                    assertNull(target.live)
                    assertTrue(target.queue.entries.isEmpty())
                }
            }
        }
    }

    @Test
    fun firstQuestionOnlyAppendsToTheExplicitlyChosenFork() {
        firstQuestionOnBranch(loseLink = false)
    }

    @Test
    fun aLostForkLinkRequiresASecondChoiceEvenIfTheSameBranchReturns() {
        firstQuestionOnBranch(loseLink = true)
    }

    /** Model an already imported Android share. No synthetic read grant is issued. */
    private fun RoutingSession.pending(
        file: ComposerAttachment,
        caption: String = "",
    ): SharedContentBatch {
        val next = SharedContentBatch(UUID.randomUUID().toString(), listOf(file), caption)
        val current = SharedContentLedger.read(prefs)
        val saved = current.record(next.id).copy(batches = current.batches + next)
        check(prefs.edit().apply { saved.write(this) }.commit())
        return next
    }

    @Test
    fun sameProviderAddressKeepsBothPdfVersionsAcrossSharingAndDraftReload() {
        RoutingSession().use { f ->
            val source = "content://fixture.invalid/docs/report"

            fun pdf(body: String) =
                body.encodeToByteArray().let {
                    f.files.importFile("report.pdf", "application/pdf", it.size.toLong(), it, source)
                }
            val original = pdf("%PDF-1.4\nalpha")
            val updated = pdf("%PDF-1.4\nbravo")
            val repeated = pdf("%PDF-1.4\nbravo")
            assertEquals(original.size, updated.size)
            assertFalse(original.sameImport(updated))
            assertTrue(repeated.sameImport(updated))
            val first = f.pending(original)
            ui.runOnIdle {
                assertTrue(f.first.appendToDraft("保留正文"))
                assertTrue(f.inbox.place(first, f.state, f.first))
            }
            f.pending(updated)
            val reopened = SharedContentInbox(f.app, f.prefs, f.state.appScope)
            showShare(f, reopened)
            ui.onNodeWithText("将保留新旧附件。可在草稿中逐份预览或移除。").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("加入草稿").assertIsEnabled().performClick()
            ui.runOnIdle {
                assertEquals(listOf(original, updated), f.first.draftAttachments)
                assertTrue(reopened.batches.isEmpty())
                val same = f.pending(repeated)
                assertTrue(reopened.place(same, f.state, f.first))
                assertTrue(f.first.addDraftAttachments(listOf(repeated)))
                assertEquals(listOf(original, updated), f.first.draftAttachments)
                assertEquals("保留正文", f.first.input)
                assertTrue(
                    f.first.queue.entries
                        .isEmpty() &&
                        f.first.live == null,
                )
            }
            val restored = ComposerDraftStore(f.prefs).readAttachments(f.first.composerSlot)
            assertEquals(listOf(original, updated), restored)
            assertEquals(listOf("%PDF-1.4\nalpha", "%PDF-1.4\nbravo"), restored.map { f.files.read(it).decodeToString() })
            assertTrue(SharedContentLedger.read(f.prefs).batches.isEmpty())
        }
    }

    @Test
    fun duplicateAtCapacityCostsNoSlotAndDifferentBytesStayPendingUntilThereIsRoom() {
        RoutingSession().use { f ->
            val source = "content://fixture.invalid/docs/files"

            fun file(
                i: Int,
                value: Int,
            ) = f.files.importFile("image$i.png", "image/png", 1, byteArrayOf(value.toByte()), "$source/$i")
            val existing = List(MAX_COMPOSER_IMAGES) { file(it, it) }
            val same = file(0, 0)
            val changed = file(0, 23)
            ui.runOnIdle {
                assertTrue(f.first.addDraftAttachments(existing))
                assertTrue(f.inbox.place(f.pending(same), f.state, f.first))
                val pending = f.pending(changed, "附言")
                val reopened = SharedContentInbox(f.app, f.prefs, f.state.appScope)
                assertEquals(pending, reopened.batches.single())
                assertFalse(reopened.place(pending, f.state, f.first))
                assertEquals(existing, f.first.draftAttachments)
                assertTrue(f.first.input.isEmpty())
                assertEquals(pending, reopened.batches.single())
                assertEquals(pending, SharedContentLedger.read(f.prefs).batches.single())
                val group = f.state.groupSession("fixture", "rose")
                assertTrue(group.addDraftAttachments(existing.take(GROUP_ATTACHMENT_LIMIT)))
                assertFalse(reopened.place(pending, f.state, group))
                assertEquals(existing.take(GROUP_ATTACHMENT_LIMIT), group.draftAttachments)
                assertEquals(pending, reopened.batches.single())
                f.first.removeDraftAttachment(existing.last().id)
                assertTrue(reopened.place(pending, f.state, f.first))
                assertEquals(existing.dropLast(1) + changed, f.drafts.readAttachments(f.first.composerSlot))
                assertEquals("附言", f.first.input)
                assertTrue(SharedContentLedger.read(f.prefs).batches.isEmpty())
            }
        }
    }

    @Test
    fun failedDraftCommitRestoresBothTheInboxAndOriginalDraftBeforeRetry() {
        RoutingSession().use { f ->
            val file = f.files.importFile("report.pdf", "application/pdf", 1L, byteArrayOf(1), "content://fixture.invalid/pdf")
            val pending = f.pending(file, "附言")
            val prefs =
                object : SharedPreferences by f.prefs {
                    var failOnce = true

                    override fun edit(): SharedPreferences.Editor {
                        val next = f.prefs.edit()
                        return object : SharedPreferences.Editor by next {
                            override fun commit(): Boolean {
                                val ok = next.commit()
                                if (!failOnce) return ok
                                failOnce = false
                                return false
                            }
                        }
                    }
                }
            val inbox = SharedContentInbox(f.app, prefs, f.state.appScope)
            ui.runOnIdle {
                assertTrue(f.first.appendToDraft("原稿"))
                assertFalse(inbox.place(pending, f.state, f.first))
                assertEquals("原稿", f.drafts.read(f.first.composerSlot))
                assertTrue(f.drafts.readAttachments(f.first.composerSlot).isEmpty())
                assertEquals(pending, SharedContentLedger.read(f.prefs).batches.single())
                assertTrue(inbox.place(pending, f.state, f.first))
                assertEquals(listOf(file), f.first.draftAttachments)
                assertEquals(1, Regex("附言").findAll(f.first.input).count())
                assertTrue(inbox.batches.isEmpty())
            }
        }
    }

    @Test
    fun aShareStaysUnsentAfterRevocationUntilAReplacementRecipientIsExplicitlyChosen() {
        RoutingSession().use { f ->
            showShare(f)
            f.importText()
            ui.onNodeWithText("加入草稿").assertIsEnabled()
            f.roster = NativeProfileDirectory("dawn", listOf("dawn"))
            runBlocking { f.profiles.refreshDirectory() }
            ui.runOnIdle { f.state.currentKey = f.other.key }
            ui.onNodeWithText("原目标已变化。请重新选择。").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("加入草稿").assertIsNotEnabled()
            ui.runOnIdle { assertTrue(f.first.input.isEmpty() && f.other.input.isEmpty()) }
            ui.onNodeWithText("当前 · 另一个 Bot").performScrollTo().performClick()
            ui.onNodeWithText("加入草稿").assertIsEnabled().performClick()
            ui.runOnIdle {
                assertTrue(f.inbox.batches.isEmpty())
                assertTrue(f.first.input.isEmpty())
                assertEquals("/stop", f.other.input)
                assertEquals("/stop", f.drafts.read(f.other.composerSlot))
                assertTrue(
                    f.other.queue.entries
                        .isEmpty(),
                )
                assertNull(f.other.live)
            }
        }
    }

    @Test
    fun incomingTextCannotBeConsumedTwiceOrReplacedBetweenReviewAndSave() {
        RoutingSession().use { f ->
            f.importText()
            val original = f.inbox.batches.single()
            ui.runOnIdle {
                val prior = f.state.composer
                val slot = f.state.privateDraftSlot("dawn")
                assertNull(
                    f.state.preparePrivateDraft("dawn", slot) {
                        f.inbox.place(original.copy(text = "substitution"), f.state, it)
                    },
                )
                assertSame(prior, f.state.composer)
                assertSame(f.first, f.state.current)
                assertEquals(original, f.inbox.batches.single())
                val target = f.state.preparePrivateDraft("dawn", slot) { f.inbox.place(original, f.state, it) }
                assertEquals("/stop", target?.input)
                assertEquals("/stop", f.drafts.read(slot))
                assertSame(f.first, f.state.current)
                assertFalse(f.inbox.place(original, f.state, f.first))
                assertTrue(f.first.input.isEmpty())
                assertTrue(
                    f.inbox.receive(
                        Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, "repeat"),
                        "one",
                    ),
                )
                assertTrue(f.inbox.batches.isEmpty() && !f.inbox.importing)
            }
        }
    }

    @Test
    fun regrantingTheSamePhysicalSessionDoesNotReactivateAPriorSelection() {
        RoutingSession().use { f ->
            val owner = checkNotNull(f.access.owner("rose"))
            val sid = profileSessionKey("rose", "same")
            val keys = setOf(sid)
            val prior = f.access.captureDirectoryPermission(owner, keys)
            assertTrue(prior())
            f.sprint.markPhysicalSessionDenied(sid)
            assertFalse(prior())
            f.sprint.confirmPhysicalSessionAvailable(sid)
            assertTrue(f.access.captureDirectoryPermission(owner, keys)())
            assertFalse(prior())
        }
    }

    @Test
    fun aPrivateTemplateRequiresAPositiveChoiceEvenWhenTheSameBotIsDefaultAgain() {
        RoutingSession().use { f ->
            val groups = HostedGroups(f.app, UUID.randomUUID().toString()) { error("No group reads expected") }
            try {
                val store = TaskTemplateStore(f.app, "first-account")
                val template = TaskTemplate("personal", "个人计划", "检查下周安排", "rose", null)
                assertTrue(store.save(template))
                assertTrue(store.save(template.copy(id = "room", name = "旧工作组计划", room = "room")))
                assertTrue(store.save(template.copy(id = "session", name = "已撤权会话", session = "session")))
                store.retainProfiles(setOf("dawn"))
                store.retainProfiles(setOf("rose", "dawn"))
                assertTrue(TaskTemplateStore(f.app, "second-account").entries.isEmpty())
                val attempted = mutableListOf<Pair<String, String>>()
                val route =
                    TemplateRouting(
                        source = { { f.access.active } },
                        recipient = { id ->
                            f.access
                                .owner(
                                    id,
                                )?.let { PrivateDraftRecipient(it, groups.attachmentScope(f.state.privateDraftSlot(id)), null) }
                        },
                        place = { recipient, body, _ ->
                            attempted.add(recipient.owner.profile to body)
                            true
                        },
                    )
                ui.setContent {
                    if (f.showing.value) {
                        HermesTheme {
                            TaskTemplateDialog(
                                initialText = null,
                                currentDraft = "",
                                sourceProfile = "rose",
                                sourceRoom = null,
                                sourceSession = null,
                                store = store,
                                profiles = f.profiles,
                                attachments = f.files,
                                canRead = { true },
                                routing = route,
                                onDismiss = { f.showing.value = false },
                            )
                        }
                    }
                }
                ui.onNodeWithText("旧工作组计划").assertDoesNotExist()
                ui.onNodeWithText("已撤权会话").assertDoesNotExist()
                ui.onNodeWithText("个人计划").performScrollTo().performClick()
                ui.onNodeWithText("检查下周安排").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("原 Bot 已解绑。请选择接收草稿的 Bot。").performScrollTo().assertIsDisplayed()
                val confirm = ui.onNodeWithText("生成可编辑草稿")
                confirm.assertIsNotEnabled()
                ui.onNodeWithText("选择目标 Bot").performScrollTo().performClick()
                ui.onNodeWithText("rose").performClick()
                confirm.assertIsEnabled()
                f.roster = NativeProfileDirectory("dawn", listOf("dawn"))
                runBlocking { f.profiles.refreshDirectory() }
                f.roster = NativeProfileDirectory("rose", listOf("rose", "dawn"))
                runBlocking { f.profiles.refreshDirectory() }
                confirm.assertIsNotEnabled()
                ui.runOnIdle { assertTrue(attempted.isEmpty()) }
                ui.onNodeWithText("选择目标 Bot").performScrollTo().performClick()
                ui.onNodeWithText("dawn").performClick()
                confirm.assertIsEnabled().performClick()
                ui.waitUntil(5_000) { !f.showing.value }
                assertEquals(listOf("dawn" to template.body), attempted)
                assertTrue(f.first.input.isEmpty() && f.other.input.isEmpty())
            } finally {
                ui.runOnIdle { f.showing.value = false }
                groups.close()
            }
        }
    }

    @Test
    fun templatePlacementFailureLeavesTheSheetOpenAndRevokedRecipientNeverFallsBack() {
        RoutingSession().use { f ->
            val groups = HostedGroups(f.app, UUID.randomUUID().toString()) { error("No group reads expected") }
            try {
                val store = TaskTemplateStore(f.app.getSharedPreferences("templates", 0))
                val template = TaskTemplate("t", "检查计划", "核对交付时间", "rose", null)
                assertTrue(store.save(template))
                val allowed = mutableStateOf(true)
                val attempted = mutableListOf<String>()
                val route =
                    TemplateRouting(
                        source = { { true } },
                        recipient = { id ->
                            if (id == "rose" && !allowed.value) {
                                null
                            } else {
                                f.access
                                    .owner(
                                        id,
                                    )?.let { PrivateDraftRecipient(it, groups.attachmentScope(f.state.privateDraftSlot(id)), null) }
                            }
                        },
                        place = { recipient, _, _ ->
                            attempted.add(recipient.owner.profile)
                            false
                        },
                    )
                ui.setContent {
                    if (f.showing.value) {
                        HermesTheme {
                            TaskTemplateDialog(
                                initialText = null,
                                currentDraft = "",
                                sourceProfile = "dawn",
                                sourceRoom = null,
                                sourceSession = null,
                                store = store,
                                profiles = f.profiles,
                                attachments = f.files,
                                canRead = { true },
                                routing = route,
                                onDismiss = { f.showing.value = false },
                            )
                        }
                    }
                }
                ui.onNodeWithText("检查计划").performScrollTo().performClick()
                ui.onNodeWithText("新对话草稿 · rose").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("生成可编辑草稿").performClick()
                ui.onNodeWithText("草稿未保存。请检查附件数量和手机存储后重试。").performScrollTo().assertIsDisplayed()
                ui.runOnIdle { allowed.value = false }
                ui.onNodeWithText("选择目标 Bot").performScrollTo().assertIsDisplayed()
                ui.onNodeWithText("生成可编辑草稿").assertIsNotEnabled()
                assertEquals(listOf("rose"), attempted)
                assertSame(f.first, f.state.current)
                assertTrue(f.other.input.isEmpty())
            } finally {
                ui.runOnIdle { f.showing.value = false }
                groups.close()
            }
        }
    }

    @Test
    fun webAnnotationsKeepTheirOriginalCropAndRemainPendingAfterAConversationChange() {
        RoutingSession().use { f ->
            val source = WebPreviewProvenance(f.origin.toString().trimEnd('/'), checkNotNull(f.api.taskAccountKey()), "rose", "same")
            val delivery =
                WebDraftDelivery(
                    source,
                    f.first,
                    f.access,
                    checkNotNull(f.access.locate(f.first)),
                    f.intake,
                    checkNotNull(f.intake.dropOwner(f.first)),
                    f.state,
                )
            val viewport = WebCommentViewport(390f, 844f)
            val page = WebPageContext("https://preview.invalid", "测试页面", viewport, provenance = source)
            val rect = WebCommentRect(0f, 0f, 32f, 32f)
            val crop =
                WebCommentCropMetadata(
                    rect,
                    rect,
                    viewport,
                    32,
                    32,
                    imageBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47),
                )
            val notes = WebCommentSessionStore()
            val scope = delivery.scopeFor(source, "one")
            notes.startDraft(scope, WebCommentDraft(WebCommentPinKind.AREA, rect, rect, crop = crop, pageContext = page, note = "请核对标题"))
            checkNotNull(notes.saveDraft(scope))
            runBlocking(Dispatchers.Main) {
                f.state.currentKey = f.other.key
                assertNull(delivery.accept(notes, scope, page))
                assertTrue(f.other.input.isEmpty() && f.other.draftAttachments.isEmpty())
                assertEquals(1, notes.pinCount(scope))
                f.state.currentKey = f.first.key
                assertNull(delivery.accept(notes, scope, page.copy(provenance = source.copy(botProfile = "dawn"))))
                val applied = checkNotNull(delivery.accept(notes, scope, page))
                assertFalse(applied.autoSent)
                assertEquals(1, f.first.draftAttachments.size)
                assertEquals(0, notes.pinCount(scope))
                assertTrue(f.first.input.contains("请核对标题"))
                assertTrue(
                    f.first.queue.entries
                        .isEmpty(),
                )
                assertNull(delivery.accept(notes, scope, page))
            }
        }
    }

    @Test
    fun sameNamedSessionsResolveAgainstOriginalPhysicalHistoryAndUnbrokenGrant() {
        RoutingSession().use { f ->
            val owner = checkNotNull(f.access.owner("rose"))
            val original = ChatMsg("assistant", listOf(Part.Text("原消息")), serverId = 17)
            f.first.storedSessionId = "archive"
            f.first.messages = listOf(original)
            val history = f.access.paletteHistories().single { it.location.owner.profile == "rose" }
            assertSame(f.first, history.resolve(f.access))
            assertSame(original, history.resolve(f.access)?.locateHistoryMessage(original)?.original)
            val resolved = checkNotNull(resolveInboundSession(owner, "archive", f.state, f.access, true))
            assertSame(f.first, f.access.resolve(resolved.local))
            assertNull(resolveInboundSession(owner, profileSessionKey("rose", "same"), f.state, f.access, true))
            assertNull(resolveInboundSession(owner, "unknown", f.state, f.access, true))
            f.first.storedSessionId = "new-archive"
            assertNull(history.resolve(f.access))
            assertNull(f.access.resolve(resolved.local))
            f.roster = NativeProfileDirectory("dawn", listOf("dawn"))
            runBlocking { f.profiles.refreshDirectory() }
            f.roster = NativeProfileDirectory("rose", listOf("rose", "dawn"))
            runBlocking { f.profiles.refreshDirectory() }
            assertNull(resolveInboundSession(owner, "same", f.state, f.access, true))
            assertSame(f.first, f.state.current)
        }
    }
}
