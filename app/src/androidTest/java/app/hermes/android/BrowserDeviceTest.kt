package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.abs

class BrowserDeviceTest {
    @get:Rule val ui = createComposeRule()

    // Inspect pixels from the Android compositor, not a Compose node or a Gecko progress callback.
    private fun seeColor(
        name: String,
        red: Int,
        green: Int,
        blue: Int,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val end = SystemClock.elapsedRealtime() + 40_000
        do {
            ui.mainClock.advanceTimeBy(360)
            SystemClock.sleep(330)
            val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: continue
            try {
                var count = 0
                for (x in 20 until bitmap.width step 15) {
                    for (y in 20 until bitmap.height step 15) {
                        val pixel = bitmap.getPixel(x, y)
                        if (abs(Color.red(pixel) - red) <= 7 &&
                            abs(Color.green(pixel) - green) <= 7 &&
                            abs(Color.blue(pixel) - blue) <= 7
                        ) {
                            count++
                        }
                    }
                }
                if (count > 70) return
            } finally {
                bitmap.recycle()
            }
        } while (SystemClock.elapsedRealtime() < end)
        error("Did not see expected page pixels for $name")
    }

    private fun waitFor(tag: String) {
        ui.waitUntil(35_000) { ui.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun waitsForTheCompletePageThenRunsOnceAndRestoresItsOwnStorage() {
        val start = "给你画了一张卡片。\n\n~~~html\n<style>body{background:#235ba5;min-height:560px}</style><h1>晚风</h1>"
        val end =
            "<script>try{" +
                "const old=localStorage.getItem('card');localStorage.setItem('card','saved');" +
                "document.body.style.background=old==='saved'?'#13755e':'#a83c43';" +
                "document.body.onclick=()=>document.body.style.background='#6c3b9c'" +
                "}catch(e){document.body.style.background='#de1515'}</script>\n~~~\n\n可以继续调整颜色。"
        val body = mutableStateOf(start)
        val live = mutableStateOf(true)
        val attached = mutableStateOf(true)
        val typing = mutableStateOf(false)
        val message = mutableStateOf(PreviewMessage("new", fresh = true, latest = true, typing = typing))
        val owner =
            java.util.UUID
                .randomUUID()
                .toString()
        ui.setContent {
            HermesTheme {
                val book = remember { PreviewBook(owner) }
                CompositionLocalProvider(LocalPreviewBook provides book, LocalPreviewMessage provides message.value) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                        if (attached.value) AssistantMessageBody(LocalPalette.current, body.value, animateReveal = live.value)
                    }
                }
            }
        }
        ui.onNodeWithTag("document-pending").assertIsDisplayed()
        ui.onNodeWithTag("document-running").assertDoesNotExist()
        ui.runOnIdle { body.value += end }
        ui.onNodeWithTag("document-pending").assertIsDisplayed()
        ui.runOnIdle { live.value = false }
        seeColor("automatically playing, first storage write", 168, 60, 67)
        ui.onNodeWithTag("document-running").performTouchInput { click() }
        seeColor("touch works inline", 108, 59, 156)
        ui.onNodeWithContentDescription("放大预览").performClick()
        seeColor("full screen does not replay the script", 108, 59, 156)
        ui.onNodeWithContentDescription("收起预览").performClick()
        waitFor("document-still")
        ui.onNodeWithTag("document-running").assertDoesNotExist()
        ui.runOnIdle { attached.value = false }
        ui.onNodeWithTag("document-still").assertDoesNotExist()
        ui.runOnIdle { attached.value = true }
        waitFor("document-still")
        ui.onNodeWithTag("document-running").assertDoesNotExist()
        ui.onNodeWithTag("document-still").performClick()
        seeColor("second visit reads a real saved value", 19, 117, 94)
        ui.onNodeWithContentDescription("收起预览").performClick()
        waitFor("document-still")
        ui.runOnIdle { message.value = PreviewMessage("history", typing = typing) }
        waitFor("document-still")
        seeColor("history does not execute scripts", 35, 91, 165)
        ui.onNodeWithTag("document-running").assertDoesNotExist()
        ui.onNodeWithContentDescription("播放预览").performClick()
        seeColor("another message starts with its own storage", 168, 60, 67)
        ui.runOnIdle { typing.value = true }
        waitFor("document-still")
        ui.runOnIdle { typing.value = false }
        ui.onNodeWithTag("document-running").assertDoesNotExist()
        ui.onNodeWithContentDescription("查看源码").performClick()
        ui.onNodeWithContentDescription("显示预览").performClick()
        waitFor("document-still")
    }

