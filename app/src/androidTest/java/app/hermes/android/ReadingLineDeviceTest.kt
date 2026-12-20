package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.roundToInt

class ReadingLineDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun earlierProcessFoldsAndFollowingOutputGrowsWhileTheReaderChangesFontAndWidth() {
        var enlarged by mutableStateOf(false)
        val body = (1..38).joinToString("") { "这是第${it}句，先阅读，再继续 👋。" }
        val layout = ChatReadingLayout()
        val row = ReadingRow("assistant", 77L, "example", 1L)
        lateinit var measured: TextLayoutResult
        ui.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(
                LocalDensity provides Density(density, if (enlarged) 2f else 1f),
            ) {
                Box(
                    Modifier
                        .width(
                            if (enlarged) 190.dp else 280.dp,
                        ).height(180.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Column(Modifier.onGloballyPositioned(layout::contentPlaced)) {
                        if (!enlarged) Spacer(Modifier.height(80.dp))
                        ReadingMessage(layout, row) {
                            ReadingSection(readingBodyKey(0, body)) {
                                val anchor = checkNotNull(rememberReadingText(0))
                                Text(
                                    body + if (enlarged) "补充的下一段".repeat(80) else "",
                                    modifier = anchor.modifier,
                                    onTextLayout = {
                                        measured = it
                                        anchor.onLayout(it)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        val before =
            ui.runOnIdle {
                val top = requireNotNull(layout.source(row))
                val y = top + measured.getLineTop(8).roundToInt() + 1
                val saved = requireNotNull(layout.capture(y, 240))
                assertEquals(
                    measured.getLineStart(8),
                    saved.candidates
                        .first()
                        .line
                        ?.character,
                )
                enlarged = true
                saved
            }
        ui.runOnIdle {
            val target = requireNotNull(layout.restore(before))
            val character = requireNotNull(before.candidates.first().line).character
            val nextLine = measured.getLineForOffset(character)
            assertTrue(nextLine > 8)
            assertEquals(
                nextLine,
                measured.getLineForVerticalPosition(
                    (
                        target -
                            requireNotNull(layout.source(row))
                    ).toFloat(),
                ),
            )
        }
    }
}
