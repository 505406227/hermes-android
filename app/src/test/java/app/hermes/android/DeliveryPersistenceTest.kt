package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
                            false
                        } else {
                            disk[name] = target.all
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
}
