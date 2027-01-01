package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class InputReentryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun pendingQueueClearExpiresOnArchiveOrLossOfDraftAccess() {
        val state = ChatState()
        val session = state.composer
        val allowed = mutableStateOf(true)
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val waiting = ComposerQueue(listOf(QueuedPrompt("hold", "尚未发送")), paused = true)
        try {
            state.logged = true
            session.botProfile = "default"
            session.sessionId = "chat"
            assertTrue(session.saveComposer(waiting))
            ui.setContent {
                HermesTheme {
                    androidx.compose.foundation.layout.Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = actions,
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected submission") },
                            onStop = { error("Unexpected stop") },
                            allowSend = allowed.value,
                            allowDraft = allowed.value,
                            keyboardOwnerCurrent = { allowed.value && !session.directoryViewOnly },
                        )
                    }
                }
            }
            val clear = ui.onNodeWithContentDescription("清空待发消息")
            val confirm = ui.onNodeWithText("确认清空")

            fun openClear(): () -> Boolean {
                clear.assertIsEnabled().performClick()
                confirm.assertIsDisplayed()
                return checkNotNull(confirm.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            }

            val first = openClear()
            ui.runOnIdle { session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) }
            confirm.assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(waiting, session.queue)
                session.writePolicy = SessionWritePolicy.Writable
            }
            confirm.assertDoesNotExist()
            ui.runOnIdle {
                invokeDetachedOrNoOp(first)
                assertEquals(waiting, session.queue)
            }

            val second = openClear()
            ui.runOnIdle {
                allowed.value = false
                assertNotNull(second())
                assertEquals(waiting, session.queue)
            }
            confirm.assertDoesNotExist()
            ui.runOnIdle { allowed.value = true }
            confirm.assertDoesNotExist()

            val previousAccess = openClear()
            ui.runOnIdle {
                val before = session.queue
                session.holdForAccessLoss()
                // The paused queue and the visible owner are unchanged until the next frame.
                assertSame(before, session.queue)
                assertNotNull(previousAccess())
                assertEquals(waiting, session.queue)
            }
            confirm.assertDoesNotExist()
            clear.performClick()
            confirm.performClick()
            ui.runOnIdle { assertTrue(session.queue.entries.isEmpty()) }
        } finally {
            state.dispose()
        }
    }

    @Test fun oneUserBubbleAndOneProcessWhenRunningHistoryReloads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ChatState()
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val session = state.composer
        session.botProfile = "default"
        session.sessionId = "a"
        session.lastCreateKey = "submission"
        val text = "把刚才的结果整理一下"
        val checkpoint = NativeCheckpoint("epoch", 3, "active", maybeAccepted = true, inputAfterRow = 20L)
        val open = mutableStateOf(true)
        val allowed = mutableStateOf(true)

        fun restore() {
            val saved = NativeCheckpoint.decode(checkpoint.encode())
            session.nativePending = saved
            session.pendingText = text
            session.live =
                LiveTurn("new").also { turn ->
                    turn.native =
                        NativeTurnStream(saved).also {
                            it.userMessage = ChatMsg("user", listOf(Part.Text(text)), localSubmissionId = "new")
                        }
                    turn.toolStarted("call-45", "read_file", "正在整理")
                    turn.toolCompleted("call-45", "read_file", 0.8, false, "已完成")
                }
            session.reconcileLiveInput()
        }
        session.noMore = true
        restore()
        val original = requireNotNull(session.live)
        val stream = requireNotNull(original.native)
        stream.bind("active", 4)
        val stops = mutableListOf<LiveTurn>()
        val waiting = QueuedPrompt("waiting", "稍后再问")
        val other = SessionState("other")
        val otherQueue = ComposerQueue(entries = listOf(QueuedPrompt("second", "另一段对话")))
        assertTrue(other.saveComposer(otherQueue))

        fun pauseOffline(turn: LiveTurn) {
            assertSame(original, turn)
            assertNull(stream.connection)
            assertTrue(session.canRequestStop(turn))
            assertTrue(session.holdWaitingForStop(turn))
            assertFalse(session.stillBeforeSubmission(turn))
            val record = requireNotNull(StopRecord.capture(session, turn))
            session.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, record.key())
            stops.add(turn)
        }
        val history =
            HistoryPage(
                listOf(SessionMessage("user", text, serverId = 21L)) +
                    (22L..45L).map { id ->
                        SessionMessage("tool", "已完成", serverId = id, toolName = "read_file", toolCallId = "call-$id")
                    },
                false,
            )
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                if (open.value) {
                    HermesTheme {
                        ChatScreen(
                            p = LocalPalette.current,
                            session = session,
                            access = ChatSessionAccess(allowHistory = allowed.value, allowChat = false),
                            history =
                                ChatHistoryPaging(
                                    loadScope = rememberCoroutineScope(),
                                    loadPage = { _, _ -> null },
                                    onRetryHistory = {},
                                ),
                            turns =
                                ChatTurnActions(
                                    onSend = { error("Unexpected submission") },
                                    onStop = ::pauseOffline,
                                    onRetry = {},
                                    onSettled = {},
                                    onTogglePart = { _, _ -> },
                                    onApproval = { _, _, _ -> },
                                    onClarify = { _, _, _ -> },
                                ),
                            composer =
                                ChatComposerSlice(
                                    queue = session.queue,
                                    queueActions = queueActions,
                                    attachmentIntake = intake,
                                    onSendDroppedPhoto = { _, _ -> false },
                                ),
                        )
                    }
                }
            }
            ui.mainClock.advanceTimeBy(500)
            ui.onAllNodesWithText(text).assertCountEquals(1)
            // An unfinished turn can be attached before even a single history row arrives.
            ui.runOnIdle {
                session.messages = emptyList()
                session.input = "下一条草稿"
                session.historyRetrying = true
            }
            ui.mainClock.advanceTimeBy(500)
            ui.onAllNodesWithText(text).assertCountEquals(1)
            ui.onNodeWithText(text).assertIsDisplayed()
            ui.onNodeWithContentDescription("复制消息").assertIsDisplayed()
            ui.onNodeWithTag("own-message-actions").assertIsDisplayed()
            val stop = ui.onNodeWithTag("stop-current-turn")
            stop.assertIsDisplayed().assertIsEnabled()
            ui.onNodeWithText("恢复的消息").assertDoesNotExist()
            ui.onNodeWithText("正在恢复连接").assertDoesNotExist()
            ui.onNodeWithText("正在加载历史…").assertDoesNotExist()
            ui.runOnIdle { stream.stopping = true }
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsNotEnabled()
            ui.runOnIdle {
                stream.stopping = false
                session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
            }
            ui.mainClock.advanceTimeBy(300)
            stop.assertDoesNotExist()
            ui.onNodeWithText("外部频道 · 只读会话").assertIsDisplayed()
            assertFalse(session.canRequestStop(original))
            ui.runOnIdle {
                session.writePolicy = SessionWritePolicy.Writable
                allowed.value = false
            }
            ui.mainClock.advanceTimeBy(300)
            stop.assertDoesNotExist()
            ui.onNodeWithText("下一条草稿").assertDoesNotExist()
            ui.runOnIdle {
                allowed.value = true
                assertTrue(session.saveComposer(ComposerQueue(entries = listOf(waiting))))
            }
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsEnabled().performClick()
            ui.mainClock.advanceTimeBy(300)
            stop.assertIsNotEnabled()
            ui.runOnIdle {
                assertSame(original, stops.single())
                assertTrue(session.queue.paused)
                assertEquals(listOf(waiting), session.queue.entries)
                assertEquals("下一条草稿", session.input)
                assertEquals(otherQueue, other.queue)
                assertEquals(PendingStopAction.Check, session.stopAction(original))
                val pending = requireNotNull(session.feedback.pendingStop())
                val record = requireNotNull(StopRecord.read(pending.operation))
                assertEquals("active", record.admission)
                assertEquals(4L, record.generation)
                assertFalse(pending.operation.contains("session.interrupt"))
                assertFalse(pending.operation.contains("下一条草稿"))
                session.endStop(original)
                assertTrue(session.saveComposer(ComposerQueue()))
            }
            ui.runOnIdle {
                session.historyRetrying = false
                session.historyError = "暂时无法读取历史消息"
            }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("暂时无法读取历史消息").assertDoesNotExist()
            ui.onNodeWithText("下一条草稿").assertIsDisplayed()
            ui.runOnIdle { allowed.value = false }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText(text).assertDoesNotExist()
            ui.onNodeWithTag("own-message-actions").assertDoesNotExist()
            ui.runOnIdle {
                allowed.value = true
                session.historyError = null
                session.input = ""
                session.applyLatestPage(history)
            }
            ui.mainClock.advanceTimeBy(300)
            ui.onAllNodesWithText(text).assertCountEquals(1)
            ui.onAllNodesWithTag("own-message-actions").assertCountEquals(1)
            repeat(3) { visit ->
                ui.runOnIdle { open.value = false }
                ui.mainClock.advanceTimeBy(300)
                ui.onNodeWithText(text).assertDoesNotExist()
                ui.runOnIdle {
                    session.live = null
                    if (visit == 0) session.applyLatestPage(history)
                    restore()
                    if (visit == 1) session.applyLatestPage(history)
                    open.value = true
                }
                ui.mainClock.advanceTimeBy(300)
                if (visit == 2) ui.runOnIdle { session.applyLatestPage(history) }
                ui.mainClock.advanceTimeBy(300)
                ui.onAllNodesWithText(text).assertCountEquals(1)
                ui.onNodeWithText(text).assertIsDisplayed()
                ui.onNodeWithText("恢复的消息").assertDoesNotExist()
                ui.onAllNodesWithText("执行过程 · 24 步").assertCountEquals(1)
                if (visit == 2) {
                    ui.runOnIdle { session.live!!.toolStarted("call-46", "terminal", "private-command-argument") }
                    ui.mainClock.advanceTimeBy(500)
                    ui.onAllNodesWithText(text).assertCountEquals(1)
                    ui.onNodeWithText("正在执行命令").assertIsDisplayed()
                    ui.onNodeWithText("private-command-argument", substring = true).assertDoesNotExist()
                    ui.onNodeWithText("执行过程 · 25 步").performClick()
                } else {
                    ui.onNodeWithText("执行过程 · 24 步").performClick()
                }
                ui.mainClock.advanceTimeBy(500)
                ui.onAllNodesWithText("读取文件").assertCountEquals(24)
                ui.onNodeWithText("read_file").assertDoesNotExist()
            }
            ui.runOnIdle { assertSame(original, stops.single()) }
        } finally {
            ui.mainClock.autoAdvance = true
            state.dispose()
        }
    }

    @Test fun revokedDraftClosesPhotoViewerAndRegrantRequiresAnotherTap() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ComposerAttachmentStore(context)
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream()
        try {
            bitmap.eraseColor(android.graphics.Color.BLUE)
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes))
        } finally {
            bitmap.recycle()
        }
        val state = ChatState()
        val session = state.composer
        val allowed = mutableStateOf(true)
        val intake = AttachmentIntake(state, store, canEdit = { allowed.value }) { _, _ -> false }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val file = store.importFile("sample.png", "image/png", bytes.size().toLong(), bytes.toByteArray(), "test:preview")
        val draft = "仅在获得访问权限后显示"
        try {
            state.logged = true
            session.botProfile = "default"
            session.sessionId = "chat"
            assertTrue(session.saveComposer(session.queue, draft, listOf(file)))
            ui.setContent {
                HermesTheme {
                    androidx.compose.foundation.layout.Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = actions,
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected submission") },
                            onStop = { error("Unexpected stop") },
                            attachmentIntake = intake,
                            allowSend = allowed.value,
                            allowDraft = allowed.value,
                        )
                    }
                }
            }
            val viewer = ui.onNodeWithTag("attachment-viewer")
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.onNodeWithContentDescription(file.name).performClick()
            viewer.assertIsDisplayed()
            ui.runOnIdle { allowed.value = false }
            viewer.assertDoesNotExist()
            ui.onNodeWithText(draft).assertDoesNotExist()
            ui.onNodeWithTag("draft-attachments").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(draft, session.input)
                assertEquals(listOf(file), session.draftAttachments)
                allowed.value = true
            }
            ui.onNodeWithText(draft).assertIsDisplayed()
            viewer.assertDoesNotExist()
            ui.onNodeWithContentDescription(file.name).performClick()
            viewer.assertIsDisplayed()
            ui.onNodeWithContentDescription("关闭预览").performClick()
            viewer.assertDoesNotExist()
        } finally {
            state.dispose()
            store.discard(file)
        }
    }

    @Test fun archivingSessionClosesScreenshotEditorAndHidesPhotoMutations() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ComposerAttachmentStore(context)
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream()
        try {
            bitmap.eraseColor(android.graphics.Color.GREEN)
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes))
        } finally {
            bitmap.recycle()
        }
        val state = ChatState()
        val session = state.composer
        val intake = AttachmentIntake(state, store, canEdit = { session.writePolicy.canWrite }) { _, _ -> false }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val file = store.importFile("mark.png", "image/png", bytes.size().toLong(), bytes.toByteArray(), "test:mark")
        try {
            state.logged = true
            session.botProfile = "default"
            session.sessionId = "chat-mark"
            session.writePolicy = SessionWritePolicy.Writable
            assertTrue(session.saveComposer(session.queue, "图片草稿", listOf(file)))
            ui.setContent {
                HermesTheme {
                    androidx.compose.foundation.layout.Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = actions,
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected submission") },
                            onStop = { error("Unexpected stop") },
                            attachmentIntake = intake,
                            allowSend = true,
                            allowDraft = true,
                        )
                    }
                }
            }
            ui.onNodeWithContentDescription(file.name).performClick()
            ui.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            ui.onNodeWithText("标注").assertIsDisplayed().performClick()
            ui.onNodeWithText("标注截图").assertIsDisplayed()
            ui.runOnIdle { session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) }
            ui.onNodeWithText("标注截图").assertDoesNotExist()
            ui.onNodeWithText("标注").assertDoesNotExist()
            ui.onNodeWithText("移除").assertDoesNotExist()
            ui.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            ui.onNodeWithContentDescription("关闭预览").performClick()
            ui.onNodeWithTag("attachment-viewer").assertDoesNotExist()
            ui.onNodeWithContentDescription(file.name).performClick()
            ui.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            ui.onNodeWithText("标注").assertDoesNotExist()
            ui.onNodeWithText("移除").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭预览").performClick()
            ui.onNodeWithTag("attachment-viewer").assertDoesNotExist()
            ui.runOnIdle { assertEquals(listOf(file), session.draftAttachments) }
        } finally {
            state.dispose()
            store.discard(file)
        }
    }

    @Test fun draftOnlyNoticeBlocksEditingAndClipboardExpansionEvenWhenWritable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ComposerAttachmentStore(context)
        val state = ChatState()
        val session = state.composer
        val intake = AttachmentIntake(state, store) { target, imported -> target.addDraftAttachments(imported) }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val draft = "不可直接编辑的草稿"
        val body = (1..25).joinToString("\n") { "片段 $it" }
        var created: ComposerAttachment? = null
        try {
            state.logged = true
            session.botProfile = "default"
            session.sessionId = "chat-readonly-notice"
            session.writePolicy = SessionWritePolicy.Writable
            session.input = draft
            ui.setContent {
                HermesTheme {
                    androidx.compose.foundation.layout.Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = actions,
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected submission") },
                            onStop = { error("Unexpected stop") },
                            attachmentIntake = intake,
                            draftOnlyNotice = "请从列表重新选择原会话",
                            allowSend = true,
                            allowDraft = true,
                        )
                    }
                }
            }
            ui.runOnIdle {
                assertTrue(intake.paste(session) { SmartPastePolicy.classifyClipboardEntries(emptyList(), body) })
            }
            ui.waitUntil(8_000L) { session.draftAttachments.size == 1 && !intake.isImporting(session) }
            ui.runOnIdle { created = session.draftAttachments.single() }
            ui.onNodeWithText("本地草稿 · 仅查看复制").assertIsDisplayed()
            ui.onNodeWithTag("composer-text").assertDoesNotExist()
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.onNodeWithText("粘贴的长文").performClick()
            ui.onNodeWithText("关闭").assertIsDisplayed()
            ui.onNodeWithText("展开为正文").assertDoesNotExist()
            ui.onNodeWithText("关闭").performClick()
            ui.runOnIdle { session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) }
            ui.onNodeWithText("粘贴的长文").performClick()
            ui.onNodeWithText("关闭").assertIsDisplayed()
            ui.onNodeWithText("展开为正文").assertDoesNotExist()
            ui.onNodeWithText("关闭").performClick()
            ui.runOnIdle {
                assertEquals(draft, session.input)
                assertEquals(listOf(requireNotNull(created)), session.draftAttachments)
            }
        } finally {
            (created ?: session.draftAttachments.singleOrNull())?.let(store::discard)
            state.dispose()
        }
    }

    @Test fun revokedDraftNoticeDisablesStaleAttachmentAndBannerCallbacks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = ComposerAttachmentStore(context)
        val bitmap = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream()
        try {
            bitmap.eraseColor(android.graphics.Color.RED)
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes))
        } finally {
            bitmap.recycle()
        }
        val state = ChatState()
        val session = state.composer
        val notice = mutableStateOf<String?>("已暂停发送")
        val intake = AttachmentIntake(state, store) { target, imported -> target.addDraftAttachments(imported) }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val photo = store.importFile("stale.png", "image/png", bytes.size().toLong(), bytes.toByteArray(), "test:stale")
        val body = (1..25).joinToString("\n") { "片段 $it" }
        val draft = "保持原样"
        var pasted: ComposerAttachment? = null
        var restored = false
        var retried = false
        var voiceDiscarded = false
        var inserted = false
        val recovery =
            PendingRewindRecovery(
                sessionId = "chat-stale",
                targetMessageId = 1L,
                draftText = "自动回填文本",
                attachmentIds = emptyList(),
                rewoundConfirmed = true,
                reason = "failed",
            )
        try {
            state.logged = true
            session.botProfile = "default"
            session.sessionId = "chat-stale"
            session.writePolicy = SessionWritePolicy.Writable
            assertTrue(session.saveComposer(session.queue, draft, listOf(photo)))
            ui.setContent {
                HermesTheme {
                    androidx.compose.foundation.layout.Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = actions,
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected submission") },
                            onStop = { error("Unexpected stop") },
                            attachmentIntake = intake,
                            draftOnlyNotice = notice.value,
                            allowSend = true,
                            allowDraft = true,
                            pendingRewindRecovery = recovery,
                            onRestorePendingRewind = { restored = true },
                            onDismissPendingRewind = {},
                            voiceState = VoiceDictationState.Failed("录音失败", canRetry = true),
                            onRetryVoiceTranscribe = { retried = true },
                            onDiscardVoiceFailed = { voiceDiscarded = true },
                            onInsertInquiry = { inserted = true },
                        )
                    }
                }
            }
            // H1: draftOnlyNotice blocks rewind auto-return and mutation banners even when allowSend=true and Writable.
            ui.onNodeWithText("修改未发出", substring = true).assertDoesNotExist()
            ui.onNodeWithText("录音失败").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(draft, session.input)
                assertFalse(restored)
                assertFalse(retried)
            }

            // Prepare pasted clipboard-text attachment while writable.
            ui.runOnIdle {
                notice.value = null
                assertTrue(intake.paste(session) { SmartPastePolicy.classifyClipboardEntries(emptyList(), body) })
            }
            ui.waitUntil(8_000L) { session.draftAttachments.size == 2 && !intake.isImporting(session) }
            ui.runOnIdle { pasted = session.draftAttachments.first { it.isClipboardText } }

            // H2a: stale AttachmentTray remove is a no-op same-tick (forkQuarantined / holdForAccessLoss) and post-recomposition (notice).
            val removeNode = ui.onNodeWithContentDescription("移除${photo.name}").assertIsDisplayed()
            val staleRemove = checkNotNull(removeNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                session.forkQuarantined = true
                assertNotNull(staleRemove())
                assertTrue(photo in session.draftAttachments)
                session.forkQuarantined = false
            }
            ui.runOnIdle {
                session.holdForAccessLoss()
                assertNotNull(staleRemove())
                assertTrue(photo in session.draftAttachments)
            }
            ui.runOnIdle { notice.value = "已暂停发送" }
            ui.runOnIdle {
                invokeDetachedOrNoOp(staleRemove)
                assertTrue(photo in session.draftAttachments)
            }
            ui.onNodeWithContentDescription("移除${photo.name}").assertDoesNotExist()

            // H2b: stale DraftDocumentPreview expand is a no-op same-tick (Archived) and post-recomposition (draftOnlyNotice).
            ui.runOnIdle { notice.value = null }
            ui.onNodeWithText("粘贴的长文").performClick()
            ui.waitUntil(5_000L) {
                ui
                    .onAllNodes(
                        androidx.compose.ui.test
                            .hasText("展开为正文") and
                            androidx.compose.ui.test
                                .isEnabled(),
                    ).fetchSemanticsNodes()
                    .isNotEmpty()
            }
            val expandBtn = ui.onNodeWithText("展开为正文").assertIsEnabled()
            val staleExpand = checkNotNull(expandBtn.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
                assertNotNull(staleExpand())
                assertEquals(draft, session.input)
                assertTrue(requireNotNull(pasted) in session.draftAttachments)
                session.writePolicy = SessionWritePolicy.Writable
            }
            ui.runOnIdle { notice.value = "已暂停发送" }
            ui.runOnIdle {
                invokeDetachedOrNoOp(staleExpand)
                assertEquals(draft, session.input)
                assertTrue(requireNotNull(pasted) in session.draftAttachments)
            }
            ui.onNodeWithText("展开为正文").assertDoesNotExist()
            ui.onNodeWithText("关闭").assertDoesNotExist()

            // H2c: stale ComposerPhotoViewer callbacks are no-ops same-tick (forkQuarantined) and post-recomposition (draftOnlyNotice).
            ui.runOnIdle { notice.value = null }
            ui.onNodeWithContentDescription(photo.name).performClick()
            ui.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            val markNode = ui.onNodeWithText("标注").assertIsDisplayed()
            val staleMark = checkNotNull(markNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val viewerRemoveNode = ui.onNodeWithText("移除").assertIsDisplayed()
            val staleViewerRemove = checkNotNull(viewerRemoveNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                session.forkQuarantined = true
                assertNotNull(staleMark())
                assertNotNull(staleViewerRemove())
                assertTrue(photo in session.draftAttachments)
                session.forkQuarantined = false
            }
            ui.onNodeWithText("标注截图").assertDoesNotExist()
            ui.runOnIdle { notice.value = "已暂停发送" }
            ui.runOnIdle {
                invokeDetachedOrNoOp(staleMark)
                invokeDetachedOrNoOp(staleViewerRemove)
                assertTrue(photo in session.draftAttachments)
            }
            ui.onNodeWithText("标注截图").assertDoesNotExist()
            ui.onNodeWithText("标注").assertDoesNotExist()
            ui.onNodeWithText("移除").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭预览").performClick()

            // H2d: stale pendingInquiry callbacks are no-ops on same-tick forkQuarantined without holdForAccessLoss.
            val inquiry =
                ScheduledInquiry(
                    "default",
                    "job-1",
                    "chat-stale",
                    null,
                    java.time.Instant.EPOCH,
                    java.time.Instant.EPOCH,
                    "询问正文",
                )
            ui.runOnIdle {
                notice.value = null
                session.pendingInquiry = inquiry
            }
            val insertNode = ui.onNodeWithText("插入问询").assertIsDisplayed()
            val staleInsert = checkNotNull(insertNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val cancelNode = ui.onNodeWithText("取消").assertIsDisplayed()
            val staleCancel = checkNotNull(cancelNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                session.forkQuarantined = true
                assertNotNull(staleInsert())
                assertNotNull(staleCancel())
                assertEquals(inquiry, session.pendingInquiry)
                assertFalse(inserted)
                session.pendingInquiry = null
                session.forkQuarantined = false
            }

            // H2e: stale VoiceFailedBanner callbacks are no-ops on same-tick forkQuarantined.
            val retryNode = ui.onNodeWithText("重试").assertIsDisplayed()
            val staleRetry = checkNotNull(retryNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            val discardVoiceNode = ui.onNodeWithText("丢弃").assertIsDisplayed()
            val staleDiscardVoice = checkNotNull(discardVoiceNode.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
            ui.runOnIdle {
                session.forkQuarantined = true
                assertNotNull(staleRetry())
                assertNotNull(staleDiscardVoice())
                assertFalse(retried)
                assertFalse(voiceDiscarded)
                session.forkQuarantined = false
            }

            // L7b: previewUnavailable=true while writePolicy=Writable blocks inquiry/composer mutations
            // while keeping in-app read-only preview openable.
            ui.runOnIdle {
                notice.value = null
                session.writePolicy = SessionWritePolicy.Writable
                session.previewUnavailable = true
                session.pendingInquiry = inquiry
            }
            ui.onNodeWithText("插入问询").assertDoesNotExist()
            ui.onNodeWithText("取消").assertDoesNotExist()
            ui.onNodeWithTag("composer-readonly-draft").assertIsDisplayed()
            ui.onNodeWithContentDescription(photo.name).performClick()
            ui.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            ui.onNodeWithText("标注").assertDoesNotExist()
            ui.onNodeWithText("移除").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭预览").performClick()
            ui.onNodeWithText("粘贴的长文").performClick()
            ui.onNodeWithText("关闭").assertIsDisplayed()
            ui.onNodeWithText("展开为正文").assertDoesNotExist()
            ui.onNodeWithText("关闭").performClick()
            ui.runOnIdle { session.pendingInquiry = null }

            // L7: in-app read-only preview remains available after previewUnavailable=true while allowDraft=true.
            ui.runOnIdle {
                notice.value = null
                session.previewUnavailable = true
                session.writePolicy = SessionWritePolicy.PendingSourceVerification
            }
            ui.onNodeWithContentDescription(photo.name).performClick()
            ui.onNodeWithTag("attachment-viewer").assertIsDisplayed()
            ui.onNodeWithText("标注").assertDoesNotExist()
            ui.onNodeWithText("移除").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭预览").performClick()
            ui.onNodeWithText("粘贴的长文").performClick()
            ui.onNodeWithText("关闭").assertIsDisplayed()
            ui.onNodeWithText("展开为正文").assertDoesNotExist()
            ui.onNodeWithText("关闭").performClick()
        } finally {
            pasted?.let(store::discard)
            store.discard(photo)
            state.dispose()
        }
    }

    @Test fun mixedForkDraftStaysReadableWithoutPendingVerificationStrip() {
        val draft = "待复制的本地草稿"
        val queuedText = "排队中的草稿"
        withMixedDraft(draft) { session, blocked, _ ->
            ui.runOnIdle {
                check(session.saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("q1", queuedText)), paused = true)))
            }
            ui.mainClock.advanceTimeBy(300)
            val blockedMessage = requireNotNull(blocked.value)
            ui.onNodeWithText(blockedMessage).assertIsDisplayed()
            ui.onNodeWithText("本地草稿 · 仅查看复制").assertIsDisplayed()
            ui.onNodeWithTag("composer-readonly-draft").assertIsDisplayed()
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.onNodeWithTag("composer-readonly-queue").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(queuedText).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("正在确认会话权限…").assertDoesNotExist()
            ui.onNodeWithText("不应显示的交叉历史").assertDoesNotExist()
            ui.onNodeWithTag("stop-current-turn").assertDoesNotExist()

            ui.runOnIdle { session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("本地草稿 · 仅查看复制").assertIsDisplayed()
            ui.onNodeWithTag("composer-readonly-draft").assertIsDisplayed()
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.onNodeWithText("已归档会话 · 只读").assertDoesNotExist()

            ui.runOnIdle { blocked.value = null }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("已归档会话 · 只读").assertIsDisplayed()
            ui.onNodeWithTag("composer-readonly-draft").assertIsDisplayed()
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.onNodeWithTag("stop-current-turn").assertDoesNotExist()

            ui.runOnIdle { session.writePolicy = SessionWritePolicy.PendingSourceVerification }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("正在确认会话权限…").assertIsDisplayed()
            ui.onNodeWithTag("composer-readonly-draft").assertIsDisplayed()
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.onNodeWithTag("stop-current-turn").assertDoesNotExist()
        }
    }

    @Test fun queuedDraftAndAttachmentFollowLocalEditAccessInsteadOfSendAvailability() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ChatState()
        val session = state.composer
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val waiting = ComposerQueue(listOf(QueuedPrompt("later", "草稿队列内容")), paused = true)
        val file = ComposerAttachment("synthetic", "example.txt", "text/plain", 12L)
        val online = mutableStateOf(true)
        val allowed = mutableStateOf(true)
        try {
            session.botProfile = "default"
            session.sessionId = "chat"
            assertTrue(session.saveComposer(waiting, "本地输入", listOf(file)))
            session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            ui.setContent {
                HermesTheme {
                    androidx.compose.foundation.layout.Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = actions,
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected submission") },
                            onStop = { error("Unexpected stop") },
                            attachmentIntake = intake,
                            allowSend = online.value && allowed.value,
                            allowDraft = allowed.value,
                        )
                    }
                }
            }
            val editableQueue = ui.onNodeWithTag("unified-queue-panel")
            val lockedQueue = ui.onNodeWithTag("composer-readonly-queue")
            val tray = ui.onNodeWithTag("draft-attachments")
            val remove = ui.onNodeWithContentDescription("移除example.txt")
            editableQueue.assertDoesNotExist()
            lockedQueue.performScrollTo().assertIsDisplayed()
            ui.onAllNodesWithText("草稿队列内容").assertCountEquals(1)
            tray.assertExists()
            remove.assertDoesNotExist()
            ui.runOnIdle {
                online.value = false
                session.writePolicy = SessionWritePolicy.Writable
            }
            lockedQueue.assertDoesNotExist()
            editableQueue.assertExists()
            ui.onNodeWithTag("queue-inline-resume").assertDoesNotExist()
            tray.assertExists()
            remove.assertExists()
            ui.runOnIdle { allowed.value = false }
            editableQueue.assertDoesNotExist()
            lockedQueue.assertDoesNotExist()
            tray.assertDoesNotExist()
            remove.assertDoesNotExist()
            ui.onNodeWithText("草稿队列内容").assertDoesNotExist()
            ui.onNodeWithText("本地输入").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals(waiting, session.queue)
                assertEquals(listOf(file), session.draftAttachments)
                assertEquals("本地输入", session.input)
            }
        } finally {
            state.dispose()
        }
    }

    @Test fun longReadOnlyDraftScrollsToTheEndAndDisappearsOnRevocation() {
        val draft = (1..80).joinToString("\n") { "第 $it 行，保留在手机上" }
        withMixedDraft(draft, Modifier.size(320.dp, 300.dp)) { session, blocked, allowed ->
            ui.onNodeWithText("不应显示的交叉历史").assertDoesNotExist()
            val card = ui.onNodeWithTag("composer-surface").assertIsDisplayed()
            val range = card.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            val max = range.maxValue()
            assertTrue(max > 0f && max.isFinite())
            assertEquals(0f, range.value(), 1f)
            card.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, max)) }
            ui.mainClock.advanceTimeBy(2_000)
            assertEquals(max, range.value(), 1f)
            val layouts = mutableListOf<TextLayoutResult>()
            ui
                .onNodeWithTag("composer-readonly-draft")
                .assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            assertFalse(layout.hasVisualOverflow)
            assertEquals(draft.length, layout.getLineEnd(layout.lineCount - 1))
            // Reverification must retain the reading position in the same authorized draft.
            ui.runOnIdle {
                blocked.value = null
                session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            }
            ui.mainClock.advanceTimeBy(300)
            assertTrue(card.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
            ui.onNodeWithText(draft).assertIsDisplayed()
            ui.runOnIdle { session.writePolicy = SessionWritePolicy.PendingSourceVerification }
            ui.mainClock.advanceTimeBy(300)
            assertTrue(card.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value() > 0f)
            ui.onNodeWithText("不应显示的交叉历史").assertDoesNotExist()
            ui.runOnIdle { allowed.value = false }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("composer-readonly-draft").assertDoesNotExist()
            ui.onNodeWithText(draft).assertDoesNotExist()
            ui.onNodeWithText("不应显示的交叉历史").assertDoesNotExist()
            ui.onAllNodesWithText(REVOKED_BOT_HISTORY_ERROR)[0].assertExists()
            ui.runOnIdle { assertEquals(draft, session.input) }
        }
    }

    private fun invokeDetachedOrNoOp(action: () -> Boolean) {
        try {
            assertNotNull(action())
        } catch (detached: IllegalStateException) {
            assertTrue(
                "Unexpected IllegalStateException: ${detached.message}",
                detached.message.orEmpty().contains("not currently attached"),
            )
        }
    }

    private fun withMixedDraft(
        draft: String,
        bounds: Modifier = Modifier,
        verify: (SessionState, MutableState<String?>, MutableState<Boolean>) -> Unit,
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = ChatState()
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val queueActions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val session = state.composer
        val blockedMessage = "这份草稿关联了两个会话。请从列表重新选择原会话。"
        val blocked = mutableStateOf<String?>(blockedMessage)
        val allowed = mutableStateOf(true)
        session.botProfile = "default"
        session.sessionId = "fork-parent"
        session.storedSessionId = "fork-child"
        session.writePolicy = SessionWritePolicy.PendingSourceVerification
        session.input = draft
        session.messages = listOf(ChatMsg("assistant", listOf(Part.Text("不应显示的交叉历史"))))
        ui.mainClock.autoAdvance = false
        try {
            ui.setContent {
                HermesTheme {
                    Box(bounds, propagateMinConstraints = true) {
                        ChatScreen(
                            p = LocalPalette.current,
                            session = session,
                            access =
                                ChatSessionAccess(
                                    allowHistory = false,
                                    historyBlockedMessage = blocked.value.takeIf { allowed.value },
                                    allowDraft = allowed.value,
                                    allowChat = true,
                                ),
                            history =
                                ChatHistoryPaging(
                                    loadScope = rememberCoroutineScope(),
                                    loadPage = { _, _ -> null },
                                    onRetryHistory = {},
                                ),
                            turns =
                                ChatTurnActions(
                                    onSend = { error("Unexpected submission") },
                                    onStop = {},
                                    onRetry = {},
                                    onSettled = {},
                                    onTogglePart = { _, _ -> },
                                    onApproval = { _, _, _ -> },
                                    onClarify = { _, _, _ -> },
                                ),
                            composer =
                                ChatComposerSlice(
                                    queue = session.queue,
                                    queueActions = queueActions,
                                    attachmentIntake = intake,
                                    onSendDroppedPhoto = { _, _ -> false },
                                ),
                        )
                    }
                }
            }
            ui.mainClock.advanceTimeBy(300)
            verify(session, blocked, allowed)
        } finally {
            ui.mainClock.autoAdvance = true
            state.dispose()
        }
    }
}
