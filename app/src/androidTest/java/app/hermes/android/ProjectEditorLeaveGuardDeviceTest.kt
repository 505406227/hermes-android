package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ProjectEditorLeaveGuardDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private class IsolatedContext : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
        private val prefix = "test-project-guard-${UUID.randomUUID()}"
        private val dir = File(baseContext.cacheDir, prefix).apply { check(mkdir()) }
        private val names = mutableSetOf<String>()

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = dir

        override fun getNoBackupFilesDir(): File = dir

        override fun getCacheDir(): File = dir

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
            check(
                dir.canonicalFile.parentFile == baseContext.cacheDir.canonicalFile &&
                    dir.canonicalFile.name == prefix,
            )
            if (dir.exists()) check(dir.deleteRecursively())
        }
    }

    private class ProjectFixture(
        private val rosterNames: List<String> = listOf("alpha"),
        private val onList: (Int, String, WebSocket, JSONObject) -> Unit,
        private val onUpdate: (WebSocket, JSONObject) -> Unit = { ws, req ->
            ws.send(rpcError(req, -32000, "temporary_error"))
        },
    ) : AutoCloseable {
        val app = IsolatedContext()
        val prefs = app.getSharedPreferences("chat", 0)
        val drafts = ComposerDraftStore(prefs)
        val state =
            ChatState(drafts).apply {
                logged = true
                queueRestoreReady = true
            }
        val listCalls = AtomicInteger(0)
        val updateCalls = AtomicInteger(0)
        val server = MockWebServer()
        val transport: OkHttpClient
        val api: Api
        val profiles: BotProfileStore
        val sprint: SprintWorkspaceController
        val access: ProjectSessionAccess
        val scheduleNavigation = ScheduleNavigation()
        val grants: Map<String, Long?>
        val origin: String

        init {
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            transport =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .protocols(listOf(Protocol.HTTP_1_1))
                    .proxy(Proxy.NO_PROXY)
                    .build()
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.requestUrl?.encodedPath.orEmpty()
                        return when {
                            path.endsWith("/api/auth/ws-ticket") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"ticket":"proj_ticket_1","ttl_seconds":60}""")
                            path.endsWith("/api/auth/me") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"authenticated":true,"user_id":"test","provider":"test"}""")
                            path.endsWith("/api/profiles") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        JSONObject()
                                            .put(
                                                "profiles",
                                                JSONArray().apply {
                                                    rosterNames.forEach { put(JSONObject().put("name", it)) }
                                                },
                                            ).toString(),
                                    )
                            path.endsWith("/api/profiles/active") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        JSONObject()
                                            .put("current", rosterNames.first())
                                            .put("active", rosterNames.first())
                                            .toString(),
                                    )
                            path.endsWith("/api/ws") ->
                                MockResponse()
                                    .addHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                                    .withWebSocketUpgrade(
                                        object : WebSocketListener() {
                                            override fun onOpen(
                                                webSocket: WebSocket,
                                                response: Response,
                                            ) {
                                                webSocket.send(
                                                    JSONObject()
                                                        .put("jsonrpc", "2.0")
                                                        .put("method", "event")
                                                        .put(
                                                            "params",
                                                            JSONObject()
                                                                .put("type", "gateway.ready")
                                                                .put(
                                                                    "payload",
                                                                    JSONObject().put("session_authority", true),
                                                                ),
                                                        ).toString(),
                                                )
                                            }

                                            override fun onMessage(
                                                webSocket: WebSocket,
                                                text: String,
                                            ) {
                                                val req = JSONObject(text)
                                                when (req.optString("method")) {
                                                    "profiles.list" ->
                                                        webSocket.send(
                                                            rpcResult(
                                                                req,
                                                                JSONObject().put(
                                                                    "profiles",
                                                                    JSONArray().apply {
                                                                        rosterNames.forEach {
                                                                            put(JSONObject().put("name", it))
                                                                        }
                                                                    },
                                                                ),
                                                            ),
                                                        )
                                                    "projects.list" -> {
                                                        val attempt = listCalls.incrementAndGet()
                                                        val params = req.optJSONObject("params")
                                                        val profile = params?.optString("profile").orEmpty()
                                                        onList(attempt, profile.ifBlank { "alpha" }, webSocket, req)
                                                    }
                                                    "projects.update" -> {
                                                        updateCalls.incrementAndGet()
                                                        onUpdate(webSocket, req)
                                                    }
                                                    "projects.tree" ->
                                                        webSocket.send(
                                                            rpcResult(
                                                                req,
                                                                JSONObject()
                                                                    .put("profile", "alpha")
                                                                    .put("projects", JSONArray()),
                                                            ),
                                                        )
                                                    "projects.project_sessions" ->
                                                        webSocket.send(
                                                            rpcResult(
                                                                req,
                                                                JSONObject()
                                                                    .put("profile", "alpha")
                                                                    .put("project", JSONObject().put("id", "proj-a"))
                                                                    .put("sessions", JSONArray()),
                                                            ),
                                                        )
                                                    else -> webSocket.send(rpcResult(req, JSONObject()))
                                                }
                                            }
                                        },
                                    )
                            else ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"sessions":[]}""")
                        }
                    }
                }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val baseUrl = "https://127.0.0.1:${server.port}/".toHttpUrl()
            origin = baseUrl.toString()
            val credentials = NativeCredentials("synthetic", "fixture", 4_000_000_000L, "test")
            api =
                Api(
                    baseUrl,
                    transport,
                    HermesNativeAuth(
                        baseUrl,
                        transport,
                        object : NativeCredentialStore {
                            override fun read() = credentials

                            override fun write(credentials: NativeCredentials?) = error("Unexpected sign-in")
                        },
                    ),
                )
            profiles =
                BotProfileStore(
                    BotProfileClient { _, _, _ -> error("Unexpected profile request") },
                    loadDirectory = { NativeProfileDirectory(rosterNames.first(), rosterNames) },
                )
            sprint =
                SprintWorkspaceController(
                    app,
                    api,
                    checkNotNull(api.taskAccountKey()),
                    state.appScope,
                    { state.authGeneration },
                    { state.logged },
                )
            access =
                ProjectSessionAccess(
                    gateway = api.nativeGateway,
                    profiles = profiles,
                    sprint = sprint,
                    current = { it in rosterNames },
                    changed = {},
                )
            runBlocking { profiles.refreshDirectory() }
            grants = rosterNames.associateWith { profiles.profileGrant(it) }
        }

        fun owner(profile: String = "alpha"): TaskOwner =
            TaskOwner(
                server = origin,
                account = "test",
                login = state.authGeneration,
                authentication = api.nativeGateway.authenticationGeneration,
                profile = profile,
                grant = requireNotNull(grants[profile]),
                profileEpoch = 0L to 0L,
            )

        override fun close() {
            profiles.close()
            state.appScope.cancel()
            api.deactivate()
            runCatching { server.shutdown() }
            transport.dispatcher.executorService.shutdown()
            app.finish()
        }
    }

    @Test
    fun unsavedEditsGuardBackAndCanContinueOrDiscard() {
        val recordA = sampleRecord(id = "proj-a", name = "Project Alpha")
        var closeCount = 0
        var lastRefresh: Boolean? = null
        lateinit var dispatcher: OnBackPressedDispatcher
        ProjectFixture(
            onList = { _, profile, ws, req ->
                ws.send(rpcResult(req, projectListJson(profile, listOf(recordA))))
            },
        ).use { fixture ->
            val target =
                ProjectEditorTarget(
                    owner = "alpha",
                    grant = requireNotNull(fixture.grants["alpha"]),
                    authentication = fixture.api.nativeGateway.authenticationGeneration,
                    original = recordA,
                )
            ui.setContent {
                dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                HermesTheme {
                    ProjectEditor(
                        target = target,
                        ownerLabel = "Alpha",
                        access = fixture.access,
                        onUnauthorized = {},
                        onClose = { refresh ->
                            closeCount++
                            lastRefresh = refresh
                        },
                        onOpen = {},
                        onShared = { _, _ -> },
                        scheduleNavigation = fixture.scheduleNavigation,
                    )
                }
            }
            ui.runOnIdle { assertTrue(fixture.scheduleNavigation.canLeavePane()) }
            ui.onNodeWithTag("project-name").performTextReplacement("Alpha Draft")
            ui.runOnIdle {
                assertFalse(fixture.scheduleNavigation.canLeavePane())
                dispatcher.onBackPressed()
            }
            ui.onNodeWithText("放弃未保存的项目资料？").assertIsDisplayed()
            ui.onNodeWithText("继续编辑").performClick()
            ui.onAllNodesWithText("放弃未保存的项目资料？").assertCountEquals(0)
            ui.onNodeWithText("Alpha Draft").assertIsDisplayed()
            assertEquals(0, closeCount)

            ui.runOnIdle { dispatcher.onBackPressed() }
            ui.onNodeWithText("放弃未保存的项目资料？").assertIsDisplayed()
            ui.onNodeWithText("放弃更改").performClick()
            ui.runOnIdle {
                assertEquals(1, closeCount)
                assertEquals(false, lastRefresh)
            }
        }
    }

    @Test
    fun inFlightSaveBlocksBackAndDirectedSwitchWithoutCancellingAndPreservesDraftOnFailure() {
        val recordA = sampleRecord(id = "proj-a", name = "Project Alpha")
        val recordB = sampleRecord(id = "proj-b", name = "Project Beta")
        val listingA = ProjectListing(recordA.mobileProject(), count = 0)
        val listingB = ProjectListing(recordB.mobileProject(), count = 0)
        val saveStarted = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        val outcomes = CopyOnWriteArrayList<DirectedProjectOutcome>()
        val directedState = mutableStateOf<DirectedProject?>(null)
        lateinit var dispatcher: OnBackPressedDispatcher

        ProjectFixture(
            onList = { _, _, ws, req ->
                saveStarted.countDown()
                thread(isDaemon = true) {
                    releaseSave.await(5, TimeUnit.SECONDS)
                    ws.send(rpcError(req, -32000, "temporary_error"))
                }
            },
        ).use { fixture ->
            val catalog =
                InboxProjects(fixture.grants, listOf("alpha")).apply {
                    entries = listOf(listingA, listingB)
                }
            ui.setContent {
                dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                HermesTheme {
                    MobileProjectsScreen(
                        gateway = fixture.api.nativeGateway,
                        profiles = fixture.profiles,
                        catalog = catalog,
                        rows = emptyList(),
                        access = fixture.access,
                        onStart = {},
                        onOpen = { _, _ -> },
                        directed = directedState.value,
                        onDirected = { req, outcome ->
                            outcomes += outcome
                            if (directedState.value === req) directedState.value = null
                        },
                        scheduleNavigation = fixture.scheduleNavigation,
                        onUnauthorized = {},
                        onBack = {},
                    )
                }
            }
            ui.onNodeWithText("Project Alpha").performClick()
            ui.onNodeWithContentDescription("项目资料与目录").performClick()
            ui.onNodeWithTag("project-name").performTextReplacement("Alpha Saving")
            ui.onNodeWithText("保存").performClick()
            ui.waitUntil(5_000) { saveStarted.count == 0L }

            ui.runOnIdle {
                assertFalse(fixture.scheduleNavigation.canLeavePane())
                dispatcher.onBackPressed()
                directedState.value = DirectedProject(fixture.owner("alpha"), listingB)
            }
            ui.waitUntil(5_000) { outcomes.isNotEmpty() }
            assertEquals(listOf(DirectedProjectOutcome.BlockedInFlight), outcomes.toList())
            ui.onAllNodesWithText("放弃未保存的项目资料？").assertCountEquals(0)
            ui.onNodeWithText("Alpha Saving").assertIsDisplayed()

            releaseSave.countDown()
            ui.waitUntil(5_000) {
                ui.onAllNodesWithText("暂时无法保存，请稍后重试。").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("暂时无法保存，请稍后重试。").assertIsDisplayed()
            ui.onNodeWithText("Alpha Saving").assertIsDisplayed()
            ui.onNodeWithText("保存").assertIsEnabled()
            ui.runOnIdle { assertFalse(fixture.scheduleNavigation.canLeavePane()) }
        }
    }

    @Test
    fun unconfirmedSaveBlocksDirectedSwitchAndPreservesRecheckAction() {
        val recordA = sampleRecord(id = "proj-a", name = "Project Alpha")
        val recordB = sampleRecord(id = "proj-b", name = "Project Beta")
        val listingA = ProjectListing(recordA.mobileProject(), count = 0)
        val listingB = ProjectListing(recordB.mobileProject(), count = 0)
        val outcomes = CopyOnWriteArrayList<DirectedProjectOutcome>()
        val directedState = mutableStateOf<DirectedProject?>(null)

        ProjectFixture(
            onList = { _, profile, ws, req ->
                ws.send(rpcResult(req, projectListJson(profile, listOf(recordA, recordB))))
            },
            onUpdate = { ws, req ->
                ws.send(rpcError(req, -32000, "unconfirmed_write"))
            },
        ).use { fixture ->
            val catalog =
                InboxProjects(fixture.grants, listOf("alpha")).apply {
                    entries = listOf(listingA, listingB)
                }
            ui.setContent {
                HermesTheme {
                    MobileProjectsScreen(
                        gateway = fixture.api.nativeGateway,
                        profiles = fixture.profiles,
                        catalog = catalog,
                        rows = emptyList(),
                        access = fixture.access,
                        onStart = {},
                        onOpen = { _, _ -> },
                        directed = directedState.value,
                        onDirected = { req, outcome ->
                            outcomes += outcome
                            if (directedState.value === req) directedState.value = null
                        },
                        scheduleNavigation = fixture.scheduleNavigation,
                        onUnauthorized = {},
                        onBack = {},
                    )
                }
            }
            ui.onNodeWithText("Project Alpha").performClick()
            ui.onNodeWithContentDescription("项目资料与目录").performClick()
            ui.onNodeWithTag("project-name").performTextReplacement("Alpha Uncertain")
            ui.onNodeWithText("保存").performClick()
            ui.waitUntil(5_000) {
                ui.onAllNodesWithText("重新核对").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("重新核对").assertIsDisplayed()

            ui.runOnIdle {
                assertFalse(fixture.scheduleNavigation.canLeavePane())
                directedState.value = DirectedProject(fixture.owner("alpha"), listingB)
            }
            ui.waitUntil(5_000) { outcomes.isNotEmpty() }
            assertEquals(listOf(DirectedProjectOutcome.BlockedPending), outcomes.toList())
            ui.onNodeWithText("重新核对").assertIsDisplayed()
            ui.onNodeWithText("Alpha Uncertain").assertIsDisplayed()
        }
    }

    @Test
    fun directedProjectClearsChooserOrganizerAndRevalidatesSameOwnerBeforeRefresh() {
        val recordA = sampleRecord(id = "proj-a", name = "Project Alpha")
        val changedA = sampleRecord(id = "proj-a", name = "Project Alpha", description = "changed-on-server")
        val recordB = sampleRecord(id = "proj-b", name = "Project Beta")
        val listingA = ProjectListing(recordA.mobileProject(), count = 0)
        val listingB = ProjectListing(recordB.mobileProject(), count = 0)
        val outcomes = CopyOnWriteArrayList<DirectedProjectOutcome>()
        val directedState = mutableStateOf<DirectedProject?>(null)

        ProjectFixture(
            rosterNames = listOf("alpha", "beta"),
            onList = { _, profile, ws, req ->
                ws.send(rpcResult(req, projectListJson(profile, listOf(changedA, recordB))))
            },
        ).use { fixture ->
            val catalog =
                InboxProjects(fixture.grants, listOf("alpha", "beta")).apply {
                    entries = listOf(listingA, listingB)
                }
            ui.setContent {
                HermesTheme {
                    MobileProjectsScreen(
                        gateway = fixture.api.nativeGateway,
                        profiles = fixture.profiles,
                        catalog = catalog,
                        rows = emptyList(),
                        access = fixture.access,
                        onStart = {},
                        onOpen = { _, _ -> },
                        directed = directedState.value,
                        onDirected = { req, outcome ->
                            outcomes += outcome
                            if (directedState.value === req) directedState.value = null
                        },
                        scheduleNavigation = fixture.scheduleNavigation,
                        onUnauthorized = {},
                        onBack = {},
                    )
                }
            }
            // Clear choosingOwner on directed B.
            ui.onNodeWithContentDescription("新建项目").performClick()
            ui.onNodeWithText("选择项目所属 Bot").assertIsDisplayed()
            ui.runOnIdle { directedState.value = DirectedProject(fixture.owner("alpha"), listingB) }
            ui.onNodeWithText("Project Beta").assertIsDisplayed()
            ui.onAllNodesWithText("选择项目所属 Bot").assertCountEquals(0)
            assertEquals(listOf(DirectedProjectOutcome.Accepted), outcomes.toList())

            // Clear idle ProjectOrganizer on directed A.
            ui.onNodeWithText("整理会话").performClick()
            ui.onNodeWithText("选择同一 Bot 的私聊").assertIsDisplayed()
            ui.runOnIdle { directedState.value = DirectedProject(fixture.owner("alpha"), listingA) }
            ui.onNodeWithText("Project Alpha").assertIsDisplayed()
            ui.onAllNodesWithText("选择同一 Bot 的私聊").assertCountEquals(0)
            assertEquals(DirectedProjectOutcome.Accepted, outcomes.last())

            // Dirty A with needsRefresh: re-validate same-owner B before closeEditor clears owner entries.
            ui.onNodeWithContentDescription("项目资料与目录").performClick()
            ui.onNodeWithTag("project-name").performTextReplacement("Alpha Conflict Draft")
            ui.onNodeWithText("保存").performClick()
            ui.waitUntil(5_000) {
                ui.onAllNodesWithText("项目已变化，请返回列表重新选择。").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("项目已变化，请返回列表重新选择。").assertIsDisplayed()
            val revisionBefore = catalog.revision
            ui.runOnIdle { directedState.value = DirectedProject(fixture.owner("alpha"), listingB) }
            ui.onNodeWithText("放弃未保存的项目资料？").assertIsDisplayed()
            ui.onNodeWithText("放弃更改").performClick()
            ui.runOnIdle {
                assertEquals(DirectedProjectOutcome.Accepted, outcomes.last())
                assertEquals(revisionBefore + 1, catalog.revision)
                catalog.entries = listOf(listingA, listingB)
                catalog.loading = false
            }
            ui.onNodeWithText("Project Beta").assertIsDisplayed()
            ui.onAllNodesWithText("项目资料").assertCountEquals(0)
        }
    }

    @Test
    fun directedProjectBecomingStaleDuringDiscardDialogDoesNotJumpToB() {
        val recordA = sampleRecord(id = "proj-a", name = "Project Alpha")
        val recordB = sampleRecord(id = "proj-b", name = "Project Beta")
        val listingA = ProjectListing(recordA.mobileProject(), count = 0)
        val listingB = ProjectListing(recordB.mobileProject(), count = 0)
        val outcomes = CopyOnWriteArrayList<DirectedProjectOutcome>()
        val directedState = mutableStateOf<DirectedProject?>(null)

        ProjectFixture(
            onList = { _, profile, ws, req ->
                ws.send(rpcResult(req, projectListJson(profile, listOf(recordA, recordB))))
            },
        ).use { fixture ->
            val catalog =
                InboxProjects(fixture.grants, listOf("alpha")).apply {
                    entries = listOf(listingA, listingB)
                }
            lateinit var backDispatcher: OnBackPressedDispatcher
            ui.setContent {
                backDispatcher = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                HermesTheme {
                    MobileProjectsScreen(
                        gateway = fixture.api.nativeGateway,
                        profiles = fixture.profiles,
                        catalog = catalog,
                        rows = emptyList(),
                        access = fixture.access,
                        onStart = {},
                        onOpen = { _, _ -> },
                        directed = directedState.value,
                        onDirected = { req, outcome ->
                            outcomes += outcome
                            if (directedState.value === req) directedState.value = null
                        },
                        scheduleNavigation = fixture.scheduleNavigation,
                        onUnauthorized = {},
                        onBack = {},
                    )
                }
            }
            ui.onNodeWithText("Project Alpha").performClick()
            ui.onNodeWithContentDescription("项目资料与目录").performClick()
            ui.onNodeWithTag("project-name").performTextReplacement("Alpha Dirty")
            ui.runOnIdle { directedState.value = DirectedProject(fixture.owner("alpha"), listingB) }
            ui.onNodeWithText("放弃未保存的项目资料？").assertIsDisplayed()

            ui.runOnIdle { catalog.entries = listOf(listingA) }
            ui.onNodeWithText("放弃更改").performClick()
            ui.runOnIdle { assertEquals(listOf(DirectedProjectOutcome.Stale), outcomes.toList()) }
            ui.onAllNodesWithText("Project Beta").assertCountEquals(0)
            // Editor stays open with draft A preserved; normal Back discard still closes cleanly.
            ui.onNodeWithTag("project-name").assertIsDisplayed()
            ui.onNodeWithText("Alpha Dirty").assertIsDisplayed()
            ui.runOnIdle { backDispatcher.onBackPressed() }
            ui.onNodeWithText("放弃未保存的项目资料？").assertIsDisplayed()
            ui.onNodeWithText("放弃更改").performClick()
            ui.onNodeWithText("Project Alpha").assertIsDisplayed()
        }
    }

    @Test
    fun staleDirectedCWhileDiscardOpenDismissesDialogAndPreservesDraftA() {
        val recordA = sampleRecord(id = "proj-a", name = "Project Alpha")
        val recordB = sampleRecord(id = "proj-b", name = "Project Beta")
        val recordC = sampleRecord(id = "proj-c", name = "Project Gamma")
        val listingA = ProjectListing(recordA.mobileProject(), count = 0)
        val listingB = ProjectListing(recordB.mobileProject(), count = 0)
        val listingC = ProjectListing(recordC.mobileProject(), count = 0)
        val outcomes = CopyOnWriteArrayList<DirectedProjectOutcome>()
        val directedState = mutableStateOf<DirectedProject?>(null)

        ProjectFixture(
            onList = { _, profile, ws, req ->
                ws.send(rpcResult(req, projectListJson(profile, listOf(recordA, recordB))))
            },
        ).use { fixture ->
            val catalog =
                InboxProjects(fixture.grants, listOf("alpha")).apply {
                    entries = listOf(listingA, listingB)
                }
            ui.setContent {
                HermesTheme {
                    MobileProjectsScreen(
                        gateway = fixture.api.nativeGateway,
                        profiles = fixture.profiles,
                        catalog = catalog,
                        rows = emptyList(),
                        access = fixture.access,
                        onStart = {},
                        onOpen = { _, _ -> },
                        directed = directedState.value,
                        onDirected = { req, outcome ->
                            outcomes += outcome
                            if (directedState.value === req) directedState.value = null
                        },
                        scheduleNavigation = fixture.scheduleNavigation,
                        onUnauthorized = {},
                        onBack = {},
                    )
                }
            }
            ui.onNodeWithText("Project Alpha").performClick()
            ui.onNodeWithContentDescription("项目资料与目录").performClick()
            ui.onNodeWithTag("project-name").performTextReplacement("Alpha Unsaved")
            ui.runOnIdle { directedState.value = DirectedProject(fixture.owner("alpha"), listingB) }
            ui.onNodeWithText("放弃未保存的项目资料？").assertIsDisplayed()

            // Stale directed C arrives while B's discard dialog is open: B is dismissed, C is stale, dialog closes.
            ui.runOnIdle { directedState.value = DirectedProject(fixture.owner("alpha"), listingC) }
            ui.runOnIdle {
                assertEquals(
                    listOf(DirectedProjectOutcome.Dismissed, DirectedProjectOutcome.Stale),
                    outcomes.toList(),
                )
            }
            ui.onAllNodesWithText("放弃未保存的项目资料？").assertCountEquals(0)
            ui.onAllNodesWithText("Project Beta").assertCountEquals(0)
            ui.onNodeWithTag("project-name").assertIsDisplayed()
            ui.onNodeWithText("Alpha Unsaved").assertIsDisplayed()
        }
    }

    @Test
    fun searchOriginUiFlowPreservesChatRoundTripAndDropsStalePaletteOrigin() {
        val app = IsolatedContext()
        val prefs = app.getSharedPreferences("search-origin", 0)
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                authGeneration = 7
            }
        val navigation = MobileNavigation(HomePage.Messages, "acct-1", generation = 7)
        val localSearch = LocalSessionSearch.forTesting()
        var paletteResumes = 0
        var tabLeaveAllowed = false
        lateinit var searchState: RootSearchNavigationState
        try {
            ui.setContent {
                searchState = rememberRootSearchNavigationState(state, navigation, localSearch)
                BackHandler(enabled = navigation.page == HomePage.Search) {
                    val prior = searchState.takeHistorySearchOrigin(navigation)
                    if (prior != null && prior.host === navigation) {
                        navigation.page = prior.page
                        navigation.workspace = prior.workspace
                        navigation.managementPage.value = prior.managementPage
                        paletteResumes++
                    } else {
                        navigation.page = HomePage.Messages
                    }
                }
                HermesTheme {
                    Column {
                        Text("page:${navigation.page.name}")
                        Button(onClick = {
                            searchState.openHistorySearch(
                                query = "q",
                                sessionQuery = null,
                                navigation = navigation,
                                current = state.current,
                                canLeave = true,
                            )
                        }) { Text("PaletteSearch") }
                        Button(onClick = {
                            if (tabLeaveAllowed) {
                                searchState.clearHistorySearchOrigin()
                                navigation.selectTab(HomeTab.Conversations, "alpha")
                            }
                        }) { Text("SwitchTab") }
                        Button(onClick = { navigation.chat() }) { Text("OpenChat") }
                        Button(onClick = { navigation.backFromChat() }) { Text("BackFromChat") }
                        Button(onClick = { searchState.openOrdinarySearch(navigation) }) { Text("OrdinarySearch") }
                        Button(onClick = {
                            val prior = searchState.takeHistorySearchOrigin(navigation)
                            if (prior != null && prior.host === navigation) {
                                navigation.page = prior.page
                                navigation.workspace = prior.workspace
                                navigation.managementPage.value = prior.managementPage
                                paletteResumes++
                            } else {
                                navigation.page = HomePage.Messages
                            }
                        }) { Text("SearchBack") }
                    }
                }
            }

            // (a) Blocked tab switch keeps origin intact.
            ui.onNodeWithText("PaletteSearch").performClick()
            ui.onNodeWithText("page:Search").assertIsDisplayed()
            ui.onNodeWithText("SwitchTab").performClick()
            ui.runOnIdle { assertEquals(HomePage.Messages, searchState.historySearchOrigin?.page) }

            // (b) Search -> chat -> back to search preserves origin for one restore.
            ui.onNodeWithText("OpenChat").performClick()
            ui.onNodeWithText("page:Chat").assertIsDisplayed()
            ui.onNodeWithText("BackFromChat").performClick()
            ui.onNodeWithText("page:Search").assertIsDisplayed()
            ui.onNodeWithText("SearchBack").performClick()
            ui.onNodeWithText("page:Messages").assertIsDisplayed()
            assertEquals(1, paletteResumes)
            ui.runOnIdle { assertNull(searchState.historySearchOrigin) }

            // (c) Palette -> search -> accepted tab switch -> ordinary search -> Back never reopens palette.
            ui.onNodeWithText("PaletteSearch").performClick()
            tabLeaveAllowed = true
            ui.onNodeWithText("SwitchTab").performClick()
            ui.onNodeWithText("OrdinarySearch").performClick()
            ui.onNodeWithText("page:Search").assertIsDisplayed()
            ui.onNodeWithText("SearchBack").performClick()
            ui.onNodeWithText("page:Messages").assertIsDisplayed()
            assertEquals(1, paletteResumes)
            ui.runOnIdle { assertSame(HomePage.Messages, navigation.page) }
        } finally {
            state.appScope.cancel()
            app.finish()
        }
    }

    private companion object {
        fun sampleRecord(
            id: String,
            name: String,
            description: String = "",
        ): ProjectRecord =
            ProjectRecord(
                profile = "alpha",
                id = id,
                slug = id,
                createdAt = 1_700_000_000L,
                fields = ProjectFields(name = name, description = description),
                archived = false,
                folders = emptyList(),
            )

        fun projectJson(record: ProjectRecord): JSONObject =
            JSONObject()
                .put("id", record.id)
                .put("slug", record.slug)
                .put("created_at", record.createdAt)
                .put("name", record.fields.name)
                .put("description", record.fields.description)
                .put("icon", record.fields.icon)
                .put("color", record.fields.color)
                .put("archived", record.archived)
                .put("folders", JSONArray())
                .put("primary_path", "")

        fun projectListJson(
            profile: String,
            records: List<ProjectRecord>,
        ): JSONObject =
            JSONObject()
                .put("profile", profile)
                .put("has_more", false)
                .put(
                    "projects",
                    JSONArray().apply {
                        records.forEach { put(projectJson(it)) }
                    },
                )

        fun rpcResult(
            req: JSONObject,
            result: JSONObject,
        ): String =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", req.get("id"))
                .put("result", result)
                .toString()

        fun rpcError(
            req: JSONObject,
            code: Int,
            message: String,
        ): String =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", req.get("id"))
                .put("error", JSONObject().put("code", code).put("message", message))
                .toString()
    }
}
