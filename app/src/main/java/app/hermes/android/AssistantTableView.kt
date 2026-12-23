package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.tabular

private const val CELL_MIN_DP = 64
private const val CELL_MAX_DP = 220
private const val CELL_PADDING_DP = 24
private const val CHAR_DP = 8.5f

/** 窄屏表格：列宽按内容估算并限制上下限，放不下时整块横向滚动，流式时只露出已到齐的行。 */
@Composable
internal fun AssistantTableView(
    p: Palette,
    table: AssistantTable,
    block: AssistantRichBlock,
    visible: Int,
) {
    if (visible < table.rowEnds.first()) return
    val rows = table.visibleRows(visible)
    val widths =
        remember(table) {
            List(table.columns) { column ->
                val longest =
                    (listOf(table.header) + table.rows).maxOf { row ->
                        row.getOrNull(column)?.sumOf { run -> run.text.sumOf { if (it.code > 0x2E80) 2.0 else 1.0 } } ?: 0.0
                    }
                (longest * CHAR_DP + CELL_PADDING_DP).toInt().coerceIn(CELL_MIN_DP, CELL_MAX_DP)
            }
        }
    val shape = RoundedCornerShape(16.dp)
    Box(
        Modifier
            .padding(top = if (block.start == 0) 0.dp else 6.dp, bottom = 2.dp)
            .clip(shape)
            .background(p.surface, shape)
            .horizontalScroll(rememberScrollState())
            .semantics { contentDescription = "表格" },
    ) {
        Column {
            TableRow(p, table.header, widths, table.rightAligned, header = true, stripe = false)
            for (index in 0 until rows) {
                TableRow(p, table.rows[index], widths, table.rightAligned, header = false, stripe = index % 2 == 1)
            }
        }
    }
}

@Composable
private fun TableRow(
    p: Palette,
    cells: List<List<AssistantRun>>,
    widths: List<Int>,
    rightAligned: List<Boolean>,
    header: Boolean,
    stripe: Boolean,
) {
    val background =
        when {
            header -> p.raised
            stripe -> p.surface
            else -> p.chip
        }
    val cellStyle = MaterialTheme.typography.bodySmall.tabular()
    Row(Modifier.height(IntrinsicSize.Min).background(background)) {
        for ((column, width) in widths.withIndex()) {
            val runs = cells.getOrNull(column).orEmpty()
            Box(
                Modifier
                    .width(width.dp)
                    .fillMaxHeight()
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
                Text(
                    text = remember(runs, p) { assistantAnnotatedText(runs, p, false) {} },
                    modifier = Modifier.fillMaxHeight(),
                    color = p.ink,
                    style = cellStyle,
                    fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = if (rightAligned.getOrNull(column) == true) TextAlign.End else TextAlign.Start,
                )
            }
        }
    }
}
