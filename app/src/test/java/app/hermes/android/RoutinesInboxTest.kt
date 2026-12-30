package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class RoutinesInboxTest {
    private class FakeRoutinesGateway(
        override val dashboardOrigin: String = "https://hermes.invalid",
        var authGen: Long = 1L,
        var contract: NativeChatContract = NativeChatContract.SessionAuthority,
        var onList: suspend (profile: String, limit: Int) -> JSONObject = { _, _ ->
            JSONObject().put("items", JSONArray()).put("unread_count", 0)
        },
        var onRead: suspend (profile: String, sessionId: String, read: Boolean) -> JSONObject = { _, sid, read ->
            JSONObject().put("session_id", sid).put("unread", !read)
        },
    ) : RoutinesInboxGateway {
        val listCalls = mutableListOf<Pair<String, Int>>()
        val readCalls = mutableListOf<Triple<String, String, Boolean>>()

        override val authenticationGeneration: Long get() = authGen

        override suspend fun <T> withProfileWorkspace(
            profile: String,
            expectedAuthentication: Long,
            block: suspend (
                contract: NativeChatContract,
                connectionGeneration: Long,
                call: suspend (method: String, params: JSONObject) -> JSONObject,
            ) -> T,
        ): T {
            if (authGen != expectedAuthentication) throw nativeAuthenticationChanged()
            return block(contract, 1L) { method, params ->
                assertEquals("inbox.list", method)
                val limit = params.getInt("limit")
                listCalls.add(profile to limit)
                onList(profile, limit)
            }
        }

        override suspend fun callInboxRead(
            profile: String,
            sessionId: String,
            read: Boolean,
            expectedAuthentication: Long,
            beforeSend: () -> Unit,
        ): JSONObject {
            if (authGen != expectedAuthentication) throw nativeAuthenticationChanged()
            beforeSend()
            readCalls.add(Triple(profile, sessionId, read))
            return onRead(profile, sessionId, read)
        }
    }

    private fun itemRow(
        sid: String,
        jobId: String = "job-1",
        jobName: String = "每日巡检",
        deliveredAt: Long = 1_700_000_100L,
        preview: String = "巡检完成",
        unread: Boolean = true,
        running: Any? = false,
    ): JSONObject =
        JSONObject()
            .put("session_id", sid)
            .put("job_id", jobId)
            .put("job_name", jobName)
            .put("delivered_at", deliveredAt)
            .put("preview", preview)
            .put("unread", unread)
            .apply {
                if (running !== OMIT) put("running", running)
            }

    private companion object {
        val OMIT = Any()
    }

    @Test
    fun missingOrRunningFlagFailsClosedForContinuationAndMarkRead() =
        runTest {
            val gateway =
                FakeRoutinesGateway(
                    onList = { _, _ ->
                        JSONObject()
                            .put(
                                "items",
                                JSONArray()
                                    .put(itemRow("cron-missing", running = OMIT, unread = true))
                                    .put(itemRow("cron-nonbool", running = "false", unread = true))
                                    .put(itemRow("cron-running", running = true, unread = true)),
                            ).put("unread_count", 3)
                    },
                )
            val client = RoutinesInboxClient(gateway, "acct-1", GatewayCapabilityCache())
            val snap = client.list("ops")

            assertTrue(snap.supported)
            assertEquals(3, snap.items.size)
            assertEquals(0, snap.unreadCount)
            for (sid in listOf("cron-missing", "cron-nonbool", "cron-running")) {
                val item = snap.items.single { it.sessionId == sid }
                assertTrue("$sid must fail closed as running", item.running)
                assertFalse("$sid must not appear unread while running", item.unread)
                assertFalse(client.canContinue("ops", sid))
                val contErr = runCatching { client.prepareContinuation("ops", sid, "继续") }.exceptionOrNull()
                assertTrue(contErr is ApiException && contErr.httpCode == 409)
                val readErr = runCatching { client.markRead("ops", sid, read = true) }.exceptionOrNull()
                assertTrue(readErr is ApiException && readErr.httpCode == 409)
            }
            assertTrue("Running or missing-running items must never send inbox.read", gateway.readCalls.isEmpty())
        }

    @Test
    fun whitespacePreviewMatchesRealChangesRejectAndReadStateNeverBlocksContinuation() =
        runTest {
            val gateway =
                FakeRoutinesGateway(
                    onList = { _, _ ->
                        JSONObject()
                            .put(
                                "items",
                                JSONArray().put(
                                    itemRow(
                                        sid = "cron-done",
                                        jobId = " j-1 ",
                                        jobName = " 晨报 ",
                                        deliveredAt = 1_700_000_500L,
                                        preview = "  今天系统正常 \n ",
                                        unread = true,
                                        running = false,
                                    ),
                                ),
                            ).put("unread_count", 1)
                    },
                )
            val client = RoutinesInboxClient(gateway, "acct-1", GatewayCapabilityCache())
            val snap = client.list("ops")
            val item = snap.items.single()
            assertEquals("j-1", item.jobId)
            assertEquals("晨报", item.jobName)
            assertEquals("今天系统正常", item.preview)
            assertTrue(client.canContinue("ops", "cron-done"))

            // Reject real temporal / content / source changes with 0 outbound calls.
            val changedCases =
                listOf(
                    item.copy(deliveredAtEpochSec = item.deliveredAtEpochSec + 1L),
                    item.copy(preview = "不同内容"),
                    item.copy(jobId = "j-2"),
                    item.copy(jobName = "另一任务"),
                    item.copy(profile = "other"),
                    item.copy(unread = false),
                )
            for (stale in changedCases) {
                val err = runCatching { client.markRead("ops", "cron-done", read = true, reviewed = stale) }.exceptionOrNull()
                assertTrue(err is NativeGatewayRpcException && err.code == 4003)
            }
            assertTrue(gateway.readCalls.isEmpty())

            // Whitespace-only preview difference MUST succeed.
            val paddedReviewed = item.copy(preview = "  今天系统正常 \n\t ")
            val marked = client.markRead("ops", "cron-done", read = true, reviewed = paddedReviewed)
            assertFalse(marked.unread)
            assertEquals(0, client.cachedSnapshot("ops").unreadCount)
            assertEquals(listOf(Triple("ops", "cron-done", true)), gateway.readCalls)

            // Already-read finished item MUST still allow continuation.
            assertTrue(client.canContinue("ops", "cron-done"))
            val continuation = client.prepareContinuation("ops", "cron-done", "  补充排查磁盘  ")
            assertEquals(InboxContinuationRequest("ops", "cron-done", "补充排查磁盘"), continuation)
        }

    @Test
    fun offlineTimeoutAndConcurrentStaleListResponsesPreserveValidCache() =
        runTest {
            var mode = "ok"
            val firstGate = CompletableDeferred<Unit>()
            var callIndex = 0
            val gateway =
                FakeRoutinesGateway(
                    onList = { _, _ ->
                        when (mode) {
                            "ok" ->
                                JSONObject()
                                    .put("items", JSONArray().put(itemRow("cron-1", deliveredAt = 1_700_000_100L, preview = "第一版")))
                                    .put("unread_count", 1)
                            "offline" -> throw UnknownHostException("offline")
                            "timeout" -> throw SocketTimeoutException("timed out")
                            "race" -> {
                                val idx = ++callIndex
                                if (idx == 1) {
                                    firstGate.await()
                                    JSONObject()
                                        .put("items", JSONArray().put(itemRow("cron-old", deliveredAt = 1_700_000_050L, preview = "慢响应")))
                                        .put("unread_count", 1)
                                } else {
                                    JSONObject()
                                        .put("items", JSONArray().put(itemRow("cron-new", deliveredAt = 1_700_000_900L, preview = "新响应")))
                                        .put("unread_count", 1)
                                }
                            }
                            else -> error(mode)
                        }
                    },
                )
            val client = RoutinesInboxClient(gateway, "acct-1", GatewayCapabilityCache())
            val initial = client.list("ops")
            assertEquals(listOf("cron-1"), initial.items.map { it.sessionId })

            // Offline preserves cached items.
            mode = "offline"
            val offlineSnap = client.list("ops")
            assertNotNull(offlineSnap.error)
            assertEquals(listOf("cron-1"), offlineSnap.items.map { it.sessionId })
            assertTrue(client.canContinue("ops", "cron-1"))

            // Timeout preserves cached items.
            mode = "timeout"
            val timeoutSnap = client.list("ops")
            assertNotNull(timeoutSnap.error)
            assertEquals(listOf("cron-1"), timeoutSnap.items.map { it.sessionId })

            // Out-of-order concurrent list responses: slower older request MUST NOT overwrite newer snapshot.
            mode = "race"
            val slow = async { client.list("ops") }
            val fast = async { client.list("ops") }
            val fastSnap = fast.await()
            assertEquals(listOf("cron-new"), fastSnap.items.map { it.sessionId })
            firstGate.complete(Unit)
            val slowSnap = slow.await()
            assertEquals(listOf("cron-new"), slowSnap.items.map { it.sessionId })
            assertEquals(listOf("cron-new"), client.cachedSnapshot("ops").items.map { it.sessionId })
        }

    @Test
    fun contradictoryReceiptsAndRevocationOrAuthDriftNeverMutateLocalState() =
        runTest {
            val gateway =
                FakeRoutinesGateway(
                    onList = { _, _ ->
                        JSONObject()
                            .put(
                                "items",
                                JSONArray()
                                    // Duplicate rows for the same session deduplicate deterministically.
                                    .put(itemRow("cron-1", deliveredAt = 1_700_000_100L, preview = "旧", running = false))
                                    .put(itemRow("cron-1", deliveredAt = 1_700_000_200L, preview = "新", running = false))
                                    // Same timestamp conflicting running flag fails closed to running=true.
                                    .put(itemRow("cron-conflict", deliveredAt = 1_700_000_300L, preview = "完", running = false))
                                    .put(itemRow("cron-conflict", deliveredAt = 1_700_000_300L, preview = "跑", running = true)),
                            ).put("unread_count", 2)
                    },
                )
            val client = RoutinesInboxClient(gateway, "acct-1", GatewayCapabilityCache())
            val snap = client.list("ops")
            assertEquals(2, snap.items.size)
            val kept = snap.items.single { it.sessionId == "cron-1" }
            assertEquals(1_700_000_200L, kept.deliveredAtEpochSec)
            assertEquals("新", kept.preview)
            assertTrue(snap.items.single { it.sessionId == "cron-conflict" }.running)

            // Contradictory receipt with running=true or wrong session/unread must throw maybeAccepted and preserve unread=true.
            val badReceipts =
                listOf(
                    JSONObject().put("session_id", "cron-1").put("unread", false).put("running", true),
                    JSONObject().put("session_id", "other").put("unread", false),
                    JSONObject().put("session_id", "cron-1").put("unread", true),
                    JSONObject().put("session_id", "cron-1").put("unread", false).put("delivered_at", 1_700_000_999L),
                    JSONObject().put("session_id", "cron-1").put("unread", false).put("job_id", "wrong-job"),
                )
            for (bad in badReceipts) {
                gateway.onRead = { _, _, _ -> bad }
                val err = runCatching { client.markRead("ops", "cron-1", read = true) }.exceptionOrNull()
                assertTrue(err is ApiException && err.maybeAccepted)
                assertTrue(
                    client
                        .cachedSnapshot("ops")
                        .items
                        .single { it.sessionId == "cron-1" }
                        .unread,
                )
            }

            // Auth generation drift aborts markRead with 0 new outbound calls.
            val readsBefore = gateway.readCalls.size
            val driftErr =
                runCatching {
                    client.markRead("ops", "cron-1", read = true, retained = {
                        gateway.authGen = 2L
                        true
                    })
                }.exceptionOrNull()
            assertNotNull(driftErr)
            assertEquals(readsBefore, gateway.readCalls.size)

            // Revoking profile clears snapshot and blocks further reads.
            client.retainProfiles(setOf("other"))
            assertTrue(client.cachedSnapshot("ops").items.isEmpty())
            assertFalse(client.canContinue("ops", "cron-1"))
        }

    @Test
    fun readTrackerEnforcesRealReadingIntentAndReplyStateRespectsOfflineAndRunning() =
        runTest {
            val tracker = RoutinesInboxReadTracker()
            val runningItem = RoutinesInboxItem("s1", "ops", "j1", "晨报", 100L, "执行中", unread = true, running = true)
            val finishedUnread = runningItem.copy(running = false, preview = "已完成", deliveredAtEpochSec = 200L)
            val finishedRead = finishedUnread.copy(unread = false)

            // Must never mark read in list, while running, while offline, or before body is measured/ready/resumed.
            assertFalse(tracker.shouldTriggerMarkRead(inDetail = false, item = finishedUnread, bodyMeasured = true, isResumed = true))
            assertFalse(tracker.shouldTriggerMarkRead(inDetail = true, item = runningItem, bodyMeasured = true, isResumed = true))
            assertFalse(tracker.shouldTriggerMarkRead(inDetail = true, item = finishedUnread, bodyMeasured = false, isResumed = true))
            assertFalse(tracker.shouldTriggerMarkRead(inDetail = true, item = finishedUnread, bodyMeasured = true, isResumed = false))
            assertFalse(
                tracker.shouldTriggerMarkRead(
                    inDetail = true,
                    item = finishedUnread,
                    bodyMeasured = true,
                    isResumed = true,
                    online = false,
                ),
            )
            assertFalse(
                tracker.shouldTriggerMarkRead(
                    inDetail = true,
                    item = finishedUnread,
                    bodyMeasured = true,
                    isResumed = true,
                    bodyReady = false,
                ),
            )

            // Failed attempt does not lock out retry; successful attempt acknowledges once per delivery timestamp.
            var calls = 0
            assertFalse(
                tracker.runMarkReadIfEligible(true, finishedUnread, true, true) {
                    calls++
                    Result.failure(SocketTimeoutException("timeout"))
                },
            )
            assertEquals(1, calls)
            assertFalse(tracker.hasAcknowledged(finishedUnread))

            assertTrue(
                tracker.runMarkReadIfEligible(true, finishedUnread, true, true) {
                    calls++
                    Result.success(Unit)
                },
            )
            assertEquals(2, calls)
            assertTrue(tracker.hasAcknowledged(finishedUnread))
            assertFalse(tracker.shouldTriggerMarkRead(true, finishedUnread, true, true))

            // New delivery timestamp on same session is eligible again.
            val newerDelivery = finishedUnread.copy(deliveredAtEpochSec = 300L)
            assertTrue(tracker.shouldTriggerMarkRead(true, newerDelivery, true, true))

            // List filtering excludes running items from UNREAD and deduplicates identical (profile, sessionId).
            val filteredAll = filterRoutinesInboxItems(listOf(runningItem, finishedUnread), RoutinesInboxFilter.ALL)
            assertEquals(1, filteredAll.size)
            assertEquals(200L, filteredAll.single().deliveredAtEpochSec)
            assertTrue(filterRoutinesInboxItems(listOf(runningItem), RoutinesInboxFilter.UNREAD).isEmpty())
            assertEquals(
                "任务正在执行中…",
                resolveInboxListPreview(runningItem.copy(preview = "   "), denied = false, emptyBody = true),
            )
            assertEquals(
                "该定时任务正在运行，完成后将展示完整结果。",
                resolveInboxDetailBody(null, "", running = true, denied = false, emptyBody = true),
            )

            // Offline submit preserves draft; already-read finished item still allows edit & submit.
            val draftState = RoutinesInboxReplyState(draft = "请补充明细")
            assertFalse(canEditInboxReply(runningItem, draftState))
            assertTrue(canEditInboxReply(finishedRead, draftState))
            assertTrue(canSubmitInboxReply(finishedRead, draftState, online = true, hasReplyHandler = true))
            val offlineResult = beginInboxReplySubmit(finishedRead, draftState, online = false)
            assertFalse(offlineResult.sending)
            assertEquals("请补充明细", offlineResult.draft)
            assertNotNull(offlineResult.error)
            val afterSuccess = finishInboxReplySubmit(draftState.copy(sending = true), Result.success(Unit))
            assertEquals("", afterSuccess.draft)
            assertNull(afterSuccess.error)
        }

    @Test
    fun handleInboxReplyAndContinuePropagatesBooleanAndGuardsDraftClearing() =
        runTest {
            val item = RoutinesInboxItem("cron-1", "ops", "j1", "晨报", 100L, "已完成", unread = false, running = false)
            val cleared = mutableListOf<Pair<String, String>>()
            val continueArgs = mutableListOf<Triple<String, String, String>>()

            // Success clears draft and returns Result.success(Unit) with trimmed reply.
            val ok =
                handleInboxReplyAndContinue(
                    item = item,
                    reply = "  继续分析  ",
                    onContinueInChat = { prof, sid, reply ->
                        continueArgs.add(Triple(prof, sid, reply))
                        true
                    },
                    clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                )
            assertTrue(ok.isSuccess)
            assertEquals(listOf(Triple("ops", "cron-1", "继续分析")), continueArgs)
            assertEquals(listOf("ops" to "cron-1"), cleared)

            // Failure (onContinueInChat == false) preserves draft and surfaces explicit error.
            cleared.clear()
            val denied =
                handleInboxReplyAndContinue(
                    item = item,
                    reply = "保留的草稿",
                    onContinueInChat = { _, _, _ -> false },
                    clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                )
            assertTrue(denied.isFailure)
            assertEquals(ROUTINE_CONTINUE_FAILED_MESSAGE, denied.exceptionOrNull()?.message)
            assertTrue(cleared.isEmpty())

            // Exception preserves draft and surfaces failure.
            val thrown =
                handleInboxReplyAndContinue(
                    item = item,
                    reply = "异常草稿",
                    onContinueInChat = { _, _, _ -> throw IllegalStateException("会话已过期") },
                    clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                )
            assertTrue(thrown.isFailure)
            assertEquals("会话已过期", thrown.exceptionOrNull()?.message)
            assertTrue(cleared.isEmpty())

            // Auth change mid-call prevents clearing draft even if open returned true.
            var stillCurrent = true
            val drifted =
                handleInboxReplyAndContinue(
                    item = item,
                    reply = "跨账号草稿",
                    onContinueInChat = { _, _, _ ->
                        stillCurrent = false
                        true
                    },
                    clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                    isStillCurrent = { stillCurrent },
                )
            assertTrue(drifted.isSuccess)
            assertTrue("Must not clear draft after auth drift", cleared.isEmpty())

            // Blank reply and stale caller before call invoke nothing and never clear draft.
            val callsBefore = continueArgs.size
            assertTrue(
                handleInboxReplyAndContinue(
                    item = item,
                    reply = "   ",
                    onContinueInChat = { prof, sid, reply ->
                        continueArgs.add(Triple(prof, sid, reply))
                        true
                    },
                    clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                ).isFailure,
            )
            assertTrue(
                handleInboxReplyAndContinue(
                    item = item,
                    reply = "过期入口",
                    onContinueInChat = { prof, sid, reply ->
                        continueArgs.add(Triple(prof, sid, reply))
                        true
                    },
                    clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                    isStillCurrent = { false },
                ).isFailure,
            )
            assertEquals(callsBefore, continueArgs.size)
            assertTrue(cleared.isEmpty())
        }

    @Test
    fun dispatchRoutineContinuationDismissesOnlyOnVerifiedTrueResult() {
        var dismissed = 0
        var fallbackCalls = 0

        // True result on active page dismisses once and never calls fallback.
        assertTrue(
            dispatchRoutineContinuation(
                profile = "ops",
                sessionId = "cron-1",
                reply = "继续",
                isCurrentPage = { true },
                continueWithResult = { _, _, _ -> true },
                fallbackContinue = { _, _, _ -> fallbackCalls++ },
                onDismiss = { dismissed++ },
            ),
        )
        assertEquals(1, dismissed)
        assertEquals(0, fallbackCalls)

        // False result keeps the route open and propagates false.
        assertFalse(
            dispatchRoutineContinuation(
                profile = "ops",
                sessionId = "cron-1",
                reply = "继续",
                isCurrentPage = { true },
                continueWithResult = { _, _, _ -> false },
                fallbackContinue = { _, _, _ -> fallbackCalls++ },
                onDismiss = { dismissed++ },
            ),
        )
        assertEquals(1, dismissed)
        assertEquals(0, fallbackCalls)

        // Inactive page ignores the continuation entirely.
        var resultHandlerCalls = 0
        assertFalse(
            dispatchRoutineContinuation(
                profile = "ops",
                sessionId = "cron-1",
                reply = "继续",
                isCurrentPage = { false },
                continueWithResult = { _, _, _ ->
                    resultHandlerCalls++
                    true
                },
                fallbackContinue = { _, _, _ -> fallbackCalls++ },
                onDismiss = { dismissed++ },
            ),
        )
        assertEquals(0, resultHandlerCalls)
        assertEquals(0, fallbackCalls)
        assertEquals(1, dismissed)

        // Missing CompositionLocal fails closed with zero side effects (no fallback call, never dismisses).
        assertFalse(
            dispatchRoutineContinuation(
                profile = "ops",
                sessionId = "cron-1",
                reply = "继续",
                isCurrentPage = { true },
                continueWithResult = null,
                fallbackContinue = { _, _, _ -> fallbackCalls++ },
                onDismiss = { dismissed++ },
            ),
        )
        assertEquals(0, fallbackCalls)
        assertEquals(1, dismissed)
    }

    @Test
    fun finishInboxReplySubmitAndSubmitGuardPreventDraftLossItemSwitchCorruptionAndDoubleTap() {
        val itemA = RoutinesInboxItem("cron-a", "ops", "ja", "晨报", 100L, "ok", unread = false, running = false)
        val itemB = RoutinesInboxItem("cron-b", "ops", "jb", "晚报", 200L, "ok", unread = false, running = false)
        val cleared = mutableListOf<Pair<String, String>>()

        // Failure keeps draft and surfaces default message.
        val failed =
            finishInboxReplySubmit(
                state = RoutinesInboxReplyState(draft = "保留草稿", sending = true),
                result = Result.failure(IllegalStateException("")),
                item = itemA,
                clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                currentItem = itemA,
                submittedDraft = "保留草稿",
            )
        assertEquals("保留草稿", failed.draft)
        assertFalse(failed.sending)
        assertEquals(ROUTINE_CONTINUE_FAILED_MESSAGE, failed.error)
        assertTrue(cleared.isEmpty())

        // Success clears draft only when item, draft, and target match.
        val ok =
            finishInboxReplySubmit(
                state = RoutinesInboxReplyState(draft = "待续写 ", sending = true),
                result = Result.success(Unit),
                item = itemA,
                clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                currentItem = itemA,
                submittedDraft = "待续写 ",
            )
        assertEquals("", ok.draft)
        assertFalse(ok.sending)
        assertNull(ok.error)
        assertEquals(listOf("ops" to "cron-a"), cleared)

        // Newer draft typed while in flight is never wiped.
        cleared.clear()
        val newerDraftState = RoutinesInboxReplyState(draft = "新草稿", sending = true)
        val afterNewerDraft =
            finishInboxReplySubmit(
                state = newerDraftState,
                result = Result.success(Unit),
                item = itemA,
                clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                currentItem = itemA,
                submittedDraft = "旧草稿",
            )
        assertEquals("新草稿", afterNewerDraft.draft)
        assertFalse(afterNewerDraft.sending)
        assertTrue(cleared.isEmpty())

        // Switching selected item ignores stale success & failure completely.
        val itemBState = RoutinesInboxReplyState(draft = "B的草稿", sending = false)
        assertEquals(
            itemBState,
            finishInboxReplySubmit(
                state = itemBState,
                result = Result.success(Unit),
                item = itemA,
                clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                currentItem = itemB,
                submittedDraft = "A的草稿",
            ),
        )
        assertEquals(
            itemBState,
            finishInboxReplySubmit(
                state = itemBState,
                result = Result.failure(IllegalStateException("A失败")),
                item = itemA,
                clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                currentItem = itemB,
                submittedDraft = "A的草稿",
            ),
        )
        assertTrue(cleared.isEmpty())

        // Auth change / unmounted screen ignores stale success & failure completely.
        assertEquals(
            itemBState,
            finishInboxReplySubmit(
                state = itemBState,
                result = Result.success(Unit),
                item = itemB,
                clearReplyDraft = { prof, sid -> cleared.add(prof to sid) },
                currentItem = itemB,
                submittedDraft = "B的草稿",
                isCurrentTarget = false,
            ),
        )
        assertTrue(cleared.isEmpty())

        // Submit guard blocks concurrent double-tap until released; releasing old token does not clear new run.
        val guard = InboxReplySubmitGuard()
        val firstToken = requireNotNull(guard.tryAcquire())
        assertTrue(guard.inFlight)
        assertTrue(guard.isActive(firstToken))
        assertNull(guard.tryAcquire())
        guard.release(firstToken)
        assertFalse(guard.inFlight)
        val secondToken = requireNotNull(guard.tryAcquire())
        guard.release(firstToken)
        assertTrue(guard.isActive(secondToken))
        guard.release(secondToken)
        assertFalse(guard.inFlight)
    }
}
