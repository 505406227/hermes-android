package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class ChatMenuPresetDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "test-chat-menu-${UUID.randomUUID()}"
    private val prefs = targetContext.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val organization = SessionOrganization(prefs)
    private val events = mutableListOf<String>()
    private var split by mutableStateOf(false)
    private var bubble by mutableStateOf(false)
    private var row by mutableStateOf(
        SessionSidebarItem(
            key = "session:alpha:demo-1",
            title = "演示一",
            status = null,
            selected = true,
            lastActiveAt = 1L,
            onSelect = {},
            sessionIds = setOf(profileSessionKey("alpha", "demo-1")),
            profileName = "alpha",
            sourceChannel = "gateway",
        ),
    )
    private val mutations =
        SidebarMutationCallbacks(
            onDelete = {
                events += "delete:${it.key}"
                Result.success(Unit)
            },
            onRename = { _, _ -> error("Unexpected rename") },
            onCloudArchive = { _, _ -> error("Unexpected archive") },
            onCloudPin = { _, _ -> error("Unexpected pin") },
        )
    private val actions =
        buildConversationActions(
            transcriptAvailable = true,
            editable = true,
            hasBranches = true,
            canInviteGroup = false,
            canViewGroup = false,
            onTranscriptTool = { events += it.name },
            onOpenBranches = { events += "branch" },
            onInviteGroup = { error("Unexpected invitation") },
            onViewGroup = { error("Unexpected group") },
            onReference = { events += "reference" },
            onDelegate = { error("Unexpected delegation") },
        )

    @After
    fun cleanup() {
        assertTrue(prefs.edit().clear().commit())
        targetContext.deleteSharedPreferences(file)
    }

    private fun mount() {
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ChatOverflowMenu(
                            actions = actions,
                            target = { row },
                            organization = organization,
                            mutations = mutations,
                            onNewChat = { events += "new" },
                            onDirectory = { events += "directory" },
                            onRecents = { events += "recents" },
                            onBubble = {
                                bubble = !bubble
                                events += "bubble"
                            },
                            bubbleOpen = bubble,
                            splitOpen = split,
                            onToggleSplit = {
                                split = !split
                                events += "split"
                            },
                        ) { remaining, _ ->
                            Text(remaining.joinToString { it.id.name })
                        }
                        InterfacePresetOptions {}
                    }
                }
            }
        }
    }

    private fun choose(mode: InterfaceMode) {
        ui.onNodeWithTag("preset-${mode.name}").performScrollTo().performClick()
    }

    private fun open() {
        ui.onNodeWithContentDescription("更多会话操作").performScrollTo().performClick()
        ui.onNodeWithText("新对话").performScrollTo().assertIsDisplayed()
    }

    private fun tap(label: String) {
        ui
            .onNodeWithText(label)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
    }

    @Test
    fun simpleKeepsSearchShareAndToolsAndResetsExpansionOnNextOpen() {
        mount()
        open()
        ui.onNodeWithText("相关分支").assertDoesNotExist()
        ui.onNodeWithText("删除会话").assertDoesNotExist()
        tap("查找聊天记录")
        open()
        tap("分享")
        open()
        tap("展开全部操作")
        tap("相关分支")
        open()
        ui.onNodeWithText("相关分支").assertDoesNotExist()
        ui.onNodeWithText("展开全部操作").assertExists()
        tap("对话工具")
        ui.onNodeWithText("Delegate").assertExists()
        ui.runOnIdle { assertEquals(listOf("Search", "Share", "branch"), events) }
    }

    @Test
    fun advancedShowsShortcutsAndFullShowsOrganizationWithoutDisclosure() {
        mount()
        choose(InterfaceMode.Advanced)
        open()
        for (label in listOf("相关分支", "分屏查看", "悬浮气泡")) ui.onNodeWithText(label).assertExists()
        ui.onNodeWithText("归档会话").assertDoesNotExist()
        tap("引用会话")
        open()
        tap("整理与更多操作")
        tap("功能目录")
        choose(InterfaceMode.Full)
        open()
        ui.onNodeWithText("展开全部操作").assertDoesNotExist()
        ui.onNodeWithText("整理与更多操作").assertDoesNotExist()
        for (label in listOf("归档会话", "重命名", "置顶会话", "删除会话", "浏览器")) ui.onNodeWithText(label).assertExists()
        tap("最近对话和栏目")
        ui.runOnIdle { assertEquals(listOf("reference", "directory", "recents"), events) }
    }

    @Test
    fun switchingToSimpleKeepsExistingSplitAndBubbleClosableWithoutExpansion() {
        mount()
        choose(InterfaceMode.Advanced)
        open()
        tap("分屏查看")
        open()
        tap("悬浮气泡")
        choose(InterfaceMode.Simple)
        open()
        tap("关闭气泡")
        open()
        ui.onNodeWithText("悬浮气泡").assertDoesNotExist()
        tap("关闭分屏")
        open()
        ui.onNodeWithText("分屏查看").assertDoesNotExist()
        tap("新对话")
        ui.runOnIdle { assertEquals(listOf("split", "bubble", "bubble", "split", "new"), events) }
    }

    @Test
    fun deleteRequiresConfirmationAndAnUnchangedAuthorizedTarget() {
        mount()
        choose(InterfaceMode.Full)
        open()
        tap("删除会话")
        ui.onNodeWithText("删除会话？").assertIsDisplayed()
        ui.onNodeWithText("永久删除「演示一」", substring = true).assertExists()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithText("取消").performClick()
        open()
        tap("删除会话")
        ui.runOnIdle {
            assertTrue(events.isEmpty())
            row =
                row.copy(
                    key = "session:alpha:demo-2",
                    title = "演示二",
                    sessionIds = setOf(profileSessionKey("alpha", "demo-2")),
                )
        }
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.onNodeWithText("删除").assertDoesNotExist()
        ui.onNodeWithText("知道了").performClick()
        ui.runOnIdle { row = row.copy(sourceChannel = "telegram") }
        open()
        ui.onNodeWithText("删除会话").assertDoesNotExist()
        ui.onNodeWithText("重命名").assertDoesNotExist()
        tap("查找聊天记录")
        ui.runOnIdle { row = row.copy(sourceChannel = "gateway") }
        open()
        tap("删除会话")
        ui.runOnIdle { assertEquals(listOf("Search"), events) }
        ui.onNodeWithText("删除").performClick()
        ui.runOnIdle { assertEquals(listOf("Search", "delete:session:alpha:demo-2"), events) }
    }
}
