package app.hermes.android

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses real subscription, grant and request guards with an in-memory Hermes socket. */
class TaskClarificationTest {
    private val question = ClarifyQuestion("one", "范围", listOf("仅今天 (Recommended)", "全部"), false)
    private val single = Part.Clarify("one", listOf(question), batch = false)

    private fun snapshot(saved: String = "上次") =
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
                                ).put("answers", JSONObject().put("old", saved)),
                        ),
                ),
            )

    private fun NativeGatewayConnection.recover(): Part.Clarify {
        val prompt = requireNotNull(recoverClarifications("a", NativeAdmission("turn", 4), snapshot())).single()
        bindClarificationBatch(prompt.requestId, "a", 4)
        assertTrue(ownsClarificationBatch(prompt.requestId, "a", 4))
        assertFalse(ownsClarificationBatch(prompt.requestId, "b", 4))
        assertFalse(ownsClarificationBatch(prompt.requestId, "a", 5))
        return prompt
    }

    private fun NativeGatewayConnection.chat(prompt: Part.Clarify): SessionState {
        val stream = NativeTurnStream(NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true))
        stream.bind("turn", 4)
        stream.connection = this
        return SessionState("chat").apply {
            sessionId = "a"
            botProfile = "default"
            live =
                LiveTurn().apply {
                    native = stream
                    parts = listOf(prompt)
                }
        }
    }

    @Test fun localAnswersRequireACompleteReviewedSetAndPreserveExplicitSkips() {
        val multi = ClarifyQuestion("two", "资料", listOf("A", "B"), true)
        val batch = Part.Clarify("srq-1", listOf(question, multi), true, mapOf("one" to listOf("全部")))
        val typed = ClarifyDraft().pick("全部", false).type("明天", false)
        assertTrue(typed.choices.isEmpty())
        val selected =
            ClarifyDraft()
                .pick("A", true)
                .pick("B", true)
                .pick("A", true)
                .type(" 备注 ", true)
        assertEquals(listOf("B", "备注"), selected.answer())
        val drafts = mapOf("one" to typed, "two" to selected)
        val first = batch.pages(drafts).first()
        assertTrue(first.conflict)
        assertTrue(batch.answers(drafts).isEmpty())
        val original = requireNotNull(first.stored)
        assertEquals(setOf("two"), batch.answers(drafts + ("one" to original)).keys)
        val reviewed = typed.copy(reviewed = original.reviewed)
        assertTrue(batch.answers(mapOf("one" to reviewed)).isEmpty())
        val answers = batch.answers(mapOf("one" to reviewed, "two" to selected.copy(skipped = true)))
        assertEquals(listOf("明天"), answers["one"])
        assertTrue("two" in answers)
        assertNull(answers["two"])
        assertTrue(batch.copy(resolved = "timeout").answers(drafts).isEmpty())
    }

    @Test fun singleResponseAndSkipUseOnlyTheOriginalGenerationAndExplicitAnswer() =
        runTest {
            val wire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("clarify.respond", method)
                    assertEquals(
                        setOf("profile", "session_id", "execution_generation", "prompt_id", "answer"),
                        params.keys().asSequence().toSet(),
                    )
                    assertEquals("default", params.getString("profile"))
                    assertEquals("a", params.getString("session_id"))
                    assertEquals(4L, params.getLong("execution_generation"))
                    JSONObject().put("prompt_id", params.getString("prompt_id")).put("status", "resolved")
                }
            val link = wire.attach()
            try {
                val input = mapOf("one" to question.choices.take(1))
                assertEquals(NativePromptStatus.Resolved, link.submitNativeClarification("a", 4, single, input))
                val second = single.copy(requestId = "two", questions = listOf(question.copy(qid = "two")))
                assertEquals(NativePromptStatus.Resolved, link.submitNativeClarification("a", 4, second, emptyMap(), skipAll = true))
                assertEquals(listOf("仅今天", ""), wire.frames.drop(1).map { it.getJSONObject("params").getString("answer") })
                assertEquals(NativePromptStatus.Expired, link.submitNativeClarification("a", 4, single.copy(expiresAt = 1L), input))
                assertEquals(3, wire.frames.size)
            } finally {
                link.close()
            }
        }

    @Test fun revisionsPrecedeFinalAnswerAndEveryLockNeedsTheExactRemainingSet() =
        runTest {
            val wire =
                AuthoritySocketFixture { method, params ->
                    assertEquals("clarify.lock", method)
                    assertEquals(setOf("profile", "question_id", "request_id", "answer"), params.keys().asSequence().toSet())
                    assertEquals("default", params.getString("profile"))
                    assertEquals("srq-batch", params.getString("request_id"))
                    val remaining = if (params.getString("question_id") == "old") listOf("new") else emptyList()
                    JSONObject().put("status", "ok").put("remaining", JSONArray(remaining))
                }
            val link = wire.attach()
            try {
                val prompt = link.recover()
                val answers = mapOf("new" to listOf("甲", "乙"), "old" to listOf("改动"))
                val locked = mutableListOf<String>()
                val status = link.submitNativeClarification("a", 4, prompt, answers) { id, _ -> locked += id }
                assertEquals(NativePromptStatus.Resolved, status)
                assertEquals(listOf("old", "new"), locked)
                assertEquals("改动", wire.frames[1].getJSONObject("params").getString("answer"))
                val selected = JSONArray(wire.frames[2].getJSONObject("params").getString("answer"))
                assertEquals(listOf("甲", "乙"), listOf(selected.getString(0), selected.getString(1)))
            } finally {
                link.close()
            }
        }

    @Test fun aChangedGrantBetweenLocksCannotSubmitTheNextQuestion() =
        runTest {
            val wire =
                AuthoritySocketFixture { _, _ ->
                    JSONObject().put("status", "ok").put("remaining", JSONArray().put("new"))
                }
            val link = wire.attach()
            try {
                val prompt = link.recover()
                var authorized = true
                val answers = mapOf("new" to listOf("乙"), "old" to null)
                val result =
                    runCatching {
                        link.submitNativeClarification("a", 4, prompt, answers, beforeLock = { check(authorized) }) { id, answer ->
                            assertEquals("old", id)
                            assertNull(answer)
                            authorized = false
                        }
                    }
                assertTrue(result.isFailure)
                assertFalse(authorized)
                assertEquals(listOf("session.resume", "clarify.lock"), wire.methods)
                assertTrue(wire.frames[1].getJSONObject("params").isNull("answer"))
            } finally {
                link.close()
            }
        }

    @Test fun skipResponseWaitsForSettlementAndCannotBeResentOnTheSameStream() =
        runTest {
            val wire =
                AuthoritySocketFixture { method, _ ->
                    assertEquals("session.events.since", method)
                    snapshot()
                }
            val link = wire.attach()
            try {
                val prompt = link.recover()
                val session = link.chat(prompt)
                val turn = requireNotNull(session.live)
                repeat(2) {
                    answerNativeClarification(this, session, turn, prompt, true) { true }
                    testScheduler.runCurrent()
                }
                assertEquals(listOf("session.resume", "session.events.since"), wire.methods)
                val frame = wire.reverseReplies.single()
                assertEquals("srq-batch", frame.getString("id"))
                assertEquals(0, frame.getJSONObject("result").length())
                assertNull((turn.parts.single() as Part.Clarify).resolved)
                assertEquals("已发送，等待确认", turn.promptFeedback[prompt.requestId])
                assertNull(session.approvalBusy)
            } finally {
                link.close()
            }
        }

    @Test fun duplicatedForeignAndAlreadyLockedQuestionsStopTheBatch() =
        runTest {
            for (ids in listOf(listOf("new", "new"), listOf("other"), listOf("old"))) {
                val wire = AuthoritySocketFixture { _, _ -> JSONObject().put("status", "ok").put("remaining", JSONArray(ids)) }
                val link = wire.attach()
                try {
                    val prompt = link.recover()
                    val answers = mapOf("new" to listOf("甲"), "old" to listOf("改动"))
                    val result = runCatching { link.submitNativeClarification("a", 4, prompt, answers) }
                    assertTrue(result.exceptionOrNull() is ApiException)
                    assertEquals(listOf("session.resume", "clarify.lock"), wire.methods)
                } finally {
                    link.close()
                }
            }
        }

    @Test fun conflictingQuestionReceiptsNeverLockOrProceedToTheNextQuestion() =
        runTest {
            for (ref in listOf(
                JSONObject().put("status", "expired"),
                JSONObject().put("answer", "替代"),
                JSONObject().put("resolved", true),
                JSONObject().put("choice", "once"),
                JSONObject().put("remaining", JSONArray()),
                JSONObject().put("acknowledged", false),
            )) {
                val wire =
                    AuthoritySocketFixture { _, _ ->
                        JSONObject()
                            .put("status", "ok")
                            .put("remaining", JSONArray().put("new"))
                            .put("ref", ref.put("session_id", "a"))
                    }
                val link = wire.attach()
                try {
                    val batch = link.recover()
                    val locked = mutableListOf<String>()
                    val result =
                        runCatching {
                            link.submitNativeClarification("a", 4, batch, mapOf("new" to listOf("甲"), "old" to listOf("改动"))) { id, _ ->
                                locked += id
                            }
                        }
                    assertTrue(result.exceptionOrNull() is ApiException)
                    assertTrue(locked.isEmpty())
                    assertEquals(listOf("session.resume", "clarify.lock"), wire.methods)
                } finally {
                    link.close()
                }
            }
        }

    @Test fun changedServerAnswerForcesReviewWithoutLockingOrLosingTheLocalEdit() =
        runTest {
            val wire =
                AuthoritySocketFixture { method, _ ->
                    assertEquals("session.events.since", method)
                    snapshot("服务端修订")
                }
            val link = wire.attach()
            try {
                val prompt = link.recover()
                val session = link.chat(prompt)
                val turn = requireNotNull(session.live)
                val draft =
                    mapOf(
                        "old" to ClarifyDraft(text = "本机修订", reviewed = ClarifyReceipt(listOf("上次"))),
                        "new" to ClarifyDraft(choices = listOf("甲")),
                    )
                turn.clarifyDrafts[prompt.requestId] = draft
                answerNativeClarification(this, session, turn, prompt, skipAll = false) { true }
                testScheduler.runCurrent()
                assertEquals(listOf("session.resume", "session.events.since"), wire.methods)
                assertEquals(CLARIFY_REVIEW_FEEDBACK, turn.promptFeedback[prompt.requestId])
                assertNull(session.approvalBusy)
                assertEquals(draft, turn.clarifyDrafts[prompt.requestId])
                val updated = turn.parts.single() as Part.Clarify
                assertEquals(listOf("服务端修订"), updated.lockedAnswers["old"])
                assertTrue(updated.pages(draft).last().conflict)
            } finally {
                link.close()
            }
        }

    @Test fun singleAndBubbleRepliesSettleAfterLeavingOnlyIfAlreadyWritten() =
        runTest {
            for (bubble in listOf(false, true)) {
                var presented = true
                val wire =
                    AuthoritySocketFixture { method, params ->
                        assertEquals("clarify.respond", method)
                        assertEquals(if (bubble) "全部" else "明天", params.getString("answer"))
                        presented = false
                        JSONObject().put("prompt_id", "one").put("status", "resolved")
                    }
                val link = wire.attach()
                try {
                    val session = link.chat(single)
                    val turn = requireNotNull(session.live)
                    val draft = mapOf("one" to ClarifyDraft(text = "明天"))
                    turn.clarifyDrafts["one"] = draft

                    fun send() {
                        if (bubble) {
                            answerNativeClarificationWithDrafts(
                                this,
                                session,
                                turn,
                                single,
                                skipAll = false,
                                overrideDrafts = mapOf("one" to ClarifyDraft(choices = listOf("全部"))),
                                isPresented = { presented },
                            ) { true }
                        } else {
                            answerNativeClarification(this, session, turn, single, false, isPresented = { presented }) { true }
                        }
                    }

                    send()
                    presented = false
                    testScheduler.runCurrent()
                    assertEquals(listOf("session.resume"), wire.methods)
                    assertEquals(draft, turn.clarifyDrafts["one"])
                    assertNull(session.approvalBusy)
                    presented = true
                    send()
                    testScheduler.runCurrent()
                    assertEquals(listOf("session.resume", "clarify.respond"), wire.methods)
                    assertEquals("已回答", (turn.parts.single() as Part.Clarify).resolved)
                    assertTrue(turn.clarifyDrafts.isEmpty())
                    assertNull(session.approvalBusy)
                    assertNull(turn.replyToken)
                } finally {
                    link.close()
                }
            }
        }

    @Test fun coveringACompositionOrChangingItsOwnerEndsTheOriginalVisit() =
        runTest {
            val recomposer = Recomposer(coroutineContext)
            val applier =
                object : AbstractApplier<Unit>(Unit) {
                    override fun insertBottomUp(
                        index: Int,
                        instance: Unit,
                    ) {}

                    override fun insertTopDown(
                        index: Int,
                        instance: Unit,
                    ) {}

                    override fun move(
                        from: Int,
                        to: Int,
                        count: Int,
                    ) {}

                    override fun remove(
                        index: Int,
                        count: Int,
                    ) {}

                    override fun onClear() {}
                }
            val surface = Composition(applier, recomposer)
            try {
                lateinit var shown: () -> Boolean

                fun display(
                    owner: Any,
                    visible: Boolean,
                ) {
                    surface.setContent { shown = rememberPromptPresentation(owner) { visible } }
                }
                val original = Any()
                display(original, true)
                val first = shown
                display(original, true)
                assertTrue(first())
                // An overlay can cover the same selection and close without a write attempt between frames.
                display(original, false)
                display(original, true)
                assertFalse(first())
                val second = shown
                assertTrue(second())
                display(Any(), true)
                display(original, true)
                assertFalse(second())
                assertTrue(shown())
                surface.dispose()
                assertFalse(shown())
            } finally {
                surface.dispose()
                recomposer.cancel()
            }
        }

    @Test fun stopAlsoSuppressesThePendingHintWhenAnUnexpectedRemainingSetEndsTheBatchEarly() =
        runTest {
            for (stopping in listOf(false, true)) {
                var duringLock: () -> Unit = {}
                val wire =
                    AuthoritySocketFixture { method, params ->
                        if (method == "session.events.since") {
                            snapshot()
                        } else {
                            assertEquals("clarify.lock", method)
                            assertEquals("new", params.getString("question_id"))
                            duringLock()
                            JSONObject().put("status", "ok").put("remaining", JSONArray().put("old"))
                        }
                    }
                val link = wire.attach()
                try {
                    val prompt = link.recover()
                    val session = link.chat(prompt)
                    val turn = requireNotNull(session.live)
                    duringLock = { requireNotNull(turn.native).stopping = stopping }
                    turn.clarifyDrafts[prompt.requestId] = mapOf("new" to ClarifyDraft(choices = listOf("甲")))
                    answerNativeClarification(this, session, turn, prompt, false) { true }
                    testScheduler.runCurrent()
                    val updated = turn.parts.single() as Part.Clarify
                    assertEquals(listOf("甲"), updated.lockedAnswers["new"])
                    assertNull(updated.resolved)
                    assertEquals(if (stopping) null else "还有问题待提交", turn.promptFeedback[prompt.requestId])
                    assertNull(turn.replyToken)
                    assertNull(session.approvalBusy)
                } finally {
                    link.close()
                }
            }
        }

    @Test fun aHiddenSurfaceCannotRegainAnEarlierSubmissionEvenWithTheSameOwner() {
        val visit = PromptVisit()
        var visible = true
        val before = visit.capture { visible }
        assertTrue(before())
        visible = false
        assertFalse(before())
        visible = true
        assertFalse(before())
        assertTrue(visit.capture { visible }())
    }

    @Test fun editorRoundTripBeforeTheFirstBubbleWriteRequiresANewTap() =
        runTest {
            val visit = PromptVisit()
            val wire = AuthoritySocketFixture { _, _ -> error("Old tap crossed a bubble editor visit") }
            val link = wire.attach()
            try {
                val session = link.chat(single)
                val turn = requireNotNull(session.live)
                answerNativeClarificationWithDrafts(
                    this,
                    session,
                    turn,
                    single,
                    skipAll = false,
                    overrideDrafts = mapOf("one" to ClarifyDraft(choices = listOf("全部"))),
                    isPresented = visit.capture { true },
                ) { true }
                visit.leave()
                assertTrue(visit.capture { true }())
                testScheduler.runCurrent()
                assertEquals(listOf("session.resume"), wire.methods)
                assertNull(session.approvalBusy)
                assertNull(turn.replyToken)
                assertTrue(turn.parts.single() === single)
            } finally {
                link.close()
            }
        }

    @Test fun leavingDuringBatchCheckWithholdsBothLocksAndReverseSkip() =
        runTest {
            for (skip in listOf(false, true)) {
                var presented = true
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        assertEquals("session.events.since", method)
                        presented = false
                        snapshot()
                    }
                val link = wire.attach()
                try {
                    val prompt = link.recover()
                    val session = link.chat(prompt)
                    val turn = requireNotNull(session.live)
                    val draft = mapOf("new" to ClarifyDraft(choices = listOf("甲")))
                    turn.clarifyDrafts[prompt.requestId] = draft
                    answerNativeClarification(this, session, turn, prompt, skip, isPresented = { presented }) { true }
                    testScheduler.runCurrent()
                    assertEquals(listOf("session.resume", "session.events.since"), wire.methods)
                    assertTrue(wire.reverseReplies.isEmpty())
                    assertEquals(prompt, turn.parts.single())
                    assertEquals(draft, turn.clarifyDrafts[prompt.requestId])
                    assertTrue(turn.awaitingClarify.isEmpty())
                    assertTrue(turn.promptFeedback.isEmpty())
                    assertNull(session.approvalBusy)
                } finally {
                    link.close()
                }
            }
        }

    @Test fun leavingAndReopeningKeepsConfirmedLocksWithoutResumingSubmission() =
        runTest {
            for (leaveAt in listOf("old", "oldThenReturn", "stopping", "new")) {
                var presented = true
                val visit = PromptVisit()
                val isPresented = visit.capture { presented }
                var stop: () -> Unit = {}
                val wire =
                    AuthoritySocketFixture { method, params ->
                        if (method == "session.events.since") {
                            snapshot()
                        } else {
                            assertEquals("clarify.lock", method)
                            val id = params.getString("question_id")
                            if (id == leaveAt) presented = false
                            if (leaveAt == "oldThenReturn" && id == "old") {
                                // The same session or temporary selection is covered, then shown again between receipts.
                                visit.leave()
                                presented = true
                                assertTrue(visit.capture { presented }())
                            }
                            if (leaveAt == "stopping" && id == "old") stop()
                            val remaining = if (id == "old") listOf("new") else emptyList()
                            JSONObject().put("status", "ok").put("remaining", JSONArray(remaining))
                        }
                    }
                val link = wire.attach()
                try {
                    val prompt = link.recover()
                    val session = link.chat(prompt)
                    val turn = requireNotNull(session.live)
                    val draft =
                        mapOf(
                            "old" to ClarifyDraft(text = "本机修订", reviewed = ClarifyReceipt(listOf("上次"))),
                            "new" to ClarifyDraft(choices = listOf("甲")),
                        )
                    turn.clarifyDrafts[prompt.requestId] = draft
                    val submitted = prompt.answers(draft)
                    stop = { requireNotNull(turn.native).stopping = true }
                    answerNativeClarification(this, session, turn, prompt, false, isPresented = isPresented) {
                        val card = turn.parts.single() as Part.Clarify
                        card === prompt || prompt.matchesSubmittedLocks(card, submitted)
                    }
                    testScheduler.runCurrent()
                    val updated = turn.parts.single() as Part.Clarify
                    assertEquals(listOf("本机修订"), updated.lockedAnswers["old"])
                    assertNull(session.approvalBusy)
                    assertNull(turn.replyToken)
                    val locks = wire.frames.drop(2).map { it.getJSONObject("params").getString("question_id") }
                    if (leaveAt != "new") {
                        assertEquals(listOf("old"), locks)
                        assertNull(updated.resolved)
                        assertEquals(draft, turn.clarifyDrafts[prompt.requestId])
                        assertEquals(setOf("new"), updated.answers(draft).keys)
                        if (leaveAt == "stopping") {
                            assertNull(turn.promptFeedback[prompt.requestId])
                        } else {
                            assertEquals("还有问题待提交", turn.promptFeedback[prompt.requestId])
                        }
                    } else {
                        assertEquals(listOf("old", "new"), locks)
                        assertEquals("已回答", updated.resolved)
                        assertTrue(turn.clarifyDrafts.isEmpty())
                    }
                } finally {
                    link.close()
                }
            }
        }

    @Test fun lateLocksCannotMutateAReplacementCardOrRegrantedSubmission() =
        runTest {
            for (change in listOf("card", "grant", "token")) {
                var duringWrite: () -> Unit = {}
                val wire =
                    AuthoritySocketFixture { method, _ ->
                        if (method == "session.events.since") {
                            snapshot()
                        } else {
                            assertEquals("clarify.lock", method)
                            duringWrite()
                            JSONObject().put("status", "ok").put("remaining", JSONArray().put("new"))
                        }
                    }
                val link = wire.attach()
                try {
                    val prompt = link.recover()
                    val session = link.chat(prompt)
                    val turn = requireNotNull(session.live)
                    val draft =
                        mapOf(
                            "old" to ClarifyDraft(text = "修订", reviewed = ClarifyReceipt(listOf("上次"))),
                            "new" to ClarifyDraft(choices = listOf("甲")),
                        )
                    turn.clarifyDrafts[prompt.requestId] = draft
                    val replacement = prompt.copy(questions = prompt.questions.map { it.copy(question = "另一题") })
                    val nextToken = Any()
                    duringWrite = {
                        when (change) {
                            "card" -> turn.parts = listOf(replacement)
                            "grant" -> {
                                session.holdForAccessLoss()
                                session.live = turn
                                session.approvalBusy = prompt.requestId
                            }
                            "token" -> turn.replyToken = nextToken
                        }
                    }
                    answerNativeClarification(this, session, turn, prompt, false, isPresented = { true }) { true }
                    testScheduler.runCurrent()
                    assertEquals(listOf("session.resume", "session.events.since", "clarify.lock"), wire.methods)
                    assertEquals(if (change == "card") replacement else prompt, turn.parts.single())
                    assertEquals(draft, turn.clarifyDrafts[prompt.requestId])
                    assertTrue(turn.promptFeedback.isEmpty())
                    if (change == "token") {
                        assertTrue(turn.replyToken === nextToken)
                        assertEquals(prompt.requestId, session.approvalBusy)
                    } else {
                        assertNull(session.approvalBusy)
                    }
                } finally {
                    link.close()
                }
            }
        }

    @Test fun regrantReusedCardAndLateReplyCannotSettleAReplacement() =
        runTest {
            var grant = 8
            val wire =
                AuthoritySocketFixture { _, _ ->
                    grant++
                    JSONObject().put("prompt_id", "one").put("status", "resolved")
                }
            val link = wire.attach()
            try {
                val session = link.chat(single)
                val turn = requireNotNull(session.live)
                turn.clarifyDrafts["one"] = mapOf("one" to ClarifyDraft(text = "明天"))
                answerNativeClarification(this, session, turn, single.copy(), false) { true }
                answerNativeClarification(this, session, turn, single, false) { grant == 8 }
                grant++
                testScheduler.runCurrent()
                assertEquals(listOf("session.resume"), wire.methods)
                repeat(2) { answerNativeClarification(this, session, turn, single, false) { grant == 9 } }
                testScheduler.runCurrent()
                assertEquals(listOf("session.resume", "clarify.respond"), wire.methods)
                assertEquals(single, turn.parts.single())
                assertEquals("明天", turn.clarifyDrafts["one"]?.get("one")?.text)
                assertNull(session.approvalBusy)
                turn.showClarification(single.copy(questions = listOf(question.copy(question = "不同问题"))))
                assertEquals("expired", (turn.parts.single() as Part.Clarify).resolved)
                assertTrue(turn.clarifyDrafts.isEmpty())
            } finally {
                link.close()
            }
        }

    @Test fun mismatchedNestedReceiptsAndNegativeSignalsNeverSettleAPrompt() =
        runTest {
            val contradictory =
                listOf(
                    JSONObject().put("session_id", "b"),
                    JSONObject().put("session_id", "a").put("question_id", "other"),
                    JSONObject().put("session_id", "a").put("request_id", "other"),
                    JSONObject().put("session_id", "a").put("execution_generation", 5),
                    JSONObject().put("session_id", "a").put("status", "expired"),
                    JSONObject().put("session_id", "a").put("resolved", false),
                    JSONObject().put("session_id", "a").put("choice", "once"),
                    JSONObject().put("session_id", "a").put("answer", "别的答案"),
                    JSONObject().put("session_id", "a").put("accepted", false),
                    JSONObject().put("session_id", "a").put("success", false),
                )
            for (ref in contradictory) {
                val wire =
                    AuthoritySocketFixture { _, _ ->
                        JSONObject().put("prompt_id", "one").put("status", "resolved").put("ref", ref)
                    }
                val link = wire.attach()
                try {
                    val result = runCatching { link.submitNativeClarification("a", 4, single, mapOf("one" to listOf("全部"))) }
                    assertTrue(result.exceptionOrNull() is ApiException)
                    val card = Part.Approval("one", "检查", "读取", listOf("deny"))
                    assertTrue(runCatching { link.respondNativeApproval("a", 4, card, "deny") }.exceptionOrNull() is ApiException)
                    assertTrue(runCatching { link.respondNativeApproval("a", 4, card, "deny", "个人理由") }.isFailure)
                    assertEquals(listOf("session.resume", "clarify.respond", "approval.respond"), wire.methods)
                } finally {
                    link.close()
                }
            }
        }
}
