package app.hermes.android

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ComposerCommandTest {
    @Before fun setupDispatcher() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetDispatcher() = Dispatchers.resetMain()

    private val photo = ComposerAttachment("photo", "photo.png", "image/png", 7)
    private val reply = DraftReply("bot", "sid", MessageReply("assistant", "原回复", 12, null))
    private val capabilities =
        SlashCommandCapabilities(
            sessionAuthority = true,
            supportedWorkflowCommands = WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES,
            canLoadHandoff = true,
            canDiscardWaiting = true,
        )

    private fun editor(command: String): SessionState =
        SessionState("slot").apply {
            botProfile = "bot"
            sessionId = "sid"
            input = command
        }

    private fun review(
        session: SessionState,
        allowed: () -> Boolean = { true },
    ) = ComposerCommand(ComposerCommandDraft(session, allowed), requireNotNull(typedSlashCommand(session.input, capabilities)), false)

    @Test fun stoppingCannotConsumeAFileOrReferenceAndMoaRequiresItsOwnGrant() {
        val current = editor("/stop")
        current.saveComposer(ComposerQueue(draftReply = reply), current.input, listOf(photo))
        val active = capabilities.copy(isRunning = true)
        val stop = requireNotNull(typedSlashCommand("/stop", active))
        val draft = ComposerCommandDraft(current) { true }
        assertNotNull(ComposerCommand(draft, stop, selected = false).issue())
        assertNull(ComposerCommand(draft, stop, selected = true).issue())
        assertEquals("/stop", current.input)
        assertEquals(listOf(photo), current.draftAttachments)
        assertEquals(reply, current.queue.draftReply)
        assertEquals(ControlIssue.Unsupported, capabilities.issueFor(SlashCommandId.Moa))
        assertNull(parseSupportedSafeWorkflowCommand("/moa 方案", capabilities))
        assertNull(capabilities.copy(canMoa = true).issueFor(SlashCommandId.Moa))
        val blocked = active.copy(canSteerRunning = false, steerIssue = "等待审批")
        assertEquals("等待审批", typedSlashCommand("/steer", blocked)?.issueText)
        assertEquals("等待审批", filterSlashCommands("/s", blocked).first().issueText)
    }

    @Test fun extraCostAndCompactionAreReviewedAgainstTheOriginalConversationAndModel() {
        val session = editor("/fast")
        val params =
            SessionParameterState(
                visible = true,
                provider = "test",
                model = "model",
                canToggleFast = true,
                serviceTier = "normal",
                supportedServiceTiers = listOf("normal", "fast"),
            )
        val request = reviewWithParams(session)
        var permitted = true
        val fast = SessionControlReview(SlashCommandId.Fast, request, session, params) { permitted }
        val compact = SessionControlReview(SlashCommandId.Compact, null, session, params) { permitted }
        assertTrue(fast.needsConfirmation)
        assertTrue(compact.needsConfirmation)
        assertTrue(fast.description.contains("费用"))
        assertTrue(compact.description.contains("摘要"))
        assertTrue(fast.current(params))
        assertTrue(compact.current(params))
        val quicker = params.copy(serviceTier = "fast")
        assertFalse(SessionControlReview(SlashCommandId.Fast, request, session, quicker) { true }.needsConfirmation)
        for (changed in listOf(
            quicker,
            params.copy(provider = "other"),
            params.copy(model = "different"),
            params.copy(applying = true),
            params.copy(canToggleFast = false),
            params.copy(supportedServiceTiers = emptyList()),
        )) {
            assertFalse(fast.current(changed))
        }
        permitted = false
        assertFalse(fast.current(params))
        assertFalse(compact.current(params))
        permitted = true
        session.input = "另一份草稿"
        assertFalse(fast.current(params))
        session.sessionId = "sid2"
        assertFalse(compact.current(params))
        assertEquals("另一份草稿", session.input)
    }

    private fun reviewWithParams(session: SessionState) =
        ComposerCommand(
            ComposerCommandDraft(session) { true },
            requireNotNull(typedSlashCommand(session.input, capabilities.copy(canToggleFast = true))),
            selected = false,
        )

    @Test fun persistingAnEditorDoesNotReinsertTheFirstCharacterOrResetTheCaret() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val store = ComposerDraftStore(prefs)
        val current = editor("")
        current.bindDraft(store, "chat")
        val input = current.composerEditor
        for (part in listOf("a", "b", "后", "续", "🙂")) {
            val start = input.selection.start
            input.edit {
                replace(start, start, part)
                selection = TextRange(start + part.length)
            }
            assertTrue(current.flushEditorDraft())
            assertFalse(current.flushEditorDraft())
            assertEquals(TextRange(start + part.length), input.selection)
        }
        assertEquals("ab后续🙂", current.input)
        input.edit { selection = TextRange(2) }
        current.input = current.input
        assertEquals(TextRange(2), input.selection)
        assertFalse(current.flushEditorDraft())
    }

    @Test fun undoCannotMixTheRestoredQuestionWithADifferentFileOrReply() {
        val current = editor("/undo")
        current.saveComposer(ComposerQueue(draftReply = reply), current.input, listOf(photo))
        assertNotNull(review(current).issue())
        assertEquals(listOf(photo), current.draftAttachments)
        assertEquals(reply, current.queue.draftReply)
        assertEquals("/undo", current.input)
    }

    @Test fun everyTokenHasOneOwnerAndTheSameAvailabilityOnBothPaths() {
        assertEquals(SlashCommandId.entries.toSet(), SLASH_CATALOG.map { it.id }.toSet())
        val seen = mutableSetOf<String>()
        for (spec in SLASH_CATALOG) {
            for (token in spec.allCommandTokens) {
                assertTrue(token, seen.add(token))
                for (mode in listOf(
                    capabilities,
                    capabilities.copy(isRunning = true),
                    capabilities.copy(routeIssue = ControlIssue.Denied),
                )) {
                    val typed = typedSlashCommand("  " + token.uppercase() + "  说明", mode)
                    val selected = filterSlashCommands(token, mode).first()
                    assertEquals(token, spec.id, selected.id)
                    assertEquals(token, typed, selected)
                    assertEquals(token, mode.issueFor(spec.id), typed?.issue)
                }
            }
        }
        assertEquals("请整理报告", SideDestination.Background.argument(" /background  请整理报告"))
        assertNull(typedSlashCommand("/backgroundfile", capabilities))
        assertNull(typedSlashCommand("/tmp/file", capabilities))
        for (name in BLOCKED_SLASH_COMMAND_NAMES) {
            assertNotNull(blockedCommandNotice("  /" + name.uppercase() + " x"))
            assertNull(typedSlashCommand("/$name", capabilities))
        }
    }

    @Test fun queueMovesOnlyTheReviewedBodyFilesAndReferencesAndIsNotRepeatable() {
        val session = editor("   /q  整理\n两页  ")
        session.saveComposer(ComposerQueue(draftReply = reply), session.input, listOf(photo))
        val command = review(session)
        assertNull(command.issue())
        assertTrue(command.draft.enqueue(command.argument))
        assertFalse(command.draft.enqueue(command.argument))
        val posted = session.queue.entries.single()
        assertEquals("整理\n两页", posted.text)
        assertEquals(listOf(photo), posted.attachments)
        assertEquals(reply, posted.reply)
        assertEquals("", session.input)
        assertTrue(session.draftAttachments.isEmpty())
        assertFalse(session.queue.hasSources)
        val restored = ComposerQueue.decode(session.queue.encode())
        assertEquals(posted, restored.entries.single())
    }

    @Test fun discardKeepsUnresolvedWorkAndFilesAndCannotDeleteNewerEntries() {
        val session = editor("/discard")
        val waiting = QueuedPrompt("1", "可移除")
        val held = QueuedPrompt("2", "待核对", uncertain = true)
        val saved = QueuedPrompt("3", "另一份草稿", draftOnly = true)
        session.saveComposer(ComposerQueue(listOf(waiting, held, saved), draftReply = reply), session.input, listOf(photo))
        val stale = review(session)
        val more = QueuedPrompt("4", "新加入")
        session.saveComposer(session.queue.copy(entries = session.queue.entries + more))
        assertFalse(stale.draft.discardWaiting())
        assertEquals("/discard", session.input)
        assertEquals(4, session.queue.entries.size)
        assertTrue(review(session).draft.discardWaiting())
        assertEquals(listOf(held, saved), session.queue.entries)
        assertTrue(session.queue.paused)
        assertEquals(reply, session.queue.draftReply)
        assertEquals(listOf(photo), session.draftAttachments)
        assertEquals("", session.input)
        session.input = "/discard 要保留的原文"
        assertNotNull(review(session).issue())
        assertEquals("/discard 要保留的原文", session.input)
    }

    @Test fun heldActionsDoNotFollowAReplacedDraftTurnPermissionOrSession() {
        val session = editor("/queue new")
        var allowed = true
        val first = review(session) { allowed }
        allowed = false
        assertFalse(first.draft.enqueue("new"))
        session.input = "edited"
        allowed = true
        assertFalse(first.draft.enqueue("new"))
        session.input = "/queue new"
        val other = review(session)
        session.sessionId = "another"
        assertFalse(other.draft.place("changed"))
        session.sessionId = "sid"
        val replaced = review(session)
        session.live = LiveTurn()
        assertFalse(replaced.draft.place("changed"))
        val finished = review(session)
        session.live?.finished = true
        assertFalse(finished.draft.place("changed"))
        val revoked = review(session)
        session.holdForAccessLoss()
        assertFalse(revoked.draft.place("changed"))
        assertTrue(session.queue.entries.isEmpty())
        assertEquals("/queue new", session.input)
    }

    @Test fun retryConfirmsOnlyTheLatestQuestionAndNeverAnOlderAnswer() {
        val session = editor("/retry")
        val first = ChatMsg("user", listOf(Part.Text("前一个问题")), serverId = 11)
        val answer = ChatMsg("assistant", listOf(Part.Text("前一个回答")), serverId = 12)
        val latest = ChatMsg("user", listOf(Part.Text("最新问题")), serverId = 13)
        session.messages = listOf(first, answer)
        val old = ComposerRetry(review(session).draft)
        assertSame(first, old.question)
        assertSame(answer, old.answer)
        session.messages = session.messages + latest
        assertNotNull(old.issue())
        val next = ComposerRetry(review(session).draft)
        assertNull(next.issue())
        assertSame(latest, next.question)
        assertNull(next.answer)
        assertTrue("替换" in next.effect && "费用" in next.effect)
        session.addDraftAttachments(listOf(photo))
        assertNotNull(next.issue())
        val separate = ComposerRetry(review(session).draft)
        assertTrue(separate.asNew)
        assertTrue("保留已有记录" in separate.effect)
        session.saveComposer(session.queue.copy(draftReply = reply))
        assertNotNull(ComposerRetry(review(session).draft).issue())
        assertEquals("/retry", session.input)
    }

    @Test fun retryDistinguishesReadOnlyCheckFromNewWorkAndRevalidatesBeforeConfirmation() {
        val session = editor("/retry")
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = "a"))
        session.live = LiveTurn().apply { native = stream }
        stream.recoveryAction = NativeRecoveryAction.Reconnect
        val check = ComposerRetry(review(session).draft)
        assertNull(check.issue())
        assertTrue("不会重发" in check.effect)
        stream.recoveryAction = NativeRecoveryAction.RetryMessage
        assertNotNull(check.issue())
        val again = ComposerRetry(review(session).draft)
        assertTrue("扣费" in again.effect)
        session.live?.native =
            NativeTurnStream(NativeCheckpoint(admissionId = "b")).apply {
                recoveryAction = NativeRecoveryAction.RetryMessage
            }
        assertNotNull(again.issue())
        session.live?.native?.recoveryAction = NativeRecoveryAction.BeforeAdmission
        assertTrue("再次提交" in ComposerRetry(review(session).draft).effect)
    }

    @Test fun titleTimeAndHandoffKeepArgumentsAndDoNotRunSideEffectsOnCancel() {
        val title = editor("/title  新标题")
        assertEquals("新标题", review(title).argument)
        assertEquals("/title  新标题", title.input)
        assertEquals("telegram", review(editor("/handoff telegram")).argument)
        assertTrue(nextMessageTimeDisplay(false, "") == true)
        assertTrue(nextMessageTimeDisplay(false, "ON") == true)
        assertTrue(nextMessageTimeDisplay(true, "status") == true)
        assertTrue(nextMessageTimeDisplay(true, "off") == false)
        assertNull(nextMessageTimeDisplay(true, "tomorrow"))
        val stale = review(title)
        title.input = "updated"
        stale.open { error("must not clear a newer draft") }
        assertEquals("updated", title.input)
    }

    @Test fun handoffAcknowledgementMustBelongToTheReviewedHomeRoute() {
        fun valid() = JSONObject().put("session_key", "sid").put("platform", "telegram").put("queued", true)

        fun receipt(value: JSONObject) = value.handoffReceipt("bot", "sid", "telegram")
        val accepted = receipt(valid())
        assertTrue(accepted is SessionMutationOutcome.Applied && accepted.value.state == "pending")
        for (bad in listOf(
            JSONObject(),
            valid().put("queued", false),
            valid().put("session_key", "another"),
            valid().put("success", false),
            valid().put("platform", "other"),
            valid().put("state", "failed"),
            valid().put("profile", "other"),
            valid().put("ref", JSONObject().put("session_id", "another")),
            valid().put("ref", JSONObject().put("accepted", false)),
        )) {
            assertTrue(receipt(bad) is SessionMutationOutcome.UnknownOutcome)
        }
    }

    @Test fun attachmentFallbackRechecksGrantAndMalformedPagesNeverBecomePartialReceipts() =
        runBlocking {
            val pdf = ComposerAttachment("doc", "contract.pdf", "application/pdf", 8)
            val original = NativeCheckpoint(attachments = listOf(pdf))
            val calls = mutableListOf<String>()
            var granted = true
            val revoked =
                runCatching {
                    original.stageAttachments(
                        "sid",
                        { method, _ ->
                            calls += method
                            granted = false
                            throw NativeGatewayRpcException(-32601, "method_not_found")
                        },
                        { ByteArray(8) },
                        null,
                        { true },
                        { granted },
                    )
                }
            assertTrue(revoked.exceptionOrNull() is ApiException)
            assertEquals(listOf("pdf.attach"), calls)

            fun valid() = JSONObject().put("attached", true).put("pages", JSONArray().put(JSONObject().put("path", "/cache/p.png")))
            for (bad in listOf(
                valid().put("pages_attached", 2),
                valid().put("ref", JSONObject().put("ok", false)),
                valid().put("success", false),
                valid().apply { getJSONArray("pages").put(JSONObject().put("path", "../bad")) },
            )) {
                var saved = original
                val failed =
                    runCatching {
                        original.stageAttachments("sid", { _, _ -> bad }, { ByteArray(8) }, null, {
                            saved = it
                            true
                        }, allowUpload = { true })
                    }
                assertTrue(failed.exceptionOrNull() is NativeSubmissionUnconfirmed)
                assertEquals("doc", saved.uploads.inFlight)
                assertTrue(saved.uploads.receipts.isEmpty())
            }
        }
}
