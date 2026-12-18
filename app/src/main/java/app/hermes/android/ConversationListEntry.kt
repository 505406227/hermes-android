package app.hermes.android

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first

private class ListVisit {
    var touched = false
    var followed = false
    var head: Any? = null
}

/** Each visible tab owns its visit. Late activity may correct a restored position until the first scroll. */
@Composable
internal fun ConversationListEntry(state: LazyListState, visible: Boolean, busy: Boolean, firstKey: Any?) {
    if (!visible) return
    val visit = remember(state) { ListVisit() }
    LaunchedEffect(visit) {
        snapshotFlow { state.isScrollInProgress }.first { it }
        visit.touched = true
    }
    SideEffect {
        if (state.isScrollInProgress) visit.touched = true
        if (visit.touched || !busy || firstKey == null) return@SideEffect
        if (!visit.followed || (firstKey != visit.head && state.firstVisibleItemIndex == 0 &&
                state.firstVisibleItemScrollOffset == 0)) {
            // Request before the next layout. A refresh may otherwise preserve the old first item by key.
            visit.followed = true
            visit.head = firstKey
            state.requestScrollToItem(0)
        }
    }
}
