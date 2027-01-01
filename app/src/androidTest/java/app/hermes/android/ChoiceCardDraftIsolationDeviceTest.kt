package app.hermes.android

import android.content.Context
import android.os.SystemClock
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.MutableState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real [MainActivity] API 34+ device test covering `mo-choices` card isolation (#1837, #1838):
 * - Registers a synthetic in-memory [DashboardAccount] into [DashboardSessions] backed by a TLS
 *   loopback [MockWebServer] that records every HTTP request and WebSocket JSON-RPC frame.
 * - Scenario 1: direct `"北京"` click with identical composer draft `"北京"`, imported attachment,
 *   and same-session [DraftReply]; verifies `-32602` refusal clears back to retryable (no `"✓"`
 *   or `"?"`), retry sends 1 accepted `prompt.submit` with 0 upload/reply/attachment metadata, and
 *   bot switch + real `ActivityScenario.recreate()` preserves draft, attachment bytes, and reply.
 * - Scenario 2: held non-empty unpaused queue with prefix-colliding draft `"北京下周出发"`,
 *   imported attachment, and [DraftReply]; tapping `"北京"` enqueues an isolated `separateDraft`
 *   item without swallowing the prefix, and releasing `holdQueue` lets real `Root` dispatch FIFO
 *   in exact order with 0 upload/reply/attachment metadata and intact draft.
 */
class ChoiceCardDraftIsolationDeviceTest {
    @get:Rule val ui = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val epoch = "0123456789abcdef0123456789abcdef"
    private val choiceMarkdown = "请选择出发城市：\n```mo-choices\ntitle=出发城市\n- 北京\n- 上海\n```"
    private val uploadRpcMethods =
        setOf("file.attach", "pdf.attach", "image.attach_bytes", "media.attach_bytes")

    private fun hasRole(role: Role): SemanticsMatcher = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun choiceOptionMatcher(option: String): SemanticsMatcher =
        hasRole(Role.Button) and
            hasText(option) and
            SemanticsMatcher("choiceOnClickLabel($option)") { node ->
                node.config.getOrNull(SemanticsActions.OnClick)?.label == "选择：$option"
            }

    private inline fun waitUntilCondition(
        timeoutMillis: Long = 10_000L,
        stage: String = "condition",
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMillis
        var lastClockError: String? = null
        while (true) {
            try {
                ui.mainClock.advanceTimeBy(50L)
            } catch (e: IllegalStateException) {
                // No Compose root attached yet before first frame; retain error for timeout diagnostics.
                lastClockError = "${e.javaClass.simpleName}: ${e.message}"
            }
            if (condition()) return
            if (SystemClock.uptimeMillis() >= deadline) {
                val suffix = lastClockError?.let { " (lastClockError=$it)" }.orEmpty()
                throw AssertionError("Timed out after ${timeoutMillis}ms waiting for $stage$suffix")
            }
            Thread.sleep(25L)
        }
    }

    private fun dismissSoftKeyboard(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            activity.currentFocus?.clearFocus()
            activity.window.insetsController?.hide(WindowInsets.Type.ime())
            activity
                .getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(activity.window.decorView.windowToken, 0)
        }
    }

    private fun MainActivity.workspaceState(): ChatState? {
        val workspace =
            MainActivity::class.java
                .getDeclaredField("workspace")
                .apply { isAccessible = true }
                .get(this) ?: return null
        return workspace.javaClass
            .getDeclaredField("state")
            .apply { isAccessible = true }
            .get(workspace) as ChatState
    }

    private fun persistWorkspaceSync(
        storage: AccountStorageScope,
        state: ChatState,
    ): Boolean =
        WorkspacePersistenceCoordinator(
            prefs = storage.chatPreferences(context),
            accountKey = storage.key,
            isLogged = { state.logged },
            isRestored = { state.restored },
            currentSession = { state.current },
            composerSession = { state.composer },
            sessionOrder = { state.order },
            sessions = { state.sessions },
            saveReadingPosition = {},
            returningCheckpoints = state.returnedDrafts::returningCheckpoints,
            commitReturnedDraftsIfWaiting = { null },
        ).persist(sync = true)

    private fun attachmentBody(sid: String): String = (1..20).joinToString("\n") { "$sid 附件段落 $it" }

    private class SyntheticMainServer(
        val sessionId: String,
        val epoch: String,
        val choiceMarkdown: String,
        val rejectFirstSubmit: Boolean,
        val emitCompleteOnAccept: Boolean,
        private val uploadRpcMethods: Set<String>,
        initialWorkingActivity: Boolean = false,
        private val historyRows: List<Pair<Long, String>> = listOf(11L to choiceMarkdown),
    ) : AutoCloseable {
        val frames = CopyOnWriteArrayList<JSONObject>()
        val httpPaths = CopyOnWriteArrayList<String>()
        val submitCount = AtomicInteger(0)
        val acceptedSubmitCount = AtomicInteger(0)
        val uploadCount = AtomicInteger(0)

        @Volatile var accountIdentity: NativeAccountIdentity? = null
        private val reportWorkingUntilResume = AtomicBoolean(initialWorkingActivity)
        private val nowSec = System.currentTimeMillis() / 1000.0
        private val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        private val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        private val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val client: OkHttpClient =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        val server = MockWebServer()
        val origin: HttpUrl

        init {
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(404)
                        val path = url.encodedPath
                        httpPaths.add(path)
                        if (path.contains("/upload") || path.contains("/attachment")) {
                            uploadCount.incrementAndGet()
                        }
                        val sessionRowJson = {
                            JSONObject()
                                .put("id", sessionId)
                                .put("session_id", sessionId)
                                .put("stored_session_id", sessionId)
                                .put("title", "选择出发城市")
                                .put("profile", "default")
                                .put("source", "gateway")
                                .put("message_count", historyRows.size)
                                .put("started_at", nowSec - 60.0)
                                .put("last_active", nowSec)
                                .put("last_active_at", nowSec)
                                .put("running", reportWorkingUntilResume.get())
                                .put("archived", false)
                                .put("hidden", false)
                                .put("pinned", false)
                        }
                        return when {
                            path.endsWith("/api/auth/me") -> {
                                val owner = accountIdentity
                                if (owner == null) {
                                    MockResponse().setResponseCode(404)
                                } else {
                                    MockResponse()
                                        .setResponseCode(200)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody(
                                            JSONObject()
                                                .put("authenticated", true)
                                                .put("user_id", owner.userId)
                                                .put("provider", owner.provider)
                                                .toString(),
                                        )
                                }
                            }
                            path.endsWith("/api/profiles/active") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"current":"default","active":"default"}""")
                            path.endsWith("/api/profiles") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"profiles":[{"name":"default"},{"name":"other"}]}""")
                            path.endsWith("/api/auth/ws-ticket") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"ticket":"synth_ticket_1","ttl_seconds":60}""")
                            path.endsWith("/messages") && path.contains(sessionId) -> {
                                val profile = url.queryParameter("profile").orEmpty().ifBlank { "default" }
                                val limit = url.queryParameter("limit")?.toIntOrNull() ?: 50
                                val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
                                val messages = JSONArray()
                                historyRows.forEachIndexed { idx, (msgId, body) ->
                                    messages.put(
                                        JSONObject()
                                            .put("id", msgId)
                                            .put("role", "assistant")
                                            .put("content", body)
                                            .put("timestamp", nowSec - 30.0 + idx),
                                    )
                                }
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        JSONObject()
                                            .put("profile", profile)
                                            .put("session_id", sessionId)
                                            .put(
                                                "pagination",
                                                JSONObject()
                                                    .put("order", "latest")
                                                    .put("limit", limit)
                                                    .put("offset", offset)
                                                    .put("returned", messages.length())
                                                    .put("has_more", false),
                                            ).put("messages", messages)
                                            .toString(),
                                    )
                            }
                            path.endsWith("/api/sessions/$sessionId") ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(sessionRowJson().toString())
                            path.endsWith("/api/profiles/sessions") -> {
                                val profile = url.queryParameter("profile").orEmpty()
                                val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
                                val limit = url.queryParameter("limit")?.toIntOrNull() ?: PROFILE_HISTORY_LIMIT
                                val includeRow = profile.isBlank() || profile == "all" || profile == "default"
                                val rows = JSONArray()
                                if (offset == 0 && includeRow) rows.put(sessionRowJson())
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        JSONObject()
                                            .put("sessions", rows)
                                            .put("profile_totals", JSONObject().put("default", 1).put("other", 0))
                                            .put("errors", JSONArray())
                                            .put("total", if (includeRow) 1 else 0)
                                            .put("offset", offset)
                                            .put("limit", limit)
                                            .toString(),
                                    )
                            }
                            path.endsWith("/api/sessions") -> {
                                val profile = url.queryParameter("profile").orEmpty()
                                val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
                                val limit = url.queryParameter("limit")?.toIntOrNull() ?: DIRECTORY_LIMIT
                                val includeRow = profile.isBlank() || profile == "default"
                                val rows = JSONArray()
                                if (offset == 0 && includeRow) rows.put(sessionRowJson())
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody(
                                        JSONObject()
                                            .put("sessions", rows)
                                            .put("total", if (includeRow) 1 else 0)
                                            .put("offset", offset)
                                            .put("limit", limit)
                                            .toString(),
                                    )
                            }
                            path.endsWith("/api/ws") -> wsMockResponse()
                            else ->
                                MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"sessions":[],"profiles":[{"name":"default"},{"name":"other"}]}""")
                        }
                    }
                }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
        }

        private fun wsMockResponse(): MockResponse =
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
                                            .put("payload", JSONObject().put("session_authority", true)),
                                    ).toString(),
                            )
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val req = JSONObject(text)
                            val method = req.getString("method")
                            frames.add(req)
                            if (method in uploadRpcMethods ||
                                method.contains("upload") ||
                                method.contains("attachment")
                            ) {
                                uploadCount.incrementAndGet()
                            }
                            when (method) {
                                "profiles.list" ->
                                    webSocket.send(
                                        ackJson(
                                            req,
                                            JSONObject().put(
                                                "profiles",
                                                JSONArray()
                                                    .put(JSONObject().put("name", "default"))
                                                    .put(JSONObject().put("name", "other")),
                                            ),
                                        ),
                                    )
                                "session.active_list" -> {
                                    val activeRows = JSONArray()
                                    if (reportWorkingUntilResume.get()) {
                                        activeRows.put(
                                            JSONObject()
                                                .put("id", sessionId)
                                                .put("status", "working"),
                                        )
                                    }
                                    webSocket.send(ackJson(req, JSONObject().put("sessions", activeRows)))
                                }
                                "session.list" ->
                                    webSocket.send(ackJson(req, JSONObject().put("sessions", JSONArray())))
                                "session.resume" -> {
                                    reportWorkingUntilResume.set(false)
                                    webSocket.send(
                                        ackJson(
                                            req,
                                            JSONObject()
                                                .put("session_id", sessionId)
                                                .put("stored_session_id", sessionId)
                                                .put("replay_epoch", epoch)
                                                .put("last_sequence", 0L)
                                                .put("subscription_id", "sub-$sessionId")
                                                .put("running", false)
                                                .put("pending", JSONArray())
                                                .put("authority_epoch", 1L)
                                                .put("execution_generation", 1L)
                                                .put("queue_held", false),
                                        ),
                                    )
                                }
                                "session.detach" ->
                                    webSocket.send(ackJson(req, JSONObject().put("detached", true)))
                                "config.set" -> webSocket.send(ackJson(req, JSONObject()))
                                "prompt.submit" -> {
                                    val attempt = submitCount.incrementAndGet()
                                    if (rejectFirstSubmit && attempt == 1) {
                                        webSocket.send(errorJson(req, -32602, "invalid_params"))
                                    } else {
                                        val adm = "adm-choice-$attempt"
                                        acceptedSubmitCount.incrementAndGet()
                                        webSocket.send(
                                            ackJson(
                                                req,
                                                JSONObject()
                                                    .put("status", "accepted")
                                                    .put("admission_id", adm)
                                                    .put("execution_generation", attempt.toLong())
                                                    .put("replay_epoch", epoch)
                                                    .put("ref", JSONObject().put("session_id", sessionId)),
                                            ),
                                        )
                                        if (emitCompleteOnAccept) {
                                            webSocket.send(
                                                JSONObject()
                                                    .put("jsonrpc", "2.0")
                                                    .put("method", "event")
                                                    .put(
                                                        "params",
                                                        JSONObject()
                                                            .put("type", "message.complete")
                                                            .put("session_id", sessionId)
                                                            .put("seq", attempt.toLong())
                                                            .put("replay_epoch", epoch)
                                                            .put("admission_id", adm)
                                                            .put("execution_generation", attempt.toLong())
                                                            .put(
                                                                "payload",
                                                                JSONObject()
                                                                    .put("status", "complete")
                                                                    .put("text", "ok-$attempt")
                                                                    .put(
                                                                        "persisted_turn",
                                                                        JSONObject().put(
                                                                            "final_assistant_row_id",
                                                                            100L + attempt,
                                                                        ),
                                                                    ),
                                                            ),
                                                    ).toString(),
                                            )
                                        }
                                    }
                                }
                                "prompt.receipt" ->
                                    webSocket.send(
                                        ackJson(
                                            req,
                                            JSONObject()
                                                .put("status", "unknown")
                                                .put("replay_epoch", epoch)
                                                .put("ref", JSONObject().put("session_id", sessionId)),
                                        ),
                                    )
                                "session.events.since" ->
                                    webSocket.send(
                                        ackJson(
                                            req,
                                            JSONObject()
                                                .put("events", JSONArray())
                                                .put("replay_epoch", epoch),
                                        ),
                                    )
                                else -> webSocket.send(ackJson(req, JSONObject()))
                            }
                        }
                    },
                )

        fun promptSubmitFrames(): List<JSONObject> = frames.filter { it.optString("method") == "prompt.submit" }

        private fun ackJson(
            req: JSONObject,
            result: JSONObject,
        ): String =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", req.get("id"))
                .put("result", result)
                .toString()

        private fun errorJson(
            req: JSONObject,
            code: Int,
            message: String,
        ): String =
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", req.get("id"))
                .put("error", JSONObject().put("code", code).put("message", message))
                .toString()

        override fun close() {
            runCatching { server.shutdown() }
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun withRegisteredMainActivity(
        server: SyntheticMainServer,
        sid: String,
        historyRows: List<Pair<Long, String>> = listOf(11L to choiceMarkdown),
        seedSession: (ChatState, SessionState) -> Unit = { _, _ -> },
        block: (ActivityScenario<MainActivity>, AccountStorageScope, DashboardAccount) -> Unit,
    ) {
        val sessions = DashboardSessions.get(context)
        val stateField =
            DashboardSessions::class.java
                .getDeclaredField("account\$delegate")
                .apply { isAccessible = true }
        val accountState = stateField.get(sessions) as MutableState<DashboardAccount?>
        val prevAccount = accountState.value
        val phoneSheetField =
            DashboardSessions::class.java
                .getDeclaredField("phoneSheet\$delegate")
                .apply { isAccessible = true }
        val phoneSheetState = phoneSheetField.get(sessions) as MutableState<Boolean>
        val prevPhoneSheet = phoneSheetState.value
        val introPrefs = context.getSharedPreferences(ProjectIntroduction.PREFS_NAME, Context.MODE_PRIVATE)
        val hasPrevContinued = introPrefs.contains(ProjectIntroduction.KEY_CONTINUED)
        val prevContinued = introPrefs.getBoolean(ProjectIntroduction.KEY_CONTINUED, false)
        val identity = NativeAccountIdentity(UUID.randomUUID().toString(), "test")
        server.accountIdentity = identity
        val creds =
            object : NativeCredentialStore {
                private var value: NativeCredentials? =
                    NativeCredentials(
                        accessToken = UUID.randomUUID().toString(),
                        refreshToken = UUID.randomUUID().toString(),
                        expiresAtSeconds = System.currentTimeMillis() / 1000L + 3600L,
                        userId = identity.userId,
                        provider = identity.provider,
                    )

                override fun read(): NativeCredentials? = value

                override fun write(credentials: NativeCredentials?) {
                    value = credentials
                }
            }
        val api = Api(server.origin, server.client, HermesNativeAuth(server.origin, server.client, creds))
        val storage = AccountStorageScope.forAccount(server.origin, identity)
        val account = DashboardAccount(api, storage, identity.userId)
        val cache = BotProfileCache(context, storage.key)
        val search = LocalSessionSearch(context, storage.searchDatabaseName)
        val nowMs = System.currentTimeMillis()
        val previewKey = profileSessionKey("default", sid)
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            check(introPrefs.edit().putBoolean(ProjectIntroduction.KEY_CONTINUED, true).commit())
            check(
                storage
                    .chatPreferences(context)
                    .edit()
                    .putBoolean("dashboard_defer_legacy_claim", true)
                    .commit(),
            )
            cache.saveDirectory(NativeProfileDirectory("default", listOf("default", "other")))
            runBlocking {
                search.recordDirectory(
                    entries =
                        listOf(
                            DirectorySession(
                                sessionId = previewKey,
                                aliases = setOf(previewKey),
                                title = "选择出发城市",
                                startedAt = nowMs - 60_000L,
                                running = false,
                                lastActiveAt = nowMs,
                                storedSessionId = previewKey,
                                lineageRootId = previewKey,
                                messageCount = historyRows.size,
                            ),
                        ),
                    snapshot = true,
                )
                val previews = search.directoryPreview()
                assertTrue(previews.any { it.storedSessionId == previewKey })
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = historyRows.map { (msgId, body) -> SessionMessage("assistant", body, serverId = msgId) },
                    latestPageHasMore = false,
                    read = read,
                )
            }
            ui.mainClock.autoAdvance = false
            instrumentation.runOnMainSync {
                accountState.value = account
                phoneSheetState.value = false
            }
            scenario = ActivityScenario.launch(MainActivity::class.java)
            waitUntilCondition(10_000L, stage = "main_activity_ready") {
                var ready = false
                scenario.onActivity { activity ->
                    val state = activity.workspaceState()
                    if (state != null && state.logged && state.restored && state.queueRestoreReady) {
                        val existing =
                            state.sessions.values.firstOrNull { it.sessionId == sid }
                                ?: state.trackSession(sid, "default", fromNativeCreate = true)
                        if (existing.messages.isEmpty()) {
                            existing.messages =
                                historyRows.map { (msgId, body) ->
                                    ChatMsg(
                                        "assistant",
                                        listOf(Part.Text(body)),
                                        serverId = msgId,
                                    )
                                }
                            existing.noMore = true
                        }
                        if (state.sessions.values.none { it.botProfile == "other" }) {
                            state.trackSession("sid-other", "other", fromNativeCreate = true)
                        }
                        state.currentKey = existing.key
                        seedSession(state, existing)
                        ready = true
                    }
                }
                ready
            }
            ui.mainClock.advanceTimeBy(100L)
            block(scenario, storage, account)
        } finally {
            runCatching { scenario?.close() }
            ui.mainClock.autoAdvance = true
            instrumentation.runOnMainSync {
                accountState.value = prevAccount
                phoneSheetState.value = prevPhoneSheet
            }
            api.deactivate()
            runCatching { context.deleteDatabase(storage.searchDatabaseName) }
            runCatching {
                val profileId = UUID.nameUUIDFromBytes(storage.key.trimEnd('/').toByteArray(Charsets.UTF_8))
                context.deleteSharedPreferences("mo.bot-profiles.$profileId")
                context.deleteSharedPreferences(
                    accountPreferenceName("bot_profile_cache", UUID.nameUUIDFromBytes(storage.identity.encodeToByteArray())),
                )
                context.deleteSharedPreferences("mo.chat.${storage.key}")
            }
            introPrefs
                .edit()
                .apply {
                    if (hasPrevContinued) {
                        putBoolean(ProjectIntroduction.KEY_CONTINUED, prevContinued)
                    } else {
                        remove(ProjectIntroduction.KEY_CONTINUED)
                    }
                }.commit()
        }
    }

    private fun assertIsolatedChoiceSubmitFrame(
        frame: JSONObject,
        expectedSessionId: String,
        expectedText: String,
        forbiddenSnippets: List<String>,
    ) {
        val params = frame.getJSONObject("params")
        assertEquals(expectedSessionId, params.getString("session_id"))
        assertEquals(expectedText, params.getString("text"))
        if (params.has("api_text")) {
            val apiText = params.getString("api_text")
            for (forbidden in forbiddenSnippets) {
                assertFalse("api_text leaked $forbidden", apiText.contains(forbidden))
            }
        }
        assertTrue(!params.has("attachments") || params.getJSONArray("attachments").length() == 0)
        assertFalse(params.has("reply_to"))
        assertFalse(params.has("references"))
    }

    @Test
    fun directCardChoiceIsolatesDraftAcrossRefusalSubmitAndRecreate() {
        val sid = "sid-choice-direct"
        var savedFile: ComposerAttachment? = null
        val savedReply =
            DraftReply(
                profile = "default",
                sessionId = sid,
                message = MessageReply("assistant", "历史选项说明", 11L, "msg-11"),
            )
        val savedRefs =
            ReferenceSelection(
                target = ReferenceTarget(profile = "default", project = "proj-choice", session = sid),
                items = listOf(SessionReference(id = "sid-ref-direct", title = "直发引用标题")),
            )
        val forbidden = listOf("历史选项说明", "直发引用标题", "附件段落")
        SyntheticMainServer(
            sessionId = sid,
            epoch = epoch,
            choiceMarkdown = choiceMarkdown,
            rejectFirstSubmit = true,
            emitCompleteOnAccept = false,
            uploadRpcMethods = uploadRpcMethods,
        ).use { server ->
            withRegisteredMainActivity(server, sid) { scenario, _, _ ->
                try {
                    val choiceButton = choiceOptionMatcher("北京")
                    waitUntilCondition(10_000L, stage = "direct_choice_enabled") {
                        runCatching { ui.onNode(choiceButton).assertIsEnabled() }.isSuccess
                    }
                    ui.onNodeWithTag("composer-text").performTextReplacement("北京")
                    dismissSoftKeyboard(scenario)
                    repeat(6) { ui.mainClock.advanceTimeBy(50L) }
                    var importDone = false
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val session = state.sessions.values.single { it.sessionId == sid }
                        assertTrue(
                            session.saveComposer(
                                session.queue.copy(draftReply = savedReply, draftReferences = savedRefs),
                            ),
                        )
                        val store = ComposerAttachmentStore(context)
                        val intake =
                            AttachmentIntake(state, store) { target, items ->
                                target.addDraftAttachments(items)
                            }
                        assertTrue(
                            intake.paste(session) {
                                SmartPastePolicy.classifyClipboardEntries(emptyList(), attachmentBody(sid))
                            },
                        )
                        importDone = true
                    }
                    assertTrue(importDone)
                    waitUntilCondition(8_000L) {
                        var hasFile = false
                        scenario.onActivity { activity ->
                            val session =
                                checkNotNull(activity.workspaceState())
                                    .sessions.values
                                    .single { it.sessionId == sid }
                            if (session.draftAttachments.size == 1) {
                                savedFile = session.draftAttachments.single()
                                hasFile = true
                            }
                        }
                        hasFile
                    }
                    assertNotNull(savedFile)

                    // 1. First tap hits explicit pre-admission RPC refusal (-32602):
                    //    neither "✓" nor "?" remains, and option stays retryable.
                    ui.onNode(choiceButton).performClick()
                    waitUntilCondition(8_000L) { server.submitCount.get() == 1 }
                    waitUntilCondition(5_000L) {
                        runCatching {
                            ui.onNodeWithText("✓").assertDoesNotExist()
                            ui.onNodeWithText("⏳").assertDoesNotExist()
                            ui.onNodeWithText("?").assertDoesNotExist()
                            ui.onNode(choiceButton).assertIsEnabled()
                            ui.onNode(choiceButton).assertIsDisplayed()
                        }.isSuccess
                    }

                    // 2. Retry tap accepts once; inspect EVERY prompt.submit frame (including rejected #1).
                    ui.onNode(choiceButton).performClick()
                    var diagSubmitCount = 0
                    var diagAcceptedCount = 0
                    var diagChoiceDisplayed = false
                    var diagLiveNull = false
                    var diagRunJobActive = false
                    var diagAwaitingDraftCommit = false
                    var diagNativePendingNull = false
                    var diagQueueSize = -1
                    var diagQueuePaused = false
                    var diagQueueAwaitingReview = false
                    var diagQueueNotice: String? = null
                    var diagHasAccessIssue = false
                    var diagHasDraftStoreIssue = false
                    var diagChoiceStillEnabled = false
                    val retryDeadline = SystemClock.uptimeMillis() + 8_000L
                    while (true) {
                        try {
                            ui.mainClock.advanceTimeBy(50L)
                        } catch (_: IllegalStateException) {
                            // No Compose root attached yet.
                        }
                        diagSubmitCount = server.submitCount.get()
                        diagAcceptedCount = server.acceptedSubmitCount.get()
                        if (diagAcceptedCount == 1) break
                        if (SystemClock.uptimeMillis() >= retryDeadline) {
                            diagChoiceDisplayed = runCatching { ui.onNode(choiceButton).assertIsDisplayed() }.isSuccess
                            diagChoiceStillEnabled = runCatching { ui.onNode(choiceButton).assertIsEnabled() }.isSuccess
                            scenario.onActivity { activity ->
                                val session =
                                    checkNotNull(activity.workspaceState())
                                        .sessions.values
                                        .single { it.botProfile == "default" && it.sessionId == sid }
                                diagLiveNull = session.live == null
                                diagRunJobActive = session.runJob?.isActive == true
                                diagAwaitingDraftCommit = session.awaitingDraftCommit
                                diagNativePendingNull = session.nativePending == null
                                diagQueueSize = session.queue.entries.size
                                diagQueuePaused = session.queue.paused
                                diagQueueAwaitingReview = session.queue.awaitingReview
                                diagQueueNotice = session.queueNotice
                                diagHasAccessIssue = session.feedback.hasIssue(SessionIssue.Access)
                                diagHasDraftStoreIssue = session.feedback.hasIssue(SessionIssue.DraftStore)
                            }
                            if (diagSubmitCount >= 2) {
                                assertEquals(1, diagAcceptedCount)
                            } else {
                                assertTrue(diagChoiceDisplayed)
                                assertTrue(diagLiveNull)
                                assertFalse(diagRunJobActive)
                                assertFalse(diagAwaitingDraftCommit)
                                assertTrue(diagNativePendingNull)
                                assertEquals(1, diagQueueSize)
                                assertTrue(diagQueuePaused)
                                assertFalse(diagQueueAwaitingReview)
                                assertFalse(diagHasAccessIssue)
                                assertFalse(diagHasDraftStoreIssue)
                                assertTrue(diagChoiceStillEnabled)
                                assertTrue(diagSubmitCount >= 2)
                            }
                            break
                        }
                        Thread.sleep(25L)
                    }
                    val submits = server.promptSubmitFrames()
                    assertEquals(2, submits.size)
                    assertEquals(2, server.submitCount.get())
                    assertEquals(1, server.acceptedSubmitCount.get())
                    submits.forEach { frame ->
                        assertIsolatedChoiceSubmitFrame(frame, sid, "北京", forbidden)
                    }
                    assertEquals(0, server.uploadCount.get())

                    // 3. Switch bot + real Activity recreate preserves draft, attachment bytes, reply, and refs.
                    //    Per #1869, do not call test-side persistWorkspaceSync here; Step 2's real send persisted it.
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val other = state.sessions.values.single { it.botProfile == "other" }
                        state.currentKey = other.key
                    }
                    ui.mainClock.advanceTimeBy(100L)
                    scenario.recreate()
                    waitUntilCondition(10_000L, stage = "direct_recreate_verified") {
                        var verified = false
                        scenario.onActivity { activity ->
                            val state = activity.workspaceState() ?: return@onActivity
                            if (!state.restored || !state.queueRestoreReady) return@onActivity
                            val reloaded = state.sessions.values.firstOrNull { it.sessionId == sid } ?: return@onActivity
                            assertEquals("北京", reloaded.input)
                            assertEquals(listOf(savedFile), reloaded.draftAttachments)
                            assertEquals(savedReply, reloaded.queue.draftReply)
                            assertEquals(savedRefs, reloaded.queue.draftReferences)
                            assertArrayEquals(
                                attachmentBody(sid).encodeToByteArray(),
                                ComposerAttachmentStore(context).read(reloaded.draftAttachments.single()),
                            )
                            verified = true
                        }
                        verified
                    }
                    // Re-check frame and upload counts after bot switch and Activity recreate.
                    assertEquals(2, server.submitCount.get())
                    assertEquals(1, server.acceptedSubmitCount.get())
                    assertEquals(2, server.promptSubmitFrames().size)
                    assertEquals(0, server.uploadCount.get())
                } finally {
                    savedFile?.let(ComposerAttachmentStore(context)::discard)
                }
            }
        }
    }

    @Test
    fun directChoiceCardRefusalWithImeOpenScrollsBackAndRetriesWithoutDismissingKeyboard() {
        val sid = "sid-choice-direct-ime"
        var savedFile: ComposerAttachment? = null
        val savedReply =
            DraftReply(
                profile = "default",
                sessionId = sid,
                message = MessageReply("assistant", "历史选项说明", 11L, "msg-11"),
            )
        val savedRefs =
            ReferenceSelection(
                target = ReferenceTarget(profile = "default", project = "proj-choice", session = sid),
                items = listOf(SessionReference(id = "sid-ref-ime", title = "直发引用标题")),
            )
        val forbidden = listOf("历史选项说明", "直发引用标题", "附件段落")

        fun isImeVisible(scenario: ActivityScenario<MainActivity>): Boolean {
            var visible = false
            scenario.onActivity { activity ->
                visible =
                    activity.window.decorView.rootWindowInsets
                        ?.isVisible(WindowInsets.Type.ime()) == true
            }
            return visible
        }
        SyntheticMainServer(
            sessionId = sid,
            epoch = epoch,
            choiceMarkdown = choiceMarkdown,
            rejectFirstSubmit = true,
            emitCompleteOnAccept = false,
            uploadRpcMethods = uploadRpcMethods,
        ).use { server ->
            withRegisteredMainActivity(server, sid) { scenario, _, _ ->
                try {
                    val choiceButton = choiceOptionMatcher("北京")

                    fun scrollChoiceIntoView() {
                        repeat(4) {
                            val transcript = ui.onNodeWithTag("chat-transcript").fetchSemanticsNode().boundsInRoot
                            val node = ui.onNode(choiceButton).fetchSemanticsNode()
                            val topY = node.positionInRoot.y
                            val bottomY = topY + node.size.height
                            val needsScrollUp = topY < transcript.top + 4f
                            val needsScrollDown = bottomY > transcript.bottom - 4f
                            if (!needsScrollUp && !needsScrollDown) return
                            val slop = 32f
                            if (needsScrollUp) {
                                val dragPx = (transcript.top + 16f - topY + slop).coerceAtMost(transcript.height * 0.7f)
                                ui.onNodeWithTag("chat-transcript").performTouchInput {
                                    down(Offset(centerX, top + height * 0.15f))
                                    repeat(4) { moveBy(Offset(0f, dragPx / 4f), delayMillis = 30L) }
                                    advanceEventTime(150L)
                                    up()
                                }
                            } else {
                                val dragPx = (bottomY - transcript.bottom + 16f + slop).coerceAtMost(transcript.height * 0.7f)
                                ui.onNodeWithTag("chat-transcript").performTouchInput {
                                    down(Offset(centerX, bottom - height * 0.15f))
                                    repeat(4) { moveBy(Offset(0f, -dragPx / 4f), delayMillis = 30L) }
                                    advanceEventTime(150L)
                                    up()
                                }
                            }
                            repeat(6) { ui.mainClock.advanceTimeBy(50L) }
                        }
                    }
                    waitUntilCondition(10_000L, stage = "direct_ime_choice_enabled") {
                        runCatching { ui.onNode(choiceButton).assertIsEnabled() }.isSuccess
                    }
                    // Normal keyboard typing — never call dismissSoftKeyboard.
                    ui.onNodeWithTag("composer-text").performClick()
                    ui.onNodeWithTag("composer-text").performTextInput("北京")
                    waitUntilCondition(5_000L, stage = "direct_ime_visible_after_input") {
                        isImeVisible(scenario)
                    }
                    var importDone = false
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val session = state.sessions.values.single { it.sessionId == sid }
                        assertTrue(
                            session.saveComposer(
                                session.queue.copy(draftReply = savedReply, draftReferences = savedRefs),
                            ),
                        )
                        val store = ComposerAttachmentStore(context)
                        val intake =
                            AttachmentIntake(state, store) { target, items ->
                                target.addDraftAttachments(items)
                            }
                        assertTrue(
                            intake.paste(session) {
                                SmartPastePolicy.classifyClipboardEntries(emptyList(), attachmentBody(sid))
                            },
                        )
                        importDone = true
                    }
                    assertTrue(importDone)
                    waitUntilCondition(8_000L, stage = "direct_ime_attachment_saved") {
                        var hasFile = false
                        scenario.onActivity { activity ->
                            val session =
                                checkNotNull(activity.workspaceState())
                                    .sessions.values
                                    .single { it.sessionId == sid }
                            if (session.draftAttachments.size == 1) {
                                savedFile = session.draftAttachments.single()
                                hasFile = true
                            }
                        }
                        hasFile
                    }
                    assertNotNull(savedFile)

                    // Scroll choice into view with IME still open and hit Tap #1 (-32602 refusal).
                    scrollChoiceIntoView()
                    assertTrue("IME must remain visible before Tap #1", isImeVisible(scenario))
                    ui.onNode(choiceButton).assertIsDisplayed()
                    ui.onNode(choiceButton).performClick()
                    waitUntilCondition(8_000L, stage = "direct_ime_first_refusal") { server.submitCount.get() == 1 }
                    waitUntilCondition(5_000L, stage = "direct_ime_refusal_settled") {
                        runCatching {
                            ui.onNodeWithText("✓").assertDoesNotExist()
                            ui.onNodeWithText("⏳").assertDoesNotExist()
                            ui.onNodeWithText("?").assertDoesNotExist()
                            ui.onNodeWithTag("unified-queue-panel").assertExists()
                            ui.onNode(choiceButton).assertIsEnabled()
                        }.isSuccess
                    }
                    // Real touch scroll-back after refusal with IME open (compatible with mainClock.autoAdvance = false).
                    scrollChoiceIntoView()
                    ui.onNode(choiceButton).assertIsEnabled()
                    ui.onNode(choiceButton).assertIsDisplayed()
                    // Verify IME stayed visible after refusal scroll-back and immediately before Tap #2.
                    assertTrue("IME must remain visible before Tap #2", isImeVisible(scenario))
                    ui.onNode(choiceButton).performClick()
                    waitUntilCondition(8_000L, stage = "direct_ime_second_accepted") {
                        server.acceptedSubmitCount.get() == 1
                    }
                    val submits = server.promptSubmitFrames()
                    assertEquals(2, submits.size)
                    assertEquals(2, server.submitCount.get())
                    assertEquals(1, server.acceptedSubmitCount.get())
                    submits.forEach { frame ->
                        assertIsolatedChoiceSubmitFrame(frame, sid, "北京", forbidden)
                    }
                    assertEquals(0, server.uploadCount.get())
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val session = state.sessions.values.single { it.sessionId == sid }
                        assertEquals("北京", session.input)
                        assertEquals(listOf(savedFile), session.draftAttachments)
                        assertEquals(savedReply, session.queue.draftReply)
                        assertEquals(savedRefs, session.queue.draftReferences)
                        assertTrue(session.queue.entries.isEmpty())
                    }
                } finally {
                    savedFile?.let(ComposerAttachmentStore(context)::discard)
                }
            }
        }
    }

    @Test
    fun queuedCardChoiceIsolatesPrefixCollisionAndDispatchesFifo() {
        val sid = "sid-choice-queue"
        var savedFile: ComposerAttachment? = null
        val savedReply =
            DraftReply(
                profile = "default",
                sessionId = sid,
                message = MessageReply("assistant", "队列引用说明", 11L, "msg-11"),
            )
        val savedRefs =
            ReferenceSelection(
                target = ReferenceTarget(profile = "default", project = "proj-choice", session = sid),
                items = listOf(SessionReference(id = "sid-ref-queue", title = "队列引用标题")),
            )
        val forbidden = listOf("北京下周出发", "队列引用说明", "队列引用标题", "附件段落")
        SyntheticMainServer(
            sessionId = sid,
            epoch = epoch,
            choiceMarkdown = choiceMarkdown,
            rejectFirstSubmit = false,
            emitCompleteOnAccept = true,
            uploadRpcMethods = uploadRpcMethods,
            initialWorkingActivity = true,
        ).use { server ->
            withRegisteredMainActivity(
                server = server,
                sid = sid,
                seedSession = { state, _ ->
                    state.currentKey =
                        state.sessions.values
                            .single { it.botProfile == "other" }
                            .key
                },
            ) { scenario, _, _ ->
                try {
                    val qualifiedSid = profileSessionKey("default", sid)
                    // Wait until client has genuinely observed working activity and listed the session
                    // before opening via the real sidebar UI so DirectorySessionRouter takes AttachLiveStream.
                    waitUntilCondition(10_000L, stage = "fifo_ready_to_attach") {
                        var readyToAttach = false
                        scenario.onActivity { activity ->
                            val state = activity.workspaceState() ?: return@onActivity
                            readyToAttach =
                                state.directory.sessions().any { it.storedSessionId == qualifiedSid } &&
                                state.directory.activities[qualifiedSid] == NativeSessionActivity.Working
                        }
                        readyToAttach
                    }
                    val sidebarLabel = context.getString(R.string.parity_menu_recents)
                    val backLabel = context.getString(R.string.parity_top_back)
                    val navMatcher =
                        hasContentDescription(sidebarLabel, substring = true) or
                            hasContentDescription(backLabel, substring = true)
                    waitUntilCondition(8_000L, stage = "fifo_nav_button") {
                        ui.onAllNodes(navMatcher).fetchSemanticsNodes().isNotEmpty()
                    }
                    val clickedSidebar =
                        ui.onAllNodes(hasContentDescription(sidebarLabel, substring = true)).fetchSemanticsNodes().isNotEmpty()
                    if (clickedSidebar) {
                        ui.onNode(hasContentDescription(sidebarLabel, substring = true)).performClick()
                    } else {
                        ui.onNode(hasContentDescription(backLabel, substring = true)).performClick()
                    }
                    repeat(12) { ui.mainClock.advanceTimeBy(50L) }
                    val sessionRowMatcher =
                        if (clickedSidebar) {
                            hasAnyAncestor(hasTestTag("session-history-list")) and hasRole(Role.Tab) and hasText("选择出发城市")
                        } else {
                            hasText("选择出发城市")
                        }
                    var previousRowLeft: Float? = null
                    waitUntilCondition(8_000L, stage = "fifo_session_row_visible") {
                        runCatching {
                            val node = ui.onNode(sessionRowMatcher).assertIsDisplayed().fetchSemanticsNode()
                            val left = node.boundsInRoot.left
                            val settled = left >= 0f && previousRowLeft == left
                            previousRowLeft = left
                            settled
                        }.getOrDefault(false)
                    }
                    val rowNodesBeforeClick = ui.onAllNodes(sessionRowMatcher).fetchSemanticsNodes()
                    val diagRowMatchCountBeforeClick = rowNodesBeforeClick.size
                    val diagRowLeftBeforeClick = rowNodesBeforeClick.firstOrNull()?.boundsInRoot?.left ?: -1f
                    val diagRowRightBeforeClick = rowNodesBeforeClick.firstOrNull()?.boundsInRoot?.right ?: -1f
                    ui.onNode(sessionRowMatcher).performClick()
                    ui.mainClock.advanceTimeBy(100L)
                    var diagSession: SessionState? = null
                    var diagMatchingSessionCount = 0
                    var diagCurrentBotProfile: String? = null
                    var diagCurrentSessionId: String? = null
                    var diagRowDisappearedAfterClick = false
                    var diagIsCurrent = false
                    var diagActiveListSeen = false
                    var diagWritePolicyWritable = false
                    var diagDirectoryViewOnly = false
                    var diagHasActiveOwner = false
                    var diagQueueNotice: String? = null
                    var diagResumeSent = false
                    var diagAttachment: AttachmentState? = null
                    var diagQueueIdle = false
                    var diagJobActive = false
                    val attachDeadline = SystemClock.uptimeMillis() + 15_000L
                    while (true) {
                        try {
                            ui.mainClock.advanceTimeBy(50L)
                        } catch (_: IllegalStateException) {
                            // No Compose root attached yet.
                        }
                        scenario.onActivity { activity ->
                            val state = activity.workspaceState() ?: return@onActivity
                            val matches =
                                state.sessions.values.filter {
                                    it.botProfile == "default" && it.sessionId == sid
                                }
                            val session = matches.firstOrNull()
                            diagMatchingSessionCount = matches.size
                            diagCurrentBotProfile = state.current.botProfile
                            diagCurrentSessionId = state.current.sessionId
                            diagSession = session
                            diagIsCurrent = session != null && state.current === session
                            diagWritePolicyWritable = session?.writePolicy?.canWrite == true
                            diagDirectoryViewOnly = session?.directoryViewOnly == true
                            diagHasActiveOwner = session != null && state.turnExecution.hasActiveOwner(session)
                            diagQueueNotice = session?.queueNotice
                            diagAttachment = session?.attachmentState
                            diagQueueIdle = session?.queueIdleConfirmed == true
                            diagJobActive = session?.runJob?.isActive == true
                        }
                        diagRowDisappearedAfterClick =
                            runCatching { ui.onNode(sessionRowMatcher).assertIsDisplayed() }.isFailure
                        diagActiveListSeen = server.frames.any { it.optString("method") == "session.active_list" }
                        diagResumeSent = server.frames.any { it.optString("method") == "session.resume" }
                        if (diagIsCurrent &&
                            diagAttachment == AttachmentState.Attached &&
                            diagQueueIdle &&
                            !diagJobActive
                        ) {
                            break
                        }
                        if (SystemClock.uptimeMillis() >= attachDeadline) {
                            assertNotNull(diagSession)
                            assertEquals(1, diagMatchingSessionCount)
                            assertTrue(clickedSidebar)
                            assertEquals(1, diagRowMatchCountBeforeClick)
                            assertTrue(diagRowLeftBeforeClick >= 0f)
                            assertTrue(diagRowRightBeforeClick > diagRowLeftBeforeClick)
                            assertTrue(diagRowDisappearedAfterClick)
                            assertEquals("default", diagCurrentBotProfile)
                            assertEquals(sid, diagCurrentSessionId)
                            assertTrue(diagIsCurrent)
                            assertTrue(diagActiveListSeen)
                            assertTrue(diagWritePolicyWritable)
                            assertFalse(diagDirectoryViewOnly)
                            assertFalse(diagHasActiveOwner)
                            assertNull(diagQueueNotice)
                            assertTrue(diagResumeSent)
                            assertEquals(AttachmentState.Attached, diagAttachment)
                            assertTrue(diagQueueIdle)
                            assertFalse(diagJobActive)
                            break
                        }
                        Thread.sleep(25L)
                    }
                    waitUntilCondition(8_000L, stage = "fifo_active_list_seen") {
                        server.frames.any { it.optString("method") == "session.active_list" }
                    }
                    scenario.onActivity { activity ->
                        val session =
                            checkNotNull(activity.workspaceState())
                                .sessions.values
                                .single { it.sessionId == sid }
                        session.holdQueue(true)
                        assertTrue(
                            session.saveComposer(
                                ComposerQueue(
                                    entries = listOf(QueuedPrompt(id = "q-first", text = "先发这条")),
                                    paused = false,
                                    draftReply = savedReply,
                                    draftReferences = savedRefs,
                                ),
                            ),
                        )
                    }
                    val choiceButton = choiceOptionMatcher("北京")
                    waitUntilCondition(10_000L) {
                        runCatching { ui.onNode(choiceButton).assertIsEnabled() }.isSuccess
                    }
                    ui.onNodeWithTag("composer-text").performTextReplacement("北京下周出发")
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val session = state.sessions.values.single { it.sessionId == sid }
                        val store = ComposerAttachmentStore(context)
                        val intake =
                            AttachmentIntake(state, store) { target, items ->
                                target.addDraftAttachments(items)
                            }
                        assertTrue(
                            intake.paste(session) {
                                SmartPastePolicy.classifyClipboardEntries(emptyList(), attachmentBody(sid))
                            },
                        )
                    }
                    waitUntilCondition(8_000L) {
                        var hasFile = false
                        scenario.onActivity { activity ->
                            val session =
                                checkNotNull(activity.workspaceState())
                                    .sessions.values
                                    .single { it.sessionId == sid }
                            if (session.draftAttachments.size == 1) {
                                savedFile = session.draftAttachments.single()
                                hasFile = true
                            }
                        }
                        hasFile
                    }

                    // Tap "北京" while session.holdQueue(true) holds both items and draft is "北京下周出发".
                    ui.onNode(choiceButton).performClick()
                    waitUntilCondition(5_000L) {
                        var queued = false
                        scenario.onActivity { activity ->
                            val session =
                                checkNotNull(activity.workspaceState())
                                    .sessions.values
                                    .single { it.sessionId == sid }
                            if (session.queue.entries.size == 2) {
                                val added = session.queue.entries.last()
                                assertEquals("北京", added.text)
                                assertTrue(added.attachments.isEmpty())
                                assertNull(added.references)
                                assertNull(added.reply)
                                assertTrue(added.separateDraft)
                                assertEquals("北京下周出发", session.input)
                                assertEquals(listOf(savedFile), session.draftAttachments)
                                assertEquals(savedReply, session.queue.draftReply)
                                assertEquals(savedRefs, session.queue.draftReferences)
                                queued = true
                            }
                        }
                        queued
                    }
                    assertEquals(0, server.submitCount.get())
                    waitUntilCondition(5_000L, stage = "fifo_hourglass_visible") {
                        runCatching {
                            ui.onNodeWithText("⏳").assertExists()
                            ui.onNodeWithText("✓").assertDoesNotExist()
                        }.isSuccess
                    }
                    assertEquals(0, server.submitCount.get())

                    // Release session.holdQueue(false) on the already-attached session
                    // so real MainActivity Root dispatches FIFO naturally without poking queueIdleConfirmed.
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val session =
                            state.sessions.values.single {
                                it.botProfile == "default" && it.sessionId == sid
                            }
                        assertTrue(state.current === session)
                        session.holdQueue(false)
                    }
                    waitUntilCondition(10_000L, stage = "fifo_two_submits_accepted") { server.acceptedSubmitCount.get() == 2 }
                    val submits = server.promptSubmitFrames()
                    assertEquals(2, submits.size)
                    assertEquals(2, server.submitCount.get())
                    submits.forEach { frame ->
                        assertEquals(sid, frame.getJSONObject("params").getString("session_id"))
                    }
                    assertEquals(
                        listOf("先发这条", "北京"),
                        submits.map { it.getJSONObject("params").getString("text") },
                    )
                    assertIsolatedChoiceSubmitFrame(submits.last(), sid, "北京", forbidden)
                    assertEquals(0, server.uploadCount.get())
                    waitUntilCondition(5_000L, stage = "fifo_check_visible") {
                        runCatching {
                            ui.onNodeWithText("✓").assertExists()
                            ui.onNodeWithText("⏳").assertDoesNotExist()
                        }.isSuccess
                    }
                    scenario.onActivity { activity ->
                        val state = checkNotNull(activity.workspaceState())
                        val session =
                            state.sessions.values.single {
                                it.botProfile == "default" && it.sessionId == sid
                            }
                        assertTrue(state.current === session)
                        assertTrue(session.queue.entries.isEmpty())
                        assertEquals("北京下周出发", session.input)
                        assertEquals(listOf(savedFile), session.draftAttachments)
                        assertEquals(savedReply, session.queue.draftReply)
                        assertEquals(savedRefs, session.queue.draftReferences)
                    }
                    assertEquals(2, server.submitCount.get())
                    assertEquals(2, server.promptSubmitFrames().size)
                    assertEquals(0, server.uploadCount.get())
                } finally {
                    savedFile?.let(ComposerAttachmentStore(context)::discard)
                }
            }
        }
    }

    /**
     * Uses `ActivityScenario.recreate()` (distinct from OS process kill) to verify persisted
     * `QueuedChoiceCardOrigin` prevents duplicate enqueue of card 1 after recreate without
     * blocking an identical-text card 2 in the same session (#1856 item 4).
     */
    @Test
    fun recreatedPausedChoiceQueuePreventsDuplicateEnqueueWithoutBlockingSameTextCard() {
        val sid = "sid-choice-recreate"
        val twoCards = listOf(11L to choiceMarkdown, 12L to choiceMarkdown)
        SyntheticMainServer(
            sessionId = sid,
            epoch = epoch,
            choiceMarkdown = choiceMarkdown,
            rejectFirstSubmit = false,
            emitCompleteOnAccept = false,
            uploadRpcMethods = uploadRpcMethods,
            historyRows = twoCards,
        ).use { server ->
            withRegisteredMainActivity(
                server = server,
                sid = sid,
                historyRows = twoCards,
                seedSession = { _, session ->
                    session.holdQueue(true)
                    assertTrue(
                        session.saveComposer(
                            ComposerQueue(
                                entries = listOf(QueuedPrompt(id = "q-lead", text = "先保留这条")),
                                paused = false,
                            ),
                        ),
                    )
                },
            ) { scenario, storage, _ ->
                val choiceButton = choiceOptionMatcher("北京")
                waitUntilCondition(10_000L, stage = "recreate_two_cards_enabled") {
                    ui.onAllNodes(choiceButton).fetchSemanticsNodes().size >= 2 &&
                        runCatching { ui.onAllNodes(choiceButton)[0].assertIsEnabled() }.isSuccess
                }
                ui.onAllNodes(choiceButton)[0].performClick()
                waitUntilCondition(5_000L) {
                    var enqueued = false
                    scenario.onActivity { activity ->
                        val session =
                            checkNotNull(activity.workspaceState())
                                .sessions.values
                                .single { it.sessionId == sid }
                        enqueued =
                            session.queue.entries.size == 2 &&
                            session.queue.entries
                                .last()
                                .choiceOrigin != null
                    }
                    enqueued
                }
                waitUntilCondition(5_000L) {
                    runCatching { ui.onNodeWithText("⏳").assertExists() }.isSuccess
                }

                // Pause queue and recreate Activity (not OS process kill).
                // Pre-seeds the synthetic session index in KEY_SESSIONS before ActivityScenario.recreate() (#1869).
                scenario.onActivity { activity ->
                    val state = checkNotNull(activity.workspaceState())
                    val session =
                        state.sessions.values
                            .single { it.sessionId == sid }
                    assertTrue(session.saveComposer(session.queue.copy(paused = true)))
                    assertTrue(persistWorkspaceSync(storage, state))
                }
                scenario.recreate()
                waitUntilCondition(10_000L, stage = "recreate_state_ready") {
                    var ready = false
                    scenario.onActivity { activity ->
                        val state = activity.workspaceState() ?: return@onActivity
                        if (!state.restored || !state.queueRestoreReady) return@onActivity
                        val reloaded = state.sessions.values.firstOrNull { it.sessionId == sid } ?: return@onActivity
                        if (reloaded.queue.entries.size == 2 &&
                            reloaded.queue.entries
                                .last()
                                .choiceOrigin != null
                        ) {
                            state.currentKey = reloaded.key
                            ready = true
                        }
                    }
                    ready
                }
                waitUntilCondition(10_000L) {
                    runCatching {
                        ui.onNodeWithText("⏳").assertExists()
                        ui.onAllNodes(choiceButton)[1].assertIsEnabled()
                    }.isSuccess
                }
                // Card 1 remains locked after recreate; tapping it cannot duplicate-enqueue.
                val buttonsAfterRecreate = ui.onAllNodes(choiceButton)
                buttonsAfterRecreate[0].assertIsNotEnabled()
                buttonsAfterRecreate[1].assertIsEnabled()
                scenario.onActivity { activity ->
                    val session =
                        checkNotNull(activity.workspaceState())
                            .sessions.values
                            .single { it.sessionId == sid }
                    assertEquals(2, session.queue.entries.size)
                    // Resume from paused state so card 2 can independently enqueue a 3rd item (still held).
                    session.holdQueue(true)
                    assertTrue(session.saveComposer(session.queue.copy(paused = false)))
                }
                ui.onAllNodes(choiceButton)[1].performClick()
                waitUntilCondition(5_000L) {
                    var count = 0
                    scenario.onActivity { activity ->
                        val session =
                            checkNotNull(activity.workspaceState())
                                .sessions.values
                                .single { it.sessionId == sid }
                        count = session.queue.entries.size
                    }
                    count == 3
                }
                assertEquals(0, server.submitCount.get())
            }
        }
    }
}
