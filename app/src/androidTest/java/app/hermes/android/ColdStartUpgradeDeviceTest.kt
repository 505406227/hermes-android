package app.hermes.android

import android.content.Context
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ColdStartUpgradeDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun testStore(
        cache: BotProfileCache? = null,
        loadDirectory: suspend () -> NativeProfileDirectory,
    ): BotProfileStore =
        BotProfileStore(
            client = BotProfileClient { _, _, _ -> JSONObject() },
            loadDirectory = loadDirectory,
            cache = cache,
        )

    private fun cachedPage(text: String): HistoryPage =
        HistoryPage(
            messages = listOf(SessionMessage(role = "assistant", content = text, serverId = 1L)),
            hasMore = false,
        )

    @Test
    fun offlineColdStartWithCachedRemoteSessionAndDraftDoesNotCrash() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://offline-$suffix.example.invalid".toHttpUrl()
        val storage = AccountStorageScope.forAccount(origin, NativeAccountIdentity("acct-$suffix", "remote"))
        val dbName = "mo_cold_start_$suffix"
        val cache = BotProfileCache(context, storage.key)
        val search = LocalSessionSearch(context, dbName)
        val state = ChatState(ComposerDraftStore(storage.chatPreferences(context))).apply { logged = true }
        var offlineStore: BotProfileStore? = null
        try {
            cache.saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val store = testStore(BotProfileCache(context, storage.key)) { throw ApiException("offline") }
            offlineStore = store
            val session = state.trackSession("sess-1", "default")
            session.composerEditor.edit { replace(0, length, "offline-draft-text") }
            val previewKey = profileSessionKey("default", "sess-1")
            runBlocking {
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "cached-remote-reply", serverId = 42L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            assertNotNull(store.directory)
            assertFalse(store.directoryVerified)
            assertNotNull(store.avatarGrant("default"))

            val reloadKey = mutableIntStateOf(0)
            ui.setContent {
                HermesTheme {
                    val showSessionHistory =
                        canDisplayBotProfile(
                            session.botProfile,
                            store.directory,
                            store.directoryVerified,
                            store.directoryDenied,
                        )
                    CachedSessionPreviewEffect(
                        session = session,
                        profiles = store,
                        searchKey = reloadKey.intValue,
                        showSessionHistory = showSessionHistory,
                        mixedForkHistory = false,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(
                                name,
                                store.directory,
                                store.directoryVerified,
                                store.directoryDenied,
                            )
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        sourceOwner = { null },
                        sessionInvalidationEpoch = search::sessionInvalidationEpoch,
                        loadPreview = search::historyPreview,
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                }
            }
            ui.waitUntil(5_000L) { session.cachedPreview.isNotEmpty() }
            assertTrue(
                session.cachedPreview
                    .first()
                    .parts
                    .any { it is Part.Text && it.text == "cached-remote-reply" },
            )
            assertEquals("offline-draft-text", session.composerEditor.text.toString())
        } finally {
            offlineStore?.close()
            state.appScope.cancel()
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
            cache.forgetDirectory(denied = false)
            cache.clear()
            context.deleteDatabase("$dbName.${search.databaseOwner}.db")
            context
                .getSharedPreferences(dbName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            DeliveryEvidence(context, storage.key, "profile-cache").revoke("directory:restricted")
        }
    }

    @Test
    fun slowDirectoryArrivalRetriesPurePreviewWithoutRerunningRestorePending() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://slow-$suffix.example.invalid".toHttpUrl()
        val storage = AccountStorageScope.forAccount(origin, NativeAccountIdentity("acct-$suffix", "remote"))
        val state = ChatState(ComposerDraftStore(storage.chatPreferences(context))).apply { logged = true }
        val store = testStore { NativeProfileDirectory("default", listOf("default")) }
        try {
            val session = state.trackSession("sess-slow", "default")
            var restorePendingRuns = 0
            var previewLoads = 0

            ui.setContent {
                HermesTheme {
                    val showSessionHistory =
                        canDisplayBotProfile(
                            session.botProfile,
                            store.directory,
                            store.directoryVerified,
                            store.directoryDenied,
                        )
                    LaunchedEffect(session, session.historySessionId, showSessionHistory) {
                        if (!showSessionHistory) return@LaunchedEffect
                        restorePendingRuns++
                    }
                    CachedSessionPreviewEffect(
                        session = session,
                        profiles = store,
                        searchKey = session.key,
                        showSessionHistory = showSessionHistory,
                        mixedForkHistory = false,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        sourceOwner = { null },
                        sessionInvalidationEpoch = { 0L },
                        loadPreview = {
                            previewLoads++
                            cachedPage("arrived-later")
                        },
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                }
            }
            ui.runOnIdle {
                assertNull(store.directory)
                assertEquals(1, restorePendingRuns)
                assertEquals(0, previewLoads)
                assertTrue(session.cachedPreview.isEmpty())
            }
            runBlocking { store.refreshDirectory() }
            ui.waitUntil(5_000L) { session.cachedPreview.isNotEmpty() }
            assertEquals(1, restorePendingRuns)
            assertEquals(1, previewLoads)
            assertTrue(
                session.cachedPreview
                    .first()
                    .parts
                    .any { it is Part.Text && it.text == "arrived-later" },
            )
        } finally {
            store.close()
            state.appScope.cancel()
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun sameNameRegrantUpdatesObservableAvatarGrantAndRetriesPreview() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://regrant-$suffix.example.invalid".toHttpUrl()
        val storage = AccountStorageScope.forAccount(origin, NativeAccountIdentity("acct-$suffix", "remote"))
        val state = ChatState(ComposerDraftStore(storage.chatPreferences(context))).apply { logged = true }
        var names = listOf("default")
        val store = testStore { NativeProfileDirectory(names.first(), names) }
        try {
            runBlocking { store.refreshDirectory() }
            val session = state.trackSession("sess-regrant", "default")
            val observedGrants = Collections.synchronizedList(mutableListOf<Pair<Long, Long?>>())
            val firstStarted = CompletableDeferred<Unit>()
            val firstGate = CompletableDeferred<HistoryPage?>()
            var attempt = 0

            ui.setContent {
                HermesTheme {
                    val rev = store.grantRevision
                    val grant = session.botProfile?.let(store::avatarGrant)
                    observedGrants += rev to grant
                    val showSessionHistory =
                        canDisplayBotProfile(
                            session.botProfile,
                            store.directory,
                            store.directoryVerified,
                            store.directoryDenied,
                        )
                    CachedSessionPreviewEffect(
                        session = session,
                        profiles = store,
                        searchKey = session.key,
                        showSessionHistory = showSessionHistory,
                        mixedForkHistory = false,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        sourceOwner = { null },
                        sessionInvalidationEpoch = { 0L },
                        loadPreview = {
                            val currentAttempt = ++attempt
                            if (currentAttempt == 1) {
                                firstStarted.complete(Unit)
                                firstGate.await()
                            } else {
                                cachedPage("regranted-preview")
                            }
                        },
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                }
            }
            runBlocking { withTimeout(5_000L) { firstStarted.await() } }
            runBlocking {
                names = listOf("other")
                store.refreshDirectory()
                names = listOf("default")
                store.refreshDirectory()
            }
            ui.waitUntil(5_000L) {
                val hasRegrant = synchronized(observedGrants) { observedGrants.any { it.second == 1L } }
                hasRegrant && session.cachedPreview.isNotEmpty()
            }
            firstGate.complete(cachedPage("stale-preview"))
            ui.waitForIdle()
            assertTrue(
                session.cachedPreview
                    .first()
                    .parts
                    .any { it is Part.Text && it.text == "regranted-preview" },
            )
        } finally {
            store.close()
            state.appScope.cancel()
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun botManagementStaleApprovalClickDoesNotCrashAfterDirectoryBecomesUnverified() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://mgmt-$suffix.example.invalid".toHttpUrl()
        val storage = AccountStorageScope.forAccount(origin, NativeAccountIdentity("acct-$suffix", "remote"))
        val prefs = BotProfilePreferences(storage.chatPreferences(context), storage.key)
        var offline = false
        val store =
            BotProfileStore(
                client =
                    BotProfileClient { _, operation, _ ->
                        when (operation) {
                            "config.get" -> JSONObject().put("value", "manual")
                            else -> JSONObject()
                        }
                    },
                loadDirectory = {
                    if (offline) throw ApiException("offline")
                    NativeProfileDirectory("default", listOf("default"))
                },
                cache = null,
                dispatcher = Dispatchers.Unconfined,
            )
        try {
            runBlocking { store.refreshDirectory() }
            ui.setContent {
                HermesTheme {
                    BotManagementScreen(
                        store = store,
                        preferences = prefs,
                        creator = null,
                        onBack = {},
                        onSelect = {},
                        actions = AgentQuickPanelNavigationActions(),
                    )
                }
            }
            ui.onNodeWithText("全局审批设置").performClick()
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("default").fetchSemanticsNodes().isNotEmpty()
            }
            val rowNode = ui.onNodeWithText("default").fetchSemanticsNode()
            val clickAction = requireNotNull(rowNode.config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                offline = true
                runBlocking { runCatching { store.refreshDirectory() } }
                assertFalse(store.directoryVerified)
                clickAction.invoke()
            }
            ui.onNodeWithText("Bot 名单已变化，请重新选择").assertIsDisplayed()
        } finally {
            store.close()
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun sameFrameRevokeAndRegrantDoesNotResurrectOldSqlitePreviewAndPreservesDraft() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val origin = "https://sqlite-regrant-$suffix.example.invalid".toHttpUrl()
        val storage = AccountStorageScope.forAccount(origin, NativeAccountIdentity("acct-$suffix", "remote"))
        val dbName = "mo_regrant_sqlite_$suffix"
        val search = LocalSessionSearch(context, dbName)
        val state = ChatState(ComposerDraftStore(storage.chatPreferences(context))).apply { logged = true }
        var names = listOf("default")
        val store =
            BotProfileStore(
                client = BotProfileClient { _, _, _ -> JSONObject() },
                loadDirectory = { NativeProfileDirectory(names.first(), names) },
                cache = null,
                onRosterChanged = { allowed ->
                    state.holdUnauthorizedQueues(allowed)
                    search.revokeProfilesSynchronously(state.appScope, allowed)
                },
            )
        try {
            val session = state.trackSession("sess-1", "default")
            val previewKey = profileSessionKey("default", "sess-1")
            session.composerEditor.edit { replace(0, length, "user-unsent-draft") }
            runBlocking {
                store.refreshDirectory()
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "old-secret-preview", serverId = 7L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            val reloadKey = mutableIntStateOf(0)
            ui.setContent {
                HermesTheme {
                    val showSessionHistory =
                        canDisplayBotProfile(
                            session.botProfile,
                            store.directory,
                            store.directoryVerified,
                            store.directoryDenied,
                        )
                    CachedSessionPreviewEffect(
                        session = session,
                        profiles = store,
                        searchKey = reloadKey.intValue,
                        showSessionHistory = showSessionHistory,
                        mixedForkHistory = false,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        sourceOwner = { null },
                        sessionInvalidationEpoch = search::sessionInvalidationEpoch,
                        loadPreview = search::historyPreview,
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                }
            }
            ui.waitUntil(5_000L) {
                session.cachedPreview.any { msg -> msg.parts.any { it is Part.Text && it.text == "old-secret-preview" } }
            }

            runBlocking {
                names = listOf("other")
                store.refreshDirectory()
                names = listOf("default")
                store.refreshDirectory()
            }
            ui.waitForIdle()
            assertTrue(session.cachedPreview.isEmpty())
            assertNull(runBlocking { search.historyPreview(previewKey) })
            assertEquals("user-unsent-draft", session.composerEditor.text.toString())

            // Verify real SQLite deletion on disk (not just in-memory eligibility gating).
            val contentAfterPurge = runBlocking { search.offlineContent() }
            assertNotNull(contentAfterPurge)
            assertEquals(0, contentAfterPurge!!.previews)
            assertEquals(0, contentAfterPurge.bodies)

            // Verify H2: a post-regrant notice-only offset=0 page with hasMore=true never resurrects old replies.
            runBlocking {
                val noticeRead = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages =
                        listOf(
                            SessionMessage(
                                role = "user",
                                content = "notice-only",
                                serverId = 8L,
                                delegationNotice = Part.DelegationNotice(rawText = "subtask finished"),
                            ),
                        ),
                    latestPageHasMore = true,
                    read = noticeRead,
                )
                val noticePage = search.historyPreview(previewKey)
                assertTrue(noticePage?.messages.orEmpty().none { it.content == "old-secret-preview" })
            }

            runBlocking {
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "fresh-post-regrant", serverId = 9L)),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            val fresh = runBlocking { search.historyPreview(previewKey) }
            assertNotNull(fresh)
            assertTrue(fresh!!.messages.any { it.content == "fresh-post-regrant" })
            reloadKey.intValue++
            ui.waitUntil(5_000L) {
                session.cachedPreview.any { msg -> msg.parts.any { it is Part.Text && it.text == "fresh-post-regrant" } }
            }
        } finally {
            store.close()
            state.appScope.cancel()
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
            context.deleteDatabase("$dbName.${search.databaseOwner}.db")
            context
                .getSharedPreferences(dbName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun postRegrantNoticeOnlyPageNeverCopiesUnpurgedPreRevocationReplyFromSqlite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val dbName = "mo_h2_$suffix"
        val search = LocalSessionSearch(context, dbName)
        val previewKey = profileSessionKey("default", "sess-h2")
        var rawDb: android.database.sqlite.SQLiteDatabase? = null
        try {
            runBlocking {
                val seedRead = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages = listOf(SessionMessage("assistant", "pre-revocation-secret", serverId = 5L)),
                    latestPageHasMore = false,
                    read = seedRead,
                )
                val openedDb = context.openOrCreateDatabase("$dbName.${search.databaseOwner}.db", Context.MODE_PRIVATE, null)
                rawDb = openedDb
                val rawSearchDb = AndroidSessionSearchDb(openedDb)
                val reopened =
                    LocalSessionSearch.forTestingDatabase(
                        db = rawSearchDb,
                        beforeUse = { currentCoroutineContext().ensureActive() },
                    )
                val beforeRev = reopened.historyPreview(previewKey)
                assertNotNull(beforeRev)
                assertTrue(beforeRev!!.messages.any { it.content == "pre-revocation-secret" })

                // Cancelled scope forces synchronous epoch invalidation while leaving pre-revocation SQLite rows unpurged.
                val cancelledScope = CoroutineScope(Job()).apply { cancel() }
                reopened.revokeProfilesSynchronously(cancelledScope, setOf("other"))
                val unpurgedPreview = rawSearchDb.readTranscriptPreview(previewKey)
                assertNotNull(unpurgedPreview)
                assertTrue(unpurgedPreview!!.messages.any { it.content == "pre-revocation-secret" })
                val unpurgedBodyCount =
                    rawSearchDb
                        .rawQuery(
                            "SELECT count(*) FROM bodies WHERE stored_id=?",
                            arrayOf(previewKey),
                        ).use { cursor ->
                            check(cursor.moveToFirst())
                            cursor.getInt(0)
                        }
                assertTrue(unpurgedBodyCount > 0)

                val freshNoticeRead = reopened.beginHistoryRead(previewKey, 0)
                reopened.recordHistory(
                    storedSessionId = previewKey,
                    messages =
                        listOf(
                            SessionMessage(
                                role = "user",
                                content = "notice-only",
                                serverId = 8L,
                                delegationNotice = Part.DelegationNotice(rawText = "post-regrant notice"),
                            ),
                        ),
                    latestPageHasMore = true,
                    read = freshNoticeRead,
                )
                val after = reopened.historyPreview(previewKey)
                assertNotNull(after)
                assertTrue(after!!.messages.none { it.content == "pre-revocation-secret" })
                assertTrue(after.messages.any { it.delegationNotice != null })
                assertTrue(reopened.search("pre-revocation-secret").isEmpty())
            }
        } finally {
            rawDb?.close()
            context.deleteDatabase("$dbName.${search.databaseOwner}.db")
            context
                .getSharedPreferences(dbName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
        }
    }

    @Test
    fun signedInPasswordLoginPersistsKeystoreHistoryAndDraftAcrossColdStartWithZeroResend() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val dbName = "mo_signed_in_upgrade_$suffix"
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val transport =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .proxy(Proxy.NO_PROXY)
                .build()
        val capturedState = AtomicReference("")
        val capturedChallenge = AtomicReference("")
        val sendCount = AtomicInteger(0)
        val server = MockWebServer()
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty().substringBefore('?')
                    val fullUrl = "https://127.0.0.1:${server.port}${request.path.orEmpty()}".toHttpUrlOrNull()
                    return when (path) {
                        "/api/auth/providers" ->
                            MockResponse()
                                .setHeader("Content-Type", "application/json")
                                .setBody("""{"providers":[{"name":"local","display_name":"Local","supports_password":true}]}""")
                        "/auth/native/authorize" -> {
                            capturedState.set(fullUrl?.queryParameter("state").orEmpty())
                            capturedChallenge.set(fullUrl?.queryParameter("code_challenge").orEmpty())
                            MockResponse()
                                .setResponseCode(200)
                                .setHeader("Set-Cookie", "hermes_broker=synth_broker; Path=/; HttpOnly; Secure")
                                .setBody("ok")
                        }
                        "/auth/password-login" -> {
                            val cookie = request.getHeader("Cookie").orEmpty()
                            val body = JSONObject(request.body.readUtf8())
                            val ok =
                                cookie.contains("hermes_broker=synth_broker") &&
                                    body.optString("provider") == "local" &&
                                    body.optString("username") == "synth-user-1" &&
                                    body.optString("password") == "lab-secret"
                            if (!ok) {
                                MockResponse().setResponseCode(401).setBody("""{"ok":false}""")
                            } else {
                                val next = "http://127.0.0.1:49152/cb?code=synth_code_1&state=${capturedState.get()}"
                                MockResponse()
                                    .setHeader("Content-Type", "application/json")
                                    .setBody(JSONObject().put("ok", true).put("next", next).toString())
                            }
                        }
                        "/auth/native/token" -> {
                            val body = JSONObject(request.body.readUtf8())
                            val verifier = body.optString("code_verifier")
                            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray())
                            val computed = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
                            if (body.optString("code") != "synth_code_1" || computed != capturedChallenge.get()) {
                                MockResponse().setResponseCode(400).setBody("""{"error":"pkce_mismatch"}""")
                            } else {
                                MockResponse()
                                    .setHeader("Content-Type", "application/json")
                                    .setBody(
                                        """{"provider":"local","token_type":"Bearer","access_token":"tok_access_1",""" +
                                            """"refresh_token":"tok_refresh_1","expires_at":4102444800,""" +
                                            """"user_id":"synth-user-1","login_id":"login-1"}""",
                                    )
                            }
                        }
                        "/api/auth/me" ->
                            if (request.getHeader("Authorization") == "Bearer tok_access_1") {
                                MockResponse()
                                    .setHeader("Content-Type", "application/json")
                                    .setBody("""{"authenticated":true,"provider":"local","user_id":"synth-user-1"}""")
                            } else {
                                MockResponse().setResponseCode(401)
                            }
                        else -> {
                            if (request.method in setOf("POST", "PUT", "PATCH") ||
                                request.getHeader("Upgrade")?.equals("websocket", ignoreCase = true) == true
                            ) {
                                sendCount.incrementAndGet()
                            }
                            MockResponse().setResponseCode(404)
                        }
                    }
                }
            }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val origin = "https://127.0.0.1:${server.port}/".toHttpUrl()
        var firstAuth: HermesNativeAuth? = null
        var reopenedAuth: HermesNativeAuth? = null
        var storage: AccountStorageScope? = null
        var cache: BotProfileCache? = null
        var offlineStore: BotProfileStore? = null
        var onlineStore: BotProfileStore? = null
        var offlineState: ChatState? = null
        var onlineState: ChatState? = null
        val search = LocalSessionSearch(context, dbName)
        try {
            val auth = HermesNativeAuth.forContext(context, origin, transport)
            firstAuth = auth
            runBlocking {
                val providers = auth.fetchAuthProviders()
                assertTrue(providers.any { it.name == "local" && it.supportsPassword })
                auth.signInWithPassword("local", "synth-user-1", "lab-secret".toCharArray())
            }
            assertEquals(NativeAccountIdentity("synth-user-1", "local"), auth.account)
            val savedCreds = KeystoreNativeCredentialStore(context, origin.toString()).read()
            assertNotNull(savedCreds)
            assertEquals("synth-user-1", savedCreds!!.userId)
            assertEquals("local", savedCreds.provider)
            assertEquals("tok_access_1", savedCreds.accessToken)
            assertEquals("tok_refresh_1", savedCreds.refreshToken)
            assertEquals("login-1", savedCreds.loginId)

            // Simulate a process restart: drop in-memory instance without wiping Keystore storage.
            auth.deactivate()
            val restarted = HermesNativeAuth.forContext(context, origin, transport)
            reopenedAuth = restarted
            assertEquals(NativeAccountIdentity("synth-user-1", "local"), restarted.account)
            val acctStorage = AccountStorageScope.forAccount(origin, checkNotNull(restarted.account))
            storage = acctStorage
            val initialCache = BotProfileCache(context, acctStorage.key)
            cache = initialCache
            initialCache.saveDirectory(NativeProfileDirectory("alpha", listOf("alpha", "beta")))

            val previewKey = profileSessionKey("alpha", "sess-upgrade-1")
            runBlocking {
                val read = search.beginHistoryRead(previewKey, 0)
                search.recordHistory(
                    storedSessionId = previewKey,
                    messages =
                        listOf(
                            SessionMessage("user", "old-user-msg", serverId = 1L),
                            SessionMessage("assistant", "old-assistant-reply", serverId = 2L),
                        ),
                    latestPageHasMore = false,
                    read = read,
                )
            }
            val draftSlot = localSessionSlot("alpha", "sess-upgrade-1", false)
            assertTrue(
                ComposerDraftStore(acctStorage.chatPreferences(context))
                    .save(draftSlot, ComposerQueue(), "phase2-upgrade-draft-keep"),
            )

            // Cold-start #1 (offline): directory fetch fails; cached Bot, history and draft survive with 0 sends.
            val offStore = testStore(BotProfileCache(context, acctStorage.key)) { throw ApiException("offline") }
            offlineStore = offStore
            val offDrafts = ComposerDraftStore(acctStorage.chatPreferences(context))
            val offState = ChatState(offDrafts).apply { logged = true }
            offlineState = offState
            val offSession = offState.trackSession("sess-upgrade-1", "alpha")
            val loadedOfflineDraft = offDrafts.read(draftSlot)
            assertEquals("phase2-upgrade-draft-keep", loadedOfflineDraft)
            offSession.composerEditor.edit { replace(0, length, loadedOfflineDraft) }
            assertFalse(offStore.directoryVerified)
            assertNotNull(offStore.directory)

            val reloadKey = mutableIntStateOf(0)
            ui.setContent {
                HermesTheme {
                    val showSessionHistory =
                        canDisplayBotProfile(
                            offSession.botProfile,
                            offStore.directory,
                            offStore.directoryVerified,
                            offStore.directoryDenied,
                        )
                    CachedSessionPreviewEffect(
                        session = offSession,
                        profiles = offStore,
                        searchKey = reloadKey.intValue,
                        showSessionHistory = showSessionHistory,
                        mixedForkHistory = false,
                        isLogged = { offState.logged },
                        authGeneration = { offState.authGeneration },
                        isSessionActive = { offState.sessions[offSession.key] === offSession },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, offStore.directory, offStore.directoryVerified, offStore.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        sourceOwner = { null },
                        sessionInvalidationEpoch = search::sessionInvalidationEpoch,
                        loadPreview = search::historyPreview,
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                }
            }
            ui.waitUntil(5_000L) { offSession.cachedPreview.size >= 2 }
            assertEquals("sess-upgrade-1", offSession.sessionId)
            assertEquals("alpha", offSession.botProfile)
            assertTrue(offSession.cachedPreview.any { msg -> msg.parts.any { it is Part.Text && it.text == "old-user-msg" } })
            assertTrue(offSession.cachedPreview.any { msg -> msg.parts.any { it is Part.Text && it.text == "old-assistant-reply" } })
            assertTrue(offDrafts.save(draftSlot, ComposerQueue(), "phase2-upgrade-draft-keep + edited"))
            assertEquals(0, sendCount.get())

            // Cold-start #2 (online): directory verifies cleanly; edited draft, history and Keystore login stay intact.
            val onStore =
                testStore(BotProfileCache(context, acctStorage.key)) {
                    NativeProfileDirectory("alpha", listOf("alpha", "beta"))
                }
            onlineStore = onStore
            val onDrafts = ComposerDraftStore(acctStorage.chatPreferences(context))
            val onState = ChatState(onDrafts).apply { logged = true }
            onlineState = onState
            runBlocking { onStore.refreshDirectory() }
            assertTrue(onStore.directoryVerified)
            assertEquals("phase2-upgrade-draft-keep + edited", onDrafts.read(draftSlot))
            val persistedHistory = runBlocking { search.historyPreview(previewKey) }
            assertNotNull(persistedHistory)
            assertTrue(persistedHistory!!.messages.any { it.content == "old-user-msg" })
            assertTrue(persistedHistory.messages.any { it.content == "old-assistant-reply" })
            assertEquals(
                NativeAccountIdentity("synth-user-1", "local"),
                KeystoreNativeCredentialStore(context, origin.toString()).read()?.account,
            )
            assertEquals(0, sendCount.get())
            assertEquals(5, server.requestCount)
        } finally {
            offlineStore?.close()
            onlineStore?.close()
            offlineState?.appScope?.cancel()
            onlineState?.appScope?.cancel()
            reopenedAuth?.clear()
            reopenedAuth?.deactivate()
            firstAuth?.clear()
            firstAuth?.deactivate()
            storage?.let { acct ->
                acct
                    .chatPreferences(context)
                    .edit()
                    .clear()
                    .commit()
                DeliveryEvidence(context, acct.key, "profile-cache").revoke("directory:restricted")
            }
            cache?.forgetDirectory(denied = false)
            cache?.clear()
            context.deleteDatabase("$dbName.${search.databaseOwner}.db")
            context
                .getSharedPreferences(dbName, Context.MODE_PRIVATE)
                .edit()
                .clear()
                .commit()
            server.shutdown()
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdown()
        }
    }
}
