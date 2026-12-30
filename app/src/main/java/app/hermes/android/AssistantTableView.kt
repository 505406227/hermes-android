package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.tabular

private const val CELL_MIN_DP = 64
private const val CELL_MAX_DP = 220
private const val CELL_PADDING_DP = 24
private const val CHAR_DP = 8.5f
private val EmptyAnnotatedText = AnnotatedString("")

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
    val (headerCells, rowCells) =
        remember(table, p) {
            fun renderRow(cells: List<List<AssistantRun>>): List<AnnotatedString> =
                List(table.columns) { column ->
                    val runs = cells.getOrNull(column).orEmpty()
                    if (runs.isEmpty()) EmptyAnnotatedText else assistantAnnotatedText(runs, p, false) {}
                }
            renderRow(table.header) to table.rows.map(::renderRow)
        }
    val shape = remember { RoundedCornerShape(16.dp) }
    val bodySmall = MaterialTheme.typography.bodySmall
    val cellStyle = remember(bodySmall) { bodySmall.tabular() }
    Box(
        Modifier
            .padding(top = if (block.start == 0) 0.dp else 6.dp, bottom = 2.dp)
            .clip(shape)
            .background(p.surface, shape)
            .horizontalScroll(rememberScrollState())
            .semantics { contentDescription = "表格" },
    ) {
        Column {
            TableRow(p, headerCells, widths, table.rightAligned, cellStyle, header = true, stripe = false)
            for (index in 0 until rows) {
                TableRow(p, rowCells[index], widths, table.rightAligned, cellStyle, header = false, stripe = index % 2 == 1)
            }
        }
    }
}

@Composable
private fun TableRow(
    p: Palette,
    cells: List<AnnotatedString>,
    widths: List<Int>,
    rightAligned: List<Boolean>,
    cellStyle: TextStyle,
    header: Boolean,
    stripe: Boolean,
) {
    val background =
        when {
            header -> p.raised
            stripe -> p.surface
            else -> p.chip
        }
    val fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal
    Row(Modifier.background(background)) {
        for ((column, width) in widths.withIndex()) {
            Box(
                Modifier
                    .width(width.dp)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
                Text(
                    text = cells[column],
                    color = p.ink,
                    style = cellStyle,
                    fontWeight = fontWeight,
                    textAlign = if (rightAligned.getOrNull(column) == true) TextAlign.End else TextAlign.Start,
                )
            }
        }
    }
}