    @Test
    fun longPageGrowsAndRendersPastTheOldDataUriLimit() {
        val contents =
            "<style>body{background:#075768;height:1450px}</style><body><!--" + "A".repeat(1_630_000) +
                "--><script>document.body.style.background='#93468a'</script>"
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalPreviewMessage provides PreviewMessage("long", fresh = true, latest = true)) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        DocumentPreview(LocalPalette.current, WebFormat.HTML, contents)
                    }
                }
            }
        }
        seeColor("script beyond 2 MiB encoded", 147, 70, 138)
        ui.waitUntil(8_000) {
            ui
                .onNodeWithTag("document-preview")
                .fetchSemanticsNode()
                .size.height > 500 * ui.density.density
        }
        ui.onNodeWithContentDescription("暂停预览").performClick()
        waitFor("document-still")
        ui.onNodeWithTag("document-running").assertDoesNotExist()
    }

    @Test
    fun viewportSizedBodyWithCollapsingMarginsStopsGrowing() {
        val page = """<body style="margin:0;height:100vh;background:#075768">
            <h1 style="margin:15vh 0">Test</h1><button>Open</button><footer style="height:100vh"></footer>"""
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalPreviewMessage provides PreviewMessage("viewport", fresh = true, latest = true)) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        DocumentPreview(LocalPalette.current, WebFormat.HTML, page)
                    }
                }
            }
        }
        seeColor("relative layout", 7, 87, 104)

        fun height() =
            ui
                .onNodeWithTag("document-preview")
                .fetchSemanticsNode()
                .size.height
        SystemClock.sleep(750)
        val settled = height()
        SystemClock.sleep(800)
        check(height() == settled)
        val window =
            InstrumentationRegistry
                .getInstrumentation()
                .targetContext.resources.displayMetrics
        check(settled < maxOf(window.heightPixels * 1.4, window.density * 350.0))
    }

    @Test
    fun wideSpreadsKeepBothPagesVisibleInlineAndExpanded() {
        val spread =
            """<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
                <style>main{display:grid;width:1180px;height:600px;grid-template-columns:1fr 1fr}
                section{color:white;padding:40px;font:36px sans-serif}</style>
                <main><section style="background:#1b6074">01 · North</section>
                <section style="background:#ca6547;text-align:right">South · 02</section></main>"""
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalPreviewMessage provides PreviewMessage("spread", fresh = true, latest = true)) {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(10.dp)) {
                        DocumentPreview(LocalPalette.current, WebFormat.HTML, spread)
                    }
                }
            }
        }
        seeColor("left page", 27, 96, 116)
        seeColor("right page", 202, 101, 71)
        ui.onNodeWithContentDescription("放大预览").performClick()
        seeColor("expanded left", 27, 96, 116)
        seeColor("expanded right", 202, 101, 71)
        ui.onNodeWithContentDescription("收起预览").performClick()
        waitFor("document-still")
    }

    @Test
    fun historyShowsStaticDrawingsAndEmbeddedPictures() {
        val body = mutableStateOf("")
        ui.setContent {
            HermesTheme {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    AssistantMessageBody(LocalPalette.current, body.value)
                }
            }
        }
        ui.runOnIdle {
            body.value = "夜幕\n<svg viewBox='0 0 300 160'><rect width='300' height='160' fill='#4f3971'/>" +
                "<circle cx='225' cy='52' r='26' fill='#ffdaa0'/></svg>\n天边的月亮。"
        }
        ui.onNodeWithText("天边的月亮。").assertIsDisplayed()
        seeColor("svg", 79, 57, 113)
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.rgb(36, 118, 186))
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        bitmap.recycle()
        val data = Base64.getEncoder().encodeToString(output.toByteArray())
        ui.runOnIdle { body.value = "![蓝色方块](data:image/png;base64,$data)" }
        seeColor("png", 36, 118, 186)
    }
}
