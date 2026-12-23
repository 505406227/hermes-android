package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RewindAuthorityTest {
    private val key = SessionWriteKey("account", "bot", "chat")

    private fun pending(phase: RewindResendPhase) =
        PendingRewindResend(
            "account",
            "bot",
            "chat",
            8,
            "request",
            "submission",
            3,
            5,
            "draft",
            emptyList(),
            phase,
        )

    private fun receipt() =
        JSONObject()
            .put("session_id", "chat")
            .put("operation", "rewind")
            .put("revision", 4L)
            .put("execution_generation", 6L)
            .put("target_message", JSONObject().put("role", "user").put("id", 8L))
            .put("rewound_count", 2L)
            .put("new_head_id", 7L)

    @Test
    fun negativeConflictingOrStaleRepliesStopBeforeAnyTrimOrSubmit() =
        runBlocking {
            val wrong =
                listOf(
                    receipt().put("revision", 3L).put("execution_generation", 5L).put("success", false),
                    receipt().put("success", false),
                    receipt().put("ref", JSONObject().put("success", false)),
                    receipt().put("ref", JSONObject().put("session_id", "another")),
                    receipt().put("ref", JSONObject().put("request_id", "unrelated")),
                    receipt().put("ref", JSONObject().put("profile", "other")),
                    receipt().put("ref", JSONObject().put("status", "denied")),
                    receipt().put("request_id", "unrelated"),
                    receipt().put("target_message_id", 9L),
                    receipt().put("target_message", JSONObject().put("role", "user").put("id", 9L)),
                    receipt().put("revision", 3L),
                    receipt().put("execution_generation", 5L),
                    receipt().put("new_head_id", 8L),
                    receipt().put("new_head_id", 9L),
                    receipt().apply { remove("new_head_id") },
                    receipt().put("new_head_id", 12L).put("replacement_message_id", 12L),
                )
            for (reply in wrong) {
                val coordinator = SessionWriteCoordinator(InMemoryRewindRecoveryStore())
                var checked = false
                var submitted = false
                val outcome =
                    coordinator.executeRewindAndResend(
                        key,
                        8,
                        true,
                        3,
                        5,
                        "draft",
                        emptyList(),
                        true,
                        sendRewind = { _, _, _, _ -> reply },
                        checkExternalActivity = { _, _, _ ->
                            checked = true
                            false
                        },
                        sendSubmit = { _, _, _, _ -> submitted = true },
                    )
                assertTrue(outcome is SessionMutationOutcome.UnknownOutcome)
                val saved = requireNotNull(coordinator.pendingRecovery(key))
                assertTrue(saved.canCheckProgressOnly)
                assertEquals("draft", saved.draftText)
                assertFalse(saved.rewoundConfirmed)
                assertFalse(checked || submitted)
            }
            val first = receipt().put("new_head_id", JSONObject.NULL)
            assertNull(requireNotNull(parseRewindReceipt(first, key, "request", 3, 5, 8)).newHeadId)
            val normal = receipt().put("request_id", "request")
            assertEquals(7L, requireNotNull(parseRewindReceipt(normal, key, "request", 3, 5, 8)).newHeadId)
        }

    @Test
    fun dismissalDuringRewindReviewIsFinalForEveryDelayedAnswer() =
        runBlocking {
            for (answer in listOf(true, false, null)) {
                val store = InMemoryRewindRecoveryStore()
                val coordinator = SessionWriteCoordinator(store)
                val record = pending(RewindResendPhase.REWIND_UNCONFIRMED)
                store.save(record)
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Boolean?>()
                val delayed =
                    async {
                        coordinator.inspectPendingRewindProgress(
                            key,
                            verifyRewindApplied = {
                                started.complete(Unit)
                                release.await()
                            },
                        )
                    }
                withTimeout(5_000L) { started.await() }
                assertTrue(coordinator.dismissPendingRecovery(key, record.toUiRecovery()))
                release.complete(answer)
                assertTrue(delayed.await() is SessionMutationOutcome.Rejected)
                assertNull(store.get(key))
                assertNull(coordinator.pendingRecovery(key))
            }
        }

    @Test
    fun delayedSubmitReviewCannotDropAnAdmissionOrReplaceANewerRecord() =
        runBlocking {
            for (accepted in listOf(true, false)) {
                for (answer in listOf(false, true)) {
                    val store = InMemoryRewindRecoveryStore()
                    val coordinator = SessionWriteCoordinator(store)
                    val record = pending(RewindResendPhase.SUBMIT_UNCONFIRMED)
                    store.save(record)
                    val started = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Boolean>()
                    val delayed =
                        async {
                            coordinator.inspectPendingRewindProgress(
                                key,
                                verifySubmittedTurn = {
                                    started.complete(Unit)
                                    release.await()
                                },
                            )
                        }
                    withTimeout(5_000L) { started.await() }
                    if (accepted) {
                        coordinator.markSubmissionAccepted(key, "submission", "admission")
                    } else {
                        coordinator.dismissPendingRecovery(key)
                        store.save(record.copy(submitSubmissionId = "newer"))
                    }
                    val newer = requireNotNull(store.get(key))
                    assertFalse(coordinator.dismissPendingRecovery(key, record.toUiRecovery()))
                    release.complete(answer)
                    assertTrue(delayed.await() is SessionMutationOutcome.Rejected)
                    assertEquals(newer, store.get(key))
                    if (accepted) assertEquals("admission", newer.confirmedAdmissionId)
                }
            }
        }

    @Test
    fun dismissalWhileCheckingTheHeadCannotReleaseAPendingSubmission() =
        runBlocking {
            val coordinator = SessionWriteCoordinator(InMemoryRewindRecoveryStore())
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Boolean>()
            var submitted = false
            val pending =
                async {
                    coordinator.executeRewindAndResend(
                        key,
                        8,
                        true,
                        3,
                        5,
                        "draft",
                        emptyList(),
                        true,
                        sendRewind = { _, _, _, _ -> receipt() },
                        checkExternalActivity = { _, _, _ ->
                            started.complete(Unit)
                            release.await()
                        },
                        sendSubmit = { _, _, _, _ -> submitted = true },
                    )
                }
            withTimeout(5_000L) { started.await() }
            coordinator.dismissPendingRecovery(key)
            release.complete(false)
            assertTrue(pending.await() is SessionMutationOutcome.Rejected)
            assertFalse(submitted)
            assertNull(coordinator.pendingRecovery(key))
        }

    @Test
    fun missingOrVisibleRowsCannotSupplyAReceiptEvenForRecordsFromBeforeTheFix() =
        runBlocking {
            for (phase in listOf(RewindResendPhase.REWIND_UNCONFIRMED, RewindResendPhase.REWIND_CONFIRMED)) {
                for (answer in listOf(true, false, null)) {
                    val store = InMemoryRewindRecoveryStore()
                    val coordinator = SessionWriteCoordinator(store)
                    val record = pending(phase)
                    store.save(record)
                    val result = coordinator.inspectPendingRewindProgress(key, verifyRewindApplied = { answer })
                    assertTrue(result is SessionMutationOutcome.UnknownOutcome)
                    val held = requireNotNull(coordinator.pendingRecovery(key))
                    assertFalse(held.rewoundConfirmed)
                    assertTrue(held.canCheckProgressOnly && held.canCopyUnverifiedDraft)
                    val spec = pendingRewindBannerSpec(held, hasBringBackDraftOnly = true)
                    assertEquals("取回草稿", spec.secondaryBringBackLabel)
                    assertEquals("核对结果", spec.primaryLabel)
                    assertEquals("draft", held.draftText)
                    assertEquals(RewindResendPhase.REWIND_UNCONFIRMED, store.get(key)?.phase)
                    val forced =
                        coordinator.recoverPendingRewindResend(
                            key,
                            sendRewind = { _, _, _, _ -> error("not a proof") },
                            sendSubmit = { _, _, _, _ -> error("cannot send") },
                        )
                    assertTrue(forced is SessionMutationOutcome.UnknownOutcome)
                    assertEquals(held, coordinator.pendingRecovery(key))
                }
            }
            val submitted = pending(RewindResendPhase.SUBMIT_UNCONFIRMED).toUiRecovery()
            assertFalse(submitted.canCopyUnverifiedDraft)
            assertNull(pendingRewindBannerSpec(submitted, true).secondaryBringBackLabel)
        }

    @Test
    fun emptyPageWithMoreDuplicatePagesOrUnknownRowsRemainInconclusive() =
        runBlocking {
            val row = SessionMessage("user", "question", serverId = 4)
            assertNull(checkRewindRowVisibility(8) { SessionMessagesOutcome.Success(emptyList(), true) })
            assertNull(checkRewindRowVisibility(8) { SessionMessagesOutcome.Success(listOf(row), true) })
            assertNull(checkRewindRowVisibility(8) { SessionMessagesOutcome.Success(listOf(row.copy(serverId = null)), false) })
            assertEquals(
                false,
                checkRewindRowVisibility(8) { offset ->
                    SessionMessagesOutcome.Success(listOf(if (offset == 0) row else row.copy(serverId = 8)), offset == 0)
                },
            )
            assertEquals(true, checkRewindRowVisibility(8) { SessionMessagesOutcome.Success(emptyList(), false) })
        }

    private fun carrier() =
        receipt().apply {
            put("new_head_id", 12L)
            put("replacement_message_id", 12L)
            getJSONObject("target_message")
                .put("session_id", "physical")
                .put("message_uid", "ask")
                .put("active", 1)
                .put("_compressed_summary", true)
                .put("compacted", 0)
        }

    private fun handoff(): JSONObject =
        JSONObject()
            .put("id", 12L)
            .put("session_id", "physical")
            .put("role", "user")
            .put("active", 1)
            .put("compacted", 0)
            .put("_compressed_summary", true)
            .put("display_kind", "hidden")
            .put("content", "internal summary")

    @Test
    fun preservedCompactionRequiresAnExactCarrierAndAnIndependentHiddenReplacement() =
        runBlocking {
            fun parse(raw: JSONObject) = parseRewindReceipt(raw, key, "request", 3L, 5L, 8L, "physical", "ask")

            fun page(raw: JSONObject) = SessionMessagesOutcome.Success(readHistoryRows(JSONArray().put(raw)), true)
            assertEquals(12L, parse(carrier())?.replacementHeadId)
            assertNull(parse(carrier().put("replacement_message_id", 11L)))
            assertNull(parse(carrier().put("new_head_id", 7L)))
            for (
            (field, value) in listOf(
                "session_id" to "wrong",
                "message_uid" to "other",
                "_compressed_summary" to false,
                "active" to 0,
                "compacted" to 1,
            )
            ) {
                assertNull(parse(carrier().apply { getJSONObject("target_message").put(field, value) }))
            }
            val replacement = page(handoff())
            assertEquals("", replacement.messages.single().content)
            assertTrue(replacement.provesRewindHead("physical", 8, 12))
            for (
            (field, value) in listOf(
                "id" to 8L,
                "session_id" to "wrong",
                "active" to 0,
                "compacted" to 1,
                "role" to "system",
                "display_kind" to "normal",
                "_compressed_summary" to false,
                "display_content" to "question",
            )
            ) {
                assertFalse(page(handoff().put(field, value)).provesRewindHead("physical", 8, 12))
            }
            assertFalse(SessionMessagesOutcome.Success(emptyList(), true).provesRewindHead("physical", 8, null))
            assertTrue(SessionMessagesOutcome.Success(emptyList(), false).provesRewindHead("physical", 8, null))

            val context = OfflineComposerFixture()
            val first = SessionWriteCoordinator(SharedPreferencesRewindRecoveryStore(context))
            val held =
                first.executeRewindAndResend(
                    key,
                    8,
                    true,
                    3,
                    5,
                    "draft",
                    emptyList(),
                    true,
                    sendRewind = { _, _, _, _ -> carrier() },
                    transcriptId = "physical",
                    targetUid = "ask",
                    checkExternalActivity = {
                        _,
                        _,
                        head,
                        ->
                        !page(handoff().put("session_id", "other")).provesRewindHead("physical", 8, head)
                    },
                    sendSubmit = { _, _, _, _ -> error("unverified head") },
                )
            assertTrue(held is SessionMutationOutcome.Conflict)
            val recovered = SessionWriteCoordinator(SharedPreferencesRewindRecoveryStore(context))
            var submitted = false
            val outcome =
                recovered.recoverPendingRewindResend(
                    key,
                    sendRewind = { _, _, _, _ -> error("already confirmed") },
                    checkExternalActivity = {
                        rev,
                        gen,
                        head,
                        ->
                        rev != 4L || gen != 6L || !replacement.provesRewindHead("physical", 8, head)
                    },
                    sendSubmit = { id, _, _, _ ->
                        recovered.markSubmissionAccepted(key, id, "admission")
                        submitted = true
                    },
                )
            assertTrue(outcome is SessionMutationOutcome.Applied && submitted)
            assertNull(recovered.pendingRecovery(key))
        }

    @Test
    fun anEmptyPageAdvertisedAsPartialIsNotAnEmptyTranscript() {
        fun readPage(
            count: Int,
            more: Any,
        ) = JSONObject()
            .put("session_id", "chat")
            .put("profile", "bot")
            .put(
                "pagination",
                JSONObject()
                    .put("limit", 1)
                    .put("offset", 0)
                    .put("has_more", more)
                    .put("order", "latest"),
            ).put("messages", JSONArray().apply { repeat(count) { put(handoff()) } })
            .checkedHistoryPage("bot", "chat", 1, 0)
        assertTrue(runCatching { readPage(0, true) }.exceptionOrNull() is ApiException)
        assertTrue(runCatching { readPage(0, "false") }.exceptionOrNull() is ApiException)
        assertFalse(readPage(0, false).hasMore)
        assertFalse(readPage(1, false).hasMore)
        assertTrue(readPage(1, true).hasMore)
    }
}
