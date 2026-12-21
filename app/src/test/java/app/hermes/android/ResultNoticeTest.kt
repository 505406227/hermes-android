package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ResultNoticeTest {
    private val owner = ResultReminderOwner("account-private", "https://example.invalid", "private-user")
    private val source = ResultSource(ResultKind.Native, "alpha", "private-room", "first", "private-title")
    private val entry = TaskResult(source, 10L, "任务已完成", "private-body")

    @Test fun afterProcessRestartOnlyTheLatestReceiptCanOpenExactlyOnce() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val issued = ResultNoticeLinks(prefs)
        val first = requireNotNull(issued.issue(requireNotNull(entry.noticeFor(owner))))
        val second = requireNotNull(issued.issue(requireNotNull(entry.copy(source = source.copy(task = "new")).noticeFor(owner))))
        val restored = ResultNoticeLinks(prefs)
        restored.remove(listOf(first.notice))
        assertFalse(restored.pending(first.notice))
        assertTrue(restored.pending(second.notice))
        assertNull(restored.take(first))
        assertNull(restored.take(second.copy(token = first.token)))
        assertNull(restored.take(second.copy(notice = second.notice.copy(tag = "other-account"))))
        assertEquals(second.notice, restored.take(second)?.notice)
        assertNull(ResultNoticeLinks(prefs).take(second))
        for (secret in listOf(second.token, owner.origin, owner.userId, source.title, source.owner, entry.body)) {
            assertFalse(second.toString().contains(secret))
        }
    }

    @Test fun disableReenableReadingAndAccountSwitchCannotReviveOutstandingLinks() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val links = ResultNoticeLinks(prefs)
        val notice = requireNotNull(entry.noticeFor(owner))
        val disabled = requireNotNull(links.issue(notice))
        assertTrue(links.saveSetting("opted-in", false))
        assertTrue(links.saveSetting("opted-in", true))
        assertNull(ResultNoticeLinks(prefs).take(disabled))
        val read = requireNotNull(links.issue(notice))
        links.remove(listOf(notice))
        assertNull(ResultNoticeLinks(prefs).take(read))
        val switched = requireNotNull(links.issue(notice))
        links.clear()
        assertNull(ResultNoticeLinks(prefs).take(switched))
        assertTrue(prefs.getBoolean("opted-in", false))
    }

    @Test fun capturedLinkCannotWithdrawAReissuedOrReplacedGroupOrFailureNotice() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val links = ResultNoticeLinks(prefs)
        for (kind in listOf(ResultKind.Native, ResultKind.Group)) {
            val result = entry.copy(source = source.copy(kind = kind), failed = true)
            val old = requireNotNull(result.noticeFor(owner))
            val first = requireNotNull(links.issue(old))
            val snapshot = requireNotNull(ResultNoticeLinks(prefs).snapshot(old))
            assertEquals(first, snapshot)
            assertTrue(links.matches(snapshot))
            val updated = requireNotNull(links.issue(old))
            assertFalse(links.matches(snapshot))
            assertTrue(links.matches(updated))
            val replacement = requireNotNull(result.copy(source = result.source.copy(task = "second")).noticeFor(owner))
            val next = requireNotNull(links.issue(replacement))
            assertFalse(links.matches(updated))
            assertTrue(links.matches(next))
            assertNull(links.snapshot(old))
        }
    }

    @Test fun aColdStartPrunesMissingBotLinksWithoutTouchingAnotherConversation() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val firstProcess = ResultNoticeLinks(prefs)
        val revoked = requireNotNull(firstProcess.issue(requireNotNull(entry.noticeFor(owner))))
        val visible =
            requireNotNull(firstProcess.issue(requireNotNull(entry.copy(source = source.copy(profile = "other")).noticeFor(owner))))
        ResultNoticeLinks(prefs).retain(listOf(visible.notice))
        val resumed = ResultNoticeLinks(prefs)
        assertNull(resumed.take(revoked))
        assertEquals(visible.notice, resumed.take(visible)?.notice)
    }

    @Test fun diskFailureNeverPostsOrConsumesAnUncommittedHandle() {
        var writable = false
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { writable }
        val links = ResultNoticeLinks(prefs)
        val notice = requireNotNull(entry.noticeFor(owner))
        assertNull(links.issue(notice))
        writable = true
        val issued = requireNotNull(links.issue(notice))
        writable = false
        assertNull(links.take(issued))
        assertFalse(links.saveSetting("opted-in", false))
        writable = true
        assertEquals(notice, links.take(issued)?.notice)
        assertNull(ResultNoticeLinks(prefs).take(issued))
    }

    @Test fun permissionCanEndDuringARefreshEvenIfTheCallerGainsItAgain() =
        runBlocking {
            val notice = requireNotNull(entry.noticeFor(owner))
            val links = ResultNoticeLinks(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
            for (action in 0..4) {
                val tap = requireNotNull(links.take(requireNotNull(links.issue(notice))))
                val decision =
                    reviewResultPermission({ tap.current }) {
                        when (action) {
                            0 -> links.remove(listOf(notice))
                            1 -> links.clear()
                            2 -> links.issue(notice.copy(key = "new"))
                            3 -> {
                                links.saveSetting("opted-in", false)
                                links.saveSetting("opted-in", true)
                            }
                            else -> {
                                links.clear()
                                throw IOException("offline")
                            }
                        }
                        true
                    }
                assertEquals(ResultNoticeAccess.Denied, decision)
            }
        }

    @Test fun onlyTransportOutagesPreserveAnExistingLocalReadGrant() =
        runBlocking {
            assertEquals(ResultNoticeAccess.Denied, reviewResultPermission({ false }) { error("No request without access") })
            assertEquals(ResultNoticeAccess.Current, reviewResultPermission({ true }) { true })
            assertEquals(ResultNoticeAccess.Denied, reviewResultPermission({ true }) { false })
            assertEquals(ResultNoticeAccess.Cached, reviewResultPermission({ true }) { throw IOException() })
            for (code in listOf(0, 408, 429, 502, 503)) {
                assertEquals(ResultNoticeAccess.Cached, reviewResultPermission({ true }) { throw ApiException("", code, true) })
            }
            for (code in listOf(400, 401, 403, 404)) {
                assertEquals(ResultNoticeAccess.Denied, reviewResultPermission({ true }) { throw ApiException("", code, true) })
            }
            assertEquals(ResultNoticeAccess.Denied, reviewResultPermission({ true }) { throw ApiException("malformed") })
            try {
                reviewResultPermission({ true }) { throw CancellationException() }
                error("Expected cancellation")
            } catch (_: CancellationException) {
                // The original screen was closed.
            }
        }

    @Test fun aTapOnlyReadsTheOriginalBotsPhysicalMetadataAndRejectsMismatchedReplies() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val target = source.copy(storedId = "actual")
                val denied = mutableListOf<String>()

                suspend fun checkNotice(
                    code: Int,
                    body: String,
                    expected: ResultNoticeAccess,
                ) {
                    server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                    assertEquals(
                        expected,
                        reviewResultPermission({ true }) {
                            api.verifyNoticeSession(target, { true }, denied::add)
                        },
                    )
                    val request = server.takeRequest()
                    assertEquals("GET", request.method)
                    assertEquals("/api/sessions/actual?profile=alpha", request.path)
                    assertEquals(0L, request.bodySize)
                }
                checkNotice(200, """{"id":"actual","profile":"alpha"}""", ResultNoticeAccess.Current)
                checkNotice(200, """{"id":"actual","profile":"other"}""", ResultNoticeAccess.Denied)
                checkNotice(200, """{"id":"different","profile":"alpha"}""", ResultNoticeAccess.Denied)
                checkNotice(200, "{", ResultNoticeAccess.Denied)
                checkNotice(503, "", ResultNoticeAccess.Cached)
                assertTrue(denied.isEmpty())
                checkNotice(403, "", ResultNoticeAccess.Denied)
                checkNotice(404, "", ResultNoticeAccess.Denied)
                assertEquals(List(2) { profileSessionKey("alpha", "actual") }, denied)
                assertFalse(api.verifyNoticeSession(target, { false }, denied::add))
                assertEquals(7, server.requestCount)
            }
        }

    @Test fun aGroupNoticeChecksOnlyTheOriginalRoomAndIgnoresStaleDenials() =
        runBlocking {
            val room = HostedGroupRoom("alpha", "original", "test", listOf(HostedGroupMember("alpha")), true, 2000L)
            val denied = mutableListOf<HostedGroupRoom>()
            var current = true

            val source = ResultSource(ResultKind.Group, room.profile, room.key, "event", room.name)
            val receipt = TaskResult(source, 1234, "已完成", "正文", eventId = "event")
            val grant = GroupNoticeGrant(room.profile, room.key, room)

            suspend fun review(read: () -> JSONObject) =
                readGroupNotice(receipt, room, grant, { current }, denied::add) { method, params ->
                    assertEquals("groups.state", method)
                    assertEquals(1, params.length())
                    assertEquals(room.id, params.getString("room_id"))
                    JSONObject().put("room", read())
                } != null

            assertTrue(review { room.saved() })
            assertFalse(review { room.saved().put("profile", "beta") })
            assertFalse(review { room.saved().put("room_id", "other") })
            assertFalse(review { room.saved().put("updated_at", 1L) })
            assertFalse(review { room.saved().put("members", JSONArray()) })
            assertFalse(review { room.saved().put("disbanded_at", "bad") })
            assertTrue(denied.isEmpty())
            assertFalse(review { room.saved().put("disbanded_at", 2L) })
            assertFalse(review { throw NativeGatewayRpcException(4114, "not_found") })
            assertFalse(
                review {
                    current = false
                    throw NativeGatewayRpcException(403, "permission_denied")
                },
            )
            assertFalse(review { error("must not read a revoked room") })
            assertEquals(listOf(room, room), denied)
        }

    @Test fun nothingIsEnabledOrBackfilledByDefault() {
        assertFalse(ResultInboxState(listOf(entry)).notificationsEnabled)
        assertNull(entry.copy(unread = false).noticeFor(owner))
        assertNull(entry.copy(source = source.copy(profile = null)).noticeFor(owner))
        assertNull(entry.copy(source = source.copy(kind = ResultKind.Legacy)).noticeFor(owner))
        assertNull(entry.copy(source = source.copy(kind = ResultKind.Schedule)).noticeFor(owner))
    }

    @Test fun opaqueNotificationSlotsAreScopedToAccountBotAndConversation() {
        val first = requireNotNull(entry.noticeFor(owner))
        val second = requireNotNull(entry.copy(source = source.copy(task = "second")).noticeFor(owner))
        assertEquals(first.tag, second.tag)
        assertNotEquals(first.key, second.key)
        assertNotEquals(first.tag, entry.noticeFor(owner.copy(userId = "other"))?.tag)
        assertNotEquals(first.tag, entry.noticeFor(owner.copy(origin = "https://elsewhere.invalid"))?.tag)
        assertNotEquals(first.tag, entry.copy(source = source.copy(profile = "beta")).noticeFor(owner)?.tag)
        assertNotEquals(first.tag, entry.copy(source = source.copy(kind = ResultKind.Group)).noticeFor(owner)?.tag)
        assertNotEquals(first.tag, entry.copy(source = source.copy(storedId = "different")).noticeFor(owner)?.tag)
        for (secret in listOf(owner.storageKey, owner.origin, owner.userId, "alpha", source.owner, source.title, entry.body)) {
            assertFalse(first.toString().contains(secret))
        }
    }

    @Test fun burstCollapsesAndReadingAnOlderReplyNeverDismissesTheNewerOne() {
        val queue = ResultNoticeQueue()
        val first = ResultNotice("one", "first")
        val second = ResultNotice("one", "second")
        val separate = ResultNotice("two", "third")
        assertTrue(queue.offer(first))
        assertFalse(queue.offer(first))
        assertFalse(queue.offer(second))
        assertFalse(queue.offer(separate))
        val delivered = queue.drain()
        assertEquals(listOf(second, separate), delivered)
        delivered.forEach(queue::published)
        assertTrue(queue.remove(setOf(first.key)).isEmpty())
        assertEquals(listOf("one"), queue.remove(setOf(second.key)))
        assertEquals(listOf("two"), queue.clear())
    }

    @Test fun readsAndAccountSwitchesCancelEvenBeforeTheNotificationIsSent() {
        val queue = ResultNoticeQueue()
        queue.offer(ResultNotice("one", "first"))
        assertTrue(queue.remove(setOf("first")).isEmpty())
        assertTrue(queue.drain().isEmpty())
        queue.published(ResultNotice("two", "second"))
        queue.offer(ResultNotice("two", "third"))
        assertEquals(listOf("two"), queue.clear())
        assertTrue(queue.drain().isEmpty())
    }
}
