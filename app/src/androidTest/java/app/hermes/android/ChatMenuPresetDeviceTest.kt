package app.hermes.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class ChatMenuPresetDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "test-chat-menu-${UUID.randomUUID()}"
    private val prefs = targetContext.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val organization = SessionOrganization(prefs)
    private val events = mutableListOf<String>()
    private lateinit var inputMode: InputModeManager
    private var expectedMenuFont = TextUnit.Unspecified
    private val session =
        SessionState("chat").apply {
            botProfile = "alpha"
            sessionId = "demo-1"
        }
    private val state = ChatState().also { it.sessions[session.key] = session }
    private var archives by mutableStateOf<Map<String, List<DirectorySession>>>(emptyMap())
    private var locale by mutableStateOf(HermesLocale.ZH_CN)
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
        state.dispose()
        assertTrue(prefs.edit().clear().commit())
        targetContext.deleteSharedPreferences(file)
    }

    @Composable
    private fun MenuTestTheme(
        tallRows: Boolean,
        enlarged: Boolean,
        content: @Composable () -> Unit,
    ) {
        HermesTheme {
            val normal = MaterialTheme.typography.bodyLarge
            val size = if (enlarged) normal.fontSize * 1.45f else normal.fontSize
            SideEffect { expectedMenuFont = size }
            if (enlarged) {
                // Scale the menu text itself. A Popup has its own window density.
                val large = normal.copy(fontSize = size, lineHeight = normal.lineHeight * 1.45f)
                MaterialTheme(typography = MaterialTheme.typography.copy(bodyLarge = large), content = content)
                return@HermesTheme
            }
            if (!tallRows) {
                content()
                return@HermesTheme
            }
            // Make the actual popup scroll, keeping host density, width and dialog styles unchanged.
            val height = LocalWindowInfo.current.containerSize.height
            val menuLabel =
                MaterialTheme.typography.bodyLarge.copy(
                    lineHeight = with(LocalDensity.current) { (height / 8f).toSp() },
                    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
                )
            MaterialTheme(typography = MaterialTheme.typography.copy(bodyLarge = menuLabel), content = content)
        }
    }

    private fun mount(
        tallRows: Boolean = false,
        enlarged: Boolean = false,
        showExternalOptions: Boolean = true,
        callbacks: SidebarMutationCallbacks = mutations,
    ) {
        ui.setContent {
            ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                    val input = LocalInputModeManager.current
                    SideEffect { inputMode = input }
                    MenuTestTheme(tallRows, enlarged) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            ChatOverflowMenu(
                                actions = actions,
                                target = {
                                    row
                                        .takeIf { session.matchesChatMenu(session, 0L) }
                                        ?.withCurrentChatStatus(SessionEditRows(state, archives, emptyList()) { true })
                                },
                                organization = organization,
                                mutations = callbacks,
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
                            if (showExternalOptions) InterfacePresetOptions {}
                        }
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
    fun aDeleteReviewTranslatesTheFullImpactWithoutChangingItsTarget() {
        mount()
        choose(InterfaceMode.Full)
        open()
        tap("删除会话")
        ui.runOnIdle { locale = HermesLocale.EN }
        ui.onNodeWithText("Delete chat?").assertExists()
        ui.onNodeWithText("permanently deletes “演示一”", substring = true).assertExists()
        ui.onNodeWithText("Compressed history and linked child chats", substring = true).assertExists()
        ui.onNodeWithText("no one-tap undo", substring = true).assertExists()
        ui.onNodeWithText("Cancel").performClick()
        ui.onNodeWithContentDescription("More chat actions").performScrollTo().performClick()
        tap("Delete chat")
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithText("حذف المحادثة؟").assertExists()
        ui.onNodeWithText("المحادثات الفرعية المرتبطة", substring = true).assertExists()
        ui.onNodeWithText("演示一", substring = true).assertExists()
        ui.runOnIdle {
            assertTrue(events.isEmpty())
            row = row.copy(title = "演示二")
        }
        ui.onNodeWithText("تغيرت حالة المحادثة").assertExists()
        ui.onNodeWithText("حذف").assertDoesNotExist()
        ui.onNodeWithText("فهمت").performClick()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
    }

    @Test
    fun aRenamePausedOfflineKeepsTheDraftAcrossLocaleChanges() {
        mountOrganizer()
        tap("重命名")
        val field = ui.onNode(hasSetTextAction())
        val draft = "Work 50% · ملف"
        field.performTextReplacement(draft)
        ui.runOnIdle {
            issue = ControlIssue.Offline
            locale = HermesLocale.EN
        }
        ui.onNodeWithText("Connection lost. Reconnect and try again.").assertExists()
        ui.onNodeWithText("Save").assertIsNotEnabled()
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithText("حفظ").assertIsNotEnabled()
        assertEquals(draft, field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.runOnIdle { issue = null }
        ui.onNodeWithText("حفظ").assertIsEnabled()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithText("حفظ").performClick()
        ui.runOnIdle { assertEquals(listOf("rename:$draft"), events) }
    }

    @Test
    fun changingLanguageWhileTheMenuIsOpenKeepsTheTargetAndTheChosenPreset() {
        locale = HermesLocale.EN
        mount(showExternalOptions = false)
        ui.onNodeWithContentDescription("More chat actions").performScrollTo().performClick()
        ui.onNodeWithText("New Chat").assertExists()
        tap("Show all actions")
        ui.runOnIdle { locale = HermesLocale.AR }
        tap("تخطيط القائمة · مبسط")
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        choose(InterfaceMode.Advanced)
        ui.onNodeWithContentDescription("المزيد من إجراءات المحادثة").performScrollTo().performClick()
        tap("تنظيم والمزيد")
        tap("تخطيط القائمة · متقدم")
        ui.runOnIdle { locale = HermesLocale.EN }
        ui.onNodeWithTag("preset-Advanced").assertIsSelected()
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle {
            assertEquals("Advanced", prefs.getString("standard_menu_preset", null))
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun pressSideKeepsPhysicalCoordinatesAndNeverConsumesTheUnderlyingClick() {
        val side = MenuPressSide()
        val received = mutableListOf<Boolean>()
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var tracking by mutableStateOf(true)
        ui.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Box(
                    Modifier
                        .size(180.dp, 72.dp)
                        .testTag("press-row")
                        .trackMenuPress(side, enabled = tracking)
                        .clickable { received += side.onRight },
                )
            }
        }

        fun press(fraction: Float) {
            ui.onNodeWithTag("press-row").performTouchInput { click(center.copy(x = width * fraction)) }
        }

        press(0.8f)
        press(0.2f)
        ui.runOnIdle { direction = LayoutDirection.Rtl }
        press(0.8f)
        ui.runOnIdle { tracking = false }
        press(0.2f)
        ui.runOnIdle { tracking = true }
        press(0.2f)
        ui.runOnIdle { assertEquals(listOf(true, false, true, true, false), received) }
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
    fun expandingWithEnterPreservesFocusAtTheShortcutAndWaitsForAnotherPress() {
        mount(showExternalOptions = false)
        open()
        val reveal = ui.onNodeWithText("展开全部操作").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
        reveal.performSemanticsAction(SemanticsActions.RequestFocus)
        reveal.assertIsFocused().performKeyInput {
            keyDown(Key.Enter)
            keyUp(Key.Enter)
        }
        ui.onNodeWithText("菜单布局").assertDoesNotExist()
        ui.onNodeWithText("相关分支").assertExists()
        val layout = ui.onNodeWithText("菜单布局 · 简洁").assertIsDisplayed().assertIsFocused()
        layout.performKeyInput {
            keyDown(Key.Enter)
            keyUp(Key.Enter)
        }
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithTag("context-actions").assertDoesNotExist()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
    }

    @Test
    fun everyPresetKeepsLayoutAboveOrganizationAndDoubleDisclosureOnlyExpands() {
        mount(tallRows = true, showExternalOptions = false)
        val modes = listOf(InterfaceMode.Simple, InterfaceMode.Advanced, InterfaceMode.Full)
        for ((index, mode) in modes.withIndex()) {
            open()
            val disclosure =
                when (mode) {
                    InterfaceMode.Simple -> "展开全部操作"
                    InterfaceMode.Advanced -> "整理与更多操作"
                    InterfaceMode.Full -> null
                }
            val label = "菜单布局 · " + targetContext.forHermesLocale(HermesLocale.ZH_CN).getString(mode.labelKey)
            val layout = ui.onNodeWithText(label)
            if (disclosure != null) {
                layout.assertDoesNotExist()
                val trigger = ui.onNodeWithText(disclosure).performScrollTo().assertIsDisplayed()
                val click = requireNotNull(trigger.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
                ui.runOnIdle {
                    assertTrue(click())
                    assertTrue(click())
                }
                ui.onNodeWithText(disclosure).assertDoesNotExist()
                layout.assertIsDisplayed()
            }
            val y = layout.fetchSemanticsNode().positionInRoot.y
            for (name in listOf("重命名", "归档会话", "删除会话")) {
                assertTrue(
                    "$label above $name",
                    y <
                        ui
                            .onNodeWithText(name)
                            .fetchSemanticsNode()
                            .positionInRoot.y,
                )
            }
            layout.performScrollTo().performClick()
            ui.onNodeWithTag("preset-" + mode.name).assertIsSelected()
            val next = modes.getOrNull(index + 1)
            if (next != null) choose(next) else ui.onNodeWithText("取消").performClick()
            ui.runOnIdle { assertTrue(events.isEmpty()) }
        }
        open()
        ui.onNodeWithText("菜单布局 · 完整").assertExists()
        ui.onNodeWithText("删除会话").assertExists()
    }

    @Test
    fun eachChatMenuOffersAReadableLayoutChoice() {
        checkMenuLabels(HermesLocale.ZH_CN, enlarged = false)
    }

    @Test
    fun enlargedArabicChatMenuKeepsTheWholeLayoutChoiceInRightToLeftOrder() {
        checkMenuLabels(HermesLocale.AR, enlarged = true)
    }

    private fun checkMenuLabels(
        language: HermesLocale,
        enlarged: Boolean,
    ) {
        locale = language
        mount(showExternalOptions = false, enlarged = enlarged)
        val rtl = language.isRtl

        fun readable(label: String) {
            ui
                .onNodeWithText(label)
                .performScrollTo()
                .assertIsDisplayed()
                .assertHasClickAction()
                .assertIsEnabled()
            val layouts = mutableListOf<TextLayoutResult>()
            val text = ui.onNodeWithText(label, useUnmergedTree = true)
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val layout = layouts.single()
            assertEquals(if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr, layout.layoutInput.layoutDirection)
            assertEquals(expectedMenuFont, layout.layoutInput.style.fontSize)
            assertFalse(label, layout.hasVisualOverflow)
            val node = text.fetchSemanticsNode()
            val visible = node.boundsInRoot
            assertTrue(label, visible.width + 1f >= node.size.width && visible.height + 1f >= node.size.height)
        }

        for (mode in InterfaceMode.entries) {
            val title = if (rtl) "المزيد من إجراءات المحادثة" else "更多会话操作"
            ui.onNodeWithContentDescription(title).performScrollTo().performClick()
            val layout =
                (if (rtl) "تخطيط القائمة · " else "菜单布局 · ") +
                    targetContext.forHermesLocale(language).getString(mode.labelKey)
            val disclosure =
                when (mode) {
                    InterfaceMode.Simple -> if (rtl) "عرض كل الإجراءات" else "展开全部操作"
                    InterfaceMode.Advanced -> if (rtl) "تنظيم والمزيد" else "整理与更多操作"
                    InterfaceMode.Full -> null
                }
            val delete = if (rtl) "حذف المحادثة" else "删除会话"
            if (disclosure != null) {
                ui.onNodeWithText(delete).assertDoesNotExist()
                readable(disclosure)
                captureMenu(language, mode)
                tap(disclosure)
                ui.onNodeWithText(disclosure).assertDoesNotExist()
            } else {
                readable(if (rtl) "المحادثات الأخيرة والأقسام" else "最近对话和栏目")
                readable(delete)
                captureMenu(language, mode)
            }
            readable(layout)
            tap(layout)
            ui.onNodeWithTag("preset-" + mode.name).assertIsSelected()
            when (mode) {
                InterfaceMode.Simple -> choose(InterfaceMode.Advanced)
                InterfaceMode.Advanced -> choose(InterfaceMode.Full)
                InterfaceMode.Full -> ui.onNodeWithText(if (rtl) "إلغاء" else "取消").performClick()
            }
            ui.runOnIdle { assertTrue(events.isEmpty()) }
        }
        ui.runOnIdle { assertEquals("Full", prefs.getString("standard_menu_preset", null)) }
    }

    private fun captureMenu(
        language: HermesLocale,
        mode: InterfaceMode,
    ) {
        if (InstrumentationRegistry.getArguments().getString("capture_shots") != "true") return
        val dir = File(targetContext.getExternalFilesDir(null) ?: targetContext.filesDir, "ui_preview_shots")
        check(dir.isDirectory || dir.mkdirs())
        val file = File(dir, "chat_${language.name}_${mode.name}.png")
        check(!file.exists() || file.delete())
        val image = ui.onNodeWithTag("context-actions").captureToImage().asAndroidBitmap()
        try {
            file.outputStream().buffered().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            assertEquals(image.width, bounds.outWidth)
            assertEquals(image.height, bounds.outHeight)
        } finally {
            image.recycle()
        }
    }

    @Test
    fun layoutChangesInPlaceAndNeverTriggersAConversationAction() {
        assertTrue(prefs.edit().putString("unrelated", "keep").commit())
        mount(showExternalOptions = false)
        val initial = ui.runOnIdle { prefs.all }
        open()
        ui.onNodeWithText("菜单布局 · 简洁").assertDoesNotExist()
        tap("展开全部操作")
        tap("菜单布局 · 简洁")
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("菜单布局").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(initial, prefs.all)
            assertTrue(events.isEmpty())
            split = true
            bubble = true
        }

        fun select(
            current: InterfaceMode,
            next: InterfaceMode,
            expand: String?,
        ) {
            open()
            val label = "菜单布局 · ${targetContext.forHermesLocale(HermesLocale.ZH_CN).getString(current.labelKey)}"
            if (expand != null) {
                ui.onNodeWithText(label).assertDoesNotExist()
                tap(expand)
            }
            tap(label)
            ui.onNodeWithTag("preset-${current.name}").assertIsSelected()
            choose(next)
            ui.onNodeWithText("菜单布局").assertDoesNotExist()
            ui.onNodeWithTag("context-actions").assertDoesNotExist()
            ui.runOnIdle {
                assertEquals("keep", prefs.getString("unrelated", null))
                assertTrue(events.isEmpty())
                assertTrue(split && bubble)
            }
        }

        select(InterfaceMode.Simple, InterfaceMode.Advanced, "展开全部操作")
        select(InterfaceMode.Advanced, InterfaceMode.Full, "整理与更多操作")
        select(InterfaceMode.Full, InterfaceMode.Simple, null)
        open()
        ui.onNodeWithText("展开全部操作").assertExists()
        ui.onNodeWithText("关闭分屏").assertExists()
        ui.onNodeWithText("关闭气泡").assertExists()
        ui.onNodeWithText("删除会话").assertDoesNotExist()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
    }

    @Test
    fun fullMenuPreservesScrollWhileOpenButStartsAtNewChatAfterReopening() {
        mount(tallRows = true)
        choose(InterfaceMode.Full)
        val trigger = ui.onNodeWithContentDescription("更多会话操作")
        trigger.performScrollTo().assertIsDisplayed().performClick()
        val menu = ui.onNode(hasScrollAction() and hasAnyDescendant(hasText("新对话")))

        fun range() = menu.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]

        val initial = range()
        ui.runOnIdle { assertTrue(initial.maxValue() > 0f) }
        ui.onNodeWithText("删除会话").performScrollTo().assertIsDisplayed()
        val scrolled = range()
        val offset = ui.runOnIdle { scrolled.value() }
        assertTrue(offset > 0f)

        // Recompose with the same number of rows while the popup is open.
        ui.runOnIdle { bubble = true }
        ui.onNodeWithText("关闭气泡").assertExists()
        val updated = range()
        ui.runOnIdle { assertEquals(offset, updated.value(), 1f) }
        ui.onNodeWithText("删除会话").assertIsDisplayed().performClick()
        ui.onNodeWithText("取消").assertIsDisplayed().performClick()
        ui.onNodeWithTag("context-actions").assertDoesNotExist()

        // open() scrolls to the first row itself and would hide a stale popup offset.
        trigger.assertIsDisplayed().performClick()
        ui.onNodeWithText("新对话").assertIsDisplayed()
        val reopened = range()
        ui.runOnIdle {
            assertTrue(reopened.maxValue() > 0f)
            assertEquals(0f, reopened.value(), 0f)
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun closingKeepsTheOffsetUntilDetachedAndReopeningDuringExitStartsAtZero() {
        var expanded by mutableStateOf(true)
        var rendered: Boolean? = null
        ui.setContent {
            HermesTheme {
                val show = expanded
                SideEffect { rendered = show }
                ContextActionMenu(show, { expanded = false }) {
                    repeat(60) { index ->
                        ContextActionItem("操作 $index", R.drawable.ic_browser) {}
                    }
                }
            }
        }
        val menu = ui.onNode(hasScrollAction() and hasAnyDescendant(hasText("操作 0")))

        fun position(): Float {
            val range = menu.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            return ui.runOnIdle {
                assertTrue(range.maxValue() > 0f)
                range.value()
            }
        }

        fun changeAndRender(show: Boolean) {
            ui.runOnIdle { expanded = show }
            ui.mainClock.advanceTimeByFrame()
            ui.mainClock.advanceTimeByFrame()
            ui.runOnIdle { assertEquals(show, rendered) }
        }

        for (reopenDuringExit in listOf(true, false)) {
            ui.onNodeWithText("操作 59").performScrollTo().assertIsDisplayed()
            val offset = position()
            assertTrue(offset > 0f)
            ui.mainClock.autoAdvance = false
            try {
                changeAndRender(false)
                // The close has been applied, but the outgoing popup is still attached.
                assertEquals(offset, position(), 1f)
                if (reopenDuringExit) {
                    changeAndRender(true)
                    assertEquals(0f, position(), 0f)
                }
            } finally {
                ui.mainClock.autoAdvance = true
            }
            if (reopenDuringExit) {
                ui.onNodeWithText("操作 0").assertIsDisplayed()
                assertEquals(0f, position(), 0f)
            } else {
                ui.onNodeWithTag("context-actions").assertDoesNotExist()
            }
        }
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
    fun changingTheTipBeforeTheFrameBlocksPinAndAPairOfFreshTapsOnlyWritesOnce() {
        mountOrganizer()
        val old = clickAction("置顶会话")
        ui.runOnIdle {
            row = row.copy(sessionIds = setOf(profileSessionKey("alpha", "demo-2")))
            assertTrue(old())
        }
        acknowledgeChange()
        open()
        val current = clickAction("置顶会话")
        ui.runOnIdle {
            row = row.copy(lastActiveAt = 42L)
            assertTrue(current())
            assertTrue(current())
            assertEquals(listOf("pin:demo-2:true:42"), events)
        }
    }

    @Test
    fun revocationAndRegrantBeforeTheNextFrameCannotTransferAnArchiveTap() {
        mountOrganizer()
        val old = clickAction("归档会话")
        ui.runOnIdle {
            grant++
            assertTrue(old())
        }
        acknowledgeChange()
        open()
        tap("归档会话")
        ui.runOnIdle { assertEquals(listOf("archive:demo-1:true"), events) }
    }

    @Test
    fun anArchivedPreviewRejectsAnOldWriteAndKeepsOnlyReadActions() {
        mountOrganizer()
        val old = clickAction("归档会话")
        ui.runOnIdle {
            row = row.copy(cloudArchived = true)
            session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
            assertTrue(old())
        }
        acknowledgeChange()
        open()
        for (label in listOf("置顶会话", "归档会话", "恢复会话", "重命名", "删除会话")) {
            ui.onNodeWithText(label).assertDoesNotExist()
        }
        tap("查找聊天记录")
        ui.runOnIdle { assertEquals(listOf("Search"), events) }
    }

    @Test
    fun anUnseenRenameConflictKeepsTheDraftUntilAnotherExplicitSave() {
        mountOrganizer()
        tap("重命名")
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("本机新标题")
        val save = clickAction("保存", scroll = false)
        ui.runOnIdle {
            row = row.copy(title = "刚刚同步的标题")
            assertTrue(save())
        }
        ui.onNodeWithText("当前标题已更新为「刚刚同步的标题」。保存会覆盖这个标题。").assertExists()
        assertEquals("本机新标题", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithText("保存").performClick()
        ui.runOnIdle { assertEquals(listOf("rename:本机新标题"), events) }
    }

    @Test
    fun archivePreviewAndAnActiveRunBlockClicksBeforeTheNextComposition() {
        mountOrganizer()
        tap("删除会话")
        val confirm = clickAction("删除", scroll = false)
        val job = kotlinx.coroutines.Job()
        try {
            ui.runOnIdle {
                session.runJob = job
                assertTrue(confirm())
            }
            acknowledgeChange()
        } finally {
            job.cancel()
        }
        open()
        val pin = clickAction("置顶会话")
        ui.runOnIdle {
            val id = profileSessionKey("alpha", "demo-1")
            val entry = DirectorySession(id, setOf(id), row.title, 1L, false, archived = true, source = "gateway")
            archives = mapOf("alpha" to listOf(entry))
            assertTrue(pin())
        }
        acknowledgeChange()
        open()
        ui.onNodeWithText("归档会话").assertDoesNotExist()
        ui.onNodeWithText("删除会话").assertDoesNotExist()
        tap("查找聊天记录")
        ui.runOnIdle { assertEquals(listOf("Search"), events) }
    }

    @Test
    fun offlineRenameKeepsTheDraftButNotAuthorizationToSave() {
        mountOrganizer()
        tap("重命名")
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("暂存")
        ui.runOnIdle { issue = ControlIssue.Offline }
        val offlineReason = targetContext.forHermesLocale(locale).getString(ControlIssue.Offline.reasonRes)
        ui.onNodeWithText(offlineReason).assertExists()
        ui.onNodeWithText("保存").assertIsNotEnabled()
        field.performTextReplacement("断网时继续编辑")
        ui.runOnIdle { issue = null }
        assertEquals("断网时继续编辑", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithText("保存").assertIsEnabled().performClick()
        ui.runOnIdle { assertEquals(listOf("rename:断网时继续编辑"), events) }
    }

    @Test
    fun anAcknowledgedSaveDuringAConnectionPauseClosesTheEditorOnce() {
        val reply = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
        mountOrganizer(reply)
        tap("重命名")
        ui.onNode(hasSetTextAction()).performTextReplacement("已提交")
        ui.onNodeWithText("保存").performClick()
        ui.onNodeWithText("保存中…").assertExists()
        ui.runOnIdle { issue = ControlIssue.Offline }
        val offlineReason = targetContext.forHermesLocale(locale).getString(ControlIssue.Offline.reasonRes)
        ui.onNodeWithText(offlineReason).assertExists()
        ui.runOnIdle { reply.complete(Result.success(Unit)) }
        ui.onNodeWithText("重命名会话").assertDoesNotExist()
        ui.runOnIdle { issue = null }
        ui.onNodeWithText("重命名会话").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf("rename:已提交"), events) }
    }

    @Test
    fun aFailedSaveDuringAConnectionPauseKeepsTheWarningAndDraftOnRecovery() {
        val reply = kotlinx.coroutines.CompletableDeferred<Result<Unit>>()
        mountOrganizer(reply)
        tap("重命名")
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement("仍在编辑")
        ui.onNodeWithText("保存").performClick()
        ui.onNodeWithText("保存中…").assertExists()
        ui.runOnIdle { issue = ControlIssue.Restricted }
        val restrictedReason = targetContext.forHermesLocale(locale).getString(ControlIssue.Restricted.reasonRes)
        ui.onNodeWithText(restrictedReason).assertExists()
        ui.runOnIdle { reply.complete(Result.failure(IllegalStateException())) }
        ui.onNodeWithText("保存").assertIsNotEnabled()
        ui.runOnIdle { issue = null }
        ui.onNodeWithText("请检查会话标题是否已更改").assertExists()
        assertEquals("仍在编辑", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.runOnIdle { assertEquals(listOf("rename:仍在编辑"), events) }
    }

    @Test
    fun losingAccessWhenOfflineStillRetiresThePendingRename() {
        mountOrganizer()
        tap("重命名")
        ui.onNode(hasSetTextAction()).performTextReplacement("暂存")
        ui.runOnIdle { issue = ControlIssue.Restricted }
        ui.onNodeWithText("保存").assertIsNotEnabled()
        ui.runOnIdle {
            grant++
            issue = ControlIssue.Unknown
        }
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.runOnIdle { issue = null }
        ui.onNodeWithText("保存").assertDoesNotExist()
        acknowledgeChange()
    }

    @Test
    fun attachedDeleteConfirmationRechecksTheLiveScopeBeforeRecomposition() {
        row = row.copy(localHistoryKey = profileSessionKey("alpha", "demo-1"))
        mountOrganizer()
        tap("删除会话")
        val confirm = clickAction("删除", scroll = false)
        ui.runOnIdle {
            row = row.copy(sessionIds = row.sessionIds + profileSessionKey("alpha", "new-alias"))
            assertTrue(confirm())
        }
        acknowledgeChange()
        open()
        tap("删除会话")
        ui.onNodeWithText("删除").performClick()
        ui.runOnIdle { assertEquals(listOf("delete:session:alpha:demo-1"), events) }
    }

    private var grant = 1L
    private var issue by mutableStateOf<ControlIssue?>(null)

    private fun mountOrganizer(receipt: kotlinx.coroutines.CompletableDeferred<Result<Unit>>? = null) {
        mount(
            callbacks =
                mutations.copy(
                    shelfIssue = { issue },
                    onRename = { _, title ->
                        events += "rename:$title"
                        receipt?.await() ?: Result.success(Unit)
                    },
                    onCloudPin = { item, value ->
                        val id = requireNotNull(resolveSidebarPhysicalSessionId(item)).second
                        val at = item.lastActiveAt
                        events += "pin:$id:$value:$at"
                    },
                    onCloudArchive = { item, value ->
                        val id = requireNotNull(resolveSidebarPhysicalSessionId(item)).second
                        events += "archive:$id:$value"
                    },
                    retainEdit = { _, _ ->
                        val original = grant
                        val current = { original == grant }
                        current
                    },
                ),
        )
        choose(InterfaceMode.Full)
        open()
    }

    private fun clickAction(
        label: String,
        scroll: Boolean = true,
    ): () -> Boolean {
        val button = ui.onNodeWithText(label)
        if (scroll) button.performScrollTo()
        button.assertIsDisplayed()
        return checkNotNull(button.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
    }

    private fun acknowledgeChange() {
        ui.onNodeWithText("会话状态已变化").assertIsDisplayed()
        ui.onNodeWithText("知道了").performClick()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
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

    @Test
    fun editableForkStillPinsItsOwnRowWhenTheArchivedParentBlocksDeletion() {
        val childId = profileSessionKey("alpha", "demo-1")
        val parentId = profileSessionKey("alpha", "parent")
        val parent = DirectorySession(parentId, setOf(parentId), "Parent", 1L, false, archived = true, source = "gateway")
        val child =
            DirectorySession(
                childId,
                setOf(childId),
                row.title,
                2L,
                false,
                source = "gateway",
                branchedFrom = "parent",
                deletionLineage = setOf(parentId, childId),
            )
        state.directory = SessionDirectory(stored = listOf(child))
        archives = mapOf("alpha" to listOf(parent))
        row = row.copy(directoryEntry = child, isFork = true)
        mountOrganizer()
        ui.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("删除会话").assertDoesNotExist()
        tap("置顶会话")
        ui.runOnIdle { assertEquals(listOf("pin:demo-1:true:1"), events) }
    }

    @Test
    fun aNewDraftInTheDeletionScopeStopsAnAlreadyVisibleConfirmation() {
        val id = profileSessionKey("alpha", "demo-1")
        val prior = profileSessionKey("alpha", "prior")
        val entry =
            DirectorySession(id, setOf(id), row.title, 2L, false, source = "gateway", deletionLineage = setOf(prior, id))
        val other =
            SessionState("old").apply {
                botProfile = "alpha"
                sessionId = "prior"
            }
        state.sessions[other.key] = other
        state.directory = SessionDirectory(stored = listOf(entry))
        row = row.copy(directoryEntry = entry)
        mountOrganizer()
        tap("删除会话")
        val confirm = clickAction("删除", scroll = false)
        ui.runOnIdle {
            other.input = "keep this draft"
            assertTrue(confirm())
        }
        acknowledgeChange()
        open()
        ui.onNodeWithText("重命名").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("删除会话").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals("keep this draft", other.input)
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun chatToolsKeepTheSelectedDetailModeAndRetirePrivateTitlesWhileOpen() {
        val settings = TranscriptDisplaySettings(prefs)
        var readable by mutableStateOf(true)
        val summary = SessionContextSummary(250L, 1000L, 25, estimated = true)
        session.title = "Private plan"
        locale = HermesLocale.EN
        ui.setContent {
            HermesTheme {
                val density =
                    androidx.compose.ui.unit
                        .Density(LocalDensity.current.density, 1.7f)
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                    CompositionLocalProvider(LocalDensity provides density) {
                        SessionToolsSheet(
                            title = session.visiblePrivateTitle(readable, LocalResources.current),
                            settings = settings,
                            actions = if (readable) actions.filter { it.id == ConversationActionId.Delegate } else emptyList(),
                            onDismiss = { events += "dismiss" },
                            parameterState =
                                SessionParameterState(
                                    visible = true,
                                    model = "provider/model-a",
                                    reasoningEffort = "high",
                                    canSwitchReasoning = true,
                                    canToggleFast = true,
                                    serviceTier = "fast",
                                ).takeIf { readable },
                            onOpenModelParameters = { events += "model" },
                            contextSummary = summary.takeIf { readable },
                            onOpenContextUsage = { events += "usage" },
                            contextActions = {},
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("Private plan").assertExists()
        ui.onNodeWithText("Collapse all").assertIsSelected()
        ui.onNodeWithText("Expand all").performScrollTo().performClick()
        ui.onNodeWithText("Expand all").assertIsSelected()
        ui.onNodeWithText("model-a · Reasoning high · Fast").assertExists()
        ui.onNodeWithText("About 25% used · 250 / 1,000").assertExists()
        ui.onNodeWithText("Delegate a task").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithText("توسيع الكل").assertIsSelected()
        ui.onNodeWithText("استهلاك السياق").assertExists()
        ui.onNodeWithText("تفويض مهمة").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { readable = false }
        ui.onNodeWithText("المحادثة غير متاحة حاليا").assertExists()
        ui.onNodeWithText("Private plan").assertDoesNotExist()
        ui.onNodeWithText("تفويض مهمة").assertDoesNotExist()
        ui.onNodeWithText("استهلاك السياق").assertDoesNotExist()
        ui.onNodeWithText("النموذج والاستدلال").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(TranscriptDisplayMode.Expanded, settings.storedMode())
            assertEquals(1, settings.storedRevision())
            assertTrue(events.isEmpty())
        }
    }

    @Test
    fun groupManagementKeepsDistinctLabelsAndStillRequiresTheManagementScreen() {
        val settings = TranscriptDisplaySettings(prefs)
        val managed =
            buildConversationActions(
                transcriptAvailable = false,
                editable = false,
                hasBranches = false,
                canInviteGroup = false,
                canViewGroup = true,
                groupManage = HostedGroupManageCapabilities(canRename = true, canStop = true, canDisband = true),
                onTranscriptTool = { error("Unexpected transcript") },
                onOpenBranches = { error("Unexpected branch") },
                onInviteGroup = { error("Unexpected invite") },
                onViewGroup = { events += "members" },
                onOpenGroupManage = { events += "manage" },
            )
        locale = HermesLocale.EN
        ui.setContent {
            HermesTheme {
                ProvideHermesLocaleLayoutDirection(effectiveLocale = locale) {
                    SessionToolsSheet("Team", settings, managed, { events += "dismiss" }, contextActions = {})
                }
            }
        }
        ui.onNodeWithText("Manage group").assertExists()
        ui.onNodeWithText("Rename group").assertExists()
        ui.onNodeWithText("Stop all work in this group").assertExists()
        ui.onNodeWithText("Disband group").assertExists()
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithText("إدارة المجموعة").assertExists()
        ui.onNodeWithText("إيقاف كل المهام في هذه المجموعة").assertExists()
        ui.onNodeWithText("حل المجموعة").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("dismiss", "manage"), events) }
    }
}
