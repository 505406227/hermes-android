package app.hermes.android

import android.content.SharedPreferences
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ParallelWorkspace(
    route: ParallelRoute,
    api: Api,
    prefs: SharedPreferences,
    onDismiss: () -> Unit,
    onOpenSession: (String) -> Unit,
    onSubmit: suspend (String, String, String) -> Boolean,
    onUnauthorized: () -> Unit,
    onOpenSource: (String, Long) -> Unit = { id, _ -> onOpenSession(id) },
    workScope: CoroutineScope? = null,
    gateway: NativeGateway = api.nativeGateway,
    cache: WorkspaceReadCache? = null,
    localHistory: (suspend (String) -> HistoryPage?)? = null,
    onReturnToSource: ((String, String) -> Boolean)? = null,
) {
    val backend = remember(api, gateway, gateway.authenticationGeneration) { api.parallelBackend(gateway) }
    val store = remember(prefs) { ParallelStore(prefs) }
    ParallelPanel(
        route,
        store,
        backend,
        onDismiss,
        onOpenSession,
        onSubmit,
        onUnauthorized,
        onOpenSource,
        workScope,
        cache,
        localHistory,
        onReturnToSource,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ParallelPanel(
    route: ParallelRoute,
    store: ParallelStore,
    backend: ParallelBackend,
    onDismiss: () -> Unit,
    onOpenSession: (String) -> Unit,
    onSubmit: suspend (String, String, String) -> Boolean,
    onUnauthorized: () -> Unit,
    onOpenSource: (String, Long) -> Unit,
    workScope: CoroutineScope? = null,
    cache: WorkspaceReadCache? = null,
    localHistory: (suspend (String) -> HistoryPage?)? = null,
    onReturnToSource: ((String, String) -> Boolean)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val pageScope = rememberCoroutineScope()
    val scope = workScope ?: pageScope
    val branches = remember(store, backend) { ParallelBranches(store, backend) }
    val local = remember(store) { runCatching { store.list() } }
    var selected by rememberSaveable(route) { mutableStateOf(local.getOrNull()?.let { planForRoute(route, it) }) }
    var initialGroupRead by rememberSaveable(route) { mutableStateOf(local.isSuccess) }
    var plans by remember(store) { mutableStateOf(local.getOrNull()) }
    var storageIssue by remember(store) { mutableStateOf(local.exceptionOrNull()?.let { parallelError(it) }) }
    var refresh by remember { mutableIntStateOf(0) }
    val failures = remember { mutableStateMapOf<String, String>() }
    val plan = plans?.firstOrNull { it.id == selected }

    fun back() {
        if (selected != null) selected = null else onDismiss()
    }

    fun failure(error: Exception): String {
        if (error is ApiException && error.httpCode == 401) onUnauthorized()
        return parallelError(error)
    }

    suspend fun reload() {
        plans = withContext(Dispatchers.IO) { store.list() }
        storageIssue = null
    }

    suspend fun runLane(
        group: ParallelPlan,
        entry: ParallelLane,
    ) {
        if (runningParallelLanes[entry.id] == true || entry.submitted) return
        runningParallelLanes[entry.id] = true
        failures.remove(entry.id)
        try {
            val ready = branches.prepare(group, entry.id)
            reload()
            if (!ready.direct && !ready.submitted) {
                if (!onSubmit(checkNotNull(ready.child), ready.question, ready.submissionId)) {
                    throw ParallelFailure("分支已保存，问题暂未交给会话。可以重试或打开方案查看。")
                }
                withContext(Dispatchers.IO) { store.changeLane(group.id, ready.id) { it.copy(submitted = true) } }
            }
            ready.child?.let { cache?.expireComparison(it, group.anchor, ready) }
            refresh++
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failures[entry.id] = failure(error)
        } finally {
            runningParallelLanes.remove(entry.id)
        }
        reload()
    }

    BackHandler(onBack = ::back)
    LaunchedEffect(route, plans) {
        val loaded = plans ?: return@LaunchedEffect
        if (route is ParallelRoute.Context && !initialGroupRead) {
            selected = planForRoute(route, loaded)
            initialGroupRead = true
        }
    }
    LaunchedEffect(store, refresh) {
        try {
            ParallelStore.changes.collect { reload() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            storageIssue = failure(error)
        }
    }

    Column(Modifier.fillMaxSize().background(scheme.surface)) {
        HermesPageTopBar(if (plan != null) "方案对照" else "已有分支", ::back) {
            TextButton(onClick = { refresh++ }) { Text("刷新") }
        }
        val libraryScroll = rememberScrollState()
        val scroll = if (selected != null) key(selected) { rememberScrollState() } else libraryScroll
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            storageIssue?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Danger) }
            when {
                plans == null ->
                    if (storageIssue == null) {
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = 0, count = 1)
                                    .padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (!reducedMotion) LoadingIndicator(Modifier.size(20.dp))
                            Text("正在读取方案…", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                plan != null ->
                    ParallelComparison(
                        plan,
                        backend,
                        refresh,
                        failures,
                        runningParallelLanes,
                        onRetry = { entry ->
                            scope.launch {
                                try {
                                    runLane(plan, entry)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    storageIssue = failure(error)
                                }
                            }
                        },
                        onOpenSession = onOpenSession,
                        onOpenSource = onOpenSource,
                        onUnauthorized = onUnauthorized,
                        confirmForkSnapshot = store::confirmForkSnapshot,
                        cache = cache,
                        localHistory = localHistory,
                        onReturnToSource = onReturnToSource,
                    )
                else -> ParallelLibrary(plans.orEmpty()) { selected = it.id }
            }
        }
    }
}

// Mutated on the main thread. A launch outlives its panel while two views may address the same lane.
private val runningParallelLanes = mutableStateMapOf<String, Boolean>()

private fun planForRoute(
    route: ParallelRoute,
    plans: List<ParallelPlan>,
): String? {
    if (route !is ParallelRoute.Context) return null
    val child = plans.firstOrNull { group -> group.lanes.any { it.child == route.sessionId } }
    val parent =
        plans.singleOrNull { group ->
            group.anchor.sessionId == route.sessionId ||
                group.lanes.any { it.fence?.sessionId == route.sessionId }
        }
    return (child ?: parent)?.id
}
