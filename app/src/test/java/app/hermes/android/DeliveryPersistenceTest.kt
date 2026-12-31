package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DeliveryPersistenceTest {
    @get:Rule val files = TemporaryFolder()

    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    /** A failed preferences commit mutates RAM. A new process sees only the last successful XML. */
    internal class Device(
        private val root: File,
        private val disk: MutableMap<String, Map<String, *>> = mutableMapOf(),
    ) : ContextWrapper(null) {
        private val open = mutableMapOf<String, SharedPreferences>()
        var failures = 0
        var onFailedCommit: (() -> Unit)? = null
        var onCommitted: (() -> Unit)? = null

        fun reboot() = Device(root, disk)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = root

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences =
            open.getOrPut(name) {
                lateinit var target: SharedPreferences
                target =
                    ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                        if (failures > 0) {
                            failures--
                            val fault = onFailedCommit
                            onFailedCommit = null
                            fault?.invoke()
                            false
                        } else {
                            disk[name] = target.all
                            val observe = onCommitted
                            onCommitted = null
                            observe?.invoke()
                            true
                        }
                    }
                disk[name]?.let { old ->
                    val edit = target.edit()
                    for ((key, value) in old) {
                        when (value) {
                            is String -> edit.putString(key, value)
                            is Long -> edit.putLong(key, value)
                            is Int -> edit.putInt(key, value)
                            is Boolean -> edit.putBoolean(key, value)
                            is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                            else -> error("Unexpected preferences type")
                        }
                    }
                    check(edit.commit())
                }
                target
            }
    }

    private val storage = AccountStorageScope.registered("account-" + "a".repeat(43))
    private val image = ComposerAttachment("image", "photo.png", "image/png", 12)
    private val queue = ComposerQueue(listOf(QueuedPrompt("first", "later", listOf(image)), QueuedPrompt("last", "next")))
    private val alpha = localSessionSlot("alpha", "sid", false)
    private val beta = localSessionSlot("beta", "sid", false)

    @Test fun failedFileEditsStayOutOfIssueWritesAndOtherSessions() {
        for (waiting in listOf(queue, queue.pauseWaiting())) {
            val device = Device(files.newFolder())
            val store = ComposerDraftStore(device, storage)
            val original = image.copy(id = "original")
            val imported = image.copy(id = "fresh")
            assertTrue(store.save(alpha, waiting, "old", listOf(original)))
            val state = ChatState(store).apply { logged = true }
            try {
                val session = state.trackSession("sid", "alpha")
                device.failures = 1
                assertFalse(session.addDraftAttachments(listOf(imported)))
                assertTrue(session.feedback.hasIssue(SessionIssue.DraftStore))
                assertEquals(listOf(original), store.readAttachments(alpha))
                device.failures = 1
                device.onFailedCommit = { throw IllegalStateException("injected after memory mutation") }
                session.removeDraftAttachment(original.id)
                assertNull(device.onFailedCommit)
                assertEquals(listOf(original), session.draftAttachments)
                assertTrue(store.save(beta, ComposerQueue(), "other"))
                val reopened = ComposerDraftStore(device.reboot(), storage)
                for (view in listOf(store, reopened)) {
                    assertEquals("old", view.read(alpha))
                    assertEquals(listOf(original), view.readAttachments(alpha))
                    assertEquals(waiting, view.readQueue(alpha))
                    assertEquals("other", view.read(beta))
                }
                assertTrue(session.addDraftAttachments(listOf(imported)))
                val retried = ComposerDraftStore(device.reboot(), storage)
                assertEquals(listOf(original, imported), retried.readAttachments(alpha))
                assertEquals(waiting, retried.readQueue(alpha))
                assertFalse(session.feedback.hasIssue(SessionIssue.DraftStore))
            } finally {
                state.appScope.cancel()
            }
        }
    }

    @Test fun failedTextAppendsStayOutOfIssueWritesAndOtherSessions() {
        for (template in listOf(false, true)) {
            for (waiting in listOf(ComposerQueue(), queue, queue.pauseWaiting())) {
                val device = Device(files.newFolder())
                val store = ComposerDraftStore(device, storage)
                assertTrue(store.save(alpha, waiting, "", listOf(image)))
                val state = ChatState(store).apply { logged = true }
                try {
                    val session = state.trackSession("sid", "alpha")
                    session.input = "手稿"

                    fun append() = if (template) session.addPreparedDraft("引用", emptyList(), 0) else session.appendToDraft("引用")

                    device.failures = 1
                    assertFalse(append())
                    assertTrue(session.feedback.hasIssue(SessionIssue.DraftStore))
                    assertEquals("手稿", session.input)
                    assertEquals(listOf(image), session.draftAttachments)
                    assertEquals(waiting, session.queue)
                    assertTrue(store.save(beta, ComposerQueue(), "other"))
                    for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
                        assertEquals("手稿", view.read(alpha))
                        assertEquals(listOf(image), view.readAttachments(alpha))
                        assertEquals(waiting, view.readQueue(alpha))
                        assertEquals("other", view.read(beta))
                    }
                    assertTrue(append())
                    val retried = ComposerDraftStore(device.reboot(), storage)
                    assertEquals("手稿\n\n引用", retried.read(alpha))
                    assertEquals(listOf(image), retried.readAttachments(alpha))
                    assertEquals(waiting, retried.readQueue(alpha))
                    assertFalse(session.feedback.hasIssue(SessionIssue.DraftStore))
                } finally {
                    state.appScope.cancel()
                }
            }
        }
    }

    @Test fun appendingTextWaitsOnlyWhileAnImageUploadKeepsTheDraft() {
        val session = SessionState("editor")
        val photos = listOf(image)
        val upload = SteeringPrompt(QueuedPrompt("photo", "caption", photos), null, keptDraft = true)
        session.setSavedComposer(ComposerQueue(steering = upload), "caption", photos)
        assertFalse(session.appendToDraft("quote"))
        assertEquals("caption", session.input)
        assertEquals(photos, session.draftAttachments)
        assertTrue(session.queue.steering === upload)

        val dispatched = upload.copy(keptDraft = false)
        session.setSavedComposer(ComposerQueue(steering = dispatched), "", emptyList())
        assertTrue(session.appendToDraft("quote"))
        assertEquals("quote", session.input)
        assertTrue(session.queue.steering === dispatched)
    }

    @Test fun lostPauseWriteCannotRestartAnUnloadedOrLoadedQueueAfterRegrant() {
        for (loaded in listOf(false, true)) {
            for (logout in listOf(false, true)) {
                val device = Device(files.newFolder())
                val drafts = ComposerDraftStore(device, storage)
                val state = ChatState(drafts).apply { logged = true }
                assertTrue(drafts.save(alpha, queue, "unrelated", listOf(image)))
                assertTrue(drafts.save(beta, queue, "other"))
                val a = if (loaded) state.trackSession("sid", "alpha") else null
                device.failures = 100
                if (logout) state.lockAccount() else state.holdUnauthorizedQueues(setOf("beta"))
                if (a != null) assertTrue(a.queue.paused)
                val cold = device.reboot()
                val resumed = ComposerDraftStore(cold, storage)
                // This is still the pre-revocation XML, even though the guard is gone.
                assertFalse(ComposerDraftStore(storage.chatPreferences(cold)).readQueue(alpha).paused)
                val original = ChatState(resumed).trackSession("sid", "alpha")
                assertTrue(original.queue.paused)
                assertNull(original.queueDispatch(true, NativeSessionActivity.Idle))
                assertEquals(queue.entries, original.queue.entries)
                assertEquals("unrelated", original.input)
                assertEquals(listOf(image), original.draftAttachments)
                assertEquals(logout, resumed.readQueue(beta).paused)
                assertTrue(original.saveComposer(original.queue.copy(paused = false)))
                val explicit = ChatState(ComposerDraftStore(cold.reboot(), storage)).trackSession("sid", "alpha")
                assertEquals("first", explicit.queueDispatch(true, NativeSessionActivity.Idle)?.head?.id)
            }
        }
    }

    @Test fun newerWriteAndAFailedRollbackDoNotOrphanTheSourceOnRestart() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "newer", false)
        assertTrue(store.save(alpha, queue.pauseWaiting(), "keep me", listOf(image)))
        device.failures = 1
        device.onFailedCommit = {
            assertTrue(store.save(target, ComposerQueue(), "later edit"))
            device.failures = 100
        }
        assertFalse(store.move(alpha, target, "alpha"))
        val reopened = ComposerDraftStore(device.reboot(), storage)
        assertEquals("keep me", reopened.read(alpha))
        assertEquals(listOf(image), reopened.readAttachments(alpha))
        assertEquals(queue.pauseWaiting(), reopened.readQueue(alpha))
        assertEquals("later edit", reopened.read(target))
        assertTrue(reopened.readAttachments(target).isEmpty())
        assertEquals(ComposerQueue(), reopened.readQueue(target))
    }

    @Test fun changingAnAttachmentAfterFailedAliasTransferCannotReauthorizeEitherOpenQueue() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "newer", false)
        val other = ComposerQueue(listOf(QueuedPrompt("target", "later target")))
        assertTrue(store.save(alpha, queue, "source", listOf(image)))
        assertTrue(store.save(target, other, "target", listOf(image)))
        val state = ChatState(store).apply { logged = true }
        try {
            val first = state.trackSession("sid", "alpha")
            val second = state.trackSession("newer", "alpha")
            device.failures = 1
            assertFalse(first.transferQueuedComposerTo(second))
            assertFalse(store.dispatchPermitted(alpha, queue))
            assertFalse(store.dispatchPermitted(target, other))
            first.removeDraftAttachment(image.id)
            second.removeDraftAttachment(image.id)
            val cold = ComposerDraftStore(device.reboot(), storage)
            for (view in listOf(store, cold)) {
                assertEquals(queue.pauseWaiting(), view.readQueue(alpha))
                assertEquals(other.pauseWaiting(), view.readQueue(target))
                assertEquals("source", view.read(alpha))
                assertEquals("target", view.read(target))
                assertTrue(view.readAttachments(alpha).isEmpty())
                assertTrue(view.readAttachments(target).isEmpty())
            }
            assertNull(first.queueDispatch(true, NativeSessionActivity.Idle))
            assertNull(second.queueDispatch(true, NativeSessionActivity.Idle))
        } finally {
            state.appScope.cancel()
        }
    }

    @Test fun failedAliasMoveDoesNotRevokeANewerIndependentlySavedTargetQueue() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "newer", false)
        val replacement = ComposerQueue(listOf(QueuedPrompt("new", "unrelated")))
        assertTrue(store.save(alpha, queue, "source", listOf(image)))
        device.failures = 1
        device.onFailedCommit = {
            assertTrue(ComposerDraftStore(device, storage).save(target, replacement, "new draft"))
        }
        assertFalse(store.move(alpha, target, "alpha"))
        for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
            assertEquals(replacement, view.readQueue(target))
            assertEquals("new draft", view.read(target))
            assertEquals("source", view.read(alpha))
            assertEquals(queue.pauseWaiting(), view.readQueue(alpha))
            assertTrue(view.readAttachments(target).isEmpty())
        }
    }

    @Test fun failedAliasMoveRevokesTentativeDispatchWithoutLosingEitherBotOnRestart() {
        val target = localSessionSlot("alpha", "newer", false)
        for (lostWrites in listOf(1, 100)) {
            val device = Device(files.newFolder())
            val store = ComposerDraftStore(device, storage)
            assertTrue(store.save(alpha, queue, "draft", listOf(image)))
            assertTrue(store.save(beta, queue, "unrelated"))
            device.failures = lostWrites
            assertFalse(store.move(alpha, target, "alpha"))
            val cold = device.reboot()
            val reopened = ComposerDraftStore(cold, storage)
            for (view in listOf(store, reopened)) {
                assertFalse(view.dispatchPermitted(target, queue))
                assertFalse(view.dispatchPermitted(alpha, queue))
                assertEquals(queue.pauseWaiting(), view.readQueue(alpha))
                assertEquals("draft", view.read(alpha))
                assertEquals(listOf(image), view.readAttachments(alpha))
                assertTrue(view.read(target).isEmpty())
                assertEquals(ComposerQueue(), view.readQueue(target))
                assertEquals(queue, view.readQueue(beta))
                assertEquals("unrelated", view.read(beta))
            }
            assertTrue(reopened.move(alpha, target, "alpha"))
            val retried = ComposerDraftStore(cold.reboot(), storage)
            assertEquals(queue.pauseWaiting(), retried.readQueue(target))
            assertFalse(retried.dispatchPermitted(target, queue))
            assertEquals("draft", retried.read(target))
            assertEquals(listOf(image), retried.readAttachments(target))
            assertEquals(ComposerQueue(), retried.readQueue(alpha))
        }
    }

    @Test fun oneLostWriteRetriesAndCleanOfflineRestorationKeepsTheQueue() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        assertTrue(store.save(alpha, queue, "text"))
        assertEquals(queue, ComposerDraftStore(device.reboot(), storage).readQueue(alpha))
        device.failures = 1
        assertTrue(store.pauseUnauthorizedQueues(setOf("beta")))
        assertTrue(ComposerDraftStore(storage.chatPreferences(device.reboot())).readQueue(alpha).paused)
    }

    @Test fun interruptedReminderRevocationCannotReenableTheOldOwnerOffline() {
        val device = Device(files.newFolder())
        val id = storage.identity
        val before = MobileReminderRoster(device, id)
        val a = mobileReminderOwner(id, "alpha")
        val b = mobileReminderOwner(id, "beta")
        assertTrue(before.record(listOf("alpha", "beta"), complete = true))
        assertEquals(true, MobileReminderRoster(device.reboot(), id).permits(a))
        device.failures = 100
        assertFalse(before.record(listOf("beta"), complete = false))
        val cold = MobileReminderRoster(device.reboot(), id)
        assertEquals(false, cold.permits(a))
        assertEquals(true, cold.permits(b))
        assertTrue(cold.record(listOf("alpha", "beta"), complete = false))
        assertEquals(false, cold.permits(a))
        assertTrue(cold.record(listOf("alpha", "beta"), complete = true))
        assertEquals(true, cold.permits(a))
    }

    @Test fun obsoleteHandlesFailAfterColdStartEvenWhenRemovalDidNotReachPreferences() {
        val owner = ResultReminderOwner(storage.key, "https://example.invalid", "one")
        val source = ResultSource(ResultKind.Native, "alpha", "sid", "a", "job")
        val notice = requireNotNull(TaskResult(source, 1L, "done", "answer").noticeFor(owner))
        for (method in listOf("clear", "retain", "remove", "clean")) {
            val device = Device(files.newFolder())

            fun links(device: Device) = ResultNoticeLinks(device, storage.key, device.getSharedPreferences("links", 0))
            val original = links(device)
            val ticket = requireNotNull(original.issue(notice))
            device.failures = 10
            when (method) {
                "clear" -> assertFalse(original.clear())
                "retain" -> assertFalse(original.retain(emptyList()))
                "remove" -> assertFalse(original.remove(listOf(notice)))
            }
            val cold = links(device.reboot())
            assertEquals(method == "clean", cold.pending(notice))
            if (method == "clean") assertNotNull(cold.take(ticket))
            assertNull(cold.take(ticket))
        }
    }

    private fun modelOwner(store: BotProfileStore) =
        ModelWorkspaceAccess(
            services = ServiceAvailability(local = true),
            profile = "alpha",
            hostLabel = "synthetic",
            current = { true },
            onUnauthorized = { error("A stale slot must never sign out another login") },
            profiles = store,
            grant = store.avatarGrant("alpha"),
        )

    @Test fun missingPersonalFenceAndVerifiedEmptySetDoNotTriggerRecovery() {
        val prefs = Device(files.newFolder()).accountPreferences("personalAccess", storage.key)

        fun access() = PersonalSessionAccess(prefs) { error("Unexpected recovery") }
        assertFalse(access().recovering)
        assertTrue(access().pending.isEmpty())
        assertFalse(prefs.contains("pending"))
        val first = profileSessionKey("alpha", "one")
        val second = profileSessionKey("beta", "one")
        assertTrue(prefs.edit().putStringSet("pending", setOf(first, second)).commit())
        access().resolved(first)
        assertEquals(setOf(second), access().pending)
        access().resolved(second)
        assertTrue(access().pending.isEmpty())
        assertFalse(access().recovering)
    }

    @Test fun personalRecoveryPausesOnlyTheVerifiedPhysicalQueueAndKeepsNewDrafts() {
        val device = Device(files.newFolder())
        val prefs = device.accountPreferences("personalAccess", storage.key)
        assertTrue(prefs.edit().putInt("pending", 99).commit())
        val state = ChatState(ComposerDraftStore(device, storage)).apply { logged = true }
        try {
            val first = state.trackSession("alias", "alpha").apply { storedSessionId = "sid" }
            val second = state.trackSession("sid", "beta")
            assertTrue(first.saveComposer(queue, "new edit", listOf(image)))
            assertTrue(second.saveComposer(queue, "independent"))
            val sid = profileSessionKey("alpha", "sid")
            val saved =
                listOf(
                    SavedSession("alias", historySid = "sid", botProfile = "alpha"),
                    SavedSession("sid", botProfile = "beta"),
                )
            val access = PersonalSessionAccess(prefs, { saved }) { emptySet() }
            access.resolved(sid) // Prefetch alone cannot unlock this slot.
            first.useDirectoryTranscript("redirected")
            access.verifiedPhysical(profileSessionKey("alpha", "redirected"), state.sessions.values)
            assertTrue(access.awaitingRecovery("alpha", "sid"))
            assertTrue(access.awaitingRecovery("alpha", "alias"))
            assertTrue(access.awaitingRecovery(first))
            assertFalse(first.queue.paused)
            access.verifiedPhysical(sid, state.sessions.values)
            assertTrue(access.awaitingRecovery(first))
            assertTrue(access.awaitingRecovery("alpha", "sid"))
            assertTrue(first.queue.paused)
            assertTrue(access.takeReleased(state.sessions).isEmpty())
            first.observedNative = NativeCheckpoint(admissionId = "watch")
            access.verifiedPhysical(profileSessionKey("alpha", "alias"), state.sessions.values)
            assertEquals(setOf(first), access.takeReleased(state.sessions))
            assertTrue(access.takeReleased(state.sessions).isEmpty())
            assertEquals("watch", first.observedNative?.admissionId)
            assertFalse(access.awaitingRecovery(first))
            assertFalse(access.awaitingRecovery("alpha", "sid"))
            assertTrue(first.queue.paused)
            assertNull(first.queueDispatch(true, NativeSessionActivity.Idle))
            assertEquals("new edit", first.input)
            assertEquals(listOf(image), first.draftAttachments)
            assertTrue(access.awaitingRecovery("beta", "sid"))
            assertFalse(second.queue.paused)
            assertEquals("independent", second.input)
            val cold = device.reboot()
            assertEquals(99, cold.accountPreferences("personalAccess", storage.key).getInt("pending", -1))
            val reopened = ComposerDraftStore(cold, storage)
            assertTrue(reopened.readQueue(first.composerSlot).paused)
            assertEquals("new edit", reopened.read(first.composerSlot))
        } finally {
            state.dispose()
        }
    }

    @Test fun sharedHistoryAliasReleasesBothObservationSlotsAfterTheirLastPhysicalRead() {
        val device = Device(files.newFolder())
        val prefs = device.accountPreferences("personalAccess", storage.key)
        assertTrue(prefs.edit().putInt("pending", 99).commit())
        val state = ChatState(ComposerDraftStore(device, storage)).apply { logged = true }
        try {
            val saved = listOf("a", "c").map { SavedSession(it, historySid = "shared", botProfile = "alpha") }
            val access = PersonalSessionAccess(prefs, { saved }) { emptySet() }
            val slots =
                saved.map { row ->
                    state.trackSession(row.sid, "alpha", exactSlotOnly = true).apply {
                        storedSessionId = "shared"
                        observedNative = NativeCheckpoint(admissionId = row.sid)
                        assertTrue(saveComposer(this@DeliveryPersistenceTest.queue, "draft"))
                    }
                }
            access.verifiedPhysical(profileSessionKey("alpha", "a"), slots)
            access.verifiedPhysical(profileSessionKey("alpha", "shared"), slots)
            assertTrue(slots.all { access.awaitingRecovery(it) })
            assertTrue(access.takeReleased(state.sessions).isEmpty())
            access.verifiedPhysical(profileSessionKey("alpha", "c"), slots)
            assertEquals(slots.toSet(), access.takeReleased(state.sessions))
            assertTrue(slots.all { it.queue.paused && it.input == "draft" && it.observedNative != null })
        } finally {
            state.dispose()
        }
    }

    @Test fun confirmedOnlyAliasAndShelfReviewEvidenceCannotBypassTheHold() {
        val device = Device(files.newFolder())
        val prefs = device.accountPreferences("personalAccess", storage.key)
        val confirmed = profileSessionKey("alpha", "confirmed")
        val id = profileSessionKey("alpha", "child")
        val parent = profileSessionKey("alpha", "parent")
        val entry = DirectorySession(id, setOf(id), "test", 1L, false, branchedFrom = "parent")
        val row = ShelvedSession(id, "test", SessionShelf.Archived, entry, isFork = true, reviewAliases = setOf(confirmed))
        assertTrue(prefs.edit().putStringSet("pending", setOf(confirmed, parent)).commit())
        val valid = PersonalSessionAccess(prefs) { error("No recovery") }
        assertFalse(valid.shelfVisible(row, { _, _ -> false }))
        valid.resolved(confirmed)
        assertTrue(valid.shelfVisible(row, { _, _ -> false }))
        assertFalse(valid.shelfVisible(row, { _, key -> key == confirmed }))
        assertTrue(prefs.edit().putInt("pending", 99).commit())
        val access = PersonalSessionAccess(prefs) { setOf(confirmed) }
        val state = ChatState(ComposerDraftStore(device, storage)).apply { logged = true }
        try {
            val target = state.trackSession("live", "alpha").apply { confirmedRealSid = "confirmed" }
            assertTrue(target.saveComposer(queue, "draft"))
            assertTrue(access.awaitingRecovery(target))
            assertFalse(access.shelfVisible(row, { _, _ -> false }))
            access.verifiedPhysical(profileSessionKey("beta", "confirmed"), state.sessions.values)
            assertTrue(access.awaitingRecovery(target))
            assertFalse(target.queue.paused)
            access.verifiedPhysical(confirmed, state.sessions.values)
            assertTrue(target.queue.paused)
            assertFalse(access.awaitingRecovery(target))
            assertTrue(access.shelfVisible(row, { _, _ -> false }))
            assertEquals("draft", target.input)
        } finally {
            state.dispose()
        }
    }

    @Test fun partialRosterDoesNotReplaceDamagedDirectoryOrEraseDenial() {
        for (bad in listOf("denied", "rejected", "directory", "truncated", "empty", "mixed", "marker", "missing")) {
            val device = Device(files.newFolder())
            val name = "mo.bot-profiles." + UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
            val prefs = device.getSharedPreferences(name, 0)
            val roster = NativeProfileDirectory("alpha", listOf("alpha", "beta"))
            val cache = BotProfileCache(device, storage.key)
            cache.saveDirectory(roster)
            val draft = BotFieldDraft("keep", "", null, pending = true)
            cache.saveDraft("alpha", BotProfileField.Model, draft)
            cache.saveDraft("beta", BotProfileField.Model, draft)
            cache.save(BotProfileSummary("alpha", "kept", "title", false, null, null), null)
            val reply = JSONObject(requireNotNull(prefs.getString("directory", null)))
            assertNotNull(cache.read("alpha"))
            val changed =
                when (bad) {
                    "denied" -> prefs.edit().putInt("denied", 99)
                    "rejected" -> prefs.edit().putBoolean("denied", true)
                    "directory" -> prefs.edit().putBoolean("directory", true)
                    "truncated" -> prefs.edit().putString("directory", "{")
                    "missing" -> prefs.edit().remove("directory")
                    "empty" -> prefs.edit().putString("directory", "{}")
                    "mixed" -> prefs.edit().putString("directory", reply.put("profiles", JSONArray(listOf("alpha", 9))).toString())
                    else -> prefs.edit().putString("directory", reply.put("verified_owners", "true").toString())
                }
            assertTrue(changed.commit())
            assertNull(cache.read("alpha"))
            val before = prefs.all
            repeat(2) {
                val disk = device.reboot()
                val reopened = BotProfileCache(disk, storage.key)
                reopened.restrictDirectory(setOf("alpha"))
                val after = disk.getSharedPreferences(name, 0).all
                assertEquals(before["directory"], after["directory"])
                assertEquals(before["denied"], after["denied"])
                assertEquals(before["draft.alpha.Model"], after["draft.alpha.Model"])
                assertFalse("draft.beta.Model" in after)
                assertEquals(bad == "rejected", reopened.directoryDenied)
                assertFalse(reopened.captureDirectoryAccess().invoke())
                assertFalse(reopened.hasModelPreferenceReceipt("alpha"))
                assertNull(reopened.read("alpha"))
                assertNull(reopened.draft("alpha", BotProfileField.Model))
                assertNull(reopened.phonePreviewEpoch("alpha"))
            }
            val restored = BotProfileCache(device.reboot(), storage.key)
            restored.saveDirectory(NativeProfileDirectory("alpha", listOf("alpha")))
            assertFalse(restored.directoryDenied)
            assertEquals(draft, restored.draft("alpha", BotProfileField.Model))
            assertEquals("kept", restored.read("alpha")?.first?.displayName)
        }
    }

    @Test fun aFreshRestrictBeforeFirstDirectoryKeepsLegacyEmptyPreviewEpoch() {
        val device = Device(files.newFolder())
        val fresh = BotProfileCache(device, storage.key)
        assertEquals("", fresh.phonePreviewEpoch("alpha"))
        fresh.restrictDirectory(setOf("alpha"))
        assertTrue(fresh.directory()?.profiles?.isEmpty() == true)
        assertFalse(fresh.hasModelPreferenceReceipt("alpha"))
        fresh.saveDirectory(NativeProfileDirectory("alpha", listOf("alpha")))
        val cold = BotProfileCache(device.reboot(), storage.key)
        assertEquals("", cold.phonePreviewEpoch("alpha"))
        assertTrue(cold.hasModelPreferenceReceipt("alpha"))
    }

    @Test fun unreadableRosterCannotRelabelAChatOnlyPreviewAfterSameNameRegrant() {
        for (bad in listOf("denied", "directory", "truncated", "missing", "receipt")) {
            for (partial in listOf(true, false)) {
                val device = Device(files.newFolder())
                val name = "mo.bot-profiles." + UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
                val prefs = device.getSharedPreferences(name, 0)
                val roster = NativeProfileDirectory("alpha", listOf("alpha", "beta"))
                val cache = BotProfileCache(device, storage.key)
                cache.saveDirectory(roster)
                val drafts = ComposerDraftStore(device, storage)
                val slot = drafts.newSlot("alpha")
                assertTrue(drafts.save(slot, ComposerQueue(), "private", emptyList()))
                val original = cache.phonePreviewEpoch("alpha")
                assertEquals("", original)
                val damage =
                    when (bad) {
                        "truncated" -> prefs.edit().putString("directory", "{")
                        "missing" -> prefs.edit().remove("directory")
                        "receipt" -> {
                            assertTrue(DeliveryEvidence(device, storage.key, "profile-cache").revoke("alpha"))
                            prefs.edit()
                        }
                        else -> prefs.edit().putInt(bad, 99)
                    }
                assertTrue(damage.commit())
                if (partial) cache.restrictDirectory(setOf("beta"))
                cache.saveDirectory(NativeProfileDirectory("beta", listOf("beta")))
                cache.restrictDirectory(roster.profiles.toSet())
                cache.saveDirectory(roster)
                val cold = device.reboot()
                val restored = BotProfileCache(cold, storage.key)
                assertTrue(restored.hasModelPreferenceReceipt("alpha"))
                assertTrue(requireNotNull(restored.phonePreviewEpoch("alpha")) != original)
                if (bad == "denied") assertEquals("", restored.phonePreviewEpoch("beta"))
                assertEquals("private", ComposerDraftStore(cold, storage).read(slot))
            }
        }
    }

    @Test fun unreadableProfileCachePausesQueuesWithoutTreatingOfflineAsRevocation() =
        runBlocking {
            for (response in listOf(401, 403)) {
                val device = Device(files.newFolder())
                val name = "mo.bot-profiles." + UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
                val prefs = device.getSharedPreferences(name, 0)
                val roster = NativeProfileDirectory("alpha", listOf("alpha"))
                BotProfileCache(device, storage.key).saveDirectory(roster)
                assertTrue(prefs.edit().putInt("denied", 99).commit())
                val before = prefs.all
                var offline = true
                val grants = mutableListOf<Set<String>>()
                val store =
                    BotProfileStore(
                        client = BotProfileClient { _, _, _ -> error("Unexpected profile RPC") },
                        loadDirectory = { throw if (offline) ApiException("offline") else ApiException("denied", response) },
                        cache = BotProfileCache(device.reboot(), storage.key),
                        onRosterChanged = { grants.add(it) },
                    )
                val state = ChatState(ComposerDraftStore(device, storage)).apply { logged = true }
                try {
                    val session = state.trackSession("same", "alpha")
                    val checkpoint = NativeCheckpoint(maybeAccepted = true)
                    session.observedNative = checkpoint
                    assertTrue(session.saveComposer(queue, "newer"))
                    assertTrue(runCatching { store.refreshDirectory() }.exceptionOrNull() is ApiException)
                    assertTrue(store.awaitingDirectoryCheck)
                    assertFalse(store.directoryDenied)
                    assertFalse(store.loginExpired)
                    assertTrue(grants.isEmpty())
                    clearRevokedProfileHistory(listOf(session), store.awaitingDirectoryCheck) { false }
                    assertEquals(checkpoint, session.observedNative)
                    assertFalse(session.previewUnavailable)
                    assertTrue(session.queue.paused)
                    assertEquals("newer", session.input)
                    assertEquals(before, device.reboot().getSharedPreferences(name, 0).all)
                    offline = false
                    assertEquals(response, (runCatching { store.refreshDirectory() }.exceptionOrNull() as ApiException).httpCode)
                    assertFalse(store.awaitingDirectoryCheck)
                    assertEquals(response == 401, store.loginExpired)
                    assertEquals(response == 403, store.directoryDenied)
                    if (response == 403) {
                        assertEquals(listOf(emptySet<String>()), grants)
                        clearRevokedProfileHistory(listOf(session), store.awaitingDirectoryCheck) { false }
                        assertNull(session.observedNative)
                        assertTrue(session.previewUnavailable)
                        assertTrue(BotProfileCache(device.reboot(), storage.key).directoryDenied)
                    } else {
                        assertTrue(grants.isEmpty())
                    }
                } finally {
                    state.dispose()
                    store.close()
                }
            }
        }

    @Test fun malformedLoginRequiresLiveRosterAndDoesNotRelabelAnOldProfile() =
        runBlocking {
            val device = Device(files.newFolder())
            val name = "mo.bot-profiles." + UUID.nameUUIDFromBytes(storage.key.encodeToByteArray())
            val prefs = device.getSharedPreferences(name, 0)
            val roster = NativeProfileDirectory("alpha", listOf("alpha"))
            BotProfileCache(device, storage.key).saveDirectory(roster)
            assertTrue(prefs.edit().putInt("login", 99).commit())
            val before = prefs.all
            val cache = BotProfileCache(device, storage.key)
            assertFalse(cache.current)
            val client = BotProfileClient { _, _, _ -> error("Unexpected profile RPC") }
            val store = BotProfileStore(client, { roster }, cache)
            try {
                assertFalse(store.directoryDenied)
                assertTrue(store.awaitingDirectoryCheck)
                assertNull(store.avatarGrant("alpha"))
                assertFalse(store.canStartChat("alpha"))
                store.refreshDirectory()
                assertFalse(store.awaitingDirectoryCheck)
                assertTrue(store.canStartChat("alpha"))
                assertFalse(cache.hasModelPreferenceReceipt("alpha"))
                assertEquals(before, prefs.all)
                val reopened = BotProfileCache(device.reboot(), storage.key)
                assertFalse(reopened.directoryDenied)
                assertTrue(reopened.directory()?.profiles?.isEmpty() == true)
            } finally {
                store.close()
            }
        }

    @Test fun legacyDirectoryDoesNotUnlockModelPreferencesUntilTheSameProfileIsVerified() =
        runBlocking {
            val device = Device(files.newFolder())
            val key = storage.key
            val name = "mo.bot-profiles." + UUID.nameUUIDFromBytes(key.encodeToByteArray())
            val raw = JSONObject().put("profiles", JSONArray(listOf("alpha", "beta"))).put("default_profile", "alpha")
            device
                .getSharedPreferences(name, 0)
                .edit()
                .putString("directory", raw.toString())
                .commit()
            val cache = BotProfileCache(device, key)
            val client = BotProfileClient { _, _, _ -> error("Unexpected profile RPC") }
            val store = BotProfileStore(client, { NativeProfileDirectory("alpha", listOf("alpha")) }, cache)
            try {
                val access = modelOwner(store)
                assertNotNull(store.avatarGrant("alpha"))
                assertFalse(cache.hasModelPreferenceReceipt("alpha"))
                assertEquals(ModelPermission.Pending, access.permission)
                assertTrue(runCatching { access.verifyLocal() }.isFailure)
                store.refreshDirectory()
                assertEquals(ModelPermission.Current, access.permission)
            } finally {
                store.close()
            }
            val cold = BotProfileCache(device.reboot(), key)
            val offline = BotProfileStore(client, { error("Unexpected verification") }, cold)
            try {
                val access = modelOwner(offline)
                assertTrue(cold.hasModelPreferenceReceipt("alpha"))
                assertFalse(cold.hasModelPreferenceReceipt("beta"))
                assertEquals(ModelPermission.Cached, access.permission)
                access.verifyLocal()
                assertTrue(runCatching { access.verify() }.isFailure)
            } finally {
                offline.close()
            }
        }

    @Test fun rotatingSameAccountSlotRetiresCachedAndLiveModelOwnersAndLateWrites() =
        runBlocking {
            val device = Device(files.newFolder())
            val key = storage.key
            val roster = NativeProfileDirectory("alpha", listOf("alpha"))
            val cache = BotProfileCache(device, key)
            cache.saveDirectory(roster)
            val client = BotProfileClient { _, _, _ -> error("Unexpected profile RPC") }
            val offline = BotProfileStore(client, { error("Unexpected verification") }, cache)
            val live = BotProfileStore(client, { roster }, cache)
            try {
                live.refreshDirectory()
                val cachedOwner = modelOwner(offline)
                val liveOwner = modelOwner(live)
                assertEquals(ModelPermission.Cached, cachedOwner.permission)
                assertEquals(ModelPermission.Current, liveOwner.permission)
                BotProfileCache(device, key).clear()
                val replacement = BotProfileCache(device, key)
                replacement.saveDirectory(roster)
                assertTrue(replacement.hasModelPreferenceReceipt("alpha"))
                assertFalse(cache.hasModelPreferenceReceipt("alpha"))
                assertFalse(live.hasModelPreferenceReceipt("alpha", 0L))
                assertEquals(ModelPermission.Revoked, cachedOwner.permission)
                assertEquals(ModelPermission.Revoked, liveOwner.permission)
                assertTrue(runCatching { liveOwner.verifyLocal() }.isFailure)
                assertNull(cache.directory())
                cache.saveDirectory(NativeProfileDirectory("beta", listOf("beta")))
                assertEquals(listOf("alpha"), replacement.directory()?.profiles)
                assertFalse(replacement.hasModelPreferenceReceipt("beta"))
            } finally {
                offline.close()
                live.close()
            }
        }

    @Test fun oldDirectoryWithMissingNewEvidenceKeepsOnlyPreviouslyVisibleOwners() {
        val device = Device(files.newFolder())
        val key = storage.key
        val name = "mo.bot-profiles." + UUID.nameUUIDFromBytes(key.encodeToByteArray())
        val raw = JSONObject().put("profiles", JSONArray(listOf("alpha", "beta"))).put("default_profile", "alpha")
        device
            .getSharedPreferences(name, 0)
            .edit()
            .putString("directory", raw.toString())
            .commit()
        val cache = BotProfileCache(device, key)
        assertEquals(listOf("alpha", "beta"), cache.directory()?.profiles)
        device.failures = 100
        cache.restrictDirectory(setOf("beta", "gamma"))
        assertEquals(listOf("beta"), BotProfileCache(device.reboot(), key).directory()?.profiles)
        val blank = Device(files.newFolder())
        val empty = BotProfileCache(blank, key)
        blank.failures = 100
        empty.restrictDirectory(setOf("beta"))
        assertEquals(emptyList<String>(), BotProfileCache(blank.reboot(), key).directory()?.profiles)
    }

    @Test fun lostTemplateRevocationWriteCannotRestoreAnOldOwnerAfterReboot() {
        for (legacy in listOf(false, true)) {
            val device = Device(files.newFolder())
            val key = storage.key
            val local = TaskTemplate("personal", "模板", "私人正文", "alpha", null)
            val group = local.copy(id = "group", room = "room")
            val session = local.copy(id = "session", session = profileSessionKey("alpha", "sid"))
            val keep = local.copy(id = "other", profile = "beta")
            val source =
                if (legacy) {
                    TaskTemplateStore(device.accountPreferences("templates", key))
                } else {
                    TaskTemplateStore(device, key)
                }
            listOf(local, group, session, keep).forEach { assertTrue(source.save(it)) }
            assertTrue(TaskTemplateStore(device, "other-account").entries.isEmpty())
            device.failures = 100
            TaskTemplateStore(device, key).retainProfiles(setOf("beta"))
            val restored = TaskTemplateStore(device.reboot(), key)
            restored.retainProfiles(setOf("alpha", "beta"))
            val detached = local.copy(profile = null, ownerRetired = true)
            assertEquals(setOf(keep, detached), restored.entries.toSet())
            assertTrue(restored.current(restored.entries.single { it.id == local.id }))
            assertFalse(restored.current(local))
        }
    }

    @Test fun firstAuthoritativeResponseRestrictsBeforeActiveLookupEvenWithoutAnActivity() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val device = Device(files.newFolder())
                val account = DashboardAccount(api, AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity)), "test-owner")
                val scope = account.storage
                val gateway = api.nativeGateway
                gateway.installPhoneAccess(device, true)
                val drafts = ComposerDraftStore(device, scope)
                val state = ChatState(drafts).apply { logged = true }
                val store = BotProfileStore(device, scope.key, gateway, null, state::holdUnauthorizedQueues)

                fun response(text: String) = server.enqueue(MockResponse().setBody(text))

                fun directory() {
                    response("""{"profiles":[{"name":"alpha"},{"name":"beta"}]}""")
                    response("""{"current":"beta","active":"beta"}""")
                }
                try {
                    directory()
                    store.refreshDirectory()
                    assertTrue(drafts.save(alpha, queue, "private"))
                    assertTrue(drafts.save(beta, queue, "other"))
                    val loaded = state.trackSession("sid", "alpha")
                    val originalGrant = store.avatarGrant("alpha")
                    server.enqueue(MockResponse().setResponseCode(503))
                    assertTrue(runCatching { store.refreshDirectory() }.isFailure)
                    assertFalse(loaded.queue.paused)
                    assertEquals(originalGrant, store.avatarGrant("alpha"))
                    response("""{"profiles":[{"name":"beta"},{"name":"gamma"}]}""")
                    server.enqueue(MockResponse().setResponseCode(503))
                    assertTrue(runCatching { store.refreshDirectory() }.isFailure)
                    assertEquals(listOf("beta"), store.directory?.profiles)
                    assertNull(store.avatarGrant("alpha"))
                    assertTrue(loaded.queue.paused)
                    assertFalse(drafts.readQueue(beta).paused)
                    directory()
                    store.refreshDirectory()
                    assertTrue(store.canStartChat("alpha"))
                    assertTrue(ComposerDraftStore(device.reboot(), scope).readQueue(alpha).paused)
                    assertTrue(drafts.save(alpha, queue, "again"))
                    val templates = TaskTemplateStore(device, scope.key)
                    val oldTarget = TaskTemplate("private", "计划", "模板内容", "alpha", null)
                    assertTrue(templates.save(oldTarget))
                    assertTrue(templates.save(oldTarget.copy(id = "shared", room = "group")))
                    store.close()
                    response("""{"profiles":[{"name":"beta"}]}""")
                    server.enqueue(MockResponse().setResponseCode(503))
                    assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                    val cold = device.reboot()
                    assertEquals(listOf("beta"), BotProfileCache(cold, scope.key).directory()?.profiles)
                    assertFalse(templates.current(oldTarget))
                    assertEquals(listOf(oldTarget.copy(profile = null, ownerRetired = true)), TaskTemplateStore(cold, scope.key).entries)
                    assertTrue(ComposerDraftStore(cold, scope).readQueue(alpha).paused)
                    assertFalse(ComposerDraftStore(cold, scope).readQueue(beta).paused)
                } finally {
                    store.close()
                }
            }
        }

    @Test fun nestedAliasCannotDuplicateTheTentativeQueueInAThirdSlot() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        val third = localSessionSlot("alpha", "third", false)
        assertTrue(store.save(alpha, queue, "first", listOf(image)))
        device.failures = 1
        var rejected = false
        device.onFailedCommit = {
            val reopened = ComposerDraftStore(device, storage)
            rejected = !reopened.move(target, third, "alpha")
            assertFalse(reopened.move(alpha, third, "alpha"))
        }
        assertFalse(store.move(alpha, target, "alpha"))
        assertTrue(rejected)
        for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
            assertEquals("first", view.read(alpha))
            assertEquals(queue.pauseWaiting(), view.readQueue(alpha))
            assertTrue(view.readQueue(target).entries.isEmpty())
            assertTrue(view.readQueue(third).entries.isEmpty())
            assertTrue(view.read(third).isEmpty())
        }
    }

    @Test fun deniedQueuesRemainPausedAcrossSameThreadRevocationAndReboot() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        assertTrue(store.save(alpha, queue, "draft"))
        assertTrue(store.save(beta, queue, "outside"))
        device.failures = 1
        device.onFailedCommit = {
            assertTrue(ComposerDraftStore(device, storage).pauseUnauthorizedQueues(setOf("beta")))
            device.failures = 100
        }
        assertFalse(store.move(alpha, target, "alpha"))
        for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
            val raw = if (view === store) device else device.reboot()
            val encoded = storage.chatPreferences(raw).getString("mo_composer_queue:$alpha", null)
            assertTrue(JSONObject(requireNotNull(encoded)).getBoolean("paused"))
            assertEquals(queue.pauseWaiting(), view.readQueue(alpha))
            assertTrue(view.readQueue(target).entries.isEmpty())
            assertEquals(queue, view.readQueue(beta))
        }
    }

    @Test fun thrownCommitRestoresBothEditorsAndDoesNotLeaveDispatchAuthorization() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        assertTrue(store.save(alpha, queue, "old", listOf(image)))
        val fault = IllegalStateException("injected after memory mutation")
        device.failures = 1
        device.onFailedCommit = { throw fault }
        val caught = runCatching { store.move(alpha, target, "alpha") }.exceptionOrNull()
        assertTrue(caught === fault)
        assertNull(device.onFailedCommit)
        for (view in listOf(store, ComposerDraftStore(device.reboot(), storage))) {
            assertEquals("old", view.read(alpha))
            assertEquals(listOf(image), view.readAttachments(alpha))
            assertEquals(queue.pauseWaiting(), view.readQueue(alpha))
            assertFalse(view.dispatchPermitted(target, queue))
            assertEquals("", view.read(target))
        }
        assertTrue(store.move(alpha, target, "alpha"))
    }

    @Test fun newerEditsSurviveBothLiveEditorsBeingUsedAfterAFailedMerge() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        val latestFile = image.copy(id = "newer")
        assertTrue(store.save(alpha, queue, "old", listOf(image)))
        assertTrue(store.save(target, ComposerQueue(), "target", listOf(image)))
        val state = ChatState(store).apply { logged = true }
        try {
            val first = state.trackSession("sid", "alpha")
            val second = state.trackSession("tip", "alpha")
            device.failures = 1
            device.onFailedCommit = {
                assertTrue(store.save(target, ComposerQueue(), "later", listOf(latestFile)))
                assertTrue(store.writeRewrite(target, "revised", sync = true))
                store.write(alpha, "recovered")
            }
            assertFalse(first.transferQueuedComposerTo(second))
            assertEquals("recovered", first.input)
            assertEquals("later", second.input)
            assertEquals("revised", second.rewriteText)
            assertEquals(listOf(latestFile), second.draftAttachments)
            assertEquals(SessionIssue.DraftStore, first.queueFeedback?.issue)
            assertTrue(
                first.queueFeedback
                    ?.text
                    .orEmpty()
                    .contains("合并"),
            )
            first.flushEditorDraft()
            second.flushEditorDraft()
            second.removeDraftAttachment(image.id)
            val reopened = ComposerDraftStore(device.reboot(), storage)
            assertEquals("recovered", reopened.read(alpha))
            assertEquals(queue.pauseWaiting(), reopened.readQueue(alpha))
            assertEquals("later", reopened.read(target))
            assertEquals(listOf(latestFile), reopened.readAttachments(target))
            assertEquals("revised", reopened.readRewrite(target))
        } finally {
            state.appScope.cancel()
        }
    }

    @Test fun everyFileWriterMustExcludeUnconfirmedTransferEvenIfAllFurtherWritesFail() {
        for (kind in listOf("index", "bubble", "initial", "issue", "rewrite", "draft", "pending")) {
            val device = Device(files.newFolder())
            val store = ComposerDraftStore(device, storage)
            val target = localSessionSlot("alpha", "tip", false)
            assertTrue(store.save(alpha, queue, "earlier", listOf(image)))
            val prefs = storage.chatPreferences(device)
            val earlyEditor = prefs.edit()
            writeSavedSessionIndex(earlyEditor, listOf(SavedSession("unrelated", botProfile = "beta")), readSavedSessionIndex(prefs))
            if (kind == "initial") assertTrue(store.save("new", ComposerQueue(), "new draft"))
            val bubble = store.bubble("beta", "sid")
            device.failures = 1
            device.onFailedCommit = {
                when (kind) {
                    "index" -> assertTrue(earlyEditor.commit())
                    "bubble" -> assertTrue(bubble.update("newer bubble", sync = true))
                    "initial" -> assertTrue(store.assignInitialProfile("beta"))
                    "issue" -> store.recordRecovery(beta, "op", "recovered")
                    "rewrite" -> assertTrue(store.writeRewrite(beta, "newer rewrite", sync = true))
                    "draft" -> store.write(beta, "newer edit")
                    "pending" -> assertTrue(prefs.edit().putString(KEY_DRAFT, "{}").commit())
                }
                device.failures = 100
            }
            assertFalse(kind, store.move(alpha, target, "alpha"))
            val cold = device.reboot()
            val reopened = ComposerDraftStore(cold, storage)
            assertEquals(kind, "earlier", reopened.read(alpha))
            assertEquals(kind, listOf(image), reopened.readAttachments(alpha))
            assertEquals(kind, queue.pauseWaiting(), reopened.readQueue(alpha))
            assertEquals(kind, "", reopened.read(target))
            assertEquals(kind, ComposerQueue(), reopened.readQueue(target))
            when (kind) {
                "index" -> assertEquals("unrelated", readSavedSessionIndex(storage.chatPreferences(cold)).entries.single().sid)
                "bubble" -> assertEquals("newer bubble", reopened.bubble("beta", "sid").read()?.text)
                "initial" -> assertEquals("beta", storage.chatPreferences(cold).getString("mo_composer_initial_bot", null))
                "issue" -> assertEquals("recovered", reopened.readIssues(beta).single().text)
                "rewrite" -> assertEquals("newer rewrite", reopened.readRewrite(beta))
                "draft" -> assertEquals("newer edit", reopened.read(beta))
                "pending" -> assertEquals("{}", storage.chatPreferences(cold).getString(KEY_DRAFT, null))
            }
        }
    }

    @Test fun otherReadersSeeStableDraftWhileACompetingCommitWaits() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        assertTrue(store.save(alpha, queue, "before", listOf(image)))
        val prefs = storage.chatPreferences(device)
        val earlyEditor = prefs.edit().putLong("unrelated", 19L)
        val worker = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val completed = CountDownLatch(1)
        try {
            device.failures = 1
            device.onFailedCommit = {
                val read = worker.submit<Pair<String, String>> { store.read(alpha) to store.read(target) }
                assertEquals("before" to "", read.get(5, TimeUnit.SECONDS))
                val other = worker.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
                worker.execute {
                    started.countDown()
                    if (earlyEditor.commit()) completed.countDown()
                }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                // The worker must actually reach the write gate, not merely start its task.
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (completed.count == 1L && other.state == Thread.State.RUNNABLE && System.nanoTime() < limit) {
                    Thread.yield()
                }
                assertEquals(Thread.State.WAITING, other.state)
                assertEquals(1L, completed.count)
            }
            assertFalse(store.move(alpha, target, "alpha"))
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            val cold = device.reboot()
            assertEquals(19L, storage.chatPreferences(cold).getLong("unrelated", 0L))
            val reopened = ComposerDraftStore(cold, storage)
            assertEquals("before", reopened.read(alpha))
            assertEquals(listOf(image), reopened.readAttachments(alpha))
            assertEquals("", reopened.read(target))
            assertEquals(queue.pauseWaiting(), reopened.readQueue(alpha))
        } finally {
            worker.shutdownNow()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun losingAMoveNeverResurrectsAnOlderBubbleOrDiscardsANewOne() {
        for (existing in listOf(false, true)) {
            val device = Device(files.newFolder())
            val store = ComposerDraftStore(device, storage)
            val target = localSessionSlot("alpha", "tip", false)
            assertTrue(store.save(alpha, queue, "before"))
            val bubble = store.bubble("alpha", "sid")
            if (existing) assertTrue(bubble.update("previous", sync = true))
            device.failures = 1
            device.onFailedCommit = {
                assertTrue(bubble.update("fresh bubble", sync = true))
            }
            assertFalse(store.move(alpha, target, "alpha"))
            val reopened = ComposerDraftStore(device.reboot(), storage)
            assertEquals("fresh bubble", reopened.bubble("alpha", "sid").read()?.text)
            assertNull(reopened.bubble("alpha", "tip").read())
            assertEquals("before", reopened.read(alpha))
            assertEquals(ComposerQueue(), reopened.readQueue(target))
        }
    }

    @Test fun merelyBuildingAnotherCheckpointCannotAuthorizeARolledBackQueue() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        assertTrue(store.save(alpha, queue, "earlier"))
        val prefs = storage.chatPreferences(device)
        val early = prefs.edit()
        store.writeTo(early, alpha, queue, "prepared before")
        lateinit var nested: SharedPreferences.Editor
        device.failures = 1
        device.onFailedCommit = {
            nested = prefs.edit()
            store.writeTo(nested, alpha, queue, "prepared during")
            assertFalse(store.dispatchPermitted(alpha, queue))
        }
        assertFalse(store.move(alpha, target, "alpha"))
        assertEquals("earlier", store.read(alpha))
        assertEquals(queue.pauseWaiting(), ComposerDraftStore(device.reboot(), storage).readQueue(alpha))
        for (pending in listOf(early, nested)) {
            assertTrue(pending.commit())
            assertFalse(store.dispatchPermitted(alpha, queue))
            assertEquals(queue.pauseWaiting(), ComposerDraftStore(device.reboot(), storage).readQueue(alpha))
        }
        assertTrue(store.save(alpha, queue, "authorized later"))
        assertTrue(store.dispatchPermitted(alpha, queue))
    }

    @Test fun failedOrDiscardedEditorDoesNotCreateANewPermission() {
        val device = Device(files.newFolder())
        val prefs = storage.chatPreferences(device)
        val store = ComposerDraftStore(device, storage)
        val pending = prefs.edit()
        store.writeTo(pending, alpha, queue, "not confirmed")
        assertFalse(store.dispatchPermitted(alpha, queue))
        device.failures = 1
        assertFalse(pending.commit())
        assertFalse(store.dispatchPermitted(alpha, queue))
        assertTrue(prefs.edit().putBoolean("another setting", true).commit())
        assertEquals(queue.pauseWaiting(), ComposerDraftStore(device.reboot(), storage).readQueue(alpha))
        val accepted = prefs.edit()
        store.writeTo(accepted, alpha, queue, "confirmed")
        assertTrue(accepted.commit())
        assertEquals(queue, ComposerDraftStore(device.reboot(), storage).readQueue(alpha))
    }

    @Test fun unrelatedSynchronousCommitDoesNotReverseConfirmedMove() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val target = localSessionSlot("alpha", "tip", false)
        assertTrue(store.save(alpha, queue, "submitted", listOf(image)))
        device.onCommitted = {
            assertTrue(store.save(beta, ComposerQueue(), "unrelated edit"))
        }
        assertTrue(store.move(alpha, target, "alpha"))
        val cold = ComposerDraftStore(device.reboot(), storage)
        assertEquals("", cold.read(alpha))
        assertEquals("submitted", cold.read(target))
        assertEquals(listOf(image), cold.readAttachments(target))
        assertEquals(queue, cold.readQueue(target))
        assertEquals("unrelated edit", cold.read(beta))
    }

    @Test fun aSourceDraftWrittenByAConfirmedListenerStaysReachableInBothEditors() {
        val raw = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        val file =
            object : SharedPreferences by raw {
                override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
                    listener?.let(listeners::add)
                }

                override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {
                    listener?.let(listeners::remove)
                }

                override fun edit(): SharedPreferences.Editor {
                    val original = this
                    val delegate = raw.edit()
                    return object : SharedPreferences.Editor by delegate {
                        override fun commit(): Boolean {
                            val prior = raw.all
                            val ok = delegate.commit()
                            for (key in prior.keys + raw.all.keys) {
                                if (prior[key] == raw.all[key]) continue
                                listeners.toList().forEach { it.onSharedPreferenceChanged(original, key) }
                            }
                            return ok
                        }
                    }
                }
            }
        val prefs = ChatPreferences.of(file)
        val store = ComposerDraftStore(prefs)
        val target = localSessionSlot("alpha", "tip", false)
        assertTrue(store.save(alpha, ComposerQueue(), "original"))
        val state = ChatState(store).apply { logged = true }
        var pending = true
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { source, key ->
                assertTrue(prefs === source)
                if (key == "mo_composer_draft:$alpha" && pending) {
                    pending = false
                    assertEquals("", store.read(alpha))
                    assertEquals("original", store.read(target))
                    assertTrue(store.save(alpha, ComposerQueue(), "fresh", listOf(image)))
                }
            }
        try {
            val first = state.trackSession("sid", "alpha")
            val second = state.trackSession("tip", "alpha")
            prefs.registerOnSharedPreferenceChangeListener(listener)
            assertFalse(first.transferQueuedComposerTo(second))
            assertFalse(pending)
            assertEquals("fresh", first.input)
            assertEquals(listOf(image), first.draftAttachments)
            assertEquals("original", second.input)
            first.removeDraftAttachment(image.id)
            assertEquals("fresh", store.read(alpha))
            assertEquals("original", store.read(target))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            state.appScope.cancel()
        }
    }

    @Test fun revocationCancelsPendingQueuePermissionsOnlyForTheRemovedProfile() {
        val device = Device(files.newFolder())
        val store = ComposerDraftStore(device, storage)
        val prefs = storage.chatPreferences(device)
        val allowed = prefs.edit()
        val removed = prefs.edit()
        store.writeTo(allowed, beta, queue, "still available")
        store.writeTo(removed, alpha, queue, "no longer allowed")
        assertTrue(store.pauseUnauthorizedQueues(setOf("beta")))
        assertTrue(allowed.commit())
        assertTrue(removed.commit())
        val restarted = ComposerDraftStore(device.reboot(), storage)
        assertEquals(queue, restarted.readQueue(beta))
        assertEquals(queue.pauseWaiting(), restarted.readQueue(alpha))
        assertEquals("no longer allowed", restarted.read(alpha))
        assertFalse(restarted.dispatchPermitted(alpha, queue))
    }
}
