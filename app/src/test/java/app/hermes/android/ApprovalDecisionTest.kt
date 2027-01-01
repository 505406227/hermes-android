package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Both native contracts go through the same gateway and retained card code as the application. */
class ApprovalDecisionTest {
    private val card = Part.Approval("request", "连接", "测试", listOf("once", "deny"), kind = "network")

    private fun identity() = JSONObject().put("session_id", "a").put("profile", "default")

    private fun canonical() = JSONObject().put("prompt_id", "request").put("status", "resolved")

    private enum class ApprovalTransition {
        LeaveBeforeWrite,
        LeaveAfterWrite,
        RevokeGrant,
        SwitchAccount,
        ReplaceCard,
        Reconnect,
        AmbiguousReply,
    }

    @Test fun leavingTheSurfaceOnlyCancelsAnUnsentApprovalAndNeverTransfersItsReceipt() =
        runTest {
            for (authority in listOf(false, true)) {
                for (transition in ApprovalTransition.entries) {
                    val label = "authority=$authority transition=$transition"
                    var presented = true
                    var login = 1
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", if (authority) 4L else null)
                    val turn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(card)
                            waitingApproval = true
                        }
                    val chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            live = turn
                        }
                    val replacement = card.copy(description = "另一项操作")
                    val wire =
                        AuthoritySocketFixture { method, _ ->
                            assertEquals("approval.respond", method)
                            // The frame has left the client. Change the view or owner before the reply.
                            presented = false
                            val receipt = if (authority) canonical() else JSONObject().put("resolved", true)
                            when (transition) {
                                ApprovalTransition.RevokeGrant -> {
                                    chat.holdForAccessLoss()
                                    chat.live = turn
                                }
                                ApprovalTransition.SwitchAccount -> login++
                                ApprovalTransition.ReplaceCard -> turn.parts = listOf(replacement)
                                ApprovalTransition.Reconnect -> stream.connection = null
                                ApprovalTransition.AmbiguousReply -> receipt.put("choice", "once")
                                else -> Unit
                            }
                            receipt
                        }
                    val connection = wire.attach(sessionAuthority = authority)
                    try {
                        stream.connection = connection

                        fun submit() = answerNativeApproval(this, chat, turn, card, "deny", isPresented = { presented }) { login == 1 }
                        submit()
                        submit()
                        if (transition == ApprovalTransition.LeaveBeforeWrite) presented = false
                        testScheduler.runCurrent()
                        assertNull(label, chat.approvalBusy)
                        val expectedCount = if (transition == ApprovalTransition.LeaveBeforeWrite) 0 else 1
                        assertEquals(label, expectedCount, wire.methods.count { it == "approval.respond" })
                        if (transition == ApprovalTransition.LeaveAfterWrite) {
                            assertEquals(label, "deny", (turn.parts.single() as Part.Approval).resolved)
                            assertFalse(label, turn.waitingApproval)
                            presented = true
                            submit()
                            testScheduler.runCurrent()
                            assertEquals(label, 1, wire.methods.count { it == "approval.respond" })
                        } else {
                            assertSame(label, if (transition == ApprovalTransition.ReplaceCard) replacement else card, turn.parts.single())
                            assertTrue(label, turn.waitingApproval)
                        }
                        if (transition == ApprovalTransition.AmbiguousReply) {
                            assertEquals(label, "决定未确认。请先核对原请求。", turn.promptFeedback[card.requestId])
                        } else {
                            assertNull(label, turn.promptFeedback[card.requestId])
                        }
                    } finally {
                        connection.close()
                    }
                }
            }
        }

    @Test fun desktopCountsAndOwnerStatusesAcceptAbsentEchoesAndConsistentRef() =
        runTest {
            for (authority in listOf(false, true)) {
                var receipt = if (authority) canonical() else JSONObject().put("resolved", 1)
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        assertEquals("approval.respond", method)
                        receipt
                    }
                val connection = wire.attach(sessionAuthority = authority)
                val generation = if (authority) 4L else null
                try {
                    suspend fun submit() = connection.respondNativeApproval("a", generation, card, "deny")
                    assertEquals(NativePromptStatus.Resolved, submit())
                    receipt.put("ref", identity().put("choice", "deny").put("status", "resolved").put("resolved", true))
                    assertEquals(NativePromptStatus.Resolved, submit())
                    val ref = receipt.getJSONObject("ref")
                    receipt.put("profile_name", "default").put("profile_id", "/fixture/other")
                    ref.put("bot_profile", "default").put("profile_id", "/fixture/other")
                    assertEquals(NativePromptStatus.Resolved, submit())
                    ref.put("profile_id", "/fixture/default")
                    assertTrue((runCatching { submit() }.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                    receipt = if (authority) canonical().put("status", "already_resolved") else JSONObject().put("resolved", 0)
                    assertEquals(if (authority) NativePromptStatus.AlreadyResolved else NativePromptStatus.Expired, submit())
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun oppositeChoiceOrContradictorySettlementCannotCloseTheCardOrReportTheChosenDecision() =
        runTest {
            for (authority in listOf(false, true)) {
                var receipt = JSONObject()
                val wire = AuthoritySocketFixture { _, _ -> receipt }
                val connection = wire.attach(sessionAuthority = authority)
                try {
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", if (authority) 4L else null)
                    stream.connection = connection
                    val turn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(card)
                            waitingApproval = true
                        }
                    val chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            live = turn
                        }
                    var submitted = 0
                    for (ref in listOf(
                        identity().put("profile_name", "other"),
                        identity().put("bot_profile", JSONObject.NULL),
                        identity().put("profile_id", "other"),
                        identity().put("resolved", false),
                        identity().put("resolved", 0),
                        identity().put("status", "expired"),
                        identity().put("status", "already_resolved"),
                        identity().put("choice", "once"),
                        identity().put("choice", JSONObject.NULL),
                        identity().put("answer", "其他"),
                        identity().put("acknowledged", false),
                        identity().put("ref", identity().put("choice", "once")),
                    )) {
                        receipt = (if (authority) canonical() else JSONObject().put("resolved", true)).put("ref", ref)
                        answerNativeApproval(this, chat, turn, card, "deny") { true }
                        testScheduler.runCurrent()
                        assertEquals(++submitted, wire.methods.count { it == "approval.respond" })
                        assertSame(card, turn.parts.single())
                        assertTrue(turn.waitingApproval)
                        assertEquals("决定未确认。请先核对原请求。", turn.promptFeedback["request"])
                        assertNull(chat.approvalBusy)
                    }
                    receipt = (if (authority) canonical() else JSONObject().put("resolved", true)).put("choice", "once")
                    val badChoice = runCatching { connection.respondNativeApproval("a", stream.generation, card, "deny") }
                    assertTrue((badChoice.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                    receipt =
                        if (authority) canonical().put("resolved", false) else JSONObject().put("resolved", 1).put("status", "expired")
                    val badState = runCatching { connection.respondNativeApproval("a", stream.generation, card, "deny") }
                    assertTrue((badState.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun visibleCardAckCannotSimultaneouslyClaimAContraryResolution() =
        runTest {
            for (ref in listOf(
                identity().put("status", "expired"),
                identity().put("resolved", true),
                identity().put("choice", "once"),
                identity().put("prompt_id", "other"),
                identity().put("bot_profile", "other"),
                identity().put("profile_id", ""),
            )) {
                val turn = LiveTurn()
                var sent = 0
                repeat(2) {
                    turn.sendDesktopApprovalReceipt("request", "default", "a", { true }) { _, _, beforeSend ->
                        beforeSend()
                        sent++
                        JSONObject().put("acknowledged", true).put("ref", ref)
                    }
                }
                assertEquals(1, sent)
                assertNotNull(turn.promptFeedback["request"])
            }
        }

    @Test fun onlyAnExpiryForThisBotMayCloseTheOriginalQuestionOrApproval() =
        runTest {
            val wire = AuthoritySocketFixture()
            val connection = wire.attach()
            try {
                val question = Part.Clarify("request", listOf(ClarifyQuestion("one", "范围", emptyList(), false)), batch = false)
                for (reason in listOf("stale_generation", "not_found")) {
                    val data = JSONObject().put("reason", reason).put("ok", false).put("accepted", false)
                    val failure = JSONObject().put("code", 4004).put("data", data)
                    wire.errorFor = { failure }

                    suspend fun answer() = connection.submitNativeClarification("a", 4, question, emptyMap(), skipAll = true)

                    suspend fun deny() = connection.respondNativeApproval("a", 4, card, "deny")
                    assertEquals(NativePromptStatus.Expired, deny())
                    data.put("ref", identity().put("profile_id", "/fixture/other"))
                    assertEquals(NativePromptStatus.Expired, answer())
                    data.getJSONObject("ref").put("bot_profile", "other")
                    assertTrue((runCatching { deny() }.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                    data.remove("ref")
                    data.put("session_id", "another")
                    assertTrue((runCatching { answer() }.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                }
                assertEquals(4, wire.methods.count { it == "approval.respond" })
                assertEquals(4, wire.methods.count { it == "clarify.respond" })
            } finally {
                connection.close()
            }
        }

    @Test fun expiryCannotCombineConflictingOwnersFromDifferentLayersOfOneError() =
        runTest {
            val wire = AuthoritySocketFixture()
            val connection = wire.attach()
            try {
                val data = JSONObject().put("reason", "not_found")
                val failure = JSONObject().put("code", 4004).put("data", data)
                wire.errorFor = { failure }

                suspend fun deny() = connection.respondNativeApproval("a", 4, card, "deny")
                val ref = identity().put("profile_id", "/fixture/other")
                failure.put("profile_id", "/fixture/other")
                data.put("ref", ref)
                assertEquals(NativePromptStatus.Expired, deny())
                ref.put("profile_id", "/fixture/default")
                val differentHome = runCatching { deny() }.exceptionOrNull() as? ApiException
                data.remove("ref")
                failure.remove("profile_id")
                data.put("payload", JSONObject().put("profile_id", "other"))
                val differentBot = runCatching { deny() }.exceptionOrNull() as? ApiException
                assertEquals(listOf(true, true), listOf(differentHome?.maybeAccepted, differentBot?.maybeAccepted))
                assertEquals(3, wire.methods.count { it == "approval.respond" })
            } finally {
                connection.close()
            }
        }

    @Test fun savingARuleAndAnsweringAQuestionRejectAnotherBotsReceipt() =
        runTest {
            var receipt = JSONObject().put("profile_id", "other").put("status", "saved")
            val rules = AuthoritySocketFixture { _, _ -> receipt }
            val desktop = rules.attach(sessionAuthority = false)
            try {
                val saved = runCatching { desktop.saveApprovalRule("a", "request") }
                assertTrue((saved.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                receipt = JSONObject().put("status", "not_allowed").put("ref", identity().put("profile_id", "/fixture/other"))
                assertEquals(ApprovalSaveRuleStatus.NotAllowed, desktop.saveApprovalRule("a", "request").status)
            } finally {
                desktop.close()
            }
            val wire = AuthoritySocketFixture { _, _ -> canonical().put("profile_name", "other") }
            val connection = wire.attach()
            try {
                val question = Part.Clarify("request", listOf(ClarifyQuestion("one", "范围", emptyList(), false)), batch = false)
                var locked = false
                val answer =
                    runCatching {
                        connection.submitNativeClarification("a", 4, question, mapOf("one" to listOf("今天"))) { _, _ -> locked = true }
                    }
                assertTrue((answer.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
                assertFalse(locked)
                assertEquals(1, wire.methods.count { it == "clarify.respond" })
            } finally {
                connection.close()
            }
        }

    @Test fun bothDenialsKeepWholeUnicodeAndRejectOversizeOrUnpairedTextBeforeWriting() =
        runTest {
            val expected = "字".repeat(499) + "📱"
            val wire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("approval.respond", method)
                    assertEquals(expected, params.getString("reason"))
                    JSONObject().put("resolved", 1)
                }
            val connection = wire.attach(sessionAuthority = false)
            try {
                assertNull(expected.denialReasonIssue())
                assertEquals(expected, ServerRequestReply.connectionDecision(false, expected).payload.getString("reason"))
                assertEquals(NativePromptStatus.Resolved, connection.respondNativeApproval("a", null, card, "deny", expected))
                assertFalse(ServerRequestReply.connectionDecision(true, expected).payload.has("reason"))
                for (invalid in listOf(expected + "字", "字\uD83D", "\uDC00", "📱".repeat(501))) {
                    assertNotNull(invalid.denialReasonIssue())
                    assertTrue(runCatching { ServerRequestReply.connectionDecision(false, invalid) }.isFailure)
                    assertTrue(runCatching { connection.respondNativeApproval("a", null, card, "deny", invalid) }.isFailure)
                    val params =
                        JSONObject()
                            .put("request_id", "request")
                            .put("session_id", "a")
                            .put("choice", "deny")
                            .put("reason", invalid)
                    assertFalse(chatCallAllowed(NativeChatContract.PlainDesktop, "approval.respond", params))
                }
                assertEquals(listOf("session.resume", "approval.respond"), wire.methods)
            } finally {
                connection.close()
            }
        }

    @Test fun receiptRejectsBulkAllClaimUnexpectedReasonAndMalformedAckRef() =
        runTest {
            val wire =
                AuthoritySocketFixture { _, _ ->
                    JSONObject().put("resolved", 1).put("all", true)
                }
            val desktop = wire.attach(sessionAuthority = false)
            try {
                val bulkClaim = runCatching { desktop.respondNativeApproval("a", null, card, "deny") }
                assertTrue((bulkClaim.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
            } finally {
                desktop.close()
            }

            val reasonMismatchWire =
                AuthoritySocketFixture { _, _ ->
                    JSONObject().put("resolved", 1).put("reason", "unexpected")
                }
            val desktopMismatch = reasonMismatchWire.attach(sessionAuthority = false)
            try {
                val unexpectedReason = runCatching { desktopMismatch.respondNativeApproval("a", null, card, "deny") }
                assertTrue((unexpectedReason.exceptionOrNull() as? ApiException)?.maybeAccepted == true)
            } finally {
                desktopMismatch.close()
            }

            for (badAck in listOf(
                JSONObject().put("acknowledged", true).put("ref", "malformed"),
                JSONObject().put("acknowledged", true).put("ref", true),
                JSONObject().put("acknowledged", true).put("reason", "extra"),
            )) {
                val turn = LiveTurn()
                turn.sendDesktopApprovalReceipt("request", "default", "a", { true }) { _, _, beforeSend ->
                    beforeSend()
                    badAck
                }
                assertEquals("未确认请求状态。请核对后处理。", turn.promptFeedback["request"])
            }
        }

    @Test fun denialReasonIsRejectedForNonDenyChoicesInvalidTextAndSessionAuthority() =
        runTest {
            for (authority in listOf(false, true)) {
                val wire = AuthoritySocketFixture { _, _ -> if (authority) canonical() else JSONObject().put("resolved", 1) }
                val connection = wire.attach(sessionAuthority = authority)
                try {
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", if (authority) 4L else null)
                    stream.connection = connection
                    val turn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(card)
                            waitingApproval = true
                        }
                    val chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            live = turn
                        }

                    assertEquals(!authority, card.offersDenialReason(connection.contract))
                    answerNativeApproval(this, chat, turn, card, "once", "不能附带原因") { true }
                    answerNativeApproval(this, chat, turn, card, "deny", "字".repeat(501)) { true }
                    if (authority) {
                        answerNativeApproval(this, chat, turn, card, "deny", "原因") { true }
                    }
                    testScheduler.runCurrent()

                    assertEquals(0, wire.methods.count { it == "approval.respond" })
                    assertNull(turn.promptFeedback["request"])
                    assertNull(chat.approvalBusy)
                    assertNull((turn.parts.single() as Part.Approval).resolved)
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun expiredOrRevokedApprovalStopsWithoutDispatchAndDoesNotAutoSendOnRestore() =
        runTest {
            val wire = AuthoritySocketFixture { _, _ -> canonical() }
            val connection = wire.attach(sessionAuthority = true)
            try {
                val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                stream.bind("turn", 4L)
                stream.connection = connection

                val expiredCard = card.copy(expiresAt = System.currentTimeMillis() - 100L)
                val expiredTurn =
                    LiveTurn().apply {
                        native = stream
                        parts = listOf(expiredCard)
                        waitingApproval = true
                    }
                val expiredChat =
                    SessionState("expired").apply {
                        sessionId = "a"
                        botProfile = "default"
                        live = expiredTurn
                    }
                answerNativeApproval(this, expiredChat, expiredTurn, expiredCard, "deny") { true }
                testScheduler.runCurrent()
                assertEquals(0, wire.methods.count { it == "approval.respond" })
                assertEquals("invalid", (expiredTurn.parts.single() as Part.Approval).resolved)
                assertFalse(expiredTurn.waitingApproval)

                var allowed = false
                val revokedTurn =
                    LiveTurn().apply {
                        native = stream
                        parts = listOf(card)
                        waitingApproval = true
                    }
                val revokedChat =
                    SessionState("revoked").apply {
                        sessionId = "a"
                        botProfile = "default"
                        live = revokedTurn
                    }
                answerNativeApproval(this, revokedChat, revokedTurn, card, "deny") { allowed }
                testScheduler.runCurrent()
                allowed = true
                testScheduler.runCurrent()
                assertEquals(0, wire.methods.count { it == "approval.respond" })
                assertNull((revokedTurn.parts.single() as Part.Approval).resolved)
                assertNull(revokedChat.approvalBusy)
            } finally {
                connection.close()
            }
        }

    @Test fun batchedCronApprovalSendsRawIndicesAndRejectsEmptyOrDenyInclude() =
        runTest {
            val jobsCard =
                Part.Approval(
                    requestId = "jobs-1",
                    command = "cronjob_manage",
                    description = "批量定时任务",
                    choices = listOf("once", "deny"),
                    jobs =
                        listOf(
                            ApprovalJobInfo(index = 2, name = "早报", summary = "每天 08:00"),
                            ApprovalJobInfo(index = 5, name = "周报", summary = "每周五 17:00"),
                            ApprovalJobInfo(index = 7, name = "月报", summary = "每月 1 日"),
                        ),
                )
            val sentBodies = mutableListOf<JSONObject>()
            var receipt = canonical().put("prompt_id", "jobs-1")
            val wire =
                AuthoritySocketFixture { method, params ->
                    if (method == "approval.respond") sentBodies.add(JSONObject(params.toString()))
                    receipt
                }
            val connection = wire.attach(sessionAuthority = true)
            try {
                assertTrue(jobsCard.canRespond("once", NativeChatContract.SessionAuthority, include = listOf(2, 5)))
                assertFalse(jobsCard.canRespond("once", NativeChatContract.SessionAuthority, include = emptyList()))
                assertFalse(jobsCard.canRespond("once", NativeChatContract.SessionAuthority, include = null))
                assertFalse(jobsCard.canRespond("once", NativeChatContract.SessionAuthority, include = listOf(0, 1)))
                assertFalse(jobsCard.canRespond("deny", NativeChatContract.SessionAuthority, include = listOf(2)))

                val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                stream.bind("turn", 4L)
                stream.connection = connection
                val turn =
                    LiveTurn().apply {
                        native = stream
                        parts = listOf(jobsCard)
                        waitingApproval = true
                    }
                val chat =
                    SessionState("jobs-session").apply {
                        sessionId = "a"
                        botProfile = "default"
                        live = turn
                    }

                // Invalid selections must perform zero outbound RPC calls.
                answerNativeApproval(this, chat, turn, jobsCard, "once", include = emptyList()) { true }
                answerNativeApproval(this, chat, turn, jobsCard, "once", include = listOf(1)) { true }
                answerNativeApproval(this, chat, turn, jobsCard, "deny", include = listOf(2)) { true }
                testScheduler.runCurrent()
                assertEquals(0, sentBodies.size)

                // Ambiguous failure keeps card open without auto-retry.
                receipt = canonical().put("prompt_id", "jobs-1").put("resolved", false)
                answerNativeApproval(this, chat, turn, jobsCard, "once", include = listOf(5, 2)) { true }
                testScheduler.runCurrent()
                assertEquals(1, sentBodies.size)
                val firstInclude = sentBodies.single().getJSONArray("include")
                assertEquals(listOf(5, 2), List(firstInclude.length()) { firstInclude.getInt(it) })
                assertNull((turn.parts.single() as Part.Approval).resolved)
                assertEquals("决定未确认。请先核对原请求。", turn.promptFeedback["jobs-1"])

                // Explicit retry with confirmed receipt resolves card using caller-preserved raw indices.
                receipt = canonical().put("prompt_id", "jobs-1")
                answerNativeApproval(this, chat, turn, jobsCard, "once", include = listOf(7, 2)) { true }
                testScheduler.runCurrent()
                assertEquals(2, sentBodies.size)
                val secondInclude = sentBodies.last().getJSONArray("include")
                assertEquals(listOf(7, 2), List(secondInclude.length()) { secondInclude.getInt(it) })
                assertEquals("once", (turn.parts.single() as Part.Approval).resolved)
            } finally {
                connection.close()
            }
        }

    @Test fun scheduleOutcomeOnlyIngestsAttributedStatusUpdateAndNeverGenericEventsOrAgentPrint() {
        val stream = NativeTurnStream(NativeCheckpoint("ep-1", 0L, "adm-1", maybeAccepted = true))
        stream.bind("adm-1", 4L)
        val turn = LiveTurn()

        fun ev(
            seq: Long,
            type: String,
            sessionId: String = "s-1",
            admissionId: String = "adm-1",
            generation: Long? = 4L,
            payload: JSONObject = JSONObject(),
        ) = NativeEvent(
            type = type,
            sessionId = sessionId,
            seq = seq,
            epoch = "ep-1",
            admissionId = admissionId,
            generation = generation,
            payload = payload,
        )

        // Generic status updates and agent.print must add zero notes.
        stream.apply(turn, "s-1", ev(1L, "status.update", payload = JSONObject().put("kind", "compacting").put("text", "压缩中")))
        stream.apply(turn, "s-1", ev(2L, "status.update", payload = JSONObject().put("kind", "warning").put("text", "警告")))
        stream.apply(turn, "s-1", ev(3L, "status.update", payload = JSONObject().put("text", "无类型")))
        stream.apply(turn, "s-1", ev(4L, "agent.print", payload = JSONObject().put("text", "Saved: 早报")))
        assertTrue(turn.parts.isEmpty())

        // Wrong session, admission, or generation must be ignored.
        val savedPayload = JSONObject().put("kind", "schedule_outcome").put("text", "Saved: 早报 · Not saved: 晚报")
        stream.apply(turn, "s-1", ev(5L, "status.update", sessionId = "other", payload = savedPayload))
        stream.apply(turn, "s-1", ev(6L, "status.update", admissionId = "other-adm", payload = savedPayload))
        stream.apply(turn, "s-1", ev(7L, "status.update", generation = 99L, payload = savedPayload))
        assertTrue(turn.parts.isEmpty())

        // Attributed schedule_outcome adds exactly one note and dedupes duplicates.
        stream.apply(turn, "s-1", ev(8L, "status.update", payload = savedPayload))
        stream.apply(turn, "s-1", ev(9L, "status.update", payload = savedPayload))
        val notes = turn.parts.filterIsInstance<Part.Note>()
        assertEquals(1, notes.size)
        assertEquals("Saved: 早报 · Not saved: 晚报", notes.single().text)

        // Approval divider must not claim schedule jobs are already created.
        assertEquals("已允许一次", formatResolvedApprovalDividerText("once"))
        assertEquals("已提交「始终允许」", formatResolvedApprovalDividerText("always"))
    }

    @Test fun visibilityLossInsideBeforeSendDoesNotShowUnconfirmedFeedback() =
        runTest {
            var checks = 0
            val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
            stream.bind("turn", 4L)
            val turn =
                LiveTurn().apply {
                    native = stream
                    parts = listOf(card)
                    waitingApproval = true
                }
            val chat =
                SessionState("session").apply {
                    sessionId = "a"
                    botProfile = "default"
                    live = turn
                }
            val wire =
                AuthoritySocketFixture { method, _ ->
                    assertEquals("approval.respond", method)
                    canonical()
                }
            val connection = wire.attach(sessionAuthority = true)
            try {
                stream.connection = connection
                // Calls 1 and 2 pass entry and coroutine launch guards; call 3 fails inside beforeSend().
                answerNativeApproval(this, chat, turn, card, "deny", isPresented = { ++checks < 3 }) { true }
                testScheduler.runCurrent()
                assertTrue("Expected beforeSend() visibility check to run", checks >= 3)
                assertEquals(0, wire.methods.count { it == "approval.respond" })
                assertNull(chat.approvalBusy)
                assertNull(turn.promptFeedback[card.requestId])
                assertSame(card, turn.parts.single())
                assertTrue(turn.waitingApproval)
            } finally {
                connection.close()
            }
        }

    @Test fun pendingStopBlocksNewPromptWritesAcrossSentUnknownRetryAndCorruptedRecords() =
        runTest {
            for (authority in listOf(false, true)) {
                val batchPrompt =
                    Part.Clarify(
                        requestId = "srq-batch",
                        questions =
                            listOf(
                                ClarifyQuestion("old", "备注", emptyList(), false),
                                ClarifyQuestion("new", "项目", listOf("甲", "乙"), true),
                            ),
                        batch = true,
                        lockedAnswers = mapOf("old" to listOf("上次")),
                    )
                val singlePrompt =
                    Part.Clarify(
                        requestId = "clarify-single",
                        questions = listOf(ClarifyQuestion("one", "范围", listOf("甲", "乙"), false)),
                        batch = false,
                    )
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        when (method) {
                            "session.events.since" ->
                                JSONObject()
                                    .put("session_id", "a")
                                    .put("replay_epoch", "epoch")
                                    .put("open_requests", JSONArray())
                            else -> error("Unexpected write while stop is pending: $method")
                        }
                    }
                val connection = wire.attach(sessionAuthority = authority)
                try {
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", if (authority) 4L else null)
                    stream.connection = connection
                    val turn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(card, singlePrompt, batchPrompt)
                            waitingApproval = true
                            clarifyDrafts[singlePrompt.requestId] = mapOf("one" to ClarifyDraft(choices = listOf("甲")))
                            clarifyDrafts[batchPrompt.requestId] =
                                mapOf(
                                    "old" to ClarifyDraft(text = "修订", reviewed = ClarifyReceipt(listOf("上次"))),
                                    "new" to ClarifyDraft(choices = listOf("甲")),
                                )
                        }
                    val chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            lastCreateKey = "create-1"
                            live = turn
                        }
                    val stopKey = requireNotNull(StopRecord.capture(chat, turn)).key()
                    val cases =
                        listOf(
                            Triple(STOP_SENT, stopKey, true),
                            Triple(STOP_UNKNOWN, stopKey, false),
                            Triple(STOP_RETRY, stopKey, false),
                            Triple(STOP_UNKNOWN, "corrupt-stop-record", false),
                        )
                    for ((noticeText, opKey, dispatched) in cases) {
                        val label = "authority=$authority notice=$noticeText op=$opKey"
                        chat.feedback.report(SessionIssue.Stop, noticeText, opKey, stopDispatched = dispatched)
                        assertFalse(label, stream.stopping)
                        assertTrue(label, chat.hasPendingStopFor(turn))
                        assertTrue(label, chat.blocksPromptResponses(turn))
                        if (opKey == stopKey) {
                            assertEquals(label, PendingStopAction.Check, chat.stopAction(turn))
                        }
                        val before = wire.methods.size
                        answerNativeApproval(this, chat, turn, card, "deny") { true }
                        answerNativeClarification(this, chat, turn, singlePrompt, skipAll = false) { true }
                        answerNativeClarification(this, chat, turn, singlePrompt, skipAll = true) { true }
                        answerNativeClarification(this, chat, turn, batchPrompt, skipAll = false) { true }
                        answerNativeClarification(this, chat, turn, batchPrompt, skipAll = true) { true }
                        testScheduler.runCurrent()
                        assertEquals(label, before, wire.methods.size)
                        assertNull(label, chat.approvalBusy)
                    }
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun stopArrivingBeforeSendAbortsPendingClarifyBatchWithoutOpenFeedback() =
        runTest {
            fun batchSnapshot() =
                JSONObject()
                    .put("session_id", "a")
                    .put("replay_epoch", "epoch")
                    .put(
                        "open_requests",
                        JSONArray().put(
                            JSONObject()
                                .put("method", "clarify")
                                .put("id", "srq-batch")
                                .put(
                                    "params",
                                    JSONObject()
                                        .put("session_id", "a")
                                        .put(
                                            "questions",
                                            JSONArray()
                                                .put(
                                                    JSONObject()
                                                        .put("qid", "new")
                                                        .put("question", "项目")
                                                        .put("multi_select", true)
                                                        .put("choices", JSONArray(listOf("甲", "乙"))),
                                                ).put(JSONObject().put("qid", "old").put("question", "备注")),
                                        ).put("answers", JSONObject().put("old", "上次")),
                                ),
                        ),
                    )

            for (stopAfterFirstLock in listOf(false, true)) {
                lateinit var chat: SessionState
                lateinit var turn: LiveTurn
                lateinit var stopKey: String
                val wire =
                    AuthoritySocketFixture { method, params ->
                        when (method) {
                            "session.events.since" -> {
                                if (!stopAfterFirstLock) {
                                    chat.feedback.report(SessionIssue.Stop, STOP_SENT, stopKey, stopDispatched = true)
                                }
                                batchSnapshot()
                            }
                            "clarify.lock" -> {
                                assertEquals("old", params.getString("question_id"))
                                chat.feedback.report(SessionIssue.Stop, STOP_SENT, stopKey, stopDispatched = true)
                                JSONObject().put("status", "ok").put("remaining", JSONArray().put("new"))
                            }
                            else -> error("Unexpected RPC: $method")
                        }
                    }
                val connection = wire.attach(sessionAuthority = true)
                try {
                    val prompt =
                        requireNotNull(
                            connection.recoverClarifications("a", NativeAdmission("turn", 4L), batchSnapshot()),
                        ).single()
                    connection.bindClarificationBatch(prompt.requestId, "a", 4L)
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", 4L)
                    stream.connection = connection
                    turn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(prompt)
                            clarifyDrafts[prompt.requestId] =
                                mapOf(
                                    "old" to ClarifyDraft(text = "修订", reviewed = ClarifyReceipt(listOf("上次"))),
                                    "new" to ClarifyDraft(choices = listOf("甲")),
                                )
                        }
                    chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            lastCreateKey = "create-batch"
                            live = turn
                        }
                    stopKey = requireNotNull(StopRecord.capture(chat, turn)).key()
                    answerNativeClarification(this, chat, turn, prompt, skipAll = false) { true }
                    testScheduler.runCurrent()

                    assertNull(chat.approvalBusy)
                    assertTrue(turn.promptFeedback[prompt.requestId] != "还有问题待提交")
                    val keptDrafts = requireNotNull(turn.clarifyDrafts[prompt.requestId])
                    assertEquals(listOf("甲"), keptDrafts["new"]?.choices)
                    if (stopAfterFirstLock) {
                        assertEquals(listOf("session.resume", "session.events.since", "clarify.lock"), wire.methods)
                        val updated = turn.parts.single() as Part.Clarify
                        assertEquals(listOf("修订"), updated.lockedAnswers["old"])
                        assertFalse("new" in updated.lockedAnswers)
                    } else {
                        assertEquals(listOf("session.resume", "session.events.since"), wire.methods)
                        assertSame(prompt, turn.parts.single())
                    }
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun inFlightApprovalAndClarifyRepliesStillSettleAfterPendingStop() =
        runTest {
            for (authority in listOf(false, true)) {
                val clarify =
                    Part.Clarify(
                        requestId = "clarify-1",
                        questions = listOf(ClarifyQuestion("one", "范围", listOf("甲", "乙"), false)),
                        batch = false,
                    )
                lateinit var chat: SessionState
                lateinit var turn: LiveTurn
                lateinit var stopKey: String
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        // The RPC frame has left the client; persist same-turn STOP_SENT before the reply lands.
                        chat.feedback.report(SessionIssue.Stop, STOP_SENT, stopKey, stopDispatched = true)
                        when (method) {
                            "approval.respond" -> if (authority) canonical() else JSONObject().put("resolved", true)
                            "clarify.respond" ->
                                if (authority) {
                                    JSONObject().put("prompt_id", clarify.requestId).put("status", "resolved")
                                } else {
                                    JSONObject().put("resolved", true)
                                }
                            else -> error("Unexpected RPC: $method")
                        }
                    }
                val connection = wire.attach(sessionAuthority = authority)
                try {
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", if (authority) 4L else null)
                    stream.connection = connection
                    turn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(card, clarify)
                            waitingApproval = true
                            clarifyDrafts[clarify.requestId] = mapOf("one" to ClarifyDraft(choices = listOf("甲")))
                        }
                    chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            lastCreateKey = "create-inflight"
                            live = turn
                        }
                    stopKey = requireNotNull(StopRecord.capture(chat, turn)).key()
                    answerNativeApproval(this, chat, turn, card, "deny") { true }
                    testScheduler.runCurrent()
                    assertTrue(chat.blocksPromptResponses(turn))
                    assertFalse(stream.stopping)
                    assertEquals("deny", (turn.parts[0] as Part.Approval).resolved)
                    assertFalse(turn.waitingApproval)
                    assertNull(chat.approvalBusy)

                    // Clear stop before launching clarify write, then trigger stop mid-flight again.
                    // Clarify submission requires SessionAuthority (non-null execution generation).
                    if (authority) {
                        chat.feedback.resolve(SessionIssue.Stop, stopKey)
                        answerNativeClarification(this, chat, turn, clarify, skipAll = false) { true }
                        testScheduler.runCurrent()
                        assertTrue(chat.blocksPromptResponses(turn))
                        assertFalse(stream.stopping)
                        assertEquals("已回答", (turn.parts[1] as Part.Clarify).resolved)
                        assertNull(chat.approvalBusy)
                    }
                } finally {
                    connection.close()
                }
            }
        }

    @Test fun stalePendingStopNeverBlocksNewTurn() =
        runTest {
            val cases =
                listOf(
                    StopRecord("default", "a", "epoch", "turn-old", 4L, "create-old"),
                    StopRecord("default", "a", "epoch", "turn-old", 4L, ""),
                    // Blank admission + submission intentionally fails closed via StopRecord.read == null.
                    StopRecord("default", "a", "epoch-old", "", null, "create-new"),
                    StopRecord("default", "a", "epoch", "", 99L, "create-new"),
                )
            for (staleRecord in cases) {
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        assertEquals("approval.respond", method)
                        canonical()
                    }
                val connection = wire.attach(sessionAuthority = true)
                try {
                    val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
                    stream.bind("turn", 4L)
                    stream.connection = connection
                    val newTurn =
                        LiveTurn().apply {
                            native = stream
                            parts = listOf(card)
                            waitingApproval = true
                        }
                    val chat =
                        SessionState("session").apply {
                            sessionId = "a"
                            botProfile = "default"
                            lastCreateKey = "create-new"
                            live = newTurn
                        }
                    chat.feedback.report(SessionIssue.Stop, STOP_SENT, staleRecord.key(), stopDispatched = true)
                    // Even before invalidateStaleStop runs, a stale StopRecord must not block the new turn.
                    assertFalse(chat.hasPendingStopFor(newTurn))
                    assertFalse(chat.blocksPromptResponses(newTurn))
                    answerNativeApproval(this, chat, newTurn, card, "deny") { true }
                    testScheduler.runCurrent()
                    assertEquals(1, wire.methods.count { it == "approval.respond" })
                    assertEquals("deny", (newTurn.parts.single() as Part.Approval).resolved)
                } finally {
                    connection.close()
                }
            }
        }
}
