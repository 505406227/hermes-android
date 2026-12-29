package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PhoneStartupCacheDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private class FakePhoneLock(
        @Volatile var isUnlocked: Boolean = true,
    ) : PhoneLock {
        private val listeners = mutableListOf<() -> Unit>()

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable {
            listeners += onLock
            return AutoCloseable { listeners -= onLock }
        }

        fun lock() {
            isUnlocked = false
            listeners.toList().forEach { it() }
        }

        fun unlock() {
            isUnlocked = true
        }
    }

    private fun withIsolatedHome(block: (String, AccountStorageScope) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val home = UUID.randomUUID().toString().replace("-", "")
        val storage = AccountStorageScope.forAccount(phoneOrigin, NativeAccountIdentity(home, "device"))
        try {
            block(home, storage)
        } finally {
            storage
                .chatPreferences(context)
                .edit()
                .clear()
                .commit()
            BotProfileCache(context, storage.key).apply {
                forgetDirectory(denied = false)
                clear()
            }
            DeliveryEvidence(context, storage.key, "profile-cache").revoke("directory:restricted")
            DeliveryEvidence(context, storage.key, "template-owners").revoke("index")
            for (feature in listOf("groups", "templates", "mobile_reminder_roster", "library_artifacts", "artifact_discovery")) {
                context
                    .accountPreferences(feature, storage.key)
                    .edit()
                    .clear()
                    .commit()
            }
            context
                .accountPreferences("deniedPhysicalSessions", storage.key)
                .edit()
                .clear()
                .commit()
            context
                .accountPreferences("sessionDirectoryAccess", storage.key)
                .edit()
                .clear()
                .commit()
            context
                .accountPreferences("personalAccess", storage.key)
                .edit()
                .clear()
                .commit()
            context
                .accountPreferences("readingPositions", storage.key)
                .edit()
                .clear()
                .commit()
            context.deleteDatabase(storage.searchDatabaseName)
        }
    }

    @Test
    fun firstNewChatPreviewShowsDraftBeforeServiceStartsEditsAndHandsOffSelection() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val editorSlot = newComposerSlot("default")
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val owner = ChatState(drafts)
            try {
                owner.restoreDefaultComposer("default", hasSavedEditor = false, groupDraft = false)
                owner.composer.input = "offlinedraft"
                savePhoneStartupEditor(prefs, storage.key, drafts, owner.composer, previewEpoch = "")
                assertEquals(editorSlot, prefs.getString("mo_current_editor:${storage.key}", null))
            } finally {
                owner.dispose()
            }

            val active = mutableStateOf(true)
            val ready = mutableStateOf(false)
            var entered = 0
            val lock = FakePhoneLock(isUnlocked = true)
            var handoff: PhoneStartupHandoff? = null
            ui.setContent {
                HermesTheme {
                    PhoneStartupPreview(
                        home = home,
                        configuredModel = "sample",
                        onEnterChat = if (ready.value) ({ entered++ }) else null,
                        canSwitchRemote = true,
                        onSwitchRemote = {},
                        phoneLock = lock,
                        onHandoffChanged = { handoff = it },
                    ) { active.value }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("local-cached").assertIsDisplayed()
            ui.onNodeWithText("sample", substring = true).assertIsDisplayed()
            ui.onNodeWithText("暂不可发送", substring = true).assertIsDisplayed()
            ui.onAllNodesWithTag("composer-action").assertCountEquals(0)

            ui.onNodeWithTag("local-cached-draft").performTextReplacement("offlinedraft edited")
            ui.runOnIdle {
                assertEquals("offlinedraft edited", ComposerDraftStore(context, storage).read(editorSlot))
                val captured = requireNotNull(handoff)
                assertEquals(home, captured.home)
                assertEquals(storage.key, captured.accountKey)
                assertEquals("default", captured.bot)
                assertEquals(editorSlot, captured.slot)
                assertEquals("offlinedraft edited", captured.draftText)

                // Revalidate handoff into a real SessionState as MainActivity does after enterPhone().
                val workspaceComposer =
                    SessionState("editor-0").apply {
                        botProfile = "default"
                        bindDraft(ComposerDraftStore(context, storage), editorSlot)
                    }
                val withSelection = captured.copy(selection = TextRange(3, 12))
                val (selectionApplied, readingApplied) =
                    applyPhoneStartupHandoff(
                        handoff = withSelection,
                        accountKey = storage.key,
                        current = workspaceComposer,
                        isComposer = true,
                        canDisplay = { it == "default" },
                        sessionDenied = { false },
                    )
                assertTrue(selectionApplied)
                assertTrue(!readingApplied)
                assertEquals("offlinedraft edited", workspaceComposer.input)
                assertEquals(TextRange(3, 12), workspaceComposer.composerEditor.selection)
            }

            // Finishing startup preserves the very same editor until a requested handoff.
            ui.runOnIdle { ready.value = true }
            ui.onNodeWithTag("local-cached-draft").performTextReplacement("last offline edit")
            ui.runOnIdle {
                assertEquals(0, entered)
                assertEquals("last offline edit", drafts.read(editorSlot))
                assertEquals("last offline edit", handoff?.draftText)
                assertFalse(prefs.contains(KEY_DRAFT))
            }
            ui.onNodeWithTag("local-enter-chat").performClick()
            ui.runOnIdle { assertEquals(1, entered) }

            // Cancelling or losing the match immediately hides cached preview and drops handoff.
            ui.runOnIdle { active.value = false }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            ui.runOnIdle { assertNull(handoff) }
        }
    }

    @Test
    fun lockedDeviceAndLiveScreenOffNeverLeakDraftAndAllowSafeRemoteSwitch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val editorSlot = newComposerSlot("default")
            storage
                .chatPreferences(context)
                .edit()
                .putString("mo_current_editor:${storage.key}", editorSlot)
                .commit()
            ComposerDraftStore(context, storage).write(editorSlot, "secret-offline-draft")

            val lock = FakePhoneLock(isUnlocked = false)
            var switched = 0
            var handoff: PhoneStartupHandoff? = null
            val mountRevision = mutableStateOf(0)
            ui.setContent {
                HermesTheme {
                    androidx.compose.runtime.key(mountRevision.value) {
                        PhoneStartupPreview(
                            home = home,
                            canSwitchRemote = true,
                            onSwitchRemote = { switched++ },
                            phoneLock = lock,
                            onHandoffChanged = { handoff = it },
                        ) { true }
                    }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-locked").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            ui.onAllNodesWithText("secret-offline-draft", substring = true).assertCountEquals(0)
            ui.onNodeWithTag("local-switch-remote").performClick()
            ui.runOnIdle {
                assertEquals(1, switched)
                assertNull(handoff)
                lock.unlock()
                mountRevision.value++
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("local-cached-draft").performTextReplacement("secret-offline-draft-2")
            ui.runOnIdle { assertNotNull(handoff) }

            // Locking the screen immediately clears private preview and handoff.
            ui.runOnIdle { lock.lock() }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-locked").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            ui.onAllNodesWithText("secret-offline-draft-2", substring = true).assertCountEquals(0)
            ui.runOnIdle { assertNull(handoff) }
        }
    }

    @Test
    fun revokedDirectoryAndPendingPersonalSessionHideExistingSessionAndShowSafeAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val saved =
                SavedSession(
                    sid = "sess-private",
                    title = "PrivateTopic",
                    updatedAt = 500L,
                    historySid = "sess-private",
                    botProfile = "default",
                    sourceChannel = "local",
                )
            storage
                .chatPreferences(context)
                .edit()
                .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(saved)).toString())
                .putString(KEY_CURRENT, saved.localSlot)
                .commit()
            ComposerDraftStore(context, storage).write(saved.localSlot, "PrivateDraftText")
            BotProfileCache(context, storage.key).forgetDirectory(denied = true)

            val lock = FakePhoneLock(isUnlocked = true)
            val mountRevision = mutableStateOf(0)
            ui.setContent {
                HermesTheme {
                    androidx.compose.runtime.key(mountRevision.value) {
                        PhoneStartupPreview(
                            home = home,
                            canSwitchRemote = true,
                            onSwitchRemote = {},
                            phoneLock = lock,
                        ) { true }
                    }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-unavailable").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            ui.onAllNodesWithText("PrivateTopic", substring = true).assertCountEquals(0)
            ui.onAllNodesWithText("PrivateDraftText", substring = true).assertCountEquals(0)
            ui.onNodeWithTag("local-switch-remote").assertIsDisplayed()

            // Restoring directory while personalAccess still marks the session pending must still block it.
            ui.runOnIdle {
                BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
                context
                    .accountPreferences("personalAccess", storage.key)
                    .edit()
                    .putStringSet("pending", setOf(profileSessionKey("default", "sess-private")))
                    .commit()
                mountRevision.value++
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-unavailable").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onAllNodesWithText("PrivateTopic", substring = true).assertCountEquals(0)
            ui.onAllNodesWithText("PrivateDraftText", substring = true).assertCountEquals(0)
        }
    }

    @Test
    fun aFirstQualifiedDraftWithoutAPointerRequiresExactlyOneUnambiguousOwner() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val accounts = BotProfileCache(context, storage.key)
            val slot = newComposerSlot("default")
            val single = NativeProfileDirectory("default", listOf("default"))

            fun snapshot() = PhoneStartupCache(context, home, FakePhoneLock())
            accounts.saveDirectory(single)
            assertNull(snapshot().destination)
            drafts.write(slot, "offlinedraft")
            drafts.write("new", "unknown-owner")
            assertNull(snapshot().destination)
            drafts.write("new", "")
            accounts.saveDirectory(NativeProfileDirectory("default", listOf("default", "other")))
            assertNull(snapshot().destination)
            accounts.restrictDirectory(setOf("default"))
            accounts.saveDirectory(single)
            val preferences = BotProfilePreferences(prefs, storage.key)
            val inferred = snapshot()
            assertTrue(inferred.allowed())
            preferences.select("other")
            assertFalse(inferred.allowed())
            assertFalse(inferred.replace("offlinedraft", "wrong owner"))
            assertNull(snapshot().destination)
            preferences.select(null)
            val unbound = snapshot()
            drafts.write("new", "another unresolved draft")
            assertFalse(unbound.allowed())
            drafts.write("new", "")
            for (key in listOf(KEY_DRAFT, KEY_CURRENT, KEY_SESSIONS, "mo_current_room:${storage.key}")) {
                prefs.edit().putString(key, "existing").apply()
                assertNull(snapshot().destination)
                prefs.edit().remove(key).apply()
            }
            val groups = context.accountPreferences("groups", storage.key)
            groups.edit().putString("bind:$slot", "pending-group").apply()
            assertNull(snapshot().destination)
            groups.edit().clear().apply()
            val preview = snapshot()
            assertEquals(slot, preview.destination?.slot)
            assertEquals("offlinedraft", preview.draft)
            assertTrue(preview.allowed())
            assertFalse(prefs.contains("mo_current_editor:${storage.key}"))
            assertTrue(preview.replace("offlinedraft", "offlinedraft continued"))
            assertEquals(slot, prefs.getString("mo_current_editor:${storage.key}", null))
            assertTrue(preview.allowed())
            assertEquals("offlinedraft continued", snapshot().draft)
            assertFalse(prefs.contains(KEY_DRAFT))
        }
    }

    @Test
    fun sameNameRegrantCannotReopenTheOldDraft() = checkReplacementOwner(newLogin = false)

    @Test
    fun replacementLoginCannotReuseAnEarlierPreview() = checkReplacementOwner(newLogin = true)

    private fun checkReplacementOwner(newLogin: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val slot = newComposerSlot("default")
            val directory = NativeProfileDirectory("default", listOf("default"))
            val before = BotProfileCache(context, storage.key)
            before.saveDirectory(directory)
            drafts.write(slot, "original")
            val editorKey = "mo_current_editor:${storage.key}"
            prefs.edit().putString(editorKey, slot).apply()

            fun snapshot() = PhoneStartupCache(context, home, FakePhoneLock())
            val original = snapshot()
            assertTrue(original.allowed())
            if (newLogin) {
                before.clear()
            } else {
                before.restrictDirectory(emptySet())
            }
            val replacement = BotProfileCache(context, storage.key)
            replacement.saveDirectory(directory)
            assertTrue(replacement.hasModelPreferenceReceipt("default"))
            assertFalse(original.allowed())
            assertNull(original.handoff("original", TextRange(2), null, false))
            assertNull(snapshot().destination)
            prefs.edit().remove(editorKey).apply()
            assertNull(snapshot().destination)
            assertEquals("original", drafts.read(slot))
            val epoch = requireNotNull(replacement.phonePreviewEpoch("default"))
            val current =
                SessionState("new-login").apply {
                    botProfile = "default"
                    bindDraft(drafts, slot)
                }
            savePhoneStartupEditor(prefs, storage.key, drafts, current, epoch)
            assertNull(snapshot().destination)
            // Only a new draft after explicitly clearing the old text belongs to the new grant.
            current.input = ""
            savePhoneStartupEditor(prefs, storage.key, drafts, current, epoch)
            current.input = "new draft"
            assertEquals("new draft", snapshot().draft)
            assertFalse(original.replace("original", "late"))
            assertEquals("new draft", drafts.read(slot))
        }
    }

    @Test
    fun aCachedHistoryUsesItsExactAliasAndNeverWritesAfterRevocation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val session =
                SavedSession(
                    sid = "continuation",
                    botProfile = "default",
                    historySid = "original",
                    sourceChannel = "local",
                )
            storage
                .chatPreferences(context)
                .edit()
                .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(session)).toString())
                .putString(KEY_CURRENT, session.localSlot)
                .commit()
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val key = profileSessionKey("default", "original")
            val search = LocalSessionSearch(context, storage.searchDatabaseName)
            runBlocking {
                search.recordHistory(
                    key,
                    listOf(
                        SessionMessage("user", "first", serverId = 10L),
                        SessionMessage("assistant", "answer", serverId = 11L),
                        SessionMessage("user", "follow up", serverId = 12L),
                    ),
                    latestPageHasMore = false,
                )
            }
            val reading = ChatReadingPositionStore(context.accountPreferences("readingPositions", storage.key), storage.key)
            val position = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 11L, null, 0L), null, 64, 100)), 78)
            reading.save("default", "original", position)
            val preview = PhoneStartupCache(context, home, FakePhoneLock())
            val history = requireNotNull(runBlocking { preview.history() })
            assertEquals(11L, history.anchors[history.initialAnchorIndex].server)
            assertEquals(14, history.initialOffset)
            assertTrue(preview.saveReadingPosition(null))
            assertNull(reading.peek("default", "original"))
            assertTrue(preview.saveReadingPosition(position))
            context
                .accountPreferences("deniedPhysicalSessions", storage.key)
                .edit()
                .putBoolean(key, true)
                .commit()
            assertNull(runBlocking { preview.history() })
            assertFalse(preview.saveReadingPosition(null))
            assertEquals(position, reading.peek("default", "original"))
            assertNull(reading.peek("default", "continuation"))
        }
    }

    @Test
    fun firstRosterRevokesTheCachedBotBeforeActiveReturns503() = checkInterruptedDirectory(cancel = false)

    @Test
    fun firstRosterRevokesTheCachedBotBeforeActiveIsCancelled() = checkInterruptedDirectory(cancel = true)

    private fun checkInterruptedDirectory(cancel: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val slot = newComposerSlot("previous")
            storage
                .chatPreferences(context)
                .edit()
                .putString("mo_current_editor:${storage.key}", slot)
                .commit()
            val profiles = BotProfileCache(context, storage.key)
            profiles.saveDirectory(NativeProfileDirectory("previous", listOf("previous", "retained")))
            val drafts = ComposerDraftStore(context, storage)
            drafts.write(slot, "offline text")
            val lock = FakePhoneLock()
            val observed = mutableStateOf<Set<String>?>(null)
            var handoff: PhoneStartupHandoff? = null
            ui.setContent {
                HermesTheme {
                    PhoneStartupPreview(
                        home = home,
                        phoneLock = lock,
                        authorized = { observed.value?.contains(it) != false },
                        onHandoffChanged = { handoff = it },
                    ) { true }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("local-cached-draft").performTextReplacement("last authorized edit")
            ui.runOnIdle { assertNotNull(handoff) }

            val activeRead = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        check(request.method == "GET" && request.url.host == phoneOrigin.host)
                        val active = request.url.encodedPath == "/api/profiles/active"
                        check(active || request.url.encodedPath == "/api/profiles")
                        if (active) {
                            activeRead.complete(Unit)
                            release.await(15, TimeUnit.SECONDS)
                        }
                        val body = if (active) "{}" else """{"profiles":[{"name":"retained"},{"name":"newcomer"}]}"""
                        Response
                            .Builder()
                            .request(request)
                            .code(if (active) 503 else 200)
                            .protocol(Protocol.HTTP_1_1)
                            .message("synthetic")
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            val gateway = NativeGateway(phoneOrigin, client) { storage.identity }
            try {
                gateway.installPhoneAccess(context)
                runBlocking {
                    val opening =
                        async {
                            runCatching { readPhoneStartupDirectory(gateway, storage) { observed.value = it } }
                        }
                    withTimeout(12_000L) { activeRead.await() }
                    // Check both revocation paths before unblocking the second request.
                    ui.waitUntil(5_000L) {
                        ui.onAllNodesWithTag("local-cached-unavailable").fetchSemanticsNodes().isNotEmpty()
                    }
                    ui.onAllNodesWithText("last authorized edit").assertCountEquals(0)
                    ui.runOnIdle {
                        assertEquals(setOf("retained", "newcomer"), observed.value)
                        assertNull(handoff)
                    }
                    assertEquals(listOf("retained"), profiles.directory()?.profiles)
                    assertFalse(profiles.hasModelPreferenceReceipt("previous"))
                    assertFalse(profiles.hasModelPreferenceReceipt("newcomer"))
                    assertTrue(profiles.hasModelPreferenceReceipt("retained"))
                    if (cancel) {
                        opening.cancelAndJoin()
                        assertTrue(opening.isCancelled)
                    } else {
                        release.countDown()
                        val issue = opening.await().exceptionOrNull()
                        assertEquals(503, (issue as? ApiException)?.httpCode)
                    }
                }
                val snapshot = PhoneStartupCache(context, home, lock)
                assertEquals(PhoneStartupResolution.Unavailable(PhoneStartupUnavailableReason.UNAUTHORIZED), snapshot.resolution)
                assertFalse(snapshot.replace("last authorized edit", "rejected"))
                assertEquals("last authorized edit", drafts.read(slot))
                assertNull(gateway.knownDirectory)
            } finally {
                release.countDown()
                gateway.invalidateAuthentication()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    private fun revokeMountedSession(revoke: (Context, String, SavedSession) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val saved =
                SavedSession(
                    sid = "session",
                    title = "Session title",
                    historySid = "history",
                    confirmedSid = "confirmed",
                    botProfile = "default",
                    sourceChannel = "local",
                )
            val prefs = storage.chatPreferences(context)
            prefs
                .edit()
                .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(saved)).toString())
                .putString(KEY_CURRENT, saved.localSlot)
                .commit()
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val drafts = ComposerDraftStore(context, storage)
            drafts.write(saved.localSlot, "private draft")
            val lock = FakePhoneLock()
            var handoff: PhoneStartupHandoff? = null
            ui.setContent {
                HermesTheme {
                    PhoneStartupPreview(home, phoneLock = lock, onHandoffChanged = { handoff = it }) { true }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("local-cached-draft").performTextReplacement("last authorized edit")
            ui.runOnIdle {
                assertNotNull(handoff)
                revoke(context, storage.key, saved)
                // Revocation must invalidate the handoff before the next edit or UI remount.
                assertNull(handoff)
            }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            ui.onAllNodesWithText("Session title").assertCountEquals(0)
            ui.onAllNodesWithText("last authorized edit").assertCountEquals(0)
            ui.onNodeWithTag("local-cached-unavailable").assertIsDisplayed()
            assertEquals("last authorized edit", drafts.read(saved.localSlot))
            assertFalse(prefs.contains(KEY_DRAFT))
        }
    }

    @Test
    fun anIdleEditorImmediatelyHidesOnPhysicalAliasRevocation() =
        revokeMountedSession { context, key, saved ->
            context
                .accountPreferences("deniedPhysicalSessions", key)
                .edit()
                .putBoolean(profileSessionKey(saved.botProfile, requireNotNull(saved.confirmedSid)), true)
                .apply()
        }

    @Test
    fun anIdleEditorImmediatelyHidesOnPendingPersonalConfirmation() =
        revokeMountedSession { context, key, saved ->
            context
                .accountPreferences("personalAccess", key)
                .edit()
                .putStringSet("pending", setOf(profileSessionKey(saved.botProfile, requireNotNull(saved.historySid))))
                .apply()
        }

    @Test
    fun anIdleEditorImmediatelyHidesOnDirectoryDenial() =
        revokeMountedSession { context, key, _ ->
            context
                .accountPreferences("sessionDirectoryAccess", key)
                .edit()
                .putBoolean("default", true)
                .apply()
        }

    @Test
    fun anIdleEditorImmediatelyHidesWhenTheLoginChanges() =
        revokeMountedSession { context, key, _ ->
            BotProfileCache(context, key).clear()
            DeliveryEvidence(context, key, "profile-cache").revoke("default")
        }

    @Test
    fun returningWithoutScreenOffRechecksReceiptsBeforeShowingText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val slot = newComposerSlot("default")
            storage
                .chatPreferences(context)
                .edit()
                .putString("mo_current_editor:${storage.key}", slot)
                .commit()
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            ComposerDraftStore(context, storage).write(slot, "resuming")
            val lock = FakePhoneLock()
            var handoff: PhoneStartupHandoff? = null
            lateinit var lifecycleState: LifecycleRegistry
            ui.setContent {
                val owner =
                    remember {
                        object : LifecycleOwner {
                            override val lifecycle =
                                LifecycleRegistry(this).apply {
                                    currentState = Lifecycle.State.RESUMED
                                    lifecycleState = this
                                }
                        }
                    }
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    HermesTheme {
                        PhoneStartupPreview(home, phoneLock = lock, onHandoffChanged = { handoff = it }) { true }
                    }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithTag("local-cached-draft").performTextReplacement("last edit")
            ui.runOnIdle {
                assertNotNull(handoff)
                lifecycleState.currentState = Lifecycle.State.STARTED
                assertNull(handoff)
            }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            assertTrue(DeliveryEvidence(context, storage.key, "profile-cache").revoke("default"))
            ui.runOnIdle { lifecycleState.currentState = Lifecycle.State.RESUMED }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-unavailable").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onAllNodesWithText("last edit").assertCountEquals(0)
            ui.runOnIdle { assertNull(handoff) }
        }
    }

    @Test
    fun existingViewOnlySessionShowsTitleWithoutEditorAndNoCacheShowsEmptyAction() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val lock = FakePhoneLock(isUnlocked = true)
            val mountRevision = mutableStateOf(0)
            ui.setContent {
                HermesTheme {
                    androidx.compose.runtime.key(mountRevision.value) {
                        PhoneStartupPreview(
                            home = home,
                            canSwitchRemote = true,
                            onSwitchRemote = {},
                            phoneLock = lock,
                        ) { true }
                    }
                }
            }
            // No saved pointer yet -> safe empty state without guessing a bot/session.
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-empty").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onAllNodesWithTag("local-cached").assertCountEquals(0)
            ui.onNodeWithTag("local-switch-remote").assertIsDisplayed()

            // Authorized view-only existing session -> shows title read-only, no draft editor.
            val viewOnly =
                SavedSession(
                    sid = "sess-ro",
                    title = "ReadOnlyThread",
                    updatedAt = 700L,
                    historySid = "sess-ro",
                    botProfile = "default",
                    sourceChannel = "telegram",
                    legacyUnattachable = false,
                )
            ui.runOnIdle {
                storage
                    .chatPreferences(context)
                    .edit()
                    .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(viewOnly)).toString())
                    .putString(KEY_CURRENT, viewOnly.localSlot)
                    .commit()
                mountRevision.value++
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached").fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("ReadOnlyThread").assertIsDisplayed()
            ui.onAllNodesWithTag("local-cached-draft").assertCountEquals(0)
            ui.onNodeWithText("暂不可编辑", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun untouchedUpgradeWithoutPointerHoldsDraftAcrossBlockedSecondReadAndDropsOnRevocation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val slot = newComposerSlot("default")
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            drafts.write(slot, "offlinedraft")
            assertFalse(prefs.contains("mo_current_editor:${storage.key}"))

            val lock = FakePhoneLock(isUnlocked = true)
            val previewActive = mutableStateOf(true)
            var handoff: PhoneStartupHandoff? = null
            val profilesReads = AtomicInteger(0)
            val secondReadStarted = CountDownLatch(1)
            val releaseSecondRead = CountDownLatch(1)
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val path = request.url.encodedPath
                        val (code, body) =
                            when (path) {
                                "/api/profiles" ->
                                    if (profilesReads.incrementAndGet() == 1) {
                                        200 to """{"profiles":[{"name":"default"}]}"""
                                    } else {
                                        secondReadStarted.countDown()
                                        releaseSecondRead.await(15, TimeUnit.SECONDS)
                                        200 to """{"profiles":[{"name":"other"}]}"""
                                    }
                                "/api/profiles/active" ->
                                    if (profilesReads.get() <= 1) {
                                        200 to """{"active":"default","current":"default"}"""
                                    } else {
                                        503 to "{}"
                                    }
                                else -> 503 to "{}"
                            }
                        Response
                            .Builder()
                            .request(request)
                            .code(code)
                            .protocol(Protocol.HTTP_1_1)
                            .message("synthetic")
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            val gateway = NativeGateway(phoneOrigin, client) { storage.identity }
            val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            var profiles: BotProfileStore? = null
            var state: ChatState? = null
            val composerReady = mutableStateOf(false)
            val sent = mutableListOf<String>()
            try {
                gateway.installPhoneAccess(context)
                ui.setContent {
                    val themePrefs = remember { HermesThemePreferences.create(context) }
                    val themeLibrary = remember(themePrefs) { ThemeLibrary(themePrefs) }
                    HermesAppTheme(preferences = themePrefs, minimal = false, themeLibrary = themeLibrary) {
                        if (!composerReady.value) {
                            PhoneStartupPreview(
                                home = home,
                                configuredModel = "sample",
                                phoneLock = lock,
                                onHandoffChanged = { handoff = it },
                            ) { previewActive.value }
                        } else {
                            val activeState = checkNotNull(state)
                            val activeProfiles = checkNotNull(profiles)
                            val session = activeState.current
                            ChatComposer(
                                p = LocalPalette.current,
                                session = session,
                                queue = session.queue,
                                actions =
                                    composerQueueActions(
                                        state = activeState,
                                        session = session,
                                        allowSend = { activeProfiles.canStartChat(session.botProfile) },
                                        onResumeComposer = {},
                                    ),
                                runningInput = RunningInput.Queue,
                                onSend = { sent += it },
                                onStop = {},
                                allowSend = activeProfiles.canStartChat(session.botProfile),
                                allowDraft =
                                    canDisplayBotProfile(
                                        session.botProfile,
                                        activeProfiles.directory,
                                        activeProfiles.directoryVerified,
                                        activeProfiles.directoryDenied,
                                    ),
                            )
                        }
                    }
                }
                ui.waitUntil(5_000L) {
                    ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
                }
                ui.onNodeWithText("offlinedraft").assertIsDisplayed()
                ui.onAllNodesWithText("default", substring = true).assertCountEquals(1)
                ui.onAllNodesWithText("暂不可发送", substring = true).assertCountEquals(1)
                ui.onAllNodesWithText("本机草稿", substring = true).assertCountEquals(0)
                ui.onAllNodesWithTag("composer-action").assertCountEquals(0)
                ui.runOnIdle {
                    assertNull(handoff)
                    assertFalse(prefs.contains("mo_current_editor:${storage.key}"))
                }

                // Live enterPhone directory read succeeds, then foreground refresh blocks on the 2nd /api/profiles.
                val liveDir = runBlocking { readPhoneStartupDirectory(gateway, storage) {} }
                assertEquals(listOf("default"), liveDir.profiles)
                val botPrefs = BotProfilePreferences(prefs, storage.key)
                ui.runOnIdle {
                    val store = BotProfileStore(context, storage.key, gateway, botPrefs)
                    assertTrue(store.adoptVerifiedDirectory(gateway, gateway.authenticationGeneration))
                    val chat = ChatState(drafts).apply { logged = true }
                    assertTrue(
                        prebindPhoneStartupDestination(
                            context = context,
                            storage = storage,
                            prefs = prefs,
                            preferences = botPrefs,
                            drafts = drafts,
                            state = chat,
                            liveDirectory = gateway.knownDirectory,
                            phoneLock = lock,
                        ),
                    )
                    assertEquals("default", chat.composer.botProfile)
                    assertEquals(slot, chat.composer.composerSlot)
                    assertEquals("offlinedraft", chat.composer.input)
                    assertFalse(prefs.contains("mo_current_editor:${storage.key}"))
                    profiles = store
                    state = chat
                    previewActive.value = false
                    composerReady.value = true
                }

                bgScope.launch { runCatching { profiles?.refreshInForeground("default") } }
                assertTrue(secondReadStarted.await(10, TimeUnit.SECONDS))

                // Frame 0 while 2nd directory read is blocked: draft is present, never falls back to "保存草稿", send enabled.
                ui.onNodeWithText("offlinedraft").assertIsDisplayed()
                ui.onAllNodesWithText("保存草稿").assertCountEquals(0)
                ui.onNodeWithTag("composer-action").assertIsDisplayed().assertIsEnabled()
                ui.runOnIdle {
                    assertTrue(checkNotNull(profiles).directoryVerified)
                    assertTrue(checkNotNull(profiles).canStartChat("default"))
                    assertTrue(sent.isEmpty())
                }

                // Second /api/profiles revokes "default": live send must drop immediately and composer unmounts.
                releaseSecondRead.countDown()
                ui.waitUntil(5_000L) { !checkNotNull(profiles).canStartChat("default") }
                // ChatComposer returns early when allowDraft becomes false on Bot revocation.
                ui.onNodeWithTag("composer-action").assertDoesNotExist()
                ui.runOnIdle {
                    assertFalse(checkNotNull(profiles).directoryVerified)
                    assertFalse("default" in checkNotNull(profiles).directory?.profiles.orEmpty())
                    assertTrue(sent.isEmpty())
                }
            } finally {
                releaseSecondRead.countDown()
                bgScope.cancel()
                ui.runOnIdle {
                    profiles?.close()
                    state?.dispose()
                }
                gateway.invalidateAuthentication()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun manualEnterPreservesNonCollapsedSelectionAndUnverifiedLockedOrCrossAccountNeverElevatesSend() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            withIsolatedHome { otherHome, otherStorage ->
                val prefs = storage.chatPreferences(context)
                val drafts = ComposerDraftStore(context, storage)
                val slot = newComposerSlot("default")
                BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
                drafts.write(slot, "offlinedraft")

                val lock = FakePhoneLock(isUnlocked = true)
                val ready = mutableStateOf(false)
                val showComposer = mutableStateOf(false)
                var entered = 0
                var handoff: PhoneStartupHandoff? = null
                val sent = mutableListOf<String>()
                val unverifiedClient = OkHttpClient.Builder().build()
                val unverifiedGateway = NativeGateway(phoneOrigin, unverifiedClient) { storage.identity }
                var unverifiedProfiles: BotProfileStore? = null
                var unverifiedState: ChatState? = null
                try {
                    ui.setContent {
                        val themePrefs = remember { HermesThemePreferences.create(context) }
                        val themeLibrary = remember(themePrefs) { ThemeLibrary(themePrefs) }
                        HermesAppTheme(preferences = themePrefs, minimal = false, themeLibrary = themeLibrary) {
                            if (!showComposer.value) {
                                PhoneStartupPreview(
                                    home = home,
                                    configuredModel = "sample",
                                    phoneLock = lock,
                                    onHandoffChanged = { handoff = it },
                                    onEnterChat = if (ready.value) ({ entered++ }) else null,
                                ) { true }
                            } else {
                                val activeState = checkNotNull(unverifiedState)
                                val activeProfiles = checkNotNull(unverifiedProfiles)
                                val session = activeState.current
                                ChatComposer(
                                    p = LocalPalette.current,
                                    session = session,
                                    queue = session.queue,
                                    actions =
                                        composerQueueActions(
                                            state = activeState,
                                            session = session,
                                            allowSend = { activeProfiles.canStartChat(session.botProfile) },
                                            onResumeComposer = {},
                                        ),
                                    runningInput = RunningInput.Queue,
                                    onSend = { sent += it },
                                    onStop = {},
                                    allowSend = activeProfiles.canStartChat(session.botProfile),
                                    allowDraft =
                                        canDisplayBotProfile(
                                            session.botProfile,
                                            activeProfiles.directory,
                                            activeProfiles.directoryVerified,
                                            activeProfiles.directoryDenied,
                                        ),
                                )
                            }
                        }
                    }
                    ui.waitUntil(5_000L) {
                        ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
                    }
                    ui.onNodeWithTag("local-cached-draft").performTextReplacement("offlinedraftz")
                    ui.runOnIdle {
                        assertEquals(slot, prefs.getString("mo_current_editor:${storage.key}", null))
                        ready.value = true
                    }
                    ui.onNodeWithTag("local-enter-chat").assertIsDisplayed().performClick()
                    ui.onNodeWithText("草稿已保存").assertIsDisplayed()
                    ui.onAllNodesWithText("暂不可发送", substring = true).assertCountEquals(0)

                    val botPrefs = BotProfilePreferences(prefs, storage.key)
                    ui.runOnIdle {
                        assertEquals(1, entered)
                        val captured = requireNotNull(handoff).copy(selection = TextRange(3, 11))

                        // Locked screen blocks prebind completely.
                        val lockedState = ChatState(drafts).apply { logged = true }
                        try {
                            assertFalse(
                                prebindPhoneStartupDestination(
                                    context,
                                    storage,
                                    prefs,
                                    botPrefs,
                                    drafts,
                                    lockedState,
                                    liveDirectory = NativeProfileDirectory("default", listOf("default")),
                                    phoneLock = FakePhoneLock(isUnlocked = false),
                                ),
                            )
                            assertEquals("", lockedState.composer.input)
                        } finally {
                            lockedState.dispose()
                        }

                        // Cross-account scope never reads another home's draft or accepts its handoff.
                        val otherPrefs = otherStorage.chatPreferences(context)
                        val otherDrafts = ComposerDraftStore(context, otherStorage)
                        val otherBotPrefs = BotProfilePreferences(otherPrefs, otherStorage.key)
                        val otherState = ChatState(otherDrafts).apply { logged = true }
                        try {
                            assertFalse(
                                prebindPhoneStartupDestination(
                                    context,
                                    otherStorage,
                                    otherPrefs,
                                    otherBotPrefs,
                                    otherDrafts,
                                    otherState,
                                    liveDirectory = null,
                                    phoneLock = lock,
                                ),
                            )
                            assertEquals("", otherState.composer.input)
                            prebindPhoneStartupDestination(
                                context,
                                otherStorage,
                                otherPrefs,
                                otherBotPrefs,
                                otherDrafts,
                                otherState,
                                liveDirectory = NativeProfileDirectory("default", listOf("default")),
                                phoneLock = lock,
                            )
                            assertEquals("", otherState.composer.input)
                            assertEquals(
                                false to false,
                                applyPhoneStartupHandoff(
                                    handoff = captured,
                                    accountKey = otherStorage.key,
                                    current = otherState.composer,
                                    isComposer = true,
                                    canDisplay = { it == "default" },
                                    sessionDenied = { false },
                                ),
                            )
                            assertFalse(otherHome == home)
                        } finally {
                            otherState.dispose()
                        }

                        // Unverified gateway (cache only, knownDirectory == null) NEVER elevates to sendable,
                        // yet prebound authorized draft stays visible with non-collapsed selection preserved.
                        val store = BotProfileStore(context, storage.key, unverifiedGateway, botPrefs)
                        assertFalse(store.adoptVerifiedDirectory(unverifiedGateway, unverifiedGateway.authenticationGeneration))
                        assertFalse(store.directoryVerified)
                        assertFalse(store.canStartChat("default"))

                        val chat = ChatState(drafts).apply { logged = true }
                        assertTrue(
                            prebindPhoneStartupDestination(
                                context,
                                storage,
                                prefs,
                                botPrefs,
                                drafts,
                                chat,
                                liveDirectory = null,
                                phoneLock = lock,
                            ),
                        )
                        assertEquals("offlinedraftz", chat.composer.input)
                        val (selApplied, _) =
                            applyPhoneStartupHandoff(
                                handoff = captured,
                                accountKey = storage.key,
                                current = chat.composer,
                                isComposer = true,
                                canDisplay = { it == "default" },
                                sessionDenied = { false },
                            )
                        assertTrue(selApplied)
                        assertEquals(TextRange(3, 11), chat.composer.composerEditor.selection)

                        unverifiedProfiles = store
                        unverifiedState = chat
                        showComposer.value = true
                    }

                    // Draft is visible without placeholder flash, while send remains strictly disabled (no mis-send).
                    ui.onNodeWithText("offlinedraftz").assertIsDisplayed()
                    ui.onAllNodesWithText("保存草稿").assertCountEquals(0)
                    ui.onNodeWithTag("composer-action").assertIsNotEnabled()
                    ui.runOnIdle {
                        assertTrue(sent.isEmpty())
                        // Revoking the bot directory immediately blocks further prebind.
                        context
                            .accountPreferences("sessionDirectoryAccess", storage.key)
                            .edit()
                            .putBoolean("default", true)
                            .commit()
                        val revokedState = ChatState(drafts).apply { logged = true }
                        try {
                            assertFalse(
                                prebindPhoneStartupDestination(
                                    context,
                                    storage,
                                    prefs,
                                    botPrefs,
                                    drafts,
                                    revokedState,
                                    liveDirectory = NativeProfileDirectory("default", listOf("default")),
                                    phoneLock = lock,
                                ),
                            )
                        } finally {
                            revokedState.dispose()
                        }
                        // Invalidated gateway authentication cannot adopt any directory.
                        val priorGen = unverifiedGateway.authenticationGeneration
                        unverifiedGateway.invalidateAuthentication()
                        assertFalse(checkNotNull(unverifiedProfiles).adoptVerifiedDirectory(unverifiedGateway, priorGen))
                    }
                } finally {
                    ui.runOnIdle {
                        unverifiedProfiles?.close()
                        unverifiedState?.dispose()
                    }
                    unverifiedGateway.invalidateAuthentication()
                    unverifiedClient.dispatcher.executorService.shutdown()
                }
            }
        }
    }

    @Test
    fun existingSessionPrebindPreservesDraftReadingPositionViewOnlyAndBlocksDenied() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { _, storage ->
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val botPrefs = BotProfilePreferences(prefs, storage.key)
            val lock = FakePhoneLock(isUnlocked = true)
            val liveDir = NativeProfileDirectory("default", listOf("default"))
            BotProfileCache(context, storage.key).saveDirectory(liveDir)

            val saved =
                SavedSession(
                    sid = "sess-existing",
                    title = "ExistingChat",
                    updatedAt = 900L,
                    historySid = "hist-existing",
                    botProfile = "default",
                    sourceChannel = "local",
                )
            prefs
                .edit()
                .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(saved)).toString())
                .putString(KEY_CURRENT, saved.localSlot)
                .commit()
            drafts.write(saved.localSlot, "follow-up draft")
            val reading = ChatReadingPositionStore(context.accountPreferences("readingPositions", storage.key), storage.key)
            val pos = ChatReadingPosition(listOf(ReadingMark(ReadingRow("assistant", 8L, null, 0L), null, 40, 120)), 75)
            reading.save("default", "hist-existing", pos)

            val chat = ChatState(drafts).apply { logged = true }
            try {
                assertTrue(prebindPhoneStartupDestination(context, storage, prefs, botPrefs, drafts, chat, liveDir, lock))
                assertEquals("ExistingChat", chat.current.title)
                assertEquals("follow-up draft", chat.current.input)
                assertEquals(pos, chat.current.readingPosition)
                assertFalse(chat.current.directoryViewOnly)
            } finally {
                chat.dispose()
            }

            // View-only existing session prebinds strictly read-only.
            val viewOnly = saved.copy(legacyUnattachable = true)
            prefs
                .edit()
                .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(viewOnly)).toString())
                .putString(KEY_CURRENT, viewOnly.localSlot)
                .commit()
            val roChat = ChatState(drafts).apply { logged = true }
            try {
                assertTrue(prebindPhoneStartupDestination(context, storage, prefs, botPrefs, drafts, roChat, liveDir, lock))
                assertTrue(roChat.current.directoryViewOnly)
            } finally {
                roChat.dispose()
            }

            // Pending personal confirmation blocks prebind.
            context
                .accountPreferences("personalAccess", storage.key)
                .edit()
                .putStringSet("pending", setOf(profileSessionKey("default", "hist-existing")))
                .commit()
            val deniedChat = ChatState(drafts).apply { logged = true }
            try {
                assertFalse(prebindPhoneStartupDestination(context, storage, prefs, botPrefs, drafts, deniedChat, liveDir, lock))
                assertEquals(deniedChat.composer.key, deniedChat.currentKey)
            } finally {
                deniedChat.dispose()
            }
        }
    }

    @Test
    fun deletedAndRecreatedSameNamedBotIsolatesPriorDraftDetailsAvatarAndPreviewEpoch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val cache = BotProfileCache(context, storage.key)
            val both = NativeProfileDirectory("default", listOf("default", "alpha"))
            val onlyDefault = NativeProfileDirectory("default", listOf("default"))
            cache.saveDirectory(both)

            val summary = BotProfileSummary("alpha", "Old Alpha", "Old Title", hasAvatar = true, revision = 1L, botMetadata = null)
            val details = BotProfileDetails(summary, "old desc", "old soul", "old-model", "old-provider")
            cache.save(summary, details)
            val pendingFieldDraft = BotFieldDraft("new-model", "old-provider", baseline = "sig", pending = true, reviewed = false)
            cache.saveDraft("alpha", BotProfileField.Model, pendingFieldDraft)
            val staging = cache.avatarStagingFile()
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            try {
                cache.stageAvatar(staging, bitmap)
                cache.publishAvatar("alpha", staging)
            } finally {
                bitmap.recycle()
                cache.discardAvatarStaging(staging)
            }
            val slot = newComposerSlot("alpha")
            drafts.write(slot, "alpha composer text")
            prefs.edit().putString("mo_current_editor:${storage.key}", slot).commit()

            val epochBefore = requireNotNull(cache.phonePreviewEpoch("alpha"))
            assertNotNull(cache.read("alpha"))
            assertEquals(pendingFieldDraft, cache.draft("alpha", BotProfileField.Model))
            assertNotNull(cache.avatar("alpha"))
            assertEquals("alpha composer text", PhoneStartupCache(context, home, FakePhoneLock()).draft)

            // Saving an authoritative live roster without "alpha" (as enterPhone does) must rotate preview epoch,
            // revoke receipt, and purge cached profile/pending field draft/avatar while preserving user composer text.
            cache.saveDirectory(onlyDefault)
            val epochAfterRemoval = requireNotNull(cache.phonePreviewEpoch("alpha"))
            assertNotEquals(epochBefore, epochAfterRemoval)
            assertFalse(cache.hasModelPreferenceReceipt("alpha"))
            assertNull(cache.read("alpha"))
            assertNull(cache.draft("alpha", BotProfileField.Model))
            assertNull(cache.avatar("alpha"))
            assertEquals("alpha composer text", drafts.read(slot))

            // Re-creating a same-named Bot "alpha" must never inherit old pending drafts, details, avatar, or preview.
            cache.saveDirectory(both)
            assertEquals(epochAfterRemoval, cache.phonePreviewEpoch("alpha"))
            assertNotEquals(epochBefore, cache.phonePreviewEpoch("alpha"))
            assertTrue(cache.hasModelPreferenceReceipt("alpha"))
            assertNull(cache.read("alpha"))
            assertNull(cache.draft("alpha", BotProfileField.Model))
            assertNull(cache.avatar("alpha"))
            assertNull(PhoneStartupCache(context, home, FakePhoneLock()).destination)

            // Restricting via NativeGateway.restrictRoutes (even when /api/profiles/active fails with 503)
            // must also purge profile/draft/avatar immediately so enterPhone cannot miss the diff.
            cache.save(summary, details)
            cache.saveDraft("alpha", BotProfileField.Model, pendingFieldDraft)
            val epochSecond = requireNotNull(cache.phonePreviewEpoch("alpha"))
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val isActive = request.url.encodedPath == "/api/profiles/active"
                        Response
                            .Builder()
                            .request(request)
                            .code(if (isActive) 503 else 200)
                            .protocol(Protocol.HTTP_1_1)
                            .message("synthetic")
                            .body((if (isActive) "{}" else """{"profiles":[{"name":"default"}]}""").toResponseBody())
                            .build()
                    }.build()
            val gateway = NativeGateway(phoneOrigin, client) { storage.identity }
            try {
                gateway.installPhoneAccess(context)
                val outcome = runBlocking { runCatching { readPhoneStartupDirectory(gateway, storage) {} } }
                assertTrue(outcome.isFailure)
                assertNotEquals(epochSecond, cache.phonePreviewEpoch("alpha"))
                assertNull(cache.read("alpha"))
                assertNull(cache.draft("alpha", BotProfileField.Model))
                assertFalse(cache.hasModelPreferenceReceipt("alpha"))
            } finally {
                gateway.invalidateAuthentication()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun focusOnlyTapOnEmptyAndExistingDraftHoldsEditingAndClearsInBackground() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val prefs = storage.chatPreferences(context)
            val drafts = ComposerDraftStore(context, storage)
            val slot = newComposerSlot("default")
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            prefs.edit().putString("mo_current_editor:${storage.key}", slot).commit()
            // Start with an empty draft saved under a valid editor pointer.
            drafts.write(slot, "")

            val lock = FakePhoneLock(isUnlocked = true)
            var handoff: PhoneStartupHandoff? = null
            val mountRevision = mutableStateOf(0)
            val ready = mutableStateOf(false)
            lateinit var lifecycleState: LifecycleRegistry
            ui.setContent {
                val owner =
                    remember {
                        object : LifecycleOwner {
                            override val lifecycle =
                                LifecycleRegistry(this).apply {
                                    currentState = Lifecycle.State.RESUMED
                                    lifecycleState = this
                                }
                        }
                    }
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    HermesTheme {
                        androidx.compose.runtime.key(mountRevision.value) {
                            PhoneStartupPreview(
                                home = home,
                                phoneLock = lock,
                                onHandoffChanged = { handoff = it },
                                onEnterChat = if (ready.value) ({}) else null,
                            ) { true }
                        }
                    }
                }
            }

            ui.waitUntil(5_000L) {
                ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            // Untouched empty draft never blocks automatic entry.
            ui.runOnIdle { assertNull(handoff) }

            // Tapping the empty draft without typing must mark editing=true so enterPhone waits for the user.
            ui.onNodeWithTag("local-cached-draft").performClick()
            ui.waitUntil(5_000L) { handoff?.editing == true }
            ui.runOnIdle {
                val captured = requireNotNull(handoff)
                assertEquals("", captured.draftText)
                assertEquals(TextRange(0), captured.selection)
                assertTrue(captured.editing)
                assertEquals(slot, prefs.getString("mo_current_editor:${storage.key}", null))
            }

            // Moving to background while waiting for service must clear focus-based editing immediately.
            ui.runOnIdle { lifecycleState.currentState = Lifecycle.State.CREATED }
            ui.runOnIdle { assertNull(handoff) }

            // Returning with an existing non-empty draft: untouched stays handoff=null; focus-only tap holds editing.
            drafts.write(slot, "offlinedraft")
            ui.runOnIdle {
                lifecycleState.currentState = Lifecycle.State.RESUMED
                mountRevision.value++
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("offlinedraft").fetchSemanticsNodes().isNotEmpty()
            }
            ui.runOnIdle { assertNull(handoff) }

            ui.onNodeWithTag("local-cached-draft").performClick()
            ui.waitUntil(5_000L) { handoff?.editing == true }
            ui.runOnIdle {
                val captured = requireNotNull(handoff)
                assertEquals("offlinedraft", captured.draftText)
                assertTrue(captured.editing)
                ready.value = true
            }
            ui.onNodeWithTag("local-enter-chat").assertIsDisplayed()
        }
    }

    @Test
    fun previewHistoryAndDraftScaleWithHermesReadingSize() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withIsolatedHome { home, storage ->
            val saved =
                SavedSession(
                    sid = "sess-scale",
                    title = "ScaleCheck",
                    updatedAt = 800L,
                    historySid = "sess-scale",
                    botProfile = "default",
                    sourceChannel = "local",
                )
            storage
                .chatPreferences(context)
                .edit()
                .putString(KEY_SESSIONS, JSONArray().put(encodeSavedSession(saved)).toString())
                .putString(KEY_CURRENT, saved.localSlot)
                .commit()
            BotProfileCache(context, storage.key).saveDirectory(NativeProfileDirectory("default", listOf("default")))
            val multiLineDraft = "scaled draft line 1\nscaled draft line 2\nscaled draft line 3"
            ComposerDraftStore(context, storage).write(saved.localSlot, multiLineDraft)
            val search = LocalSessionSearch(context, storage.searchDatabaseName)
            runBlocking {
                search.recordHistory(
                    profileSessionKey("default", "sess-scale"),
                    listOf(SessionMessage("user", "scaled history line 1\nscaled history line 2", serverId = 1L)),
                    latestPageHasMore = false,
                )
            }
            val useLargest = mutableStateOf(false)
            ui.setContent {
                HermesTheme {
                    val base = LocalHermesAppearance.current
                    val sizes = remember(base) { checkNotNull(base.readingSize.javaClass.enumConstants) }
                    val chosen =
                        remember(sizes, useLargest.value) {
                            if (useLargest.value) sizes.maxBy { it.factor } else sizes.minBy { it.factor }
                        }
                    CompositionLocalProvider(LocalHermesAppearance provides base.copy(readingSize = chosen)) {
                        PhoneStartupPreview(home = home, phoneLock = FakePhoneLock(isUnlocked = true)) { true }
                    }
                }
            }
            ui.waitUntil(5_000L) {
                ui.onAllNodesWithText("scaled history line 1", substring = true).fetchSemanticsNodes().isNotEmpty() &&
                    ui.onAllNodesWithTag("local-cached-draft").fetchSemanticsNodes().isNotEmpty()
            }
            val baseHistoryHeight =
                ui
                    .onNodeWithText("scaled history line 1", substring = true)
                    .fetchSemanticsNode()
                    .boundsInRoot.height
            val baseDraftHeight =
                ui
                    .onNodeWithTag("local-cached-draft")
                    .fetchSemanticsNode()
                    .boundsInRoot.height
            ui.runOnIdle { useLargest.value = true }
            ui.waitUntil(5_000L) {
                val historyHeight =
                    ui
                        .onAllNodesWithText("scaled history line 1", substring = true)
                        .fetchSemanticsNodes()
                        .singleOrNull()
                        ?.boundsInRoot
                        ?.height
                val draftHeight =
                    ui
                        .onAllNodesWithTag("local-cached-draft")
                        .fetchSemanticsNodes()
                        .singleOrNull()
                        ?.boundsInRoot
                        ?.height
                historyHeight != null &&
                    historyHeight > baseHistoryHeight &&
                    draftHeight != null &&
                    draftHeight > baseDraftHeight
            }
            ui.onNodeWithTag("local-cached-draft").assertIsDisplayed()
        }
    }
}
