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
import org.junit.Assert.assertNotSame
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

    @Test fun mixedRestoreKeepsTwoDraftsRegardlessOfWhichSlotWasUsedMoreRecently() {
        for (holdOriginal in listOf(false, true)) {
            for (pendingFirst in listOf(false, true)) {
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val store = ComposerDraftStore(prefs)
                val original =
                    SavedSession(
                        sid = "same",
                        updatedAt = if (pendingFirst) 10L else 20L,
                        botProfile = "alpha",
                        sourceChannel = "gateway",
                        forkQuarantined = holdOriginal,
                    )
                val unmoved =
                    original.copy(
                        updatedAt = if (pendingFirst) 20L else 10L,
                        unmovedDraftSlot = "pending:held",
                        unmovedDraftSource = "held",
                        forkQuarantined = !holdOriginal,
                    )
                assertTrue(store.save(original.localSlot, ComposerQueue(), "original draft"))
                assertTrue(store.save(unmoved.localSlot, ComposerQueue(), "unmoved draft"))
                val editor = prefs.edit()
                writeSavedSessionIndex(editor, listOf(original, unmoved), readSavedSessionIndex(prefs))
                assertTrue(editor.commit())

                val rows = readSavedSessionIndex(prefs).entries.sortedByDescending { it.updatedAt }
                assertEquals(2, rows.size)
                assertFalse(rows.any { it.hasPendingTaskState })
                assertEquals(if (pendingFirst) unmoved else original, rows.first())
                val defer = pendingTaskRestoreGroups(rows)
                val reopened = ChatState(ComposerDraftStore(prefs))
                try {
                    val restored =
                        rows.associate { row ->
                            val group = Triple(row.botProfile, row.sid, row.localArchive)
                            row.localSlot to reopened.restoreSavedSession(row, deferUnmovedMerge = group in defer)
                        }
                    val first = restored.getValue(original.localSlot)
                    val second = restored.getValue(unmoved.localSlot)
                    assertNotSame(first, second)
                    assertEquals(original.localSlot, first.composerSlot)
                    assertEquals(unmoved.localSlot, second.composerSlot)
                    assertEquals(holdOriginal, first.forkQuarantined)
                    assertEquals(!holdOriginal, second.forkQuarantined)
                    assertEquals("original draft", first.input)
                    assertEquals("unmoved draft", second.input)
                    assertTrue(first.queue.entries.isEmpty() && second.queue.entries.isEmpty())
                } finally {
                    reopened.dispose()
                }
            }
        }
    }

    @Test fun quarantinedEditorSurvivesRestartWithoutTheDeletedForkOrItsLink() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val profile = "alpha"
        val photo = ComposerAttachment("img", "p.jpg", "image/jpeg", 55)
        val queued = QueuedPrompt("held", "keep this queued")
        val first = ChatState(ComposerDraftStore(prefs))
        try {
            val mixed = first.trackSession("parent", profile, exactSlotOnly = true)
            mixed.sourceChannel = "gateway"
            mixed.storedSessionId = "child"
            assertTrue(mixed.saveComposer(ComposerQueue(listOf(queued), paused = true), "mixed only", listOf(photo)))
            mixed.forkQuarantined = true
            mixed.clearUnavailableHistory()
            mixed.writePolicy = SessionWritePolicy.PendingSourceVerification
            first.trackSession("other", profile, exactSlotOnly = true).apply {
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.PendingSourceVerification
            }
            val editor = prefs.edit()
            writeSavedSessionIndex(editor, sessionRowsForPersist(first.order, first.sessions), readSavedSessionIndex(prefs))
            assertTrue(editor.commit())
        } finally {
            first.dispose()
        }

        val reopened = ChatState(ComposerDraftStore(prefs))
        try {
            val rows = readSavedSessionIndex(prefs).entries.associateBy { it.sid }
            assertEquals(setOf("parent", "other"), rows.keys)

            fun restore(id: String): SessionState {
                val item = rows.getValue(id)
                return reopened.restoreSavedSession(item).apply {
                    storedSessionId = item.historySid
                    sourceChannel = item.sourceChannel
                    if (item.sourceUnverified) writePolicy = SessionWritePolicy.PendingSourceVerification
                }
            }

            fun direct(id: String): DirectorySession {
                val key = profileSessionKey(profile, id)
                return DirectorySession(key, setOf(key), id, 1L, false, source = "gateway")
            }
            val parent = direct("parent")
            val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(parent, direct("other"))))
            val mixed = restore("parent")
            val clean = restore("other")
            assertEquals("mixed only", mixed.input)
            assertEquals(listOf(photo), mixed.draftAttachments)
            assertEquals(listOf(queued.id), mixed.queue.entries.map { it.id })
            assertTrue(mixed.queue.paused)
            assertTrue(index.crossesForkBoundary(mixed))
            assertNull(index.findLocalSession(parent, listOf(mixed)))
            assertEquals(SessionWritePolicy.PendingSourceVerification, resolveSessionWritePolicy(mixed, index, emptyMap()))
            assertFalse(index.crossesForkBoundary(clean))
            assertEquals(SessionWritePolicy.Writable, resolveSessionWritePolicy(clean, index, emptyMap()))
        } finally {
            reopened.dispose()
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

            val conflictToolFailed = runCase("conflict-tool-failed", listOf(resultRow.copy(toolFailed = true)), false)
            assertEquals(DeliveryResolutionPlan.Skipped, conflictToolFailed.first)
            assertEquals(2, conflictToolFailed.second)
            assertEquals(Triple(null, null, 0), conflictToolFailed.third)

            val conflictTruncated = runCase("conflict-truncated", listOf(resultRow.copy(truncated = true)), false)
            assertEquals(DeliveryResolutionPlan.Skipped, conflictTruncated.first)
            assertEquals(2, conflictTruncated.second)
            assertEquals(Triple(null, null, 0), conflictTruncated.third)

            val conflictDisplayKind = runCase("conflict-display-kind", listOf(pageOne.first().copy(displayKind = "steer")), false)
            assertEquals(DeliveryResolutionPlan.Skipped, conflictDisplayKind.first)
            assertEquals(2, conflictDisplayKind.second)
            assertEquals(Triple(null, null, 0), conflictDisplayKind.third)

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
                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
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
            val pendingDraft =
                PendingDraft("in flight", createKey = ck, botProfile = "writer", native = true, attachments = listOf(photo))
            assertTrue(draftAlreadySaved(pendingDraft, targets.map { it.first }))
            assertFalse(draftAlreadySaved(pendingDraft.copy(attachments = emptyList()), targets.map { it.first }))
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

    @Test(timeout = 20_000L)
    fun refreshSessionControlsAcceptsRealV111ThirtyNineKeySessionInfoWithoutSessionIdKeys() =
        runBlocking {
            val methods = Collections.synchronizedList(mutableListOf<String>())
            val openSockets = Collections.synchronizedList(mutableListOf<WebSocket>())
            val v111Info =
                JSONObject()
                    .put("api_mode", "chat_completions")
                    .put("approval_mode", "off")
                    .put("archived", false)
                    .put("branch", "")
                    .put("context_length", 131072)
                    .put("credential_hint", "")
                    .put("cwd", "/tmp")
                    .put("desktop_protocol", 1)
                    .put("enabled_toolsets", JSONArray().put("cli"))
                    .put("fast", false)
                    .put("last_active_at", 1766759469)
                    .put("launch_request", JSONObject())
                    .put("lazy", false)
                    .put("mcp_servers", JSONArray())
                    .put("model", "deepseek-v4.1-flash:1214")
                    .put("profile_id", "default")
                    .put("profile_name", "default")
                    .put("project", JSONObject.NULL)
                    .put("provider", "ollama-cloud")
                    .put("reasoning_effort", "high")
                    .put("reasoning_effort_wire", "high")
                    .put("release_date", "2026-12-26")
                    .put("service_tier", "default")
                    .put("skills", JSONArray())
                    .put("source", "local")
                    .put("started_at", 1766759400)
                    .put("system_prompt", "")
                    .put("terminal_backend", "local")
                    .put("title", "v1.1.1 live shape")
                    .put("tool_availability", JSONObject())
                    .put("tool_availability_warnings", JSONArray())
                    .put("tool_count", 0)
                    .put("tools", JSONArray())
                    .put("unknown_toolsets", JSONArray())
                    .put("update_behind", 0)
                    .put("update_command", "")
                    .put("usage", JSONObject())
                    .put("version", "1.1.1")
                    .put("yolo", false)
            assertEquals(39, v111Info.length())
            assertFalse(v111Info.has("session_id"))
            assertFalse(v111Info.has("stored_session_id"))
            assertFalse(v111Info.has("running"))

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
                                                    "session.info" -> v111Info
                                                    "model.options" ->
                                                        JSONObject()
                                                            .put("model", "deepseek-v4.1-flash:1214")
                                                            .put("provider", "ollama-cloud")
                                                            .put(
                                                                "providers",
                                                                JSONArray().put(
                                                                    JSONObject()
                                                                        .put("slug", "ollama-cloud")
                                                                        .put("authenticated", true)
                                                                        .put(
                                                                            "models",
                                                                            JSONArray().put("deepseek-v4.1-flash:1214"),
                                                                        ),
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
                val session = state.trackSession("live-111", "default", fromNativeCreate = true)
                sprint.refreshSessionControls(
                    session = session,
                    profile = "default",
                    fallbackProvider = "",
                    fallbackModel = "",
                    aliases = emptySet(),
                    authorizedProfiles = setOf("default"),
                    visibleSessionIds = setOf("live-111"),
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
                assertEquals("ollama-cloud", params.provider)
                assertEquals("deepseek-v4.1-flash:1214", params.model)
                assertEquals("high", params.reasoningEffort)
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
    fun sessionIdentityIndexArchivedEntryWinsInBothOrderings() {
        val key = profileSessionKey("alpha", "dual")
        val activeEntry = DirectorySession(key, setOf(key), "Dual", 10L, false, archived = false, source = "gateway")
        val archivedEntry = DirectorySession(key, setOf(key), "Dual", 10L, false, archived = true, source = "gateway")
        val local = state.trackSession("dual", "alpha").apply { sourceChannel = "gateway" }

        val activeFirst =
            SessionIdentityIndex.from(
                directory = SessionDirectory(stored = listOf(activeEntry)),
                archived = listOf(archivedEntry),
            )
        assertEquals(true, activeFirst.findDirectoryEntry(local)?.archived)
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            resolveSessionWritePolicy(local, activeFirst, emptyMap()),
        )

        val archivedFirst =
            SessionIdentityIndex.from(
                directory = SessionDirectory(stored = listOf(archivedEntry)),
                archived = listOf(activeEntry),
            )
        assertEquals(true, archivedFirst.findDirectoryEntry(local)?.archived)
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            resolveSessionWritePolicy(local, archivedFirst, emptyMap()),
        )
    }

    @Test
    fun serverReportedForkActivityNeverTriggersAttachLiveStreamOnParent() {
        val parentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val parentEntry =
            DirectorySession(parentKey, setOf(parentKey, childKey), "Parent", 10L, false, source = "gateway")
        val childEntry =
            DirectorySession(
                childKey,
                setOf(childKey),
                "Child",
                12L,
                false,
                branchedFrom = "parent",
                source = "gateway",
            )
        state.logged = true
        state.directory =
            SessionDirectory(
                stored = listOf(parentEntry, childEntry),
                activities = mapOf(childKey to NativeSessionActivity.Waiting),
            )
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val dirPlan = router.planDirectoryOpen(parentEntry)
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, dirPlan.action)
        val wsPlan = requireNotNull(router.planWorkspaceOpen("parent", "alpha"))
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, wsPlan.action)
    }

    @Test
    fun archivedForkLeavesParentWritableWhileConflictingLinearLineageFailsClosed() {
        val parentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val activeParent =
            DirectorySession(parentKey, setOf(parentKey, childKey), "Parent", 20L, false, source = "gateway")
        // Active copy holds branchedFrom evidence; stale archived copy only carries lineageRootId.
        val activeChild =
            DirectorySession(
                childKey,
                setOf(childKey),
                "Child",
                10L,
                false,
                archived = false,
                branchedFrom = "parent",
                lineageRootId = parentKey,
                source = "gateway",
            )
        val staleArchivedChild =
            DirectorySession(
                childKey,
                setOf(childKey),
                "Child",
                10L,
                false,
                archived = true,
                lineageRootId = parentKey,
                source = "gateway",
            )
        val forkIndex =
            SessionIdentityIndex.from(
                directory = SessionDirectory(stored = listOf(activeParent, activeChild)),
                archived = listOf(staleArchivedChild),
            )
        val childLocal = state.trackSession("child", "alpha").apply { sourceChannel = "gateway" }
        val parentLocal = state.trackSession("parent", "alpha").apply { sourceChannel = "gateway" }
        assertFalse(forkIndex.isArchivedKey(parentKey))
        assertTrue(forkIndex.isArchivedKey(childKey))
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            resolveSessionWritePolicy(childLocal, forkIndex, emptyMap()),
        )
        assertEquals(
            SessionWritePolicy.Writable,
            resolveSessionWritePolicy(parentLocal, forkIndex, emptyMap()),
        )

        // Non-fork linear compression lineage: upstream v1.1.1 set_archived applies across the lineage;
        // conflicting archive cache fails closed until authoritative refresh.
        val rootKey = profileSessionKey("alpha", "root")
        val tipKey = profileSessionKey("alpha", "tip")
        val newerRoot = DirectorySession(rootKey, setOf(rootKey, tipKey), "Root", 20L, false, source = "gateway")
        val olderArchivedTip =
            DirectorySession(tipKey, setOf(tipKey), "Tip", 10L, false, archived = true, lineageRootId = rootKey, source = "gateway")
        val lineageIndex =
            SessionIdentityIndex.from(
                directory = SessionDirectory(stored = listOf(newerRoot)),
                archived = listOf(olderArchivedTip),
            )
        val tipLocal = state.trackSession("tip", "alpha").apply { sourceChannel = "gateway" }
        val rootLocal = state.trackSession("root", "alpha").apply { sourceChannel = "gateway" }
        // Canonical archive state covers both segments even if the active root is newer.
        assertTrue(lineageIndex.isArchivedKey(rootKey))
        assertTrue(lineageIndex.isArchivedKey(tipKey))
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            resolveSessionWritePolicy(tipLocal, lineageIndex, emptyMap()),
        )
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            resolveSessionWritePolicy(rootLocal, lineageIndex, emptyMap()),
        )
        val refreshedIndex = SessionIdentityIndex.from(directory = SessionDirectory(stored = listOf(newerRoot)))
        assertFalse(refreshedIndex.isArchivedKey(rootKey))
        assertFalse(refreshedIndex.isArchivedKey(tipKey))
        assertEquals(SessionWritePolicy.Writable, resolveSessionWritePolicy(rootLocal, refreshedIndex, emptyMap()))
        assertEquals(SessionWritePolicy.Writable, resolveSessionWritePolicy(tipLocal, refreshedIndex, emptyMap()))
    }

    @Test
    fun archivedMergePreservesActiveAliasesAndConfirmedRealSidStaysReadOnly() {
        val rootKey = profileSessionKey("alpha", "root")
        val tipKey = profileSessionKey("alpha", "tip")
        val activeRoot =
            DirectorySession(
                rootKey,
                setOf(rootKey, tipKey),
                "Root",
                20L,
                false,
                archived = false,
                deletionLineage = setOf(rootKey, tipKey),
                source = "gateway",
            )
        val staleArchivedRoot =
            DirectorySession(
                rootKey,
                setOf(rootKey),
                "",
                10L,
                false,
                archived = true,
                source = "gateway",
            )
        val tipLocal = state.trackSession("tip", "alpha").apply { sourceChannel = "gateway" }
        for ((activeList, archivedList) in listOf(
            listOf(activeRoot) to listOf(staleArchivedRoot),
            listOf(staleArchivedRoot) to listOf(activeRoot),
        )) {
            val index = SessionIdentityIndex.from(SessionDirectory(stored = activeList), archived = archivedList)
            val merged = requireNotNull(index.findDirectoryEntry(tipLocal))
            assertTrue(index.isArchivedKey(rootKey))
            assertTrue(index.isArchivedKey(tipKey))
            assertEquals(true, merged.archived)
            assertEquals(setOf(rootKey, tipKey), merged.deletionLineage)
            assertEquals(
                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
                resolveSessionWritePolicy(tipLocal, index, emptyMap()),
            )
        }

        // Ambiguous sessionId (canonicalKey == null) still stays archived via confirmedRealSid.
        val archKey = profileSessionKey("alpha", "arch-confirmed")
        val sharedAlias = profileSessionKey("alpha", "shared")
        val ownerA = DirectorySession(profileSessionKey("alpha", "a"), setOf(sharedAlias), "A", 10L, false, source = "gateway")
        val ownerB = DirectorySession(profileSessionKey("alpha", "b"), setOf(sharedAlias), "B", 11L, false, source = "gateway")
        val archEntry = DirectorySession(archKey, setOf(archKey), "Arch", 9L, false, archived = true, source = "gateway")
        val ambigIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOf(ownerA, ownerB)), archived = listOf(archEntry))
        val ambigLocal =
            state.trackSession("shared", "alpha").apply {
                sourceChannel = "gateway"
                confirmedRealSid = "arch-confirmed"
            }
        assertEquals(true, ambigIndex.isArchived(ambigLocal))
        assertEquals(
            SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
            resolveSessionWritePolicy(ambigLocal, ambigIndex, emptyMap()),
        )
    }

    @Test
    fun planWorkspaceOpenDoesNotUnlockArchivedRoutineOrLeakStoredForkActivity() {
        val routineKey = profileSessionKey("alpha", "routine-1")
        val archivedRoutine =
            DirectorySession(routineKey, setOf(routineKey), "Daily", 10L, false, archived = true, source = "cron")
        val routineSnap =
            RoutinesInboxSnapshot(
                supported = true,
                items =
                    listOf(
                        RoutinesInboxItem(
                            sessionId = "routine-1",
                            profile = "alpha",
                            jobId = "r1",
                            jobName = "Daily",
                            deliveredAtEpochSec = 10L,
                            preview = "",
                            unread = false,
                            running = false,
                        ),
                    ),
            )
        val routineRouter =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { listOf(archivedRoutine) },
                forkLinks = { emptyList() },
                routinesSnapshots = { mapOf("alpha" to routineSnap) },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        state.logged = true
        val routinePlan =
            requireNotNull(
                routineRouter.planWorkspaceOpen("routine-1", "alpha", allowRoutineContinuation = true, archived = false),
            )
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), routinePlan.policy)
        assertEquals(false, routinePlan.session.routineContinuationUnlocked)

        // Legacy local parent with storedSessionId pointing to a server-reported fork child must not inherit Waiting activity.
        val parentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val childEntry =
            DirectorySession(childKey, setOf(childKey), "Child", 12L, false, branchedFrom = "parent", source = "gateway")
        state.directory =
            SessionDirectory(
                stored = listOf(childEntry),
                activities = mapOf(childKey to NativeSessionActivity.Waiting),
            )
        state.trackSession("parent", "alpha").apply {
            storedSessionId = "child"
            sourceChannel = "gateway"
        }
        val forkRouter =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val parentPlan = requireNotNull(forkRouter.planWorkspaceOpen("parent", "alpha"))
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, parentPlan.action)
    }

    @Test
    fun sessionActivitySuppressesCrossForkStoredFallbackAndCollectUnavailableCoversArchivedEntries() {
        val parentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val childAlias = profileSessionKey("alpha", "child-alias")
        val childEntry =
            DirectorySession(childKey, setOf(childKey), "Child", 12L, false, branchedFrom = "parent", source = "gateway")
        val activities =
            mapOf(
                parentKey to NativeSessionActivity.Waiting,
                childKey to NativeSessionActivity.Working,
            )
        val index =
            SessionIdentityIndex.from(
                directory = SessionDirectory(stored = listOf(childEntry), activities = activities),
            )
        val mixedParent =
            state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                storedSessionId = "child"
            }
        val mixedChild =
            state.trackSession("child", "alpha", exactSlotOnly = true).apply {
                storedSessionId = "parent"
            }
        // Only each side's own exact sessionId activity is allowed; cross-fork storedSessionId is suppressed.
        assertEquals(NativeSessionActivity.Waiting, index.sessionActivity(mixedParent, activities))
        assertEquals(NativeSessionActivity.Working, index.sessionActivity(mixedChild, activities))
        assertNull(index.sessionActivity(mixedParent, mapOf(childKey to NativeSessionActivity.Working)))
        assertNull(index.sessionActivity(mixedChild, mapOf(parentKey to NativeSessionActivity.Waiting)))

        // Non-fork linear compression keeps storedSessionId fallback.
        val linRoot = profileSessionKey("alpha", "lin-root")
        val linTip = profileSessionKey("alpha", "lin-tip")
        val linEntry = DirectorySession(linRoot, setOf(linRoot, linTip), "Lin", 5L, false, source = "gateway")
        val linIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOf(linEntry)))
        val linLocal =
            state.trackSession("lin-root", "alpha", exactSlotOnly = true).apply {
                storedSessionId = "lin-tip"
            }
        assertEquals(
            NativeSessionActivity.Working,
            linIndex.sessionActivity(linLocal, mapOf(linTip to NativeSessionActivity.Working)),
        )

        // collectUnavailableSessionKeys covers archived single fork rows and archived non-fork linear aliases.
        val archFork =
            DirectorySession(
                sessionId = childAlias,
                aliases = setOf(childAlias, childKey, parentKey),
                title = "ArchFork",
                startedAt = 8L,
                running = false,
                storedSessionId = childKey,
                archived = true,
                branchedFrom = "parent",
                source = "gateway",
            )
        val archLinear =
            DirectorySession(
                sessionId = linRoot,
                aliases = setOf(linRoot, linTip),
                title = "ArchLin",
                startedAt = 6L,
                running = false,
                archived = true,
                source = "gateway",
            )
        val forkKeys = sessionForkChildKeys(sequenceOf(archFork), emptyList())
        val archForkLocal =
            state.trackSession("child-alias", "alpha", exactSlotOnly = true).apply {
                storedSessionId = "child"
            }
        assertEquals(
            setOf(childKey, childAlias),
            collectUnavailableSessionKeys(
                listOf(archForkLocal),
                SessionDirectory(),
                childKey,
                forkKeys,
                archivedEntries = listOf(archFork),
            ),
        )
        assertEquals(
            setOf(linRoot, linTip),
            collectUnavailableSessionKeys(
                emptyList(),
                SessionDirectory(),
                linTip,
                forkKeys,
                archivedEntries = listOf(archLinear),
            ),
        )
    }

    @Test fun mixedForkWithArchivedSideReturnsPendingSourceVerification() {
        val state = ChatState()
        try {
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "child")
            val parent =
                DirectorySession(
                    sessionId = parentKey,
                    aliases = setOf(parentKey, childKey),
                    title = "Parent",
                    startedAt = 10L,
                    running = false,
                    storedSessionId = parentKey,
                    archived = false,
                    source = "gateway",
                )
            val child =
                DirectorySession(
                    sessionId = childKey,
                    aliases = setOf(childKey),
                    title = "Child",
                    startedAt = 12L,
                    running = false,
                    storedSessionId = childKey,
                    archived = true,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            val mixed =
                state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "child"
                    sourceChannel = "gateway"
                }
            val archivedOnlyChild =
                state.trackSession("child", "alpha", exactSlotOnly = true).apply {
                    sourceChannel = "gateway"
                }
            val archivedOnlyParent =
                SessionState("only-parent").apply {
                    botProfile = "alpha"
                    sessionId = "parent"
                    sourceChannel = "gateway"
                }
            val indexChildArchived =
                SessionIdentityIndex.from(SessionDirectory(stored = listOf(parent)), archived = listOf(child))
            assertEquals(
                SessionWritePolicy.PendingSourceVerification,
                resolveSessionWritePolicy(mixed, indexChildArchived, emptyMap()),
            )
            assertFalse(resolveSessionWritePolicy(mixed, indexChildArchived, emptyMap()).canWrite)
            assertEquals(
                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
                resolveSessionWritePolicy(archivedOnlyChild, indexChildArchived, emptyMap()),
            )

            val indexParentArchived =
                SessionIdentityIndex.from(
                    SessionDirectory(stored = listOf(child.copy(archived = false))),
                    archived = listOf(parent.copy(archived = true)),
                )
            assertEquals(
                SessionWritePolicy.PendingSourceVerification,
                resolveSessionWritePolicy(mixed, indexParentArchived, emptyMap()),
            )
            assertEquals(
                SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived),
                resolveSessionWritePolicy(archivedOnlyParent, indexParentArchived, emptyMap()),
            )
        } finally {
            state.dispose()
        }
    }

    @Test fun taskAccessMaySubmitHonorsArchivedEntriesAndActiveForks() =
        runBlocking {
            val profile = "alpha"
            val state = ChatState().apply { logged = true }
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
                val parentKey = profileSessionKey(profile, "parent")
                val childKey = profileSessionKey(profile, "child")
                val archivedParent =
                    DirectorySession(
                        sessionId = parentKey,
                        aliases = setOf(parentKey, childKey),
                        title = "ArchivedParent",
                        startedAt = 5L,
                        running = false,
                        storedSessionId = parentKey,
                        archived = true,
                        source = "gateway",
                    )
                val activeFork =
                    DirectorySession(
                        sessionId = childKey,
                        aliases = setOf(childKey),
                        title = "ActiveFork",
                        startedAt = 10L,
                        running = false,
                        storedSessionId = childKey,
                        archived = false,
                        branchedFrom = "parent",
                        source = "gateway",
                    )
                state.directory = SessionDirectory(stored = listOf(activeFork))
                sprint.archivedEntries[profile] = listOf(archivedParent)
                val parentSession = state.trackSession("parent", profile, exactSlotOnly = true)
                val forkSession = state.trackSession("child", profile, exactSlotOnly = true)
                val parentTarget = requireNotNull(access.locate(parentSession))
                val forkTarget = requireNotNull(access.locate(forkSession))
                assertFalse(access.maySubmit(parentTarget))
                assertTrue(access.maySubmit(forkTarget))
            } finally {
                state.appScope.cancel()
                profiles.close()
                api.deactivate()
                client.dispatcher.executorService.shutdown()
            }
        }

    @Test fun planWorkspaceOpenKeepsMixedForkPendingEvenWhenArchived() {
        val state = ChatState().apply { logged = true }
        try {
            val profile = "alpha"
            val parentKey = profileSessionKey(profile, "parent")
            val childKey = profileSessionKey(profile, "child")
            val parent =
                DirectorySession(
                    sessionId = parentKey,
                    aliases = setOf(parentKey, childKey),
                    title = "Parent",
                    startedAt = 10L,
                    running = false,
                    storedSessionId = parentKey,
                    archived = false,
                    source = "gateway",
                )
            val child =
                DirectorySession(
                    sessionId = childKey,
                    aliases = setOf(childKey),
                    title = "Child",
                    startedAt = 12L,
                    running = false,
                    storedSessionId = childKey,
                    archived = true,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            val mixed =
                state.trackSession("parent", profile, exactSlotOnly = true).apply {
                    storedSessionId = "child"
                    sourceChannel = "gateway"
                }
            val cleanArchived =
                state.trackSession("solo", profile, exactSlotOnly = true).apply {
                    sourceChannel = "gateway"
                }
            val solo =
                DirectorySession(
                    sessionId = profileSessionKey(profile, "solo"),
                    aliases = setOf(profileSessionKey(profile, "solo")),
                    title = "Solo",
                    startedAt = 8L,
                    running = false,
                    storedSessionId = profileSessionKey(profile, "solo"),
                    archived = true,
                    source = "gateway",
                )
            state.directory = SessionDirectory(stored = listOf(parent))
            val router =
                DirectorySessionRouter(
                    state = state,
                    archivedEntries = { listOf(child, solo) },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { true },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { _, _ -> false },
                )
            val mixedPlan = requireNotNull(router.planWorkspaceOpen("parent", profile, archived = true))
            assertSame(mixed, mixedPlan.session)
            assertEquals(SessionWritePolicy.PendingSourceVerification, mixedPlan.policy)
            assertFalse(mixedPlan.policy.canWrite)

            val soloPlan = requireNotNull(router.planWorkspaceOpen("solo", profile, archived = true))
            assertSame(cleanArchived, soloPlan.session)
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), soloPlan.policy)
        } finally {
            state.dispose()
        }
    }

    @Test fun linkOnlyForkNormalizesLineageAndDoesNotInheritParentPendingApproval() {
        val state = ChatState()
        try {
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "link-child")
            val parentEntry =
                DirectorySession(
                    sessionId = parentKey,
                    aliases = setOf(parentKey, childKey),
                    title = "Parent",
                    startedAt = 10L,
                    running = false,
                    storedSessionId = parentKey,
                    lineageRootId = parentKey,
                    source = "gateway",
                )
            val childEntry =
                DirectorySession(
                    sessionId = childKey,
                    aliases = setOf(childKey, parentKey),
                    title = "LinkChild",
                    startedAt = 12L,
                    running = false,
                    storedSessionId = childKey,
                    lineageRootId = parentKey,
                    source = "gateway",
                )
            state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
            val link = SessionForkLink(parentKey, childKey, "Parent", "LinkChild")
            val rows = sessionSidebarItems(state, onLocal = {}, onRemote = {}, forkLinks = listOf(link))
            val forkRow = rows.single { it.directoryEntry?.storedSessionId == childKey }
            assertTrue(forkRow.isFork)
            assertEquals(childKey, forkRow.directoryEntry?.lineageRootId)
            assertFalse(forkRow.matchesPendingApproval(setOf(parentKey)))
            assertTrue(forkRow.matchesPendingApproval(setOf(childKey)))

            val unnormalizedRow = SidebarRow("session:$childKey", "LinkChild", null)
            val unnormalizedFork =
                SessionSidebarItem(
                    key = "session:$childKey",
                    title = "LinkChild",
                    status = null,
                    selected = false,
                    lastActiveAt = 12L,
                    onSelect = {},
                    directoryEntry = childEntry,
                    sessionIds = setOf(childKey),
                    isFork = false,
                )
            val parentItem =
                SessionSidebarItem(
                    key = "session:$parentKey",
                    title = "Parent",
                    status = null,
                    selected = false,
                    lastActiveAt = 10L,
                    onSelect = {},
                    directoryEntry = parentEntry,
                    sessionIds = setOf(parentKey),
                )
            assertTrue(
                resolveSidebarRowDisplayStatus(unnormalizedRow, unnormalizedFork, setOf(parentKey), setOf(childKey)) !=
                    SessionDisplayStatus.NeedsConfirmation.label,
            )
            assertEquals(
                SessionDisplayStatus.NeedsConfirmation.label,
                resolveSidebarRowDisplayStatus(unnormalizedRow, parentItem, setOf(parentKey), setOf(childKey)),
            )
            assertEquals(
                SessionDisplayStatus.NeedsConfirmation.label,
                resolveSidebarRowDisplayStatus(unnormalizedRow, unnormalizedFork, setOf(childKey), setOf(childKey)),
            )

            val missingForkRow =
                listOf(ShelvedSession("saved:$childKey", "LinkChild", SessionShelf.Pinned, childEntry, isFork = true))
                    .missingRows(emptyList(), { true }) {}
                    .single()
            assertEquals(childKey, missingForkRow.directoryEntry?.lineageRootId)
            assertFalse(parentKey in missingForkRow.sessionIds)
            assertFalse(missingForkRow.matchesPendingApproval(setOf(parentKey)))
            assertTrue(missingForkRow.matchesPendingApproval(setOf(childKey)))
        } finally {
            state.dispose()
        }
    }

    @Test fun mixedLocalParentDraftAndApprovalNeverMergeIntoOrLeakOntoArchivedFork() {
        val state = ChatState()
        try {
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "child")
            val archivedChild =
                DirectorySession(
                    sessionId = childKey,
                    aliases = setOf(childKey),
                    title = "ArchivedChild",
                    startedAt = 12L,
                    running = false,
                    storedSessionId = childKey,
                    archived = true,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            val mixed =
                state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "child"
                    input = "unsent parent draft"
                    sourceChannel = "gateway"
                }
            state.currentKey = mixed.key
            val recent =
                sessionSidebarItems(
                    state,
                    onLocal = {},
                    onRemote = {},
                    archivedEntries = listOf(archivedChild),
                    includeCached = true,
                )
            val localParentRow = recent.single { it.localHistoryKey == parentKey || it.key == "local:${mixed.key}" }
            assertTrue(localParentRow.key.startsWith("local:"))
            assertNull(localParentRow.localHistoryKey)
            assertFalse(childKey in localParentRow.sessionIds)
            assertTrue(localParentRow.hasLocalDraft)
            assertFalse(
                ShelvedSession("fork:$childKey", "ArchivedChild", SessionShelf.Pinned, archivedChild, isFork = true)
                    .matches(localParentRow),
            )

            val archivedRow =
                SessionSidebarItem(
                    key = "archived:$childKey",
                    title = "ArchivedChild",
                    status = "只读",
                    selected = false,
                    lastActiveAt = 12L,
                    onSelect = {},
                    directoryEntry = archivedChild,
                    sessionIds = setOf(childKey),
                    profileName = "alpha",
                    cloudArchived = true,
                    isFork = true,
                )
            val merged = mergeSidebarAllItems(recent, emptyList(), listOf(archivedRow))
            assertEquals(2, merged.size)
            val mergedChild = merged.single { it.key == "archived:$childKey" }
            assertFalse(mergedChild.hasLocalDraft)
            assertTrue(merged.single { it.key == "local:${mixed.key}" }.hasLocalDraft)

            val index = SessionIdentityIndex.from(SessionDirectory(), archived = listOf(archivedChild))
            val approvals = mixed.pendingApprovalKeys(index)
            assertEquals(setOf(mixed.key), approvals)
            assertFalse(parentKey in approvals)
            assertFalse(childKey in approvals)
            assertFalse(localParentRow.matchesPendingApproval(approvals))
            assertFalse(archivedRow.matchesPendingApproval(approvals))
        } finally {
            state.dispose()
        }
    }

    @Test fun identityIndexRejectsAmbiguousAndArchivedLinearAliasesWhileKeepingForksActive() {
        val oldKey = profileSessionKey("alpha", "old")
        val one =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "one"),
                aliases = setOf(profileSessionKey("alpha", "one"), oldKey),
                title = "One",
                startedAt = 10L,
                running = false,
                source = "gateway",
            )
        val two =
            DirectorySession(
                sessionId = profileSessionKey("alpha", "two"),
                aliases = setOf(profileSessionKey("alpha", "two"), oldKey),
                title = "Two",
                startedAt = 12L,
                running = false,
                source = "gateway",
            )
        val ambiguousIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOf(one, two)))
        assertNull(ambiguousIndex.canonicalKey("alpha", "old"))
        assertNull(ambiguousIndex.findDirectoryEntry("alpha", "old"))

        val conflictingArchive = two.copy(archived = true, aliases = two.aliases + one.storedSessionId)
        val conflict = SessionIdentityIndex.from(SessionDirectory(stored = listOf(one)), archived = listOf(conflictingArchive))
        assertNull(conflict.canonicalKey("alpha", "one"))
        assertTrue(conflict.isArchivedKey(one.storedSessionId))

        val archParentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val archLinear =
            DirectorySession(
                sessionId = archParentKey,
                aliases = setOf(archParentKey, oldKey, childKey),
                title = "ArchivedParent",
                startedAt = 8L,
                running = false,
                storedSessionId = archParentKey,
                archived = true,
                source = "gateway",
            )
        val activeFork =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "ActiveFork",
                startedAt = 15L,
                running = false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val idx = SessionIdentityIndex.from(SessionDirectory(stored = listOf(activeFork)), archived = listOf(archLinear))
        assertEquals(false, idx.canonicalKey("alpha", "old")?.startsWith("raw:"))
        assertTrue(idx.isArchivedKey(oldKey))
        assertEquals(true, idx.findDirectoryEntry("alpha", "old")?.archived)

        assertFalse(idx.isArchivedKey(childKey))
        assertEquals(false, idx.findDirectoryEntry("alpha", "child")?.archived)

        val brandNewKey = profileSessionKey("alpha", "brand-new")
        assertEquals("raw:$brandNewKey", idx.canonicalKey("alpha", "brand-new"))
        assertFalse(idx.isArchivedKey(brandNewKey))
    }

    @Test
    fun rejectingALogicalRootRemovesOnlyItsFreshPhysicalSlot() {
        val root = profileSessionKey("alpha", "root")
        val tip = profileSessionKey("alpha", "tip")
        val linear = DirectorySession(root, setOf(root, tip), "Linear", 10L, false, storedSessionId = tip, source = "gateway")
        state.directory = SessionDirectory(stored = listOf(linear))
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
        val keys = state.sessions.keys.toSet()
        val order = state.order.toList()
        val rejected = mutableListOf<String?>()
        val reject: (SessionState, DirectorySession?) -> Boolean = { session, entry ->
            assertEquals(tip, entry?.storedSessionId)
            rejected += session.sessionId
            false
        }
        assertNull(router.planWorkspaceOpen("root", "alpha", beforeOpen = reject))
        assertEquals(listOf("tip"), rejected)
        assertEquals(keys, state.sessions.keys)
        assertEquals(order, state.order.toList())

        val existing = state.trackSession("tip", "alpha", exactSlotOnly = true)
        assertNull(router.planWorkspaceOpen("root", "alpha", beforeOpen = reject))
        assertEquals(listOf("tip", "tip"), rejected)
        assertSame(existing, state.sessions[existing.key])
        assertTrue(existing.key in state.order)
    }

    @Test
    fun failedSubmitDiscardsOnlyAnUntouchedSlotWithTheExpectedBinding() {
        val slot = state.trackSession("root", "alpha", exactSlotOnly = true).apply { storedSessionId = "tip" }

        fun discard() = state.discardUnusedFreshSession(slot, "root", "alpha", expectedStoredId = "tip")

        state.currentKey = slot.key
        assertFalse(discard())
        assertEquals("tip", slot.storedSessionId)
        state.currentKey = state.composer.key
        slot.storedSessionId = "new-tip"
        assertFalse(discard())
        assertEquals("new-tip", slot.storedSessionId)
        slot.storedSessionId = "tip"
        slot.input = "keep this"
        assertFalse(discard())
        assertEquals("tip", slot.storedSessionId)
        assertEquals("keep this", slot.input)
        assertSame(slot, state.sessions[slot.key])
        assertTrue(slot.key in state.order)
        slot.input = ""
        assertTrue(discard())
        assertNull(state.sessions[slot.key])
        assertFalse(slot.key in state.order)
    }

    @Test fun discardUnusedFreshSessionOnlyRemovesIdleUnselectedUnboundSlot() {
        val state = ChatState()
        try {
            val emptyFresh = state.trackSession("idle", "alpha", exactSlotOnly = true)
            assertTrue(state.discardUnusedFreshSession(emptyFresh, "idle", "alpha"))
            assertNull(state.sessions[emptyFresh.key])
            assertFalse(emptyFresh.key in state.order)

            val selected = state.trackSession("sel", "alpha", exactSlotOnly = true)
            state.currentKey = selected.key
            assertFalse(state.discardUnusedFreshSession(selected, "sel", "alpha"))
            assertSame(selected, state.sessions[selected.key])
            state.currentKey = state.composer.key

            val drafted = state.trackSession("drafted", "alpha", exactSlotOnly = true).apply { input = "restored" }
            assertFalse(state.discardUnusedFreshSession(drafted, "drafted", "alpha"))
            assertSame(drafted, state.sessions[drafted.key])

            val bound = state.trackSession("bound", "alpha", exactSlotOnly = true).apply { storedSessionId = "real-bound" }
            assertFalse(state.discardUnusedFreshSession(bound, "bound", "alpha"))
            assertSame(bound, state.sessions[bound.key])

            val active = state.trackSession("active", "alpha", exactSlotOnly = true).apply { live = LiveTurn() }
            assertFalse(state.discardUnusedFreshSession(active, "active", "alpha"))
            assertSame(active, state.sessions[active.key])
        } finally {
            state.dispose()
        }
    }

    @Test fun resolveOrTrackDoesNotReuseOrUnquarantineMixedEditorAndForkQuarantineSticks() {
        val profile = "alpha"
        val parentKey = profileSessionKey(profile, "parent")
        val childKey = profileSessionKey(profile, "child")
        val parentEntry =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey),
                title = "Parent",
                startedAt = 10L,
                running = false,
                storedSessionId = parentKey,
                source = "gateway",
            )
        val childEntry =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "Child",
                startedAt = 12L,
                running = false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val mixed =
            state.trackSession("parent", profile, exactSlotOnly = true).apply {
                title = "Mixed Local"
                storedSessionId = "child"
                sourceChannel = "local"
            }
        assertTrue(mixed.saveComposer(ComposerQueue(), "mixed-only"))
        state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val parentPlan = router.planDirectoryOpen(parentEntry)
        assertSame(mixed, parentPlan.session)
        assertEquals(mixed.composerSlot, parentPlan.session.composerSlot)
        assertEquals("child", mixed.storedSessionId)
        assertEquals("mixed-only", parentPlan.session.input)
        assertEquals("Mixed Local", parentPlan.session.title)
        assertEquals("local", parentPlan.session.sourceChannel)
        assertEquals(SessionWritePolicy.PendingSourceVerification, parentPlan.policy)
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, parentPlan.action)

        val childPlan = router.planDirectoryOpen(childEntry)
        assertNotSame(mixed, childPlan.session)
        assertFalse(mixed.composerSlot == childPlan.session.composerSlot)
        assertEquals("", childPlan.session.input)
        assertEquals(SessionWritePolicy.Writable, childPlan.policy)

        val quarantined =
            SessionState("quarantined").apply {
                botProfile = profile
                sessionId = "parent"
                confirmedRealSid = "sibling"
                sourceChannel = "gateway"
                forkQuarantined = true
            }
        state.directory = SessionDirectory(stored = listOf(parentEntry))
        val index = router.identityIndex()
        assertTrue(index.crossesForkBoundary(quarantined))
        assertNull(index.canonicalKey(quarantined))
        assertNull(index.findLocalSession(parentEntry, listOf(quarantined)))
        assertTrue(quarantined.crossesForkBoundary(emptySet(), listOf(parentEntry)))
        assertEquals(SessionWritePolicy.PendingSourceVerification, resolveSessionWritePolicy(quarantined, index, emptyMap()))
        assertEquals(setOf(parentKey), collectUnavailableSessionKeys(listOf(quarantined), state.directory, parentKey, emptySet()))
    }

    @Test fun restoreSavedSessionNeverMergesUnmovedDraftAcrossQuarantineMismatch() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val first = ChatState(ComposerDraftStore(prefs))
        try {
            val clean =
                first.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    input = "clean-draft"
                    sourceChannel = "gateway"
                }
            assertTrue(clean.saveComposer(ComposerQueue(), "clean-draft"))
            val store = requireNotNull(first.drafts)
            val unmovedSlot = "pending:k1"
            store.save(unmovedSlot, ComposerQueue(), "quarantined-unmoved", emptyList())
            val incomingQuarantined =
                SavedSession(
                    sid = "parent",
                    botProfile = "alpha",
                    sourceChannel = "gateway",
                    unmovedDraftSlot = unmovedSlot,
                    unmovedDraftSource = "k1",
                    forkQuarantined = true,
                )
            val restoredQ = first.restoreSavedSession(incomingQuarantined)
            assertNotSame(clean, restoredQ)
            assertTrue(restoredQ.forkQuarantined)
            assertFalse(clean.forkQuarantined)
            assertEquals("clean-draft", clean.input)
            assertEquals("quarantined-unmoved", restoredQ.input)

            val qExisting =
                first.trackSession("parent-q", "alpha", exactSlotOnly = true).apply {
                    input = "q-draft"
                    sourceChannel = "gateway"
                    forkQuarantined = true
                }
            assertTrue(qExisting.saveComposer(ComposerQueue(), "q-draft"))
            val cleanUnmovedSlot = "pending:k2"
            store.save(cleanUnmovedSlot, ComposerQueue(), "clean-unmoved", emptyList())
            val incomingClean =
                SavedSession(
                    sid = "parent-q",
                    botProfile = "alpha",
                    sourceChannel = "gateway",
                    unmovedDraftSlot = cleanUnmovedSlot,
                    unmovedDraftSource = "k2",
                    forkQuarantined = false,
                )
            val restoredC = first.restoreSavedSession(incomingClean)
            assertNotSame(qExisting, restoredC)
            assertTrue(qExisting.forkQuarantined)
            assertFalse(restoredC.forkQuarantined)
            assertEquals("q-draft", qExisting.input)
            assertEquals("clean-unmoved", restoredC.input)
        } finally {
            first.dispose()
        }
    }

    @Test fun restoreSavedSessionQuarantinesExactSlotOwnerOnThreeRowCollision() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val first = ChatState(ComposerDraftStore(prefs))
        try {
            val existing =
                first.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    input = "existing-clean"
                    sourceChannel = "gateway"
                }
            val store = requireNotNull(first.drafts)
            store.save("pending:k1", ComposerQueue(), "other-draft", emptyList())
            val other =
                first.restoreSavedSession(
                    SavedSession(
                        sid = "parent",
                        botProfile = "alpha",
                        sourceChannel = "gateway",
                        unmovedDraftSlot = "pending:k1",
                        unmovedDraftSource = "k1",
                    ),
                    deferUnmovedMerge = true,
                )
            assertNotSame(existing, other)
            val collided =
                first.restoreSavedSession(
                    SavedSession(
                        sid = "parent",
                        botProfile = "alpha",
                        sourceChannel = "gateway",
                        unmovedDraftSlot = "pending:k1",
                        unmovedDraftSource = "k1",
                        forkQuarantined = true,
                    ),
                    deferUnmovedMerge = true,
                )
            assertSame(other, collided)
            assertTrue(other.forkQuarantined)
            assertFalse(existing.forkQuarantined)
            assertEquals("existing-clean", existing.input)
            assertEquals("other-draft", other.input)
        } finally {
            first.dispose()
        }
    }

    @Test fun quarantinedMixedDraftStaysVisibleInSidebarWithActionsDisabledAfterPreviewUnavailable() {
        val profile = "alpha"
        val parentKey = profileSessionKey(profile, "parent")
        val childKey = profileSessionKey(profile, "child")
        val parentEntry =
            DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, storedSessionId = parentKey, source = "gateway")
        val childEntry =
            DirectorySession(
                childKey,
                setOf(childKey),
                "Child",
                12L,
                false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val mixed =
            state.trackSession("parent", profile, exactSlotOnly = true).apply {
                storedSessionId = "child"
                sourceChannel = "gateway"
                input = "mixed-only"
                observedNative = NativeCheckpoint(epoch = "ep-1", firstSequence = 1L, admissionId = "adm-1")
                forkQuarantined = true
                clearUnavailableHistory()
                writePolicy = SessionWritePolicy.PendingSourceVerification
            }
        state.currentKey = state.composer.key
        state.directory = SessionDirectory(stored = listOf(parentEntry))
        val items = sessionSidebarItems(state, {}, {}, includeCached = true)
        val mixedRow = items.single { it.key == "local:${mixed.key}" }
        assertTrue(mixedRow.isQuarantined)
        assertNull(mixedRow.localHistoryKey)
        assertTrue(mixed.previewUnavailable)
        val mutations =
            SidebarMutationCallbacks(
                onCloudPin = { _, _ -> },
                onCloudArchive = { _, _ -> },
                onRename = { _, _ -> error("Unexpected rename") },
                onDelete = { error("Unexpected delete") },
            )
        val actionPolicy = resolveSidebarRowActionPolicy(mixedRow, hasOrganization = true, mutations, localShelf = null)
        assertFalse(actionPolicy.canOrganize)
        assertFalse(actionPolicy.canPin)
        assertFalse(actionPolicy.canArchive)
        assertFalse(actionPolicy.canDelete)
        val swipePolicy = resolveSidebarRowSwipePolicy(mixedRow, hasOrganization = true, mutations, localShelf = null)
        assertFalse(swipePolicy.canSwipe)
        assertFalse(swipePolicy.canArchive)
        assertFalse(swipePolicy.canPin)

        state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planLocalOpen(mixed, hasExplicitLocation = false))
        assertEquals(SessionOpenAction.ReadOnlyHistoryOnly, router.planDirectoryOpen(parentEntry).action)

        val beforeKeys = state.sessions.keys.toSet()
        assertNull(router.planWorkspaceOpen("brand-new-empty", profile, beforeOpen = { _, _ -> false }))
        assertEquals(beforeKeys, state.sessions.keys)
    }

    @Test fun syncDirectoryWritePoliciesPersistsStickyQuarantineAndCrossSidUnmovedSlotNeverDoubleBinds() {
        val profile = "alpha"
        val parentKey = profileSessionKey(profile, "parent")
        val childKey = profileSessionKey(profile, "child")
        val parentEntry =
            DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, storedSessionId = parentKey, source = "gateway")
        val childEntry =
            DirectorySession(
                childKey,
                setOf(childKey),
                "Child",
                12L,
                false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val mixed =
            state.trackSession("parent", profile, exactSlotOnly = true).apply {
                storedSessionId = "child"
                sourceChannel = "gateway"
            }
        state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
        var persisted = 0
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
                onForkQuarantined = { persisted++ },
            )
        router.syncDirectoryWritePolicies(state.directory.sessions())
        assertTrue(mixed.forkQuarantined)
        assertEquals(1, persisted)
        router.syncDirectoryWritePolicies(state.directory.sessions())
        assertEquals(1, persisted)

        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val reopened = ChatState(ComposerDraftStore(prefs))
        try {
            val store = requireNotNull(reopened.drafts)
            store.save("pending:shared", ComposerQueue(), "shared-draft", emptyList())
            val first =
                reopened.restoreSavedSession(
                    SavedSession(
                        sid = "sid-a",
                        botProfile = profile,
                        sourceChannel = "gateway",
                        unmovedDraftSlot = "pending:shared",
                        unmovedDraftSource = "shared",
                    ),
                    deferUnmovedMerge = true,
                )
            val second =
                reopened.restoreSavedSession(
                    SavedSession(
                        sid = "sid-b",
                        botProfile = profile,
                        sourceChannel = "gateway",
                        unmovedDraftSlot = "pending:shared",
                        unmovedDraftSource = "shared",
                        forkQuarantined = true,
                    ),
                    deferUnmovedMerge = true,
                )
            assertSame(first, second)
            assertTrue(first.forkQuarantined)
            assertEquals("shared-draft", first.input)
        } finally {
            reopened.dispose()
        }
    }

    @Test fun permanentReadOnlyPoliciesSurviveQuarantineAndApprovalsStayIsolatedAcrossForks() {
        val profile = "alpha"
        val parentKey = profileSessionKey(profile, "parent")
        val childKey = profileSessionKey(profile, "child")
        val parentEntry =
            DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, storedSessionId = parentKey, source = "gateway")
        val childEntry =
            DirectorySession(
                childKey,
                setOf(childKey),
                "Child",
                12L,
                false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val legacy =
            state.trackSession("parent", profile, exactSlotOnly = true).apply {
                storedSessionId = "child"
                sourceChannel = "gateway"
                attachmentState = AttachmentState.Unattachable
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
            }
        val missingProfile =
            SessionState("no-bot").apply {
                botProfile = null
                sessionId = "orphan"
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
            }
        legacy.applyQuarantinedWritePolicy()
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable), legacy.writePolicy)
        legacy.applyArchivedWritePolicy(crossesFork = true)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable), legacy.writePolicy)
        legacy.applyArchivedWritePolicy(crossesFork = false)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable), legacy.writePolicy)
        legacy.clearUnavailableHistory()
        assertEquals(AttachmentState.Unattachable, legacy.attachmentState)

        missingProfile.applyQuarantinedWritePolicy()
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing), missingProfile.writePolicy)
        missingProfile.applyArchivedWritePolicy(crossesFork = false)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing), missingProfile.writePolicy)

        state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val plan = requireNotNull(router.planWorkspaceOpen("parent", profile, archived = true))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable), plan.policy)

        val index = router.identityIndex()
        assertEquals(setOf(legacy.key), legacy.pendingApprovalKeys(index))
        val quarantinedRow =
            SessionSidebarItem(
                key = "local:${legacy.key}",
                title = "Mixed",
                status = null,
                selected = false,
                lastActiveAt = 1L,
                onSelect = {},
                sessionIds = setOf(parentKey),
                isQuarantined = true,
            )
        assertFalse(quarantinedRow.matchesPendingApproval(setOf(parentKey)))
        val unnormalizedForkEntry =
            DirectorySession(childKey, setOf(childKey), "LinkChild", 12L, false, storedSessionId = childKey, lineageRootId = parentKey)
        val unnormalizedForkRow =
            SessionSidebarItem(
                key = "session:$childKey",
                title = "LinkChild",
                status = null,
                selected = false,
                lastActiveAt = 12L,
                onSelect = {},
                directoryEntry = unnormalizedForkEntry,
                sessionIds = setOf(childKey),
                isFork = false,
            )
        assertFalse(unnormalizedForkRow.matchesPendingApproval(setOf(parentKey), setOf(childKey)))
    }

    @Test fun pendingApprovalKeysFollowVerifiedSessionsAndOrdinaryCompression() {
        val state = ChatState()
        try {
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "child")
            val newKey = profileSessionKey("alpha", "new")
            val oldKey = profileSessionKey("alpha", "old")
            val parentEntry =
                DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, storedSessionId = parentKey, source = "gateway")
            val childEntry =
                DirectorySession(
                    childKey,
                    setOf(childKey),
                    "Child",
                    12L,
                    false,
                    storedSessionId = childKey,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            val compressedEntry =
                DirectorySession(
                    newKey,
                    setOf(newKey, oldKey),
                    "Compressed",
                    15L,
                    false,
                    storedSessionId = oldKey,
                    source = "gateway",
                )
            val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(parentEntry, childEntry, compressedEntry)))

            val parent =
                state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "parent"
                    sourceChannel = "gateway"
                }
            val child =
                state.trackSession("child", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "child"
                    sourceChannel = "gateway"
                }
            val compressed =
                state.trackSession("new", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "old"
                    sourceChannel = "gateway"
                }

            val parentApprovals = parent.pendingApprovalKeys(index)
            assertTrue(parentKey in parentApprovals)
            assertFalse(childKey in parentApprovals)

            val childApprovals = child.pendingApprovalKeys(index)
            assertTrue(childKey in childApprovals)
            assertFalse(parentKey in childApprovals)

            val compressedApprovals = compressed.pendingApprovalKeys(index)
            assertTrue(newKey in compressedApprovals)
            assertTrue(oldKey in compressedApprovals)
        } finally {
            state.dispose()
        }
    }

    @Test fun mergeDuplicateStoredEntryDropsParentKeyWhenCompressedForkCarriesLineage() {
        val parentKey = profileSessionKey("alpha", "parent")
        val childKey = profileSessionKey("alpha", "child")
        val forkAliasKey = profileSessionKey("alpha", "fork-alias")
        val primary =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, childKey),
                title = "Parent",
                startedAt = 20L,
                running = false,
                storedSessionId = childKey,
                source = "gateway",
            )
        val secondary =
            DirectorySession(
                sessionId = forkAliasKey,
                aliases = setOf(forkAliasKey, childKey),
                title = "Fork",
                startedAt = 10L,
                running = false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(primary, secondary)))
        val merged = requireNotNull(index.findDirectoryEntry("alpha", "child"))
        assertEquals(childKey, merged.storedSessionId)
        assertTrue(merged.sessionId != parentKey)
        assertFalse(parentKey in merged.aliases)

        fun local(id: String) =
            SessionState("local-$id").apply {
                botProfile = "alpha"
                sessionId = id
                storedSessionId = "child"
            }
        val mixed = local("parent")
        val branch = local("fork-alias")
        val ordinary = SessionIdentityIndex.from(SessionDirectory(stored = listOf(primary)))
        assertFalse(ordinary.crossesForkBoundary(mixed))
        for (explicit in listOf(secondary, secondary.copy(lastActiveAt = 30L))) {
            for (rows in listOf(listOf(primary, explicit), listOf(explicit, primary))) {
                val combined = SessionIdentityIndex.from(SessionDirectory(stored = rows))
                val keys = combined.forkChildKeys
                val result = requireNotNull(combined.findDirectoryEntry("alpha", "child"))
                assertTrue(mixed.crossesForkBoundary(keys, rows))
                assertTrue(combined.crossesForkBoundary(mixed))
                assertNull(combined.findDirectoryEntry(mixed))
                assertFalse(parentKey in result.aliases)
                assertFalse(branch.crossesForkBoundary(keys, rows))
                assertFalse(combined.crossesForkBoundary(branch))
                assertEquals(childKey, combined.findDirectoryEntry(branch)?.storedSessionId)
            }
        }
    }

    @Test fun quarantinedSessionPreservesProfileMissingPrecedenceForBlankAndNullProfiles() {
        for (missing in listOf(null, "")) {
            val orphan =
                SessionState("orphan-${missing ?: "null"}").apply {
                    botProfile = missing
                    sessionId = "orphan"
                    sourceChannel = "gateway"
                }
            orphan.applyQuarantinedWritePolicy()
            assertTrue(orphan.forkQuarantined)
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing), orphan.writePolicy)
        }
    }

    @Test fun wouldCrossForkBoundaryPermanentReadOnlyAndQuarantinedPendingTaskGuards() {
        val state = ChatState()
        try {
            val profile = "alpha"
            val parentKey = profileSessionKey(profile, "parent")
            val childKey = profileSessionKey(profile, "child")
            val parentEntry =
                DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, storedSessionId = parentKey, source = "gateway")
            val childEntry =
                DirectorySession(
                    childKey,
                    setOf(childKey),
                    "Child",
                    12L,
                    false,
                    storedSessionId = childKey,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(parentEntry, childEntry)))

            val cleanParent =
                state.trackSession("parent", profile, exactSlotOnly = true).apply {
                    storedSessionId = "parent"
                    sourceChannel = "gateway"
                    messages = listOf(ChatMsg("assistant", listOf(Part.Text("clean-history"))))
                }
            assertFalse(index.wouldCrossForkBoundary(cleanParent, "parent"))
            assertTrue(index.wouldCrossForkBoundary(cleanParent, "child"))
            assertEquals("parent", cleanParent.storedSessionId)
            val savedPart =
                cleanParent.messages
                    .single()
                    .parts
                    .single() as Part.Text
            assertEquals("clean-history", savedPart.text)

            for (permanent in listOf(
                SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly),
                SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing),
                SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable),
            )) {
                val guarded =
                    SessionState("perm-${permanent.reason}").apply {
                        botProfile = profile
                        sessionId = "parent"
                        storedSessionId = "parent"
                        sourceChannel = "gateway"
                        writePolicy = permanent
                    }
                assertEquals(permanent, resolveSessionWritePolicy(guarded, index, emptyMap()))
            }

            state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
            val pendingOnlyQuarantined =
                SessionState("pending-quarantined").apply {
                    botProfile = profile
                    sessionId = "parent"
                    storedSessionId = "child"
                    sourceChannel = "gateway"
                    pendingText = "in-flight-submit"
                    previewUnavailable = true
                }
            state.sessions[pendingOnlyQuarantined.key] = pendingOnlyQuarantined
            val rows = sessionSidebarItems(state, onLocal = {}, onRemote = {}, includeCached = true)
            val quarantinedRow = rows.single { it.key == "local:${pendingOnlyQuarantined.key}" }
            assertTrue(quarantinedRow.isQuarantined)

            val localArchiveOnly =
                SessionState("local-archive").apply {
                    botProfile = profile
                    sessionId = "arch-local"
                    sourceChannel = "gateway"
                    writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                }
            localArchiveOnly.applyQuarantinedWritePolicy()
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), localArchiveOnly.writePolicy)
            localArchiveOnly.applyArchivedWritePolicy(crossesFork = true)
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), localArchiveOnly.writePolicy)
            localArchiveOnly.applyArchivedWritePolicy(crossesFork = false)
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), localArchiveOnly.writePolicy)

            val tiedKey = profileSessionKey(profile, "tied")
            val gatewayEntry =
                DirectorySession(tiedKey, setOf(tiedKey), "Tied", 10L, false, storedSessionId = tiedKey, source = "gateway")
            val externalEntry =
                DirectorySession(tiedKey, setOf(tiedKey), "Tied", 10L, false, storedSessionId = tiedKey, source = "telegram")
            val mergedAB = mergeDuplicateStoredEntry(gatewayEntry, externalEntry, emptySet())
            val mergedBA = mergeDuplicateStoredEntry(externalEntry, gatewayEntry, emptySet())
            assertEquals("telegram", mergedAB.source)
            assertEquals("telegram", mergedBA.source)
            assertTrue(mergedAB.isExternalChannel)
            assertTrue(mergedBA.isExternalChannel)
        } finally {
            state.dispose()
        }
    }

    @Test
    fun forkBoundaryChecksOnlyPairsThatCouldDescribeOneRow() {
        val child = profileSessionKey("alpha", "child")
        val alias = profileSessionKey("alpha", "alias")
        val other = profileSessionKey("alpha", "other")
        val children = setOf(alias, child)
        val skipRows = Iterable<DirectorySession> { error("A single directory row can only own two identifiers") }
        assertTrue(sessionCrossesForkBoundary(listOf(" ", alias, other, alias, child), children, skipRows))
        assertFalse(sessionCrossesForkBoundary(listOf(child, child, ""), children, skipRows))
        assertFalse(sessionCrossesForkBoundary(listOf(alias, child, other), emptySet(), skipRows))

        val branch =
            DirectorySession(alias, setOf(alias, child), "Fork", 1L, false, storedSessionId = child, branchedFrom = "root")
        val rows = listOf(branch.copy(sessionId = "", storedSessionId = ""), branch)
        val index = SessionIdentityIndex.from(SessionDirectory(stored = rows))
        for ((first, second) in listOf("alias" to "child", "child" to "alias")) {
            val local =
                SessionState("local").apply {
                    botProfile = "alpha"
                    sessionId = first
                    storedSessionId = second
                }
            assertFalse(local.crossesForkBoundary(children, rows))
            assertFalse(index.crossesForkBoundary(local))
            assertFalse(index.wouldCrossForkBoundary(local, first))
            assertTrue(index.wouldCrossForkBoundary(local, "other"))
            assertTrue(index.wouldCrossForkBoundary(local, profileSessionKey("beta", second)))
        }

        val stale = branch.copy(sessionId = other, aliases = setOf(other, child), branchedFrom = null)
        val link = SessionForkLink(other, child, "Parent", "Child")
        val local =
            SessionState("mixed").apply {
                botProfile = "alpha"
                sessionId = "other"
                storedSessionId = "child"
            }
        for (links in listOf(listOf(link), emptyList())) {
            val row = if (links.isEmpty()) stale.copy(branchedFrom = "other") else stale
            val visible = listOf(row)
            val parents = sessionForkParentMap(visible.asSequence(), links)
            val known = sessionForkChildKeys(visible.asSequence(), links)
            assertTrue(local.crossesForkBoundary(known, visible, parents))
            if (links.isEmpty()) assertTrue(local.crossesForkBoundary(known, visible))
            val byId = SessionIdentityIndex.from(SessionDirectory(stored = visible), forkLinks = links)
            assertTrue(byId.crossesForkBoundary(local))
            assertNull(byId.canonicalKey(local))
        }

        // A third stored row can identify a parent even when the fork only carries a row number.
        // With tied duplicates, omitting that parent changes which logical ID wins the merge.
        val physical = profileSessionKey("alpha", "a-child")
        val candidate = profileSessionKey("alpha", "m-alias")
        val prior = profileSessionKey("alpha", "z-parent")
        val separate = DirectorySession(prior, setOf(prior), "Parent", 1L, false)
        val withAlias =
            DirectorySession(candidate, setOf(candidate, physical), "Fork", 1L, false, storedSessionId = physical, forkAfterRowId = 9L)
        val withParent = withAlias.copy(sessionId = prior, aliases = setOf(prior, physical))
        val selected = listOf(physical, candidate)
        for (tied in listOf(listOf(withParent, withAlias, separate), listOf(separate, withAlias, withParent))) {
            val flags = sessionForkChildKeys(tied.asSequence(), emptyList())
            val parents = sessionForkParentMap(tied.asSequence(), emptyList())
            assertEquals(setOf(prior), parents[physical])
            assertTrue(sessionCrossesForkBoundary(selected, flags, tied, parents))
            assertTrue(sessionCrossesForkBoundary(selected, flags, tied.asSequence().constrainOnce().asIterable()))
        }
    }

    @Test fun singleUnrefreshedForkRowCollisionPrecedenceTieBreakAndLinkOnlyMerge() {
        val profile = "alpha"
        val parentKey = profileSessionKey(profile, "parent")
        val childKey = profileSessionKey(profile, "child")
        val link = SessionForkLink(parentKey, childKey, "Parent", "Child")

        for (rawBranchedFrom in listOf("parent", null)) {
            val singleRow =
                DirectorySession(
                    sessionId = parentKey,
                    aliases = setOf(parentKey, childKey),
                    title = "Child",
                    startedAt = 12L,
                    running = false,
                    storedSessionId = childKey,
                    branchedFrom = rawBranchedFrom,
                    source = "gateway",
                )
            val links = if (rawBranchedFrom == null) listOf(link) else emptyList()
            val forkChildKeys = sessionForkChildKeys(sequenceOf(singleRow), links)
            val forkParents = sessionForkParentMap(sequenceOf(singleRow), links)
            val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(singleRow)), forkLinks = links)
            assertNull(index.findDirectoryEntry(profile, "parent"))
            assertTrue(sessionCrossesForkBoundary(setOf(parentKey, childKey), forkChildKeys, listOf(singleRow), forkParents))
            val unavailable =
                collectUnavailableSessionKeys(
                    sessions = emptyList(),
                    directory = SessionDirectory(stored = listOf(singleRow)),
                    sid = parentKey,
                    forkChildKeys = forkChildKeys,
                    archivedEntries = emptyList(),
                    forkParentsByChild = forkParents,
                )
            assertFalse(childKey in unavailable)
            val normalized = singleRow.normalizedForForks(forkChildKeys, forkParents)
            assertEquals(childKey, normalized.sessionId)
            assertTrue(parentKey in normalized.deletionLineage)
        }

        // H2: LocalArchiveOnly dominates LegacyUnattachable, and restrictive colliding rows downgrade Writable.
        val localArchive =
            SessionState("la").apply {
                botProfile = profile
                sessionId = "la"
                placeholderSid = true
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
            }
        assertTrue(mergeColdStartCollisionPolicy(localArchive, SavedSession("la", botProfile = profile, legacyUnattachable = true)))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly), localArchive.writePolicy)
        assertEquals(AttachmentState.Unattachable, localArchive.attachmentState)
        val localArchiveRow = sessionRowsForPersist(listOf(localArchive.key), mapOf(localArchive.key to localArchive)).single()
        val localArchiveReopened = requireNotNull(decodeSavedSession(encodeSavedSession(localArchiveRow)))
        assertTrue(localArchiveReopened.localArchive && localArchiveReopened.legacyUnattachable)

        val missingBot =
            SessionState("mb").apply {
                botProfile = profile
                sessionId = "mb"
                writePolicy = SessionWritePolicy.Writable
            }
        assertTrue(mergeColdStartCollisionPolicy(missingBot, SavedSession("mb", botProfile = null)))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing), missingBot.writePolicy)
        val missingBotRow = sessionRowsForPersist(listOf(missingBot.key), mapOf(missingBot.key to missingBot)).single()
        val missingBotReopened = requireNotNull(decodeSavedSession(encodeSavedSession(missingBotRow)))
        assertEquals(null, missingBotReopened.botProfile)

        val externalHit =
            SessionState("ext").apply {
                botProfile = profile
                sessionId = "ext"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
            }
        assertTrue(mergeColdStartCollisionPolicy(externalHit, SavedSession("ext", botProfile = profile, sourceChannel = "telegram")))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, "Telegram"), externalHit.writePolicy)
        val externalRow = sessionRowsForPersist(listOf(externalHit.key), mapOf(externalHit.key to externalHit)).single()
        val externalReopened = requireNotNull(decodeSavedSession(encodeSavedSession(externalRow)))
        assertEquals("telegram", externalReopened.sourceChannel)
        assertTrue(isExternalChannelSource(externalReopened.sourceChannel))
        assertFalse(mergeColdStartCollisionPolicy(externalHit, SavedSession("ext", botProfile = profile, sourceUnverified = true)))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, "Telegram"), externalHit.writePolicy)

        // A source change must be persisted even when an archive already imposes stricter read-only access.
        val archivedExternal =
            SessionState("arch-ext").apply {
                botProfile = profile
                sessionId = "arch-ext"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            }
        val externalItem = SavedSession("arch-ext", botProfile = profile, sourceChannel = "telegram")
        assertTrue(mergeColdStartCollisionPolicy(archivedExternal, externalItem))
        assertEquals("telegram", archivedExternal.sourceChannel)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), archivedExternal.writePolicy)
        assertFalse(mergeColdStartCollisionPolicy(archivedExternal, externalItem))

        val unverifiedHit =
            SessionState("unv").apply {
                botProfile = profile
                sessionId = "unv"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
            }
        assertTrue(mergeColdStartCollisionPolicy(unverifiedHit, SavedSession("unv", botProfile = profile, sourceUnverified = true)))
        assertEquals(SessionWritePolicy.PendingSourceVerification, unverifiedHit.writePolicy)

        // M3: total tie-break order independence, external dominance over newer gateway, and stripped sessionId in deletionLineage.
        val tiedId = profileSessionKey(profile, "same-id")
        val unknownRow = DirectorySession(tiedId, setOf(tiedId), "Alpha", 10L, false, storedSessionId = tiedId, source = "")
        val telegramRow = DirectorySession(tiedId, setOf(tiedId), "Beta", 10L, false, storedSessionId = tiedId, source = "telegram")
        val discordRow = DirectorySession(tiedId, setOf(tiedId), "Gamma", 10L, false, storedSessionId = tiedId, source = "discord")
        assertEquals(
            mergeDuplicateStoredEntry(unknownRow, telegramRow, emptySet()),
            mergeDuplicateStoredEntry(telegramRow, unknownRow, emptySet()),
        )
        assertEquals(
            mergeDuplicateStoredEntry(discordRow, telegramRow, emptySet()),
            mergeDuplicateStoredEntry(telegramRow, discordRow, emptySet()),
        )
        val newerGateway = DirectorySession(tiedId, setOf(tiedId), "New", 20L, false, storedSessionId = tiedId, source = "gateway")
        assertEquals("telegram", mergeDuplicateStoredEntry(newerGateway, telegramRow, emptySet()).source)
        assertEquals("telegram", mergeDuplicateStoredEntry(telegramRow, newerGateway, emptySet()).source)
        val unrefreshedParent =
            DirectorySession(parentKey, setOf(parentKey, childKey), "Old", 20L, false, storedSessionId = childKey, source = "gateway")
        val explicitFork =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "Fork",
                startedAt = 10L,
                running = false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val stripped = mergeDuplicateStoredEntry(unrefreshedParent, explicitFork, setOf(childKey), mapOf(childKey to setOf(parentKey)))
        assertTrue(parentKey in stripped.deletionLineage)

        // M4: mergeSidebarAllItems honors explicit link-only forkChildKeys.
        val parentItem =
            SessionSidebarItem(
                key = "archived:$parentKey",
                title = "Parent",
                status = "只读",
                selected = false,
                lastActiveAt = 10L,
                onSelect = {},
                directoryEntry = DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, archived = true, source = "gateway"),
                sessionIds = setOf(parentKey),
                profileName = profile,
                cloudArchived = true,
            )
        val linkOnlyChild =
            SessionSidebarItem(
                key = "session:$childKey",
                title = "Child",
                status = null,
                selected = false,
                lastActiveAt = 12L,
                onSelect = {},
                directoryEntry =
                    DirectorySession(
                        sessionId = childKey,
                        aliases = setOf(childKey),
                        title = "Child",
                        startedAt = 12L,
                        running = false,
                        storedSessionId = childKey,
                        lineageRootId = parentKey,
                        source = "gateway",
                    ),
                sessionIds = setOf(childKey),
                profileName = profile,
                isFork = false,
            )
        val mergedItems = mergeSidebarAllItems(listOf(linkOnlyChild), emptyList(), listOf(parentItem), setOf(childKey))
        assertEquals(2, mergedItems.size)

        // H2: archivedIndex.mergedArchivedEntries merges duplicates preserving telegram, branchedFrom, and deletionLineage.
        val archGateway =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "Dup",
                startedAt = 10L,
                running = false,
                storedSessionId = childKey,
                archived = true,
                source = "gateway",
                deletionLineage = setOf(profileSessionKey(profile, "seg-a")),
            )
        val archTelegram =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "Dup",
                startedAt = 10L,
                running = false,
                storedSessionId = childKey,
                archived = true,
                source = "telegram",
                branchedFrom = "parent",
                deletionLineage = setOf(profileSessionKey(profile, "seg-b")),
            )
        val archIdx = SessionIdentityIndex.from(SessionDirectory(), listOf(archGateway, archTelegram))
        val mergedArchived = archIdx.mergedArchivedEntries(listOf(archGateway, archTelegram)).single()
        assertEquals("telegram", mergedArchived.source)
        assertEquals("parent", mergedArchived.branchedFrom)
        assertTrue(profileSessionKey(profile, "seg-a") in mergedArchived.deletionLineage)
        assertTrue(profileSessionKey(profile, "seg-b") in mergedArchived.deletionLineage)

        val activeExt =
            SessionSidebarItem(
                key = "session:$childKey",
                title = "ActiveExt",
                status = null,
                selected = false,
                lastActiveAt = 15L,
                onSelect = {},
                directoryEntry = archTelegram.copy(archived = false),
                sessionIds = setOf(childKey),
                profileName = profile,
                sourceChannel = "telegram",
                isFork = true,
                hasPendingApproval = true,
                deletionBlockedReason = "请先停止回复",
            )
        val archPlain =
            SessionSidebarItem(
                key = "archived:$childKey",
                title = "ArchPlain",
                status = "只读",
                selected = false,
                lastActiveAt = 15L,
                onSelect = {},
                directoryEntry = archGateway,
                sessionIds = setOf(childKey),
                profileName = profile,
                sourceChannel = "gateway",
                cloudArchived = true,
                isFork = false,
            )
        val combinedRow = mergeSidebarAllItems(listOf(activeExt), emptyList(), listOf(archPlain)).single()
        assertEquals("telegram", combinedRow.sourceChannel)
        assertEquals("telegram", combinedRow.directoryEntry?.source)
        assertTrue(combinedRow.isFork)
        assertTrue(combinedRow.hasPendingApproval)
        assertEquals("请先停止回复", combinedRow.deletionBlockedReason)
        assertTrue(profileSessionKey(profile, "seg-a") in combinedRow.directoryEntry?.deletionLineage.orEmpty())
        assertTrue(profileSessionKey(profile, "seg-b") in combinedRow.directoryEntry?.deletionLineage.orEmpty())

        // M4: blank source colliding onto Writable gateway downgrades to PendingSourceVerification idempotently.
        val blankTarget =
            SessionState("blank-col").apply {
                botProfile = profile
                sessionId = "blank-col"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
            }
        val blankItem = SavedSession("blank-col", botProfile = profile, sourceChannel = "", sourceUnverified = false)
        assertTrue(mergeColdStartCollisionPolicy(blankTarget, blankItem))
        assertEquals(SessionWritePolicy.PendingSourceVerification, blankTarget.writePolicy)
        assertFalse(mergeColdStartCollisionPolicy(blankTarget, blankItem))

        // M5: useDirectoryAttachment preserves permanent read-only, fork quarantine, and external channels.
        val dummyAttach = NativeAttachment("att", "att", JSONObject())
        val protectedCases =
            listOf(
                SessionState("m5-la").apply {
                    botProfile = profile
                    sessionId = "m5-la"
                    placeholderSid = true
                    writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
                },
                SessionState("m5-lu").apply {
                    botProfile = profile
                    sessionId = "m5-lu"
                    attachmentState = AttachmentState.Unattachable
                    writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
                },
                SessionState("m5-pm").apply {
                    botProfile = null
                    sessionId = "m5-pm"
                    writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing)
                },
                SessionState("m5-fq").apply {
                    botProfile = profile
                    sessionId = "m5-fq"
                    forkQuarantined = true
                    sourceChannel = "gateway"
                    writePolicy = SessionWritePolicy.Writable
                },
            )
        for (stateCase in protectedCases) {
            val expectedPolicy =
                if (stateCase.forkQuarantined) SessionWritePolicy.PendingSourceVerification else stateCase.writePolicy
            stateCase.useDirectoryAttachment(dummyAttach)
            assertEquals(expectedPolicy, stateCase.writePolicy)
        }
        val extRoutine =
            SessionState("m5-ext").apply {
                botProfile = profile
                sessionId = "m5-ext"
                sourceChannel = "telegram"
                routineContinuationUnlocked = true
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, "Telegram")
            }
        extRoutine.useDirectoryAttachment(dummyAttach)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, "Telegram"), extRoutine.writePolicy)
        val cronRoutine =
            SessionState("m5-cron").apply {
                botProfile = profile
                sessionId = "m5-cron"
                sourceChannel = "cron"
                routineContinuationUnlocked = true
                writePolicy = SessionWritePolicy.PendingSourceVerification
            }
        cronRoutine.useDirectoryAttachment(dummyAttach)
        assertEquals(SessionWritePolicy.Writable, cronRoutine.writePolicy)

        // L9: equal-timestamp merge preserves unknown source over gateway and external over unknown in both orders.
        val gwTie = DirectorySession(tiedId, setOf(tiedId), "GW", 10L, false, storedSessionId = tiedId, source = "gateway")
        assertEquals("", mergeDuplicateStoredEntry(unknownRow, gwTie, emptySet()).source)
        assertEquals("", mergeDuplicateStoredEntry(gwTie, unknownRow, emptySet()).source)
        assertEquals("telegram", mergeDuplicateStoredEntry(unknownRow, telegramRow, emptySet()).source)
        assertEquals("telegram", mergeDuplicateStoredEntry(telegramRow, unknownRow, emptySet()).source)

        // H1 (R33): unrefreshed fork rows sharing parent's sessionId must never poison the compressed parent row.
        val oldKey = profileSessionKey(profile, "old")
        val parentRow =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, oldKey),
                title = "Parent",
                startedAt = 10L,
                running = false,
                storedSessionId = parentKey,
                lineageRootId = oldKey,
                source = "gateway",
            )
        val unrefreshedBranched =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, childKey),
                title = "Fork",
                startedAt = 12L,
                running = false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val unrefreshedRowIdOnly =
            unrefreshedBranched.copy(
                branchedFrom = null,
                forkAfterRowId = 7L,
            )
        for (forkRow in listOf(unrefreshedBranched, unrefreshedRowIdOnly)) {
            val dir = SessionDirectory(stored = listOf(parentRow, forkRow))
            val keys = sessionForkChildKeys(listOf(parentRow, forkRow).asSequence(), emptyList())
            val parents = sessionForkParentMap(listOf(parentRow, forkRow).asSequence(), emptyList())
            assertFalse(parentKey in keys)
            assertTrue(childKey in keys)
            val idx = SessionIdentityIndex.from(dir)
            assertFalse(idx.isFork(parentRow))
            assertTrue(oldKey in parentRow.routingKeys(keys, parents))
            assertNotNull(idx.findDirectoryEntry(profile, "old"))
            val parentEditor =
                SessionState("p-ed").apply {
                    botProfile = profile
                    sessionId = "old"
                    storedSessionId = "parent"
                }
            assertFalse(idx.crossesForkBoundary(parentEditor))
            val unavail =
                collectUnavailableSessionKeys(
                    sessions = emptyList(),
                    directory = dir,
                    sid = parentKey,
                    forkChildKeys = keys,
                    archivedEntries = emptyList(),
                    forkParentsByChild = parents,
                )
            assertTrue(oldKey in unavail)
            assertFalse(childKey in unavail)
        }

        // M1 (R33): ProfileMissing clears botProfile/readingPosition/subagentWatchJob;
        // localArchive collision with nativePending preserves pending checkpoint;
        // unknown source colliding onto Archived clears sourceChannel.
        val profileTarget =
            SessionState("m1-pm").apply {
                botProfile = profile
                sessionId = "m1-pm"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
                readingPosition = ChatReadingPosition(emptyList(), 0)
                subagentWatchJob = kotlinx.coroutines.Job()
            }
        val pmJob = requireNotNull(profileTarget.subagentWatchJob)
        assertTrue(mergeColdStartCollisionPolicy(profileTarget, SavedSession("m1-pm", botProfile = null)))
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing), profileTarget.writePolicy)
        assertNull(profileTarget.botProfile)
        assertNull(profileTarget.readingPosition)
        assertTrue(pmJob.isCancelled)

        val pendingCheckpoint = NativeCheckpoint(epoch = "ep-1", firstSequence = 1L)
        val pendingTarget =
            SessionState("m1-pend").apply {
                botProfile = profile
                sessionId = "m1-pend"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
                nativePending = pendingCheckpoint
            }
        assertTrue(mergeColdStartCollisionPolicy(pendingTarget, SavedSession("m1-pend", botProfile = profile, localArchive = true)))
        assertFalse(pendingTarget.placeholderSid)
        assertEquals(SessionWritePolicy.PendingSourceVerification, pendingTarget.writePolicy)
        val pendingRow = sessionRowsForPersist(listOf(pendingTarget.key), mapOf(pendingTarget.key to pendingTarget)).single()
        val pendingReopened = requireNotNull(decodeSavedSession(encodeSavedSession(pendingRow)))
        assertFalse(pendingReopened.localArchive)
        assertNotNull(pendingReopened.nativePending)

        val archGw =
            SessionState("m1-arch").apply {
                botProfile = profile
                sessionId = "m1-arch"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            }
        val unknownColl = SavedSession("m1-arch", botProfile = profile, sourceChannel = "", sourceUnverified = false)
        assertTrue(mergeColdStartCollisionPolicy(archGw, unknownColl))
        assertNull(archGw.sourceChannel)
        assertFalse(mergeColdStartCollisionPolicy(archGw, unknownColl))

        // L5 (R33): mergeResolvedAliasShell refuses merge when either side is permanently read-only.
        val aliasState = ChatState()
        try {
            val aliasRouter =
                DirectorySessionRouter(
                    state = aliasState,
                    archivedEntries = { emptyList() },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { true },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { _, _ -> false },
                )
            val dupRo =
                SessionState("l5-dup").apply {
                    botProfile = profile
                    sessionId = "l5"
                    storedSessionId = "l5"
                    writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable)
                }
            val survOk =
                SessionState("l5-surv").apply {
                    botProfile = profile
                    sessionId = "l5"
                    storedSessionId = "l5"
                    writePolicy = SessionWritePolicy.Writable
                }
            aliasState.sessions[dupRo.key] = dupRo
            aliasState.sessions[survOk.key] = survOk
            assertNull(aliasRouter.mergeResolvedAliasShell(dupRo, survOk).removedDuplicateKey)
            assertNull(aliasRouter.mergeResolvedAliasShell(survOk, dupRo).removedDuplicateKey)
        } finally {
            aliasState.dispose()
        }

        // H2 (R34): applyMergedDirectorySource keeps external dominance and clears direct source on unknown directory entry.
        val extState =
            SessionState("h2-ext").apply {
                botProfile = profile
                sessionId = "h2-ext"
                sourceChannel = "telegram"
            }
        extState.applyMergedDirectorySource(DirectorySession("h2-ext", setOf("h2-ext"), "GW", 10L, false, source = "gateway"))
        assertEquals("telegram", extState.sourceChannel)
        val gwState =
            SessionState("h2-gw").apply {
                botProfile = profile
                sessionId = "h2-gw"
                sourceChannel = "gateway"
            }
        gwState.applyMergedDirectorySource(DirectorySession("h2-gw", setOf("h2-gw"), "Unk", 10L, false, source = ""))
        assertNull(gwState.sourceChannel)
        gwState.applyMergedDirectorySource(DirectorySession("h2-gw", setOf("h2-gw"), "TG", 10L, false, source = "telegram"))
        assertEquals("telegram", gwState.sourceChannel)

        // M3 (R34): forkQuarantined + archived preserves archived=true AND forkQuarantined=true across persist/reopen.
        val qArch =
            SessionState("m3-qa").apply {
                botProfile = profile
                sessionId = "m3-qa"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                archivedKnown = true
            }
        qArch.applyQuarantinedWritePolicy()
        assertEquals(SessionWritePolicy.PendingSourceVerification, qArch.writePolicy)
        val qArchRow = sessionRowsForPersist(listOf(qArch.key), mapOf(qArch.key to qArch)).single()
        val qArchReopened = requireNotNull(decodeSavedSession(encodeSavedSession(qArchRow)))
        assertTrue(qArchReopened.forkQuarantined)
        assertTrue(qArchReopened.archived)

        // L8 (R34): forkAfterRowId-only nested fork on a fork parent keeps parent's storedSessionId non-ambiguous.
        val nestedKey = profileSessionKey(profile, "nested")
        val parentFork =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "ParentFork",
                startedAt = 10L,
                running = false,
                storedSessionId = childKey,
                branchedFrom = "parent",
                source = "gateway",
            )
        val nestedFork =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey, nestedKey),
                title = "NestedFork",
                startedAt = 12L,
                running = false,
                storedSessionId = nestedKey,
                forkAfterRowId = 9L,
                source = "gateway",
            )
        val nestedIdx = SessionIdentityIndex.from(SessionDirectory(stored = listOf(parentFork, nestedFork)))
        val nestedParents = sessionForkParentMap(listOf(parentFork, nestedFork).asSequence(), emptyList())
        assertEquals(parentFork, nestedIdx.findDirectoryEntry(profile, "child"))
        assertEquals(
            nestedFork.normalizedForForks(nestedIdx.forkChildKeys, nestedParents),
            nestedIdx.findDirectoryEntry(profile, "nested"),
        )

        // L9 (R34): ShelvedSession encode/decode round-trips deletionLineage, branchedFrom, and forkAfterRowId.
        val shelvedFork =
            ShelvedSession(
                id = "shelf:fork",
                title = "ForkShelf",
                shelf = SessionShelf.Pinned,
                entry =
                    DirectorySession(
                        sessionId = childKey,
                        aliases = setOf(childKey),
                        title = "ForkShelf",
                        startedAt = 15L,
                        running = false,
                        storedSessionId = childKey,
                        lineageRootId = childKey,
                        source = "gateway",
                        branchedFrom = "parent",
                        forkAfterRowId = 5L,
                        deletionLineage = setOf(parentKey),
                    ),
                isFork = true,
            )
        val decodedShelf = requireNotNull(ShelvedSession.decode(shelvedFork.id, shelvedFork.encode()))
        assertEquals("parent", decodedShelf.entry?.branchedFrom)
        assertEquals(5L, decodedShelf.entry?.forkAfterRowId)
        assertEquals(setOf(parentKey), decodedShelf.entry?.deletionLineage)

        // L3 (R35): explicit JSON null for forkAfterRowId decodes as null, never 0L.
        val nullForkJson =
            JSONObject(shelvedFork.encode())
                .put("forkAfterRowId", JSONObject.NULL)
                .toString()
        assertNull(requireNotNull(ShelvedSession.decode("shelf:null-fork", nullForkJson)).entry?.forkAfterRowId)
        val badForkJson =
            JSONObject(shelvedFork.encode())
                .put("forkAfterRowId", "abc")
                .toString()
        assertNull(requireNotNull(ShelvedSession.decode("shelf:bad-fork", badForkJson)).entry?.forkAfterRowId)

        // H1/L13 (R36): archive-first collision replaces task fields atomically and clears stale archive-only error.
        val archFirst =
            SessionState("h1-r35").apply {
                botProfile = profile
                sessionId = "h1-r35"
                placeholderSid = true
                lastCreateKey = "old-key"
                pendingText = "old-text"
                historyError = "此旧任务已保存在本机，无法核对发送结果"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly)
            }
        val incomingCk =
            SavedSession(
                sid = "h1-r35",
                botProfile = profile,
                createKey = "ck-r35",
                pendingText = "hold me",
                nativePending = NativeCheckpoint("a".repeat(32), 2L, "adm-r35", maybeAccepted = true),
                desktopUnconfirmed = true,
                directoryLegacy = true,
                sourceChannel = "gateway",
            )
        assertTrue(mergeColdStartCollisionPolicy(archFirst, incomingCk))
        assertFalse(archFirst.placeholderSid)
        assertNull(archFirst.historyError)
        assertEquals(SessionWritePolicy.PendingSourceVerification, archFirst.writePolicy)
        assertEquals("ck-r35", archFirst.lastCreateKey)
        assertEquals("hold me", archFirst.pendingText)
        assertNotNull(archFirst.nativePending)
        assertTrue(archFirst.desktopUnconfirmed && archFirst.directoryLegacy)
        val archFirstRow = sessionRowsForPersist(listOf(archFirst.key), mapOf(archFirst.key to archFirst)).single()
        val archFirstReopened = requireNotNull(decodeSavedSession(encodeSavedSession(archFirstRow)))
        assertFalse(archFirstReopened.localArchive)
        assertNotNull(archFirstReopened.nativePending)

        // L5 (R35): deterministic external channel tie-break in mergeColdStartCollisionPolicy.
        val extA =
            SessionState("l5-a").apply {
                botProfile = profile
                sessionId = "l5-a"
                sourceChannel = "telegram"
            }
        val extB =
            SessionState("l5-b").apply {
                botProfile = profile
                sessionId = "l5-b"
                sourceChannel = "discord"
            }
        mergeColdStartCollisionPolicy(extA, SavedSession("l5-a", botProfile = profile, sourceChannel = "discord"))
        mergeColdStartCollisionPolicy(extB, SavedSession("l5-b", botProfile = profile, sourceChannel = "telegram"))
        assertEquals("discord", extA.sourceChannel)
        assertEquals("discord", extB.sourceChannel)

        // H2 (R35): mergeResolvedAliasShell guards denied/checkpoint duplicates and merges restrictions onto survivor.
        val h2State = ChatState()
        try {
            var deniedKey: String? = null
            val h2Router =
                DirectorySessionRouter(
                    state = h2State,
                    archivedEntries = { emptyList() },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { true },
                    canListSessions = { true },
                    isSessionDenied = { it.key == deniedKey },
                    isPhysicalDenied = { _, _ -> false },
                )
            val surv =
                SessionState("h2-surv").apply {
                    botProfile = profile
                    sessionId = "h2-id"
                    storedSessionId = "h2-id"
                    sourceChannel = "gateway"
                    writePolicy = SessionWritePolicy.Writable
                }
            val dupObs =
                SessionState("h2-obs").apply {
                    botProfile = profile
                    sessionId = "h2-id"
                    storedSessionId = "h2-id"
                    observedNative = NativeCheckpoint("b".repeat(32), 1L)
                }
            val dupDenied =
                SessionState("h2-den").apply {
                    botProfile = profile
                    sessionId = "h2-id"
                    storedSessionId = "h2-id"
                }
            val dupDesk =
                SessionState("h2-desk").apply {
                    botProfile = profile
                    sessionId = "h2-id"
                    storedSessionId = "h2-id"
                    desktopUnconfirmed = true
                }
            val dupExt =
                SessionState("h2-ext-dup").apply {
                    botProfile = profile
                    sessionId = "h2-id"
                    storedSessionId = "h2-id"
                    sourceChannel = "telegram"
                    archivedKnown = true
                    directoryLegacy = true
                    writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                }
            deniedKey = dupDenied.key
            h2State.sessions[surv.key] = surv
            h2State.sessions[dupObs.key] = dupObs
            h2State.sessions[dupDenied.key] = dupDenied
            h2State.sessions[dupDesk.key] = dupDesk
            h2State.sessions[dupExt.key] = dupExt
            assertNull(h2Router.mergeResolvedAliasShell(dupObs, surv).removedDuplicateKey)
            assertNull(h2Router.mergeResolvedAliasShell(dupDenied, surv).removedDuplicateKey)
            assertNull(h2Router.mergeResolvedAliasShell(dupDesk, surv).removedDuplicateKey)
            assertEquals(dupExt.key, h2Router.mergeResolvedAliasShell(dupExt, surv).removedDuplicateKey)
            assertTrue(surv.archivedKnown)
            assertTrue(surv.directoryLegacy)
            assertEquals("telegram", surv.sourceChannel)
            assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), surv.writePolicy)

            // M1 (R35): unknown directory source clears cached direct source and returns PendingSourceVerification.
            val m1Local =
                SessionState("m1-unk").apply {
                    botProfile = profile
                    sessionId = "m1-unk"
                    storedSessionId = "m1-unk"
                    sourceChannel = "gateway"
                    writePolicy = SessionWritePolicy.Writable
                }
            val unkEntry =
                DirectorySession(
                    sessionId = profileSessionKey(profile, "m1-unk"),
                    aliases = setOf(profileSessionKey(profile, "m1-unk")),
                    title = "Unk",
                    startedAt = 10L,
                    running = false,
                    storedSessionId = profileSessionKey(profile, "m1-unk"),
                    source = "",
                )
            h2State.sessions[m1Local.key] = m1Local
            h2State.directory = SessionDirectory(stored = listOf(unkEntry))
            h2Router.syncDirectoryWritePolicies(listOf(unkEntry))
            assertNull(m1Local.sourceChannel)
            assertEquals(SessionWritePolicy.PendingSourceVerification, m1Local.writePolicy)
        } finally {
            h2State.dispose()
        }

        // M4 (R35): link-only fork with distinct alias protects child from parent 404 eviction;
        // forkAfterRowId-only fork with absent parent row does not poison parent key.
        val childAliasKey = profileSessionKey(profile, "child-alias")
        val linkOnlyAlias =
            DirectorySession(
                sessionId = childAliasKey,
                aliases = setOf(childAliasKey, childKey),
                title = "LinkAlias",
                startedAt = 12L,
                running = false,
                storedSessionId = childKey,
                source = "gateway",
            )
        val linkParent =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, childAliasKey),
                title = "LinkParent",
                startedAt = 10L,
                running = false,
                storedSessionId = parentKey,
                source = "gateway",
            )
        val linkSet = listOf(SessionForkLink(parentKey, childKey, "LinkParent", "LinkAlias"))
        val linkKeys = sessionForkChildKeys(listOf(linkParent, linkOnlyAlias).asSequence(), linkSet)
        assertTrue(childAliasKey in linkKeys)
        val linkUnavail =
            collectUnavailableSessionKeys(
                sessions = emptyList(),
                directory = SessionDirectory(stored = listOf(linkParent, linkOnlyAlias)),
                sid = parentKey,
                forkChildKeys = linkKeys,
                archivedEntries = emptyList(),
                forkParentsByChild = sessionForkParentMap(listOf(linkParent, linkOnlyAlias).asSequence(), linkSet),
            )
        assertFalse(childKey in linkUnavail)
        assertFalse(childAliasKey in linkUnavail)

        val orphanRowIdFork =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, childKey),
                title = "OrphanRowId",
                startedAt = 12L,
                running = false,
                storedSessionId = childKey,
                forkAfterRowId = 3L,
                source = "gateway",
            )
        val orphanKeys = sessionForkChildKeys(listOf(orphanRowIdFork).asSequence(), emptyList())
        assertTrue(childKey in orphanKeys)
        assertFalse(parentKey in orphanKeys)
        val orphanNormalized = orphanRowIdFork.normalizedForForks(orphanKeys)
        assertEquals(childKey, orphanNormalized.sessionId)
        assertTrue(parentKey in orphanNormalized.deletionLineage)
        assertTrue(sessionCrossesForkBoundary(setOf(parentKey, childKey), orphanKeys, listOf(orphanRowIdFork)))
        val orphanIdx = SessionIdentityIndex.from(SessionDirectory(stored = listOf(orphanRowIdFork)))
        assertNull(orphanIdx.findDirectoryEntry(profile, "parent"))
        val orphanUnavail =
            collectUnavailableSessionKeys(
                sessions = emptyList(),
                directory = SessionDirectory(stored = listOf(orphanRowIdFork)),
                sid = parentKey,
                forkChildKeys = orphanKeys,
                archivedEntries = emptyList(),
            )
        assertFalse(childKey in orphanUnavail)
    }

    @Test
    fun syncDirectoryWritePoliciesUsesMergedSourceAcrossDuplicateAndArchivedRows() {
        val profile = "alpha"
        val unkId = profileSessionKey(profile, "dup-unk")
        val extId = profileSessionKey(profile, "dup-ext")
        val unkLocal =
            state.trackSession("dup-unk", profile).apply {
                storedSessionId = "dup-unk"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
            }
        val extLocal =
            state.trackSession("dup-ext", profile).apply {
                storedSessionId = "dup-ext"
                sourceChannel = "gateway"
                writePolicy = SessionWritePolicy.Writable
            }
        val unkArchived = DirectorySession(unkId, setOf(unkId), "Unk", 10L, false, storedSessionId = unkId, archived = true, source = "")
        val unkActive = DirectorySession(unkId, setOf(unkId), "Unk", 20L, false, storedSessionId = unkId, source = "gateway")
        val extArchived =
            DirectorySession(extId, setOf(extId), "Ext", 10L, false, storedSessionId = extId, archived = true, source = "telegram")
        val extActive = DirectorySession(extId, setOf(extId), "Ext", 20L, false, storedSessionId = extId, source = "gateway")
        state.directory = SessionDirectory(stored = listOf(unkActive, extActive))
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { listOf(unkArchived, extArchived) },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        router.syncDirectoryWritePolicies(listOf(unkArchived, unkActive, extArchived, extActive))
        assertNull(unkLocal.sourceChannel)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), unkLocal.writePolicy)
        assertEquals("telegram", extLocal.sourceChannel)
        assertEquals(SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived), extLocal.writePolicy)
    }

    @Test
    fun linearLineageCanonicalEntryPreservesOlderRestrictiveSourceArchivedAndDeletionLineage() {
        val profile = "alpha"
        val rootKey = profileSessionKey(profile, "lin-root")
        val tipKey = profileSessionKey(profile, "lin-tip")
        val oldRoot =
            DirectorySession(rootKey, setOf(rootKey), "Root", 10L, false, storedSessionId = rootKey, archived = true, source = "telegram")
        val newTip =
            DirectorySession(
                tipKey,
                setOf(tipKey),
                "Tip",
                20L,
                false,
                storedSessionId = tipKey,
                lineageRootId = rootKey,
                source = "gateway",
            )
        val index = SessionIdentityIndex.from(SessionDirectory(stored = listOf(oldRoot, newTip)))
        assertTrue(index.isArchivedKey(tipKey))
        val tipSession = state.trackSession("lin-tip", profile).apply { storedSessionId = "lin-tip" }
        val merged = requireNotNull(index.findDirectoryEntry(tipSession))
        assertEquals("telegram", merged.source)
        assertTrue(merged.archived)
        assertTrue(rootKey in merged.deletionLineage)
        assertTrue(tipKey in merged.deletionLineage)

        val unkRootKey = profileSessionKey(profile, "unk-root")
        val unkTipKey = profileSessionKey(profile, "unk-tip")
        val unkOld = DirectorySession(unkRootKey, setOf(unkRootKey), "U1", 10L, false, storedSessionId = unkRootKey, source = "")
        val unkNew =
            DirectorySession(
                unkTipKey,
                setOf(unkTipKey),
                "U2",
                20L,
                false,
                storedSessionId = unkTipKey,
                lineageRootId = unkRootKey,
                source = "gateway",
            )
        val unkIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOf(unkOld, unkNew)))
        val unkSession = state.trackSession("unk-tip", profile).apply { storedSessionId = "unk-tip" }
        val unkMerged = requireNotNull(unkIndex.findDirectoryEntry(unkSession))
        assertEquals("", unkMerged.source)
        assertTrue(unkMerged.isUnknownSource)

        for (rows in listOf(listOf(oldRoot, newTip), listOf(newTip, oldRoot))) {
            val recent = LinkedHashMap<String, DirectorySession>()
            rows.forEach { recent.putRecent(it) }
            val folded = recent.values.single()
            assertEquals("telegram", folded.source)
            assertTrue(folded.archived)
            assertFalse(folded.running)
            assertTrue(rootKey in folded.deletionLineage)
            assertTrue(tipKey in folded.deletionLineage)
        }
        for (rows in listOf(listOf(unkOld, unkNew), listOf(unkNew, unkOld))) {
            val recent = LinkedHashMap<String, DirectorySession>()
            rows.forEach { recent.putRecent(it) }
            val folded = recent.values.single()
            assertEquals("", folded.source)
            assertTrue(folded.isUnknownSource)
        }
    }

    @Test
    fun planWorkspaceOpenRecomputesIndexAfterBeforeOpenMutatesDirectory() {
        val profile = "alpha"
        val key = profileSessionKey(profile, "s1")
        val router =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = { true },
                canListSessions = { true },
                isSessionDenied = { false },
                isPhysicalDenied = { _, _ -> false },
            )
        val plan =
            requireNotNull(
                router.planWorkspaceOpen(
                    "s1",
                    profile,
                    sourceHint = "gateway",
                    beforeOpen = { _, _ ->
                        val ext = DirectorySession(key, setOf(key), "Ext", 20L, false, storedSessionId = key, source = "telegram")
                        state.directory = SessionDirectory(stored = listOf(ext))
                        true
                    },
                ),
            )
        assertEquals(ReadOnlyReason.ExternalChannel, (plan.policy as? SessionWritePolicy.ReadOnly)?.reason)
        assertEquals("telegram", plan.session.sourceChannel)
    }

    @Test
    fun putRecentMergeDuplicatePreservesForkEvidenceFiltersChildAliasesAndShelvedRejectsBadRowId() {
        val profile = "alpha"
        val parentKey = profileSessionKey(profile, "parent-mr")
        val childKey = profileSessionKey(profile, "child-mr")
        val forkRow =
            DirectorySession(
                sessionId = childKey,
                aliases = setOf(childKey),
                title = "ForkOld",
                startedAt = 10L,
                running = false,
                storedSessionId = childKey,
                lineageRootId = childKey,
                branchedFrom = "parent-mr",
                forkAfterRowId = 4L,
                source = "gateway",
            )
        val unflaggedNewer =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, childKey),
                title = "ForkNew",
                startedAt = 20L,
                running = false,
                storedSessionId = childKey,
                lineageRootId = parentKey,
                source = "gateway",
            )
        val forkKeys = setOf(childKey)
        for (rows in listOf(listOf(forkRow, unflaggedNewer), listOf(unflaggedNewer, forkRow))) {
            val recent = LinkedHashMap<String, DirectorySession>()
            rows.forEach { recent.putRecent(it, forkKeys) }
            val merged = recent.values.single()
            assertEquals("parent-mr", merged.branchedFrom)
            assertEquals(4L, merged.forkAfterRowId)
            assertEquals(childKey, merged.lineageRootId)
            assertEquals(childKey, merged.sessionId)
            assertFalse(parentKey in merged.aliases)
        }

        val parentA =
            DirectorySession(
                sessionId = parentKey,
                aliases = setOf(parentKey, childKey, ""),
                title = "ParentA",
                startedAt = 10L,
                running = false,
                storedSessionId = parentKey,
                source = "gateway",
            )
        val parentB = parentA.copy(title = "ParentB", startedAt = 20L)
        val parentRecent = LinkedHashMap<String, DirectorySession>()
        parentRecent.putRecent(parentA, forkKeys)
        parentRecent.putRecent(parentB, forkKeys)
        val parentMerged = parentRecent.values.single()
        assertFalse(childKey in parentMerged.aliases)
        assertFalse("" in parentMerged.aliases)

        val baseShelf = ShelvedSession("shelf:bad-row", "BadRow", SessionShelf.Pinned, forkRow, isFork = true)
        for (bad in listOf<Any>(0, -1, 1.5)) {
            val json =
                JSONObject(baseShelf.encode())
                    .put("forkAfterRowId", bad)
                    .toString()
            assertNull(requireNotNull(ShelvedSession.decode("shelf:bad-row", json)).entry?.forkAfterRowId)
        }
        val goodJson =
            JSONObject(baseShelf.encode())
                .put("forkAfterRowId", 3)
                .toString()
        assertEquals(3L, requireNotNull(ShelvedSession.decode("shelf:bad-row", goodJson)).entry?.forkAfterRowId)
    }

    @Test
    fun mergeSidebarAllItemsUsesDeterministicExternalSourceAcrossOrders() {
        val profile = "alpha"
        val key = profileSessionKey(profile, "ext-sym")
        val tgDir = DirectorySession(key, setOf(key), "Sym", 20L, false, storedSessionId = key, source = "telegram")
        val dcDir = DirectorySession(key, setOf(key), "Sym", 10L, false, storedSessionId = key, archived = true, source = "discord")
        val tgItem =
            SessionSidebarItem(
                key = "remote:$key",
                title = "Sym",
                status = null,
                selected = false,
                lastActiveAt = 20L,
                onSelect = {},
                directoryEntry = tgDir,
                sessionIds = setOf(key),
                profileName = profile,
                sourceChannel = "telegram",
            )
        val dcItem =
            SessionSidebarItem(
                key = "archived:$key",
                title = "Sym",
                status = "只读",
                selected = false,
                lastActiveAt = 10L,
                onSelect = {},
                directoryEntry = dcDir,
                sessionIds = setOf(key),
                profileName = profile,
                cloudArchived = true,
                sourceChannel = "discord",
            )
        val orders = listOf(listOf(tgItem) to listOf(dcItem), listOf(dcItem) to listOf(tgItem))
        for ((recent, archived) in orders) {
            val merged = mergeSidebarAllItems(recent, emptyList(), archived)
            assertEquals(1, merged.size)
            val single = merged.single()
            assertEquals("discord", single.sourceChannel)
            assertEquals("discord", single.directoryEntry?.source)
        }
    }

    @Test
    fun isArchivedKeyResolvesSplitLineageAliasAndCanonicalMergeExcludesForkChildKeys() {
        val profile = "alpha"
        val root = profileSessionKey(profile, "root")
        val oldAlias = profileSessionKey(profile, "old-alias")
        val newerAlias = profileSessionKey(profile, "newer-alias")
        val olderTip = profileSessionKey(profile, "older-tip")
        val childFork = profileSessionKey(profile, "child-fork")

        val archivedRoot =
            DirectorySession(
                sessionId = oldAlias,
                aliases = setOf(root, oldAlias, childFork),
                title = "Root",
                startedAt = 10L,
                running = false,
                lastActiveAt = 10L,
                storedSessionId = root,
                lineageRootId = root,
                archived = true,
                source = "gateway",
            )
        val newerLineage =
            DirectorySession(
                sessionId = olderTip,
                aliases = setOf(root, olderTip, newerAlias, childFork),
                title = "Root Updated",
                startedAt = 20L,
                running = false,
                lastActiveAt = 20L,
                storedSessionId = olderTip,
                lineageRootId = root,
                archived = false,
                source = "gateway",
            )
        val forkEntry =
            DirectorySession(
                sessionId = childFork,
                aliases = setOf(childFork),
                title = "Fork",
                startedAt = 25L,
                running = false,
                lastActiveAt = 25L,
                storedSessionId = childFork,
                branchedFrom = "root",
                archived = false,
                source = "gateway",
            )
        val index =
            SessionIdentityIndex.from(
                SessionDirectory(stored = listOf(archivedRoot, newerLineage, forkEntry)),
            )
        // R38 M2: non-stored aliases owned by the merged archived lineage resolve via canonicalByQualifiedKey.
        assertTrue(index.isArchivedKey(oldAlias))
        assertTrue(index.isArchivedKey(newerAlias))
        // Fork child must remain isolated and NOT inherit parent's archived flag or canonical aliases.
        assertFalse(index.isArchivedKey(childFork))
        assertFalse(childFork in requireNotNull(index.findDirectoryEntry(profile, "root")).aliases)

        // Single-entry non-fork lineage keeps raw entry verbatim while routingKeys isolates fork children.
        val solo = profileSessionKey(profile, "solo")
        val soloEntry =
            DirectorySession(
                sessionId = solo,
                aliases = setOf(solo, childFork),
                title = "Solo",
                startedAt = 30L,
                running = false,
                lastActiveAt = 30L,
                storedSessionId = solo,
                lineageRootId = solo,
                archived = false,
                source = "gateway",
            )
        val soloIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOf(soloEntry, forkEntry)))
        assertFalse(soloIndex.isArchivedKey(childFork))
        assertTrue(soloIndex.canonicalKey(soloEntry) != soloIndex.canonicalKey(forkEntry))
        assertEquals(childFork, soloIndex.findDirectoryEntry(profile, "child-fork")?.storedSessionId)
    }

    @Test
    fun canMutateDraftReferencesHonorsPreviewUnavailable() {
        val session = state.trackSession("ref-guard", "alpha", fromNativeCreate = true)
        assertTrue(session.canMutateDraftReferences())
        session.previewUnavailable = true
        assertFalse(session.canMutateDraftReferences())
    }
}
