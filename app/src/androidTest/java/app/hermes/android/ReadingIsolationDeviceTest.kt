package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperAreasState
import app.hermes.android.designsystem.HermesWallpaperKind
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class ReadingIsolationDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun plainRunsKeepNestedStylesAndBothLinkRangesAtTheirOriginalOffsets() {
        val label = "https://reading.invalid/label"
        val bare = "https://reading.invalid/bare"
        val runs =
            listOf(
                AssistantRun("正文👋"),
                AssistantRun("重点", AssistantInlineStyle(strong = true, emphasis = true)),
                AssistantRun("以及"),
                AssistantRun("代码", AssistantInlineStyle(code = true)),
                AssistantRun("删除", AssistantInlineStyle(strikethrough = true)),
                AssistantRun("资料", AssistantInlineStyle(url = label)),
                AssistantRun(" $bare"),
            )
        val message = "正文👋重点以及代码删除资料 $bare"
        val text = assistantAnnotatedText(runs, LightPalette, true) {}
        assertEquals(message, text.text)
        val styles = text.spanStyles.associateBy { message.substring(it.start, it.end) }
        assertTrue("正文👋" !in styles && "以及" !in styles)
        assertEquals(FontWeight.Bold, styles.getValue("重点").item.fontWeight)
        assertEquals(FontStyle.Italic, styles.getValue("重点").item.fontStyle)
        assertEquals(FontFamily.Monospace, styles.getValue("代码").item.fontFamily)
        assertEquals(TextDecoration.LineThrough, styles.getValue("删除").item.textDecoration)
        val links =
            text.getLinkAnnotations(0, text.length).associate {
                message.substring(it.start, it.end) to (it.item as LinkAnnotation.Url).url
            }
        assertEquals(mapOf("资料" to label, bare to bare), links)
        val partial = assistantAnnotatedText(runs, LightPalette, false) {}
        assertEquals(message, partial.text)
        assertTrue(partial.getLinkAnnotations(0, partial.length).isEmpty())
    }

    @Test
    fun runningMarkdownKeepsParagraphsExactAcrossUnseenAppendsAndCorrections() {
        val initial = "普通首段。\n\n### 第二段\n\n中文**重点**。"
        val source = mutableStateOf(initial)
        val shown = mutableStateOf(initial.length)
        val live = mutableStateOf(true)
        ui.setContent {
            HermesTheme {
                AssistantMessageBody(
                    LocalPalette.current,
                    source.value,
                    visibleCharacters = shown.value,
                    animateReveal = live.value,
                    generating = live.value,
                )
            }
        }

        fun label(text: String) = ui.onNodeWithText(text, substring = true, useUnmergedTree = true)
        label("普通首段。").assertIsDisplayed()
        label("中文重点。").assertIsDisplayed()
        ui.runOnIdle { source.value += " `行内代码` 后续内容。" }
        label("行内代码").assertDoesNotExist()
        label("中文重点。").assertIsDisplayed()
        ui.runOnIdle { shown.value = source.value.indexOf(" 后续") }
        label("行内代码").assertIsDisplayed()
        label("后续内容").assertDoesNotExist()
        ui.runOnIdle { source.value += "\n\n新段落👋" }
        label("行内代码").assertIsDisplayed()
        label("新段落").assertDoesNotExist()
        ui.runOnIdle {
            source.value = source.value.replace("普通", "修订").replace("重点", "更新")
            shown.value = source.value.length
        }
        label("普通首段").assertDoesNotExist()
        label("重点").assertDoesNotExist()
        label("修订首段。").assertIsDisplayed()
        label("中文更新。").assertIsDisplayed()
        label("新段落👋").assertIsDisplayed()
        ui.runOnIdle {
            source.value = initial
            shown.value = initial.length
            live.value = false
        }
        label("修订首段").assertDoesNotExist()
        label("新段落").assertDoesNotExist()
        label("中文重点。").assertIsDisplayed()
    }

    @Test
    fun previouslyVisibleMarkdownTracksLateDefinitionsAndLinkReadiness() {
        val plain = "https://reading.invalid/plain"
        val first = "https://reading.invalid/first"
        val other = "https://reading.invalid/other"
        val body = mutableStateOf("[查看说明][target]\n\n$plain\n\n**正文继续**\n\n[target]: $first")
        val shown = mutableStateOf(body.value.indexOf("继续"))
        ui.setContent {
            HermesTheme {
                AssistantMessageBody(LocalPalette.current, body.value, visibleCharacters = shown.value)
            }
        }

        fun links(label: String): List<String> {
            val node = ui.onNodeWithText(label, substring = true, useUnmergedTree = true).fetchSemanticsNode()
            val text = node.config[SemanticsProperties.Text].single()
            return text.getLinkAnnotations(0, text.length).mapNotNull { (it.item as? LinkAnnotation.Url)?.url }
        }

        ui.onNodeWithText("正文", substring = true, useUnmergedTree = true).assertExists()
        ui.onNodeWithText("继续", substring = true, useUnmergedTree = true).assertDoesNotExist()
        assertTrue(links("查看说明").isEmpty())
        assertTrue(links(plain).isEmpty())
        ui.runOnIdle { shown.value = body.value.length }
        assertEquals(listOf(first), links("查看说明"))
        assertEquals(listOf(plain), links(plain))
        ui.runOnIdle { body.value = body.value.replace(first, other) }
        assertEquals(listOf(other), links("查看说明"))
        ui.runOnIdle { body.value += "\n\n下一段" }
        assertTrue(links("查看说明").isEmpty())
        assertTrue(links(plain).isEmpty())
        ui.runOnIdle { shown.value = body.value.length }
        ui.onNodeWithText("下一段", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(listOf(other), links("查看说明"))
    }

    @Test
    fun partialTableHidesUnfinishedRowsAndUpdatesEarlierCells() {
        val body = mutableStateOf("| 名称 | 数量 |\n| --- | --- |\n| 已读 | 1 |\n| 待看 | 2 |")
        val shown = mutableStateOf(body.value.indexOf("待看") + 1)
        ui.setContent {
            HermesTheme {
                AssistantMessageBody(LocalPalette.current, body.value, visibleCharacters = shown.value, allowTableExport = false)
            }
        }
        ui.onNodeWithText("已读", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("待看", useUnmergedTree = true).assertDoesNotExist()
        ui.runOnIdle {
            body.value = body.value.replace("已读", "更改")
            shown.value = body.value.length
        }
        ui.onNodeWithText("更改", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("已读", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("待看", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun typingAndPacedRepliesLeaveHistoryAloneWhileFilesAndPromptAccessStillUpdate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "reading-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(owner, 0)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val chat = state.trackSession("synthetic", "default")
        state.currentKey = chat.key
        val files = ComposerAttachmentStore(context)
        val intake = AttachmentIntake(state, files) { _, _ -> false }
        val api = Api(context, "https://reading.invalid/".toHttpUrl())
        val sprint = SprintWorkspaceController(context, api, owner, state.appScope, { 0 }, { true })
        val wave = Wave2WorkspaceController(context, api, sprint, owner, state.appScope, { 0 }, { true }, { true }, { 1L })
        val target = SessionActionOwner(sprint, chat, "default", 0, prefs, {}) { true }
        val actions =
            NativeComposerActions(
                target,
                TaskAccess(api, state, BotProfileStore(context, owner, api.nativeGateway, null, state::holdUnauthorizedQueues), sprint),
                state,
                NativeUploadOwner(owner, "default"),
                files,
                sprint,
                wave,
                {},
                { false },
                {},
                { HermesFeatures() },
            )
        val queue = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {})
        val history =
            (1L..62L).map { id ->
                val mine = id % 2L == 1L
                ChatMsg(
                    if (mine) "user" else "assistant",
                    listOf(Part.Text("第" + id + "条。保留上文。".repeat(5))),
                    serverId = id,
                    attachmentNames = if (mine) listOf("file-$id.txt") else emptyList(),
                )
            }
        val turn =
            LiveTurn().apply {
                native = NativeTurnStream(NativeCheckpoint("epoch", 1L, "original")).apply { bind("original", 1L) }
                appendText("正在回复")
                snapToEnd()
            }
        chat.noMore = true
        chat.messages = history
        chat.live = turn
        val lookup = mutableListOf<Long>()
        val canPreview = mutableStateOf(true)
        val canRead = mutableStateOf(true)
        val open = mutableStateOf(true)
        val banner = "临时提问 · 不保存到对话"
        val clock = ui.mainClock
        clock.autoAdvance = false

        fun edit(text: String) {
            ui.runOnIdle { chat.composerEditor.setTextAndPlaceCursorAtEnd(text) }
            clock.advanceTimeBy(420)
            ui.runOnIdle {
                assertEquals(text, chat.input)
                assertEquals(text, drafts.read(chat.composerSlot))
                assertTrue("Unchanged files were queried for $text in rows $lookup", lookup.isEmpty())
            }
        }

        try {
            ui.setContent {
                if (open.value) {
                    HermesTheme {
                        val density = LocalDensity.current.density
                        CompositionLocalProvider(LocalDensity provides Density(density, 1.45f)) {
                            Box(Modifier.width(320.dp).height(420.dp)) {
                                ChatScreen(
                                    p = LocalPalette.current,
                                    session = chat,
                                    access =
                                        ChatSessionAccess(
                                            allowHistory = canRead.value,
                                            availableHeight = 420.dp,
                                        ),
                                    history =
                                        ChatHistoryPaging(
                                            loadScope = rememberCoroutineScope(),
                                            loadPage = { _, _ -> null },
                                            onRetryHistory = {},
                                            messageAttachments = { message ->
                                                lookup.add(requireNotNull(message.serverId))
                                                if (canPreview.value) {
                                                    userBubbleAttachmentsFromNames(
                                                        message.attachmentNames.map { "local-$it" },
                                                    )
                                                } else {
                                                    emptyList()
                                                }
                                            },
                                        ),
                                    turns =
                                        ChatTurnActions(
                                            onSend = { error("Draft submitted") },
                                            onStop = { error("Unexpected stop") },
                                            onRetry = {},
                                            onSettled = {},
                                            onTogglePart = { _, _ -> },
                                            onApproval = { _, _, _ -> error("Approval is disconnected") },
                                            onClarify = { _, _, _ -> error("Unexpected answer") },
                                        ),
                                    composer =
                                        ChatComposerSlice(
                                            queue = chat.queue,
                                            queueActions = queue,
                                            attachmentIntake = intake,
                                            onSendDroppedPhoto = { _, _ -> false },
                                            nativeActions = actions,
                                        ),
                                    modifier = Modifier.fillMaxSize(),
                                    liveTasks =
                                        ChatInlineTasksSlice(
                                            toolFullOutputs =
                                                rememberToolFullOutputMap(chat.displayHistory, chat.live, emptyMap()),
                                        ),
                                )
                            }
                        }
                    }
                }
            }
            clock.advanceTimeBy(900)
            ui.onNodeWithText("local-file-61.txt").assertExists()
            ui.runOnIdle {
                assertEquals((1L..62L step 2).toSet(), lookup.toSet())
                lookup.clear()
            }
            edit("首")
            edit("首字和续字")
            edit("")
            ui.runOnIdle {
                turn.appendText("，继续生成👋。")
                chat.composerEditor.setTextAndPlaceCursorAtEnd("保留草稿")
            }
            clock.advanceTimeBy(900)
            ui.onNodeWithText("继续生成", substring = true).assertIsDisplayed()
            ui.runOnIdle {
                assertEquals(0, turn.backlog)
                assertEquals("保留草稿", chat.input)
                assertTrue("Live text re-read files in rows $lookup", lookup.isEmpty())
                turn.appendText("\n下一段", newSegment = true)
            }
            clock.advanceTimeBy(650)
            ui.onNodeWithText("下一段", substring = true).assertIsDisplayed()
            ui.runOnIdle { assertTrue("New segment re-read files in rows $lookup", lookup.isEmpty()) }
            val transcript = ui.onNodeWithTag("chat-transcript")
            repeat(2) {
                transcript.performTouchInput { swipeDown() }
                clock.advanceTimeBy(1400)
            }
            val jump = ui.onNodeWithContentDescription("回到底部").assertIsDisplayed()
            val viewport = transcript.fetchSemanticsNode().boundsInRoot
            // A saved marker can stay unchanged while the screen jumps. Sample the actual text
            // position after each update, including new lines and edits while detached.
            val visible =
                ui
                    .onAllNodesWithText("条。保留上文", substring = true, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .filter { it.boundsInRoot.overlaps(viewport) }
                    .maxBy { it.boundsInRoot.height }
            val label = visible.config[SemanticsProperties.Text].single().text
            val pinned = ui.onNodeWithText(label, useUnmergedTree = true)
            val top =
                pinned
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .positionInRoot.y
            repeat(12) { step ->
                ui.runOnIdle {
                    turn.appendText(if (step % 3 == 0) "\n下一行" else "继续")
                    chat.composerEditor.setTextAndPlaceCursorAtEnd("保留草稿$step")
                }
                clock.advanceTimeBy(64)
                val actual =
                    pinned
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                        .positionInRoot.y
                assertEquals("Visible text shifted on step $step", top, actual, 3f)
            }
            ui.runOnIdle {
                assertTrue(chat.readingPosition != null)
                assertTrue("Scrolling or typing re-read files in rows $lookup", lookup.isEmpty())
            }
            jump.performClick()
            clock.advanceTimeBy(800)
            jump.assertDoesNotExist()
            ui.runOnIdle { assertEquals(null, chat.readingPosition) }
            edit("保留草稿")
            ui.runOnIdle {
                chat.messages = history.dropLast(1) + history.last().copy(parts = listOf(Part.Text("更正的历史回复")))
            }
            clock.advanceTimeBy(400)
            ui.onNodeWithText("更正的历史回复", substring = true).assertExists()
            ui.runOnIdle {
                lookup.clear()
                chat.messages =
                    chat.messages.map {
                        if (it.serverId == 61L) it.copy(attachmentNames = listOf("changed.txt")) else it
                    }
            }
            clock.advanceTimeBy(400)
            ui.onNodeWithText("local-changed.txt").assertExists()
            ui.runOnIdle {
                assertTrue(61L in lookup)
                canPreview.value = false
            }
            clock.advanceTimeBy(400)
            ui.onNodeWithText("local-changed.txt").assertDoesNotExist()
            ui.onNodeWithText("changed.txt").assertExists()
            ui.runOnIdle {
                turn.parts = turn.parts + Part.Approval("approval", "核对文件", "", listOf("once", "deny"))
            }
            clock.advanceTimeBy(400)
            ui.onNodeWithTag("chat-prompt-controls").assertIsDisplayed()
            ui.runOnIdle { turn.resolveApproval("approval", "deny") }
            clock.advanceTimeBy(400)
            ui.onNodeWithTag("chat-prompt-controls").assertDoesNotExist()
            ui.runOnIdle { canRead.value = false }
            clock.advanceTimeBy(400)
            ui.onNodeWithText("changed.txt").assertDoesNotExist()
            ui.onNodeWithText("更正的历史回复", substring = true).assertDoesNotExist()
            ui.runOnIdle {
                assertEquals("保留草稿", chat.input)
                canRead.value = true
            }
            clock.advanceTimeBy(500)
            ui.runOnIdle { lookup.clear() }
            edit("/btw")
            ui.onNodeWithText(banner).assertDoesNotExist()
            edit("/btw ")
            ui.onNodeWithText(banner).assertIsDisplayed()
            edit("/btw 继续写")
            ui.runOnIdle { open.value = false }
            clock.advanceTimeBy(300)
            ui.runOnIdle {
                assertEquals("/btw 继续写", drafts.read(chat.composerSlot))
                open.value = true
            }
            clock.advanceTimeBy(500)
            ui.onNodeWithText(banner).assertIsDisplayed()
            ui.onNodeWithText("取消").performClick()
            clock.advanceTimeBy(400)
            ui.onNodeWithText(banner).assertDoesNotExist()
            ui.runOnIdle {
                assertEquals("继续写", chat.input)
                assertEquals("继续写", drafts.read(chat.composerSlot))
            }
        } finally {
            ui.runOnIdle { open.value = false }
            clock.advanceTimeBy(100)
            clock.autoAdvance = true
            state.dispose()
            context.deleteSharedPreferences(owner)
        }
    }

    private fun prepareSyntheticWallpaper(
        images: WallpaperImages,
        width: Int,
        height: Int,
        color: Int,
    ): PendingWallpaper {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            images.prepare(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun wallpaperEditorPreservesPreviousPhotoAcrossModeSwitchesRevocationAndCancelThenCommitsOnConfirm() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "wall-iso-${UUID.randomUUID()}"
        val root = File(target.cacheDir, prefix).apply { check(mkdirs()) }
        val nonThemeName = "$prefix-account"
        val isolated =
            object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this

                override fun getNoBackupFilesDir(): File = root

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences = target.getSharedPreferences("$prefix-$name", mode)
            }
        try {
            val nonThemePrefs = target.getSharedPreferences(nonThemeName, Context.MODE_PRIVATE)
            assertTrue(nonThemePrefs.edit().putString("private_note", "keep-private").commit())

            val images = isolated.wallpaperImages()
            val photoA = prepareSyntheticWallpaper(images, 96, 60, Color.rgb(30, 88, 156))
            val photoB = prepareSyntheticWallpaper(images, 84, 84, Color.rgb(34, 125, 82))
            assertEquals(photoA.id, images.save(photoA))
            assertNull(images.verified(photoB.id))

            // Saved disk photo A remains decodable even while uncommitted photo B is held in memory.
            val decodedWhilePending = requireNotNull(images.bitmap(photoA.id, photoB))
            try {
                assertEquals(96, decodedWhilePending.width)
                assertEquals(60, decodedWhilePending.height)
            } finally {
                decodedWhilePending.recycle()
            }

            val preferences = HermesThemePreferences.create(isolated)
            val initialSpec =
                HermesThemePackSpec(
                    wallpaperKind = HermesWallpaperKind.Photo,
                    wallpaperSha256 = photoA.id,
                    wallpaperBlur = 2,
                    wallpaperZoomPercent = 140,
                    wallpaperFocusLeftPercent = 30,
                    wallpaperFocusTopPercent = 70,
                )
            assertTrue(preferences.useAppearance(initialSpec))

            var editorOpen by mutableStateOf(true)
            var editorOriginal by mutableStateOf(preferences.config)
            var pickerAction: () -> PendingWallpaper? = { photoB }
            ui.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    HermesAppTheme(preferences) {
                        if (editorOpen) {
                            WallpaperEditor(
                                original = editorOriginal,
                                onDismiss = { editorOpen = false },
                                onApply = { next ->
                                    val saved = preferences.useAppearance(next)
                                    if (saved) editorOpen = false
                                    saved
                                },
                                pickPhoto = { pickerAction() },
                            )
                        }
                    }
                }
            }

            ui.onNodeWithText("更换图片").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("还原").assertIsDisplayed() }.isSuccess
            }
            // Picking B previews in memory without touching active A.jpg or prematurely writing B.jpg.
            assertNotNull(images.verified(photoA.id))
            assertNull(images.verified(photoB.id))
            assertEquals(photoA.id, preferences.config.wallpaperSha256)

            // Switching Photo -> Mist -> Plain -> Photo restores B without opening the picker.
            var unexpectedPickerLaunches = 0
            pickerAction = {
                unexpectedPickerLaunches++
                error("Picker must not launch when restoring remembered photo")
            }
            ui.onNodeWithText("晨雾").performClick()
            ui.onNodeWithText("更换图片").assertDoesNotExist()
            ui.onNodeWithText("纯色").performClick()
            ui.onNodeWithText("显示位置").assertDoesNotExist()
            ui.onNodeWithText("本机图片").performClick()
            ui.onNodeWithText("更换图片").assertIsDisplayed()
            ui.onNodeWithText("模糊").assertExists()
            assertEquals(0, unexpectedPickerLaunches)

            // Permission revocation and corrupt stream errors surface clear recovery hints and keep B.
            pickerAction = { throw SecurityException("URI grant revoked") }
            ui.onNodeWithText("更换图片").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("图片访问权限已撤回，保留了原来的选择").assertIsDisplayed() }.isSuccess
            }
            pickerAction = { throw IllegalArgumentException("Corrupt image") }
            ui.onNodeWithText("更换图片").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("图片无法读取，保留了原来的选择").assertIsDisplayed() }.isSuccess
            }
            ui.onNodeWithText("更换图片").assertIsDisplayed()

            // Cancel leaves active appearance and disk files completely untouched.
            ui.onNodeWithText("取消").performClick()
            ui.runOnIdle {
                assertTrue(!editorOpen)
                assertEquals(initialSpec, preferences.config)
                assertNotNull(images.verified(photoA.id))
                assertNull(images.verified(photoB.id))
            }

            // Re-open, pick B, switch Mist -> Photo, and confirm: writes B.jpg and preserves tuning + non-theme data.
            ui.runOnIdle {
                pickerAction = { photoB }
                editorOriginal = preferences.config
                editorOpen = true
            }
            ui.onNodeWithText("更换图片").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("还原").assertIsDisplayed() }.isSuccess
            }
            ui.onNodeWithText("晨雾").performClick()
            ui.onNodeWithText("本机图片").performClick()
            ui.onNodeWithText("应用").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) { !editorOpen }
            ui.runOnIdle {
                assertEquals(HermesWallpaperKind.Photo, preferences.config.wallpaperKind)
                assertEquals(photoB.id, preferences.config.wallpaperSha256)
                assertEquals(2, preferences.config.wallpaperBlur)
                assertEquals(140, preferences.config.wallpaperZoomPercent)
                assertNotNull(images.verified(photoB.id))
                assertNotNull(images.verified(photoA.id))
                assertEquals("keep-private", nonThemePrefs.getString("private_note", null))
            }
        } finally {
            target.deleteSharedPreferences("$prefix-${HermesThemePreferences.PREFS_NAME}")
            target.deleteSharedPreferences(nonThemeName)
            root.deleteRecursively()
        }
    }

    @Test
    fun missingWallpaperPhotoSurfacesRecoveryInEditorAndRendersIsolatedAreasSafely() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val prefix = "wall-missing-${UUID.randomUUID()}"
        val root = File(target.cacheDir, prefix).apply { check(mkdirs()) }
        val isolated =
            object : ContextWrapper(target) {
                override fun getApplicationContext(): Context = this

                override fun getNoBackupFilesDir(): File = root

                override fun getSharedPreferences(
                    name: String,
                    mode: Int,
                ): SharedPreferences = target.getSharedPreferences("$prefix-$name", mode)
            }
        try {
            val images = isolated.wallpaperImages()
            val missingId = "e".repeat(64)
            val recoveredPhoto = prepareSyntheticWallpaper(images, 72, 72, Color.rgb(120, 74, 32))
            val brokenSpec =
                HermesThemePackSpec(
                    wallpaperKind = HermesWallpaperKind.Photo,
                    wallpaperSha256 = missingId,
                    wallpaperAreas = HermesWallpaperAreasState(chat = true, messages = true, workbench = false, settings = false),
                    wallpaperBlur = 3,
                )
            var applied by mutableStateOf<HermesThemePackSpec?>(null)
            var editorOpen by mutableStateOf(true)
            ui.setContent {
                CompositionLocalProvider(LocalContext provides isolated) {
                    HermesTheme(spec = brokenSpec) {
                        Box(
                            Modifier
                                .width(200.dp)
                                .height(160.dp)
                                .readingWallpaper(HermesWallpaperArea.Chat, style = brokenSpec)
                                .readingWallpaper(HermesWallpaperArea.Workbench, style = brokenSpec),
                        )
                        if (editorOpen) {
                            WallpaperEditor(
                                original = brokenSpec,
                                onDismiss = { editorOpen = false },
                                onApply = { next ->
                                    applied = next
                                    editorOpen = false
                                    true
                                },
                                pickPhoto = { recoveredPhoto },
                            )
                        }
                    }
                }
            }

            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching {
                    ui.onNodeWithText("当前壁纸原图无法读取，可重新选择图片或改用纯色/晨雾").assertIsDisplayed()
                }.isSuccess
            }
            ui.onNodeWithText("重新选择图片").assertIsDisplayed()
            ui.onNodeWithText("应用").assertIsNotEnabled()

            // Switching to built-in Mist enables immediate recovery; tapping Photo launches picker instead of restoring broken digest.
            ui.onNodeWithText("晨雾").performClick()
            ui.onNodeWithText("应用").assertIsEnabled()
            ui.onNodeWithText("本机图片").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) {
                runCatching { ui.onNodeWithText("更换图片").assertIsDisplayed() }.isSuccess
            }
            ui.onNodeWithText("应用").assertIsEnabled().performClick()
            ui.waitUntil(timeoutMillis = 5_000L) { !editorOpen }
            ui.runOnIdle {
                assertEquals(recoveredPhoto.id, applied?.wallpaperSha256)
                assertNotNull(images.verified(recoveredPhoto.id))
            }
        } finally {
            target.deleteSharedPreferences("$prefix-${HermesThemePreferences.PREFS_NAME}")
            root.deleteRecursively()
        }
    }
}
