package app.hermes.android

import androidx.compose.runtime.derivedStateOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactOwnerRevocationTest {
    @get:Rule val files = TemporaryFolder()

    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private val roster = "{\"profiles\":[{\"name\":\"rose\"},{\"name\":\"lily\"}]}"
    private val active = "{\"current\":\"lily\",\"active\":\"lily\"}"
    private val body = "保留这一段"
    private val diagram = "```mermaid\ngraph LR\nA --> B\n```"
    private val media = "MEDIA:/workspace/plan.md"
    private val rose = ArtifactSession("local", "https://a.example", "rose", "sid")
    private val both = setOf("rose", "lily")
    private val remaining = setOf("lily")

    private fun text(
        profile: String,
        owner: String = "",
    ): SafeLibraryArtifact {
        val message = ChatMsg("assistant", listOf(Part.Text(body)), serverId = 10L, sentAt = 15L)
        return requireNotNull(keptPrivateText(profile, "sid", "记录", message, body)).copy(indexOwner = owner)
    }

    private fun chart(index: LibraryArtifactIndex) =
        index
            .sessionDeliveries(
                "rose",
                "sid",
                "记录",
                listOf(
                    SessionMessage(
                        "assistant",
                        diagram,
                        serverId = 9,
                    ).withSourceOwner(index.sourceOwner("rose"), profileSessionKey("rose", "sid")),
                ),
                timestampMs = 12L,
            ).single()

    private fun savedRows(
        device: DeliveryPersistenceTest.Device,
        key: String,
    ): List<JSONObject> {
        val raw = requireNotNull(device.accountPreferences("library_artifacts", key).getString(botPreferencePrefix(key) + "items_v1", null))
        val rows = JSONArray(raw)
        return List(rows.length()) { rows.getJSONObject(it) }.filter { it.optString("profile") == "rose" && it.optBoolean("kept") }
    }

    @Test fun firstRosterFencesOpenAndHeadlessIndexesBeforeActiveFailureAndSameNameRegrant() =
        runBlocking {
            for (foreground in listOf(true, false)) {
                withDashboardTestApi { server, api ->
                    val device = DeliveryPersistenceTest.Device(files.newFolder())
                    val scope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
                    DashboardAccount(api, scope, "test-owner")
                    val gateway = api.nativeGateway
                    gateway.installPhoneAccess(device, true)
                    val key = scope.key
                    val source = rose.copy(account = key, server = api.origin.toString().trimEnd('/'))
                    val library = LibraryArtifactIndex(device, key)
                    val discovery = ArtifactDiscoveryTracker(device, key)
                    val observed =
                        derivedStateOf {
                            library.change
                            library.all()
                        }
                    val store = BotProfileStore(device, key, gateway)

                    fun respond(value: String) = server.enqueue(MockResponse().setBody(value))

                    fun fail() = server.enqueue(MockResponse().setResponseCode(503))

                    suspend fun read() = if (foreground) store.refreshDirectory() else gateway.profileDirectory()
                    try {
                        respond(roster)
                        respond(active)
                        store.refreshDirectory()
                        assertTrue(library.keepFromMessage(text("rose")))
                        assertTrue(library.keepFromMessage(text("lily")))
                        val prior = chart(library)
                        assertTrue(library.recordDeliveries(listOf(prior)))
                        assertTrue(library.setKept(prior, true))
                        val old = discovery.recordMessage(source, "here", media, messageId = 8L).single()
                        val alive = discovery.recordMessage(source.copy(profile = "lily"), "here", media, messageId = 8L).single()
                        val ticket = discovery.capture(source)
                        assertEquals(3, observed.value.size)
                        if (!foreground) store.close()
                        fail()
                        assertTrue(runCatching { read() }.isFailure)
                        assertEquals(3, observed.value.size)
                        assertTrue(ticket())
                        respond("{\"profiles\":[{\"name\":\"lily\"}]}")
                        fail()
                        assertTrue(runCatching { read() }.isFailure)
                        if (foreground) assertFalse(store.directoryVerified)
                        assertEquals(listOf(text("lily")), observed.value)
                        assertEquals(setOf(body, prior.payloadText), savedRows(device, key).map { it.getString("payload_text") }.toSet())
                        assertNull(discovery.get(source, old.slug))
                        assertFalse(discovery.setDismissed(old, true))
                        assertSame(alive, discovery.get(alive.scope, alive.slug))
                        assertFalse(ticket())
                        val next = if (foreground) store else BotProfileStore(device, key, gateway)
                        try {
                            respond(roster)
                            respond(active)
                            next.refreshDirectory()
                            assertTrue(next.canStartChat("rose"))
                            assertEquals(listOf(text("lily")), observed.value)
                            assertFalse(library.recordDeliveries(listOf(prior)))
                            assertFalse(library.keepFromMessage(text("rose")))
                            val replacement = chart(library)
                            assertEquals(prior.id, replacement.id)
                            assertNotEquals(prior.indexOwner, replacement.indexOwner)
                            assertTrue(library.recordDeliveries(listOf(replacement)))
                            assertFalse(library.dismiss(prior))
                            assertFalse(library.setKept(prior, true))
                            assertFalse(library.query(profile = "rose").single().kept)
                            assertEquals(observed.value, LibraryArtifactIndex(device.reboot(), key).all())
                        } finally {
                            next.close()
                        }
                    } finally {
                        store.close()
                    }
                }
            }
        }

    @Test fun lostRevocationWritesAndStaleSnapshotsCannotRestoreEitherGeneration() =
        runBlocking {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val key = rose.account
            val index = LibraryArtifactIndex(device, key)
            val tracker = ArtifactDiscoveryTracker(device, key)
            val other = LibraryArtifactIndex(device, "other")
            assertTrue(other.keepFromMessage(text("rose")))
            assertTrue(index.keepFromMessage(text("rose")))
            assertTrue(index.keepFromMessage(text("lily")))
            val prior = chart(index)
            assertTrue(index.recordDeliveries(listOf(prior)))
            assertTrue(index.dismiss(prior))
            val old = tracker.recordMessage(rose, "local", media, messageId = 10L).single()
            val kept = tracker.recordMessage(rose.copy(profile = "lily"), "local", media, messageId = 10L).single()
            val original = device.accountPreferences("library_artifacts", key)
            // A pre-upgrade snapshot had no owner table. Offline reads still preserve both original sources.
            original.edit().remove(botPreferencePrefix(key) + "library_owners_v1").commit()
            assertEquals(2, LibraryArtifactIndex(device.reboot(), key).all().size)
            device.failures = 100
            ProfileArtifacts(device, key, rose.server).restrict(remaining, both)
            assertNull(index.sourceOwner("rose"))
            assertFalse(index.restoreDismissed(prior))
            assertFalse(tracker.setDismissed(old, true))
            assertSame(kept, tracker.get(kept.scope, kept.slug))
            // Existing wrappers must reload before unrelated writes, even when the underlying commit failed.
            index.clear()
            tracker.recordMessage(kept.scope, "local", media, messageId = 12L)
            assertEquals(listOf(text("lily")), index.all())
            assertNull(tracker.get(rose, old.slug))
            val cold = device.reboot()
            val restored = LibraryArtifactIndex(cold, key)
            val discovery = ArtifactDiscoveryTracker(cold, key)
            assertEquals(listOf(text("lily")), restored.all())
            assertEquals(listOf(text("rose")), LibraryArtifactIndex(cold, "other").all())
            assertEquals(listOf(kept.scope), discovery.allTrackedArtifacts({ true }).map { it.scope })
            restored.retainProfiles(both)
            assertNull(restored.sourceOwner("rose"))
            restored.verifiedProfiles(both)
            val tag = requireNotNull(restored.sourceOwner("rose"))
            assertTrue(tag.isNotEmpty())
            assertEquals(body, savedRows(cold, key).single().getString("payload_text"))
            assertFalse(restored.restoreDismissed(prior))
            assertTrue(restored.recordDeliveries(listOf(chart(restored))))
            assertTrue(restored.keepFromMessage(text("rose", tag)))
            assertTrue(discovery.recordMessage(rose, "local", media, messageId = 10L).isEmpty())
            val message = ChatMsg("assistant", listOf(Part.Text(media)), serverId = 10L)
            val fresh = message.withArtifactSource(tag, profileSessionKey("rose", "sid"))
            val newSource = discovery.observe(rose, "local", listOf(fresh)) { true }.single()
            assertFalse(discovery.setDismissed(old, true))
            assertSame(newSource, discovery.get(rose, old.slug))
            cold.failures = 100
            ProfileArtifacts(cold, key, rose.server).deny("rose")
            val rebooted = cold.reboot()
            val after = LibraryArtifactIndex(rebooted, key)
            after.verifiedProfiles(both)
            assertNotEquals(tag, after.sourceOwner("rose"))
            assertEquals(setOf("", tag), savedRows(rebooted, key).map { it.optString("index_owner") }.toSet())
            assertTrue(savedRows(rebooted, key).all { it.getString("payload_text") == body })
            assertFalse(after.keepFromMessage(text("rose", tag)))
            assertEquals(listOf(text("lily")), after.all())
            assertNull(ArtifactDiscoveryTracker(rebooted, key).get(rose, old.slug))
        }

    @Test fun hiddenAndStreamingReceiptsDoNotFollowSameNameOrSuppressNewFiles() =
        runBlocking {
            val context = DeliveryPersistenceTest.Device(files.newFolder())
            val index = LibraryArtifactIndex(context, rose.account)
            val streamed = ConfirmedDeliveries(index::sourceOwner)
            val path = "/opt/data/reports/plan.md"
            val proof =
                JSONObject()
                    .put("resolved_path", path)
                    .put("files_modified", JSONArray().put(path))
                    .put("bytes_written", 6)
                    .put("verified", true)
                    .toString()
            val tool = Part.Tool("op", "write_file", "completed", "", proof, 1L, false, serverMessageId = 21L)
            val pending = tool.copy(serverMessageId = null)
            val message = ChatMsg("assistant", listOf(pending, Part.Text("完成")), serverId = 22L, nativeAdmissionId = "ok")
            val key = requireNotNull(pending.deliveryLookup("rose", "sid", message))
            val rows =
                listOf(
                    ChatMsg("user", listOf(Part.Text("写计划")), serverId = 19L),
                    ChatMsg("assistant", listOf(tool), serverId = 21L),
                    message.copy(parts = listOf(Part.Text("完成"))),
                )
            var reads = 0

            suspend fun resolve(
                answer: ChatMsg = message,
                page: List<ChatMsg> = rows,
            ) = streamed.resolve(
                listOf(answer),
                "rose",
                "sid",
                "资料",
                {},
                latest = {
                    reads++
                    page
                },
                expand = { error("unexpected expansion") },
                add = { index.recordDeliveries(it) },
            )
            resolve()
            val prior = requireNotNull(streamed.get(key))
            assertTrue(index.currentReceipt(prior))
            val latest = requireNotNull(ServerDelivery.from(tool.copy(serverMessageId = 23L))?.artifact("rose", "sid", "资料", 24L))
            assertTrue(index.recordDeliveries(listOf(latest)))
            assertTrue(index.dismiss(latest))
            assertFalse(index.currentReceipt(prior))
            val worker = LibraryArtifactIndex(context, rose.account)
            worker.retainProfiles(remaining)
            worker.verifiedProfiles(both)
            assertNull(streamed.get(key))
            assertFalse(index.currentReceipt(latest))
            assertFalse(index.restoreDismissed(latest))
            resolve()
            assertEquals(1, reads)
            assertNull(streamed.get(key))
            val owner = requireNotNull(index.sourceOwner("rose"))
            val history = profileSessionKey("rose", "sid")
            val answer = message.withArtifactSource(owner, history)
            val freshKey =
                requireNotNull(
                    answer.parts
                        .filterIsInstance<Part.Tool>()
                        .single()
                        .deliveryLookup("rose", "sid", answer),
                )
            assertNotEquals(key, freshKey)
            resolve(answer, rows.map { it.withArtifactSource(owner, history) })
            assertEquals(2, reads)
            assertNull(streamed.get(key))
            val fresh = requireNotNull(streamed.get(freshKey))
            assertNotEquals(prior.indexOwner, fresh.indexOwner)
            assertTrue(index.currentReceipt(fresh))
            assertEquals(listOf(fresh), LibraryArtifactIndex(context.reboot(), rose.account).all())
        }

    @Test fun onlyTheSameRefusedRequestMayRestoreAccessAndNoPendingRowsAreOverwritten() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val actions = ProfileArtifacts(device, rose.account, rose.server)
        val index = LibraryArtifactIndex(device, rose.account)
        val tracker = ArtifactDiscoveryTracker(device, rose.account)
        assertTrue(index.keepFromMessage(text("rose")))
        val content = chart(index)
        assertTrue(index.recordDeliveries(listOf(content)))
        val existing = tracker.recordMessage(rose, "test", media, messageId = 8L).single()
        device.failures = 2
        assertNull(actions.beginReview("rose"))
        assertFalse(actions.pending("rose"))
        assertEquals(2, index.all().size)
        val original = requireNotNull(actions.beginReview("rose"))
        assertNull(actions.beginReview("rose"))
        assertTrue(index.all().isEmpty())
        assertTrue(tracker.artifactsForSession(rose).isEmpty())
        assertTrue(index.keepFromMessage(text("lily")))
        assertTrue(actions.releaseRejected("rose", original))
        assertEquals(3, index.all().size)
        assertEquals(existing, tracker.get(rose, existing.slug))
        val current = requireNotNull(actions.beginReview("rose"))
        assertFalse(actions.releaseRejected("rose", original))
        assertEquals(listOf(text("lily")), index.all())
        actions.verified(both)
        assertTrue(actions.pending("rose"))
        assertTrue(actions.releaseRejected("rose", current))
        val restored = LibraryArtifactIndex(device.reboot(), rose.account)
        assertEquals(setOf(text("rose"), content), restored.query(profile = "rose").toSet())
        assertEquals(listOf(text("lily")), restored.query(profile = "lily"))
    }

    @Test fun pendingDiscoveryCannotPublishAfterAPeerReaderRevokesTheSource() =
        runBlocking {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val tracker = ArtifactDiscoveryTracker(device, rose.account)
            val other = ArtifactDiscoveryTracker(device, rose.account)
            val message = ChatMsg("assistant", listOf(Part.Text(media)), serverId = 19L)
            val sibling = tracker.capture(rose.copy(profile = "lily"))
            var checks = 0
            val result =
                tracker.observe(rose, "test", listOf(message)) {
                    if (++checks == 2) other.retainProfiles(rose.server, remaining)
                    true
                }
            assertEquals(2, checks)
            assertTrue(result.isEmpty())
            assertTrue(tracker.artifactsForSession(rose).isEmpty())
            assertTrue(sibling())
        }

    private inner class Managed(
        val server: MockWebServer,
        val api: Api,
    ) {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val account = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
        val gateway = api.nativeGateway

        init {
            DashboardAccount(api, account, "test-owner")
            gateway.installPhoneAccess(device, true)
        }

        val reader = BotProfileStore(device, account.key, gateway)
        val client = gateway.agentDistributionClient()
        val library = LibraryArtifactIndex(device, account.key)
        val owner = TaskOwner(client.serverLabel, account.key, 1, gateway.authenticationGeneration, "rose", 0L, 0L to 0L)

        fun reply(
            body: String,
            status: Int = 200,
        ) = server.enqueue(MockResponse().setResponseCode(status).setBody(body))

        suspend fun plan(change: BotDirectoryChange = BotDirectoryChange.Rename): ReviewedBotChange {
            reply(roster)
            return reviewBotDirectoryChange(owner, client.listProfiles(), change, "iris")
        }
    }

    private suspend fun managed(block: suspend Managed.() -> Unit) =
        withDashboardTestApi { server, api ->
            val session = Managed(server, api)
            try {
                session.reply(roster)
                session.reply(active)
                session.reader.refreshDirectory()
                assertTrue(session.library.keepFromMessage(text("rose")))
                assertTrue(session.library.keepFromMessage(text("lily")))
                session.block()
            } finally {
                session.reader.close()
            }
        }

    @Test fun ownerLossAfterSuccessfulPatchOrDeleteCannotReleasePendingOriginal() =
        runBlocking {
            for (change in listOf(BotDirectoryChange.Rename, BotDirectoryChange.Delete)) {
                managed {
                    val allowed = AtomicBoolean(true)
                    val review = plan(change)
                    val method = if (change == BotDirectoryChange.Rename) "PATCH" else "DELETE"
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when {
                                    request.method == method && request.path == "/api/profiles/rose" -> {
                                        allowed.set(false)
                                        MockResponse().setBody("{\"ok\":true,\"name\":\"iris\"}")
                                    }
                                    request.path == "/api/profiles/active" -> MockResponse().setBody(active)
                                    else -> MockResponse().setBody(roster)
                                }
                        }
                    val result = withTimeout(10_000) { gateway.commitBotIdentityChange(client, review) { allowed.get() } }
                    assertFalse(allowed.get())
                    assertTrue(result.pending && result.message.contains("待核"))
                    assertFalse(result.message.contains("未执行"))
                    assertEquals(5, server.requestCount)
                    // Same login, same profile name, new UI grant. A matching name isn't a receipt.
                    allowed.set(true)
                    reader.freshDirectory()
                    assertTrue(reader.identityChangePending("rose"))
                    val cold = LibraryArtifactIndex(device.reboot(), account.key)
                    assertTrue(cold.underReview("rose"))
                    assertEquals(listOf(text("lily")), cold.all())
                    assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                    assertEquals(7, server.requestCount)
                }
            }
        }

    @Test fun cancellationAfterServerReceivesDeleteRetainsReviewAndReleasesDirectoryLock() =
        runBlocking {
            managed {
                val review = plan(BotDirectoryChange.Delete)
                lateinit var operation: Job
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when {
                                request.method == "DELETE" -> {
                                    operation.cancel()
                                    MockResponse().setBody("{\"ok\":true}")
                                }
                                request.path == "/api/profiles/active" -> MockResponse().setBody(active)
                                else -> MockResponse().setBody(roster)
                            }
                    }
                operation = launch(start = CoroutineStart.LAZY) { gateway.commitBotIdentityChange(client, review) { true } }
                withTimeout(10_000) {
                    operation.join()
                    reader.freshDirectory()
                }
                assertTrue(operation.isCancelled)
                assertTrue(library.underReview("rose"))
                assertEquals(listOf(text("lily")), library.all())
                assertEquals(7, server.requestCount)
            }
        }

    @Test fun nativePreSendStopReleasesOriginalButAnUnprovedConflictDoesNot() =
        runBlocking {
            managed {
                val review = plan()
                val initialCheck = AtomicBoolean(true)
                // First check in executeJson succeeds. The transport guard aborts before sending.
                val guarded = client.guarded { !library.underReview("rose") || initialCheck.getAndSet(false) }
                reply(roster)
                val stop = gateway.commitBotIdentityChange(guarded, review) { true }
                assertTrue(stop.message.contains("未提交"))
                assertEquals(4, server.requestCount)
                assertFalse(library.underReview("rose"))
                assertEquals(2, library.all().size)
                reply(roster)
                reply("", 409)
                val unknown = gateway.commitBotIdentityChange(client, review) { true }
                assertTrue(unknown.message.contains("待核"))
                assertTrue(library.underReview("rose"))
                assertEquals(listOf(text("lily")), library.all())
                assertEquals(6, server.requestCount)
            }
        }

    @Test fun managementReviewRestrictsBeforeValidationAndNeverGrantsANewName() =
        runBlocking {
            managed {
                val grant = reader.avatarGrant("rose")
                val page = client.guarded { reader.avatarGrant("rose") == grant }
                reply("{\"profiles\":[{\"name\":\"lily\"},{\"name\":\"lily\"}]}")
                assertTrue(runCatching { page.listProfiles() }.isFailure)
                assertEquals(2, library.all().size)
                reply("{\"profiles\":[{\"name\":\"lily\"},{\"name\":\"iris\"}]}")
                val latest = page.listProfiles()
                assertTrue(runCatching { reviewBotDirectoryChange(owner, latest, BotDirectoryChange.Delete) }.isFailure)
                assertNull(reader.avatarGrant("rose"))
                assertNull(reader.avatarGrant("iris"))
                assertEquals(remaining, gateway.knownDirectory?.profiles?.toSet())
                assertFalse(gateway.phoneProfileAccess("iris").current)
                assertEquals(listOf(text("lily")), library.all())
                assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                reply(roster)
                reply(active)
                reader.freshDirectory()
                assertTrue(reader.canStartChat("rose"))
                assertFalse(library.keepFromMessage(text("rose")))
                assertEquals(listOf(text("lily")), LibraryArtifactIndex(device.reboot(), account.key).all())

                // The page can lose its own grant while waiting. A valid account-wide
                // omission must still reach the store before the page gets the error.
                val open = AtomicBoolean(true)
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            open.set(false)
                            return MockResponse().setBody("{\"profiles\":[{\"name\":\"lily\"}]}")
                        }
                    }
                assertTrue(runCatching { client.guarded { open.get() }.listProfiles() }.isFailure)
                assertNull(reader.avatarGrant("rose"))
                assertNull(library.sourceOwner("rose"))
            }
        }

    @Test fun preflightAndReadbackEachRevokeOtherRemovedBotsWithoutReaddingAny() =
        runBlocking {
            for (beforeWrite in listOf(true, false)) {
                managed {
                    val review = plan(BotDirectoryChange.Delete)
                    if (beforeWrite) {
                        reply("{\"profiles\":[{\"name\":\"rose\",\"description\":\"changed\"}]}")
                        assertTrue(runCatching { gateway.commitBotIdentityChange(client, review) { true } }.isFailure)
                        assertEquals(4, server.requestCount)
                        assertEquals(listOf(text("rose")), library.all())
                        assertFalse(library.underReview("rose"))
                    } else {
                        reply(roster)
                        reply("{\"ok\":true}")
                        reply("{\"profiles\":[{\"name\":\"iris\"}]}")
                        val receipt = withTimeout(10_000) { gateway.commitBotIdentityChange(client, review) { true } }
                        assertFalse(receipt.pending)
                        assertEquals(6, server.requestCount)
                        assertTrue(library.all().isEmpty())
                        assertNull(library.sourceOwner("rose"))
                        assertFalse(gateway.phoneProfileAccess("iris").current)
                    }
                    assertNull(library.sourceOwner("lily"))
                    assertFalse(gateway.phoneProfileAccess("lily").current)
                    assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                }
            }
        }

    @Test fun delayedManagementReadCannotBlockOrRevokeANewerLoginOrRegrant() =
        runBlocking {
            for (switchLogin in listOf(true, false)) {
                managed {
                    val first = AtomicBoolean(true)
                    val removeOnce = AtomicBoolean(true)
                    val started = CompletableDeferred<Unit>()
                    val release = CountDownLatch(1)
                    val omitted = "{\"profiles\":[{\"name\":\"lily\"}]}"
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                if (first.getAndSet(false)) {
                                    started.complete(Unit)
                                    if (!release.await(12, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                                    return MockResponse().setBody(omitted)
                                }
                                return MockResponse().setBody(
                                    when {
                                        request.path == "/api/profiles/active" -> active
                                        removeOnce.getAndSet(false) -> omitted
                                        else -> roster
                                    },
                                )
                            }
                        }
                    val previous = async(Dispatchers.IO) { runCatching { client.listProfiles() } }
                    try {
                        withTimeout(10_000) {
                            started.await()
                            if (switchLogin) {
                                gateway.invalidateAuthentication()
                                DashboardAccount(api, account, "test-owner")
                            } else {
                                // Retire rose and confirm a different grant before the old response returns.
                                client.listProfiles()
                                assertNull(library.sourceOwner("rose"))
                                reader.freshDirectory()
                                val next = requireNotNull(library.sourceOwner("rose"))
                                assertTrue(next.isNotBlank())
                                assertTrue(library.keepFromMessage(text("rose", next)))
                            }
                        }
                    } finally {
                        release.countDown()
                    }
                    assertTrue(previous.await().isFailure)
                    assertEquals(2, library.all().size)
                    assertEquals(2, LibraryArtifactIndex(device.reboot(), account.key).all().size)
                }
            }
        }

    @Test fun explicitWriteRejectionReleasesOnlyTheOriginalReviewButARejectedFollowUpReadCannot() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val context = DeliveryPersistenceTest.Device(files.newFolder())
                val scope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
                DashboardAccount(api, scope, "test-owner")
                val gateway = api.nativeGateway
                gateway.installPhoneAccess(context, true)
                val library = LibraryArtifactIndex(context, scope.key)
                val tracker = ArtifactDiscoveryTracker(context, scope.key)
                val client = AgentDistributionClient(api.origin, api.authenticatedHttpClient)
                val source = rose.copy(account = scope.key, server = client.serverLabel)

                fun respond(value: String) = server.enqueue(MockResponse().setBody(value))
                respond(roster)
                respond(active)
                gateway.profileDirectory()
                assertTrue(library.keepFromMessage(text("rose")))
                val before = tracker.recordMessage(source, "local", media, messageId = 1L).single()
                val owner = TaskOwner(client.serverLabel, scope.key, 1, gateway.authenticationGeneration, "rose", 0L, 0L to 0L)
                respond(roster)
                val plan = reviewBotDirectoryChange(owner, client.listProfiles(), BotDirectoryChange.Rename, "iris")
                respond(roster)
                val refused =
                    "Cannot rename profile 'rose': its config lives in the 'remote' config backend " +
                        "under that name, and renaming it there is not supported. Nothing was changed."
                server.enqueue(MockResponse().setResponseCode(400).setBody(JSONObject().put("detail", refused).toString()))
                val refusal = gateway.commitBotIdentityChange(client, plan) { true }
                assertTrue(refusal.message.contains("未执行"))
                assertFalse(library.underReview("rose"))
                assertEquals(listOf(text("rose")), library.all())
                assertEquals(before, tracker.get(source, before.slug))
                assertEquals(listOf(text("rose")), LibraryArtifactIndex(context.reboot(), scope.key).all())
                respond(roster)
                respond("{\"ok\":true,\"name\":\"iris\"}")
                server.enqueue(MockResponse().setResponseCode(403))
                assertTrue(gateway.commitBotIdentityChange(client, plan) { true }.pending)
                assertFalse(library.underReview("rose"))
                assertTrue(library.all().isEmpty())
                assertEquals(body, savedRows(context, scope.key).single().getString("payload_text"))
                assertNull(tracker.get(source, before.slug))
                assertEquals(8, server.requestCount)
            }
        }

    @Test fun submittedDeletionFencesArtifactsEvenWhenItsResponseIsLost() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val device = DeliveryPersistenceTest.Device(files.newFolder())
                val scope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
                DashboardAccount(api, scope, "test-owner")
                val gateway = api.nativeGateway
                gateway.installPhoneAccess(device, true)
                val library = LibraryArtifactIndex(device, scope.key)
                val client = AgentDistributionClient(api.origin, api.authenticatedHttpClient)

                fun respond(value: String) = server.enqueue(MockResponse().setBody(value))
                respond(roster)
                respond(active)
                gateway.profileDirectory()
                assertTrue(library.keepFromMessage(text("rose")))
                val owner = TaskOwner(client.serverLabel, scope.key, 1, gateway.authenticationGeneration, "rose", 0L, 0L to 0L)
                respond(roster)
                val plan = reviewBotDirectoryChange(owner, client.listProfiles(), BotDirectoryChange.Delete)
                assertTrue(runCatching { gateway.commitBotIdentityChange(client, plan) { false } }.isFailure)
                assertEquals(listOf(text("rose")), library.all())
                respond(roster)
                server.enqueue(MockResponse().setResponseCode(503))
                assertTrue(gateway.commitBotIdentityChange(client, plan) { true }.pending)
                assertEquals(5, server.requestCount)
                repeat(4) { assertEquals("GET", server.takeRequest().method) }
                assertEquals("DELETE", server.takeRequest().method)
                assertTrue(library.all().isEmpty())
                val cold = device.reboot()
                val reopened = LibraryArtifactIndex(cold, scope.key)
                assertTrue(reopened.underReview("rose"))
                assertTrue(reopened.all().isEmpty())
                assertEquals(body, savedRows(cold, scope.key).single().getString("payload_text"))
                // A GET with a matching string is not a receipt for the outstanding DELETE.
                gateway.installPhoneAccess(cold, true)
                val reader = BotProfileStore(cold, scope.key, gateway)
                try {
                    respond(roster)
                    respond(active)
                    reader.freshDirectory()
                    assertTrue(reader.identityChangePending("rose"))
                    assertTrue(reopened.all().isEmpty())
                    assertTrue(reopened.keepFromMessage(text("lily")))
                    assertEquals(body, savedRows(cold, scope.key).single().getString("payload_text"))
                    respond("{\"profiles\":[{\"name\":\"lily\"}]}")
                    server.enqueue(MockResponse().setResponseCode(503))
                    assertTrue(runCatching { reader.freshDirectory() }.isFailure)
                    assertFalse(reader.identityChangePending("rose"))
                    assertNull(reopened.sourceOwner("rose"))
                    assertEquals(listOf(text("lily")), reopened.all())
                    assertEquals(body, savedRows(cold, scope.key).single().getString("payload_text"))
                    assertEquals(9, server.requestCount)
                    repeat(4) { assertEquals("GET", server.takeRequest().method) }
                } finally {
                    reader.close()
                }
            }
        }

    @Test fun unconfirmedChangeContinuesOnlyByExplicitChoiceAsASeparateOwnerAndKeepsHeldRows() =
        runBlocking {
            managed {
                val tracker = ArtifactDiscoveryTracker(device, account.key)
                val source = rose.copy(account = account.key, server = client.serverLabel)
                val old = tracker.recordMessage(source, "here", media, messageId = 8L).single()
                val alive = tracker.recordMessage(source.copy(profile = "lily"), "here", media, messageId = 8L).single()
                val review = plan()
                reply(roster)
                reply("", 409)
                assertTrue(gateway.commitBotIdentityChange(client, review) { true }.pending)
                assertTrue(library.underReview("rose"))
                // Opening the choice and cancelling it changes nothing.
                reply(roster)
                val choice = gateway.prepareIdentityContinuation(client, owner) { true }
                assertTrue(library.underReview("rose"))
                assertEquals(listOf(text("lily")), library.all())
                assertTrue(library.unsettledOwners("rose").isEmpty())
                // A changed row at confirmation, or a page without its grant, cannot settle the hold.
                reply("{\"profiles\":[{\"name\":\"rose\",\"description\":\"changed\"},{\"name\":\"lily\"}]}")
                assertTrue(runCatching { gateway.continueAsNewIdentity(client, choice, allowed = { true }) }.isFailure)
                assertTrue(runCatching { gateway.continueAsNewIdentity(client, choice, allowed = { false }) }.isFailure)
                assertTrue(library.underReview("rose"))
                assertNull(library.sourceOwner("rose"))
                assertEquals(7, server.requestCount)
                val cancelOnce = AtomicBoolean(false)
                lateinit var operation: Job
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            if (cancelOnce.getAndSet(false)) operation.cancel()
                            return MockResponse().setBody(roster)
                        }
                    }
                val again = gateway.prepareIdentityContinuation(client, owner) { true }
                assertEquals(choice, again)
                cancelOnce.set(true)
                operation = launch(start = CoroutineStart.LAZY) { gateway.continueAsNewIdentity(client, again, allowed = { true }) }
                withTimeout(10_000) { operation.join() }
                assertTrue(operation.isCancelled)
                assertTrue(library.underReview("rose"))
                assertTrue(library.unsettledOwners("rose").isEmpty())
                val receipt = withTimeout(10_000) { gateway.continueAsNewIdentity(client, again, allowed = { true }) }
                assertFalse(receipt.pending)
                assertTrue(receipt.message.contains("没有重新提交"))
                assertTrue(receipt.message.contains("单独保存新成果"))
                assertTrue(receipt.message.contains("不修改服务器和手机授权"))
                assertTrue(receipt.message.contains("此前停用的权限不会恢复"))
                assertFalse(library.underReview("rose"))
                val next = requireNotNull(library.sourceOwner("rose"))
                assertTrue(next.isNotBlank())
                assertEquals(listOf(again.held), library.unsettledOwners("rose"))
                assertEquals(listOf(text("lily")), library.all())
                assertFalse(library.keepFromMessage(text("rose")))
                assertNull(tracker.get(source, old.slug))
                assertSame(alive, tracker.get(alive.scope, alive.slug))
                // The used review is expired, and the unconfirmed change was never resubmitted.
                assertTrue(runCatching { gateway.continueAsNewIdentity(client, again, allowed = { true }) }.isFailure)
                assertEquals(10, server.requestCount)
                assertEquals(listOf("PATCH"), List(server.requestCount) { server.takeRequest().method }.filter { it != "GET" })
                // Only newly captured material belongs to the new owner, also after a restart.
                assertTrue(library.keepFromMessage(text("rose", next)))
                val replay = ChatMsg("assistant", listOf(Part.Text(media)), serverId = 9L)
                assertTrue(tracker.observe(source, "here", listOf(replay)) { true }.isEmpty())
                val current = replay.withArtifactSource(next, profileSessionKey("rose", "sid"))
                val fresh = tracker.observe(source, "here", listOf(current)) { true }.single()
                assertSame(fresh, tracker.get(source, old.slug))
                val cold = device.reboot()
                val reopened = LibraryArtifactIndex(cold, account.key)
                assertFalse(reopened.underReview("rose"))
                assertEquals(next, reopened.sourceOwner("rose"))
                assertEquals(setOf(text("lily"), text("rose", next)), reopened.all().toSet())
                assertEquals(setOf("", next), savedRows(cold, account.key).map { it.optString("index_owner") }.toSet())
                assertTrue(savedRows(cold, account.key).all { it.getString("payload_text") == body })
                assertEquals(listOf(again.held), reopened.unsettledOwners("rose"))
            }
        }

    @Test fun continuationIsBoundToItsLoginAndAnAuthoritativeOmissionSettlesWithoutAdopting() =
        runBlocking {
            managed {
                val review = plan(BotDirectoryChange.Delete)
                reply(roster)
                reply("", 503)
                assertTrue(withTimeout(10_000) { gateway.commitBotIdentityChange(client, review) { true } }.pending)
                reply(roster)
                val choice = gateway.prepareIdentityContinuation(client, owner) { true }
                gateway.invalidateAuthentication()
                DashboardAccount(api, account, "test-owner")
                assertTrue(runCatching { gateway.continueAsNewIdentity(client, choice, allowed = { true }) }.isFailure)
                assertEquals(6, server.requestCount)
                assertTrue(library.underReview("rose"))
                assertEquals(listOf(text("lily")), library.all())
                reply(roster)
                reply(active)
                gateway.profileDirectory()
                val renewed = gateway.agentDistributionClient()
                val current = owner.copy(authentication = gateway.authenticationGeneration)
                assertTrue(runCatching { gateway.continueAsNewIdentity(renewed, choice, allowed = { true }) }.isFailure)
                assertTrue(library.underReview("rose"))
                reply("{\"profiles\":[{\"name\":\"lily\"}]}")
                assertTrue(runCatching { gateway.prepareIdentityContinuation(renewed, current) { true } }.isFailure)
                assertFalse(library.underReview("rose"))
                assertNull(library.sourceOwner("rose"))
                assertTrue(library.unsettledOwners("rose").isEmpty())
                assertEquals(listOf(text("lily")), library.all())
                assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                assertEquals(9, server.requestCount)
            }
        }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        val queued = CompletableDeferred<Unit>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            synchronized(tasks) { tasks.addLast(block) }
            queued.complete(Unit)
        }

        fun drain() {
            while (true) {
                val next = synchronized(tasks) { tasks.removeFirstOrNull() } ?: return
                next.run()
            }
        }
    }

    @Test fun continuationVerifiesJobLoginGrantAndHeldIdentityUpToFirstWrite() =
        runBlocking {
            // 1. Cancellation while queued on IO or right inside the pre-write check must not clear cards or swap owner.
            for (cancelInGuard in listOf(false, true)) {
                managed {
                    val tracker = ArtifactDiscoveryTracker(device, account.key)
                    val source = rose.copy(account = account.key, server = client.serverLabel)
                    val old = tracker.recordMessage(source, "here", media, messageId = 8L).single()
                    val review = plan()
                    reply(roster)
                    reply("", 409)
                    assertTrue(gateway.commitBotIdentityChange(client, review) { true }.pending)
                    reply(roster)
                    val choice = gateway.prepareIdentityContinuation(client, owner) { true }
                    reply(roster)
                    val io = QueuedDispatcher()
                    val cancelNow = AtomicBoolean(false)
                    lateinit var operation: Job
                    operation =
                        launch {
                            gateway.continueAsNewIdentity(
                                client,
                                choice,
                                {
                                    if (cancelNow.get()) operation.cancel()
                                    true
                                },
                                io = io,
                            )
                        }
                    withTimeout(10_000) { io.queued.await() }
                    if (cancelInGuard) cancelNow.set(true) else operation.cancel()
                    io.drain()
                    withTimeout(10_000) { operation.join() }
                    assertTrue(operation.isCancelled)
                    assertTrue(library.underReview("rose"))
                    assertNull(library.sourceOwner("rose"))
                    assertTrue(library.unsettledOwners("rose").isEmpty())
                    assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                    val probe =
                        ArtifactDiscoveryTracker(
                            device.accountPreferences("artifact_discovery", account.key),
                            account.key,
                            evidence = DeliveryEvidence(device, account.key, "artifact-sessions"),
                        )
                    assertEquals(
                        listOf(old.slug),
                        probe.allTrackedArtifacts({ it.server == source.server && it.profile == "rose" }).map { it.slug },
                    )
                }
            }

            // 2. Login switch or profile grant expiry while queued on IO must abort before clearing discovery cards.
            for (switchLogin in listOf(true, false)) {
                managed {
                    val tracker = ArtifactDiscoveryTracker(device, account.key)
                    val source = rose.copy(account = account.key, server = client.serverLabel)
                    val old = tracker.recordMessage(source, "here", media, messageId = 8L).single()
                    val review = plan()
                    reply(roster)
                    reply("", 409)
                    assertTrue(gateway.commitBotIdentityChange(client, review) { true }.pending)
                    reply(roster)
                    val choice = gateway.prepareIdentityContinuation(client, owner) { true }
                    reply(roster)
                    val allowed = AtomicBoolean(true)
                    val io = QueuedDispatcher()
                    val result =
                        async {
                            runCatching { gateway.continueAsNewIdentity(client, choice, { allowed.get() }, io = io) }
                        }
                    withTimeout(10_000) { io.queued.await() }
                    if (switchLogin) {
                        gateway.invalidateAuthentication()
                        DashboardAccount(api, account, "test-owner")
                    } else {
                        allowed.set(false)
                    }
                    io.drain()
                    assertTrue(withTimeout(10_000) { result.await() }.isFailure)
                    assertTrue(library.underReview("rose"))
                    assertNull(library.sourceOwner("rose"))
                    assertTrue(library.unsettledOwners("rose").isEmpty())
                    assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                    val probe =
                        ArtifactDiscoveryTracker(
                            device.accountPreferences("artifact_discovery", account.key),
                            account.key,
                            evidence = DeliveryEvidence(device, account.key, "artifact-sessions"),
                        )
                    assertEquals(
                        listOf(old.slug),
                        probe.allTrackedArtifacts({ it.server == source.server && it.profile == "rose" }).map { it.slug },
                    )
                }
            }

            // 3. A replacement hold under the same owner string must not be settled, while an admitted local commit finishes reliably.
            managed {
                val tracker = ArtifactDiscoveryTracker(device, account.key)
                val source = rose.copy(account = account.key, server = client.serverLabel)
                val old = tracker.recordMessage(source, "here", media, messageId = 8L).single()
                val artifacts = ProfileArtifacts(device, account.key, client.serverLabel)
                val firstHold = requireNotNull(artifacts.beginReview("rose"))
                reply(roster)
                val choice = gateway.prepareIdentityContinuation(client, owner) { true }
                reply(roster)
                val io = QueuedDispatcher()
                val stale =
                    async {
                        runCatching { gateway.continueAsNewIdentity(client, choice, { true }, io = io) }
                    }
                withTimeout(10_000) { io.queued.await() }
                assertTrue(artifacts.releaseRejected("rose", firstHold))
                val secondHold = requireNotNull(artifacts.beginReview("rose"))
                io.drain()
                val failure = withTimeout(10_000) { stale.await() }.exceptionOrNull()
                assertTrue(failure is BotProfileProblem && failure.message.orEmpty().contains("待核记录已变化"))
                assertTrue(library.underReview("rose"))
                assertNull(library.sourceOwner("rose"))
                assertTrue(library.unsettledOwners("rose").isEmpty())
                val probeBefore =
                    ArtifactDiscoveryTracker(
                        device.accountPreferences("artifact_discovery", account.key),
                        account.key,
                        evidence = DeliveryEvidence(device, account.key, "artifact-sessions"),
                    )
                assertEquals(
                    listOf(old.slug),
                    probeBefore.allTrackedArtifacts({ it.server == source.server && it.profile == "rose" }).map { it.slug },
                )

                // Reopening the original confirmation against a second hold also fails before IO.
                reply(roster)
                assertTrue(runCatching { gateway.continueAsNewIdentity(client, choice, allowed = { true }) }.isFailure)
                assertTrue(library.underReview("rose"))
                reply(roster)
                val current = gateway.prepareIdentityContinuation(client, owner) { true }
                assertNotEquals(choice, current)
                assertSame(secondHold, current.request)

                // Once verified and entered, cancelling after the local commit finishes does not lose the durable transition or old rows.
                reply(roster)
                val commitIo = QueuedDispatcher()
                val committed = launch { gateway.continueAsNewIdentity(client, current, { true }, io = commitIo) }
                withTimeout(10_000) { commitIo.queued.await() }
                commitIo.drain()
                committed.cancel()
                withTimeout(10_000) { committed.join() }
                assertTrue(committed.isCancelled)
                assertFalse(library.underReview("rose"))
                assertFalse(artifacts.releaseRejected("rose", secondHold))
                val next = requireNotNull(library.sourceOwner("rose"))
                assertTrue(next.isNotBlank())
                assertEquals(listOf(current.held), library.unsettledOwners("rose"))
                assertEquals(listOf(text("lily")), library.all())
                assertEquals(body, savedRows(device, account.key).single().getString("payload_text"))
                val probeAfter =
                    ArtifactDiscoveryTracker(
                        device.accountPreferences("artifact_discovery", account.key),
                        account.key,
                        evidence = DeliveryEvidence(device, account.key, "artifact-sessions"),
                    )
                assertTrue(probeAfter.allTrackedArtifacts({ it.server == source.server && it.profile == "rose" }).isEmpty())
                val cold = LibraryArtifactIndex(device.reboot(), account.key)
                assertFalse(cold.underReview("rose"))
                assertEquals(next, cold.sourceOwner("rose"))
                assertEquals(listOf(current.held), cold.unsettledOwners("rose"))
            }
        }
}
