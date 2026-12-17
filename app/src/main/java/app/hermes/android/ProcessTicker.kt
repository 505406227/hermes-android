package app.hermes.android

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class TickerState { Thinking, Running, Done, Failed }

internal data class TickerLine(
    val key: String,
    val text: String,
    val state: TickerState,
)

private const val TICKER_ROWS = 3
private const val TICKER_TEXT_CHARS = 80
private val tickerRowHeight = 22.dp

/** 全部折叠时，进行中的一组过程步骤在这里滚动显示最新几行；模型开始输出正文后收成「执行过程 · N 步」。 */
internal fun processTickerLines(
    parts: List<Part>,
    limit: Int = TICKER_ROWS + 1,
): List<TickerLine> =
    parts.indices
        .reversed()
        .asSequence()
        .mapNotNull { index ->
            when (val part = parts[index]) {
                is Part.Tool -> toolLine(part)
                is Part.Reasoning -> {
                    val text = lastLine(part.text).ifEmpty { "思考中…" }
                    TickerLine("r${part.segmentId}", tickerText(text), if (part.done) TickerState.Done else TickerState.Thinking)
                }
                is Part.Interim -> interimLine(index, part)
                else -> null
            }
        }.take(limit)
        .toList()
        .asReversed()

private fun firstLine(text: String): String {
    val line = text.lineSequence().firstOrNull { it.isNotBlank() }
    return line.orEmpty().trim()
}

private fun lastLine(text: String): String {
    val line = text.lineSequence().lastOrNull { it.isNotBlank() }
    return line.orEmpty().trim()
}

private fun interimLine(
    index: Int,
    part: Part.Interim,
): TickerLine? {
    val text = firstLine(part.text)
    return if (text.isEmpty()) null else TickerLine("i$index", tickerText(text), TickerState.Done)
}

private fun toolLine(part: Part.Tool): TickerLine {
    val summary = if (part.name == LinkReaderTool) {
        listOfNotNull(LinkReaderLabel, linkHost(part.preview)).joinToString(" · ")
    } else {
        part.mcpLabel() ?: firstLine(part.preview).let { if (it.isEmpty()) part.name else "${part.name} · $it" }
    }
    val state =
        when {
            toolIsFailed(part) -> TickerState.Failed
            toolIsRunning(part) -> TickerState.Running
            else -> TickerState.Done
        }
    return TickerLine("t${part.callId}", tickerText(summary), state)
}

private fun tickerText(text: String): String {
    val flat = text.replace(Regex("\\s+"), " ").trim()
    return if (flat.length > TICKER_TEXT_CHARS) flat.take(TICKER_TEXT_CHARS) + "…" else flat
}

/** 进行中的一组显示滚动窗口，结束后换成一行摘要，两者之间淡入淡出并平滑改变高度。 */
@Composable
internal fun LiveProcessGroup(
    p: Palette,
    group: ProcessGroup,
    parts: List<Part>,
    active: Boolean,
    open: Boolean,
    toggle: () -> Unit,
) {
    AnimatedContent(
        targetState = active,
        transitionSpec = {
            (fadeIn(tween(HermesMotion.REVEAL_MS)) togetherWith fadeOut(tween(HermesMotion.REVEAL_MS)))
                .using(SizeTransform(clip = true) { _, _ -> tween(HermesMotion.ENTER_MS) })
        },
        label = "过程滚动窗口",
    ) { running ->
        if (running) {
            ProcessTicker(p, remember(parts) { processTickerLines(parts) }, toggle)
        } else {
            ProcessSummary(p, group, open, toggle)
        }
    }
}

@Composable
private fun ProcessTicker(
    p: Palette,
    lines: List<TickerLine>,
    onOpen: () -> Unit,
) {
    val holdReading = LocalHoldReadingPosition.current
    val rowPx = with(LocalDensity.current) { tickerRowHeight.toPx() }
    val scroll = remember { Animatable(0f) }
    var previousKeys by remember { mutableStateOf(emptyList<String>()) }
    val keys = lines.map { it.key }
    LaunchedEffect(keys) {
        // 新增了一行才滚动；已有行的文字更新原地改。
        if (keys.size > previousKeys.size || (keys.isNotEmpty() && keys.last() != previousKeys.lastOrNull())) {
            scroll.snapTo(rowPx)
            scroll.animateTo(0f, tween(HermesMotion.ENTER_MS))
        }
        previousKeys = keys
    }
    TranscriptToggleRow(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "展开执行过程") {
                holdReading()
                onOpen()
            }.padding(vertical = 8.dp)
            .semantics { contentDescription = "执行过程进行中" },
    ) {
        Box(
            Modifier
                .weight(1f)
                .height(tickerRowHeight * TICKER_ROWS)
                .clipToBounds()
                .drawWithContent {
                    drawContent()
                    drawRect(Brush.verticalGradient(listOf(p.bg, Color.Transparent), endY = rowPx))
                },
            contentAlignment = Alignment.BottomStart,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(unbounded = true, align = Alignment.Bottom)
                    .graphicsLayer { translationY = scroll.value },
            ) {
                for (line in lines) {
                    Row(
                        Modifier.height(tickerRowHeight),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val tint =
                            when (line.state) {
                                TickerState.Running -> p.accent
                                TickerState.Done -> p.success
                                TickerState.Failed -> p.danger
                                TickerState.Thinking -> p.ink2
                            }
                        Box(Modifier.size(6.dp).background(tint, CircleShape))
                        Text(line.text, color = p.ink2, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
