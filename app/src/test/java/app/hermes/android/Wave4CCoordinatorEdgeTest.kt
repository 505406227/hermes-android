package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.Proxy
import java.util.Collections

@OptIn(ExperimentalCoroutinesApi::class)
class Wave4CCoordinatorEdgeTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var state: ChatState

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply { logged = true }
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun resolvingRemoteWithConflictingRootAndTipDraftsNeverCreatesAThirdEditor() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val entry = DirectorySession(tip, setOf(root, tip), "Same", 10L, false, lineageRootId = root, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(entry))
        val rootSession = state.trackSession("root", "alpha", exactSlotOnly = true).apply { input = "root draft" }
        val tipSession = state.trackSession("tip", "alpha", exactSlotOnly = true).apply { input = "tip draft" }
        val router =
            DirectorySessionRouter(
                state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val first = router.planDirectoryOpen(entry, passive = true)
        val second = router.planDirectoryOpen(entry, passive = true)
        assertSame(tipSession, first.session)
        assertSame(tipSession, second.session)
        assertEquals(2, state.sessions.size)
        assertEquals("root draft", rootSession.input)
        assertEquals("tip draft", tipSession.input)
    }

    @Test
    fun mergeResolvedAliasShellRejectsLocalArchiveAndGroupTargets() {
        val live = state.trackSession("same", "alpha").apply { input = "live draft" }
        val archive = state.trackSession("same", "alpha", localArchive = true, exactSlotOnly = true)
        val group = state.groupSession("group:5:alpha:room", "alpha")
        val router =
            DirectorySessionRouter(
                state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        assertNull(router.mergeResolvedAliasShell(live, archive).removedDuplicateKey)
        assertNull(router.mergeResolvedAliasShell(live, group).removedDuplicateKey)
        assertEquals("live draft", live.input)
        assertTrue(live.key in state.sessions)
    }

    @Test
    fun reconcileObservedCheckpointAbortsOnTranscriptSwitchOrNewLiveTurn() =
        runBlocking {
            val checkpoint = NativeCheckpoint("a".repeat(32), 7L, "known", maybeAccepted = true)
            val session =
                state.trackSession("chat", "default").apply {
                    storedSessionId = "t1"
                    observedNative = checkpoint
                }
            var cleared = 0
            var mutateBeforeReturn: () -> Unit = {}
            val coordinator =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ ->
                        mutateBeforeReturn()
                        JSONObject()
                            .put("ref", JSONObject().put("session_id", "chat"))
                            .put("admission_id", "known")
                            .put("replay_epoch", checkpoint.epoch)
                            .put("status", "terminal")
                            .put("outcome", "completed")
                    },
                    onClearedStaleObserved = { _, _ -> cleared++ },
                    onTerminalObserved = { _, _, _ -> cleared++ },
                    onUnauthorized = {},
                )
            mutateBeforeReturn = { session.storedSessionId = "t2" }
            assertEquals(
                ObservationReconcileOutcome.Unconfirmed,
                coordinator.reconcileObservedCheckpoint(session, "default", state.authGeneration) { true },
            )
            assertEquals(checkpoint, session.observedNative)
            assertEquals(0, cleared)

            session.storedSessionId = "t1"
            mutateBeforeReturn = { session.live = LiveTurn() }
            assertEquals(
                ObservationReconcileOutcome.Unconfirmed,
                coordinator.reconcileObservedCheckpoint(session, "default", state.authGeneration) { true },
            )
            assertEquals(checkpoint, session.observedNative)
            assertEquals(0, cleared)
        }

    @Test
    fun currentFailureDoesNotDisplayAnOlderCompletedReceiptLabel() {
        val session =
            state.trackSession("chat", "alpha").apply {
                sourceChannel = "gateway"
                live =
                    LiveTurn().apply {
                        finished = true
                        endedStatus = "failed"
                    }
            }
        val item =
            SessionSidebarItem(
                key = "session:alpha:chat",
                title = "Chat",
                status = "失败",
                selected = false,
                lastActiveAt = 200L,
                onSelect = {},
                sessionIds = setOf(profileSessionKey("alpha", "chat")),
                profileName = "alpha",
                sourceChannel = "gateway",
                displayStatus = SessionDisplayStatus.Failed,
            )
        val earlierSuccess =
            TaskResult(
                eventId = "ev-1",
                source = ResultSource(ResultKind.Native, "alpha", "chat", "t1", title = "Chat"),
                label = "任务已完成",
                body = "done",
                occurred = 100L,
                unread = false,
            )
        val summary = privateMessageSummary(item, session, listOf(earlierSuccess), emptyList())
        assertEquals(MessageStatus.Failed, summary.status)
        assertEquals("失败", summary.preview)
    }

    @Test
    fun originalFirstGenBotWithEmptyOwnerStillBuildsVerifiedLiveReplyAndReconcilesPastTwelvePages() =
        runBlocking {
            val profile = "rose"
            val physical = "stored"
            val index = LibraryArtifactIndex(DeliveryPersistenceTest.Device(temp.newFolder()), "acct")
            val profiles =
                BotProfileStore(
                    BotProfileClient { _, _, _ -> error("No profile requests") },
                    loadDirectory = { NativeProfileDirectory(profile, listOf(profile)) },
                    dispatcher = Dispatchers.Unconfined,
                )
            val origin = "https://example.invalid/".toHttpUrl()
            val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
            val auth =
                HermesNativeAuth(
                    origin,
                    client,
                    object : NativeCredentialStore {
                        override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                        override fun write(credentials: NativeCredentials?) = error("No write")
                    },
                )
            val api = Api(origin, client, auth)
            try {
                profiles.refreshDirectory()
                val sprint =
                    SprintWorkspaceController(
                        OfflineComposerFixture(),
                        api,
                        "acct",
                        state.appScope,
                        { state.authGeneration },
                        { state.logged },
                    )
                val access = TaskAccess(api, state, profiles, sprint)
                index.verifiedProfiles(setOf(profile))
                val owner = requireNotNull(index.sourceOwner(profile))
                assertEquals("", owner)

                val session = state.trackSession("runtime", profile, fromNativeCreate = true)
                state.currentKey = session.key
                val attachment = NativeAttachment("runtime", physical, JSONObject())
                session.useDirectoryAttachment(attachment)
                val source = requireNotNull(ReplyArtifactSource.capture(session, access, index))
                val toolResult =
                    """{"resolved_path":"/opt/data/report.md","files_modified":["/opt/data/report.md"],"bytes_written":6,"verified":true}"""
                val tool =
                    Part.Tool(
                        "call",
                        "write_file",
                        "completed",
                        "",
                        toolResult,
                        1L,
                        false,
                    )
                val live =
                    LiveTurn().apply {
                        artifactSource = source
                        native =
                            NativeTurnStream(NativeCheckpoint("a".repeat(32), 1L, "t", maybeAccepted = true)).apply {
                                completion = NativeCompletion("completed", assistantRowId = 1203L)
                            }
                        parts = listOf(tool, Part.Text("done"))
                        endedStatus = "completed"
                        finished = true
                        session.live = this
                    }
                val confirmed = ConfirmedDeliveries(index::sourceOwner)
                val reconciler = SessionArtifactReconciler(index, confirmed)
                val built = requireNotNull(reconciler.buildVerifiedLiveReply(session, live, live.parts, access, owner))
                val row = requireNotNull(built.row)
                assertEquals(1203L, row.serverId)

                val rows =
                    (1L..1203L).map { id ->
                        when (id) {
                            1L -> SessionMessage("user", "make report", serverId = id)
                            2L ->
                                SessionMessage(
                                    "assistant",
                                    "",
                                    serverId = id,
                                    writeCalls = mapOf("call" to HistoryWriteProof.compute(id, "report")),
                                )
                            3L -> SessionMessage("tool", tool.result, toolName = "write_file", toolCallId = "call", serverId = id)
                            1203L -> SessionMessage("assistant", "done", serverId = id)
                            else -> SessionMessage("assistant", "same", serverId = id)
                        }
                    }
                val offsets = mutableListOf<Int>()
                val plan =
                    reconciler.reconcileMessages(
                        profile = profile,
                        canonicalHistoryId = physical,
                        sessionTitle = "long",
                        messages = listOf(row),
                        verify = {},
                        fetchPage = { offset, limit ->
                            offsets += offset
                            val remaining = rows.dropLast(offset)
                            SessionMessagesOutcome.Success(remaining.takeLast(limit), remaining.size > limit)
                        },
                        expand = { error("No expand") },
                    )
                assertEquals(DeliveryResolutionPlan.Resolved(1), plan)
                assertEquals(1200, offsets.last())
                assertEquals(3L, index.all().single().messageId)

                // Overlapping ID with conflicting owner fails closed and returns empty.
                val historyKey = profileSessionKey(profile, physical)
                val conflict =
                    reconciler.fetchTurnWindow(profile, physical, owner, setOf(4L), {}) { offset, _ ->
                        when (offset) {
                            0 ->
                                SessionMessagesOutcome.Success(
                                    listOf(SessionMessage("assistant", "done", serverId = 4L).withSourceOwner(owner, historyKey)),
                                    true,
                                )
                            1 ->
                                SessionMessagesOutcome.Success(
                                    listOf(
                                        SessionMessage("user", "start", serverId = 1L),
                                        SessionMessage("assistant", "foreign", serverId = 4L)
                                            .withSourceOwner("other-owner", historyKey),
                                    ),
                                    false,
                                )
                            else -> error("unexpected offset $offset")
                        }
                    }
                assertTrue(conflict.isEmpty())
                assertNotNull(owner)
            } finally {
                profiles.close()
                api.deactivate()
            }
        }

    @Test
    fun localForkLinkPreservesParentAndChildAcrossPagedDirectoryAndAllSidebarView() =
        runBlocking {
            val parent = profileSessionKey("alpha", "parent")
            val child = profileSessionKey("alpha", "child")
            val link = SessionForkLink(parent, child, "Parent", "Child")
            val rows =
                JSONArray()
                    .put(
                        JSONObject()
                            .put("profile", "alpha")
                            .put("id", "parent")
                            .put("title", "Parent")
                            .put("source", "desktop")
                            .put("message_count", 2)
                            .put("started_at", 10)
                            .put("last_active", 20)
                            .put("_lineage_root_id", "parent"),
                    ).put(
                        JSONObject()
                            .put("profile", "alpha")
                            .put("id", "child")
                            .put("title", "Child")
                            .put("source", "desktop")
                            .put("message_count", 2)
                            .put("started_at", 11)
                            .put("last_active", 21)
                            .put("_lineage_root_id", "parent"),
                    )
            val resp =
                loadRecentDirectory(
                    profile = "alpha",
                    forkChildKeys = setOf(child),
                ) {
                    JSONObject()
                        .put("sessions", rows)
                        .put("total", 2)
                        .put("offset", 0)
                        .put("limit", DIRECTORY_LIMIT)
                }
            val loaded = resp.page.getOrThrow()
            assertEquals(2, loaded.size)
            state.directory = SessionDirectory(stored = loaded)
            state.currentKey = "other"
            val recent =
                sessionSidebarItems(
                    state = state,
                    onLocal = {},
                    onRemote = {},
                    forkLinks = listOf(link),
                    includeCached = true,
                )
            assertEquals(2, recent.size)
            val childItem = recent.single { it.directoryEntry?.storedSessionId == child }
            assertTrue(childItem.isFork)
            assertFalse(parent in childItem.sessionIds)
            val tree = sidebarForkTree(recent, listOf(link)) { _, _ -> error("unexpected placeholder") }
            assertEquals(1, tree.single { it.directoryEntry?.storedSessionId == child }.forkDepth)
            val all = mergeSidebarAllItems(recent, emptyList(), emptyList())
            assertEquals(2, all.size)
            assertEquals(setOf(parent, child), all.mapNotNull { it.directoryEntry?.storedSessionId }.toSet())
            val parentLocal = state.trackSession("parent", "alpha", exactSlotOnly = true).apply { input = "draft" }
            assertNull(loaded.single { it.storedSessionId == child }.findLocal(state.sessions.values))
            assertEquals(parent, HeldConversation(parentLocal, "alpha").matching(loaded)?.storedSessionId)
        }

    @Test
    fun archivedWorkspaceOpenUsesArchivedReasonAndSyncInvalidatesStaleRoutineUnlock() {
        val router =
            DirectorySessionRouter(
                state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = {
                    mapOf(
                        "alpha" to
                            RoutinesInboxSnapshot(
                                supported = true,
                                items = listOf(RoutinesInboxItem("s1", "alpha", "j", "t", 1L, "p", false, false)),
                            ),
                    )
                },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val archivedPlan = requireNotNull(router.planWorkspaceOpen("arch", "alpha", sourceHint = "desktop", archived = true))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), archivedPlan.policy)
        assertFalse(archivedPlan.policy.canWrite)

        val routine = state.trackSession("s1", "alpha").apply { routineContinuationUnlocked = true }
        val desktopEntry =
            DirectorySession(
                profileSessionKey("alpha", "s1"),
                setOf(profileSessionKey("alpha", "s1")),
                "Routine turned desktop",
                10L,
                false,
                source = "desktop",
            )
        state.directory = SessionDirectory(stored = listOf(desktopEntry))
        router.syncDirectoryWritePolicies(listOf(desktopEntry))
        assertFalse(routine.routineContinuationUnlocked)
        assertEquals(SessionWritePolicy.Writable, routine.writePolicy)
    }

    @Test(timeout = 20_000L)
    fun passiveSessionControlRefreshNeverSendsSessionResume() =
        runBlocking {
            val methods = Collections.synchronizedList(mutableListOf<String>())
            val openSockets = Collections.synchronizedList(mutableListOf<WebSocket>())
            val server = MockWebServer()
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.requestUrl?.encodedPath
                        if (path == "/api/auth/ws-ticket") {
                            return MockResponse().setResponseCode(200).setBody("""{"ticket":"local_fixture","ttl_seconds":30}""")
                        }
                        if (path == "/api/ws") {
                            return MockResponse()
                                .setHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                                .withWebSocketUpgrade(
                                    object : WebSocketListener() {
                                        override fun onOpen(
                                            webSocket: WebSocket,
                                            response: Response,
                                        ) {
                                            openSockets += webSocket
                                            webSocket.send(
                                                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready",""" +
                                                    """"payload":{"session_authority":true}}}""",
                                            )
                                        }

                                        override fun onClosing(
                                            webSocket: WebSocket,
                                            code: Int,
                                            reason: String,
                                        ) {
                                            webSocket.close(1000, null)
                                        }

                                        override fun onMessage(
                                            webSocket: WebSocket,
                                            text: String,
                                        ) {
                                            val req = JSONObject(text)
                                            val method = req.getString("method")
                                            methods += method
                                            val result =
                                                when (method) {
                                                    "session.info" ->
                                                        JSONObject()
                                                            .put("session_id", "chat")
                                                            .put("provider", "one")
                                                            .put("model", "alpha")
                                                            .put("reasoning_effort", "medium")
                                                    "model.options" ->
                                                        JSONObject()
                                                            .put("model", "alpha")
                                                            .put("provider", "one")
                                                            .put(
                                                                "providers",
                                                                JSONArray().put(
                                                                    JSONObject()
                                                                        .put("slug", "one")
                                                                        .put("authenticated", true)
                                                                        .put("models", JSONArray().put("alpha")),
                                                                ),
                                                            )
                                                    "subagent.roster" -> JSONObject().put("sessions", JSONArray())
                                                    "bot_delivery.list" -> JSONObject().put("deliveries", JSONArray())
                                                    else -> JSONObject()
                                                }
                                            webSocket.send("""{"jsonrpc":"2.0","id":${req.getLong("id")},"result":$result}""")
                                        }
                                    },
                                )
                        }
                        return MockResponse().setResponseCode(200).setBody("""{"providers":[]}""")
                    }
                }
            val local = InetAddress.getLoopbackAddress()
            val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            val client =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                check(hostname == "localhost")
                                return listOf(local)
                            }
                        },
                    ).build()
            server.useHttps(tls.sslSocketFactory(), false)
            server.protocols = listOf(Protocol.HTTP_1_1)
            server.start(local, 0)
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            val auth =
                HermesNativeAuth(
                    origin,
                    client,
                    object : NativeCredentialStore {
                        override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                        override fun write(credentials: NativeCredentials?) = error("No write")
                    },
                )
            val api = Api(origin, client, auth)
            try {
                val sprint =
                    SprintWorkspaceController(
                        OfflineComposerFixture(),
                        api,
                        "acct",
                        state.appScope,
                        { state.authGeneration },
                        { state.logged },
                    )
                val session = state.trackSession("chat", "default", fromNativeCreate = true)
                sprint.refreshSessionControls(
                    session = session,
                    profile = "default",
                    fallbackProvider = "",
                    fallbackModel = "",
                    aliases = emptySet(),
                    authorizedProfiles = setOf("default"),
                    visibleSessionIds = setOf("chat"),
                    authGen = state.authGeneration,
                    allowAttach = false,
                    onUnauthorized = {},
                    stillVisible = { true },
                )
                withTimeout(5_000L) {
                    while (sprint.sessionParameters[session.key]?.visible != true) {
                        kotlinx.coroutines.delay(20)
                    }
                }
                assertTrue("session.info" in methods)
                assertFalse("session.resume" in methods)
                val params = requireNotNull(sprint.sessionParameters[session.key])
                assertTrue(params.visible && params.canSwitchModel)
                assertEquals("one", params.provider)
                assertEquals("alpha", params.model)
                assertEquals("medium", params.reasoningEffort)
            } finally {
                state.appScope.cancel()
                openSockets.toList().forEach { it.close(1000, null) }
                api.deactivate()
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                server.shutdown()
            }
        }

    @Test
    fun attachmentMarksAttachedForNormalFifoWhileRestartRequiresVerification() {
        val fresh = state.trackSession("s1", "alpha", fromNativeCreate = true)
        assertTrue(fresh.saveComposer(ComposerQueue(listOf(QueuedPrompt("q1", "follow up")))))
        fresh.useNativeAttachmentIdentity(NativeAttachment("s1", "s1", JSONObject()))
        assertEquals(AttachmentState.Attached, fresh.attachmentState)
        fresh.queueIdleConfirmed = true
        val dispatch = requireNotNull(fresh.queueDispatch(activityKnown = true, activity = NativeSessionActivity.Idle))
        assertEquals("q1", dispatch.head.id)
        assertFalse(dispatch.verifyIdle)

        val restarted = state.trackSession("s2", "alpha", fromNativeCreate = true)
        assertTrue(restarted.saveComposer(ComposerQueue(listOf(QueuedPrompt("q2", "after restart")))))
        assertEquals(AttachmentState.Detached, restarted.attachmentState)
        assertFalse(restarted.queueIdleConfirmed)
        val coldDispatch = requireNotNull(restarted.queueDispatch(activityKnown = false, activity = null))
        assertTrue(coldDispatch.verifyIdle)
    }

    @Test
    fun pendingDraftSlotMoveFailurePersistsRealSidAndRetriesOnRebootWithCoexistingSession() {
        val storage = AccountStorageScope.registered("account-" + "d".repeat(43))
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val store = ComposerDraftStore(device, storage)
        val owner = ChatState(store).apply { logged = true }
        val photo = ComposerAttachment("img", "a.jpg", "image/jpeg", 42)
        try {
            val other = owner.trackSession("other", "writer", fromNativeCreate = true)
            assertTrue(other.saveComposer(ComposerQueue(), "other draft"))
            val editor = owner.restoreSubmission("b".repeat(32), "writer")
            val originalSlot = editor.composerSlot
            assertTrue(editor.saveComposer(ComposerQueue(), "pending draft", listOf(photo)))
            editor.useNativeAttachmentIdentity(NativeAttachment("real", "real", JSONObject()))
            device.failures = 1
            owner.useSessionDraft(editor)
            device.failures = 0
            assertEquals(originalSlot, editor.unmovedDraftSlot)
            val rows = sessionRowsForPersist(owner.order, owner.sessions)
            val prefs = storage.chatPreferences(device)
            val curSlot =
                editor.unmovedDraftSlot?.takeIf(String::isNotBlank)
                    ?: localSessionSlot(editor.botProfile, requireNotNull(editor.sessionId), editor.placeholderSid)
            val edit = prefs.edit().putString(KEY_CURRENT, curSlot)
            writeSavedSessionIndex(edit, rows, readSavedSessionIndex(prefs))
            assertTrue(edit.commit())

            val cold = device.reboot()
            val coldPrefs = storage.chatPreferences(cold)
            val index = readSavedSessionIndex(coldPrefs).entries
            val pendingRow = index.single { it.sid == "real" }
            assertEquals(originalSlot, pendingRow.unmovedDraftSlot)
            assertEquals(coldPrefs.getString(KEY_CURRENT, null), pendingRow.localSlot)

            val reopened = ChatState(ComposerDraftStore(cold, storage)).apply { logged = true }
            try {
                val restored =
                    reopened.trackSession(
                        pendingRow.sid,
                        pendingRow.botProfile,
                        pendingRow.localArchive,
                        exactSlotOnly = true,
                        initialDraftSlot = pendingRow.unmovedDraftSlot,
                    )
                if (restored.composerSlot == pendingRow.unmovedDraftSlot) {
                    reopened.useSessionDraft(restored)
                }
                assertNull(restored.unmovedDraftSlot)
                assertEquals(localSessionSlot("writer", "real", false), restored.composerSlot)
                assertEquals("pending draft", restored.input)
                assertEquals(listOf(photo), restored.draftAttachments)
                assertEquals("other draft", reopened.drafts?.read(localSessionSlot("writer", "other", false)))
            } finally {
                reopened.dispose()
            }
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun blankNonSteerUserRowWithServerIdStillSeparatesTwoTurns() =
        runBlocking {
            val profile = "rose"
            val physical = "stored"
            val index = LibraryArtifactIndex(DeliveryPersistenceTest.Device(temp.newFolder()), "acct")
            index.verifiedProfiles(setOf(profile))
            val owner = requireNotNull(index.sourceOwner(profile))
            val historyKey = profileSessionKey(profile, physical)
            val confirmed = ConfirmedDeliveries(index::sourceOwner)
            val reconciler = SessionArtifactReconciler(index, confirmed)
            val toolResult =
                """{"resolved_path":"/opt/data/report.md","files_modified":["/opt/data/report.md"],"bytes_written":6,"verified":true}"""
            val turnOneAndBlankTurnTwo =
                listOf(
                    SessionMessage("user", "first", serverId = 1L),
                    SessionMessage(
                        "assistant",
                        "",
                        serverId = 2L,
                        writeCalls = mapOf("call" to HistoryWriteProof.compute(2L, "report")),
                    ),
                    SessionMessage("tool", toolResult, toolName = "write_file", toolCallId = "call", serverId = 3L),
                    SessionMessage("assistant", "done", serverId = 4L),
                    SessionMessage("user", "", serverId = 5L),
                    SessionMessage("assistant", "other answer", serverId = 6L),
                )
            val tool = Part.Tool("call", "write_file", "completed", "", toolResult, 1L, false)
            val answerSix =
                ChatMsg(
                    role = "assistant",
                    parts = listOf(tool),
                    serverId = 6L,
                    nativeAdmissionId = "committed-6",
                ).withArtifactSource(owner, historyKey)
            val stampedTool = answerSix.parts.single() as Part.Tool
            assertNotNull(stampedTool.deliveryLookup(profile, physical, answerSix))
            var fetchCalls = 0
            val plan =
                reconciler.reconcileMessages(
                    profile = profile,
                    canonicalHistoryId = physical,
                    sessionTitle = "report",
                    messages = listOf(answerSix),
                    verify = {},
                    fetchPage = { _, _ ->
                        fetchCalls++
                        SessionMessagesOutcome.Success(turnOneAndBlankTurnTwo, false)
                    },
                    expand = { error("unexpected expand") },
                )
            assertEquals(1, fetchCalls)
            assertEquals(DeliveryResolutionPlan.Skipped, plan)
            val lookup = DeliveryLookup(profile, physical, 6L, "write_file", "call", expand = false, sourceOwner = owner)
            assertNull(confirmed.get(lookup))
            assertTrue(index.all().isEmpty())

            // Control: removing the blank non-steer user boundary lets row 3 be attributed to answer 6.
            val withoutBlankBoundary = turnOneAndBlankTurnTwo.filterNot { it.serverId == 5L }
            val controlPlan =
                reconciler.reconcileMessages(
                    profile = profile,
                    canonicalHistoryId = physical,
                    sessionTitle = "report",
                    messages = listOf(answerSix),
                    verify = {},
                    fetchPage = { _, _ -> SessionMessagesOutcome.Success(withoutBlankBoundary, false) },
                    expand = { error("unexpected expand") },
                )
            assertEquals(DeliveryResolutionPlan.Resolved(1), controlPlan)
            assertEquals(3L, confirmed.get(lookup)?.messageId)
        }

    @Test
    fun archivedDirectChatSurvivesColdStartAndUnarchivedDirectoryUnlocksWithoutAutoDispatch() {
        val archivedSession =
            state.trackSession("arch-1", "alpha").apply {
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            }
        val saved = sessionRowsForPersist(state.order, state.sessions).single()
        assertTrue(saved.archived)
        val decoded = requireNotNull(decodeSavedSession(encodeSavedSession(saved)))
        assertTrue(decoded.archived)
        assertFalse(decoded.legacyUnattachable)
        val startup =
            phoneResumeDestination(
                allowedBots = setOf("alpha"),
                initialBot = "alpha",
                editor = null,
                room = null,
                current = decoded.localSlot,
                sessions = listOf(decoded),
                directoryDenied = { false },
                physicalDenied = { false },
            )
        assertFalse(requireNotNull(startup).editable)

        val legacyJson =
            JSONObject()
                .put("sid", "old-gw")
                .put("botProfile", "alpha")
                .put("sourceChannel", "gateway")
                .put("viewOnly", true)
        val legacyDecoded = requireNotNull(decodeSavedSession(legacyJson))
        assertTrue(legacyDecoded.sourceUnverified)
        assertFalse(legacyDecoded.legacyUnattachable)
        val legacyStartup =
            phoneResumeDestination(
                allowedBots = setOf("alpha"),
                initialBot = "alpha",
                editor = null,
                room = null,
                current = legacyDecoded.localSlot,
                sessions = listOf(legacyDecoded),
                directoryDenied = { false },
                physicalDenied = { false },
            )
        assertFalse(requireNotNull(legacyStartup).editable)

        val archivedEntry =
            DirectorySession(
                profileSessionKey("alpha", "arch-1"),
                setOf(profileSessionKey("alpha", "arch-1")),
                "Archived",
                10L,
                false,
                archived = true,
                source = "gateway",
            )
        val router =
            DirectorySessionRouter(
                state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        // Before directory or archive lists load, persisted Archived / PendingSourceVerification stay locked.
        assertFalse(archivedSession.hasVerifiedWritableSource(SessionDirectory()))
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            requireNotNull(router.planWorkspaceOpen("arch-1", "alpha")).policy,
        )
        val legacyLocal =
            state.trackSession("old-gw", "alpha").apply {
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.PendingSourceVerification
            }
        assertFalse(legacyLocal.hasVerifiedWritableSource(SessionDirectory()))
        assertEquals(
            SessionWritePolicy.PendingSourceVerification,
            requireNotNull(router.planWorkspaceOpen("old-gw", "alpha")).policy,
        )
        assertFalse(archivedSession.hasVerifiedWritableSource(SessionDirectory(), archivedEntries = listOf(archivedEntry)))

        val unarchivedEntry = archivedEntry.copy(archived = false)
        state.directory = SessionDirectory(stored = listOf(unarchivedEntry))
        router.syncDirectoryWritePolicies(listOf(unarchivedEntry))
        assertEquals(SessionWritePolicy.Writable, archivedSession.writePolicy)
        assertFalse(archivedSession.queueIdleConfirmed)
        assertEquals(AttachmentState.Detached, archivedSession.attachmentState)
    }

    @Test
    fun rootAndExactStoredTipEditorsStayVisibleTogetherInSidebar() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val entry = DirectorySession(tip, setOf(root, tip), "Linear", 10L, false, lineageRootId = root, source = "desktop")
        state.directory = SessionDirectory(stored = listOf(entry))
        val old = state.trackSession("root", "alpha", exactSlotOnly = true).apply { input = "earlier" }
        val current =
            state.trackSession("tip", "alpha", exactSlotOnly = true).apply {
                storedSessionId = "tip"
                input = "latest"
            }
        state.currentKey = current.key
        val opened = mutableListOf<String>()
        val recent =
            sessionSidebarItems(
                state,
                onLocal = { opened += requireNotNull(state.sessions[it]?.sessionId) },
                onRemote = { opened += it.storedSessionId.rawSessionId() },
                includeCached = true,
            )
        for (visible in listOf(recent, mergeSidebarAllItems(recent, emptyList(), emptyList()))) {
            opened.clear()
            val drafts = visible.filter { it.hasLocalDraft }
            assertEquals(2, drafts.map { it.key }.distinct().size)
            drafts.forEach { it.onSelect() }
            assertEquals(listOf("root", "tip"), opened.sorted())
        }
        assertEquals("earlier", old.input)
        assertEquals("latest", current.input)
    }

    @Test
    fun idlessAlternatingHistoryPagesTerminateWithoutLooping() =
        runBlocking {
            val profile = "rose"
            val physical = "stored"
            val index = LibraryArtifactIndex(DeliveryPersistenceTest.Device(temp.newFolder()), "acct")
            index.verifiedProfiles(setOf(profile))
            val reconciler = SessionArtifactReconciler(index, ConfirmedDeliveries(index::sourceOwner), maxLookbackPages = 8)
            val pageA = listOf(SessionMessage("user", "alpha"))
            val pageB = listOf(SessionMessage("assistant", "beta"))
            var fetches = 0
            val plan =
                reconciler.reconcileMessages(
                    profile = profile,
                    canonicalHistoryId = physical,
                    sessionTitle = "loop",
                    messages =
                        listOf(
                            ChatMsg(
                                role = "assistant",
                                parts =
                                    listOf(
                                        Part.Tool(
                                            "c1",
                                            "write_file",
                                            "completed",
                                            "",
                                            """{"resolved_path":"/opt/data/a.md","verified":true}""",
                                            1L,
                                            false,
                                        ),
                                    ),
                                serverId = 9L,
                                nativeAdmissionId = "adm-9",
                            ).withArtifactSource(requireNotNull(index.sourceOwner(profile)), profileSessionKey(profile, physical)),
                        ),
                    verify = {},
                    fetchPage = { _, _ ->
                        fetches++
                        SessionMessagesOutcome.Success(if (fetches % 2 == 1) pageA else pageB, true)
                    },
                    expand = { error("unexpected expand") },
                )
            assertEquals(DeliveryResolutionPlan.Skipped, plan)
            assertEquals(3, fetches)
        }

    @Test
    fun overlappingServerIdWithConflictingContentOrWriteCallsRejectsHistory() =
        runBlocking {
            val profile = "rose"
            val physical = "stored"
            val historyKey = profileSessionKey(profile, physical)
            val toolResult =
                """{"resolved_path":"/opt/data/report.md","files_modified":["/opt/data/report.md"],"bytes_written":6,"verified":true}"""

            fun pendingAnswer(
                owner: String,
                serverId: Long,
            ) = ChatMsg(
                role = "assistant",
                parts = listOf(Part.Tool("call", "write_file", "completed", "", toolResult, 1L, false)),
                serverId = serverId,
                nativeAdmissionId = "committed-$serverId",
            ).withArtifactSource(owner, historyKey)

            fun lookupOf(
                owner: String,
                serverId: Long,
            ) = DeliveryLookup(profile, physical, serverId, "write_file", "call", expand = false, sourceOwner = owner)

            val requestRow =
                SessionMessage(
                    "assistant",
                    "",
                    serverId = 6L,
                    writeCalls = mapOf("call" to HistoryWriteProof.compute(6L, "report")),
                )
            val resultRow =
                SessionMessage("tool", toolResult, toolName = "write_file", toolCallId = "call", serverId = 7L)
            val pageOne =
                listOf(
                    SessionMessage("user", "make report", serverId = 5L),
                    requestRow,
                    resultRow,
                    SessionMessage("assistant", "done", serverId = 8L),
                )

            suspend fun runCase(
                title: String,
                pageTwo: List<SessionMessage>,
                pageTwoHasMore: Boolean,
            ): Triple<DeliveryResolutionPlan, Int, Triple<Long?, Long?, Int>> {
                val index = LibraryArtifactIndex(DeliveryPersistenceTest.Device(temp.newFolder()), "acct")
                index.verifiedProfiles(setOf(profile))
                val owner = requireNotNull(index.sourceOwner(profile))
                val confirmed = ConfirmedDeliveries(index::sourceOwner)
                val reconciler = SessionArtifactReconciler(index, confirmed)
                var fetches = 0
                val plan =
                    reconciler.reconcileMessages(
                        profile = profile,
                        canonicalHistoryId = physical,
                        sessionTitle = title,
                        messages = listOf(pendingAnswer(owner, 4L), pendingAnswer(owner, 8L)),
                        verify = {},
                        fetchPage = { _, _ ->
                            fetches++
                            if (fetches == 1) {
                                SessionMessagesOutcome.Success(pageOne, hasMore = true)
                            } else {
                                SessionMessagesOutcome.Success(pageTwo, hasMore = pageTwoHasMore)
                            }
                        },
                        expand = { error("unexpected expand") },
                    )
                val summary =
                    Triple(
                        confirmed.get(lookupOf(owner, 4L))?.messageId,
                        confirmed.get(lookupOf(owner, 8L))?.messageId,
                        index.all().size,
                    )
                return Triple(plan, fetches, summary)
            }

            val conflictContent = runCase("conflict-content", listOf(resultRow.copy(content = "changed")), false)
            assertEquals(DeliveryResolutionPlan.Skipped, conflictContent.first)
            assertEquals(2, conflictContent.second)
            assertEquals(Triple(null, null, 0), conflictContent.third)

            val tamperedRequest = requestRow.copy(writeCalls = mapOf("call" to HistoryWriteProof.compute(6L, "tampered")))
            val conflictWrites = runCase("conflict-writes", listOf(tamperedRequest), false)
            assertEquals(DeliveryResolutionPlan.Skipped, conflictWrites.first)
            assertEquals(2, conflictWrites.second)
            assertEquals(Triple(null, null, 0), conflictWrites.third)

            val control = runCase("identical-overlap", listOf(resultRow), true)
            assertEquals(DeliveryResolutionPlan.Resolved(1), control.first)
            assertEquals(2, control.second)
            assertEquals(Triple(null, 7L, 1), control.third)
        }

    @Test
    fun linkOnlyForkDoesNotInheritArchivedParentPolicyInWritePredicate() {
        val parentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val archivedParent =
            DirectorySession(parentKey, setOf(parentKey, childKey), "Parent", 15L, false, archived = true, source = "gateway")
        val childEntry =
            DirectorySession(childKey, setOf(parentKey, childKey), "Child", 12L, false, lineageRootId = parentKey, source = "gateway")
        val forkLink = SessionForkLink(parentKey, childKey, "Parent", "Child")
        val childSession = state.trackSession("child", "alpha").apply { sourceChannel = "gateway" }
        assertTrue(
            childSession.hasVerifiedWritableSource(
                SessionDirectory(stored = listOf(childEntry)),
                archivedEntries = listOf(archivedParent),
                forkLinks = listOf(forkLink),
            ),
        )
        assertFalse(
            childSession.hasVerifiedWritableSource(
                SessionDirectory(stored = listOf(childEntry)),
                archivedEntries = listOf(archivedParent),
                forkLinks = emptyList(),
            ),
        )
        assertFalse(childKey in archivedParent.normalizedForForks(setOf(childKey)).aliases)
        val childWaiting = mapOf(childKey to NativeSessionActivity.Waiting)
        assertNull(archivedParent.activityIn(childWaiting, setOf(childKey)))
        val inbox =
            privateInboxItems(
                sessions = emptyList(),
                directory = SessionDirectory(stored = listOf(archivedParent, childEntry), activities = childWaiting),
                isSessionDenied = { _, _ -> false },
                allowed = { true },
                forkLinks = listOf(forkLink),
            )
        val waitingTargets = inbox.mapNotNull { (it.target as? InboxTarget.Directory)?.entry?.storedSessionId }
        assertEquals(listOf(childKey), waitingTargets)
    }

    @Test
    fun decodeAndBindDraftRejectForeignUnmovedSlot() {
        val mismatched =
            JSONObject()
                .put("sid", "real")
                .put("ck", "a".repeat(32))
                .put("botProfile", "writer")
                .put("unmovedDraftSlot", "pending:${"b".repeat(32)}")
        assertNull(requireNotNull(decodeSavedSession(mismatched)).unmovedDraftSlot)
        val withoutSource =
            JSONObject()
                .put("sid", "real")
                .put("botProfile", "writer")
                .put("unmovedDraftSlot", "pending:${"c".repeat(32)}")
        assertNull(requireNotNull(decodeSavedSession(withoutSource)).unmovedDraftSlot)

        val storage = AccountStorageScope.registered("account-" + "e".repeat(43))
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val store = ComposerDraftStore(device, storage)
        val alphaSlot = localSessionSlot("alpha", "secret", false)
        store.write(alphaSlot, "alpha private draft")
        val writer =
            SessionState("s-writer").apply {
                botProfile = "writer"
                sessionId = "real"
                bindDraft(store, alphaSlot)
            }
        assertEquals("", writer.input)
        assertNull(writer.unmovedDraftSlot)
        assertEquals(localSessionSlot("writer", "real", false), writer.composerSlot)
        assertEquals(SessionIssue.DraftStore, writer.feedback.current?.issue)
        assertEquals("alpha private draft", store.read(alphaSlot))

        val legacyJson =
            JSONObject()
                .put("sid", "legacy")
                .put("unmovedDraftSlot", alphaSlot)
        assertNull(requireNotNull(decodeSavedSession(legacyJson)).unmovedDraftSlot)
        val legacy =
            SessionState("s-legacy").apply {
                sessionId = "legacy"
                bindDraft(store, alphaSlot)
            }
        assertEquals("", legacy.input)
        assertNull(legacy.unmovedDraftSlot)
        assertEquals(localSessionSlot(null, "legacy", false), legacy.composerSlot)
        assertEquals(SessionIssue.DraftStore, legacy.feedback.current?.issue)
        val legacyOwner = ChatState(store).apply { logged = true }
        try {
            val restored = legacyOwner.restoreSavedSession(SavedSession("legacy", botProfile = null, unmovedDraftSlot = alphaSlot))
            assertEquals("", restored.input)
            assertEquals(localSessionSlot(null, "legacy", false), restored.composerSlot)
            assertEquals("alpha private draft", store.read(alphaSlot))
        } finally {
            legacyOwner.dispose()
        }
    }

    @Test
    fun pendingDraftSlotSurvivesRunEndedAndRebootWithoutResurrectingCreateKey() {
        val storage = AccountStorageScope.registered("account-" + "f".repeat(43))
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val store = ComposerDraftStore(device, storage)
        val owner = ChatState(store).apply { logged = true }
        val photo = ComposerAttachment("img", "b.jpg", "image/jpeg", 77)
        val createKey = "a".repeat(32)
        try {
            val editor = owner.restoreSubmission(createKey, "writer")
            val originalSlot = editor.composerSlot
            assertTrue(editor.saveComposer(ComposerQueue(), "next edit", listOf(photo)))
            editor.useNativeAttachmentIdentity(NativeAttachment("real", "real", JSONObject()))
            device.failures = 1
            owner.useSessionDraft(editor)
            device.failures = 0
            applyRunEnded(editor, LiveTurn(), "completed", "", 10L)

            val saved = sessionRowsForPersist(owner.order, owner.sessions).single()
            assertTrue(saved.createKey.isNullOrBlank())
            assertFalse(encodeSavedSession(saved).has("ck"))
            assertEquals(originalSlot, saved.localSlot)
            assertEquals(createKey, saved.unmovedDraftSource)
            val prefs = storage.chatPreferences(device)
            val edit = prefs.edit().putString(KEY_CURRENT, saved.localSlot)
            writeSavedSessionIndex(edit, listOf(saved), readSavedSessionIndex(prefs))
            assertTrue(edit.commit())

            val cold = device.reboot()
            val row = readSavedSessionIndex(storage.chatPreferences(cold)).entries.single()
            assertNull(row.createKey)
            assertEquals(originalSlot, row.localSlot)
            assertEquals(createKey, row.unmovedDraftSource)

            val firstReopen = ChatState(ComposerDraftStore(cold, storage)).apply { logged = true }
            val coldTwo =
                try {
                    cold.failures = 1
                    val failedRetry = firstReopen.restoreSavedSession(row)
                    cold.failures = 0
                    assertEquals(originalSlot, failedRetry.unmovedDraftSlot)
                    assertEquals(createKey, failedRetry.unmovedDraftSource)
                    assertEquals("", failedRetry.lastCreateKey)
                    val retryRows = sessionRowsForPersist(firstReopen.order, firstReopen.sessions)
                    val retryPrefs = storage.chatPreferences(cold)
                    val retryEdit = retryPrefs.edit().putString(KEY_CURRENT, retryRows.single().localSlot)
                    writeSavedSessionIndex(retryEdit, retryRows, readSavedSessionIndex(retryPrefs))
                    assertTrue(retryEdit.commit())
                    cold.reboot()
                } finally {
                    firstReopen.dispose()
                }
            val rowTwo = readSavedSessionIndex(storage.chatPreferences(coldTwo)).entries.single()
            assertNull(rowTwo.createKey)
            assertEquals(originalSlot, rowTwo.localSlot)
            assertEquals(createKey, rowTwo.unmovedDraftSource)

            val reopened = ChatState(ComposerDraftStore(coldTwo, storage)).apply { logged = true }
            try {
                val restored = reopened.restoreSavedSession(rowTwo)
                assertNull(restored.unmovedDraftSlot)
                assertNull(restored.unmovedDraftSource)
                assertEquals("", restored.lastCreateKey)
                assertEquals(localSessionSlot("writer", "real", false), restored.composerSlot)
                assertEquals("next edit", restored.input)
                assertEquals(listOf(photo), restored.draftAttachments)
            } finally {
                reopened.dispose()
            }
        } finally {
            owner.dispose()
        }
    }

    @Test
    fun restoreSavedSessionSafelyMergesOrPreservesOccupiedDuplicateSidRows() {
        val storage = AccountStorageScope.registered("account-" + "g".repeat(43))
        val targetSlot = localSessionSlot("writer", "durable", false)
        val oldSlot = localSessionSlot("writer", "runtime", false)
        val followUp = QueuedPrompt("q-follow", "follow up")
        val targetRow = SavedSession("durable", botProfile = "writer", updatedAt = 200L)
        val oldRow = SavedSession("durable", botProfile = "writer", updatedAt = 100L, unmovedDraftSlot = oldSlot)

        fun seedDisk(): DeliveryPersistenceTest.Device {
            val device = DeliveryPersistenceTest.Device(temp.newFolder())
            val store = ComposerDraftStore(device, storage)
            assertTrue(store.save(targetSlot, ComposerQueue(), "second edit", emptyList()))
            assertTrue(store.save(oldSlot, ComposerQueue(listOf(followUp)), "first edit", emptyList()))
            val prefs = storage.chatPreferences(device)
            val edit = prefs.edit()
            writeSavedSessionIndex(edit, listOf(targetRow, oldRow), readSavedSessionIndex(prefs))
            assertTrue(edit.commit())
            return device
        }

        val okDevice = seedDisk()
        val okState = ChatState(ComposerDraftStore(okDevice, storage)).apply { logged = true }
        try {
            val entries = readSavedSessionIndex(storage.chatPreferences(okDevice)).entries.sortedByDescending { it.updatedAt }
            entries.forEach { okState.restoreSavedSession(it) }
            val merged = okState.sessions.values.single()
            assertEquals(targetSlot, merged.composerSlot)
            assertEquals("second edit", merged.input)
            assertTrue(merged.queue.entries.any { it.draftOnly && it.text == "first edit" })
            assertTrue(merged.queue.entries.any { !it.draftOnly && it.text == "follow up" })
        } finally {
            okState.dispose()
        }

        val failDevice = seedDisk()
        val failState = ChatState(ComposerDraftStore(failDevice, storage)).apply { logged = true }
        val nextBoot =
            try {
                val entries = readSavedSessionIndex(storage.chatPreferences(failDevice)).entries.sortedByDescending { it.updatedAt }
                failState.restoreSavedSession(entries[0])
                failDevice.failures = 1
                failState.restoreSavedSession(entries[1])
                failDevice.failures = 0
                assertEquals(2, failState.sessions.size)
                val persisted = sessionRowsForPersist(failState.order, failState.sessions)
                assertEquals(setOf(targetSlot, oldSlot), persisted.map { it.localSlot }.toSet())
                val prefs = storage.chatPreferences(failDevice)
                val edit = prefs.edit()
                writeSavedSessionIndex(edit, persisted, readSavedSessionIndex(prefs))
                assertTrue(edit.commit())
                failDevice.reboot()
            } finally {
                failState.dispose()
            }
        val retryState = ChatState(ComposerDraftStore(nextBoot, storage)).apply { logged = true }
        try {
            val entries = readSavedSessionIndex(storage.chatPreferences(nextBoot)).entries.sortedByDescending { it.updatedAt }
            entries.forEach { retryState.restoreSavedSession(it) }
            val merged = retryState.sessions.values.single()
            assertEquals(targetSlot, merged.composerSlot)
            assertEquals("second edit", merged.input)
            assertTrue(merged.queue.entries.any { it.draftOnly && it.text == "first edit" })
            assertTrue(merged.queue.entries.any { !it.draftOnly && it.text == "follow up" })
        } finally {
            retryState.dispose()
        }
    }

    @Test
    fun restorePreservesPendingTaskDuplicateRowAndRestoresCurrentSlotAcrossMerge() {
        val storage = AccountStorageScope.registered("account-" + "h".repeat(43))
        val targetSlot = localSessionSlot("writer", "durable", false)
        val oldSlot = localSessionSlot("writer", "runtime", false)
        val otherRow = SavedSession("other", botProfile = "writer", updatedAt = 300L)
        val targetRow = SavedSession("durable", botProfile = "writer", updatedAt = 200L)
        val followUp = QueuedPrompt("q-follow", "follow up")
        val mergeOldRow = SavedSession("durable", botProfile = "writer", updatedAt = 100L, unmovedDraftSlot = oldSlot)

        val mergeDevice = DeliveryPersistenceTest.Device(temp.newFolder())
        val mergeStore = ComposerDraftStore(mergeDevice, storage)
        assertTrue(mergeStore.save(targetSlot, ComposerQueue(), "second edit", emptyList()))
        assertTrue(mergeStore.save(oldSlot, ComposerQueue(listOf(followUp)), "first edit", emptyList()))
        val mergePrefs = storage.chatPreferences(mergeDevice)
        val mergeEdit = mergePrefs.edit()
        writeSavedSessionIndex(mergeEdit, listOf(otherRow, targetRow, mergeOldRow), readSavedSessionIndex(mergePrefs))
        assertTrue(mergeEdit.commit())

        val mergeState = ChatState(ComposerDraftStore(mergeDevice, storage)).apply { logged = true }
        try {
            val targets = ArrayList<Pair<SavedSession, SessionState>>()
            val restoredBySlot = LinkedHashMap<String, SessionState>()
            val entries = readSavedSessionIndex(storage.chatPreferences(mergeDevice)).entries.sortedByDescending { it.updatedAt }
            val pendingTaskGroups = pendingTaskRestoreGroups(entries)
            entries.forEach { item ->
                val s =
                    mergeState.restoreSavedSession(
                        item,
                        deferUnmovedMerge = Triple(item.botProfile, item.sid, item.localArchive) in pendingTaskGroups,
                    )
                restoredBySlot.putIfAbsent(item.localSlot, s)
                if (targets.any { it.second === s }) return@forEach
                targets.add(item to s)
            }
            assertEquals(2, targets.size)
            val merged = targets.single { it.first.sid == "durable" }.second
            assertSame(merged, resolveRestoredCurrentSession(targets, restoredBySlot, oldSlot))
        } finally {
            mergeState.dispose()
        }

        val ck = "c".repeat(32)
        val photo = ComposerAttachment("img", "p.jpg", "image/jpeg", 55)
        val pendingOldRow =
            SavedSession(
                "durable",
                botProfile = "writer",
                updatedAt = 100L,
                createKey = ck,
                pendingText = "in flight",
                nativePending = NativeCheckpoint(attachments = listOf(photo)),
                unmovedDraftSlot = oldSlot,
            )
        val taskDevice = DeliveryPersistenceTest.Device(temp.newFolder())
        val taskStore = ComposerDraftStore(taskDevice, storage)
        assertTrue(taskStore.save(targetSlot, ComposerQueue(), "second edit", emptyList()))
        assertTrue(taskStore.save(oldSlot, ComposerQueue(listOf(followUp)), "first edit", emptyList()))
        val taskPrefs = storage.chatPreferences(taskDevice)
        val taskEdit = taskPrefs.edit()
        writeSavedSessionIndex(taskEdit, listOf(targetRow, pendingOldRow), readSavedSessionIndex(taskPrefs))
        assertTrue(taskEdit.commit())

        val taskState = ChatState(ComposerDraftStore(taskDevice, storage)).apply { logged = true }
        try {
            val targets = ArrayList<Pair<SavedSession, SessionState>>()
            val restoredBySlot = LinkedHashMap<String, SessionState>()
            val entries = readSavedSessionIndex(storage.chatPreferences(taskDevice)).entries.sortedByDescending { it.updatedAt }
            val pendingTaskGroups = pendingTaskRestoreGroups(entries)
            entries.forEach { item ->
                val s =
                    taskState.restoreSavedSession(
                        item,
                        deferUnmovedMerge = Triple(item.botProfile, item.sid, item.localArchive) in pendingTaskGroups,
                    )
                restoredBySlot.putIfAbsent(item.localSlot, s)
                if (targets.any { it.second === s }) return@forEach
                targets.add(item to s)
            }
            assertEquals(2, targets.size)
            val targetSession = targets.single { it.second.composerSlot == targetSlot }.second
            val oldSession = targets.single { it.second.composerSlot == oldSlot }.second
            assertEquals("second edit", targetSession.input)
            assertEquals("first edit", oldSession.input)
            assertTrue(oldSession.queue.paused)
            assertSame(oldSession, resolveRestoredCurrentSession(targets, restoredBySlot, oldSlot))
            val pendingDraft = PendingDraft("in flight", createKey = ck, botProfile = "writer", native = true)
            assertTrue(draftAlreadySaved(pendingDraft, targets.map { it.first }))
        } finally {
            taskState.dispose()
        }

        // Reverse order: newer unmoved draft row must NOT claim targetSlot ahead of older row with unique checkpoint.
        val newerDraftRow = SavedSession("durable", botProfile = "writer", updatedAt = 400L, unmovedDraftSlot = oldSlot)
        val olderPendingTarget =
            SavedSession(
                "durable",
                botProfile = "writer",
                updatedAt = 200L,
                createKey = ck,
                pendingText = "in flight",
                nativePending = NativeCheckpoint(attachments = listOf(photo)),
            )
        val revDevice = DeliveryPersistenceTest.Device(temp.newFolder())
        val revStore = ComposerDraftStore(revDevice, storage)
        assertTrue(revStore.save(targetSlot, ComposerQueue(), "second edit", emptyList()))
        assertTrue(revStore.save(oldSlot, ComposerQueue(listOf(followUp)), "first edit", emptyList()))
        val revPrefs = storage.chatPreferences(revDevice)
        val revEdit = revPrefs.edit()
        writeSavedSessionIndex(revEdit, listOf(newerDraftRow, olderPendingTarget), readSavedSessionIndex(revPrefs))
        assertTrue(revEdit.commit())

        val revState = ChatState(ComposerDraftStore(revDevice, storage)).apply { logged = true }
        try {
            val targets = ArrayList<Pair<SavedSession, SessionState>>()
            val restoredBySlot = LinkedHashMap<String, SessionState>()
            val entries = readSavedSessionIndex(storage.chatPreferences(revDevice)).entries.sortedByDescending { it.updatedAt }
            val pendingTaskGroups = pendingTaskRestoreGroups(entries)
            entries.forEach { item ->
                val s =
                    revState.restoreSavedSession(
                        item,
                        deferUnmovedMerge = Triple(item.botProfile, item.sid, item.localArchive) in pendingTaskGroups,
                    )
                restoredBySlot.putIfAbsent(item.localSlot, s)
                if (targets.any { it.second === s }) return@forEach
                s.lastCreateKey = item.createKey.orEmpty()
                s.pendingText = item.pendingText.orEmpty()
                s.nativePending = item.nativePending
                targets.add(item to s)
            }
            assertEquals(2, targets.size)
            val oldSession = targets.single { it.second.composerSlot == oldSlot }.second
            val targetSession = targets.single { it.second.composerSlot == targetSlot }.second
            assertEquals("first edit", oldSession.input)
            assertTrue(oldSession.queue.paused)
            assertEquals("second edit", targetSession.input)
            assertEquals(ck, targetSession.lastCreateKey)
            assertEquals("in flight", targetSession.pendingText)
            assertEquals(listOf(photo), targetSession.nativePending?.attachments)
            assertSame(oldSession, resolveRestoredCurrentSession(targets, restoredBySlot, oldSlot))
            assertSame(targetSession, resolveRestoredCurrentSession(targets, restoredBySlot, targetSlot))
        } finally {
            revState.dispose()
        }
    }
}
