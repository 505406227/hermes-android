package app.hermes.android

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Only fabricated rows, settings and local images. No public service, account, clipboard or real conversation. */
@RunWith(AndroidJUnit4::class)
class ReaderDeliveryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun firstReactionChangeAndClearAreDistinctFromClosingThePicker() {
        val sent = mutableListOf<String?>()
        var mine by mutableStateOf<String?>(null)
        val row = ChatMsg("assistant", listOf(Part.Text("合成回答")), serverId = 9)
        ui.setContent {
            HermesTheme(darkTheme = false) {
                TranscriptItemActions(
                    row,
                    keep = null,
                    share = null,
                    quote = null,
                    myReaction = mine,
                    onReact = { picked ->
                        mine = picked.takeUnless { it == mine }
                        sent.add(mine)
                    },
                )
            }
        }

        fun choose(label: String) {
            ui.onNodeWithContentDescription("更多消息操作").performClick()
            ui.onNodeWithText(label).performClick()
        }
        choose("添加回应")
        ui.onNodeWithTag("reaction-picker-popup").assertIsDisplayed()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.waitUntil(5_000L) {
            ui.onAllNodes(hasTestTag("reaction-picker-popup")).fetchSemanticsNodes().isEmpty()
        }
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        choose("添加回应")
        ui.onNodeWithContentDescription("回应 👍").performClick()
        choose("更换回应")
        ui.onNodeWithContentDescription("取消回应 👍").assertIsDisplayed()
        ui.onNodeWithContentDescription("回应 👀").performClick()
        choose("更换回应")
        ui.onNodeWithContentDescription("取消回应 👀").performClick()
        ui.runOnIdle { assertEquals(listOf("👍", "👀", null), sent) }
    }

    @Test
    fun expandedFeedWaitsForAnExplicitReadAndSupportsInlineRetry() {
        val stored = Part.Tool("phone", LinkReaderTool, "completed", "", "", 1L, false, serverMessageId = 31L, truncated = true)
        var loads by mutableStateOf(0)
        ui.setContent {
            HermesTheme(darkTheme = true) {
                CompositionLocalProvider(LocalTranscriptDisplay provides TranscriptDisplayChoice(TranscriptDisplayMode.Expanded)) {
                    ToolBlock(
                        LocalPalette.current,
                        stored,
                        truncated = loads < 2,
                        fullOutputText = if (loads == 2) """{"untrusted_text":"本机测试记录"}""" else null,
                        fullOutputError = if (loads == 1) "读取失败，请检查连接或刷新对话。" else null,
                        onLoadFullOutput = { loads++ },
                        onToggle = {},
                    )
                }
            }
        }
        ui.onNodeWithText("读取已保存的正文").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, loads) }
        ui.onNodeWithText("读取已保存的正文").performClick()
        ui.onNodeWithText("读取失败，请检查连接或刷新对话。").assertIsDisplayed()
        ui.onNodeWithText("重新读取").performClick()
        ui.onNodeWithText("本机测试记录").assertIsDisplayed()
        ui.runOnIdle { assertEquals(2, loads) }
    }

    @Test
    fun readingEditorTracksTheActualBlockInBothThemesAndConfirmsReset() {
        val initial = PhonePrompts(firstEnabled = true, mobileReading = true, firstTurn = "自定义")
        var value by mutableStateOf(initial)
        var dark by mutableStateOf(false)
        var contract by mutableStateOf(NativeChatContract.SessionAuthority)
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                HermesTheme(darkTheme = dark) {
                    Box(Modifier.width(320.dp)) {
                        ReadingPresetEditor(value, save = { value = it }, chatContract = contract, onBack = {})
                    }
                }
            }
        }
        ui.onNodeWithTag("reading-preview").performClick()
        ui.onNodeWithTag("reading-preview-body").assertTextEquals(initial.readingTags)
        ui.onNodeWithTag("reading-preview").performScrollTo().performClick()
        ui.onNodeWithText("网页和图表").performScrollTo().performClick()
        ui.onNodeWithTag("reading-edit-Format").performScrollTo().performClick()
        ui.onNodeWithTag("reading-tags").performScrollTo().performTextReplacement("<markdown/>")
        ui.onNodeWithTag("reading-edit-Format").performScrollTo().performClick()
        val changed = initial.toggleReadingPart(ReadingPart.Graphics, false).withReadingPart(ReadingPart.Format, "<markdown/>")
        ui.runOnIdle {
            assertEquals(changed, value)
            dark = true
        }
        ui.onNodeWithTag("reading-preview").performScrollTo().performClick()
        ui.onNodeWithTag("reading-preview-body").assertTextEquals(changed.readingTags)
        ui.onNodeWithTag("reading-reset").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertEquals(changed, value) }
        ui.onNodeWithTag("reading-reset").performClick()
        ui.onNodeWithText("恢复").performClick()
        ui.runOnIdle {
            assertEquals(initial, value)
            contract = NativeChatContract.PlainDesktop
        }
        ui.onNodeWithText(DESKTOP_PHONE_PROMPT_NOTICE).performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("reading-preview").assertDoesNotExist()
    }

    @Test
    fun issuePreviewNeedsAnExplicitRequestAndTheHandsetCanOpenAfterServerFailure() {
        val href = "https://github.com/team/android/pull/3"
        val ref = requireNotNull(parseExternalPreviewUrl("$href#review"))
        val label = "team/android #3"
        var state by mutableStateOf<LinkPreviewState?>(null)
        val requests = mutableListOf<ExternalPreviewRef>()
        val opens = mutableListOf<String>()
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.5f)) {
                HermesTheme(darkTheme = true) {
                    Box(Modifier.width(320.dp)) {
                        ExternalPreviewActions(ref, state, request = {
                            requests.add(it)
                            state = LinkPreviewState.Loading
                        }, openPage = { opens.add(it) })
                    }
                }
            }
        }
        ui.onNodeWithText("用 Hermes 预览 $label").assertIsDisplayed()
        assertTrue(requests.isEmpty() && opens.isEmpty())
        ui.onNodeWithText("用 Hermes 预览 $label").performClick()
        ui.onNodeWithText("正在读取 $label").assertIsNotEnabled()
        ui.runOnIdle { state = LinkPreviewState.Failed("Hermes 无法读取此链接。可在手机上打开。") }
        ui.onNodeWithContentDescription("复制链接 $label").assertIsDisplayed()
        ui.onNodeWithContentDescription("打开网页 $label").performClick()
        assertEquals(listOf(href), opens)
        assertEquals(listOf(ref), requests)
        ui.onNodeWithText("重试预览 $label").performClick()
        assertEquals(listOf(ref, ref), requests)
    }

    @Test
    fun menuPresentsActionsToTouchAndKeyboardWithoutRequiringLongPress() {
        val actions = mutableListOf<String>()
        val row = ChatMsg("assistant", listOf(Part.Text("内容")), serverId = 9)
        ui.setContent {
            HermesTheme(darkTheme = false) {
                TranscriptItemActions(
                    row,
                    keep = { actions.add("保留") },
                    share = { actions.add("分享") },
                    quote = { actions.add("引用") },
                    regenerate = { actions.add("核对重发") },
                    branches = { actions.add("分支") },
                )
            }
        }
        for (item in listOf("引用这条消息", "选择消息分享", "保留到成果", "重新生成回答", "查看会话分支")) {
            ui.onNodeWithContentDescription("更多消息操作").performClick()
            ui.onNodeWithText(item).performClick()
        }
        assertEquals(listOf("引用", "分享", "保留", "核对重发", "分支"), actions)
    }

    @Test
    fun sentPhotoMenuKeepsTheViewedFileAndSharingReturnsToTheOriginalRound() {
        val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val source = File.createTempFile("reader-device-", ".png", folder)
        try {
            val image = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
            source.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            image.recycle()
            val first = UserBubbleAttachment("same", "first.png", true, Uri.fromFile(source))
            val second = first.copy(name = "second.png")
            var kept: UserBubbleAttachment? = null
            var shares = 0
            ui.setContent {
                HermesTheme(darkTheme = false) {
                    UserMessagePhotoGrid(
                        LocalPalette.current,
                        listOf(first, second),
                        onKeep = { kept = it },
                        onShare = { shares++ },
                    )
                }
            }
            ui.onNodeWithContentDescription("已发送图片 2/2，second.png，点按查看大图").performClick()
            ui.onNodeWithTag("sent-photo-pager").assertIsDisplayed()
            ui.onNodeWithContentDescription("图片操作").performClick()
            ui.onNodeWithText("保留到成果").performClick()
            assertEquals(second, kept)
            ui.onNodeWithContentDescription("关闭大图预览").performClick()
            ui.onNodeWithContentDescription("已发送图片 1/2，first.png，点按查看大图").performClick()
            ui.onNodeWithContentDescription("图片操作").performClick()
            ui.onNodeWithText("选择消息分享").performClick()
            ui.onNodeWithTag("sent-photo-pager").assertDoesNotExist()
            assertEquals(1, shares)
        } finally {
            source.delete()
        }
    }

    @Test
    fun unconfirmedRewindOffersReviewOrExplicitDraftOnlyEvenWhenAnOldRecordSaidConfirmed() {
        val chat =
            SessionState("test").apply {
                sessionId = "chat"
                botProfile = "bot"
            }
        val held =
            PendingRewindResend(
                "account",
                "bot",
                "chat",
                3L,
                "request",
                "submission",
                2L,
                4L,
                "保留原稿",
                emptyList(),
                RewindResendPhase.REWIND_CONFIRMED,
            ).toUiRecovery()
        var replacing by mutableStateOf(false)
        var reviewed = 0
        var copied = 0
        ui.setContent {
            HermesTheme {
                PendingRewindRecoveryBanner(
                    held,
                    onRestoreDraft = { error("no submit") },
                    onDismiss = { error("no discard") },
                    onBringBackDraftOnly = { replacing = true },
                    onCheckProgress = { reviewed++ },
                )
                if (replacing) {
                    DraftReplacementDialog(
                        DraftReplacement(chat, held.draftText, held),
                        onDismiss = { replacing = false },
                        onConfirm = {
                            copied++
                            replacing = false
                        },
                    )
                }
            }
        }
        ui.onNodeWithText("继续发送").assertDoesNotExist()
        ui.onNodeWithText("核对结果").performClick()
        assertEquals(1, reviewed)
        ui.onNodeWithText("取回草稿").performClick()
        ui.onNodeWithText("取回原稿？").assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        assertEquals(0, copied)
        ui.onNodeWithText("取回草稿").performClick()
        ui.onNodeWithText("保留原稿").performScrollTo().assertIsDisplayed()
        ui.onNode(hasText("取回草稿") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(1, copied)
    }

    @Test
    fun failedCommitAfterAnInMemoryChangeDoesNotMakeARecoveryRecordDisappear() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = UUID.randomUUID().toString()
        val name = accountPreferenceName("rewind_recovery", UUID.nameUUIDFromBytes(account.encodeToByteArray()))
        val record =
            PendingRewindResend(
                account,
                "bot",
                "chat",
                3L,
                "request",
                "submission",
                2L,
                4L,
                "原稿",
                emptyList(),
                RewindResendPhase.REWIND_UNCONFIRMED,
            )
        val rejectNext = AtomicBoolean(false)
        // Commit to an isolated real preference file, then inject a failure status.
        // This also verifies restoration when the change has already become visible.
        val fault =
            object : ContextWrapper(context) {
                override fun getSharedPreferences(
                    requested: String,
                    mode: Int,
                ): SharedPreferences {
                    check(requested == name)
                    val store = context.getSharedPreferences(requested, mode)
                    return object : SharedPreferences by store {
                        override fun edit(): SharedPreferences.Editor {
                            val editor = store.edit()
                            return object : SharedPreferences.Editor by editor {
                                override fun commit(): Boolean = editor.commit() && !rejectNext.getAndSet(false)
                            }
                        }
                    }
                }
            }
        try {
            val store = SharedPreferencesRewindRecoveryStore(fault)
            val authority = SessionWriteCoordinator(store)
            assertTrue(store.save(record))
            rejectNext.set(true)
            assertTrue(!authority.dismissPendingRecovery(record.key, record.toUiRecovery()))
            assertEquals(record, SharedPreferencesRewindRecoveryStore(context).get(record.key))
            rejectNext.set(true)
            assertTrue(!store.save(record.copy(userVisibleDraft = "新内容")))
            assertEquals(record, SharedPreferencesRewindRecoveryStore(context).get(record.key))
            assertTrue(authority.dismissPendingRecovery(record.key, record.toUiRecovery()))
            assertEquals(null, SharedPreferencesRewindRecoveryStore(context).get(record.key))
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

    @Test
    fun onlyPlacedChatContentVisibleToAnAuthorizedReaderCanReportPresence() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "presence-" + UUID.randomUUID()
        val owner = MessageReadState(context.getSharedPreferences(name, 0), name)
        val state = ChatState()
        val session =
            state.composer.apply {
                botProfile = "bot"
                sessionId = "chat"
                noMore = true
            }
        val intake = AttachmentIntake(state, ComposerAttachmentStore(context)) { _, _ -> false }
        val actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val reported = AtomicBoolean(false)
        var covered by mutableStateOf(false)
        var placed by mutableStateOf(true)
        try {
            ui.setContent {
                HermesTheme {
                    Box(
                        Modifier.layout { measurable, constraints ->
                            val content = measurable.measure(constraints)
                            layout(content.width, content.height) { content.place(0, if (placed) 0 else content.height * 2) }
                        },
                    ) {
                        ChatScreen(
                            p = LocalPalette.current,
                            session = session,
                            access = ChatSessionAccess(),
                            history =
                                ChatHistoryPaging(
                                    loadScope = rememberCoroutineScope(),
                                    loadPage = { _, _ -> null },
                                    onRetryHistory = {},
                                    readState = owner.takeUnless { covered },
                                    onConversationDisplayed = { visible ->
                                        if (visible) {
                                            DisposableEffect(Unit) {
                                                reported.set(true)
                                                onDispose { reported.set(false) }
                                            }
                                        }
                                    },
                                ),
                            turns =
                                ChatTurnActions(
                                    onSend = {},
                                    onStop = {},
                                    onRetry = {},
                                    onSettled = {},
                                    onTogglePart = { _, _ -> },
                                    onApproval = { _, _, _ -> },
                                    onClarify = { _, _, _ -> },
                                ),
                            composer =
                                ChatComposerSlice(
                                    queue = ComposerQueue(),
                                    queueActions = actions,
                                    attachmentIntake = intake,
                                    onSendDroppedPhoto = { _, _ -> false },
                                ),
                        )
                    }
                }
            }
            ui.runOnIdle {
                assertTrue(!reported.get())
                session.messages = listOf(ChatMsg("assistant", listOf(Part.Text("阅读中")), serverId = 8L))
            }
            ui.waitUntil(5_000) { reported.get() }
            ui.runOnIdle { covered = true }
            ui.waitUntil(5_000) { !reported.get() }
            ui.runOnIdle { covered = false }
            ui.waitUntil(5_000) { reported.get() }
            ui.runOnIdle { placed = false }
            ui.waitUntil(5_000) { !reported.get() }
            ui.runOnIdle { placed = true }
            ui.waitUntil(5_000) { reported.get() }
            ui.runOnIdle { session.previewUnavailable = true }
            ui.waitUntil(5_000) { !reported.get() }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }
}
