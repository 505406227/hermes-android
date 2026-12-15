package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.customActions
import kotlinx.coroutines.delay

/** A background read never pulls a spinner over content. A user pull can join a read in progress. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RefreshableContent(
    refreshing: Boolean,
    onRefresh: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val state = rememberPullToRefreshState()
    var requested by remember { mutableStateOf(false) }
    LaunchedEffect(requested, refreshing) {
        if (requested && !refreshing) {
            delay(160)
            requested = false
        }
    }
    fun refresh(): Boolean {
        if (requested || onRefresh == null) return false
        requested = true
        if (!refreshing) onRefresh()
        return true
    }
    Box(
        modifier
            .pullToRefresh(
                isRefreshing = requested, state = state, enabled = onRefresh != null,
                onRefresh = { refresh() },
            ).semantics {
                if (onRefresh != null) customActions = listOf(CustomAccessibilityAction("刷新", ::refresh))
            },
    ) {
        content()
        PullToRefreshDefaults.Indicator(
            state = state,
            isRefreshing = requested,
            modifier = Modifier.align(Alignment.TopCenter),
        )
    }
}
