package app.hermes.android

import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource

private class ListVisit {
    var touched = false
    var followed = false
    var head: Any? = null
}

/** Detects touch, fling, mouse-wheel, trackpad, and keyboard user scrolls without tripping on programmatic snaps. */
internal fun userInputScrollObserver(onUserScroll: () -> Unit): NestedScrollConnection =
    object : NestedScrollConnection {
        override fun onPreScroll(
            available: Offset,
            source: NestedScrollSource,
        ): Offset {
            if (source == NestedScrollSource.UserInput && available.y != 0f) {
                onUserScroll()
            }
            return Offset.Zero
        }
    }

/** Each visible tab owns its visit. Late activity may correct a restored position until the first scroll. */
@Composable
internal fun ConversationListEntry(
    state: LazyListState,
    visible: Boolean,
    busy: Boolean,
    firstKey: Any?,
    userScrollCount: Int = 0,
) {
    if (!visible) return
    val visit = remember(state) { ListVisit() }
    LaunchedEffect(visit, state) {
        state.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) {
                visit.touched = true
            }
        }
    }
    SideEffect {
        if (userScrollCount > 0) visit.touched = true
        if (visit.touched || !busy || firstKey == null) return@SideEffect
        if (!visit.followed ||
            (firstKey != visit.head && state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0)
        ) {
            // Request before the next layout. A refresh may otherwise preserve the old first item by key.
            visit.followed = true
            visit.head = firstKey
            state.requestScrollToItem(0)
        }
    }
}
