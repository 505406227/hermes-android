package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.LocalHermesReducedMotion
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** Mount the actual sheets with two different Bots sharing the same session id. No network is available. */
class WorkspaceTaskPreviewDeviceTest {
    @get:Rule val ui = createComposeRule()

    private class Fixture :
        ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext),
        AutoCloseable {
        private val prefix = "workspace-review-" + UUID.randomUUID()
        private val root = File(baseContext.cacheDir, prefix).apply { check(mkdir()) }
        private val names = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = root

        override fun getCacheDir(): File = root

        override fun getNoBackupFilesDir(): File = root

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val key = "$prefix-$name"
            synchronized(names) { names.add(key) }
            return baseContext.getSharedPreferences(key, mode)
        }

        private val base = "https://127.0.0.1/".toHttpUrl()
        private val transport = OkHttpClient.Builder().addInterceptor { error("Unexpected network call") }.build()
        private val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, prefix)
        val api =
            Api(
                base,
                transport,
                HermesNativeAuth(
                    base,
                    transport,
                    object : NativeCredentialStore {
                        override fun read() = credentials

                        override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
                    },
                ),
            )
        private val account = requireNotNull(api.taskAccountKey())
        private var roster = NativeProfileDirectory("rose", listOf("rose", "dawn"))
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                loadDirectory = { roster },
            )
        val state = ChatState().apply { logged = true }
        private val sprint = SprintWorkspaceController(this, api, account, state.appScope, { state.authGeneration }, { state.logged })
        val access = TaskAccess(api, state, profiles, sprint)
        val groups = HostedGroups(this, account) { error("Unexpected group request") }
        val transcripts = SessionTranscriptCache(state.appScope) { _, _ -> error("Preview fetched a session") }
        val markers = MessageReadState(getSharedPreferences("markers", 0), account)
        val nav = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        val first = state.trackSession("same", "rose", fromNativeCreate = true).apply { input = "留在第一个对话" }
        val other = state.trackSession("same", "dawn", fromNativeCreate = true).apply { title = "周报" }

        init {
            state.currentKey = first.key
            runBlocking { profiles.refreshDirectory() }
            nav.selectTab(HomeTab.Activity, "rose")
        }

        fun changeAccess(grant: Boolean) {
            roster = NativeProfileDirectory("rose", if (grant) listOf("rose", "dawn") else listOf("rose"))
            runBlocking { profiles.refreshDirectory() }
        }

        fun checkEditor() {
            assertSame(first, state.current)
            assertEquals("留在第一个对话", first.input)
            assertTrue(first.queue.entries.isEmpty())
            assertTrue(other.queue.entries.isEmpty())
            assertEquals(HomeTab.Activity, nav.tab)
        }

        override fun close() {
            groups.close()
            groups.resultInbox.deactivate()
            profiles.close()
            state.appScope.cancel()
            api.deactivate()
            transport.dispatcher.executorService.shutdown()
            transport.connectionPool.evictAll()
            synchronized(names) { names.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            check(root.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && root.canonicalFile.name == prefix)
            if (root.exists()) check(root.deleteRecursively())
        }
    }

    @Test
    fun viewingARealClarificationLeavesItsMarkerAndOtherDraftAlone() {
        Fixture().use { f ->
            val question = ClarifyQuestion("q", "这份周报发给哪个小组？", listOf("研发", "设计"), false)
            val card = Part.Clarify("request", listOf(question), batch = false)
            val turn = LiveTurn().apply { parts = listOf(card) }
            f.other.live = turn
            val location = requireNotNull(f.access.locate(f.other))
            val source =
                CommandCenterSource(
                    location.owner.server,
                    "本机",
                    "dawn",
                    "另一位伙伴",
                    f.other.sessionId,
                    f.other.displayTitle,
                    requestId = card.requestId,
                    owner = location.owner,
                    location = location,
                    prompt = card,
                )
            val task =
                CommandCenterItem(
                    "item",
                    "key",
                    source,
                    CommandCenterCategory.CLARIFICATION,
                    CommandCenterStage.WAITING_CLARIFICATION,
                    "需要补充信息",
                )
            val selection = TemporaryTaskReview(f.nav.captureOrigin(f.first), task)
            val request = f.other.messageRequests().single()
            var visible by mutableStateOf(true)
            ui.setContent {
                HermesTheme {
                    if (visible) {
                        TemporaryTaskSheet(
                            selection,
                            f.access,
                            f.state.appScope,
                            f.markers,
                            emptyList(),
                            { error("Unexpected file") },
                            allowSessionApproval = false,
                            current = { visible && f.nav.isCurrentOrigin(selection.origin, f.state.current) },
                            onStop = { error("Unexpected stop") },
                            onEnter = { error("Unexpected navigation") },
                            onDismiss = { visible = false },
                        )
                    }
                }
            }
            ui.onNodeWithTag("temporary-task-review").assertIsDisplayed()
            ui.onNodeWithText(question.question, substring = true).performScrollTo().assertIsDisplayed()
            ui.mainClock.advanceTimeBy(800L)
            ui.onNodeWithText("关闭").performScrollTo().performClick()
            ui.onNodeWithTag("temporary-task-review").assertDoesNotExist()
            ui.runOnIdle {
                f.checkEditor()
                assertFalse(f.markers.hasRead(request.key))
                assertSame(card, turn.promptParts.single())
                assertTrue(turn.clarifyDrafts.isEmpty())
                assertTrue(turn.shownDesktopApprovals.isEmpty())
            }
        }
    }

    @Test
    fun activityRowsOpenThePreviewBeforeEnteringAndLinkUnreadDeliveries() {
        Fixture().use { f ->
            val sid = profileSessionKey("dawn", "same")
            val entry = DirectorySession(sid, setOf(sid), "周报", 1L, false, messageCount = 2)
            f.state.directory = SessionDirectory(stored = listOf(entry), activities = mapOf(sid to NativeSessionActivity.Waiting))
            f.other.messages = listOf(ChatMsg("user", listOf(Part.Text("整理本周记录"))))
            val opened = mutableListOf<InboxTarget>()
            val routes = mutableListOf<ParityRoute>()
            var selected by mutableStateOf<WorkspaceTaskPreview?>(null)
            var running by mutableStateOf(emptyList<MessageFeedRow>())
            var unread by mutableStateOf(2)
            var mounted by mutableStateOf(true)
            ui.setContent {
                if (mounted) {
                    HermesTheme {
                        val inbox = rememberInboxItems(f.state, f.groups, { it == "dawn" }, f.access)
                        val latest by rememberUpdatedState(inbox)

                        fun preview(
                            target: InboxTarget,
                            run: MessageFeedRow?,
                        ) {
                            selected =
                                workspaceTaskPreview(
                                    target,
                                    run != null,
                                    f.nav,
                                    f.state,
                                    f.access,
                                    f.groups,
                                    f.transcripts,
                                    f.resources,
                                    current = {
                                        if (run == null) {
                                            latest.findExactTarget(target)?.target?.matches(target) == true
                                        } else {
                                            running.currentActivityRun(run) != null
                                        }
                                    },
                                    enter = { opened.add(it) },
                                )
                        }
                        CompositionLocalProvider(LocalHermesReducedMotion provides true) {
                            WorkspaceDirectory(
                                tab = HomeTab.Activity,
                                instance = "本机",
                                services = f.api.services,
                                profiles = f.profiles,
                                directory = f.state.directory,
                                inbox = inbox,
                                running = running,
                                results = emptyList(),
                                deliveries = unread,
                                artifacts = emptyList(),
                                bots = listOf(SidebarBotFilterOption("dawn", "小绿")),
                                onSearch = {},
                                onOpenModule = { routes.add(it) },
                                onOpenResult = {},
                                onOpenPrompt = { error("Request skipped the preview") },
                                onOpenRun = { error("Run skipped the preview") },
                                onPreviewPrompt = { preview(it.target, null) },
                                onPreviewRun = { row -> preview(requireNotNull(row.activityTarget(f.access)), row) },
                                onOpenSchedule = {},
                                onOpenLibrary = {},
                                onOpenProjects = {},
                                checkingProfiles = false,
                                onRetryDirectory = {},
                                onBack = {},
                            )
                            selected?.let { choice -> WorkspaceTaskPreviewSheet(choice) { selected = null } }
                        }
                    }
                }
            }

            fun clickRow(tag: String) {
                ui.onNodeWithTag("directory-Activity").performScrollToNode(hasTestTag(tag))
                ui.onNodeWithTag(tag).assertIsDisplayed().performClick()
            }
            clickRow("activity-request")
            ui.onNodeWithText("整理本周记录", substring = true).performScrollTo().assertIsDisplayed()
            ui.runOnIdle {
                f.checkEditor()
                assertTrue(opened.isEmpty())
                assertTrue(routes.isEmpty())
            }
            ui.onNodeWithText("关闭").performScrollTo().performClick()
            ui.runOnIdle {
                f.checkEditor()
                assertTrue(opened.isEmpty())
                f.state.directory = f.state.directory.copy(activities = mapOf(sid to NativeSessionActivity.Working))
                running =
                    listOf(
                        MessageFeedRow(
                            SessionSidebarItem(
                                sid,
                                "周报",
                                "运行中",
                                false,
                                1L,
                                { error("Selected chat directly") },
                                directoryEntry = entry,
                                profileName = "dawn",
                            ),
                            MessageSummary("整理中", 1L, 0, MessageStatus.Working),
                            null,
                        ),
                    )
            }
            clickRow("activity-running")
            ui.onNodeWithText("任务进行中").assertIsDisplayed()
            ui.runOnIdle {
                f.checkEditor()
                assertTrue(opened.isEmpty())
            }
            ui.onNodeWithText("进入原对话").performScrollTo().performClick()
            ui.runOnIdle {
                assertEquals(entry, (opened.single() as InboxTarget.Directory).entry)
                running = emptyList()
                f.state.directory = SessionDirectory(stored = emptyList())
            }
            ui.onNodeWithTag("activity-idle").assertDoesNotExist()
            clickRow("activity-deliveries")
            ui.runOnIdle {
                assertEquals(listOf(ParityRoute.RoutinesInbox), routes)
                unread = 0
            }
            ui.onNodeWithTag("activity-deliveries").assertDoesNotExist()
            ui.onNodeWithTag("directory-Activity").performScrollToNode(hasTestTag("activity-idle"))
            ui.onNodeWithTag("activity-idle").assertIsDisplayed()
            ui.runOnIdle { mounted = false }
            ui.waitForIdle()
        }
    }

    @Test
    fun directoryPreviewReadsOnlyTheCorrectLocalHistoryAndDoesNotReviveAfterRevocation() {
        Fixture().use { f ->
            f.first.messages = listOf(ChatMsg("user", listOf(Part.Text("第一个对话的消息"))))
            f.other.messages = listOf(ChatMsg("user", listOf(Part.Text("请整理已有记录"))))
            val sid = profileSessionKey("dawn", "same")
            val entry = DirectorySession(sid, emptySet(), "周报", 0L, false, messageCount = 1)
            f.state.directory = SessionDirectory(stored = listOf(entry), activities = mapOf(sid to NativeSessionActivity.Waiting))
            val target = InboxTarget.Directory(entry, requireNotNull(f.access.owner("dawn")))
            val entered = mutableListOf<InboxTarget>()

            fun preview() =
                requireNotNull(
                    workspaceTaskPreview(target, false, f.nav, f.state, f.access, f.groups, f.transcripts, f.resources, { true }) {
                        entered.add(it)
                    },
                )
            val first = preview()
            var selected by mutableStateOf<WorkspaceTaskPreview?>(first)
            ui.setContent {
                HermesTheme {
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, 2f),
                        LocalHermesReducedMotion provides true,
                    ) {
                        selected?.let { selection -> WorkspaceTaskPreviewSheet(selection) { selected = null } }
                    }
                }
            }
            ui.onNodeWithText("请整理已有记录", substring = true).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("第一个对话的消息", substring = true).assertDoesNotExist()
            ui.runOnIdle {
                f.checkEditor()
                assertTrue(entered.isEmpty())
            }
            val revoked = preview()
            ui.onNodeWithText("进入原对话").performScrollTo().performClick()
            ui.runOnIdle {
                assertEquals(listOf(target), entered)
                assertFalse(first.enter())
                selected = revoked
            }
            ui.onNodeWithText("等待补充信息").assertIsDisplayed()
            f.changeAccess(false)
            ui.onNodeWithText("任务或权限已变化。请重新选择。").assertIsDisplayed()
            f.changeAccess(true)
            ui.onNodeWithText("进入原对话").assertDoesNotExist()
            ui.runOnIdle {
                assertFalse(revoked.enter())
                assertEquals(1, entered.size)
                f.checkEditor()
            }
            ui.onNodeWithText("关闭").performScrollTo().performClick()
            ui.onNodeWithTag("temporary-task-review").assertDoesNotExist()
        }
    }
}
