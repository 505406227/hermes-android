package app.hermes.android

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
