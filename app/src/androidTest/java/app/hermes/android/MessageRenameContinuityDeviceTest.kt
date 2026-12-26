package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.SocketTimeoutException
import java.util.UUID

/** Real conversation list and roster state. Only directory responses and the final rename are synthetic. */
class MessageRenameContinuityDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val owner = "message-rename-" + UUID.randomUUID()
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
    private val state = ChatState()
    private val tip = profileSessionKey("alpha", "tip")
    private val root = profileSessionKey("alpha", "root")
    private val entry = DirectorySession(root, setOf(root, tip), "原有标题", 1L, false, storedSessionId = tip, source = "gateway")
    private val roster = NativeProfileDirectory("alpha", listOf("alpha", "beta"))
    private var response: NativeProfileDirectory? = roster
    private val profiles =
        BotProfileStore(
            BotProfileClient { _, _, _ -> error("Unexpected profile request") },
            loadDirectory = { response ?: throw SocketTimeoutException("Synthetic roster timeout") },
        )
    private var offline by mutableStateOf(false)
    private val writes = mutableListOf<String>()

    @After
    fun cleanup() {
        ui.runOnIdle {
            profiles.close()
            state.dispose()
            inbox.deactivate()
        }
        target.deleteSharedPreferences(owner)
    }

    private fun mount(): Long {
        runBlocking { profiles.refreshDirectory() }
        val grant = requireNotNull(profiles.avatarGrant("alpha"))
        state.directory = SessionDirectory(stored = listOf(entry))
        val item = sessionSidebarItems(state, {}, {}).single { it.directoryEntry == entry }
        assertEquals("alpha" to "tip", resolveSidebarPhysicalSessionId(item))
        val row = MessageFeedRow(item, MessageSummary("已有消息", 1L, 0, MessageStatus.Idle), null)
        val markers = MessageReadState(prefs, owner)
        val organization = SessionOrganization(prefs)
        val actions =
            HomeConversationActions(
                reads = ConversationReads(inbox, markers) { true },
                open = { error("Unexpected conversation navigation") },
                stop = { _, _ -> error("Unexpected stop") },
                settings = { error("Unexpected settings") },
                chooseBranch = { error("Unexpected branch selection") },
                onVisible = {},
            )
        val resolver = SessionEditRows(state, emptyMap(), emptyList()) { profiles.avatarGrant(it) != null }
        val callbacks =
            SidebarMutationCallbacks(
                currentRow = resolver::current,
                onRename = { shown, title ->
                    val (profile, id) = requireNotNull(resolveSidebarPhysicalSessionId(shown))
                    writes += "$profile/$id:$title"
                    Result.success(Unit)
                },
                retainEdit = { profile, _ ->
                    val original = profiles.avatarGrant(profile)
                    val retained = { original != null && profiles.avatarGrant(profile) == original }
                    retained
                },
                shelfIssue = {
                    when {
                        profiles.avatarGrant("alpha") == null -> ControlIssue.Denied
                        offline -> ControlIssue.Offline
                        !profiles.directoryVerified -> ControlIssue.Unknown
                        else -> null
                    }
                },
            )
        ui.setContent {
            HermesTheme {
                MessageList(
                    rows = listOf(row),
                    profiles = profiles,
                    organization = organization,
                    markers = markers,
                    callbacks = callbacks,
                    actions = actions,
                    minimal = false,
                    emptyText = null,
                )
            }
        }
        openEditor()
        ui.onNode(hasSetTextAction()).performTextReplacement("编辑中的标题")
        ui.onNodeWithText("保存").assertIsEnabled()
        return grant
    }

    private fun openEditor() {
        ui.onNodeWithTag("private-alpha-tip").assertIsDisplayed().performTouchInput { longClick() }
        ui.onNodeWithText("重命名").performScrollTo().performClick()
        assertDraft(entry.title)
    }

    private fun assertDraft(expected: String) {
        val field = ui.onNode(hasSetTextAction()).assertIsEnabled()
        assertEquals(expected, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    private fun timeout(grant: Long) {
        response = null
        val failure = runBlocking { runCatching { profiles.refreshDirectory() }.exceptionOrNull() }
        assertTrue(failure is SocketTimeoutException)
        ui.runOnIdle {
            assertFalse(profiles.directoryVerified)
            assertEquals(grant, profiles.avatarGrant("alpha"))
        }
        ui.onNodeWithText(ControlIssue.Unknown.reason).assertExists()
        ui.onNodeWithText("保存").assertIsNotEnabled()
        assertDraft("编辑中的标题")
    }

    @Test
    fun aTimeoutPreservesTheEditableDraftUntilAnExplicitSaveAfterRecovery() {
        val grant = mount()
        timeout(grant)
        ui.runOnIdle { offline = true }
        ui.onNodeWithText(ControlIssue.Offline.reason).assertExists()
        ui.onNodeWithText("保存").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement("离线继续编辑")
        response = roster
        runBlocking { profiles.refreshDirectory() }
        ui.runOnIdle {
            assertTrue(profiles.directoryVerified)
            assertEquals(grant, profiles.avatarGrant("alpha"))
        }
        ui.onNodeWithText("保存").assertIsNotEnabled()
        ui.runOnIdle { offline = false }
        assertDraft("离线继续编辑")
        ui.onNodeWithText(ControlIssue.Offline.reason).assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithText("保存").assertIsEnabled().performClick()
        ui.onNodeWithText("重命名会话").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf("alpha/tip:离线继续编辑"), writes) }
    }

    @Test
    fun removingAndRestoringTheSameBotCannotReviveAPausedDraftOrItsSaveAction() {
        val grant = mount()
        timeout(grant)
        response = NativeProfileDirectory("beta", listOf("beta"))
        runBlocking { profiles.refreshDirectory() }
        ui.runOnIdle { assertNull(profiles.avatarGrant("alpha")) }
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        response = roster
        runBlocking { profiles.refreshDirectory() }
        ui.runOnIdle { assertTrue(requireNotNull(profiles.avatarGrant("alpha")) != grant) }
        ui.onNode(hasSetTextAction()).assertDoesNotExist()
        ui.onNodeWithText("保存").assertDoesNotExist()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.onNodeWithText("知道了").performClick()

        openEditor()
        ui.onNode(hasSetTextAction()).performTextReplacement("撤销前编辑")
        val secondGrant = requireNotNull(profiles.avatarGrant("alpha"))
        val attachedSave =
            checkNotNull(
                ui
                    .onNodeWithText("保存")
                    .assertIsEnabled()
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        ui.mainClock.autoAdvance = false
        try {
            response = NativeProfileDirectory("beta", listOf("beta"))
            runBlocking { profiles.refreshDirectory() }
            response = roster
            runBlocking { profiles.refreshDirectory() }
            ui.runOnUiThread {
                assertTrue(requireNotNull(profiles.avatarGrant("alpha")) != secondGrant)
                assertTrue(attachedSave())
            }
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        ui.onNodeWithText("知道了").performClick()

        openEditor()
        ui.onNode(hasSetTextAction()).performTextReplacement("重新授权后的标题")
        ui.onNodeWithText("保存").performClick()
        ui.runOnIdle { assertEquals(listOf("alpha/tip:重新授权后的标题"), writes) }
    }
}
