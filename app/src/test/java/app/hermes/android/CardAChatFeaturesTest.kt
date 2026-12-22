package app.hermes.android

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CardAChatFeaturesTest {
    // ========================================================================
    // 1. Cross-Device Input History (U19)
    // ========================================================================

    @Test
    fun credentialDetectorBlocksSecretsAndAllowsOrdinaryPromptsAndEmails() {
        val secretSamples =
            listOf(
                "use key sk-proj-1234567890abcdef1234567890",
                "ghp_1234567890abcdefghijklmnop",
                "AKIAIOSFODNN7EXAMPLE",
                "Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0In0.sig1234",
                "password=MySuperSecret99",
                """{"api_key": "secret-token-value"}""",
                "https://alice:topsecret@example.com/repo",
                "https://example.com/hook?token=abc123456789",
                "-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA",
            )
        for (sample in secretSamples) {
            assertTrue("Expected credential shape for: $sample", hasCredentialShape(sample))
        }

        val safeSamples =
            listOf(
                "帮我整理一下明天的开发计划",
                "Email alice@example.com about the release notes",
                "Check GET /api/sessions?limit=50 status",
                "password = true",
            )
        for (sample in safeSamples) {
            assertFalse("Expected safe prompt for: $sample", hasCredentialShape(sample))
        }
    }

    @Test
    fun crossDeviceHistorySyncsBuffersInFlightSendsExcludesSecretsAndBrowses() =
        runBlocking {
            val storage = InMemoryInputHistoryStorage()
            val store = CrossDeviceInputHistoryStore(storage)
            val scopeA = InputHistoryScope("acct-1", "https://hermes.local", "alpha")
            val scopeB = InputHistoryScope("acct-1", "https://hermes.local", "beta")

            val rpcCalls = mutableListOf<Pair<String, JSONObject>>()
            var refuseNextAdd = false
            val client =
                CrossDeviceInputHistoryClient { method, params ->
                    rpcCalls += method to params
                    when (method) {
                        "prompt.history.list" -> {
                            delay(40)
                            JSONObject().put(
                                "entries",
                                JSONArray()
                                    .put("总结本周进展")
                                    .put("sk-live-should-never-appear-123456789")
                                    .put("检查 CI 流水线"),
                            )
                        }
                        "prompt.history.add" -> JSONObject().put("remembered", !refuseNextAdd)
                        else -> JSONObject()
                    }
                }

            val controller = CrossDeviceInputHistoryController(scopeA, store, client)

            // Credential-shaped prompt is blocked BEFORE any network call or cache write.
            val blocked = controller.rememberSubmittedPrompt("export OPENAI_API_KEY=sk-proj-abcdef1234567890")
            assertEquals(RememberPromptStatus.BLOCKED_CREDENTIAL, blocked.status)
            assertFalse(blocked.cachedLocally)
            assertTrue(rpcCalls.isEmpty())

            // Launch refresh + concurrent duplicate refresh and send a prompt while list is in flight -> both survive merge.
            val refreshJob = launch { controller.refresh(force = true) }
            delay(10)
            // Concurrent refresh returns immediately without clobbering sentDuringRead.
            controller.refresh(force = true)
            val added = controller.rememberSubmittedPrompt("排查 Android 14 启动耗时")
            assertEquals(RememberPromptStatus.SYNCED_REMOTE, added.status)
            refreshJob.join()

            assertEquals(listOf("排查 Android 14 启动耗时", "总结本周进展", "检查 CI 流水线"), controller.entries)
            assertEquals(1, rpcCalls.count { it.first == "prompt.history.list" })
            assertTrue(controller.syncedRemote)
            assertEquals(listOf("排查 Android 14 启动耗时", "总结本周进展", "检查 CI 流水线"), store.load(scopeA))
            // Per-bot isolation: beta sees nothing from alpha.
            assertTrue(store.load(scopeB).isEmpty())

            // Server refusal (`remembered: false`) evicts optimistic local entry cleanly.
            refuseNextAdd = true
            val refused = controller.rememberSubmittedPrompt("内部临时令牌 998877")
            assertEquals(RememberPromptStatus.REFUSED_BY_SERVER, refused.status)
            assertFalse("内部临时令牌 998877" in controller.entries)

            // Up/Down browsing preserves draftSnapshot and ghost completion matches last line prefix.
            assertEquals("排查 Android 14 启动耗时", controller.browseBackward("s1", "正在输入的草稿"))
            assertEquals("总结本周进展", controller.browseBackward("s1", "正在输入的草稿"))
            val back = controller.browseForward("s1")
            assertEquals(HistoryStepResult("排查 Android 14 启动耗时", returnedToPresent = false), back)
            val restored = controller.browseForward("s1")
            assertEquals(HistoryStepResult("正在输入的草稿", returnedToPresent = true), restored)

            assertEquals(" Android 14 启动耗时", controller.suggestGhostCompletion("排查"))
            assertEquals(listOf("检查 CI 流水线"), controller.search("ci 流水线"))

            // clearLocalHistory() while refresh() is in flight MUST prevent stale remote entries from resurrecting.
            val staleRefresh = launch { controller.refresh(force = true) }
            delay(10)
            controller.clearLocalHistory()
            staleRefresh.join()
            assertTrue(controller.entries.isEmpty())
            assertTrue(store.load(scopeA).isEmpty())
        }

    // ========================================================================
    // 2. Inline Message Edit & Sibling Branch Switcher
    // ========================================================================

    @Test
    fun inlineEditBuildsSafeTruncateAndSplitsCanonicalRewindWithoutDestructiveGuessing() {
        val modern = HermesFeatures.parse("1.0.8")
        val durableMissingRow =
            InlineMessageEditPlan(
                sessionId = "s1",
                profile = "alpha",
                targetRowId = null,
                targetMessageUid = "u1",
                targetUserOrdinal = 2,
                originalText = "旧问题",
                editedText = "新问题",
                subsequentTurnCount = 3,
                durableSession = true,
            )
        // Durable session without server rowId MUST fail closed.
        val blocked = validateInlineMessageEdit(durableMissingRow, isRunning = false, isReadOnly = false, features = modern)
        assertTrue(blocked is InlineEditValidation.Blocked)

        val validPlan = durableMissingRow.copy(targetRowId = 42L, submissionId = "sub-edit-1")
        assertEquals(InlineEditValidation.Ready, validateInlineMessageEdit(validPlan, isRunning = false, isReadOnly = false, features = modern))
        assertTrue(validateInlineMessageEdit(validPlan, isRunning = true, isReadOnly = false, features = modern) is InlineEditValidation.Blocked)

        val legacyParams = buildInlineEditSubmitParams(validPlan)
        assertEquals("s1", legacyParams.getString("session_id"))
        assertEquals("新问题", legacyParams.getString("text"))
        assertEquals("sub-edit-1", legacyParams.getString("submission_id"))
        assertEquals(42L, legacyParams.getLong("truncate_before_row_id"))
        assertEquals(2, legacyParams.getInt("truncate_before_user_ordinal"))
        assertTrue(legacyParams.getBoolean("confirm_truncate"))

        // Canonical split moves truncate_before_row_id into revision-fenced session.mutate(rewind)
        // and strips all truncate_* + profile keys so BOTH frames pass SessionAuthority chatCallAllowed!
        val split =
            requireNotNull(
                splitCanonicalRewindAndSubmit(
                    params = legacyParams,
                    expectedRevision = 5L,
                    expectedGeneration = 2L,
                    requestId = "req-rewind-1",
                ),
            )
        val rewind = requireNotNull(split.rewindMutationParams)
        assertEquals("rewind", rewind.getString("operation"))
        assertEquals("req-rewind-1", rewind.getString("request_id"))
        assertEquals(5L, rewind.getLong("expected_revision"))
        assertEquals(2L, rewind.getLong("expected_generation"))
        assertEquals(42L, rewind.getJSONObject("payload").getLong("target_message_id"))
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "session.mutate", rewind))
        assertFalse(split.submitParams.has("truncate_before_row_id"))
        assertFalse(split.submitParams.has("truncate_before_user_ordinal"))
        assertFalse(split.submitParams.has("confirm_truncate"))
        assertFalse(split.submitParams.has("profile"))
        assertEquals("新问题", split.submitParams.getString("text"))
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.submit", split.submitParams))

        // Ordinal-only canonical split MUST fail closed.
        try {
            splitCanonicalRewindAndSubmit(
                params = JSONObject().put("session_id", "s1").put("truncate_before_user_ordinal", 1),
                expectedRevision = 5L,
                expectedGeneration = 2L,
            )
            fail("Expected ordinal-only canonical split to fail closed")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        val branchParams =
            buildBranchFromMessageParams(
                sessionId = "s1",
                throughRowId = 42L,
                expectedRevision = 5L,
                expectedGeneration = 2L,
                requestId = "req-branch-1",
            )
        assertEquals("branch", branchParams.getString("operation"))
        assertEquals(42L, branchParams.getJSONObject("payload").getLong("through_message_id"))
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "session.mutate", branchParams))
    }

    @Test
    fun siblingBranchResolverCollapsesCompactionsExcludesResetNewAndCyclesForks() {
        val sessions =
            listOf(
                // Original parent rotated once by compaction (same lineageRootId "root-1"): must collapse to root-1b!
                SessionBranchMeta("root-1a", profile = "alpha", title = "主线", lineageRootId = "root-1", lastActiveSec = 100),
                SessionBranchMeta("root-1b", profile = "alpha", title = "主线", parentSessionId = "root-1a", lineageRootId = "root-1", lastActiveSec = 200),
                // Two genuine forks from root-1a at row 20
                SessionBranchMeta("fork-1", profile = "alpha", title = "方案 A", branchedFrom = "root-1a", forkAfterRowId = 20L, startedAtSec = 150, lastActiveSec = 250),
                SessionBranchMeta("fork-2", profile = "alpha", title = "方案 B", branchedFrom = "root-1b", forkAfterRowId = 20L, startedAtSec = 180, lastActiveSec = 300),
                // /new reset child has resetFrom -> must NOT appear as a sibling branch!
                SessionBranchMeta("reset-child", profile = "alpha", title = "全新对话", parentSessionId = "root-1b", resetFrom = "root-1b", startedAtSec = 190),
                // Subagent child -> must NOT appear as a sibling branch!
                SessionBranchMeta("sub-1", profile = "alpha", title = "子任务", parentSessionId = "root-1b", source = "subagent", startedAtSec = 195),
            )

        val group = requireNotNull(resolveSiblingBranches("fork-1", sessions, forkAnchorRowId = 20L))
        assertEquals(listOf("root-1b", "fork-1", "fork-2"), group.branches.map { it.sessionId })
        assertEquals(1, group.currentIndex)
        assertTrue(group.canSwitch)
        assertEquals("root-1b", group.previousSibling()?.sessionId)
        assertEquals("fork-2", group.nextSibling()?.sessionId)
    }

    // ========================================================================
    // 3. Batch Session Organization & Manual Read / Unread
    // ========================================================================

    @Test
    fun batchHttpClientAndControllerSupportPatchDeletePinnedGuardUndoAndUnreadWriteGuard() =
        runBlocking {
            MockWebServer().use { server ->
                // 1) Archive s1 (s2 already archived -> skipped), 2) Undo archive s1, 3) Delete s1 (200) & s3 (409 session_pinned)
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
                server.enqueue(MockResponse().setResponseCode(409).addHeader("Content-Type", "application/json").setBody("""{"detail":"session_pinned"}"""))
                server.start()

                var authGen = 1L
                val httpClient =
                    SessionBatchHttpClient(
                        base = server.url("/"),
                        client =
                            OkHttpClient
                                .Builder()
                                .addInterceptor { chain ->
                                    verifyNativeWriteGuard(chain.request())
                                    chain.proceed(chain.request())
                                }.build(),
                        identity = { NativeAccountIdentity("u1", "local") },
                        generation = { authGen },
                    )
                val unreadSync = SessionUnreadSyncController(httpClient)
                val batch = SessionBatchController(httpClient, unreadSync)
                batch.bindScope("local:alpha")

                val rows =
                    listOf(
                        SessionFlagsSnapshot("s1", "alpha", archived = false, pinned = false, unread = false),
                        SessionFlagsSnapshot("s2", "alpha", archived = true, pinned = false, unread = false),
                        SessionFlagsSnapshot("s3", "alpha", archived = false, pinned = true, unread = true),
                    )
                batch.selectAll(listOf("s1", "s2"))
                val archiveOutcome = batch.execute(SessionBatchAction.ARCHIVE, rows, profile = "alpha")
                assertTrue(archiveOutcome.allSucceeded)
                assertEquals(listOf("s1", "s2"), archiveOutcome.succeededIds)
                // Only s1 actually changed, so Undo restores ONLY s1 (never touches already-archived s2!).
                assertEquals(listOf("s1"), archiveOutcome.undoEntry?.priorSnapshots?.map { it.sessionId })
                val patchReq = server.takeRequest()
                assertEquals("PATCH", patchReq.method)
                assertEquals("/api/sessions/s1", patchReq.path)
                val patchJson = JSONObject(patchReq.body.readUtf8())
                assertTrue(patchJson.getBoolean("archived"))
                assertEquals("alpha", patchJson.getString("profile"))

                assertTrue(batch.undoLast())
                val undoReq = server.takeRequest()
                assertEquals("PATCH", undoReq.method)
                assertFalse(JSONObject(undoReq.body.readUtf8()).getBoolean("archived"))

                // Selection mode with empty selection must be a safe no-op (never falls back to all targets!).
                batch.enterSelection()
                assertTrue(batch.state.selectedIds.isEmpty())
                val emptySelectedOutcome = batch.execute(SessionBatchAction.DELETE, rows, profile = "alpha")
                assertEquals(0, emptySelectedOutcome.totalAttempted)
                batch.exitSelection()

                // Delete with keepPinned=true respects server 409 session_pinned gracefully.
                val deleteOutcome =
                    batch.execute(
                        action = SessionBatchAction.DELETE,
                        targets = listOf(rows[0], rows[2].copy(pinned = false)),
                        profile = "alpha",
                        keepPinnedOnDelete = true,
                    )
                assertEquals(listOf("s1"), deleteOutcome.succeededIds)
                assertEquals(listOf("s3"), deleteOutcome.skippedPinnedIds)
                assertNull(deleteOutcome.undoEntry)
                assertEquals("DELETE", server.takeRequest().method)
                val delPinnedReq = server.takeRequest()
                assertTrue(delPinnedReq.path.orEmpty().contains("keep_pinned=true"))

                // Manual unread toggle with stale-page write guard outranks pre-save refresh and rolls back on failure.
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody("""{"ok":true}"""))
                val stalePageTick = unreadSync.nextRefreshTick()
                assertTrue(unreadSync.setUnread("local:alpha", "alpha", "s1", unread = true, currentServerUnread = false))
                // Stale page started BEFORE save reported unread=false -> guard still reports true!
                unreadSync.confirmFromListPage("local:alpha", mapOf("s1" to false), stalePageTick)
                assertTrue(unreadSync.effectiveUnread("local:alpha", "s1", serverUnread = false))

                // Failed PATCH restores prior valid guard (still true), and when NO prior guard exists
                // a failed "Mark Unread" MUST NOT install a fake 10s false guard hiding real new replies!
                server.enqueue(MockResponse().setResponseCode(500).addHeader("Content-Type", "application/json").setBody("""{"detail":"err"}"""))
                assertFalse(unreadSync.setUnread("local:alpha", "alpha", "s1", unread = false, currentServerUnread = true))
                assertTrue(unreadSync.effectiveUnread("local:alpha", "s1", serverUnread = false))

                server.enqueue(MockResponse().setResponseCode(500).addHeader("Content-Type", "application/json").setBody("""{"detail":"err"}"""))
                assertFalse(unreadSync.setUnread("local:alpha", "alpha", "s-fresh", unread = true, currentServerUnread = false))
                // Real new reply arrives immediately (serverUnread = true) -> visible right away, NOT masked!
                assertTrue(unreadSync.effectiveUnread("local:alpha", "s-fresh", serverUnread = true))

                // Cross-scope switch mid-batch aborts old loop and never bleeds into the newly bound scope.
                val slowCalls = mutableListOf<String>()
                val slowGateway =
                    object : SessionOrganizationGateway {
                        override suspend fun patchSession(
                            sessionId: String,
                            profile: String?,
                            patch: SessionSidebarPatch,
                            requestId: String,
                        ) {
                            slowCalls += sessionId
                            delay(50)
                        }

                        override suspend fun deleteSession(
                            sessionId: String,
                            profile: String?,
                            keepPinned: Boolean,
                            requestId: String,
                        ): SessionDeleteOutcome = SessionDeleteOutcome.Deleted
                    }
                val scopedBatch = SessionBatchController(slowGateway)
                scopedBatch.bindScope("local:alpha")
                val batchJob =
                    launch {
                        scopedBatch.execute(
                            SessionBatchAction.ARCHIVE,
                            listOf(
                                SessionFlagsSnapshot("s1", "alpha", archived = false),
                                SessionFlagsSnapshot("s2", "alpha", archived = false),
                            ),
                            profile = "alpha",
                        )
                    }
                delay(15)
                // Re-entrant execute while running is safely ignored.
                val reentrant =
                    scopedBatch.execute(
                        SessionBatchAction.PIN,
                        listOf(SessionFlagsSnapshot("s1", "alpha", pinned = false)),
                        profile = "alpha",
                    )
                assertEquals(0, reentrant.totalAttempted)
                // Switching scope mid-loop prevents s2 from running and keeps beta's UI state clean.
                scopedBatch.bindScope("local:beta")
                batchJob.join()
                assertEquals(listOf("s1"), slowCalls)
                assertEquals("local:beta", scopedBatch.state.scopeKey)
                assertNull(scopedBatch.state.lastUndo)
                assertNull(scopedBatch.state.bannerMessage)
                assertFalse(scopedBatch.state.running)

                // Generation change aborts write via NativeWriteGuard before network.
                val countBefore = server.requestCount
                val abortClient =
                    SessionBatchHttpClient(
                        base = server.url("/"),
                        client =
                            OkHttpClient
                                .Builder()
                                .addInterceptor { chain ->
                                    authGen = 2L
                                    verifyNativeWriteGuard(chain.request())
                                    chain.proceed(chain.request())
                                }.build(),
                        identity = { NativeAccountIdentity("u1", "local") },
                        generation = { authGen },
                    )
                try {
                    abortClient.patchSession("s1", "alpha", SessionSidebarPatch(pinned = true), "req-abort")
                    fail("Expected 401 NativeWriteGuard abort")
                } catch (expected: ApiException) {
                    assertEquals(401, expected.httpCode)
                }
                assertEquals(countBefore, server.requestCount)
            }
        }

    // ========================================================================
    // 4. Queue Execution Modes & 4-Tier Stop Granularity
    // ========================================================================

    @Test
    fun queueExecutionControllerHandlesBusyModesDurableResumeSingleItemAndFourStopTiers() =
        runBlocking {
            // Upstream auto-demotion rules
            assertEquals(BusyInputMode.QUEUE, resolveEffectiveBusyInputMode(BusyInputMode.STEER, hasQuoteReply = true))
            assertEquals(BusyInputMode.QUEUE, resolveEffectiveBusyInputMode(BusyInputMode.INTERRUPT, compressionInFlight = true))
            assertEquals(BusyInputMode.QUEUE, resolveEffectiveBusyInputMode(BusyInputMode.INTERRUPT, isQueuedDrainOrGoalResume = true))
            assertEquals(BusyInputMode.STEER, resolveEffectiveBusyInputMode(BusyInputMode.STEER))

            var remoteMode = BusyInputMode.INTERRUPT
            var failModeSave = false
            val modeGateway =
                GatewayBusyInputModeClient { method, params ->
                    when (method) {
                        "config.get" -> JSONObject().put("value", remoteMode.wire)
                        "config.set" -> {
                            if (failModeSave) throw ApiException("只读配置", 409)
                            remoteMode = requireNotNull(BusyInputMode.fromWire(params.getString("value")))
                            JSONObject().put("value", remoteMode.wire)
                        }
                        else -> JSONObject()
                    }
                }
            val executedRpc = mutableListOf<Pair<String, JSONObject>>()
            var resumeAckOk = true
            val transport =
                object : QueueControlTransport {
                    override suspend fun resumeServerQueue(request: QueueResumeRequest): JSONObject {
                        executedRpc += request.method to request.params()
                        return JSONObject().put("ref", JSONObject().put("session_id", request.sessionId)).put("queue_held", !resumeAckOk)
                    }

                    override suspend fun cancelServerRow(request: QueueCancelRequest): JSONObject {
                        executedRpc += request.method to request.params()
                        return JSONObject().put("ref", JSONObject().put("session_id", request.sessionId)).put("admission_id", request.admissionId)
                    }

                    override suspend fun resolveUnknownRow(request: QueueResolveUnknownRequest): JSONObject {
                        executedRpc += request.method to request.params()
                        return JSONObject().put("ref", JSONObject().put("session_id", request.sessionId)).put("admission_id", request.admissionId)
                    }

                    override suspend fun changeServerRow(change: QueueChange): JSONObject = JSONObject()

                    override suspend fun executeStopStep(step: StopRpcStep): JSONObject {
                        executedRpc += step.method to step.params
                        return JSONObject().put("ok", true)
                    }
                }

            val controller = QueueExecutionController(BusyInputModeStore(InMemoryBusyModeStorage()), modeGateway, transport, profile = "alpha")
            assertTrue(controller.updateBusyMode(BusyInputMode.STEER))
            assertEquals(BusyInputMode.STEER, controller.state.busyInputMode)

            failModeSave = true
            assertFalse(controller.updateBusyMode(BusyInputMode.QUEUE))
            assertEquals(BusyInputMode.STEER, controller.state.busyInputMode)

            // Durable hold resume refuses to unpark local queue when server does not clear queue_held.
            val heldQueue =
                ServerQueue(
                    sessionId = "s1",
                    epoch = "ep1",
                    running = null,
                    held = true,
                    rows = listOf(ServerQueueRow("adm-1", "in-1", "排队消息", "queued", false, canEdit = true, canSteer = false)),
                )
            controller.pauseLocalQueue()
            controller.syncServerQueueState(heldQueue)
            resumeAckOk = false
            assertFalse(controller.resumeQueue("s1", heldQueue))
            assertTrue(controller.state.localPaused)
            assertTrue(controller.state.serverHeld)

            resumeAckOk = true
            assertTrue(controller.resumeQueue("s1", heldQueue))
            assertFalse(controller.state.localPaused)
            assertFalse(controller.state.serverHeld)

            // Single-item run while paused sends ONLY that entry and keeps localPaused == true.
            controller.pauseLocalQueue()
            val localItems = listOf(LocalQueuedEntry("l1", "第一条"), LocalQueuedEntry("l2", "第二条"))
            val sentIds = mutableListOf<String>()
            assertTrue(controller.runSingleLocalItemNow("l2", localItems) { sentIds += it.id; true })
            assertEquals(listOf("l2"), sentIds)
            assertTrue(controller.state.localPaused)

            // 4-Tier Stop Granularity builds exact targeted RPCs for all 4 tiers.
            val goalSnap =
                SessionGoalSnapshot(
                    epoch = "ep1",
                    revision = "rev-9",
                    goal = SessionObjective("完成全量回归", "active", 2, 10, "", "", emptyList(), emptyList()),
                    loop = null,
                    heartbeat = null,
                    updated = null,
                )
            val targets =
                buildGranularStopTargets(
                    sessionId = "s1",
                    turnRunning = true,
                    executionGeneration = 7L,
                    holdQueueOnTurnStop = true,
                    activeGoal = goalSnap,
                    activeProcesses =
                        listOf(
                            ActiveStopProcess("proc-1", "./gradlew test"),
                            ActiveStopProcess("proc-2", "python server.py"),
                        ),
                    activeSubagents = listOf(ActiveStopSubagent("sub-42", "代码审计子代理")),
                )
            assertEquals(
                setOf(
                    StopGranularityTier.CURRENT_TURN,
                    StopGranularityTier.ENTIRE_GOAL_OR_TASK,
                    StopGranularityTier.BACKGROUND_PROCESS,
                    StopGranularityTier.SPECIFIC_SUBAGENT,
                ),
                targets.mapTo(mutableSetOf()) { it.tier },
            )

            // Execute specific subagent stop -> ONLY calls subagent.interrupt, does NOT touch main turn or queue!
            val subTarget = targets.first { it.tier == StopGranularityTier.SPECIFIC_SUBAGENT }
            executedRpc.clear()
            assertTrue(controller.executeGranularStop(subTarget))
            assertEquals(listOf("subagent.interrupt"), executedRpc.map { it.first })
            assertEquals("sub-42", executedRpc.single().second.getString("subagent_id"))

            // Execute entire goal stop -> pauses goal THEN interrupts turn with hold_queue=true.
            val goalTarget = targets.first { it.tier == StopGranularityTier.ENTIRE_GOAL_OR_TASK }
            assertTrue(goalTarget.requiresConfirmation)
            executedRpc.clear()
            assertTrue(controller.executeGranularStop(goalTarget))
            assertEquals(listOf("session.control", "session.interrupt"), executedRpc.map { it.first })
            assertEquals("goal.pause", executedRpc[0].second.getString("action"))
            assertTrue(executedRpc[1].second.getBoolean("hold_queue"))

            // Cancellation mid-RPC MUST reset busyAction/busyModeSyncing via finally, and re-entrancy is blocked.
            val slowModeGateway =
                object : BusyInputModeGateway {
                    override suspend fun read(profile: String?): BusyInputMode {
                        delay(200)
                        return BusyInputMode.QUEUE
                    }

                    override suspend fun save(
                        mode: BusyInputMode,
                        profile: String?,
                    ): BusyInputMode {
                        delay(200)
                        return mode
                    }
                }
            val slowTransport =
                object : QueueControlTransport {
                    override suspend fun resumeServerQueue(request: QueueResumeRequest): JSONObject {
                        delay(200)
                        return JSONObject().put("queue_held", false)
                    }

                    override suspend fun cancelServerRow(request: QueueCancelRequest): JSONObject = JSONObject()

                    override suspend fun resolveUnknownRow(request: QueueResolveUnknownRequest): JSONObject = JSONObject()

                    override suspend fun changeServerRow(change: QueueChange): JSONObject = JSONObject()

                    override suspend fun executeStopStep(step: StopRpcStep): JSONObject {
                        delay(200)
                        return JSONObject().put("ok", true)
                    }
                }
            val slowController = QueueExecutionController(BusyInputModeStore(InMemoryBusyModeStorage()), slowModeGateway, slowTransport, profile = "alpha")
            val modeJob = launch { slowController.updateBusyMode(BusyInputMode.QUEUE) }
            delay(15)
            assertTrue(slowController.state.busyModeSyncing)
            modeJob.cancelAndJoin()
            assertFalse(slowController.state.busyModeSyncing)
            assertEquals(BusyInputMode.INTERRUPT, slowController.state.busyInputMode)

            val stopJob = launch { slowController.executeGranularStop(subTarget) }
            delay(15)
            assertTrue(slowController.state.busyAction)
            // Re-entrant call while busyAction == true returns false immediately.
            assertFalse(slowController.executeGranularStop(subTarget))
            stopJob.cancelAndJoin()
            assertFalse(slowController.state.busyAction)
        }

    // ========================================================================
    // 5. Capability-Driven HermesFeatures (BLIND-08)
    // ========================================================================

    @Test
    fun capabilitiesOverrideRawSemverAndFallBackGracefullyOnLegacyServers() =
        runBlocking {
            // Dev/custom server with non-semver version string unlocks features from runtime.describe capabilities!
            val runtimeDescribeJson =
                JSONObject()
                    .put("profile_id", "alpha")
                    .put("authority_epoch", "ep-1")
                    .put(
                        "capabilities",
                        JSONArray(
                            listOf(
                                "durable-admission-v1",
                                "session-client-v1",
                                "session-transcript-v1",
                                "slash-exec-attachments-v1",
                                "clarify-batch-v1",
                            ),
                        ),
                    )
            val snap = ServerCapabilitiesSnapshot.fromRuntimeDescribe(runtimeDescribeJson)
            val devServer =
                HermesFeatures.fromHealth(
                    ServerHealthSnapshot("dev-host", ServerHealthState.HEALTHY, "0.0.0-dev"),
                    capabilities = snap,
                )
            assertTrue(devServer.structuredReply)
            assertTrue(devServer.mediaInput)
            assertTrue(devServer.targetedReplacement)
            assertTrue(devServer.goalEdit)
            assertTrue(devServer.projectSharing)
            assertTrue(devServer.promptHistory)
            assertTrue(devServer.queueHoldResume)
            assertTrue(devServer.clarifyBatch)

            // Pre-release semver without explicit capabilities stays safely gated; WITH capabilities it unlocks.
            assertFalse(HermesFeatures.parse("1.0.8-beta").structuredReply)
            assertTrue(HermesFeatures.parse("1.0.8-beta", capabilities = snap).structuredReply)

            // Explicit false override disables a feature even when version says 1.0.8!
            val restricted =
                HermesFeatures
                    .parse("1.0.8")
                    .withProbeResult(HermesCapabilityKey.GOAL_EDIT, supported = false)
            assertFalse(restricted.goalEdit)
            assertTrue(restricted.unavailable.contains("未启用此能力"))

            // Offline/checking connection state STILL gates capabilities off.
            val offlineWithCaps =
                HermesFeatures.fromHealth(
                    ServerHealthSnapshot("dev-host", ServerHealthState.UNREACHABLE, "1.0.8"),
                    capabilities = snap,
                )
            assertFalse(offlineWithCaps.goalEdit)
            assertTrue(offlineWithCaps.unavailable.contains("离线"))

            // HTTP GET /v1/capabilities parses features/endpoints and returns null fail-soft on 404.
            MockWebServer().use { server ->
                val capPayload =
                    JSONObject()
                        .put("object", "hermes.api_server.capabilities")
                        .put(
                            "features",
                            JSONObject()
                                .put("run_steer", true)
                                .put("run_stop", true)
                                .put("run_unknown_resolution", true)
                                .put("runs_idempotency", JSONObject().put("enabled", true)),
                        ).put("endpoints", JSONObject().put("sessions", JSONObject().put("method", "GET").put("path", "/api/sessions")))
                server.enqueue(MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(capPayload.toString()))
                server.enqueue(MockResponse().setResponseCode(404).addHeader("Content-Type", "application/json").setBody("""{"detail":"not found"}"""))
                server.start()

                val capClient =
                    ServerCapabilitiesClient(
                        base = server.url("/"),
                        client = OkHttpClient(),
                        identity = { NativeAccountIdentity("u1", "local") },
                    )
                val fetched = requireNotNull(capClient.fetchApiCapabilities())
                val features = HermesFeatures.fromCapabilities(fetched)
                assertTrue(features.runSteer)
                assertTrue(features.runStop)
                assertTrue(features.queueHoldResume)
                assertTrue(features.batchSessionMutations)
                assertTrue(features.targetedReplacement)
                assertEquals("/v1/capabilities", server.takeRequest().path)

                // Legacy server without /v1/capabilities returns null cleanly (no crash).
                assertNull(capClient.fetchApiCapabilities())
            }
        }
}
