package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class SessionStatusAndBadgesDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val owner = "status-badges-" + UUID.randomUUID()
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = target.getSharedPreferences(owner, Context.MODE_PRIVATE)
    private val isolated =
        object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences = prefs
        }
    private val inbox = ResultInboxStore.get(isolated, owner)
    private val profiles =
        BotProfileStore(
            BotProfileClient { _, _, _ -> error("No profile calls") },
            loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
        )

    @After
    fun cleanup() {
        ui.runOnIdle {
            profiles.close()
            inbox.deactivate()
        }
        target.deleteSharedPreferences(owner)
    }

    @Test
    fun transcriptDisplayTitleNeverShowsLegacyRecoveryLabels() {
        var status by mutableStateOf<SessionDisplayStatus?>(SessionDisplayStatus.Syncing)
        ui.setContent {
            HermesTheme {
                TranscriptDisplayTitle(
                    title = "测试对话",
                    instance = "local",
                    botLabel = "助手",
                    showIdentity = true,
                    execution = status,
                    compactHeight = false,
                )
            }
        }
        ui.onNodeWithText("待恢复").assertDoesNotExist()
        ui.onNodeWithText("等你处理").assertDoesNotExist()
        ui.onNodeWithTag("chat-execution-state", useUnmergedTree = true).assertDoesNotExist()

        ui.runOnIdle { status = SessionDisplayStatus.Unconfirmed }
        ui.onNodeWithText("送达待核对", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("未发出").assertDoesNotExist()
        ui.onNodeWithText("待恢复").assertDoesNotExist()

        ui.runOnIdle { status = SessionDisplayStatus.Unsent }
        ui.onNodeWithText("未发出", useUnmergedTree = true).assertIsDisplayed()

        ui.runOnIdle { status = SessionDisplayStatus.Thinking }
        ui.onNodeWithText("思考中", useUnmergedTree = true).assertIsDisplayed()

        ui.runOnIdle { status = SessionDisplayStatus.NeedsConfirmation }
        ui.onNodeWithText("待确认", useUnmergedTree = true).assertIsDisplayed()

        ui.runOnIdle { status = SessionDisplayStatus.Failed }
        ui.onNodeWithText("失败", useUnmergedTree = true).assertIsDisplayed()

        ui.runOnIdle { status = SessionDisplayStatus.ReadOnly }
        ui.onNodeWithTag("chat-execution-state", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun composerBannersDistinguishEverySessionWritePolicyReason() {
        val session =
            SessionState("s1").apply {
                botProfile = "alpha"
                sessionId = "conv-1"
            }
        val draft = "保留本机草稿"
        session.input = draft
        var readable by mutableStateOf(true)
        var policy by mutableStateOf<SessionWritePolicy>(SessionWritePolicy.PendingSourceVerification)
        val noopActions =
            ComposerQueueActions(
                enqueue = {},
                steerInput = { _, _ -> },
                resume = {},
                move = { _, _ -> },
                edit = { _, _ -> },
                remove = {},
                toComposer = {},
                steerCard = { _, _ -> },
                dragging = {},
            )
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    session.writePolicy = policy
                    Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions = noopActions,
                            runningInput = RunningInput.Queue,
                            allowSend = false,
                            allowDraft = readable,
                            externalChannelLabel = "Telegram",
                            onSend = {},
                            onStop = {},
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("正在确认会话权限…").assertIsDisplayed()
        ui.onNodeWithText("外部频道 · 只读会话").assertDoesNotExist()

        ui.runOnIdle { policy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived) }
        ui.onNodeWithText("已归档会话 · 只读").assertIsDisplayed()

        ui.runOnIdle { policy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel, "Telegram") }
        ui.onNodeWithText("Telegram · 只读会话").assertIsDisplayed()

        ui.runOnIdle { policy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LegacyUnattachable) }
        ui.onNodeWithText("历史会话不支持续写 · 只读").assertIsDisplayed()

        ui.runOnIdle { policy = SessionWritePolicy.ReadOnly(ReadOnlyReason.LocalArchiveOnly) }
        ui.onNodeWithText("本机归档记录 · 仅查看").assertIsDisplayed()

        ui.runOnIdle { policy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ProfileMissing) }
        ui.onNodeWithText("缺少 Bot 身份 · 仅查看").assertIsDisplayed()
        ui.onNodeWithText(draft).assertExists()
        ui.onNodeWithTag("composer-text").assertDoesNotExist()

        // Reading a restricted session and losing access to the whole conversation are different states.
        ui.runOnIdle { readable = false }
        ui.onNodeWithText("缺少 Bot 身份 · 仅查看").assertDoesNotExist()
        ui.onNodeWithText(draft).assertDoesNotExist()
        ui.onNodeWithTag("composer-surface").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(draft, session.input)
            readable = true
        }
        ui.onNodeWithText("缺少 Bot 身份 · 仅查看").assertIsDisplayed()
        ui.onNodeWithText(draft).assertExists()
        ui.onNodeWithTag("composer-text").assertDoesNotExist()
    }

    @Test
    fun messageListSeparatesSyncingUnsentAndConfirmedFailureActions() {
        val markers = MessageReadState(prefs, owner)
        val organization = SessionOrganization(prefs)
        val actions =
            HomeConversationActions(
                reads = ConversationReads(inbox, markers) { true },
                open = {},
                stop = { _, _ -> },
                settings = {},
                chooseBranch = {},
                onVisible = {},
            )

        fun row(
            id: String,
            title: String,
            preview: String,
            status: MessageStatus,
        ) = MessageFeedRow(
            item =
                SessionSidebarItem(
                    key = "session:alpha:$id",
                    title = title,
                    status = null,
                    selected = false,
                    lastActiveAt = 10L,
                    onSelect = {},
                    sessionIds = setOf(profileSessionKey("alpha", id)),
                    profileName = "alpha",
                    sourceChannel = "gateway",
                ),
            summary = MessageSummary(preview, 10L, 0, status),
            shelf = null,
        )

        val rows =
            listOf(
                row("sync", "核对中会话", "送达待核对", MessageStatus.Syncing),
                row("unsent", "未发会话", "未发出", MessageStatus.Unsent),
                row("fail", "失败会话", "失败", MessageStatus.Failed),
            )
        ui.setContent {
            HermesTheme {
                MessageList(
                    rows = rows,
                    profiles = profiles,
                    organization = organization,
                    markers = markers,
                    callbacks = SidebarMutationCallbacks(),
                    actions = actions,
                    minimal = false,
                    emptyText = null,
                )
            }
        }
        ui.onNodeWithText("送达待核对").assertIsDisplayed()
        ui.onNodeWithText("待恢复").assertDoesNotExist()
        ui.onNodeWithText("重新连接此对话").assertDoesNotExist()

        fun dismissMenu() {
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            val now = SystemClock.uptimeMillis()
            automation.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0), true)
            automation.injectInputEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0), true)
            ui.waitUntil(3_000L) {
                ui.onAllNodesWithTag("context-actions").fetchSemanticsNodes().isEmpty()
            }
        }

        ui.onNodeWithTag("local-session:alpha:sync").performTouchInput { longClick() }
        ui.onNodeWithTag("context-actions").assertIsDisplayed()
        ui.onNodeWithText("标为未读").assertIsDisplayed()
        ui.onNodeWithText("查看错误").assertDoesNotExist()
        ui.onNodeWithText("查看未发消息").assertDoesNotExist()
        dismissMenu()

        ui.onNodeWithTag("local-session:alpha:unsent").performTouchInput { longClick() }
        ui.onNodeWithTag("context-actions").assertIsDisplayed()
        ui.onNodeWithText("标为未读").assertIsDisplayed()
        ui.onNodeWithText("查看未发消息").assertIsDisplayed()
        ui.onNodeWithText("查看错误").assertDoesNotExist()
        dismissMenu()

        ui.onNodeWithTag("local-session:alpha:fail").performTouchInput { longClick() }
        ui.onNodeWithTag("context-actions").assertIsDisplayed()
        ui.onNodeWithText("标为未读").assertIsDisplayed()
        ui.onNodeWithText("查看错误").assertIsDisplayed()
        dismissMenu()
    }
}
