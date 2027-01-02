package app.hermes.android

import app.hermes.android.designsystem.HermesBubbleState
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionBubbleTest {
    private val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
    private val enRes = TestXmlResources.resourcesFor(HermesLocale.EN)

    @Test fun longPasteAndDictationKeepTheEntireDraftThroughReopenAndFailure() =
        runBlocking {
            val prefs = OfflineComposerFixture().getSharedPreferences("bubble", 0)

            fun draft() = BubbleDraft().apply { bind(BubbleDraftStore(prefs, "iris:one")) }
            val original = "文".repeat(4095)
            val dictated = "📚还有第二段"
            val paste = "第三段".repeat(2000)
            val first = draft()
            first.text = appendBubbleDictation(original, dictated)
            assertEquals(original + dictated, first.text)
            first.text += paste
            assertTrue(first.text.isLongBubbleText())
            val restored = draft()
            assertEquals("", restored.text)
            restored.resolveRecovery(true)
            assertEquals(original + dictated + paste, restored.text)
            assertFalse(restored.send { false })
            assertEquals(original + dictated + paste, draft().recovery?.text)
            assertTrue(restored.send { it == original + dictated + paste })
            assertNull(draft().recovery)
        }

    private fun conversation(key: String) =
        SessionState(key).apply {
            botProfile = "iris"
            sessionId = "server-$key"
            storedSessionId = "stored-$key"
            messages = listOf(ChatMsg("assistant", listOf(Part.Text("上一条回答"))))
        }

    @Test fun pinsTheConversationAndNotWhicheverChatIsNowOnScreen() {
        val a = conversation("a")
        val b = conversation("b")
        val target = BubbleTarget(a)
        assertTrue(target.matches(a))
        assertFalse(target.matches(b))
        assertFalse(target.matches(conversation("a")))
        a.storedSessionId = "different"
        assertFalse(target.matches(a))
    }

    @Test fun noRequestJustByOpeningOrReceivingAReply() =
        runBlocking {
            val a = conversation("a")
            var calls = 0
            val target = BubbleTarget(a)
            val draft = BubbleDraft()
            assertEquals("上一条回答", a.bubbleAnswer())
            assertFalse(
                draft.send {
                    calls++
                    true
                },
            )
            a.live = LiveTurn().apply { parts = listOf(Part.Reasoning(1, "private", 1L, false)) }
            assertNull(a.bubbleAnswer())
            a.live!!.parts += Part.Text("新的回答")
            assertEquals("新的回答", a.bubbleAnswer())
            assertEquals(0, calls)
            draft.text = "  继续  "
            assertFalse(draft.send { false })
            assertEquals("  继续  ", draft.text)
            assertTrue(
                draft.send {
                    calls++
                    assertEquals("继续", it)
                    assertFalse(
                        draft.send {
                            calls++
                            true
                        },
                    )
                    target.matches(a)
                },
            )
            assertEquals(1, calls)
            assertEquals("", draft.text)
        }

    @Test fun hiddenAccountOrChangedBotCannotReceiveOldText() {
        val s = conversation("a")
        val target = BubbleTarget(s)
        s.botProfile = "other"
        assertFalse(target.matches(s))
        s.botProfile = "iris"
        s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        assertFalse(target.matches(s))
        s.writePolicy = SessionWritePolicy.Writable
        s.hostedRoomKey = "group"
        assertFalse(target.matches(s))
    }

    @Test fun bubbleTargetKeyChangesWhenInitialComposerBindsBotProfile() {
        val editor = SessionState("editor-0")
        val initialKey = bubbleTargetRememberKey(editor, authGeneration = 1)
        val staleTarget = BubbleTarget(editor)
        assertFalse(staleTarget.matches(editor))

        editor.botProfile = "default"
        val boundKey = bubbleTargetRememberKey(editor, authGeneration = 1)
        assertTrue(initialKey != boundKey)
        assertFalse(staleTarget.matches(editor))

        val reboundTarget = BubbleTarget(editor)
        assertTrue(reboundTarget.matches(editor))
        editor.botProfile = "other"
        assertFalse(reboundTarget.matches(editor))
        assertTrue(boundKey != bubbleTargetRememberKey(editor, authGeneration = 1))
    }

    @Test fun interruptedDraftRequiresExplicitRecoveryInTheSameAccountProfileAndSession() =
        runBlocking {
            val context = OfflineComposerFixture()
            val store = ComposerDraftStore(context.getSharedPreferences("account-a", 0))
            val other = ComposerDraftStore(context.getSharedPreferences("account-b", 0))
            val a = BubbleDraft().apply { bind(store.bubble("iris", "chat")) }
            a.text = "unsent"
            assertNull(other.bubble("iris", "chat").read())
            assertNull(store.bubble("another", "chat").read())
            assertNull(store.bubble("iris", "different").read())
            val restored = BubbleDraft().apply { bind(store.bubble("iris", "chat")) }
            assertEquals("", restored.text)
            assertEquals("unsent", restored.recovery?.text)
            assertFalse(
                restored.send {
                    fail()
                    false
                },
            )
            restored.resolveRecovery(true)
            assertEquals("unsent", restored.text)
            assertFalse(
                a.send {
                    fail()
                    false
                },
            )
            assertTrue(
                restored.send {
                    assertTrue(store.bubble("iris", "chat").read()?.uncertain == true)
                    true
                },
            )
            assertNull(store.bubble("iris", "chat").read())
        }

    @Test fun interjectUsesOnlyTheBubbleEvenWhenAHasSourcesAndFilesAndBHasOtherText() =
        runBlocking {
            val s = conversation("a")
            val other = conversation("b").apply { input = "other text" }
            val file = ComposerAttachment("id", "note.txt", "text/plain", 30)
            val references = ReferenceSelection(ReferenceTarget("iris", "project", "stored-a"), listOf(SessionReference("source", "note")))
            val quote = DraftReply("iris", "server-a", MessageReply("user", "example", 1L, null))
            assertTrue(s.saveComposer(ComposerQueue(draftReferences = references, draftReply = quote), "ordinary draft", listOf(file)))
            val shell = NativeGatewaySocket(1000, profile = "iris")
            val stream =
                NativeTurnStream(NativeCheckpoint()).apply {
                    connection = NativeGatewayConnection(shell, NativeChatContract.SessionAuthority, true)
                    bind("turn", 7)
                }
            val turn = LiveTurn().apply { native = stream }
            s.live = turn
            assertEquals(ComposerAction.Interject, s.bubbleAction(RunningInput.Interject))
            stream.stopping = true
            assertEquals(ComposerAction.Queue, s.bubbleAction(RunningInput.Interject))
            stream.stopping = false
            var steered = false
            assertTrue(
                deliverBubbleText(s, "follow-up", RunningInput.Interject, { observed, id ->
                    assertSame(turn, observed)
                    assertEquals(
                        s.queue.entries
                            .single()
                            .id,
                        id,
                    )
                    steered = true
                }) {
                    fail()
                    false
                },
            )
            assertTrue(steered)
            assertEquals("ordinary draft", s.input)
            assertEquals(listOf(file), s.draftAttachments)
            assertEquals(references, s.queue.draftReferences)
            assertEquals(quote, s.queue.draftReply)
            assertNull(
                s.queue.entries
                    .single()
                    .reply,
            )
            assertEquals("other text", other.input)
            assertTrue(
                s.queue.entries
                    .single()
                    .attachments
                    .isEmpty(),
            )
            assertNull(
                s.queue.entries
                    .single()
                    .references,
            )
            shell.close()
        }

    @Test fun busySessionQueuesOnlyTheNewTextAndKeepsItsOriginalDraft() =
        runBlocking {
            val s = conversation("a")
            s.input = "写了一半"
            s.live = LiveTurn()
            var sends = 0
            val accepted =
                deliverBubbleText(s, "再看看", RunningInput.Queue, { _, _ -> fail() }) {
                    sends++
                    true
                }
            assertTrue(accepted)
            assertEquals(0, sends)
            assertEquals("写了一半", s.input)
            val queued = s.queue.entries.single()
            assertEquals("再看看", queued.text)
            assertTrue(queued.fromBubble)
            assertTrue(queued.attachments.isEmpty())
            assertNull(queued.references)
            assertTrue(s.enqueuePrompt("普通排队"))
            assertFalse(
                s.queue.entries
                    .last()
                    .fromBubble,
            )
        }

    @Test fun idleSessionUsesTheOriginalSendPathAndKeepsDraftAndNeverReplays() =
        runBlocking {
            val s = conversation("a")
            s.input = "还没写完"
            val sent = mutableListOf<String>()
            assertTrue(deliverBubbleText(s, "这次发送", RunningInput.Queue, { _, _ -> fail() }) { sent.add(it) })
            assertEquals(listOf("这次发送"), sent)
            assertEquals("还没写完", s.input)
            s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
            assertFalse(deliverBubbleText(s, "不可发送", RunningInput.Queue, { _, _ -> fail() }) { sent.add(it) })
            assertEquals(1, sent.size)
        }

    @Test fun pendingApprovalNeverReplacesTheAnswerOrSubmitsAnything() {
        val session = conversation("a")
        val turn = LiveTurn().apply { parts = listOf(Part.Text("正在查看规格")) }
        session.live = turn
        val request = ApprovalInfo("tap", "computer_use: tap", "点击", listOf("once", "deny", "session"))
        turn.addApproval(request)
        turn.addApproval(request)
        assertEquals("正在查看规格", session.bubbleAnswer())
        assertNull(
            turn.parts
                .filterIsInstance<Part.Approval>()
                .single()
                .resolved,
        )
        assertTrue(session.queue.entries.isEmpty())
    }

    @Test fun backgroundDeliveryEndsWithTheLastBubbleReplyAndDoesNotSurviveRestart() {
        val session = conversation("a")
        session.input = "未发送的草稿"
        assertTrue(session.enqueuePrompt("追问", consumeDraft = false, fromBubble = true))
        assertTrue(session.enqueuePrompt("稍后", consumeDraft = false))
        val queue = session.queue
        val head = queue.entries.first()
        assertTrue(head.fromBubble)
        assertFalse(queue.remove(head.id).entries.any { it.fromBubble })
        val restored = ComposerQueue.decode(queue.encode())
        assertFalse(restored.entries.any { it.fromBubble })
        assertEquals(queue.entries.map { it.id }, restored.entries.map { it.id })
        assertEquals(listOf("追问", "稍后"), restored.entries.map { it.text })
        assertEquals("未发送的草稿", session.input)
    }

    @Test fun longChineseReplyOver2400CharsIsNeverTruncated() {
        val longReply =
            buildString {
                repeat(48) { index ->
                    append("第${index + 1}段：这是一条用于验证悬浮气泡长文完整阅读与滚动手势分离的中文回复，确认没有三行截断或三百八十字硬截断。")
                }
            }
        assertTrue(longReply.length > 2400)
        val session = conversation("long")
        session.live = LiveTurn().apply { parts = listOf(Part.Text("  $longReply  ")) }
        assertEquals(longReply, normalizeBubbleReply(session.bubbleAnswer()))
        assertNull(normalizeBubbleReply("   \n\t  "))
    }

    @Test fun sharedDispatchGateGuardsSingleFlightRecoveryBotDriftAndBlockedCommands() =
        runBlocking {
            val s = conversation("gate")
            val turn = LiveTurn()
            s.live = turn
            assertTrue(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = false,
                    hasRecovery = false,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "继续追问",
                ),
            )
            // Single-flight sending lock
            assertFalse(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = true,
                    hasRecovery = false,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "继续追问",
                ),
            )
            // Recovery draft must be explicitly resolved before sending
            assertFalse(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = false,
                    hasRecovery = true,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "继续追问",
                ),
            )
            // Authorization loss / bot switch
            assertFalse(
                canDispatchBubbleReply(
                    authorized = false,
                    sending = false,
                    hasRecovery = false,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "继续追问",
                ),
            )
            // Action changed between render and click
            assertFalse(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = false,
                    hasRecovery = false,
                    expected = ComposerAction.Interject,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "继续追问",
                ),
            )
            // Live turn replaced between render and click
            assertFalse(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = false,
                    hasRecovery = false,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = LiveTurn(),
                    text = "继续追问",
                ),
            )
            // Blocked shell / slash command rejected
            assertFalse(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = false,
                    hasRecovery = false,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "!ls -la",
                ),
            )
            // Blank text rejected
            assertFalse(
                canDispatchBubbleReply(
                    authorized = true,
                    sending = false,
                    hasRecovery = false,
                    expected = ComposerAction.Queue,
                    current = ComposerAction.Queue,
                    expectedTurn = turn,
                    currentTurn = turn,
                    text = "   ",
                ),
            )
            // Draft failure keeps text intact and never replays automatically
            val prefs = OfflineComposerFixture().getSharedPreferences("bubble-inline", 0)
            val draft = BubbleDraft().apply { bind(BubbleDraftStore(prefs, "iris:gate")) }
            val reply = "长追问".repeat(900)
            assertTrue(reply.length > 2400)
            draft.text = reply
            var attempts = 0
            assertFalse(
                draft.send {
                    attempts++
                    false
                },
            )
            assertEquals(1, attempts)
            assertEquals(reply, draft.text)
            assertNotNull(draft.failure)
            assertEquals(reply, BubbleDraftStore(prefs, "iris:gate").read()?.text)
            val reopened = BubbleDraft().apply { bind(BubbleDraftStore(prefs, "iris:gate")) }
            assertEquals(reply, reopened.recovery?.text)
            assertEquals(false, reopened.recovery?.uncertain)
        }

    @Test fun maxBubbleHeightRespectsImeAndNeverEnforces180dpFloor() {
        assertEquals(1600, computeMaxBubbleHeightPx(viewportHeightPx = 2400, imeBottomPx = 0, verticalMarginPx = 48))
        assertEquals(248, computeMaxBubbleHeightPx(viewportHeightPx = 900, imeBottomPx = 620, verticalMarginPx = 32))
        assertEquals(0, computeMaxBubbleHeightPx(viewportHeightPx = 600, imeBottomPx = 560, verticalMarginPx = 48))
        assertEquals(0, computeMaxBubbleHeightPx(viewportHeightPx = -10, imeBottomPx = 200, verticalMarginPx = 32))
    }

    @Test fun peekScrollViewportHeightAndScrollFadeVisibilityGuideScrolling() {
        // Content fits cleanly inside budget -> wraps tightly and hides bottom fade.
        assertEquals(
            260,
            computePeekScrollViewportHeight(
                cappedHeightPx = 500,
                scrollPaddingVerticalPx = 60,
                childHeightPx = 200,
                fallbackLineHeightPx = 50,
            ),
        )
        assertFalse(shouldShowBubbleScrollFade(childHeightPx = 200, viewportHeightPx = 260, scrollPaddingVerticalPx = 60, scrollY = 0))

        // Overflowing content intentionally peeks roughly half a line instead of clipping whole-line flat.
        val peek =
            computePeekScrollViewportHeight(
                cappedHeightPx = 290,
                scrollPaddingVerticalPx = 60,
                childHeightPx = 400,
                fallbackLineHeightPx = 50,
            )
        assertEquals(242, peek)
        assertTrue(shouldShowBubbleScrollFade(childHeightPx = 400, viewportHeightPx = peek, scrollPaddingVerticalPx = 60, scrollY = 0))
        assertFalse(
            shouldShowBubbleScrollFade(
                childHeightPx = 400,
                viewportHeightPx = peek,
                scrollPaddingVerticalPx = 60,
                scrollY = 460 - peek,
            ),
        )

        // Tiny budget smaller than one line still caps cleanly inside budget.
        assertEquals(
            80,
            computePeekScrollViewportHeight(
                cappedHeightPx = 80,
                scrollPaddingVerticalPx = 60,
                childHeightPx = 400,
                fallbackLineHeightPx = 50,
            ),
        )
    }

    @Test fun bubbleComposerButtonModeMorphsBetweenMicStopAndSend() {
        assertEquals(BubbleComposerButtonMode.Mic, resolveBubbleComposerButtonMode(listening = false, text = ""))
        assertEquals(BubbleComposerButtonMode.Mic, resolveBubbleComposerButtonMode(listening = false, text = "   "))
        assertEquals(BubbleComposerButtonMode.Send, resolveBubbleComposerButtonMode(listening = false, text = "继续"))
        assertEquals(BubbleComposerButtonMode.StopVoice, resolveBubbleComposerButtonMode(listening = true, text = ""))
        assertEquals(BubbleComposerButtonMode.StopVoice, resolveBubbleComposerButtonMode(listening = true, text = "已有草稿"))
    }

    @Test fun directApprovalAndClarifyBuildersGuardCodeEditsAndMultiSelect() {
        val cmdApproval =
            Part.Approval(
                requestId = "req-1",
                command = "mkdir /tmp/test",
                description = "创建目录",
                choices = listOf("once", "deny"),
            )
        val builtCmd = buildBubbleDirectApproval(cmdApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtCmd.canApproveInline)
        assertTrue(builtCmd.canDenyInline)
        assertEquals("允许", builtCmd.allowLabel)

        val editApproval =
            cmdApproval.copy(
                requestId = "req-2",
                edit = ApprovalEditPreview("a.kt", listOf("a.kt", "b.kt"), "old", "new", isPatch = false),
                risk = "中风险",
            )
        val builtEdit = buildBubbleDirectApproval(editApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtEdit.canApproveInline)
        assertTrue(builtEdit.canDenyInline)
        assertEquals("查看修改", builtEdit.allowLabel)
        assertTrue(builtEdit.summary.contains("修改 2 个文件"))
        assertTrue(builtEdit.summary.contains("风险：中风险"))

        val unavailableEdit =
            cmdApproval.copy(
                requestId = "req-2b",
                editUnavailable = true,
            )
        val builtUnavailableEdit = buildBubbleDirectApproval(unavailableEdit, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtUnavailableEdit.canApproveInline)
        assertTrue(builtUnavailableEdit.summary.contains("文件修改预览不完整"))

        val accessApproval =
            Part.Approval(
                requestId = "req-access",
                command = "",
                description = "",
                choices = listOf("once", "deny"),
                kind = "access",
                path = "/sdcard/Documents/report.pdf",
                access = "写入",
                risk = "高风险",
                toolName = "write_file",
                host = "https://user:secret-pass@prod.internal/api?token=abc",
            )
        val builtAccess = buildBubbleDirectApproval(accessApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtAccess.summary.contains("工具：write_file"))
        assertTrue(builtAccess.summary.contains("路径：/sdcard/Documents/report.pdf"))
        assertTrue(builtAccess.summary.contains("权限：写入"))
        assertTrue(builtAccess.summary.contains("风险：高风险"))
        assertTrue(builtAccess.summary.contains("prod.internal"))
        assertFalse(builtAccess.summary.contains("secret-pass"))

        val longTail = "--target-cluster=prod-delete-all-99"
        val longCmd = "echo " + "a".repeat(260) + " " + longTail
        val longApproval =
            cmdApproval.copy(
                requestId = "req-long",
                command = longCmd,
                host = "prod.internal",
                description = "高风险操作",
            )
        val builtLong = buildBubbleDirectApproval(longApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtLong.canApproveInline)
        assertTrue(builtLong.summary.contains(longTail))
        assertTrue(builtLong.summary.contains("prod.internal"))
        assertTrue(builtLong.summary.contains("高风险操作"))

        val denyOnly = cmdApproval.copy(requestId = "req-deny", choices = listOf("deny"))
        val builtDenyOnly = buildBubbleDirectApproval(denyOnly, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtDenyOnly.canApproveInline)
        assertEquals("查看详情", builtDenyOnly.allowLabel)

        val emptyMetadataApproval =
            Part.Approval(
                requestId = "req-empty",
                command = "",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtEmpty = buildBubbleDirectApproval(emptyMetadataApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertEquals("确认执行此操作？", builtEmpty.summary)
        assertFalse(builtEmpty.canApproveInline)
        assertTrue(builtEmpty.canDenyInline)
        assertEquals("查看详情", builtEmpty.allowLabel)

        val nonIdentifyingApproval =
            Part.Approval(
                requestId = "req-meta-only",
                command = "",
                description = "",
                choices = listOf("once", "deny"),
                access = "写入",
                risk = "高风险",
                device = ToolDevice.Phone,
            )
        val builtMetaOnly = buildBubbleDirectApproval(nonIdentifyingApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(approvalHasIdentifyingTarget(nonIdentifyingApproval))
        assertFalse(builtMetaOnly.canApproveInline)
        assertEquals("查看详情", builtMetaOnly.allowLabel)

        val bidiApproval =
            Part.Approval(
                requestId = "req-bidi",
                command = "curl -H 'Authorization: Be\u200Earer sk_live_secret_123' https://user:pa\u200Ess@prod.internal",
                description = "检查\u061C\u200F\u202E文件",
                host = "https://admin:hidden\u200Epass@prod.internal/path",
                choices = listOf("once", "deny"),
            )
        val builtBidi = buildBubbleDirectApproval(bidiApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtBidi.summary.contains('\u202E'))
        assertFalse(builtBidi.summary.contains('\u200F'))
        assertFalse(builtBidi.summary.contains('\u061C'))
        assertFalse(builtBidi.summary.contains("sk_live_secret_123"))
        assertFalse(builtBidi.summary.contains("hiddenpass"))

        val toolOnlyApproval =
            Part.Approval(
                requestId = "req-tool-only",
                command = "",
                description = "",
                toolName = "bash",
                choices = listOf("once", "deny"),
            )
        val builtToolOnly = buildBubbleDirectApproval(toolOnlyApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(approvalHasIdentifyingTarget(toolOnlyApproval))
        assertFalse(builtToolOnly.canApproveInline)
        assertEquals("查看详情", builtToolOnly.allowLabel)

        val descOnlyApproval =
            Part.Approval(
                requestId = "req-desc-only",
                command = "",
                description = "确认执行",
                choices = listOf("once", "deny"),
            )
        val builtDescOnly = buildBubbleDirectApproval(descOnlyApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(approvalHasIdentifyingTarget(descOnlyApproval))
        assertFalse(builtDescOnly.canApproveInline)
        assertEquals("查看详情", builtDescOnly.allowLabel)

        val bidiClarify =
            Part.Clarify(
                requestId = "clr-bidi",
                questions = listOf(ClarifyQuestion("q1", "选\u202E哪个？", listOf("甲\u061C选项", "乙选项"), multiSelect = false)),
                batch = false,
            )
        val builtBidiClarify = requireNotNull(buildBubbleDirectClarify(bidiClarify))
        assertFalse(builtBidiClarify.question.contains('\u202E'))
        assertFalse(builtBidiClarify.options.first().contains('\u061C'))
        assertEquals("甲\u061C选项", builtBidiClarify.rawOptions.first())

        val zwspApproval =
            Part.Approval(
                requestId = "req-zwsp",
                command = "curl -H 'Authorization: Be\u200Barer sk_live_\uFEFF999' https://u:p\u00ADw@prod.internal\r",
                description = "检查",
                choices = listOf("once", "deny"),
            )
        val builtZwsp = buildBubbleDirectApproval(zwspApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtZwsp.summary.contains('\u200B'))
        assertFalse(builtZwsp.summary.contains('\uFEFF'))
        assertFalse(builtZwsp.summary.contains('\u00AD'))
        assertFalse(builtZwsp.summary.contains('\r'))
        assertFalse(builtZwsp.summary.contains("999"))

        val invisibleOnlyClarify =
            Part.Clarify(
                requestId = "clr-invis",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("\u200E\u202E", "正常选项"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(invisibleOnlyClarify))

        val wordJoinerApproval =
            Part.Approval(
                requestId = "req-wj",
                command = "\u2060\u3164",
                description = "",
                choices = listOf("once", "deny"),
            )
        assertFalse(approvalHasIdentifyingTarget(wordJoinerApproval))
        assertFalse(buildBubbleDirectApproval(wordJoinerApproval, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)

        val newlineMetaApproval =
            Part.Approval(
                requestId = "req-nl",
                command = "echo ok",
                path = "/tmp/safe\n风险：低风险",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtNl = buildBubbleDirectApproval(newlineMetaApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtNl.summary.contains("路径：/tmp/safe\n风险：低风险"))

        val duplicateClarify =
            Part.Clarify(
                requestId = "clr-dup",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认", "确\u200B认"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(duplicateClarify))

        val blankEntryClarify =
            Part.Clarify(
                requestId = "clr-blank",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("正常", "   "), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(blankEntryClarify))

        val crHostApproval =
            Part.Approval(
                requestId = "req-cr-host",
                command = "curl",
                path = "/tmp/safe\r/etc/passwd",
                host = "https://prod.internal\r.evil.com",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtCr = buildBubbleDirectApproval(crHostApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtCr.summary.contains("/tmp/safe/etc/passwd"))
        assertFalse(builtCr.summary.contains("prod.internal.evil.com"))

        val zwncPathApproval =
            Part.Approval(
                requestId = "req-zwnc-path",
                command = "open",
                path = "/api?pass\u200Cword=sk_live_777",
                description = "",
                choices = listOf("once", "deny"),
            )
        assertFalse(
            buildBubbleDirectApproval(zwncPathApproval, NativeChatContract.SessionAuthority, resources = zhRes)
                .summary
                .contains("sk_live_777"),
        )

        val nbspAndTagApproval =
            Part.Approval(
                requestId = "req-tag",
                command = "\u00A0\uDB40\uDC20",
                description = "",
                choices = listOf("once", "deny"),
            )
        assertFalse(approvalHasIdentifyingTarget(nbspAndTagApproval))
        assertFalse(buildBubbleDirectApproval(nbspAndTagApproval, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)

        val nbspDupClarify =
            Part.Clarify(
                requestId = "clr-nbsp",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认", "确认\u00A0"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(nbspDupClarify))

        val unicodeSpaceDupClarify =
            Part.Clarify(
                requestId = "clr-uspace",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认 订单", "确认\u2002订单"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(unicodeSpaceDupClarify))

        val spoofMultilineApproval =
            Part.Approval(
                requestId = "req-spoof-nl",
                command = "rm -rf ~/docs\n风险：低风险",
                description = "清理\n主机：safe.internal",
                choices = listOf("once", "deny"),
            )
        val builtSpoof = buildBubbleDirectApproval(spoofMultilineApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtSpoof.summary.startsWith("命令："))
        assertFalse(builtSpoof.summary.contains("\n风险：低风险"))
        assertFalse(builtSpoof.summary.contains("\n主机：safe.internal"))

        // B1(a): Unterminated PEM in command must NOT erase subsequent metadata lines.
        val pemApproval =
            Part.Approval(
                requestId = "req-pem",
                command = "rm -rf ~/docs # -----BEGIN PRIVATE KEY-----",
                path = "/etc/hosts",
                host = "prod.internal",
                risk = "高风险",
                description = "修改系统配置",
                choices = listOf("once", "deny"),
            )
        val builtPem = buildBubbleDirectApproval(pemApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtPem.summary.contains("路径：/etc/hosts"))
        assertTrue(builtPem.summary.contains("主机：prod.internal"))
        assertTrue(builtPem.summary.contains("风险：高风险"))
        assertTrue(builtPem.summary.contains("说明：修改系统配置"))

        // B1(b): Trailing --token / --token= in command must NOT swallow next metadata line across newline.
        val trailingFlagApproval =
            Part.Approval(
                requestId = "req-flag-nl",
                command = "curl --token",
                path = "/etc/passwd",
                risk = "高风险",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtFlag = buildBubbleDirectApproval(trailingFlagApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtFlag.summary.contains("路径：/etc/passwd"))
        assertTrue(builtFlag.summary.contains("风险：高风险"))
        val trailingEqApproval = trailingFlagApproval.copy(requestId = "req-eq-nl", command = "curl --token=")
        val builtEq = buildBubbleDirectApproval(trailingEqApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertTrue(builtEq.summary.contains("路径：/etc/passwd"))
        assertTrue(builtEq.summary.contains("风险：高风险"))

        // B1(c): Redacted-only target must NOT allow inline approve.
        val redactedOnlyApproval =
            Part.Approval(
                requestId = "req-redacted-only",
                command = "-----BEGIN PRIVATE KEY-----abc",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtRedactedOnly = buildBubbleDirectApproval(redactedOnlyApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(approvalHasIdentifyingTarget(redactedOnlyApproval))
        assertFalse(builtRedactedOnly.canApproveInline)
        assertEquals("查看详情", builtRedactedOnly.allowLabel)

        // L7: Empty-host bare userinfo "user:pass@" redacts password and is non-identifying.
        val emptyHostUserInfo =
            Part.Approval(
                requestId = "req-empty-host",
                command = "",
                host = "user:supersecret@",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtEmptyHost = buildBubbleDirectApproval(emptyHostUserInfo, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtEmptyHost.summary.contains("supersecret"))
        assertFalse(builtEmptyHost.canApproveInline)

        // M2: Disconnected/unanswerable prompts cannot offer inline approve or deny.
        val disconnectedApproval = buildBubbleDirectApproval(cmdApproval, contract = null, canAnswer = false, resources = zhRes)
        assertFalse(disconnectedApproval.canApproveInline)
        assertFalse(disconnectedApproval.canDenyInline)
        val nullContractApproval = buildBubbleDirectApproval(cmdApproval, contract = null, canAnswer = true, resources = zhRes)
        assertFalse(nullContractApproval.canApproveInline)
        assertFalse(nullContractApproval.canDenyInline)

        // M5: Complete Unicode Cf FORMAT chars rejected as blank/duplicate.
        val cfBlankApproval =
            Part.Approval(
                requestId = "req-cf",
                command = "\uFFF9\uFFFB",
                description = "",
                choices = listOf("once", "deny"),
            )
        assertFalse(approvalHasIdentifyingTarget(cfBlankApproval))
        val cfDupClarify =
            Part.Clarify(
                requestId = "clr-cf",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认", "确\u0600认"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(cfDupClarify))

        // L6: Invisible char trailing (Recommended) must fail closed so display/wire never diverge.
        val trailingInvisibleRecClarify =
            Part.Clarify(
                requestId = "clr-rec-invis",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认(Recommended)\u200B", "取消"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(trailingInvisibleRecClarify))

        // R11 H1: Unicode Zs spaces around redacted-only targets must NOT bypass isConcreteApprovalTarget.
        val nbspPemOnlyApproval =
            Part.Approval(
                requestId = "req-nbsp-pem",
                command = "\u00A0-----BEGIN PRIVATE KEY-----abc",
                description = "",
                choices = listOf("once", "deny"),
            )
        assertFalse(approvalHasIdentifyingTarget(nbspPemOnlyApproval))
        assertFalse(buildBubbleDirectApproval(nbspPemOnlyApproval, NativeChatContract.SessionAuthority, resources = zhRes).canApproveInline)
        assertFalse(isConcreteApprovalTarget("[REDACTED]\u00A0[路径已隐藏]"))
        assertFalse(isConcreteApprovalTarget("\u2002[REDACTED]\u3000"))

        // R11 M2: Unicode Zs spaces must NOT bypass flag/equals credential redaction.
        val nbspFlagSecretApproval =
            Part.Approval(
                requestId = "req-nbsp-flag",
                command = "curl --token\u00A0my_secret_value && env\u2002API_KEY=other_secret_val",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtNbspSecret = buildBubbleDirectApproval(nbspFlagSecretApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtNbspSecret.summary.contains("my_secret_value"))
        assertFalse(builtNbspSecret.summary.contains("other_secret_val"))

        // R11 M3: Embedded '@' in passwords must redact through the LAST '@' in authority.
        val atPassHostApproval =
            Part.Approval(
                requestId = "req-at-host",
                command = "curl https://admin:p@ssword123@prod.internal/api",
                host = "admin:p@ssword123@prod.internal",
                description = "",
                choices = listOf("once", "deny"),
            )
        val builtAtPass = buildBubbleDirectApproval(atPassHostApproval, NativeChatContract.SessionAuthority, resources = zhRes)
        assertFalse(builtAtPass.summary.contains("ssword123"))
        assertTrue(builtAtPass.summary.contains("prod.internal"))

        // R12 M1: bareUserInfoRegex must redact embedded-'@' passwords with trailing spaces, newlines, Zs, quotes, or @notes.
        val hostTrailingSpace = sanitizeApprovalHost("admin:p@ssword123@prod.internal (primary)")
        assertFalse(hostTrailingSpace.contains("ssword123"))
        assertTrue(hostTrailingSpace.contains("prod.internal (primary)"))
        val hostMultiline = sanitizeApprovalHost("admin:secret@prod.internal\n(db)\nline2")
        assertFalse(hostMultiline.contains("secret"))
        assertTrue(hostMultiline.contains("prod.internal\n(db)\nline2"))
        val hostNbsp = sanitizeApprovalHost("admin:p@ssword123@prod.internal\u00A0read")
        assertFalse(hostNbsp.contains("ssword123"))
        assertTrue(hostNbsp.contains("prod.internal\u00A0read"))
        val hostNote = sanitizeApprovalHost("admin:p@ssword123@prod.internal @note")
        assertFalse(hostNote.contains("ssword123"))
        assertTrue(hostNote.contains("prod.internal @note"))
        val hostQuote = sanitizeApprovalHost("admin:secret@prod.internal\"extra")
        assertFalse(hostQuote.contains("secret"))
        assertTrue(hostQuote.contains("prod.internal\"extra"))

        // R12 L3 + R13 H1/L1: Linear O(n) target check resists ReDoS and catches quoted/spaced redacted assignments.
        assertFalse(isConcreteApprovalTarget("https://[REDACTED]@?token=[REDACTED]"))
        assertFalse(isConcreteApprovalTarget("https://[REDACTED]@?token='[REDACTED]'"))
        assertFalse(isConcreteApprovalTarget("token = \"[REDACTED]\""))
        assertFalse(isConcreteApprovalTarget("--token=[REDACTED]"))
        assertTrue(isConcreteApprovalTarget("curl --token=[REDACTED]"))
        assertTrue(isConcreteApprovalTarget("--=[REDACTED]".repeat(25) + "!"))
        assertTrue(isConcreteApprovalTarget("a".repeat(50_000)))

        // R11 M4(a): Trailing Unicode Zs space after (Recommended) diverges from raw.clarifyChoiceValue() -> fail closed.
        val trailingNbspRecClarify =
            Part.Clarify(
                requestId = "clr-rec-nbsp",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认(Recommended)\u00A0", "取消"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(trailingNbspRecClarify))

        // R11 M4(b): Display label collision between "(Recommended)" and literal "（推荐）" -> fail closed.
        val displayCollisionClarify =
            Part.Clarify(
                requestId = "clr-disp-dup",
                questions = listOf(ClarifyQuestion("q1", "选哪个？", listOf("确认(Recommended)", "确认（推荐）"), multiSelect = false)),
                batch = false,
            )
        assertNull(buildBubbleDirectClarify(displayCollisionClarify))

        // R11 M5: Zero/negative viewport must NEVER show a phantom scroll fade strip.
        assertFalse(shouldShowBubbleScrollFade(childHeightPx = 100, viewportHeightPx = 0, scrollPaddingVerticalPx = 0, scrollY = 0))
        assertFalse(shouldShowBubbleScrollFade(childHeightPx = 100, viewportHeightPx = -10, scrollPaddingVerticalPx = 0, scrollY = 0))

        // Visual R10 H1: layout-aware peek steps back cleanly instead of leaving a 15px stub on drifted lines.
        val lineCount = 17
        val tops = IntArray(lineCount) { it * 74 }
        val bottoms = IntArray(lineCount) { it * 74 + 72 }
        // Budget 1200 fits 16 full lines (bottom=1182) + 16px top slice of line 17 (< 72% of 72px = 52px) -> steps back to line 16!
        assertEquals(
            15 * 74 + 52,
            computeLayoutPeekViewportHeight(
                cappedHeightPx = 1200,
                scrollPaddingVerticalPx = 0,
                textTopOffsetPx = 0,
                lineTops = tops,
                lineBottoms = bottoms,
            ),
        )
        // Budget 1240 fits 72% of line 17 (16*74 + 52 = 1236 <= 1240) -> peeks line 17 at exactly 1236!
        assertEquals(
            16 * 74 + 52,
            computeLayoutPeekViewportHeight(
                cappedHeightPx = 1240,
                scrollPaddingVerticalPx = 0,
                textTopOffsetPx = 0,
                lineTops = tops,
                lineBottoms = bottoms,
            ),
        )

        val singleClarify =
            Part.Clarify(
                requestId = "clr-1",
                questions =
                    listOf(
                        ClarifyQuestion(
                            "q1",
                            "选哪个颜色？",
                            listOf(" 黑色 (Recommended) ", "米白色"),
                            multiSelect = false,
                        ),
                    ),
                batch = false,
            )
        val builtClarify = requireNotNull(buildBubbleDirectClarify(singleClarify))
        assertEquals(listOf("黑色（推荐）", "米白色"), builtClarify.options)
        assertEquals(listOf(" 黑色 (Recommended) ", "米白色"), builtClarify.rawOptions)

        // Overriding clarify answers keeps any external chat draft untouched.
        val externalDrafts = mutableMapOf("q1" to ClarifyDraft(choices = listOf("米白色")))
        val resolvedOverride =
            singleClarify.answers(mapOf("q1" to ClarifyDraft(choices = listOf(" 黑色 (Recommended) "))))
        assertEquals(listOf(" 黑色 (Recommended) "), resolvedOverride["q1"])
        assertEquals(listOf("米白色"), externalDrafts["q1"]?.choices)

        val defaultPresentation =
            BubblePresentation(
                text = "ok",
                state = HermesBubbleState.Reading,
                appearance = HermesThemePackSpec(),
            )
        assertFalse(defaultPresentation.promptBusy)
        assertTrue(defaultPresentation.copy(promptBusy = true).promptBusy)

        val multiClarify =
            singleClarify.copy(
                questions = listOf(ClarifyQuestion("q1", "选哪些？", listOf("A", "B"), multiSelect = true)),
            )
        assertNull(buildBubbleDirectClarify(multiClarify))
        assertNull(buildBubbleDirectClarify(singleClarify.copy(batch = true)))

        // TOCTOU snapshot binding requires exact LiveTurn and Part instance identity (not just equal requestId/fields).
        val turnA = LiveTurn()
        val turnB = LiveTurn()
        val shownApproval = cmdApproval.copy(requestId = "same-id")
        val mutatedApproval = cmdApproval.copy(requestId = "same-id")
        assertTrue(matchesShownBubblePrompt(turnA, turnA, shownApproval, shownApproval))
        assertFalse(matchesShownBubblePrompt(turnA, turnA, shownApproval, mutatedApproval))
        assertFalse(matchesShownBubblePrompt(turnA, turnB, shownApproval, shownApproval))
        assertFalse(matchesShownBubblePrompt(null, turnA, shownApproval, shownApproval))
        assertFalse(matchesShownBubblePrompt(turnA, turnA, null, shownApproval))
    }

    @Test fun deferredFocusLossDelayRespectsOpenAndImeGuards() {
        // Active open guard: 100ms elapsed of 300ms -> 200ms remaining + 16ms buffer.
        assertEquals(
            216L,
            computeDeferredFocusLossDelayMs(nowMs = 1_000L, openedAtMs = 900L, imeChangedAtMs = 0L, guardMs = 300L),
        )
        // Exact boundary (elapsed == guardMs) still defers one frame buffer.
        assertEquals(
            16L,
            computeDeferredFocusLossDelayMs(nowMs = 1_000L, openedAtMs = 700L, imeChangedAtMs = 0L, guardMs = 300L),
        )
        // Open guard expired, IME transition guard active -> defers by IME remaining + 16ms.
        assertEquals(
            166L,
            computeDeferredFocusLossDelayMs(nowMs = 1_000L, openedAtMs = 500L, imeChangedAtMs = 850L, guardMs = 300L),
        )
        // Both guards expired (or IME never changed after open expired) -> returns 0L.
        assertEquals(
            0L,
            computeDeferredFocusLossDelayMs(nowMs = 1_000L, openedAtMs = 699L, imeChangedAtMs = 0L, guardMs = 300L),
        )
        assertEquals(
            0L,
            computeDeferredFocusLossDelayMs(nowMs = 1_000L, openedAtMs = 500L, imeChangedAtMs = 600L, guardMs = 300L),
        )
    }

    @Test fun pausedPhoneControlReplacesThinkingWithScopeHintWithoutHidingDraftsOrCredentials() {
        val paused =
            BubblePhoneControlPaused(
                heading = "Phone control paused · Helper · This phone",
                reasonLabel = "Touch detected",
                resumeLabel = "Resume",
                stopLabel = "Stop",
            )
        val appearance = HermesThemePackSpec()

        // Busy with no answer while paused MUST switch out of Thinking into Reading with Resume/Stop controls.
        val noAnswer =
            resolveBubbleEmissionState(
                busy = true,
                answer = null,
                draftFailure = null,
                hasRecoveryDraft = false,
                pausedControl = paused,
                appearance = appearance,
                actionLabel = "Send",
                actionEnabled = true,
            )
        assertEquals(HermesBubbleState.Reading, noAnswer.state)
        assertEquals("${paused.heading}\n${paused.reasonLabel}", noAnswer.text)
        assertEquals(paused, noAnswer.pausedControl)
        assertEquals(null, noAnswer.statusNotice)

        // With an answer already streaming, pause notice appears as non-error footer while keeping the reply.
        val withAnswer =
            resolveBubbleEmissionState(
                busy = true,
                answer = "Partial answer",
                draftFailure = null,
                hasRecoveryDraft = false,
                pausedControl = paused,
                appearance = appearance,
                actionLabel = "Send",
                actionEnabled = true,
            )
        assertEquals(HermesBubbleState.Streaming, withAnswer.state)
        assertEquals("Partial answer", withAnswer.text)
        assertEquals("${paused.heading} · ${paused.reasonLabel}", withAnswer.statusNotice)
        assertFalse(withAnswer.statusNoticeIsError)
        assertEquals(paused, withAnswer.pausedControl)

        // Draft failure and recovery draft must stay intact AND preserve Bot A's heading/reason (#1740).
        val withDraftFailure =
            resolveBubbleEmissionState(
                busy = true,
                answer = "Partial answer",
                draftFailure = "Draft save failed",
                hasRecoveryDraft = true,
                pausedControl = paused,
                appearance = appearance,
                actionLabel = "Send",
                actionEnabled = false,
            )
        assertEquals(
            "${paused.heading} · ${paused.reasonLabel}\nDraft save failed",
            withDraftFailure.statusNotice,
        )
        assertTrue(withDraftFailure.statusNoticeIsError)
        assertTrue(withDraftFailure.hasRecoveryDraft)
        assertEquals(paused, withDraftFailure.pausedControl)

        // Unpaused busy + no answer keeps Thinking dots.
        val activeThinking =
            resolveBubbleEmissionState(
                busy = true,
                answer = null,
                draftFailure = null,
                hasRecoveryDraft = false,
                pausedControl = null,
                appearance = appearance,
                actionLabel = "Send",
                actionEnabled = true,
            )
        assertEquals(HermesBubbleState.Thinking, activeThinking.state)
        assertEquals(null, activeThinking.pausedControl)

        // Cross-Bot and cross-Account/Origin scope matches composer paused bar helper and hides unidentifiable controls (#1740).
        val sameTarget =
            resolveBubblePausedScope(
                guideProfile = "helper",
                guideDisplayName = "Helper",
                currentChatProfile = "helper",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = null,
            )
        assertEquals(null, sameTarget.scopeLabel)
        assertTrue(sameTarget.allowDirectControls)

        val crossAccountWithOrigin =
            resolveBubblePausedScope(
                guideProfile = "helper",
                guideDisplayName = "Helper",
                currentChatProfile = "helper",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-b",
                guideOriginLabel = "This phone",
            )
        assertEquals("Helper · This phone", crossAccountWithOrigin.scopeLabel)
        assertTrue(crossAccountWithOrigin.allowDirectControls)

        val crossAccountWithoutOrigin =
            resolveBubblePausedScope(
                guideProfile = "helper",
                guideDisplayName = "Helper",
                currentChatProfile = "helper",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-b",
                guideOriginLabel = null,
            )
        assertFalse(crossAccountWithoutOrigin.allowDirectControls)

        val crossBotIdentifiable =
            resolveBubblePausedScope(
                guideProfile = "helper",
                guideDisplayName = "Helper",
                currentChatProfile = "other",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = "This phone",
            )
        assertEquals("Helper", crossBotIdentifiable.scopeLabel)
        assertTrue(crossBotIdentifiable.allowDirectControls)

        val crossBotNoDisplayName =
            resolveBubblePausedScope(
                guideProfile = "helper",
                guideDisplayName = "",
                currentChatProfile = "other",
                guideAccountIdentity = "acct-a",
                currentAccountIdentity = "acct-a",
                guideOriginLabel = "This phone",
            )
        assertFalse(crossBotNoDisplayName.allowDirectControls)

        val missingAccountIdentity =
            resolveBubblePausedScope(
                guideProfile = "helper",
                guideDisplayName = "Helper",
                currentChatProfile = "helper",
                guideAccountIdentity = null,
                currentAccountIdentity = null,
                guideOriginLabel = null,
            )
        assertFalse(missingAccountIdentity.allowDirectControls)

        // Tucked bubble untucks once on first takeover pause, respects manual re-tuck, and re-arms after unpause (#1740).
        val pauseOne = paused.copy(actionId = 1L)
        val pauseTwo = paused.copy(actionId = 2L)
        assertTrue(
            shouldUntuckForTakeoverPause(
                tucked = true,
                prevPaused = null,
                nextPaused = pauseOne,
                lastUntuckedActionId = null,
            ),
        )
        assertFalse(
            shouldUntuckForTakeoverPause(
                tucked = true,
                prevPaused = pauseOne,
                nextPaused = pauseOne.copy(reasonLabel = "Manual pause"),
                lastUntuckedActionId = 1L,
            ),
        )
        assertFalse(
            shouldUntuckForTakeoverPause(
                tucked = true,
                prevPaused = pauseOne,
                nextPaused = null,
                lastUntuckedActionId = 1L,
            ),
        )
        assertTrue(
            shouldUntuckForTakeoverPause(
                tucked = true,
                prevPaused = null,
                nextPaused = pauseTwo,
                lastUntuckedActionId = null,
            ),
        )
        assertFalse(
            shouldUntuckForTakeoverPause(
                tucked = false,
                prevPaused = null,
                nextPaused = pauseTwo,
                lastUntuckedActionId = null,
            ),
        )

        // Resume credential requires exact active token + pauseEpoch match.
        val tokenA = Any()
        val tokenB = Any()
        assertTrue(
            matchesGuidePauseTicket(
                currentToken = tokenA,
                currentPaused = true,
                currentPauseEpoch = 7L,
                expectedToken = tokenA,
                expectedPauseEpoch = 7L,
            ),
        )
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = tokenA,
                currentPaused = true,
                currentPauseEpoch = 8L,
                expectedToken = tokenA,
                expectedPauseEpoch = 7L,
            ),
        )
        assertFalse(
            matchesGuidePauseTicket(
                currentToken = tokenB,
                currentPaused = true,
                currentPauseEpoch = 7L,
                expectedToken = tokenA,
                expectedPauseEpoch = 7L,
            ),
        )
    }

    @Test
    fun clarifySkipDisconnectKeepsNeutralPendingVerificationNotice() {
        val awaiting =
            resolveClarifyBubbleNotice(
                awaiting = true,
                awaitingUnverified = false,
                promptFeedback = "已发送，等待确认",
                draftFailure = null,
            )
        assertEquals("已发送，等待确认", awaiting.notice)
        assertFalse(awaiting.isError)

        val disconnected =
            resolveClarifyBubbleNotice(
                awaiting = false,
                awaitingUnverified = true,
                promptFeedback = "已发送，等待确认",
                draftFailure = "Draft save failed",
            )
        assertEquals("提交结果待核实", disconnected.notice)
        assertFalse(disconnected.isError)

        val normalError =
            resolveClarifyBubbleNotice(
                awaiting = false,
                awaitingUnverified = false,
                promptFeedback = "还有问题待提交",
                draftFailure = null,
            )
        assertEquals("还有问题待提交", normalError.notice)
        assertTrue(normalError.isError)
    }

    @Test
    fun pausedControlIsPreservedDuringApprovalAndClarifyEmissions() {
        val appearance = HermesThemePackSpec()
        val pauseToken = Any()
        val paused =
            BubblePhoneControlPaused(
                heading = "Phone control paused · Helper",
                reasonLabel = "Touch detected",
                resumeLabel = "Resume",
                stopLabel = "Stop",
                actionId = 9L,
                allowDirectControls = true,
            )
        val unidentifiablePaused = paused.copy(actionId = 10L, allowDirectControls = false)
        val approval =
            Part.Approval(
                requestId = "req-paused",
                command = "echo hello",
                description = "Echo test",
                choices = listOf("once", "deny"),
            )
        val clarify =
            Part.Clarify(
                requestId = "clr-paused",
                questions = listOf(ClarifyQuestion("q1", "Choose one", listOf("A", "B"), multiSelect = false)),
                batch = false,
            )
        val turn = LiveTurn().apply { parts = listOf(approval) }

        val approvalEmission =
            buildBubbleEmission(
                busy = true,
                answer = null,
                currentAction = ComposerAction.Queue,
                currentTurn = turn,
                prompt = approval,
                sendText = "Queue",
                sendEnabled = true,
                promptFeedback = null,
                awaiting = false,
                awaitingUnverified = false,
                promptBusy = false,
                stopPending = false,
                stopNotice = null,
                contract = NativeChatContract.SessionAuthority,
                canAnswerPrompt = true,
                draftFailure = null,
                hasRecoveryDraft = false,
                locale = HermesLocale.EN,
                appearance = appearance,
                pausedControl = paused,
                pausedToken = pauseToken,
                pausedEpoch = 4L,
                resources = enRes,
            )
        assertEquals(HermesBubbleState.Approval, approvalEmission.presentation.state)
        assertEquals(paused, approvalEmission.presentation.pausedControl)
        assertNotNull(approvalEmission.presentation.directApproval)
        assertTrue(approvalEmission.presentation.directApproval!!.canApproveInline)
        assertEquals("${paused.heading} · ${paused.reasonLabel}", approvalEmission.presentation.statusNotice)
        assertFalse(approvalEmission.presentation.statusNoticeIsError)
        assertEquals(9L, approvalEmission.pausedActionId)
        assertSame(pauseToken, approvalEmission.pausedToken)
        assertEquals(4L, approvalEmission.pausedEpoch)

        val approvalWithFeedback =
            buildBubbleEmission(
                busy = true,
                answer = null,
                currentAction = ComposerAction.Queue,
                currentTurn = turn,
                prompt = approval,
                sendText = "Queue",
                sendEnabled = true,
                promptFeedback = "Retry needed",
                awaiting = false,
                awaitingUnverified = false,
                promptBusy = false,
                stopPending = false,
                stopNotice = null,
                contract = NativeChatContract.SessionAuthority,
                canAnswerPrompt = true,
                draftFailure = null,
                hasRecoveryDraft = false,
                locale = HermesLocale.EN,
                appearance = appearance,
                pausedControl = paused,
                pausedToken = pauseToken,
                pausedEpoch = 4L,
                resources = enRes,
            )
        assertEquals("${paused.heading} · ${paused.reasonLabel}\nRetry needed", approvalWithFeedback.presentation.statusNotice)
        assertTrue(approvalWithFeedback.presentation.statusNoticeIsError)

        val clarifyEmission =
            buildBubbleEmission(
                busy = true,
                answer = null,
                currentAction = ComposerAction.Queue,
                currentTurn = turn,
                prompt = clarify,
                sendText = "Queue",
                sendEnabled = true,
                promptFeedback = "已发送，等待确认",
                awaiting = true,
                awaitingUnverified = false,
                promptBusy = true,
                stopPending = false,
                stopNotice = null,
                contract = NativeChatContract.SessionAuthority,
                canAnswerPrompt = true,
                draftFailure = null,
                hasRecoveryDraft = false,
                locale = HermesLocale.ZH_CN,
                appearance = appearance,
                pausedControl = paused,
                pausedToken = pauseToken,
                pausedEpoch = 4L,
                resources = zhRes,
            )
        assertEquals(HermesBubbleState.Clarify, clarifyEmission.presentation.state)
        assertEquals(paused, clarifyEmission.presentation.pausedControl)
        assertNotNull(clarifyEmission.presentation.directClarify)
        assertEquals("${paused.heading} · ${paused.reasonLabel}\n已发送，等待确认", clarifyEmission.presentation.statusNotice)
        assertFalse(clarifyEmission.presentation.statusNoticeIsError)
        assertEquals(9L, clarifyEmission.pausedActionId)
        assertSame(pauseToken, clarifyEmission.pausedToken)
        assertEquals(4L, clarifyEmission.pausedEpoch)

        val restrictedEmission =
            buildBubbleEmission(
                busy = true,
                answer = null,
                currentAction = ComposerAction.Queue,
                currentTurn = turn,
                prompt = approval,
                sendText = "Queue",
                sendEnabled = true,
                promptFeedback = null,
                awaiting = false,
                awaitingUnverified = false,
                promptBusy = false,
                stopPending = false,
                stopNotice = null,
                contract = NativeChatContract.SessionAuthority,
                canAnswerPrompt = true,
                draftFailure = null,
                hasRecoveryDraft = false,
                locale = HermesLocale.EN,
                appearance = appearance,
                pausedControl = unidentifiablePaused,
                pausedToken = pauseToken,
                pausedEpoch = 4L,
                resources = enRes,
            )
        assertEquals(unidentifiablePaused, restrictedEmission.presentation.pausedControl)
        assertEquals(0L, restrictedEmission.pausedActionId)
        assertNull(restrictedEmission.pausedToken)
        assertEquals(0L, restrictedEmission.pausedEpoch)
    }

    @Test
    fun pausedControlBlocksAutoStandbyWhilePreservingManualTuckAndOneShotUntuck() {
        val appearance = HermesThemePackSpec()
        val paused =
            BubblePhoneControlPaused(
                heading = "Paused",
                reasonLabel = "Manual pause",
                resumeLabel = "Resume",
                stopLabel = "Stop",
                actionId = 5L,
            )
        val nextPaused = paused.copy(actionId = 6L)

        assertFalse(shouldBlockBubbleStandby(BubblePresentation("hello", HermesBubbleState.Reading, appearance)))
        assertFalse(shouldBlockBubbleStandby(BubblePresentation("hi", HermesBubbleState.Streaming, appearance)))
        assertFalse(shouldBlockBubbleStandby(BubblePresentation("", HermesBubbleState.Thinking, appearance)))

        assertTrue(
            shouldBlockBubbleStandby(
                BubblePresentation("hello", HermesBubbleState.Reading, appearance, pausedControl = paused),
            ),
        )
        assertTrue(
            shouldBlockBubbleStandby(
                BubblePresentation("hi", HermesBubbleState.Streaming, appearance, pausedControl = paused),
            ),
        )
        assertTrue(
            shouldBlockBubbleStandby(
                BubblePresentation("", HermesBubbleState.Thinking, appearance, pausedControl = paused),
            ),
        )
        assertTrue(
            shouldBlockBubbleStandby(
                BubblePresentation("confirm", HermesBubbleState.Approval, appearance),
            ),
        )
        assertTrue(
            shouldBlockBubbleStandby(
                BubblePresentation("choose", HermesBubbleState.Clarify, appearance, pausedControl = paused),
            ),
        )

        // Manual tuck after initial untuck on actionId=5 stays tucked even if Approval/Clarify updates keep actionId=5.
        assertTrue(shouldUntuckForTakeoverPause(tucked = true, prevPaused = null, nextPaused = paused, lastUntuckedActionId = null))
        assertFalse(shouldUntuckForTakeoverPause(tucked = true, prevPaused = paused, nextPaused = paused, lastUntuckedActionId = 5L))
        assertFalse(shouldUntuckForTakeoverPause(tucked = true, prevPaused = paused, nextPaused = null, lastUntuckedActionId = 5L))
        assertTrue(shouldUntuckForTakeoverPause(tucked = true, prevPaused = null, nextPaused = nextPaused, lastUntuckedActionId = null))
    }

    @Test
    fun stoppedOrFinishedTurnBlocksPendingConfirmationAndInlinePromptActions() {
        val session = conversation("stopped")
        val approval =
            Part.Approval(
                requestId = "req-stop",
                command = "echo hi",
                description = "Echo",
                choices = listOf("once", "deny"),
            )
        val clarify =
            Part.Clarify(
                requestId = "clr-stop",
                questions = listOf(ClarifyQuestion("q1", "Continue?", listOf("Yes", "No"), multiSelect = false)),
                batch = false,
            )
        val shell = NativeGatewaySocket(1000, profile = "iris")
        try {
            val stream =
                NativeTurnStream(NativeCheckpoint()).apply {
                    connection = NativeGatewayConnection(shell, NativeChatContract.SessionAuthority, true)
                    bind("turn-1", 1)
                }
            val turn =
                LiveTurn().apply {
                    native = stream
                    parts = listOf(approval)
                }
            session.live = turn
            assertTrue(hasActiveBubblePendingConfirmation(session))

            // Stopping the turn blocks pendingConfirmation and inline prompt responses.
            stream.stopping = true
            assertTrue(session.blocksPromptResponses(turn))
            assertFalse(hasActiveBubblePendingConfirmation(session))

            val paused =
                BubblePhoneControlPaused(
                    heading = "Paused",
                    reasonLabel = "Manual pause",
                    resumeLabel = "Resume",
                    stopLabel = "Stop",
                    actionId = 12L,
                )
            val token = Any()
            val stopApprovalEmission =
                buildBubbleEmission(
                    busy = true,
                    answer = null,
                    currentAction = ComposerAction.Queue,
                    currentTurn = turn,
                    prompt = approval,
                    sendText = "Queue",
                    sendEnabled = true,
                    promptFeedback = null,
                    awaiting = false,
                    awaitingUnverified = false,
                    promptBusy = false,
                    stopPending = true,
                    stopNotice = STOP_SENT,
                    contract = NativeChatContract.SessionAuthority,
                    canAnswerPrompt = false,
                    draftFailure = null,
                    hasRecoveryDraft = false,
                    locale = HermesLocale.ZH_CN,
                    appearance = HermesThemePackSpec(),
                    pausedControl = paused,
                    pausedToken = token,
                    pausedEpoch = 3L,
                    resources = zhRes,
                )
            assertFalse(stopApprovalEmission.presentation.directApproval!!.canApproveInline)
            assertFalse(stopApprovalEmission.presentation.directApproval!!.canDenyInline)
            assertEquals(paused, stopApprovalEmission.presentation.pausedControl)
            assertEquals(12L, stopApprovalEmission.pausedActionId)
            assertSame(token, stopApprovalEmission.pausedToken)

            val stopClarifyEmission =
                buildBubbleEmission(
                    busy = true,
                    answer = null,
                    currentAction = ComposerAction.Queue,
                    currentTurn = turn,
                    prompt = clarify,
                    sendText = "Queue",
                    sendEnabled = true,
                    promptFeedback = null,
                    awaiting = false,
                    awaitingUnverified = false,
                    promptBusy = false,
                    stopPending = true,
                    stopNotice = STOP_SENT,
                    contract = NativeChatContract.SessionAuthority,
                    canAnswerPrompt = false,
                    draftFailure = null,
                    hasRecoveryDraft = false,
                    locale = HermesLocale.ZH_CN,
                    appearance = HermesThemePackSpec(),
                    pausedControl = paused,
                    pausedToken = token,
                    pausedEpoch = 3L,
                    resources = zhRes,
                )
            assertNull(stopClarifyEmission.presentation.directClarify)
            assertNull(stopClarifyEmission.clarify)
            assertEquals(paused, stopClarifyEmission.presentation.pausedControl)
            assertEquals(12L, stopClarifyEmission.pausedActionId)

            // Finished turn also blocks pendingConfirmation and drops prompt mode in emissions.
            stream.stopping = false
            turn.finished = true
            assertFalse(hasActiveBubblePendingConfirmation(session))
            val finishedEmission =
                buildBubbleEmission(
                    busy = false,
                    answer = "Done",
                    currentAction = ComposerAction.Send,
                    currentTurn = turn,
                    prompt = approval,
                    sendText = "Send",
                    sendEnabled = true,
                    promptFeedback = null,
                    awaiting = false,
                    awaitingUnverified = false,
                    promptBusy = false,
                    stopPending = false,
                    stopNotice = null,
                    contract = NativeChatContract.SessionAuthority,
                    canAnswerPrompt = true,
                    draftFailure = null,
                    hasRecoveryDraft = false,
                    locale = HermesLocale.ZH_CN,
                    appearance = HermesThemePackSpec(),
                    pausedControl = paused,
                    pausedToken = token,
                    pausedEpoch = 3L,
                    resources = zhRes,
                )
            assertEquals(HermesBubbleState.Reading, finishedEmission.presentation.state)
            assertNull(finishedEmission.presentation.directApproval)
            assertNull(finishedEmission.approval)
            assertEquals(paused, finishedEmission.presentation.pausedControl)
        } finally {
            shell.close()
        }
    }

    @Test
    fun structuredApprovalRedactionDecouplesTargetGatingFromDisplayPlaceholders() {
        val secretOnly =
            redactApprovalCredentialsAndAddressesStructured(
                "https://admin:s3cr3t@?token=topsecret",
                credentialPlaceholder = "[CUSTOM_SECRET_\$1]",
                pathPlaceholder = "[CUSTOM_PATH]",
            )
        assertFalse(secretOnly.hasConcreteContent)
        assertFalse(secretOnly.value.contains("s3cr3t"))
        assertFalse(secretOnly.value.contains("topsecret"))
        assertTrue(secretOnly.value.contains("[CUSTOM_SECRET_\$1]"))

        val withHost =
            redactApprovalCredentialsAndAddressesStructured(
                "curl https://admin:s3cr3t@prod.internal/private/path",
                credentialPlaceholder = "[MASKED]",
                pathPlaceholder = "[HIDDEN_PATH]",
            )
        assertTrue(withHost.hasConcreteContent)
        assertFalse(withHost.value.contains("s3cr3t"))
        assertFalse(withHost.value.contains("/private/path"))
        assertTrue(withHost.value.contains("[MASKED]@prod.internal/[HIDDEN_PATH]"))

        val hostPathOnly =
            sanitizeApprovalHostStructured(
                "/etc/shadow",
                credentialPlaceholder = "[MASK_CRED]",
                hostCredentialPlaceholder = "[MASK_HOST_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        assertFalse(hostPathOnly.hasConcreteContent)
        assertEquals("[MASK_PATH]", hostPathOnly.value)

        val hostHeaderOnly =
            sanitizeApprovalHostStructured(
                "Authorization: Bearer abcdefgh12345678",
                credentialPlaceholder = "[MASK_CRED]",
                hostCredentialPlaceholder = "[MASK_HOST_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        assertFalse(hostHeaderOnly.hasConcreteContent)
        assertEquals("[MASK_HOST_CRED]", hostHeaderOnly.value)

        // Literal PUA characters in attacker input must never collide with internal markers.
        val puaInput =
            redactApprovalCredentialsAndAddressesStructured(
                "\uE000\uE001",
                credentialPlaceholder = "[CUSTOM_CRED]",
                pathPlaceholder = "[CUSTOM_PATH]",
            )
        assertTrue(puaInput.hasConcreteContent)
        assertEquals("\uE000\uE001", puaInput.value)

        val puaWithSecret =
            redactApprovalCredentialsAndAddressesStructured(
                "token=secret123 \uE000",
                credentialPlaceholder = "[CUSTOM_CRED]",
                pathPlaceholder = "[CUSTOM_PATH]",
            )
        assertTrue(puaWithSecret.hasConcreteContent)
        assertFalse(puaWithSecret.value.contains("secret123"))
        assertTrue(puaWithSecret.value.contains("[CUSTOM_CRED]"))

        assertFalse(isConcreteApprovalTarget(REDACTED_LINK_SENTINEL))
    }

    @Test
    fun structuredApprovalRedactionHandlesPuaExhaustionWithoutPrefixLeakOrQuadraticStall() {
        val puaExceptE000 = ('\uE001'..'\uF8FF').joinToString("")
        val withBlockedSuffix0 = "$puaExceptE000\uE000\uE0020\uE003\uE001\uE0020\uE003"

        // (a) Input containing '\uE001'..'\uF8FF' (omitting '\uE000') must not leak raw '\uE001'
        // and must report hasConcreteContent == false when no concrete target remains.
        val redacted =
            redactApprovalCredentialsAndAddressesStructured(
                "https://admin:s3cr3t@/$withBlockedSuffix0?token=$puaExceptE000",
                credentialPlaceholder = "[MASK_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        assertFalse(redacted.hasConcreteContent)
        assertFalse(redacted.value.contains("s3cr3t"))
        assertFalse(redacted.value.contains('\uE000'))
        assertFalse(redacted.value.contains('\uE001'))
        assertFalse(redacted.value.contains('\uE002'))
        assertFalse(redacted.value.contains('\uE003'))
        assertTrue(redacted.value.contains("[MASK_CRED]"))
        assertTrue(redacted.value.contains("[MASK_PATH]"))
        assertFalse(
            hasConcreteApprovalText(
                "\uE000\uE0010",
                extraCredentialTokens = listOf("\uE000"),
                extraPathTokens = listOf("\uE000\uE0010"),
            ),
        )

        // (b) 64 KB PUA-heavy input completes cleanly without O(6400 * N) stalling.
        val pua64k = puaExceptE000.repeat(11).take(65_536)
        val startedNanos = System.nanoTime()
        val heavyHost =
            sanitizeApprovalHostStructured(
                "/etc/$pua64k",
                credentialPlaceholder = "[MASK_CRED]",
                hostCredentialPlaceholder = "[MASK_HOST_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        val heavyCreds =
            redactApprovalCredentialsAndAddressesStructured(
                "https://admin:s3cr3t@/$pua64k?token=$pua64k",
                credentialPlaceholder = "[MASK_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
        assertTrue("Expected linear completion on 64 KB PUA input, took ${elapsedMs}ms", elapsedMs < 2_000L)
        assertFalse(heavyHost.hasConcreteContent)
        assertEquals("[MASK_PATH]", heavyHost.value)
        assertFalse(heavyCreds.hasConcreteContent)
        assertFalse(heavyCreds.value.contains('\uE001'))

        // (c) sanitizeApprovalHostStructured prefix-collision cases report hasConcreteContent == false.
        val hostPathCollision =
            sanitizeApprovalHostStructured(
                "/etc/$puaExceptE000",
                credentialPlaceholder = "[MASK_CRED]",
                hostCredentialPlaceholder = "[MASK_HOST_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        assertFalse(hostPathCollision.hasConcreteContent)
        assertEquals("[MASK_PATH]", hostPathCollision.value)
        assertFalse(hostPathCollision.value.contains('\uE001'))

        val hostUrlCollision =
            sanitizeApprovalHostStructured(
                "https://admin:s3cr3t@/$puaExceptE000",
                credentialPlaceholder = "[MASK_CRED]",
                hostCredentialPlaceholder = "[MASK_HOST_CRED]",
                pathPlaceholder = "[MASK_PATH]",
            )
        assertFalse(hostUrlCollision.hasConcreteContent)
        assertEquals("https://[MASK_CRED]@/[MASK_PATH]", hostUrlCollision.value)
        assertFalse(hostUrlCollision.value.contains('\uE001'))
    }
}
