package app.hermes.android

import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import kotlin.math.abs

/**
 * Android 14 (API 34+) Compose instrumented performance & reading-position regression suite for R15:
 * - Renders a 64-message rich history (fenced code blocks, Markdown tables, LaTeX math, and a
 *   1,200+ char single rich paragraph) at 1.45x font scale inside a narrow 320dp viewport.
 * - Measures initial composition/layout time and per-token streaming append frame settle times.
 * - Verifies zero reading-position drift when scrolled up into history during live streaming.
 */
@RunWith(AndroidJUnit4::class)
class R15StreamingPerformanceDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun buildRichHistory(count: Int = 64): List<ChatMsg> {
        val longSingleParagraph =
            (1..24).joinToString(" ") { idx ->
                "第${idx}节说明 **核心性能路径$idx** 与 `incremental_cache_$idx` 还有 _低开销增量渲染_ 以及中文长段叙述。"
            }
        return (1L..count.toLong()).map { id ->
            val mine = id % 2L == 1L
            val body =
                if (mine) {
                    "R15锚点-$id：请分析第 $id 轮富文本与流式渲染表现，保留上文阅读位置。"
                } else {
                    when ((id / 2L).toInt() % 4) {
                        0 ->
                            buildString {
                                append("R15锚点-$id：代码与内联分析。\n\n")
                                append("```kotlin\n")
                                append("fun step$id(items: List<Int>): Int = items.sumOf { it * 2 }\n")
                                append("```\n\n")
                                append("代码块后说明，保持稳定高度。")
                            }
                        1 ->
                            buildString {
                                append("R15锚点-$id：阶段指标汇总表。\n\n")
                                append("| 阶段 | 耗时 | 状态 |\n")
                                append("| --- | ---: | --- |\n")
                                append("| 首屏渲染 | ${80 + id}ms | 正常 |\n")
                                append("| 流式追加 | ${6 + (id % 5)}ms | 正常 |\n")
                            }
                        2 ->
                            buildString {
                                append("R15锚点-$id：公式与引用验证。\n\n")
                                append("能量关系 \$E = mc^2\$，增量成本满足 \$O(\\Delta n)\$。\n\n")
                                append("> 引用块：长历史会话在 1.45x 字体缩放下不应产生跳动。")
                            }
                        else ->
                            buildString {
                                append("R15锚点-$id：超长单段富文本验证。\n\n")
                                append(longSingleParagraph)
                            }
                    }
                }
            ChatMsg(
                role = if (mine) "user" else "assistant",
                parts = listOf(Part.Text(body)),
                serverId = id,
            )
        }
    }

    @Test
    fun richSixtyFourMessageHistoryInitialCompositionAndStreamingAppendStayWithinBudgetAndZeroDrift() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = "r15-perf-" + UUID.randomUUID()
        val prefs = context.getSharedPreferences(owner, 0)
        val drafts = ComposerDraftStore(prefs)
        val state = ChatState(drafts).apply { logged = true }
        val chat = state.trackSession("synthetic-r15", "default")
        state.currentKey = chat.key
        val files = ComposerAttachmentStore(context)
        val intake = AttachmentIntake(state, files) { _, _ -> false }
        val api = Api(context, "https://r15.invalid/".toHttpUrl())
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
        val history = buildRichHistory(64)
        val turn =
            LiveTurn().apply {
                native = NativeTurnStream(NativeCheckpoint("epoch-r15", 1L, "r15-live")).apply { bind("r15-live", 1L) }
                appendText("开始流式输出：")
                snapToEnd()
            }
        chat.noMore = true
        chat.messages = history
        chat.live = turn

        val open = mutableStateOf(true)
        val clock = ui.mainClock
        clock.autoAdvance = false

        try {
            val initialStartNs = System.nanoTime()
            ui.setContent {
                if (open.value) {
                    HermesTheme {
                        val density = LocalDensity.current.density
                        CompositionLocalProvider(LocalDensity provides Density(density, 1.45f)) {
                            Box(Modifier.width(320.dp).height(440.dp)) {
                                ChatScreen(
                                    p = LocalPalette.current,
                                    session = chat,
                                    access = ChatSessionAccess(allowHistory = true, availableHeight = 440.dp),
                                    history =
                                        ChatHistoryPaging(
                                            loadScope = rememberCoroutineScope(),
                                            loadPage = { _, _ -> null },
                                            onRetryHistory = {},
                                        ),
                                    turns =
                                        ChatTurnActions(
                                            onSend = { error("Unexpected submit") },
                                            onStop = { error("Unexpected stop") },
                                            onRetry = {},
                                            onSettled = {},
                                            onTogglePart = { _, _ -> },
                                            onApproval = { _, _, _ -> error("Unexpected approval") },
                                            onClarify = { _, _, _ -> error("Unexpected clarify") },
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
            ui.waitForIdle()
            val initialCompositionMs = (System.nanoTime() - initialStartNs) / 1_000_000.0
            Log.i(TAG, "initialComposition64RichMessagesMs=%.2f".format(initialCompositionMs))
            assertTrue(
                "Initial composition of 64 rich messages exceeded budget: ${initialCompositionMs}ms",
                initialCompositionMs < 20_000.0,
            )
            ui.onNodeWithText("开始流式输出", substring = true, useUnmergedTree = true).assertExists()

            // Stream 20 rich token chunks (prose, code fence, table, LaTeX) and record per-step frame times
            val liveChunks =
                listOf(
                    "第 1 段增量说明，",
                    "包含 **重点词** 与 `token_a`。\n\n",
                    "```kotlin\n",
                    "val delta = ",
                    "42\n",
                    "println(delta)\n",
                    "```\n\n",
                    "| 项目 | 数值 |\n",
                    "| --- | ---: |\n",
                    "| 帧耗时 | 12ms |\n\n",
                    "公式验证：\$a^2 + b^2 = c^2\$。\n\n",
                    "继续补充中文长段内容，",
                    "检查流式渲染帧稳定度，",
                    "避免重复全量解析，",
                    "保持增量缓存命中，",
                    "并在窄屏 1.45x 字体缩放下",
                    "验证排版和换行平滑，",
                    "不触发主线程长时间卡顿，",
                    "尾段输出完成标记：",
                    "STREAM_PHASE1_DONE。",
                )
            val appendLatenciesMs = mutableListOf<Double>()
            for (chunk in liveChunks) {
                val t0 = System.nanoTime()
                ui.runOnIdle { turn.appendText(chunk) }
                clock.advanceTimeBy(64)
                ui.waitForIdle()
                appendLatenciesMs += (System.nanoTime() - t0) / 1_000_000.0
            }
            // Let reveal animation drain completely before asserting final chunk
            clock.advanceTimeBy(5_000)
            ui.waitForIdle()
            val sorted = appendLatenciesMs.sorted()
            val medianMs = sorted[sorted.size / 2]
            val p95Ms = sorted[((sorted.size - 1) * 95) / 100]
            val maxMs = sorted.last()
            Log.i(
                TAG,
                "streamingAppend20Chunks medianMs=%.2f p95Ms=%.2f maxMs=%.2f".format(medianMs, p95Ms, maxMs),
            )
            assertTrue("Streaming append median latency regressed: ${medianMs}ms", medianMs < 2_000.0)
            ui.onNodeWithText("STREAM_PHASE1_DONE", substring = true, useUnmergedTree = true).assertIsDisplayed()

            // Scroll up into the 64-message rich history (past tall message #62) using steady touch drags
            // (clock.autoAdvance = false stays enabled so LiveTurn's generating animation never hangs).
            val transcript = ui.onNodeWithTag("chat-transcript")
            val viewport = transcript.fetchSemanticsNode().boundsInRoot
            val candidatePrefixes =
                listOf(
                    "R15锚点-57：",
                    "R15锚点-59：",
                    "R15锚点-61：",
                    "R15锚点-63：",
                    "R15锚点-55：",
                    "R15锚点-53：",
                    "R15锚点-51：",
                )

            fun findCenteredVisibleAnchor(): String? {
                for (prefix in candidatePrefixes) {
                    val node = ui.onNodeWithText(prefix, substring = true, useUnmergedTree = true)
                    val ok =
                        runCatching {
                            val rect = node.fetchSemanticsNode().boundsInRoot
                            rect.width > 8f &&
                                rect.height > 16f &&
                                rect.top >= viewport.top + 4f &&
                                rect.bottom <= viewport.bottom - 4f &&
                                runCatching { node.assertIsDisplayed() }.isSuccess
                        }.getOrDefault(false)
                    if (ok) return prefix
                }
                return null
            }

            var pinnedPrefix: String? = null
            var swipes = 0
            while (pinnedPrefix == null && swipes < 24) {
                transcript.performTouchInput {
                    swipeDown(
                        startY = top + height * 0.1f,
                        endY = top + height * 0.9f,
                        durationMillis = 600L,
                    )
                }
                clock.advanceTimeBy(600)
                ui.waitForIdle()
                pinnedPrefix = findCenteredVisibleAnchor()
                swipes++
            }
            assertNotNull("Expected a visible unclipped R15 user-bubble anchor after $swipes steady drags", pinnedPrefix)

            val jumpToBottom = ui.onNodeWithContentDescription("回到底部").assertIsDisplayed()
            val pinnedNode = ui.onNodeWithText(requireNotNull(pinnedPrefix), substring = true, useUnmergedTree = true)
            val baselineY =
                pinnedNode
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .positionInRoot.y

            val driftChecks = 16
            val detachedLatenciesMs = mutableListOf<Double>()
            repeat(driftChecks) { step ->
                val t0 = System.nanoTime()
                ui.runOnIdle {
                    val piece =
                        when (step % 4) {
                            0 -> "\n\n### 后台新增小节 $step\n补充多行说明。"
                            1 -> "\n```kotlin\nval live$step = $step\n```"
                            2 -> "\n| 列$step | 值$step |"
                            else -> " 持续增量输出第${step}段文字与 \$x_$step\$。"
                        }
                    turn.appendText(piece)
                }
                clock.advanceTimeBy(64)
                ui.waitForIdle()
                detachedLatenciesMs += (System.nanoTime() - t0) / 1_000_000.0
                val currentY =
                    pinnedNode
                        .assertIsDisplayed()
                        .fetchSemanticsNode()
                        .positionInRoot.y
                assertEquals(
                    "Reading position drifted while scrolled up on streaming step $step",
                    baselineY,
                    currentY,
                    2f,
                )
            }
            val detachedMedianMs = detachedLatenciesMs.sorted()[detachedLatenciesMs.size / 2]
            Log.i(TAG, "detachedStreaming16Steps medianMs=%.2f baselineY=%.1f".format(detachedMedianMs, baselineY))

            ui.runOnIdle { assertNotNull("Expected saved readingPosition while detached", chat.readingPosition) }
            jumpToBottom.performClick()
            clock.advanceTimeBy(800)
            ui.waitForIdle()
            jumpToBottom.assertDoesNotExist()
            ui.runOnIdle { assertNull("Jumping to bottom should clear readingPosition", chat.readingPosition) }
        } finally {
            ui.runOnIdle { open.value = false }
            clock.advanceTimeBy(100)
            clock.autoAdvance = true
            state.dispose()
            context.deleteSharedPreferences(owner)
        }
    }

    @Test
    fun longSingleParagraphStreamingAtEnlargedFontScaleKeepsReadingAnchorExact() {
        val anchorMarkdown =
            (1..16).joinToString(" ") { idx ->
                "前置段落第${idx}句，验证 **1.45x 缩放** 下阅读锚点固定。"
            }
        val streamingSegments =
            (1..24).map { idx ->
                " 增量片段$idx 包含 **重点$idx**、`code_$idx` 与中文长段连续追加。"
            }
        var liveSource by mutableStateOf("单段流式起点：")
        var visibleChars by mutableIntStateOf(liveSource.length)
        val layout = ChatReadingLayout()
        val anchorRow = ReadingRow("assistant", 101L, "r15-anchor", 1L)
        val liveRow = ReadingRow("assistant", 102L, "r15-live", 2L)

        ui.setContent {
            HermesTheme {
                val density = LocalDensity.current.density
                CompositionLocalProvider(LocalDensity provides Density(density, 1.45f)) {
                    Box(
                        Modifier
                            .width(280.dp)
                            .height(260.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Column(Modifier.onGloballyPositioned(layout::contentPlaced)) {
                            ReadingMessage(layout, anchorRow) {
                                ReadingSection(readingBodyKey(0, anchorMarkdown)) {
                                    AssistantMessageBody(
                                        p = LocalPalette.current,
                                        source = anchorMarkdown,
                                        visibleCharacters = anchorMarkdown.length,
                                        animateReveal = false,
                                        generating = false,
                                    )
                                }
                            }
                            ReadingMessage(layout, liveRow) {
                                ReadingSection(readingBodyKey(1, liveSource)) {
                                    AssistantMessageBody(
                                        p = LocalPalette.current,
                                        source = liveSource,
                                        visibleCharacters = visibleChars,
                                        animateReveal = true,
                                        generating = true,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        val saved =
            ui.runOnIdle {
                val anchorTop = requireNotNull(layout.source(anchorRow))
                requireNotNull(layout.capture(anchorTop + 24, 260))
            }

        for (segment in streamingSegments) {
            ui.runOnIdle {
                liveSource += segment
                visibleChars = liveSource.length
            }
            ui.waitForIdle()
            val restored = ui.runOnIdle { requireNotNull(layout.restore(saved)) }
            assertTrue(
                "Anchor scroll offset shifted during single-paragraph stream: expected=${saved.scroll} actual=$restored",
                abs(restored - saved.scroll) <= 2,
            )
        }
        ui.onNodeWithText("增量片段24", substring = true, useUnmergedTree = true).assertExists()
    }

    companion object {
        private const val TAG = "R15PerfDeviceTest"
    }
}
