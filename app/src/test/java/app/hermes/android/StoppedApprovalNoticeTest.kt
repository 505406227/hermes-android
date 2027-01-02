package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StoppedApprovalNoticeTest {
    private enum class StopMode { STOP_SENT, STOP_UNKNOWN, NATIVE_STOPPING }

    private val profile = "lab"
    private val origin = "https://example.invalid/".toHttpUrl()
    private val serverOrigin = origin.toString().trimEnd('/')

    private fun approvalPart(
        requestId: String,
        expiresAt: Long? = null,
    ) = Part.Approval(
        requestId = requestId,
        command = "private command",
        description = "private description",
        choices = listOf("once", "deny"),
        expiresAt = expiresAt,
    )

    private fun clarifyPart(
        requestId: String,
        expiresAt: Long? = null,
    ) = Part.Clarify(
        requestId = requestId,
        questions = listOf(ClarifyQuestion("q1", "Continue?", listOf("yes", "no"), multiSelect = false)),
        batch = false,
        expiresAt = expiresAt,
    )

    private fun configureLiveTurn(
        session: SessionState,
        sid: String,
        admissionId: String = "adm-$sid",
        generation: Long = 1L,
        submission: String = "sub-$sid",
        epoch: String = "epoch-$sid",
        parts: List<Part> = listOf(approvalPart("req-$sid")),
    ): LiveTurn {
        val checkpoint =
            NativeCheckpoint(
                epoch = epoch,
                firstSequence = 0L,
                admissionId = admissionId,
                maybeAccepted = true,
            )
        val stream = NativeTurnStream(checkpoint).apply { bind(admissionId, generation) }
        val turn =
            LiveTurn(submission).apply {
                native = stream
                this.parts = parts
            }
        session.botProfile = profile
        session.sessionId = sid
        session.lastCreateKey = submission
        session.nativePending = checkpoint
        session.live = turn
        return turn
    }

    private fun nativeSession(
        key: String,
        sid: String,
        parts: List<Part> = listOf(approvalPart("req-$sid")),
    ): SessionState =
        SessionState(key).also { session ->
            configureLiveTurn(session, sid = sid, parts = parts)
        }

    private fun applyStopMode(
        session: SessionState,
        turn: LiveTurn,
        mode: StopMode,
    ) {
        when (mode) {
            StopMode.STOP_SENT -> {
                val record = requireNotNull(StopRecord.capture(session, turn))
                session.feedback.report(SessionIssue.Stop, STOP_SENT, record.key(), stopDispatched = true)
            }
            StopMode.STOP_UNKNOWN -> {
                val record = requireNotNull(StopRecord.capture(session, turn))
                session.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, record.key())
            }
            StopMode.NATIVE_STOPPING -> {
                requireNotNull(turn.native).stopping = true
            }
        }
    }

    private fun sidebarRow(sid: String): SessionSidebarItem {
        val scoped = profileSessionKey(profile, sid)
        val entry =
            DirectorySession(
                sessionId = scoped,
                aliases = setOf(scoped),
                title = "Session $sid",
                startedAt = 1_000L,
                running = true,
                lastActiveAt = 1_000L,
            )
        return SessionSidebarItem(
            key = scoped,
            title = "Session $sid",
            status = null,
            selected = false,
            lastActiveAt = 1_000L,
            onSelect = {},
            directoryEntry = entry,
            sessionIds = setOf(scoped),
            profileName = profile,
        )
    }

    private fun withTaskAccessFixture(
        block: (
            state: ChatState,
            access: TaskAccess,
            sprint: SprintWorkspaceController,
            account: String,
        ) -> Unit,
    ) {
        Dispatchers.setMain(Dispatchers.Unconfined)
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile)) },
                dispatcher = Dispatchers.Unconfined,
            )
        val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
        val auth =
            HermesNativeAuth(
                origin,
                client,
                object : NativeCredentialStore {
                    override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                    override fun write(credentials: NativeCredentials?) = error("No credential writes")
                },
            )
        val api = Api(origin, client, auth)
        val account = requireNotNull(api.taskAccountKey())
        var state: ChatState? = null
        try {
            runBlocking { profiles.refreshDirectory() }
            val chatState =
                ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply {
                    logged = true
                }
            state = chatState
            val sprint =
                SprintWorkspaceController(
                    OfflineComposerFixture(),
                    api,
                    account,
                    chatState.appScope,
                    { chatState.authGeneration },
                    { chatState.logged },
                )
            val access = TaskAccess(api, chatState, profiles, sprint)
            block(chatState, access, sprint, account)
        } finally {
            state?.appScope?.cancel()
            profiles.close()
            api.deactivate()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun stoppedModesSuppressPromptNoticesCancelPostedTokenAndKeepOtherSessionActive() {
        for (mode in StopMode.entries) {
            val a = nativeSession("a", "session-a", parts = listOf(approvalPart("req-a"), clarifyPart("clr-a")))
            val b = nativeSession("b", "session-b", parts = listOf(approvalPart("req-b")))
            val published = mutableListOf<String>()
            val removed = mutableListOf<String>()
            val tokensA = mutableListOf<String>()
            val tokensB = mutableListOf<String>()
            val queue =
                PromptNoticeQueue(
                    publish = { token, notice ->
                        published += token
                        when (notice.target.sessionKey) {
                            "a" -> tokensA += token
                            "b" -> tokensB += token
                        }
                        true
                    },
                    cancel = { token -> removed += token },
                )

            fun active() = privatePromptNotices(listOf(a, b), { true }, { _, _ -> false })

            // Establish empty baseline, then deliver both A (approval + clarify) and B (approval) in background.
            queue.refresh(emptySet(), background = false)
            queue.refresh(active(), background = true)
            assertEquals(3, published.size)
            assertEquals(2, tokensA.size)
            assertEquals(1, tokensB.size)
            val tokenB = tokensB.single()
            assertTrue(removed.isEmpty())

            // Stop A: all posted notifications for A cancel immediately and never re-notify.
            applyStopMode(a, requireNotNull(a.live), mode)
            val afterStop = active()
            assertEquals(listOf("b"), afterStop.map { it.target.sessionKey })
            assertEquals(listOf("approval:req-b"), afterStop.map { it.target.section })
            queue.refresh(afterStop, background = true)
            assertEquals(tokensA.toSet(), removed.toSet())
            assertEquals(tokensA.size, removed.size)
            assertFalse(tokenB in removed)
            assertEquals("b", queue.take(tokenB, afterStop)?.target?.sessionKey)
            assertTrue(tokensA.all { queue.take(it, afterStop) == null })

            // A brand-new queue observing stopped A + active B emits ONLY B.
            val freshPublished = mutableListOf<String>()
            val freshQueue =
                PromptNoticeQueue(
                    publish = { _, notice ->
                        freshPublished += notice.target.sessionKey
                        true
                    },
                    cancel = {},
                )
            freshQueue.refresh(emptySet(), background = false)
            freshQueue.refresh(afterStop, background = true)
            freshQueue.refresh(afterStop, background = true)
            assertEquals(listOf("b"), freshPublished)

            // ActionInbox skips stopped A's approval and clarification, emitting only B.
            val directory =
                SessionDirectory(
                    stored =
                        listOfNotNull(
                            sidebarRow("session-a").directoryEntry,
                            sidebarRow("session-b").directoryEntry,
                        ),
                    activities = mapOf(profileSessionKey(profile, "session-a") to NativeSessionActivity.Waiting),
                )
            val inbox =
                privateInboxItems(
                    listOf(a, b),
                    directory,
                    { _, _ -> false },
                    { true },
                    resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                )
            assertEquals(1, inbox.size)
            val target = inbox.single().target as InboxTarget.Prompt
            assertEquals("b", target.sessionKey)
            assertEquals("approval:req-b", target.section)
        }
    }

    @Test
    fun stoppedSessionWithoutPromptPartsSuppressesDirectoryWaitingFallback() {
        val a = nativeSession("a", "session-a", parts = emptyList())
        applyStopMode(a, requireNotNull(a.live), StopMode.STOP_SENT)
        val scopedA = profileSessionKey(profile, "session-a")
        val directory =
            SessionDirectory(
                stored = listOfNotNull(sidebarRow("session-a").directoryEntry),
                activities = mapOf(scopedA to NativeSessionActivity.Waiting),
            )
        assertTrue(
            privateInboxItems(
                listOf(a),
                directory,
                { _, _ -> false },
                { true },
                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
            ).isEmpty(),
        )
    }

    @Test
    fun messageRequestsAndSummaryDropStoppedApprovalWhilePreservingTaskResultReview() {
        for (mode in StopMode.entries) {
            val a = nativeSession("a", "session-a", parts = listOf(approvalPart("req-a"), clarifyPart("clr-a")))
            applyStopMode(a, requireNotNull(a.live), mode)
            val resultA =
                TaskResult(
                    source =
                        ResultSource(
                            kind = ResultKind.Native,
                            profile = profile,
                            owner = "session-a",
                            task = "task-a-review",
                            title = "Stopped A",
                            started = 1_000L,
                            storedId = "session-a",
                        ),
                    occurred = 20_000L,
                    label = "已中断",
                    body = "partial output",
                    unread = true,
                    interrupted = true,
                )
            assertTrue(a.messageRequests().isEmpty())
            val summary = privateMessageSummary(sidebarRow("session-a"), a, listOf(resultA), a.messageRequests())
            assertFalse(summary.preview == "等待审批")
            assertNull(summary.waitingKind)
            assertFalse(summary.status == MessageStatus.Waiting)
            assertEquals(1, summary.unread)
            assertTrue(summary.unreadItems.notices.isEmpty())
            assertEquals(setOf(resultA.key), summary.unreadItems.results)
            assertEquals("已中断", summary.preview)
        }
    }

    @Test
    fun staleStopRecordFromPriorTurnDoesNotSuppressNewTurnApproval() {
        val a = SessionState("a")
        val turn1 =
            configureLiveTurn(
                session = a,
                sid = "session-a",
                admissionId = "adm-1",
                generation = 1L,
                submission = "sub-1",
                epoch = "epoch-1",
                parts = listOf(approvalPart("req-old")),
            )
        val staleRecord = requireNotNull(StopRecord.capture(a, turn1))
        a.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, staleRecord.key())
        assertTrue(a.blocksPromptResponses(turn1))

        val turn2 =
            configureLiveTurn(
                session = a,
                sid = "session-a",
                admissionId = "adm-2",
                generation = 2L,
                submission = "sub-2",
                epoch = "epoch-1",
                parts = listOf(approvalPart("req-new")),
            )
        assertFalse(a.blocksPromptResponses(turn2))
        assertEquals(listOf("approval:req-new"), a.messageRequests().map { it.section })
        val notices = privatePromptNotices(listOf(a), { true }, { _, _ -> false })
        assertEquals(listOf("approval:req-new"), notices.map { it.target.section })
        val inbox =
            privateInboxItems(
                listOf(a),
                SessionDirectory(),
                { _, _ -> false },
                { true },
                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
            )
        assertEquals(listOf("approval:req-new"), inbox.map { (it.target as InboxTarget.Prompt).section })
    }

    @Test
    fun liveProgressAndProjectorDropStoppedAndExpiredAttentionWhileKeepingStoppedRunVisible() =
        withTaskAccessFixture { state, access, _, account ->
            val nowMs = System.currentTimeMillis()
            for (mode in StopMode.entries) {
                state.sessions.clear()
                val a = state.trackSession("session-a", profile, fromNativeCreate = true)
                val turnA =
                    configureLiveTurn(
                        session = a,
                        sid = "session-a",
                        parts =
                            listOf(
                                Part.Tool("call-a", "run_shell", "running", "", "", 0L, false),
                                approvalPart("req-a", expiresAt = nowMs + 60_000L),
                                clarifyPart("clr-a", expiresAt = nowMs + 60_000L),
                            ),
                    )
                applyStopMode(a, turnA, mode)

                val b = state.trackSession("session-b", profile, fromNativeCreate = true)
                val turnB =
                    configureLiveTurn(
                        session = b,
                        sid = "session-b",
                        parts = listOf(approvalPart("req-b", expiresAt = nowMs + 60_000L)),
                    )

                val runs =
                    collectLocalAgentRunProgress(
                        sessions = listOf(a, b),
                        allowedProfiles = setOf(profile),
                        activeServerOrigin = serverOrigin,
                        activeAccountId = account,
                        botLabels = mapOf(profile to "Lab"),
                        locateSession = access::locate,
                        isSessionDenied = { false },
                    )
                assertEquals(2, runs.size)
                val runA = runs.single { it.sessionKey == "session-a" }
                val runB = runs.single { it.sessionKey == "session-b" }
                assertFalse(runA.attentionNeeded)
                assertEquals(AgentAttentionKind.NONE, runA.attentionKind)
                assertEquals(AgentLiveStage.TOOL, runA.stage)
                assertEquals(turnA.startedAt.toString(), runA.runKey)
                assertTrue(runB.attentionNeeded)
                assertEquals(AgentAttentionKind.APPROVAL, runB.attentionKind)
                assertEquals(AgentLiveStage.WAITING, runB.stage)

                val projector = AgentProgressProjector(nowEpochSecProvider = { nowMs / 1_000L })
                val spec =
                    projector.project(
                        localRuns = runs,
                        allowedProfiles = setOf(profile),
                        activeServerOrigin = serverOrigin,
                        activeAccountId = account,
                        apiLevel = 34,
                    )
                assertNotNull(spec)
                val projected = requireNotNull(spec)
                assertEquals(2, projected.activeCount)
                assertEquals(1, projected.attentionCount)
                assertEquals(1, projected.runningOnlyCount)
                assertEquals(AgentLiveStage.WAITING, projected.leadStage)
                assertEquals("session-b", projected.jumpTarget.sessionKey)
                assertEquals(turnB.startedAt.toString(), projected.jumpTarget.runKey)
            }

            // Expired prompts on active (non-stopped) A also drop APPROVAL/CLARIFICATION/WAITING.
            state.sessions.clear()
            val expiredA = state.trackSession("session-expired", profile, fromNativeCreate = true)
            configureLiveTurn(
                session = expiredA,
                sid = "session-expired",
                parts =
                    listOf(
                        approvalPart("req-exp", expiresAt = nowMs - 5_000L),
                        clarifyPart("clr-exp", expiresAt = nowMs - 5_000L),
                    ),
            )
            val activeB = state.trackSession("session-b", profile, fromNativeCreate = true)
            configureLiveTurn(
                session = activeB,
                sid = "session-b",
                parts = listOf(approvalPart("req-b", expiresAt = nowMs + 60_000L)),
            )
            val expiredRuns =
                collectLocalAgentRunProgress(
                    sessions = listOf(expiredA, activeB),
                    allowedProfiles = setOf(profile),
                    activeServerOrigin = serverOrigin,
                    activeAccountId = account,
                    botLabels = mapOf(profile to "Lab"),
                    locateSession = access::locate,
                    isSessionDenied = { false },
                )
            assertEquals(2, expiredRuns.size)
            val runExpired = expiredRuns.single { it.sessionKey == "session-expired" }
            assertFalse(runExpired.attentionNeeded)
            assertEquals(AgentAttentionKind.NONE, runExpired.attentionKind)
            assertEquals(AgentLiveStage.THINKING, runExpired.stage)
            val expiredSpec =
                AgentProgressProjector(nowEpochSecProvider = { nowMs / 1_000L }).project(
                    localRuns = expiredRuns,
                    allowedProfiles = setOf(profile),
                    activeServerOrigin = serverOrigin,
                    activeAccountId = account,
                    apiLevel = 34,
                )
            assertNotNull(expiredSpec)
            assertEquals("session-b", requireNotNull(expiredSpec).jumpTarget.sessionKey)
            assertEquals(1, expiredSpec.attentionCount)
            assertEquals(2, expiredSpec.activeCount)
        }

    @Test
    fun taskSnapshotSkipsBlockedPromptsWhilePreservingUnconfirmedRunAndResultReview() =
        withTaskAccessFixture { state, access, sprint, _ ->
            for (mode in StopMode.entries) {
                state.sessions.clear()
                val a = state.trackSession("session-a", profile, fromNativeCreate = true)
                val turnA =
                    configureLiveTurn(
                        session = a,
                        sid = "session-a",
                        parts = listOf(approvalPart("req-a"), clarifyPart("clr-a")),
                    )
                applyStopMode(a, turnA, mode)

                val b = state.trackSession("session-b", profile, fromNativeCreate = true)
                configureLiveTurn(
                    session = b,
                    sid = "session-b",
                    parts = listOf(approvalPart("req-b")),
                )

                val resultA =
                    TaskResult(
                        source =
                            ResultSource(
                                kind = ResultKind.Native,
                                profile = profile,
                                owner = "session-a",
                                task = "task-a-interrupted",
                                title = "Stopped A result",
                                started = 1_000L,
                                storedId = "session-a",
                            ),
                        occurred = 20_000L,
                        label = "已中断",
                        body = "partial output",
                        unread = true,
                        interrupted = true,
                    )

                val snapshot =
                    buildParityCommandCenterSnapshot(
                        serverOrigin = serverOrigin,
                        serverLabel = "Test",
                        allowedProfiles = setOf(profile),
                        state = state,
                        access = access,
                        sprint = sprint,
                        results = listOf(resultA),
                        artifacts = emptyList(),
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
                val localSlice = requireNotNull(snapshot.localSlice)
                assertEquals(listOf("req-b"), localSlice.approvals.map { it.requestId })
                assertTrue(localSlice.clarifications.isEmpty())
                assertEquals(1, snapshot.counts.pendingApprovals)
                assertEquals(0, snapshot.counts.pendingClarifications)

                val unconfirmedA = localSlice.runs.single { it.sessionId == "session-a" && it.runId == "adm-session-a" }
                assertEquals(CommandCenterStage.UNCONFIRMED, unconfirmedA.stage)
                assertFalse(unconfirmedA.canStop)

                val reviewA = localSlice.runs.single { it.sessionId == "session-a" && it.runId == "task-a-interrupted" }
                assertEquals(CommandCenterStage.INTERRUPTED, reviewA.stage)
                assertTrue(reviewA.unread)
                assertEquals(resultA, reviewA.result)

                assertTrue(
                    snapshot.items.any {
                        it.category == CommandCenterCategory.APPROVAL && it.source.sessionId == "session-b"
                    },
                )
                assertTrue(
                    snapshot.items.any {
                        it.stage == CommandCenterStage.UNCONFIRMED && it.source.sessionId == "session-a"
                    },
                )
                assertTrue(
                    snapshot.items.any {
                        it.category == CommandCenterCategory.INTERRUPTED &&
                            it.source.sessionId == "session-a" &&
                            it.source.result == resultA &&
                            it.unread
                    },
                )
            }
        }

    @Test
    fun stoppedLocalRunSuppressesStaleRelayWaitingAfterLeavingLocalRunsButAllowsNewTurnAndResult() {
        val account = "acct-relay-test"
        val baseSec = 1_766_380_000L
        var nowSec = baseSec
        val projector = AgentProgressProjector(nowEpochSecProvider = { nowSec })

        fun relayEnvelope(
            seq: Long,
            agents: List<RelayLiveActivityAgent>,
            source: String = "host-1",
            updatedSec: Long = nowSec,
        ) = RelayLiveActivityEnvelope(
            version = 1,
            serverNowEpochSec = updatedSec,
            activities =
                listOf(
                    RelayLiveActivitySnapshot(
                        version = 1,
                        source = source,
                        profileKey = profile,
                        seq = seq,
                        updatedEpochSec = updatedSec,
                        expiresEpochSec = updatedSec + 120L,
                        ttlSeconds = 120,
                        agents = agents,
                    ),
                ),
        )

        fun projectEmpty() =
            projector.project(
                localRuns = emptyList(),
                allowedProfiles = setOf(profile),
                activeServerOrigin = serverOrigin,
                activeAccountId = account,
                apiLevel = 34,
                nowEpochSec = nowSec,
            )

        val staleTurnAAgent =
            RelayLiveActivityAgent(
                sessionKey = "session-a",
                profileKey = profile,
                startedAtEpochSec = baseSec,
                toolCalls = 1,
                status = AgentLiveStage.WAITING,
                attentionNeeded = true,
            )

        // 1. Relay already holds WAITING for turn A while local turn A is active (stopped: TOOL, no attention).
        projector.ingestRelayEnvelope(
            relayEnvelope(seq = 1L, agents = listOf(staleTurnAAgent)),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        val localStoppedA =
            LocalAgentRunProgress(
                serverOrigin = serverOrigin,
                accountId = account,
                profileKey = profile,
                agentDisplayName = "Lab",
                sessionKey = "session-a",
                stage = AgentLiveStage.TOOL,
                toolCalls = 1,
                attentionNeeded = false,
                startedAtEpochSec = baseSec,
                stoppable = false,
                runKey = (baseSec * 1_000L).toString(),
                attentionKind = AgentAttentionKind.NONE,
            )
        val whileStopping =
            requireNotNull(
                projector.project(
                    localRuns = listOf(localStoppedA),
                    allowedProfiles = setOf(profile),
                    activeServerOrigin = serverOrigin,
                    activeAccountId = account,
                    apiLevel = 34,
                    nowEpochSec = nowSec,
                ),
            )
        assertEquals(0, whileStopping.attentionCount)
        assertEquals(AgentLiveStage.TOOL, whileStopping.leadStage)

        // 2. Turn A finishes and leaves localRuns -> remaining stale relay WAITING is suppressed.
        assertNull(projectEmpty())

        // 3. Delayed higher-seq stale relay WAITING for turn A arrives later -> still suppressed.
        nowSec = baseSec + 10L
        projector.ingestRelayEnvelope(
            relayEnvelope(seq = 2L, agents = listOf(staleTurnAAgent), updatedSec = nowSec),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        assertNull(projectEmpty())

        // 4. Stale turn A from another source stays suppressed, while unrelated session-b WAITING is shown.
        nowSec = baseSec + 12L
        val sessionBAgent =
            RelayLiveActivityAgent(
                sessionKey = "session-b",
                profileKey = profile,
                startedAtEpochSec = baseSec - 5L,
                toolCalls = 0,
                status = AgentLiveStage.WAITING,
                attentionNeeded = true,
            )
        projector.ingestRelayEnvelope(
            relayEnvelope(seq = 1L, agents = listOf(staleTurnAAgent, sessionBAgent), source = "host-2"),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        val onlyOtherTask = requireNotNull(projectEmpty())
        assertEquals(1, onlyOtherTask.activeCount)
        assertEquals(1, onlyOtherTask.attentionCount)
        assertEquals("session-b", onlyOtherTask.jumpTarget.sessionKey)

        // 5. A genuinely new TaskResult on session-a is NOT suppressed.
        val newResultA =
            TaskResult(
                source =
                    ResultSource(
                        kind = ResultKind.Native,
                        profile = profile,
                        owner = "session-a",
                        task = "task-a-new-result",
                        title = "Session A",
                        started = baseSec * 1_000L,
                        storedId = "session-a",
                    ),
                occurred = nowSec * 1_000L,
                label = "任务已完成",
                body = "fresh result",
                unread = true,
            )
        val summaryA = privateMessageSummary(sidebarRow("session-a"), null, listOf(newResultA), emptyList())
        assertEquals(1, summaryA.unread)
        assertEquals(setOf(newResultA.key), summaryA.unreadItems.results)
        assertEquals("fresh result", summaryA.preview)

        // 6. A genuinely new turn B on session-a (newer startedAtEpochSec) IS delivered.
        nowSec = baseSec + 20L
        val newTurnBAgent =
            staleTurnAAgent.copy(startedAtEpochSec = baseSec + 15L)
        projector.ingestRelayEnvelope(
            relayEnvelope(seq = 2L, agents = listOf(newTurnBAgent), source = "host-2"),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        val turnBSpec = requireNotNull(projectEmpty())
        assertEquals(1, turnBSpec.activeCount)
        assertEquals(1, turnBSpec.attentionCount)
        assertEquals(AgentLiveStage.WAITING, turnBSpec.leadStage)
        assertEquals("session-a", turnBSpec.jumpTarget.sessionKey)

        // 7. Explicitly IDLE local run for turn B persists suppression across the next empty projection,
        // while a still newer turn C on session-a passes through.
        val idleTurnB =
            localStoppedA.copy(
                stage = AgentLiveStage.IDLE,
                startedAtEpochSec = baseSec + 15L,
                runKey = ((baseSec + 15L) * 1_000L).toString(),
            )
        assertNull(
            projector.project(
                localRuns = listOf(idleTurnB),
                allowedProfiles = setOf(profile),
                activeServerOrigin = serverOrigin,
                activeAccountId = account,
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )
        assertNull(projectEmpty())
        nowSec = baseSec + 25L
        projector.ingestRelayEnvelope(
            relayEnvelope(
                seq = 3L,
                agents = listOf(staleTurnAAgent.copy(startedAtEpochSec = baseSec + 16L)),
                source = "host-2",
            ),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        val turnCSpec = requireNotNull(projectEmpty())
        assertEquals("session-a", turnCSpec.jumpTarget.sessionKey)
        assertEquals(AgentLiveStage.WAITING, turnCSpec.leadStage)

        // 8. Clearing relay state for the account drops both cached snapshots and tombstones cleanly.
        projector.clearRelayState(serverOrigin = serverOrigin, accountId = account)
        assertNull(projectEmpty())
        projector.ingestRelayEnvelope(
            relayEnvelope(seq = 1L, agents = listOf(staleTurnAAgent), source = "host-3"),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        assertEquals("session-a", requireNotNull(projectEmpty()).jumpTarget.sessionKey)
    }

    @Test
    fun idleLocalTurnDoesNotSuppressNewerRelayTurnOnSameFrame() {
        val account = "acct-idle-frame"
        val baseSec = 1_766_380_000L
        val nowSec = baseSec + 5L

        fun envelope(
            seq: Long,
            startedAtEpochSec: Long,
        ) = RelayLiveActivityEnvelope(
            version = 1,
            serverNowEpochSec = nowSec,
            activities =
                listOf(
                    RelayLiveActivitySnapshot(
                        version = 1,
                        source = "host-1",
                        profileKey = profile,
                        seq = seq,
                        updatedEpochSec = nowSec,
                        expiresEpochSec = nowSec + 120L,
                        ttlSeconds = 120,
                        agents =
                            listOf(
                                RelayLiveActivityAgent(
                                    sessionKey = "session-a",
                                    profileKey = profile,
                                    startedAtEpochSec = startedAtEpochSec,
                                    toolCalls = 0,
                                    status = AgentLiveStage.WAITING,
                                    attentionNeeded = true,
                                ),
                            ),
                    ),
                ),
        )

        val idleTurnA =
            LocalAgentRunProgress(
                serverOrigin = serverOrigin,
                accountId = account,
                profileKey = profile,
                agentDisplayName = "Lab",
                sessionKey = "session-a",
                stage = AgentLiveStage.IDLE,
                attentionNeeded = false,
                startedAtEpochSec = baseSec,
                stoppable = false,
                runKey = "run-idle-a",
            )

        // Same-frame idle turn A suppresses stale relay turn A (startedAt == baseSec).
        val staleProjector = AgentProgressProjector(nowEpochSecProvider = { nowSec })
        staleProjector.ingestRelayEnvelope(
            envelope(seq = 1L, startedAtEpochSec = baseSec),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        assertNull(
            staleProjector.project(
                localRuns = listOf(idleTurnA),
                allowedProfiles = setOf(profile),
                activeServerOrigin = serverOrigin,
                activeAccountId = account,
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )

        // Same-frame idle turn A MUST NOT suppress a genuinely newer relay turn B (startedAt > baseSec).
        val freshProjector = AgentProgressProjector(nowEpochSecProvider = { nowSec })
        freshProjector.ingestRelayEnvelope(
            envelope(seq = 1L, startedAtEpochSec = baseSec + 5L),
            serverOrigin = serverOrigin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        val sameFrameNewTurn =
            requireNotNull(
                freshProjector.project(
                    localRuns = listOf(idleTurnA),
                    allowedProfiles = setOf(profile),
                    activeServerOrigin = serverOrigin,
                    activeAccountId = account,
                    apiLevel = 34,
                    nowEpochSec = nowSec,
                ),
            )
        assertEquals(1, sameFrameNewTurn.activeCount)
        assertEquals(1, sameFrameNewTurn.attentionCount)
        assertEquals(AgentLiveStage.WAITING, sameFrameNewTurn.leadStage)
        assertEquals("session-a", sameFrameNewTurn.jumpTarget.sessionKey)
    }

    @Test
    fun duplicateScopedKeyEntriesResolveDeterministicallyAcrossActiveAndIdleOrders() {
        val account = "acct-dup-keys"
        val baseSec = 1_766_380_000L
        val activeRun =
            LocalAgentRunProgress(
                serverOrigin = serverOrigin,
                accountId = account,
                profileKey = profile,
                agentDisplayName = "Lab",
                sessionKey = "session-a",
                stage = AgentLiveStage.TOOL,
                toolCalls = 1,
                attentionNeeded = false,
                startedAtEpochSec = baseSec,
                stoppable = false,
                runKey = "run-active",
            )
        val idleRun =
            activeRun.copy(
                stage = AgentLiveStage.IDLE,
                toolCalls = 0,
                runKey = "run-idle",
            )
        val staleRelay =
            RelayLiveActivityEnvelope(
                version = 1,
                serverNowEpochSec = baseSec,
                activities =
                    listOf(
                        RelayLiveActivitySnapshot(
                            version = 1,
                            source = "host-1",
                            profileKey = profile,
                            seq = 1L,
                            updatedEpochSec = baseSec,
                            expiresEpochSec = baseSec + 120L,
                            ttlSeconds = 120,
                            agents =
                                listOf(
                                    RelayLiveActivityAgent(
                                        sessionKey = "session-a",
                                        profileKey = profile,
                                        startedAtEpochSec = baseSec,
                                        toolCalls = 1,
                                        status = AgentLiveStage.WAITING,
                                        attentionNeeded = true,
                                    ),
                                ),
                        ),
                    ),
            )

        for (runs in listOf(listOf(activeRun, idleRun), listOf(idleRun, activeRun))) {
            val projector = AgentProgressProjector(nowEpochSecProvider = { baseSec })
            projector.ingestRelayEnvelope(
                staleRelay,
                serverOrigin = serverOrigin,
                accountId = account,
                nowEpochSec = baseSec,
            )
            val resolved =
                requireNotNull(
                    projector.project(
                        localRuns = runs,
                        allowedProfiles = setOf(profile),
                        activeServerOrigin = serverOrigin,
                        activeAccountId = account,
                        apiLevel = 34,
                        nowEpochSec = baseSec,
                    ),
                )
            assertEquals(1, resolved.activeCount)
            assertEquals(0, resolved.attentionCount)
            assertEquals(AgentLiveStage.TOOL, resolved.leadStage)
            assertEquals("run-active", resolved.jumpTarget.runKey)

            // Retiring the active run suppresses the stale relay WAITING entry consistently.
            assertNull(
                projector.project(
                    localRuns = emptyList(),
                    allowedProfiles = setOf(profile),
                    activeServerOrigin = serverOrigin,
                    activeAccountId = account,
                    apiLevel = 34,
                    nowEpochSec = baseSec,
                ),
            )
        }

        // Duplicate active entries prefer the newer startedAtEpochSec regardless of order.
        val newerActive =
            activeRun.copy(
                startedAtEpochSec = baseSec + 5L,
                runKey = "run-new",
                stage = AgentLiveStage.WRITING,
            )
        for (runs in listOf(listOf(activeRun, newerActive), listOf(newerActive, activeRun))) {
            val projector = AgentProgressProjector(nowEpochSecProvider = { baseSec + 5L })
            val resolved =
                requireNotNull(
                    projector.project(
                        localRuns = runs,
                        allowedProfiles = setOf(profile),
                        activeServerOrigin = serverOrigin,
                        activeAccountId = account,
                        apiLevel = 34,
                        nowEpochSec = baseSec + 5L,
                    ),
                )
            assertEquals("run-new", resolved.jumpTarget.runKey)
            assertEquals(AgentLiveStage.WRITING, resolved.leadStage)
        }
    }

    @Test
    fun backwardClockJumpClearsStaleSuppressionTombstone() {
        val account = "acct-clock-jump"
        val baseSec = 1_766_380_000L
        var nowSec = baseSec + 10L
        val projector = AgentProgressProjector(nowEpochSecProvider = { nowSec })
        val relay =
            RelayLiveActivityEnvelope(
                version = 1,
                serverNowEpochSec = nowSec,
                activities =
                    listOf(
                        RelayLiveActivitySnapshot(
                            version = 1,
                            source = "host-1",
                            profileKey = profile,
                            seq = 1L,
                            updatedEpochSec = nowSec,
                            expiresEpochSec = baseSec + 120L,
                            ttlSeconds = 120,
                            agents =
                                listOf(
                                    RelayLiveActivityAgent(
                                        sessionKey = "session-a",
                                        profileKey = profile,
                                        startedAtEpochSec = baseSec,
                                        toolCalls = 1,
                                        status = AgentLiveStage.WAITING,
                                        attentionNeeded = true,
                                    ),
                                ),
                        ),
                    ),
            )
        val localA =
            LocalAgentRunProgress(
                serverOrigin = serverOrigin,
                accountId = account,
                profileKey = profile,
                agentDisplayName = "Lab",
                sessionKey = "session-a",
                stage = AgentLiveStage.TOOL,
                toolCalls = 1,
                attentionNeeded = false,
                startedAtEpochSec = baseSec,
                stoppable = false,
                runKey = "run-a",
            )
        projector.ingestRelayEnvelope(relay, serverOrigin = serverOrigin, accountId = account, nowEpochSec = nowSec)
        assertNotNull(
            projector.project(
                localRuns = listOf(localA),
                allowedProfiles = setOf(profile),
                activeServerOrigin = serverOrigin,
                activeAccountId = account,
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )
        // Retiring A records suppression at nowSec = baseSec + 10L.
        assertNull(
            projector.project(
                localRuns = emptyList(),
                allowedProfiles = setOf(profile),
                activeServerOrigin = serverOrigin,
                activeAccountId = account,
                apiLevel = 34,
                nowEpochSec = nowSec,
            ),
        )
        // Backward clock jump (baseSec + 5L < baseSec + 10L) clears the tombstone instead of pinning it.
        nowSec = baseSec + 5L
        val afterJump =
            requireNotNull(
                projector.project(
                    localRuns = emptyList(),
                    allowedProfiles = setOf(profile),
                    activeServerOrigin = serverOrigin,
                    activeAccountId = account,
                    apiLevel = 34,
                    nowEpochSec = nowSec,
                ),
            )
        assertEquals("session-a", afterJump.jumpTarget.sessionKey)
        assertEquals(AgentLiveStage.WAITING, afterJump.leadStage)
    }
}
