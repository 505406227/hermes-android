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
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Collections
import java.util.UUID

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
}
