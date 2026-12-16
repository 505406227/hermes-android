package app.hermes.android

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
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

    @Test
    fun streamsBeforeClosingAndRunsScriptsOnlyWhenAsked() {
        val start = "给你画了一张卡片。\n\n~~~html\n<style>body{background:#235ba5;color:white;padding:20px}</style><h1>晚风</h1>"
        val end =
            "<style>body{background:#13755e}</style><p>山脚的小巷，天色慢慢暗了下来。</p>" +
                "<script>document.body.style.background='#a83c43'</script>\n~~~\n\n可以继续调整颜色。"
        val body = mutableStateOf(start)
        ui.setContent {
            HermesTheme {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    AssistantMessageBody(LocalPalette.current, body.value)
                }
            }
        }
        ui.onNodeWithTag("document-preview").assertIsDisplayed()
        seeColor("partial", 35, 91, 165)
        ui.runOnIdle { body.value += end }
        ui.onNodeWithText("可以继续调整颜色。").assertIsDisplayed()
        seeColor("complete", 19, 117, 94)
        ui.onNodeWithContentDescription("运行网页脚本").performClick()
        seeColor("running", 168, 60, 67)
        ui.onNodeWithContentDescription("放大预览").performClick()
        seeColor("expanded", 168, 60, 67)
        ui.onNodeWithContentDescription("收起预览").performClick()
        seeColor("restored", 168, 60, 67)
        ui.onNodeWithContentDescription("停止网页脚本").performClick()
        seeColor("stopped", 19, 117, 94)
        ui.onNodeWithContentDescription("查看源码").performClick()
        ui.onNodeWithContentDescription("显示预览").performClick()
        seeColor("restored-source", 19, 117, 94)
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
