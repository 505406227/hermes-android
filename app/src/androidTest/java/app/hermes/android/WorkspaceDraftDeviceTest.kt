package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Mount the production Resources, Library, Files and composer destinations together.
 * Only the roster and HTTP replies are synthetic. A request can never leave the interceptor. */
class WorkspaceDraftDeviceTest {
    @get:Rule val ui = createComposeRule()

    private class Sandbox : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        private val prefix = "file-draft-" + UUID.randomUUID()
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
            val isolated = "$prefix-$name"
            synchronized(names) { names.add(isolated) }
            return baseContext.getSharedPreferences(isolated, mode)
        }

        fun finish() {
            synchronized(names) { names.toList() }.forEach { baseContext.deleteSharedPreferences(it) }
            check(root.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile && root.canonicalFile.name == prefix)
            if (root.exists()) check(root.deleteRecursively())
        }
    }

    private val profile = "rose"
    private val sid = "s1"
    private val path = "/work/notes.txt"
    private val prior = "先看证据"
    private val original = "old"
    private val revised = "新的结果"
    private val receipt =
        """{"resolved_path":"$path","files_modified":["$path"],"bytes_written":${original.encodeToByteArray().size}}"""
    private val tool = Part.Tool("call", "write_file", "completed", "", receipt, 1L, false, serverMessageId = 9L)
    private val item =
        requireNotNull(ServerDelivery.from(tool)?.artifact(profile, sid, "原对话", 1L))
            .copy(writeDigest = phoneTextDigest(original))

    private inner class Journey(
        val viaLibrary: Boolean,
    ) : AutoCloseable {
        private val app = Sandbox()
        val drafts = ComposerDraftStore(app.getSharedPreferences("chat", 0))
        private val state =
            ChatState(drafts).apply {
                logged = true
                queueRestoreReady = true
            }
        val target = state.trackSession(sid, profile, fromNativeCreate = true)
        val other = state.trackSession(sid, "dawn", fromNativeCreate = true)
        val writes = AtomicInteger()
        val downloads = AtomicInteger()
        val attempts = AtomicInteger()
        val revealed = AtomicInteger()
        val stats = CopyOnWriteArrayList<String>()
        val active = mutableStateOf(true)

        @Volatile var body = original

        private fun respond(request: Request): Response {
            verifyNativeWriteGuard(request)
            val url = request.url
            check(url.host == "127.0.0.1" && url.queryParameter("profile") == profile)
            check(request.method == if (url.encodedPath == "/api/fs/write-text") "POST" else "GET")
            val response =
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("fixture")
            val length = body.encodeToByteArray().size
            val session = url.queryParameter("session_id")
            val data =
                when (url.encodedPath) {
                    "/api/sessions/$sid/messages/9" -> {
                        check(viaLibrary)
                        val message =
                            JSONObject()
                                .put("id", 9L)
                                .put("role", "tool")
                                .put("tool_name", "write_file")
                                .put("tool_call_id", "call")
                                .put("content", receipt)
                        JSONObject()
                            .put("profile", profile)
                            .put("session_id", sid)
                            .put("message", message)
                            .toString()
                    }
                    "/api/files" -> {
                        check(viaLibrary && url.queryParameter("path") == null)
                        """{"path":"/work","locked_root":"/work","root":"/work","can_change_path":false,"entries":[]}"""
                    }
                    "/api/fs/default-cwd" -> """{"cwd":"/work"}"""
                    "/api/fs/list" -> {
                        check(!viaLibrary && url.queryParameter("path") == "/work")
                        """{"entries":[{"name":"notes.txt","path":"$path","isDirectory":false}]}"""
                    }
                    "/api/fs/stat" -> {
                        check(url.queryParameter("path") == path && (session == sid || !viaLibrary && session == null))
                        stats.add(session ?: "directory")
                        """{"path":"$path","size":$length,"stamp":"${writes.get()}"}"""
                    }
                    "/api/fs/download" -> {
                        check(viaLibrary && session == sid && url.queryParameter("path") == path)
                        downloads.incrementAndGet()
                        return response
                            .header("Content-Disposition", "attachment; filename=\"notes.txt\"")
                            .body(body.toResponseBody("text/plain".toMediaType()))
                            .build()
                    }
                    "/api/fs/read-text" -> {
                        check(url.queryParameter("path") == path && session == if (viaLibrary) sid else null)
                        JSONObject()
                            .put("path", path)
                            .put("text", body)
                            .put("byteSize", length)
                            .put("binary", false)
                            .put("truncated", false)
                            .toString()
                    }
                    "/api/fs/write-text" -> {
                        val buffer = Buffer()
                        requireNotNull(request.body).writeTo(buffer)
                        val posted = JSONObject(buffer.readUtf8())
                        check(viaLibrary && posted.getString("path") == path && posted.getString("session_id") == sid)
                        body = posted.getString("content")
                        writes.incrementAndGet()
                        """{"ok":true,"path":"$path","byteSize":${body.encodeToByteArray().size}}"""
                    }
                    else -> error("Unexpected request ${url.encodedPath}")
                }
            return response.body(data.toResponseBody("application/json".toMediaType())).build()
        }

        private val origin = "https://127.0.0.1/".toHttpUrl()
        private val transport = OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build()
        private val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, UUID.randomUUID().toString())
        private val api =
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
        private val key = requireNotNull(api.taskAccountKey())
        private val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile, "dawn")) },
            )
        private val sprint =
            SprintWorkspaceController(
                app,
                api,
                key,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        private val access = TaskAccess(api, state, profiles, sprint)
        private val controller =
            Wave2WorkspaceController(
                app,
                api,
                sprint,
                key,
                state.appScope,
                { state.authGeneration },
                { state.logged },
                { access.owner(it) != null },
                profiles::avatarGrant,
            )
        private val groups = HostedGroups(app, key, api.nativeGateway::withProfile)
        private val library =
            AccountLibrary(
                controller,
                groups,
                { access.active },
                { access.owner(it) != null },
                sprint::isPhysicalSessionDenied,
                { _, _ -> emptySet() },
            )
        val nav = MobileNavigation(HomePage.Chat, key)
        lateinit var dispatcher: OnBackPressedDispatcher
        lateinit var parity: ParityRootState

        init {
            state.currentKey = target.key
            runBlocking { profiles.refreshDirectory() }
            check(target.appendToDraft(prior))
            check(other.appendToDraft("同号的另一对话"))
            if (viaLibrary) {
                check(controller.libraryIndex.recordDeliveries(listOf(item)))
                controller.refreshLibraryArtifacts()
            }
            nav.selectTab(HomeTab.Resources, profile)
        }

        @Composable
        fun Content() {
            if (!active.value) return
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            val host = rememberParityRootState(app, api, key, nav)
            parity = host
            host.ownerForBot = access::owner
            val current = state.current
            val owner = requireNotNull(access.owner(profile))
            val actions =
                remember(host) {
                    if (viaLibrary) {
                        val proof = host.artifactTracker.recordVerifiedTools(owner.artifactScope(sid), "合成", listOf(tool))
                        check(proof.single().latest.messageId == 9L)
                    }
                    library.actions(fileLink = { host.fileLink(it, access) }) { error("Unexpected jump to source") }
                }

            HermesTheme(darkTheme = viaLibrary) {
                if (nav.workspace == null && nav.page == HomePage.Chat) {
                    BackHandler(enabled = nav.canReturnFromChat(false)) {
                        val priorDetail = nav.libraryReturn
                        nav.backFromChat()
                        if (priorDetail != null) nav.resumeDetail(priorDetail)
                    }
                    ChatComposer(
                        p = LocalPalette.current,
                        session = current,
                        queue = current.queue,
                        actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                        runningInput = RunningInput.Queue,
                        onSend = { error("A draft must not send") },
                        onStop = { error("A draft must not stop an active task") },
                    )
                }
                WorkspaceLayer(nav.workspace, nav::closeWorkspace) { workspace ->
                    when (workspace) {
                        is HermesWorkspace.Directory ->
                            WorkspaceDirectory(
                                tab = workspace.tab,
                                instance = "合成",
                                services = api.services,
                                profiles = profiles,
                                directory = state.directory,
                                inbox = emptyList(),
                                running = emptyList(),
                                results = emptyList(),
                                deliveries = 0,
                                artifacts = library.visible,
                                bots = listOf(SidebarBotFilterOption(profile, "Rose")),
                                onSearch = {},
                                onOpenModule = { check(host.openForBot(it, owner)) },
                                onOpenResult = {},
                                onOpenPrompt = {},
                                onOpenRun = {},
                                onOpenSchedule = {},
                                onOpenLibrary = { nav.showDetail(HermesWorkspace.Library(profile, it?.id)) },
                                onOpenProjects = {},
                                checkingProfiles = false,
                                onRetryDirectory = {},
                                onBack = nav::closeWorkspace,
                            )
                        is HermesWorkspace.Library ->
                            LibraryArtifactsScreen(
                                library.visible,
                                actions,
                                initialArtifactId = workspace.artifactId,
                                onBack = nav::closeWorkspace,
                            )
                        else -> error("Unexpected destination")
                    }
                }
                val page = nav.overlay as? NavigationOverlay.Page
                if (page != null) {
                    val dismiss: () -> Unit = { if (nav.overlay === page) host.activeRoute = null }
                    BoundRoutePage(page, profile, access::owner, false, dismiss) { bound ->
                        val editor = remember(page) { access.locate(current) }
                        val route = page.route as ParityRoute.WorkspaceFiles
                        WorkspaceDialog(onClose = dismiss) {
                            WorkspaceFilesRoute(
                                api,
                                page.owner,
                                current,
                                access,
                                sprint,
                                host.artifactTracker,
                                "Rose",
                                "合成",
                                route.initialPath,
                                page.focus as? RouteFocus.File,
                                remember { WorkspaceFileBack() },
                                onInsertDraft = { text ->
                                    attempts.incrementAndGet()
                                    page.targetsDraft(nav, editor, current, access, bound) &&
                                        nav.appendPreparedDraft(current, state.current, text, { !it.directoryViewOnly }) {
                                            revealed.incrementAndGet()
                                            nav.showLinkedConversation()
                                        }
                                },
                                onBack = dismiss,
                            )
                        }
                    }
                }
            }
        }

        /** Metadata only. The JVM suite streams, opens, edits and reads back the full 8 MiB. */
        fun checkLargeReportRoute() {
            val location = "/work/large.md"
            val result = """{"resolved_path":"$location","files_modified":["$location"],"bytes_written":$MAX_REPORT_SOURCE_BYTES}"""
            val operation = Part.Tool("report", "write_file", "completed", "", result, 1L, false, serverMessageId = 10L)
            val report = requireNotNull(ServerDelivery.from(operation)?.artifact(profile, sid, "原对话", 2L))
            assertTrue(controller.libraryIndex.recordDeliveries(listOf(report)))
            controller.refreshLibraryArtifacts()
            val owner = requireNotNull(access.owner(profile))
            val proof = parity.artifactTracker.recordVerifiedTools(owner.artifactScope(sid), "报告", listOf(operation)).single()
            val actions = library.actions(fileLink = { parity.fileLink(it, access) }) { error("Unexpected jump") }
            assertFalse(actions.downloadable(report))
            assertNull(report.transferContent())
            val command = requireNotNull(actions.editor(report))
            assertTrue(command.retained())
            assertTrue(command.open())
            val route = nav.overlay as NavigationOverlay.Page
            assertEquals(owner, route.owner)
            assertTrue(route.route is ParityRoute.WorkspaceFiles)
            val focus = route.focus as RouteFocus.File
            assertEquals(proof, focus.artifact)
            assertEquals(report, focus.library?.item)
            // Dismiss before the editor is mounted. The metadata cannot establish a content pin.
            nav.overlay = null
            controller.libraryIndex.retainProfiles(setOf("dawn"))
            assertFalse(command.retained())
            assertFalse(command.open())
            assertNull(nav.overlay)
            assertNull(actions.editor(report))

            controller.libraryIndex.verifiedProfiles(setOf("dawn", profile))
            val cached = SessionMessage("assistant", "", serverId = 10L, orderedParts = listOf(operation))
            assertTrue(controller.libraryIndex.indexSessionMessages(profile, sid, "旧缓存", listOf(cached)).isEmpty())
            val source = requireNotNull(controller.libraryIndex.sourceOwner(profile))
            val replacement =
                controller.libraryIndex
                    .indexSessionMessages(
                        profile,
                        sid,
                        "新来源",
                        listOf(cached.withSourceOwner(source, profileSessionKey(profile, sid))),
                    ).single()
            assertFalse(replacement.indexOwner == report.indexOwner)
            assertFalse(actions.matchesReplyOwner(report))
            assertTrue(actions.matchesReplyOwner(replacement))
            assertNull(actions.resolveGenerated(report))
            assertEquals(replacement, actions.resolveGenerated(replacement))
            assertFalse(command.open())
            assertNull(nav.overlay)
        }

        fun assertDraft(text: String) {
            assertSame(target, state.current)
            assertEquals(text, target.input)
            assertEquals(text, drafts.read(target.composerSlot))
            assertEquals("同号的另一对话", other.input)
            assertEquals(other.input, drafts.read(other.composerSlot))
            assertTrue(target.queue.entries.isEmpty())
            assertTrue(other.queue.entries.isEmpty())
        }

        override fun close() {
            ui.runOnIdle { active.value = false }
            ui.waitForIdle()
            groups.close()
            groups.resultInbox.deactivate()
            profiles.close()
            state.appScope.cancel()
            api.deactivate()
            transport.dispatcher.executorService.shutdown()
            transport.connectionPool.evictAll()
            app.finish()
        }
    }

    private fun await(target: SemanticsMatcher) {
        ui.waitUntil(12_000) { ui.onAllNodes(target).fetchSemanticsNodes().isNotEmpty() }
        ui.waitForIdle()
    }

    private fun openDirectoryItem(tag: String) {
        if (tag == "resources-files") {
            val wide = ui.onAllNodes(hasTestTag("directory-tools")).fetchSemanticsNodes().isNotEmpty()
            val list =
                if (wide) {
                    "directory-tools"
                } else {
                    ui.onNodeWithTag("workspace-action-trigger").assertIsDisplayed().performClick()
                    await(hasTestTag("workspace-action-list"))
                    "workspace-action-list"
                }
            ui.onNodeWithTag(list).performScrollToNode(hasTestTag(tag))
            ui
                .onNodeWithTag(tag)
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            return
        }
        ui.onNodeWithTag("directory-Resources").performScrollToNode(hasTestTag(tag))
        ui
            .onNodeWithTag(tag)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
    }

    private fun openEditor(journey: Journey) {
        ui.setContent { journey.Content() }
        if (journey.viaLibrary) {
            openDirectoryItem("resources-library")
            val file = hasText("notes.txt") and hasAnyAncestor(hasTestTag("library-results"))
            await(file)
            ui.onNode(file).performClick()
            await(hasTestTag("library-text-body"))
            ui
                .onNodeWithText("编辑原文件")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
        } else {
            openDirectoryItem("resources-files")
            val file = hasText("notes.txt") and hasAnyAncestor(hasTestTag("workspace-grid"))
            await(file)
            ui.onNode(file).performClick()
        }
        await(hasTestTag("workspace-document"))
        ui.onNodeWithTag("workspace-document").performScrollToNode(hasTestTag("workspace-text"))
        ui.onNodeWithTag("workspace-text").assertTextContains(original)
    }

    private fun addToDraft() {
        val action = hasText("引用到原对话草稿") and hasAnyAncestor(hasTestTag("workspace-document"))
        ui.onNodeWithTag("workspace-document").performScrollToNode(action)
        ui
            .onNode(action)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
    }

    private fun verifyDestination(journey: Journey) {
        await(hasTestTag("composer-text"))
        ui.onNodeWithTag("composer-text").assertIsDisplayed().assertTextContains("@file:$path", substring = true)
        ui.runOnIdle {
            assertNull(journey.nav.overlay)
            assertNull(journey.nav.workspace)
            assertEquals(HomePage.Chat, journey.nav.page)
            assertEquals(1, journey.revealed.get())
            journey.assertDraft("$prior\n\n@file:$path")
            journey.dispatcher.onBackPressed()
        }
        ui.waitForIdle()
        if (journey.viaLibrary) {
            ui.onNodeWithTag("library-results").assertIsDisplayed()
            ui.runOnIdle { journey.dispatcher.onBackPressed() }
            ui.waitForIdle()
        }
        ui.onNodeWithTag("directory-Resources").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(HomeTab.Resources, journey.nav.tab)
            journey.assertDraft("$prior\n\n@file:$path")
        }
    }

    @Test
    fun editFromLibraryRevealsOriginalDraftAndBackReturnsThroughLibrary() {
        Journey(viaLibrary = true).use { journey ->
            openEditor(journey)
            ui.onNodeWithTag("workspace-text").performTextReplacement(revised)
            ui.onNodeWithContentDescription("保存更改").performClick()
            ui.onNode(hasText("保存并核对") and hasAnyAncestor(isDialog())).performScrollTo().performClick()
            ui.waitUntil(12_000) {
                val ref = (journey.nav.overlay as? NavigationOverlay.Page)?.focus as? RouteFocus.File
                ref != null &&
                    journey.parity.artifactTracker
                        .artifactsForSession(ref.artifact.scope)
                        .singleOrNull()
                        ?.latest
                        ?.edited == true
            }
            ui.waitForIdle()
            ui.runOnIdle {
                assertEquals(1, journey.writes.get())
                assertEquals(revised, journey.body)
                assertEquals(1, journey.downloads.get())
                assertTrue(journey.nav.workspace is HermesWorkspace.Library)
                journey.assertDraft(prior)
            }
            ui.onNodeWithTag("workspace-document").performScrollToNode(hasTestTag("workspace-text"))
            ui.onNodeWithTag("workspace-text").assertTextContains(revised)
            addToDraft()
            verifyDestination(journey)
            assertEquals(1, journey.attempts.get())
            assertEquals(1, journey.writes.get())
            assertTrue(journey.stats.isNotEmpty() && journey.stats.all { it == sid })
        }
    }

    @Test
    fun fullReportLimitKeepsTheEditorRouteButCannotBecomeAnAttachmentOrSurviveRevocation() {
        Journey(viaLibrary = true).use { journey ->
            ui.setContent { journey.Content() }
            ui.runOnIdle {
                journey.checkLargeReportRoute()
                assertEquals(0, journey.downloads.get())
                assertEquals(0, journey.writes.get())
                assertEquals(0, journey.attempts.get())
                journey.assertDraft(prior)
            }
        }
    }

    @Test
    fun fileReferenceStaysOnFailureThenOpensTheExistingDraftOnce() {
        Journey(viaLibrary = false).use { journey ->
            openEditor(journey)
            ui.runOnIdle { journey.target.replacement.writing = true }
            addToDraft()
            ui.waitUntil(12_000) { journey.attempts.get() == 1 }
            ui.waitForIdle()
            ui.onNodeWithTag("workspace-document").assertIsDisplayed()
            ui.runOnIdle {
                journey.assertDraft(prior)
                assertEquals(0, journey.revealed.get())
                assertTrue(journey.nav.workspace is HermesWorkspace.Directory)
                assertTrue(journey.nav.overlay is NavigationOverlay.Page)
                journey.target.replacement.writing = false
            }
            addToDraft()
            verifyDestination(journey)
            assertEquals(2, journey.attempts.get())
            assertEquals(0, journey.writes.get())
            assertEquals(0, journey.downloads.get())
            assertTrue(journey.stats.containsAll(listOf("directory", sid)))
            assertFalse(journey.stats.any { it !in listOf("directory", sid) })
        }
    }
}
