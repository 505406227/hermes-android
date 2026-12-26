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
        val rewind = rewindRequest("s1", 42, 5, 2, "req-rewind-1")
        assertEquals("req-rewind-1", rewind.getString("request_id"))
        assertEquals(5L, rewind.getLong("expected_revision"))
        assertEquals(2L, rewind.getLong("expected_generation"))
        assertEquals(42L, rewind.getJSONObject("payload").getLong("target_message_id"))
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "session.mutate", rewind))
        assertFalse(rewind.has("text"))
        assertFalse(rewind.has("submission_id"))
        val submit = JSONObject().put("session_id", "s1").put("submission_id", "sub-edit-1").put("text", "新问题")
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.submit", submit))
        for (key in listOf("truncate_before_user_ordinal", "truncate_before_row_id", "confirm_truncate", "profile")) {
            assertFalse(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.submit", JSONObject(submit.toString()).put(key, 1)))
        }
        try {
            rewindRequest("s1", 0, 5, 2, "missing")
            fail("Expected missing physical anchor to fail closed")
        } catch (_: IllegalArgumentException) {
            // Only a positive physical id is accepted, regardless of any client ordinal.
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
                SessionBranchMeta(
                    "root-1b",
                    profile = "alpha",
                    title = "主线",
                    parentSessionId = "root-1a",
                    lineageRootId = "root-1",
                    lastActiveSec = 200,
                ),
                // Two genuine forks from root-1a at row 20
                SessionBranchMeta(
                    "fork-1",
                    profile = "alpha",
                    title = "方案 A",
                    branchedFrom = "root-1a",
                    forkAfterRowId = 20L,
                    startedAtSec = 150,
                    lastActiveSec = 250,
                ),
                SessionBranchMeta(
                    "fork-2",
                    profile = "alpha",
                    title = "方案 B",
                    branchedFrom = "root-1b",
                    forkAfterRowId = 20L,
                    startedAtSec = 180,
                    lastActiveSec = 300,
                ),
                // /new reset child has resetFrom -> must NOT appear as a sibling branch!
                SessionBranchMeta(
                    "reset-child",
                    profile = "alpha",
                    title = "全新对话",
                    parentSessionId = "root-1b",
                    resetFrom = "root-1b",
                    startedAtSec = 190,
                ),
                // Subagent child -> must NOT appear as a sibling branch!
                SessionBranchMeta(
                    "sub-1",
                    profile = "alpha",
                    title = "子任务",
                    parentSessionId = "root-1b",
                    source = "subagent",
                    startedAtSec = 195,
                ),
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

    private class BatchFixture(
        val server: MockWebServer,
        api: Api,
    ) {
        var generation = 1L
        var route = 1L
        var active = true
        var allowed = true
        var blocked: String? = null
        val removed = mutableListOf<Pair<String, Set<String>>>()
        val denied = mutableSetOf<String>()
        val pinned = mutableSetOf<String>()
        val draftOrActive = mutableSetOf<String>()
        val revisions = mutableMapOf<String, Int>()
        val changed = mutableListOf<String>()

        fun owner(profile: String) = TaskOwner("https://example.invalid", "test-owner", 1, generation, profile, 1L, 0L to 0L)

        fun target(
            profile: String = "alpha",
            id: String = "s1",
            unread: Boolean? = null,
        ): BatchTarget {
            val qualified = profileSessionKey(profile, id)
            val directory = DirectorySession(qualified, setOf(qualified), "Question", 0L, false, unread = unread)
            return requireNotNull(BatchTarget.from(directory, owner(profile)))
        }

        val access =
            SessionBatchAccess(
                api.sessionControl("test-owner", GatewayCapabilityCache(), SessionWriteCoordinator()),
                ::owner,
                retains = { target, segments ->
                    active &&
                        target.owner == owner(target.profile) &&
                        (segments + target.id).none(denied::contains)
                },
                blocked = { target, segments, _, keepPinned ->
                    val ids = segments + target.id
                    when {
                        ids.any(draftOrActive::contains) -> "请先处理草稿或运行中的任务。"
                        keepPinned && ids.any(pinned::contains) -> "请先取消置顶。"
                        else -> blocked
                    }
                },
                route = { route },
                permitted = { _, _, _ -> allowed },
                changed = { changed.add(it) },
                deleted = { profile, ids -> removed.add(profile to ids) },
                unauthorized = { active = false },
                capture = { target, segments ->
                    val before = (segments + target.id).associateWith { revisions[it] }
                    val valid: () -> Boolean = { before.all { (id, revision) -> revisions[id] == revision } }
                    valid
                },
            )

        fun enqueue(json: JSONObject) {
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(json.toString()))
        }

        fun detail(
            row: BatchTarget,
            archived: Boolean = false,
            pinned: Boolean = false,
            unread: Boolean? = false,
            profile: String = row.profile,
            revision: Long = 7,
            lineage: List<String>? = null,
            title: String? = null,
        ) {
            enqueue(
                JSONObject()
                    .put("session_id", row.id)
                    .put("exists", true)
                    .put("runtime_generation", 5)
                    .put("runtime_revision", revision),
            )
            enqueue(
                JSONObject()
                    .put("id", row.id)
                    .put("source", "cli")
                    .put("profile", profile)
                    .put("runtime_generation", 5)
                    .put("runtime_revision", revision)
                    .put("pinned", if (pinned) 1 else 0)
                    .put("archived", archived)
                    .apply {
                        unread?.let { put("unread", it) }
                        lineage?.let { put("_lineage_ids", JSONArray(it)) }
                        title?.let { put("title", it) }
                    },
            )
        }

        fun deletion(
            row: BatchTarget,
            vararg others: String,
        ) = JSONObject()
            .put("ok", true)
            .put("operation", "delete")
            .put("session_id", row.id)
            .put("profile", row.profile)
            .put("revision", 8)
            .put("execution_generation", 5)
            .put("deleted_ids", JSONArray(listOf(row.id) + others.toList()))

        fun receipt(
            row: BatchTarget,
            field: String,
            flag: Boolean,
            revision: Int = 8,
            generation: Int = 5,
        ) = JSONObject()
            .put("ok", true)
            .put("session_id", row.id)
            .put("profile", row.profile)
            .put("revision", revision)
            .put("execution_generation", generation)
            .put("operation", "sidebar")
            .put(field, flag)

        fun assertReads(row: BatchTarget) {
            val path = "/api/sessions/${row.id}"
            assertEquals("$path/mutation-snapshot?profile=${row.profile}", server.takeRequest().path)
            assertEquals("$path?profile=${row.profile}", server.takeRequest().path)
        }

        fun assertMutation(
            row: BatchTarget,
            field: String,
            flag: Boolean,
            expected: Long = 7,
        ) {
            val req = server.takeRequest()
            assertEquals("PATCH", req.method)
            assertEquals("/api/sessions/${row.id}", req.path)
            val body = JSONObject(req.body.readUtf8())
            assertEquals(row.profile, body.getString("profile"))
            assertEquals(expected, body.getLong("expected_revision"))
            assertEquals(5, body.getInt("expected_generation"))
            assertTrue(body.getString("request_id").isNotBlank())
            assertEquals(flag, body.getBoolean(field))
        }
    }

    @Test
    fun batchHttpClientAndControllerSupportPatchDeletePinnedGuardUndoAndUnreadWriteGuard() =
        runBlocking {
            withDashboardTestApi { server, api ->
                with(BatchFixture(server, api)) {
                    val first = target()
                    val other = target(id = "s2")
                    val batch = SessionBatchController(access, listOf(first, other))
                    batch.review(SessionBatchAction.ARCHIVE)
                    assertEquals(0, server.requestCount)
                    batch.selectAll(false)
                    detail(first)
                    detail(other, archived = true)
                    batch.review(SessionBatchAction.ARCHIVE)
                    assertReads(first)
                    assertReads(other)
                    assertEquals(listOf(first.key), batch.prepared)
                    assertEquals(BatchPhase.Unchanged, batch.rows.getValue(other.key).phase)
                    assertEquals(setOf(first.key, other.key), batch.selection)
                    enqueue(receipt(first, "archived", true))
                    batch.confirm()
                    assertMutation(first, "archived", true)
                    assertEquals(listOf(first.key), batch.lastChange)
                    enqueue(receipt(first, "archived", false, revision = 9))
                    batch.undoLast()
                    assertMutation(first, "archived", false, 8)
                    assertTrue(batch.selection.isEmpty())
                    assertEquals(
                        false,
                        batch.rows
                            .getValue(first.key)
                            .snapshot
                            ?.archived,
                    )

                    batch.selectAll(false)
                    detail(first, revision = 9, lineage = listOf("compressed-part", first.id))
                    detail(other, pinned = true)
                    batch.review(SessionBatchAction.DELETE)
                    assertReads(first)
                    assertReads(other)
                    assertEquals(listOf(first.key), batch.prepared)
                    assertEquals(BatchPhase.Skipped, batch.rows.getValue(other.key).phase)
                    enqueue(
                        JSONObject()
                            .put("ok", true)
                            .put("session_id", first.id)
                            .put("operation", "delete")
                            .put("revision", 10)
                            .put("execution_generation", 5)
                            .put("deleted_ids", JSONArray().put(first.id).put("compressed-part")),
                    )
                    batch.confirm()
                    val req = server.takeRequest()
                    assertEquals("DELETE", req.method)
                    assertEquals("true", req.requestUrl?.queryParameter("keep_pinned"))
                    assertEquals("9", req.requestUrl?.queryParameter("expected_revision"))
                    assertEquals("5", req.requestUrl?.queryParameter("expected_generation"))
                    assertEquals("alpha", req.requestUrl?.queryParameter("profile"))
                    assertEquals(listOf("alpha" to setOf("s1", "compressed-part")), removed)
                    assertTrue(batch.lastChange.isEmpty())
                    assertEquals(setOf(other.key), batch.selection)
                }
            }
        }

    @Test
    fun deleteKeepsUnrelatedSameBotRowsEvenWhenAnotherReceiptClaimsTheyDisappeared() =
        runBlocking {
            for (exists in listOf(true, false)) {
                withDashboardTestApi { server, api ->
                    with(BatchFixture(server, api)) {
                        val first = target()
                        val other = target(id = "s2")
                        val batch = SessionBatchController(access, listOf(first, other))
                        batch.selectAll(false)
                        detail(first)
                        detail(other)
                        batch.review(SessionBatchAction.DELETE)
                        assertReads(first)
                        assertReads(other)
                        enqueue(deletion(first, other.id))
                        enqueue(
                            JSONObject()
                                .put("session_id", other.id)
                                .put("exists", exists)
                                .put("runtime_generation", 5)
                                .put("runtime_revision", 7),
                        )
                        batch.confirm()
                        assertEquals(6, server.requestCount)
                        assertEquals("DELETE", server.takeRequest().method)
                        val check = server.takeRequest()
                        assertEquals("GET", check.method)
                        assertEquals("/api/sessions/s2/mutation-snapshot?profile=alpha", check.path)
                        assertEquals(listOf("alpha" to setOf(first.id)), removed)
                        assertEquals(setOf(other.key), batch.selection)
                        assertEquals(BatchPhase.Rejected, batch.rows.getValue(other.key).phase)
                        val status = batch.rows.getValue(first.key).status
                        assertTrue(status.contains(if (exists) "仍在服务器" else "已不在服务器"))
                        assertTrue(status.contains("已保留本机记录"))
                    }
                }
            }
        }

    @Test
    fun deleteReceiptCannotAuthorizeAnUnknownProtectedOrRevokedIdEvenWithKeepPinnedOff() =
        runBlocking {
            for (protection in listOf("unknown", "draft", "active", "remote-pin", "local-pin", "denied", "regranted", "other-bot")) {
                withDashboardTestApi { server, api ->
                    with(BatchFixture(server, api)) {
                        val first = target()
                        val other =
                            target(if (protection == "other-bot") "beta" else "alpha", "s2")
                                .copy(pinned = protection == "remote-pin")
                        val rows = if (protection == "unknown") listOf(first) else listOf(first, other)
                        val batch = SessionBatchController(access, rows, setOf(first.key))
                        batch.protectPinned(false)
                        detail(first)
                        batch.review(SessionBatchAction.DELETE)
                        assertReads(first)
                        when (protection) {
                            "draft", "active" -> draftOrActive.add(other.id)
                            "local-pin" -> pinned.add(other.id)
                            "denied" -> denied.add(other.id)
                            "regranted" -> revisions[other.id] = 1
                        }
                        enqueue(deletion(first, other.id))
                        server.enqueue(MockResponse().setResponseCode(403)) // Fail fast if a forbidden read goes out.
                        batch.confirm()
                        assertEquals(protection, 3, server.requestCount)
                        assertEquals("DELETE", server.takeRequest().method)
                        assertEquals(protection, listOf("alpha" to setOf(first.id)), removed)
                        assertTrue(
                            batch.rows
                                .getValue(first.key)
                                .status
                                .contains("未核实"),
                        )
                    }
                }
            }
        }

    @Test
    fun deleteGuardsAllConfirmedSegmentsAgainWhenTheReceiptArrives() =
        runBlocking {
            for (protection in listOf("pinned", "draft", "revoked", "regranted")) {
                withDashboardTestApi { server, api ->
                    with(BatchFixture(server, api)) {
                        val first = target()
                        val batch = SessionBatchController(access, listOf(first), setOf(first.key))
                        detail(first, lineage = listOf("root-part", first.id))
                        batch.review(SessionBatchAction.DELETE)
                        assertReads(first)
                        server.enqueue(
                            MockResponse()
                                .setBody(deletion(first, "root-part").toString())
                                .setBodyDelay(150, java.util.concurrent.TimeUnit.MILLISECONDS),
                        )
                        val pending = launch { batch.confirm() }
                        kotlinx.coroutines.withTimeout(3000) { while (server.requestCount < 3) delay(5) }
                        when (protection) {
                            "pinned" -> pinned.add("root-part")
                            "draft" -> draftOrActive.add("root-part")
                            "revoked" -> denied.add("root-part")
                            "regranted" -> revisions["root-part"] = 1
                        }
                        pending.join()
                        assertEquals("DELETE", server.takeRequest().method)
                        assertTrue(protection, removed.isEmpty())
                        assertEquals(setOf(first.key), batch.selection)
                        assertEquals(BatchPhase.Unconfirmed, batch.rows.getValue(first.key).phase)
                    }
                }
            }
        }

    @Test
    fun singleDeleteReadsButCannotConfirmNewSegmentsOrADifferentTitle() =
        runBlocking {
            for (expanded in listOf(true, false)) {
                withDashboardTestApi { server, api ->
                    with(BatchFixture(server, api)) {
                        val first = target()
                        detail(
                            first,
                            lineage = if (expanded) listOf(first.id, "new-part") else listOf(first.id),
                            title = if (expanded) first.title else "Renamed elsewhere",
                        )
                        enqueue(deletion(first, "new-part"))
                        val result = access.deleteAfterSingleReview(first) { fail("Unexpected hint") }
                        assertReads(first)
                        assertEquals(2, server.requestCount)
                        assertTrue(result.exceptionOrNull() is SessionDeletionReviewChanged)
                        assertTrue(removed.isEmpty())
                        assertEquals(listOf(first.profile), changed)
                    }
                }
            }
        }

    @Test
    fun singleDeleteAcceptsAlreadyReviewedSegmentsAndAnAbsentOrNormalizedTitle() =
        runBlocking {
            withDashboardTestApi { server, api ->
                with(BatchFixture(server, api)) {
                    val original = target()
                    val first = original.copy(keys = original.keys + profileSessionKey(original.profile, "known-part"))
                    detail(first, lineage = listOf("known-part", first.id), title = "  ${first.title} ")
                    enqueue(deletion(first, "known-part"))
                    assertTrue(access.deleteAfterSingleReview(first) {}.isSuccess)
                    assertReads(first)
                    assertEquals("DELETE", server.takeRequest().method)
                    assertEquals(listOf(first.profile to setOf(first.id, "known-part")), removed)

                    val next = target(id = "s2")
                    detail(next)
                    enqueue(deletion(next))
                    assertTrue(access.deleteAfterSingleReview(next) {}.isSuccess)
                    assertReads(next)
                    assertEquals("DELETE", server.takeRequest().method)
                    assertEquals(next.profile to setOf(next.id), removed.last())
                    assertEquals(6, server.requestCount)
                }
            }
        }

    @Test
    fun deleteUsesOnlyTheIntersectionOfDirectoryLineageReviewAndReceipt() =
        runBlocking {
            withDashboardTestApi { server, api ->
                with(BatchFixture(server, api)) {
                    val row =
                        requireNotNull(
                            JSONObject()
                                .put("id", "tip")
                                .put("profile", "alpha")
                                .put("source", "cli")
                                .put("message_count", 5)
                                .put("started_at", 1)
                                .put("_lineage_root_id", "root-part")
                                .put("_lineage_ids", JSONArray(listOf("root-part", "middle-part", "tip")))
                                .directorySession("alpha"),
                        )
                    val first = requireNotNull(BatchTarget.from(row, owner("alpha")))
                    val batch = SessionBatchController(access, listOf(first), setOf(first.key))
                    detail(first)
                    batch.review(SessionBatchAction.DELETE)
                    assertReads(first)
                    // A delegate was never independently linked. An omitted root is not a deletion claim.
                    enqueue(deletion(first, "middle-part", "delegate"))
                    batch.confirm()
                    assertEquals("DELETE", server.takeRequest().method)
                    assertEquals(listOf("alpha" to setOf("tip", "middle-part")), removed)
                    assertEquals(3, server.requestCount)
                }
            }
        }

    @Test
    fun deleteRejectsLineageWithoutItsRepresentativeAndCannotWidenAnUnreviewedRequest() =
        runBlocking {
            withDashboardTestApi { server, api ->
                with(BatchFixture(server, api)) {
                    val first = target()
                    val batch = SessionBatchController(access, listOf(first), setOf(first.key))
                    detail(first, lineage = listOf("unrelated"))
                    batch.review(SessionBatchAction.DELETE)
                    assertReads(first)
                    assertTrue(batch.prepared.isEmpty())
                    assertEquals(BatchPhase.Rejected, batch.rows.getValue(first.key).phase)
                    enqueue(deletion(first, "unrelated"))
                    val result =
                        access.controller.deleteSession(
                            first.profile,
                            first.id,
                            expectedRevision = 7,
                            expectedGeneration = 5,
                            keepPinned = true,
                        )
                    check(result is SessionMutationOutcome.Applied)
                    assertEquals(setOf(first.id), result.value.deletedIds)
                    assertEquals(setOf("unrelated"), result.value.unreviewedIds)
                    assertEquals(3, server.requestCount)
                }
            }
        }

    @Test
    fun batchSameBareIdDifferentBotsIndependentReadMarksRefuseUnknownAndConflictingResponses() =
        runBlocking {
            withDashboardTestApi { server, api ->
                with(BatchFixture(server, api)) {
                    val first = target(unread = false)
                    val other = target("beta", unread = true)
                    assertEquals(first.id, other.id)
                    val batch = SessionBatchController(access, listOf(first, other))
                    batch.toggle(other.key)
                    assertEquals(setOf("mo-bot/beta/s1"), batch.selection)
                    detail(other, unread = true)
                    batch.review(SessionBatchAction.MARK_READ)
                    assertReads(other)
                    assertEquals(listOf(other.key), batch.visibleKeys)
                    batch.backToSelection()
                    assertEquals(listOf(first.key, other.key), batch.visibleKeys)
                    assertEquals(setOf(other.key), batch.selection)
                    batch.toggle(first.key)
                    detail(other, unread = true)
                    detail(first, unread = false)
                    batch.review(SessionBatchAction.MARK_READ)
                    assertReads(other)
                    assertReads(first)
                    assertEquals(listOf(other.key), batch.prepared)
                    enqueue(receipt(other, "unread", false))
                    batch.confirm()
                    assertMutation(other, "unread", false)
                    assertEquals(
                        false,
                        batch.rows
                            .getValue(other.key)
                            .snapshot
                            ?.unread,
                    )
                    assertEquals(listOf("beta"), changed)
                    batch.selectAll(false)
                    detail(first, unread = null)
                    detail(other, revision = 8)
                    batch.review(SessionBatchAction.MARK_UNREAD)
                    assertReads(first)
                    assertReads(other)
                    assertEquals(listOf(other.key), batch.prepared)
                    enqueue(receipt(other, "unread", true, 9).put("success", false))
                    batch.confirm()
                    assertMutation(other, "unread", true, 8)
                    assertEquals(BatchPhase.Unconfirmed, batch.rows.getValue(other.key).phase)
                    assertEquals(
                        false,
                        batch.rows
                            .getValue(other.key)
                            .snapshot
                            ?.unread,
                    )
                    assertNull(
                        batch.rows
                            .getValue(first.key)
                            .snapshot
                            ?.unread,
                    )
                    assertEquals(setOf(first.key, other.key), batch.selection)
                    // A failed write must never mask a genuinely new unread from a fresh page.
                    detail(first, unread = true)
                    detail(other, profile = "alpha")
                    batch.review(SessionBatchAction.MARK_UNREAD)
                    assertEquals(
                        true,
                        batch.rows
                            .getValue(first.key)
                            .snapshot
                            ?.unread,
                    )
                    assertEquals(BatchPhase.Rejected, batch.rows.getValue(other.key).phase)
                    assertTrue(batch.prepared.isEmpty())
                    assertEquals(16, server.requestCount)
                }
            }
        }

    @Test
    fun batchRejectsStaleAccessWrongInstanceRoutesVersionConflictsAndReentrantWrites() =
        runBlocking {
            withDashboardTestApi { server, api ->
                with(BatchFixture(server, api)) {
                    val one = target()
                    val two = target(id = "s2")
                    val batch = SessionBatchController(access, listOf(one, two))
                    batch.toggle(one.key)
                    detail(one)
                    batch.review(SessionBatchAction.PIN)
                    assertReads(one)
                    route++
                    batch.confirm()
                    assertEquals(2, server.requestCount)
                    detail(one)
                    batch.review(SessionBatchAction.PIN)
                    assertReads(one)
                    server.enqueue(MockResponse().setResponseCode(409))
                    batch.confirm()
                    assertMutation(one, "pinned", true)
                    assertEquals(BatchPhase.Rejected, batch.rows.getValue(one.key).phase)
                    assertNull(batch.rows.getValue(one.key).undo)
                    assertEquals(5, server.requestCount)
                    batch.toggle(two.key)
                    detail(one)
                    detail(two)
                    batch.review(SessionBatchAction.PIN)
                    assertReads(one)
                    assertReads(two)
                    server.enqueue(
                        MockResponse()
                            .setBody(receipt(one, "pinned", true).toString())
                            .setBodyDelay(120, java.util.concurrent.TimeUnit.MILLISECONDS),
                    )
                    val pending = launch { batch.confirm() }
                    kotlinx.coroutines.withTimeout(3000) {
                        while (server.requestCount < 10) delay(5)
                    }
                    batch.confirm()
                    generation++
                    pending.join()
                    assertMutation(one, "pinned", true)
                    assertTrue(batch.selection.containsAll(listOf(one.key, two.key)))
                    assertTrue(batch.lastChange.isEmpty())
                    assertFalse(batch.busy)
                    allowed = false
                    batch.review(SessionBatchAction.ARCHIVE)
                    assertEquals(10, server.requestCount)

                    val next = SessionBatchController(access, listOf(target()))
                    next.selectAll(false)
                    next.review(SessionBatchAction.MARK_READ)
                    assertEquals(10, server.requestCount)
                    next.backToSelection()
                    allowed = true
                    blocked = "尚有草稿"
                    next.review(SessionBatchAction.DELETE)
                    assertEquals(10, server.requestCount)
                    val bad = one.copy(owner = owner("beta"))
                    assertFalse(bad.accepts())
                    val wrong = one.copy(owner = owner("alpha").copy(account = "other"))
                    try {
                        access.controller.reviewSession(wrong) {}
                        fail("Expected an account mismatch before HTTP")
                    } catch (e: ApiException) {
                        assertEquals(403, e.httpCode)
                    }
                    assertEquals(10, server.requestCount)
                }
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
                            JSONObject().put("key", "busy").put("value", remoteMode.wire)
                        }
                        else -> JSONObject()
                    }
                }
            val executedRpc = mutableListOf<Pair<String, JSONObject>>()
            val controller = QueueExecutionController(BusyInputModeStore(InMemoryBusyModeStorage()), modeGateway, profile = "alpha")
            assertEquals(BusyInputMode.INTERRUPT, controller.refreshBusyMode())
            assertTrue(controller.updateBusyMode(BusyInputMode.STEER))
            assertEquals(BusyInputMode.STEER, controller.state.busyInputMode)
            failModeSave = true
            assertFalse(controller.updateBusyMode(BusyInputMode.QUEUE))
            assertEquals(BusyInputMode.STEER, controller.state.busyInputMode)
            assertFalse(controller.state.confirmed)

            // Release and local dispatch use independent consent. No ACK may unpark unselected messages.
            val heldQueue =
                ServerQueue(
                    "s1",
                    "ep1",
                    null,
                    true,
                    listOf(
                        ServerQueueRow(
                            "adm-1",
                            "in-1",
                            "排队消息",
                            "queued",
                            false,
                            true,
                            false,
                            identity = QueueIdentity(phoneTextDigest("alpha"), 1, 4, null, false),
                        ),
                    ),
                    4,
                    1,
                    true,
                )
            val resume = QueueDecision(heldQueue)
            val handle =
                JSONObject()
                    .put("ref", JSONObject().put("session_id", "s1").put("profile_id", "alpha"))
                    .put("instance_id", "gateway")
                    .put("authority_epoch", 4)
                    .put("revision", 12)
                    .put("execution_generation", 1)
                    .put("execution_state", "idle")
            val localItems = listOf(QueuedPrompt("l1", "第一条"), QueuedPrompt("l2", "第二条"))
            val chat =
                SessionState("local").apply {
                    botProfile = "alpha"
                    sessionId = "s1"
                    saveComposer(ComposerQueue(localItems, paused = true))
                }
            assertTrue(resume.receipt(handle, heldQueue) is TaskReceipt.Unconfirmed)
            assertTrue(chat.queue.paused)
            assertTrue(heldQueue.held)
            val released = heldQueue.copy(held = false)
            assertTrue(resume.receipt(handle, released) is TaskReceipt.Completed)
            assertFalse(released.held)
            assertTrue(chat.queue.paused)
            val owner = TaskOwner("https://one.test", "id", 1, 2, "alpha", 7, 4L to 1L)
            val pick =
                LocalQueueAction(
                    TaskLocation.capture(owner, chat, 1),
                    chat.queue,
                    LocalQueueOperation.SendOne,
                    localItems[1],
                    2,
                    null,
                )
            val sentIds = mutableListOf<String>()
            pick.single(chat)?.let { sentIds += it.id }
            assertEquals(listOf("l2"), sentIds)
            assertTrue(chat.saveComposer(pick.remainingAfterSingle()))
            assertTrue(chat.queue.paused)
            assertEquals(listOf("l1"), chat.queue.entries.map { it.id })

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

            suspend fun dispatch(
                choice: GranularStopTarget,
                slow: Boolean = false,
            ): TaskReceipt =
                performTargetStop(
                    choice,
                    current = { true },
                    running = true,
                    pauseGoal = {
                        val step = choice.steps.single { it.method == "session.control" }
                        executedRpc += step.method to step.params
                        true
                    },
                    interrupt = {
                        val step = choice.steps.single { it.method == "session.interrupt" }
                        executedRpc += step.method to step.params
                        TaskReceipt.Acknowledged("停止请求已送达")
                    },
                    stopChild = { id ->
                        if (slow) delay(200)
                        val step = choice.steps.single()
                        assertEquals(id, step.params.getString("subagent_id"))
                        executedRpc += step.method to step.params
                        TaskReceipt.Acknowledged("子代理已收到请求")
                    },
                    stopProcesses = { error("wrong tier") },
                )
            assertTrue(dispatch(subTarget) is TaskReceipt.Acknowledged)
            assertEquals(listOf("subagent.interrupt"), executedRpc.map { it.first })
            assertEquals("sub-42", executedRpc.single().second.getString("subagent_id"))

            // Execute entire goal stop -> pauses goal THEN interrupts turn with hold_queue=true.
            val goalTarget = targets.first { it.tier == StopGranularityTier.ENTIRE_GOAL_OR_TASK }
            assertTrue(goalTarget.requiresConfirmation)
            executedRpc.clear()
            assertTrue(dispatch(goalTarget) is TaskReceipt.Acknowledged)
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
            val slowController = QueueExecutionController(BusyInputModeStore(InMemoryBusyModeStorage()), slowModeGateway, profile = "alpha")
            slowController.refreshBusyMode()
            assertEquals(BusyInputMode.QUEUE, slowController.state.busyInputMode)
            val modeJob = launch { slowController.updateBusyMode(BusyInputMode.STEER) }
            delay(15)
            assertTrue(slowController.state.busyModeSyncing)
            modeJob.cancelAndJoin()
            assertFalse(slowController.state.busyModeSyncing)
            assertEquals(BusyInputMode.QUEUE, slowController.state.busyInputMode)

            val gate = TaskActionGate()
            val stopJob = launch { gate.run { dispatch(subTarget, slow = true) } }
            delay(15)
            assertTrue(gate.busy)
            assertTrue(gate.run { error("reentrant stop") } is TaskReceipt.Refused)
            stopJob.cancelAndJoin()
            assertFalse(gate.busy)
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
                server.enqueue(
                    MockResponse().setResponseCode(200).addHeader("Content-Type", "application/json").setBody(capPayload.toString()),
                )
                server.enqueue(
                    MockResponse().setResponseCode(404).addHeader("Content-Type", "application/json").setBody("""{"detail":"not found"}"""),
                )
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
