package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
    val library: ModelLibrary? = null,
    val signals: RelaySignals? = null,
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

/** Shared by the Bot editor, session, draft and command palette. A stale picker cannot
 * write preferences into a reconnected profile, even when the Bot ID is reused. */
internal class ModelLibrary(
    private val preferences: BotProfilePreferences,
    val profile: String,
    private val permitted: () -> Boolean,
) {
    var favorites by mutableStateOf(preferences.favoriteModels(profile))
        private set
    var sort by mutableStateOf(preferences.modelCatalogSort(profile))
        private set
    var notice by mutableStateOf<String?>(null)
        private set

    fun current(): Boolean = permitted()

    fun toggle(key: String) {
        if (!permitted()) return
        val before = key in favorites
        favorites = preferences.toggleFavoriteKey(profile, key)
        notice =
            if (!before && key !in favorites) {
                "已收藏 $MAX_FAVORITE_MODELS 个模型。请先取消一个收藏。"
            } else {
                null
            }
    }

    fun sortBy(value: ModelCatalogSort) {
        if (!permitted()) return
        preferences.setModelCatalogSort(profile, value)
        sort = value
    }
}

internal data class RelaySignals(
    val monitor: RelayMonitor,
    val profile: String,
    val owner: ServiceAvailability,
    val access: PhoneProfileAccess,
)

/** Historical evidence, only while its row is visible. This label cannot disable
 * selection, trigger an inference, or infer reachability from a catalog read. */
@Composable
internal fun RelaySignals?.message(
    provider: String,
    model: String,
): String? {
    if (this == null || !access.current) return null
    val target =
        androidx.compose.runtime.remember(this, provider, model) {
            monitor.target(profile, provider, model)
        } ?: return null
    val status = rememberServiceState(owner, target)
    return if (access.current) status.inferenceNotice() else null
}

internal fun ServiceState.inferenceNotice(): String? =
    when (status) {
        ServiceStatus.AVAILABLE -> "最近收到模型回复"
        ServiceStatus.UNAVAILABLE ->
            when (issue) {
                ServiceIssue.RATE_LIMITED -> "请求过多。请稍后再试。"
                ServiceIssue.AUTHENTICATION -> "密钥被拒绝。请检查凭据。"
                ServiceIssue.PERMISSION -> "请核对模型权限。"
                ServiceIssue.SERVER -> "服务商暂时异常。请稍后再试。"
                ServiceIssue.TIMEOUT -> "上次响应超时。请先核对结果。"
                ServiceIssue.INTERRUPTED -> "上次响应中断。请先核对结果。"
                ServiceIssue.TLS -> "无法安全连接。请核对地址与证书。"
                ServiceIssue.DNS -> "找不到服务地址。请检查网络。"
                ServiceIssue.CONNECTION -> "无法连接模型服务。请检查网络。"
                ServiceIssue.UNSUPPORTED -> "请核对接口协议。"
                ServiceIssue.REJECTED -> "上次请求被拒绝。请核对模型设置。"
                else -> null
            }
        else -> null
    }
