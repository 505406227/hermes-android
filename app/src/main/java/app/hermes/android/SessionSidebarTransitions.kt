package app.hermes.android

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.delay
import kotlin.coroutines.coroutineContext

private const val MAX_ROW_STEPS = 5
private const val ROW_STEP_MILLIS = 48L

@Composable
internal fun rememberSidebarRows(
    items: List<SessionSidebarItem>,
    list: LazyListState,
    drawerOpen: Boolean,
    headerCount: Int = 0,
): List<SidebarRow> {
    val target = items.map { SidebarRow(it.key, it.title, it.status, it.forkDepth, it.isFork, it.displayStatus) }
    var displayed by remember { mutableStateOf(target) }
    LaunchedEffect(target, drawerOpen, headerCount) {
        if (displayed == target) return@LaunchedEffect
        val startedAtTop = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
        val startedAtFirstRow =
            headerCount > 0 &&
                list.firstVisibleItemIndex == headerCount &&
                list.firstVisibleItemScrollOffset == 0

        fun show(rows: List<SidebarRow>) {
            val changesFirstRow = displayed.firstOrNull()?.key != rows.firstOrNull()?.key
            displayed = rows
            if (changesFirstRow && !list.isScrollInProgress) {
                if (startedAtTop && !list.canScrollBackward) {
                    // Keep index zero for this remeasurement so a new first key can enter the viewport.
                    list.requestScrollToItem(0)
                } else if (startedAtFirstRow) {
                    list.requestScrollToItem(headerCount)
                }
            }
        }
        if (!drawerOpen || coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
            show(target)
            return@LaunchedEffect
        }

        val currentViewport = list.layoutInfo.visibleItemsInfo.mapNotNull { it.key as? String }
        val nextIndices = target.mapIndexed { index, row -> row.key to index }.toMap()
        val anchorIndex =
            if (startedAtTop || startedAtFirstRow) {
                0
            } else {
                currentViewport.firstNotNullOfOrNull(nextIndices::get)
                    ?: (list.firstVisibleItemIndex - headerCount).coerceAtLeast(0)
            }
        val nextViewport =
            target
                .drop(
                    anchorIndex,
                ).take(currentViewport.size.coerceAtLeast(5) + 1)
                .map {
                    it.key
                }
        val steps = sidebarRowSteps(displayed, target, (currentViewport + nextViewport).toSet())
        steps.forEachIndexed { index, rows ->
            if (index > 0) delay(ROW_STEP_MILLIS)
            show(rows)
        }
    }
    return displayed
}

internal fun sidebarRowSteps(
    previous: List<SidebarRow>,
    target: List<SidebarRow>,
    viewport: Set<String>,
): List<List<SidebarRow>> {
    if (previous == target) return emptyList()
    val steps = mutableListOf<List<SidebarRow>>()
    val working = previous.toMutableList()
    val targetKeys = target.mapTo(mutableSetOf()) { it.key }

    fun recordChange(key: String) {
        if (key in viewport) steps.add(working.toList())
    }
    for (old in previous) {
        if (old.key in targetKeys) continue
        working.remove(old)
        recordChange(old.key)
    }
    target.forEachIndexed { index, row ->
        if (working.getOrNull(index) != row) {
            val formerIndex = working.indexOfFirst { it.key == row.key }
            if (formerIndex >= 0) working.removeAt(formerIndex)
            working.add(index, row)
            recordChange(row.key)
        }
    }
    if (steps.lastOrNull() != target) steps.add(target)
    if (steps.size <= MAX_ROW_STEPS) return steps
    return List(MAX_ROW_STEPS) { index -> steps[index * steps.lastIndex / (MAX_ROW_STEPS - 1)] }
}
