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
}
