package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

internal val sidebarPullReveal = 44.dp

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SessionSidebarRefresh(
    state: PullToRefreshState,
    refreshing: Boolean,
    palette: Palette,
    modifier: Modifier = Modifier,
) {
    val pulled by remember(state) { derivedStateOf { state.distanceFraction > 0.01f } }
    var keepProgressUntilHidden by remember { mutableStateOf(refreshing) }
    LaunchedEffect(refreshing, pulled) {
        when {
            refreshing -> keepProgressUntilHidden = true
            !pulled -> keepProgressUntilHidden = false
        }
    }
    if (!pulled && !refreshing) return

    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val showProgress = refreshing || keepProgressUntilHidden

    if (showProgress) {
        val description = stringResource(R.string.parity_sidebar_refreshing)
        if (reducedMotion) {
            PullToRefreshDefaults.IndicatorBox(
                state = state,
                isRefreshing = refreshing,
                modifier = modifier.size(40.dp),
                maxDistance = sidebarPullReveal - 2.dp,
                shape = CircleShape,
                containerColor = scheme.surfaceContainerHighest,
                elevation = 1.dp,
            ) {
                LoadingIndicator(
                    progress = { 0.5f },
                    modifier =
                        Modifier
                            .align(Alignment.Center)
                            .size(24.dp)
                            .semantics { contentDescription = description },
                    color = palette.accent,
                )
            }
        } else {
            PullToRefreshDefaults.LoadingIndicator(
                state = state,
                isRefreshing = refreshing,
                modifier = modifier.semantics { contentDescription = description },
                containerColor = scheme.surfaceContainerHighest,
                color = scheme.primary,
                elevation = 1.dp,
                maxDistance = sidebarPullReveal,
            )
        }
    } else {
        PullToRefreshDefaults.IndicatorBox(
            state = state,
            isRefreshing = false,
            modifier = modifier.widthIn(min = 144.dp).heightIn(min = 36.dp),
            maxDistance = sidebarPullReveal - 2.dp,
            shape = CircleShape,
            containerColor = scheme.surfaceContainerHighest,
            elevation = 0.dp,
        ) {
            Row(
                modifier =
                    Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .graphicsLayer { alpha = state.distanceFraction.coerceIn(0f, 1f) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                LoadingIndicator(
                    progress = { state.distanceFraction.coerceIn(0f, 1f) },
                    modifier = Modifier.size(18.dp),
                    color = scheme.primary,
                )
                Text(
                    text = stringResource(R.string.parity_sidebar_release),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                )
            }
        }
    }
}
