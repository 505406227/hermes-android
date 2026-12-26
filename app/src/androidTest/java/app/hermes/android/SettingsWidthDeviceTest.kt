package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsWidthDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun readable(label: String) {
        val text = ui.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single()
        val bounds = text.fetchSemanticsNode().boundsInRoot
        val l0 =
            if (layout.lineCount > 0) {
                "l0=[${layout.getLineLeft(0)},${layout.getLineRight(0)}] " +
                    "end=${layout.getLineEnd(0, visibleEnd = true)} ell=${layout.isLineEllipsized(0)}"
            } else {
                "l0=none"
            }
        val detail =
            "$label ${layout.size} $bounds overW=${layout.didOverflowWidth} overH=${layout.didOverflowHeight} " +
                "lines=${layout.lineCount} mp=${layout.multiParagraph.width}x${layout.multiParagraph.height} $l0"
        assertFalse(detail, layout.hasVisualOverflow)
        assertEquals(detail, layout.size.width.toFloat(), bounds.width, 1f)
        assertEquals(detail, layout.size.height.toFloat(), bounds.height, 1f)
        assertEquals(detail, label.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
        assertTrue(detail, layout.getBoundingBox(label.lastIndex).width > 0f)
        for (line in 0 until layout.lineCount) {
            assertFalse(detail, layout.isLineEllipsized(line))
            assertTrue(detail, layout.getLineLeft(line) >= -1f && layout.getLineRight(line) <= layout.size.width + 1f)
        }
    }

    @Test
    fun splitPaneNamesDoNotDisplaceTitlesOrClipDescriptions() {
        val profile = "旅行与创意写作助手 · 工作日默认档案"
        val model = "provider/very-long-model-name-2026-12-26"
        var width by mutableStateOf(500)
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // Exact half-step densities keep the 500 and 740 dp breakpoints stable on small hosts.
                val density = if (constraints.maxWidth >= 740 && constraints.maxHeight >= 760) 1f else 0.5f
                CompositionLocalProvider(LocalDensity provides Density(density, if (width == 740) 2f else 1.6f)) {
                    HermesTheme {
                        Box(Modifier.size(width.dp, 760.dp)) {
                            ManagementOverview(
                                server = "本机",
                                profile = profile,
                                modelSummary = model,
                                mode = UsageMode.Standard,
                                scroll = rememberScrollState(),
                                showCapabilities = true,
                                showUsage = true,
                                showStorage = true,
                                changeMode = true,
                                status = {},
                                onOpenLocal = { error(it) },
                                onBack = { error("Unexpected exit") },
                                onOpenArchive = null,
                                onSearch = null,
                                onOpenModule = { error("Unexpected module $it") },
                                phoneControlSlot = { _, _ -> },
                            )
                        }
                    }
                }
            }
        }
        for (dp in listOf(500, 520, 600, 740)) {
            ui.runOnIdle { width = dp }
            readable("AI 助手")
            readable("当前助手、系统提示词、能力与备份")
            readable(profile)
            readable("模型与密钥")
            readable("DeepSeek、OpenAI、填密钥、思考深度")
            readable(model)
            readable("应用更新")
            readable("关于 Hermes")
        }
        ui.onNodeWithTag("manage-Assistants").performScrollTo().performClick()
        readable("当前助手设置")
        readable("名字、人设、默认模型")
        readable(profile)
    }

    @Test
    fun customTrailingActionRemainsIndependentOfTheRow() {
        var rowClicks = 0
        var actionClicks = 0
        ui.setContent {
            HermesTheme {
                ProfileSettingsRow(
                    title = "设置",
                    trailing = { TextButton(onClick = { actionClicks++ }) { Text("查看") } },
                ) { rowClicks++ }
            }
        }
        ui.onNodeWithText("查看").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(1, actionClicks)
            assertEquals(0, rowClicks)
        }
        ui.onNodeWithText("设置").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, rowClicks) }
    }
}
