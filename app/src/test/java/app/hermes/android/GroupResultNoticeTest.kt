package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GroupResultNoticeTest {
    private val room = HostedGroupRoom("alpha", "target", "原群", listOf(HostedGroupMember("alpha")), true, 1000)
    private val source = ResultSource(ResultKind.Group, room.profile, room.key, "e150", "群聊")
    private val item = TaskResult(source, 3500, "成员任务已完成", "", eventId = source.task, groupSequence = 150)
    private val owner = ResultReminderOwner("account", "https://example.invalid", "person")
    private val calls = mutableListOf<String>()
    private val denied = mutableListOf<HostedGroupRoom>()
    private var granted = true

    private fun event(
        seq: Long = 150,
        failure: Boolean = false,
    ) = JSONObject()
        .put("room_id", room.id)
        .put("seq", seq)
        .put("event_id", "e$seq")
        .put("created_at", 3.5)
        .put("kind", if (failure) "turn.failed" else "message.member")
        .put("actor", JSONObject().put("kind", if (failure) "gateway" else "member").put("id", "alpha"))
        .put("payload", JSONObject().put("member_id", "alpha").put("text", "答复$seq").put("error", "不得展示的内部错误"))

    private suspend fun lookup(
        receipt: TaskResult = item,
        cached: HostedGroupRoom? = null,
        current: () -> Boolean = { granted },
        grant: GroupNoticeGrant = GroupNoticeGrant(room.profile, room.key, cached),
        listed: HostedGroupRoom = room,
        modify: (String, JSONObject) -> Unit = { _, _ -> },
    ) = readGroupNotice(receipt, cached, grant, current, denied::add) { method, params ->
        calls.add(method)
        assertTrue(NativeWorkspaceAccess.GroupLookup(room.profile).allows(method, params))
        val raw = listed.saved().put("latest_seq", 173)
        val response =
            when (method) {
                "groups.list" -> {
                    val first = params.getInt("offset") == 0
                    val row = if (first) room.copy(id = "other").saved() else raw
                    JSONObject().put("rooms", JSONArray().put(row)).apply { if (first) put("next_offset", 1) }
                }
                "groups.state" -> {
                    assertEquals(room.id, params.getString("room_id"))
                    JSONObject().put("room", raw)
                }
                "groups.log" -> {
                    assertEquals(room.id, params.getString("room_id"))
                    val recent = receipt.groupSequence == null
                    assertEquals(if (recent) 73L else 149L, params.getLong("since_seq"))
                    assertEquals(if (recent) 100 else 1, params.getInt("limit"))
                    val events = if (recent) (74L..173L).map { event(it) } else listOf(event(failure = receipt.failed))
                    JSONObject()
                        .put("events", JSONArray(events))
                        .put("cursor", if (recent) 173 else 150)
                        .put("latest_seq", 173)
                        .put("has_more", !recent)
                }
                else -> error("Unexpected group call")
            }
        response.also { modify(method, it) }
    }

    @Test
    fun coldTapFindsOnlyTheOriginalRoomAndReadsExactlyTheRequestedEvent() =
        runBlocking {
            val tap = ResultNoticeTap(requireNotNull(item.noticeFor(owner)))
            val decoded = TaskResult.decode(item.json())
            assertEquals(item, decoded)
            assertEquals(item, tap.target(emptyList(), listOf(decoded)))
            val verified = requireNotNull(lookup(decoded))
            assertEquals(room.key, verified.room.key)
            assertEquals(item.key, verified.result.key)
            assertEquals("答复150", verified.result.body)
            assertTrue(verified.result.unread)
            assertTrue(decoded.body.isEmpty())
            assertEquals(listOf("groups.list", "groups.list", "groups.state", "groups.log"), calls)
            val native = item.copy(source = source.copy(kind = ResultKind.Native))
            assertNull(ResultNoticeTap(requireNotNull(native.noticeFor(owner))).target(emptyList(), listOf(native)))
            tap.revoke()
            assertNull(tap.target(listOf(item), listOf(item)))
        }

    @Test
    fun cachedBodyNeedsOnlyStateAndMetadataNeedsTheExactRecord() =
        runBlocking {
            val complete = item.copy(body = "本机答复")
            assertEquals(complete, lookup(complete, room)?.result)
            assertEquals(listOf("groups.state"), calls)
            calls.clear()
            val failure = requireNotNull(lookup(item.copy(failed = true, label = "成员任务失败"), room))
            assertEquals("成员回复失败", failure.result.body)
            assertFalse(failure.result.body.contains("内部错误"))
            assertTrue(failure.result.unread)
            assertEquals(listOf("groups.state", "groups.log"), calls)
            assertEquals("答复150", lookup(item.copy(groupSequence = null), room)?.result?.body)
            assertEquals(item, item.mergeReceipt(complete.copy(groupSequence = 151)))
            assertEquals(item, item.mergeReceipt(complete.copy(eventId = "other")))
        }

    @Test
    fun missingForeignChangedOrDisbandedRoomCannotRevealAResult() =
        runBlocking {
            assertNull(lookup { method, page -> if (method == "groups.list") page.put("rooms", JSONArray()) })
            assertNull(lookup(cached = room.copy(profile = "other")))
            assertNull(lookup(cached = room.copy(id = "other")))
            val wrongMember = room.copy(members = listOf(HostedGroupMember("beta")))
            assertNull(lookup(cached = room) { method, page -> if (method == "groups.state") page.put("room", wrongMember.saved()) })
            assertNull(lookup(cached = room) { method, page -> if (method == "groups.state") page.put("profile", "beta") })
            assertNull(lookup(cached = room) { _, page -> page.getJSONObject("room").put("disbanded_at", 12) })
            assertEquals(listOf(room), denied)
            assertFalse("groups.log" in calls)
        }

    @Test
    fun staleWrongOrEmptyEventCannotBeSubstitutedForTheReceipt() =
        runBlocking {
            val wrong =
                listOf<(JSONObject) -> Unit>(
                    { it.put("profile", "beta") },
                    { it.put("room_id", "other") },
                    { it.put("event_id", "e151") },
                    { it.put("seq", 151) },
                    { it.put("created_at", 9.7) },
                    { it.getJSONObject("actor").put("id", "beta") },
                    { it.getJSONObject("payload").put("text", "") },
                )
            for (mutate in wrong) {
                val access =
                    reviewResultPermission({ granted }) {
                        lookup(cached = room) { method, page ->
                            if (method == "groups.log") mutate(page.getJSONArray("events").getJSONObject(0))
                        } != null
                    }
                assertEquals(ResultNoticeAccess.Denied, access)
            }
            val changed =
                lookup(cached = room) { method, page ->
                    if (method == "groups.log") page.put("events", JSONArray().put(event(150, true)))
                }
            assertNull(changed)
            assertTrue(denied.isEmpty())
        }

    @Test
    fun lateDirectoryStateAndLogCannotSurvivePermissionOrAccountLoss() =
        runBlocking {
            granted = false
            assertNull(lookup())
            assertTrue(calls.isEmpty())
            for (step in listOf("groups.list", "groups.state", "groups.log")) {
                granted = true
                val access =
                    reviewResultPermission({ granted }) {
                        lookup { method, _ -> if (method == step) granted = false } != null
                    }
                assertEquals(ResultNoticeAccess.Denied, access)
                assertEquals(step, calls.last())
            }
        }

    @Test
    fun aReplacementOrNewerTapOrClosingWhileWaitingDiscardsTheLateBody() =
        runBlocking {
            for (action in 0..2) {
                val links = ResultNoticeLinks(ChatReadingPositionStoreTest.InMemoryReadingPrefs())
                val notice = requireNotNull(item.noticeFor(owner))
                val original = requireNotNull(links.take(requireNotNull(links.issue(notice))))
                var pending: ResultNoticeTap? = original
                val result =
                    lookup(current = { original.current && pending === original }) { method, _ ->
                        if (method == "groups.log") {
                            when (action) {
                                0 -> links.issue(notice.copy(key = "newer"))
                                1 -> pending = links.take(requireNotNull(links.issue(ResultNotice("other", "next"))))
                                else -> pending = null
                            }
                        }
                    }
                assertNull(result)
                if (action == 1) assertEquals("next", pending?.key)
            }
        }

    @Test
    fun neitherCachedTextNorAnExactEventCanBypassARegressingServerSequence() =
        runBlocking {
            val complete = item.copy(body = "已在本机")
            for (receipt in listOf(item, complete)) {
                val behind =
                    lookup(receipt, room) { method, page ->
                        if (method == "groups.state") page.getJSONObject("room").put("latest_seq", 149)
                    }
                assertNull(behind)
                val missing =
                    lookup(receipt, room) { method, page ->
                        if (method == "groups.state") page.getJSONObject("room").remove("latest_seq")
                    }
                assertNull(missing)
            }
            assertFalse("groups.log" in calls)
            val old = complete.copy(groupSequence = null)
            val legacy =
                lookup(old, room) { method, page ->
                    if (method == "groups.state") page.getJSONObject("room").remove("latest_seq")
                }
            assertEquals(old, legacy?.result)
            val regressed =
                lookup(cached = room) { method, page ->
                    if (method == "groups.log") page.put("latest_seq", 150).put("has_more", false)
                }
            assertNull(regressed)
            val ahead =
                lookup(cached = room) { method, page ->
                    if (method == "groups.log") page.put("latest_seq", 174)
                }
            assertEquals("答复150", ahead?.result?.body)
            assertTrue(denied.isEmpty())
        }

    @Test
    fun onlyACurrentTombstoneForThisBotAndRoomCanEraseData() =
        runBlocking {
            val known = room.copy(revision = 3)
            val ended = known.copy(updatedAt = 2000, revision = 4).saved().put("disbanded_at", 2.0)
            suspend fun checkReply(
                row: JSONObject,
                bot: String = room.profile,
            ) = confirmGroupRemoval(known, true, { true }) { method, params ->
                assertEquals("groups.state", method)
                assertEquals(known.id, params.getString("room_id"))
                assertTrue(params.getBoolean("include_disbanded"))
                assertTrue(NativeWorkspaceAccess.Groups.allows(method, params))
                JSONObject().put("room", row).put("profile", bot)
            }
            assertEquals(GroupRemoval.Confirmed, checkReply(ended))
            assertNull(checkReply(ended, "other"))
            for ((key, value) in
                listOf(
                    "room_id" to "other",
                    "profile" to "other",
                    "revision" to 2,
                    "updated_at" to 0.9,
                    "disbanded_at" to 0.8,
                    "disbanded_at" to 0,
                    "disbanded_at" to "2",
                )
            ) {
                assertNull(checkReply(JSONObject(ended.toString()).put(key, value)))
            }
            for (failure in listOf(IOException(), NativeGatewayRpcException(4003, "profile_mismatch"))) {
                assertNull(confirmGroupRemoval(known, true, { true }) { _, _ -> throw failure })
            }
            val cancelled = CancellationException("stopped")
            val caught = runCatching { confirmGroupRemoval(known, true, { true }) { _, _ -> throw cancelled } }.exceptionOrNull()
            assertTrue(caught === cancelled)
        }

    @Test
    fun onlyACompleteSameBotDirectoryCanHideARoomWithoutATombstone() =
        runBlocking {
            suspend fun checkPages(
                includeDisbanded: Boolean,
                last: () -> JSONObject,
            ) = confirmGroupRemoval(room, includeDisbanded, { true }) { method, params ->
                if (!includeDisbanded) assertTrue(NativeWorkspaceAccess.GroupLookup(room.profile).allows(method, params))
                if (method == "groups.state") throw NativeGatewayRpcException(-32602, "invalid_params")
                assertEquals("groups.list", method)
                if (params.getInt("offset") == 0) {
                    JSONObject().put("rooms", JSONArray().put(room.copy(id = "another").saved())).put("next_offset", 7)
                } else {
                    assertEquals(7, params.getInt("offset"))
                    last()
                }
            }

            fun page() = JSONObject().put("rooms", JSONArray()).put("next_offset", JSONObject.NULL)
            for (disbanded in listOf(true, false)) {
                assertEquals(GroupRemoval.Hidden, checkPages(disbanded, ::page))
                assertNull(checkPages(disbanded) { page().put("rooms", JSONArray().put(room.saved())) })
                assertNull(checkPages(disbanded) { page().put("profile", "other") })
                assertNull(checkPages(disbanded) { page().put("rooms", JSONArray().put(room.copy(profile = "other").saved())) })
                assertNull(checkPages(disbanded) { page().put("next_offset", 7) })
                assertNull(checkPages(disbanded) { page().put("has_more", true) })
                assertNull(checkPages(disbanded) { throw IOException() })
            }
            var current = true
            val expired =
                confirmGroupRemoval(room, false, { current }) { _, _ ->
                    current = false
                    page()
                }
            assertNull(expired)
        }

    @Test
    fun aWrongBotRpcReplyDoesNotForgetTheOriginalRoomOrItsHistory() =
        runBlocking {
            for (method in listOf("groups.list", "groups.state", "groups.log")) {
                val access =
                    reviewResultPermission({ true }) {
                        lookup { step, _ ->
                            if (step == method) throw NativeGatewayRpcException(4003, "profile_mismatch")
                        } != null
                    }
                assertEquals(ResultNoticeAccess.Denied, access)
                assertTrue(denied.isEmpty())
            }
            for (reason in listOf("permission_denied", "not_found")) {
                val gone =
                    lookup(cached = room) { step, _ ->
                        if (step == "groups.log") throw NativeGatewayRpcException(4003, reason)
                    }
                assertNull(gone)
            }
            assertEquals(listOf(room, room), denied)
        }

    @Test
    fun aColdRetryKeepsTheFirstMembersEvenWhenTheBodyWasOffline() =
        runBlocking {
            for (failedAt in listOf("groups.state", "groups.log")) {
                for (changed in listOf(false, true)) {
                    val grant = GroupNoticeGrant(room.profile, room.key, null)
                    val first =
                        reviewResultPermission({ grant.current }) {
                            lookup(grant = grant) { step, _ ->
                                if (step == failedAt) throw IOException()
                            } != null
                        }
                    assertEquals(ResultNoticeAccess.Cached, first)
                    assertEquals(ResultNoticeAccess.Retry, item.noticeReview(first, roomCached = false).access)
                    calls.clear()
                    val members = if (changed) room.members + HostedGroupMember("beta") else room.members
                    val refreshed = room.copy(name = "新群名", updatedAt = 2000, members = members)
                    val retry = lookup(grant = grant, listed = refreshed)
                    if (changed) {
                        assertNull(retry)
                        assertFalse(grant.current)
                        assertFalse("groups.log" in calls)
                        assertNull(lookup(grant = grant))
                    } else {
                        assertTrue(grant.current)
                        assertEquals("答复150", retry?.result?.body)
                    }
                    assertTrue(denied.isEmpty())
                }
            }
        }

    @Test
    fun aFailedLaterDirectoryPageCannotChangeTheFirstMembersOnRetry() =
        runBlocking {
            val grant = GroupNoticeGrant(room.profile, room.key, null)
            val first =
                reviewResultPermission({ grant.current }) {
                    lookup(grant = grant) { method, page ->
                        assertEquals("groups.list", method)
                        if (!page.has("next_offset")) throw IOException()
                        page.put("rooms", JSONArray().put(room.saved()))
                    } != null
                }
            assertEquals(ResultNoticeAccess.Cached, first)
            val changed = room.copy(members = room.members + HostedGroupMember("beta"))
            assertNull(lookup(grant = grant, listed = changed))
            assertFalse(grant.current)
            assertFalse("groups.state" in calls)
            assertTrue(denied.isEmpty())
        }

    @Test
    fun aRetryCannotRollBackTheRoomStateSeenBeforeTheLogWentOffline() =
        runBlocking {
            val grant = GroupNoticeGrant(room.profile, room.key, room)
            val first =
                reviewResultPermission({ grant.current }) {
                    lookup(cached = room, grant = grant) { method, page ->
                        if (method == "groups.state") page.getJSONObject("room").put("revision", 12)
                        if (method == "groups.log") throw IOException()
                    } != null
                }
            assertEquals(ResultNoticeAccess.Cached, first)
            calls.clear()
            val old = room.copy(revision = 11L)
            assertNull(lookup(cached = room, grant = grant, listed = old))
            assertFalse(grant.current)
            assertEquals(listOf("groups.state"), calls)
            assertTrue(denied.isEmpty())
        }

    private suspend fun noticeWaitingForLog(): GroupNoticeGrant {
        val grant = GroupNoticeGrant(room.profile, room.key, null)
        val access =
            reviewResultPermission({ grant.current }) {
                lookup(grant = grant) { method, _ ->
                    if (method == "groups.log") throw IOException()
                } != null
            }
        assertEquals(ResultNoticeAccess.Retry, item.noticeReview(access, roomCached = false).access)
        assertTrue(grant.current)
        calls.clear()
        return grant
    }

    @Test
    fun anotherRoomCanRefreshOrDisappearWhileAColdNoticeWaitsForRetry() =
        runBlocking {
            val other = room.copy(id = "other", updatedAt = 2000)
            for (rooms in listOf(listOf(other), emptyList())) {
                val grant = noticeWaitingForLog()
                grant.observeDirectory(room.profile, rooms, other.key)
                assertTrue(grant.current)
                assertEquals("答复150", lookup(grant = grant)?.result?.body)
            }
        }

    @Test
    fun aTargetChangeOrCompleteListingCanStillRevokeThePendingNotice() =
        runBlocking {
            val other = room.copy(id = "other")
            val changed = room.copy(members = room.members + HostedGroupMember("beta"))
            val updates =
                listOf(
                    room.key to listOf(other),
                    room.key to listOf(other, changed),
                    null to listOf(other),
                    null to emptyList(),
                )
            for ((changedKey, rooms) in updates) {
                val grant = noticeWaitingForLog()
                grant.observeDirectory("another", emptyList(), null)
                assertTrue(grant.current)
                grant.observeDirectory(room.profile, rooms, changedKey)
                grant.observeDirectory(room.profile, listOf(room), null)
                assertFalse(grant.current)
                assertNull(lookup(grant = grant))
                assertTrue(calls.isEmpty())
            }
        }

    @Test
    fun firstDiscoveryAndARefreshOfTheSameMembersKeepTheOriginalGrant() {
        val initial = room.copy(revision = 12L)
        val grant = GroupNoticeGrant(room.profile, room.key, null)
        grant.observe(null)
        grant.observe(initial.copy(members = emptyList()))
        grant.observe(initial)
        grant.observe(initial.copy(updatedAt = 2000, revision = 13L, name = "新群名"))
        assertTrue(grant.current)
        grant.observe(initial)
        assertFalse(grant.current)
        val duplicate = initial.copy(members = initial.members + initial.members)
        assertFalse(GroupNoticeGrant(initial.profile, initial.key, duplicate).current)
    }

    @Test
    fun aChangedOrWithdrawnGrantCannotRecoverDuringDirectoryWaitOrOfflineFallback() =
        runBlocking {
            val initial = room.copy(revision = 7L)
            val replacements =
                listOf(
                    null,
                    initial.copy(created = false),
                    initial.copy(profile = "other"),
                    initial.copy(id = "other"),
                    initial.copy(updatedAt = 900),
                    initial.copy(revision = 6L),
                    initial.copy(members = emptyList()),
                    initial.copy(members = listOf(HostedGroupMember("beta", id = "alpha"))),
                )
            for (changed in replacements) {
                for (offline in listOf(false, true)) {
                    val grant = GroupNoticeGrant(initial.profile, initial.key, initial)
                    val reply = CompletableDeferred<Unit>()
                    val check =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            reviewResultPermission({ grant.current }) {
                                reply.await()
                                if (offline) throw IOException()
                                true
                            }
                        }
                    grant.observe(changed)
                    grant.observe(initial)
                    reply.complete(Unit)
                    assertEquals(ResultNoticeAccess.Denied, check.await())
                    assertFalse(grant.current)
                }
            }
        }

    @Test
    fun aNewGroupSelectionStopsLatePrivateAndApprovalNavigation() =
        runBlocking {
            val selected = NoticeOpenings {}
            val first = selected.begin()
            val continueLookup = CompletableDeferred<Unit>()
            var visits = 0
            val slow =
                async(start = CoroutineStart.UNDISPATCHED) {
                    continueLookup.await()
                    if (first()) visits++
                }
            val second = selected.begin()
            val grant = GroupNoticeGrant(room.profile, room.key, room)
            val group = selected.begin { grant.current }
            continueLookup.complete(Unit)
            slow.await()
            assertEquals(0, visits)
            assertFalse(first())
            assertFalse(second())
            assertTrue(group())
            grant.observe(null)
            assertFalse(selected.permitted())
            assertFalse(group())
            val newest = selected.begin()
            assertTrue(newest())
            assertFalse(group())
        }

    @Test
    fun minimalModeKeepsTheConfirmationForAnOfflineBotWithACachedGrant() {
        assertTrue(source.confirmStandardMode(verified = true, refreshFailed = false, cachedGrant = true))
        assertTrue(source.confirmStandardMode(verified = false, refreshFailed = true, cachedGrant = true))
        assertFalse(source.confirmStandardMode(verified = false, refreshFailed = true, cachedGrant = false))
        assertFalse(source.confirmStandardMode(verified = false, refreshFailed = false, cachedGrant = true))
        val direct = source.copy(kind = ResultKind.Native)
        assertFalse(direct.confirmStandardMode(verified = false, refreshFailed = true, cachedGrant = true))
        assertFalse(direct.confirmStandardMode(verified = true, refreshFailed = false, cachedGrant = true))
    }

    @Test
    fun offlineAccessNeedsAnAuthorizedBodyAndRetryRechecksTheGrant() =
        runBlocking {
            val access =
                reviewResultPermission({ granted }) {
                    lookup { method, _ -> if (method == "groups.log") throw IOException() } != null
                }
            val cached = item.copy(body = "本机答复")
            assertEquals(ResultNoticeAccess.Cached, cached.noticeReview(access, true).access)
            assertEquals(ResultNoticeAccess.Retry, cached.noticeReview(access, false).access)
            assertEquals(ResultNoticeAccess.Retry, item.noticeReview(access, true).access)
            assertNull(item.noticeReview(access, true).result)
            assertNull(cached.noticeReview(ResultNoticeAccess.Denied, true).result)
            assertEquals("答复150", lookup()?.result?.body)
            granted = false
            assertNull(lookup(cached, room))
        }
}
