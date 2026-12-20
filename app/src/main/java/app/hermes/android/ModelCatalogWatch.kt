package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first

/** A change carries no model data. Only an open picker may reread its own Bot's catalog. */
internal class ModelCatalogWatch(
    val changes: Flow<Long?>,
    val auth: Int,
    private val loading: () -> Boolean,
    val quota: PickerQuotaSource? = null,
    val quotaUnavailable: String? = null,
    private val isCurrent: (Long) -> Boolean,
) {
    suspend fun collect(reload: () -> Unit) {
        changes.collectLatest { generation ->
            if (generation == null) {
                reload()
                return@collectLatest
            }
            if (!isCurrent(generation)) return@collectLatest
            // A manifest can be replaced while the initial read still returns the old list.
            // Collapse repeated signals into a single follow-up, cancelled on dismissal.
            snapshotFlow { loading() }.first { !it }
            if (isCurrent(generation)) reload()
        }
    }
}

@Composable
internal fun WatchOpenModelCatalog(
    watch: ModelCatalogWatch?,
    reload: (() -> Unit)?,
) {
    if (watch == null || reload == null) return
    val latestReload by rememberUpdatedState(reload)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, watch.changes, watch.auth) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            watch.collect { latestReload() }
        }
    }
}
