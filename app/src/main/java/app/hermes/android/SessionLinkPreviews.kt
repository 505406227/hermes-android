package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

internal sealed interface LinkPreviewState {
    data object Loading : LinkPreviewState

    data class Ready(
        val data: ExternalIssuePreviewData,
    ) : LinkPreviewState

    data class Failed(
        val notice: String,
    ) : LinkPreviewState
}

/** Scoped to one real, visible conversation. There is no background scan or retry queue. */
internal class SessionLinkPreviews(
    private val api: Api,
    private val client: AnalyticsAndPreviewClient,
    private val scope: CoroutineScope,
    private val target: TaskLocation,
    private val tasks: TaskAccess,
    private val state: ChatState,
    private val unauthorized: (Int) -> Unit,
) {
    private val permits = Semaphore(2)
    private val results = mutableStateMapOf<String, LinkPreviewState>()
    private val history = state.current.historyEpoch

    private fun current(): Boolean = tasks.resolve(target) === state.current && history == state.current.historyEpoch

    val states: Map<String, LinkPreviewState>
        get() = if (current()) results else emptyMap()

    fun request(
        ref: ExternalPreviewRef,
        available: () -> Boolean,
    ) {
        val key = ref.cacheKey
        if (!current() || !available() || results[key] is LinkPreviewState.Loading) return
        val path =
            when (ref) {
                is ExternalPreviewRef.GitHubPr -> "/api/git/github-pr"
                is ExternalPreviewRef.LinearIssue -> "/api/linear/issue"
            }
        val service = api.services.rest(path, profile = target.owner.profile)
        val route = api.services.epochFor(service)

        fun guard() {
            if (!current() || !available() || route != api.services.epochFor(service)) {
                throw CancellationException("链接来源已改变")
            }
            api.services.requireRead(service, manual = true)
        }
        if (results.size >= 64 && key !in results) {
            results.entries
                .firstOrNull { it.value !is LinkPreviewState.Loading }
                ?.key
                ?.let { results.remove(it) }
        }
        if (!permits.tryAcquire()) {
            results[key] = LinkPreviewState.Failed("正在读取其他预览。请稍后重试。")
            return
        }
        results[key] = LinkPreviewState.Loading
        scope.launch {
            try {
                val data = client.fetchExternalPreview(target.owner.profile, ref, ::guard)
                guard()
                results[key] = LinkPreviewState.Ready(data)
            } catch (cancelled: CancellationException) {
                if (current()) results[key] = LinkPreviewState.Failed("已停止读取。请重试。")
                throw cancelled
            } catch (failure: Exception) {
                if (!current()) return@launch
                val notice =
                    when ((failure as? ApiException)?.httpCode) {
                        401 -> "请重新登录。"
                        403, 404 -> "Hermes 无法读取此链接。可在手机上打开。"
                        405, 501 -> "服务未提供预览。可在手机上打开。"
                        429 -> "请求过多。请稍后重试。"
                        else -> "未读到预览。可在手机上打开或稍后重试。"
                    }
                results[key] = LinkPreviewState.Failed(notice)
                if (failure is ApiException && failure.httpCode == 401) unauthorized(target.owner.login)
            } finally {
                permits.release()
            }
        }
    }
}

@Composable
internal fun rememberSessionLinkPreviews(
    runtime: RootAccountRuntime,
    analytics: AnalyticsAndPreviewClient,
    scope: CoroutineScope,
    timelineReading: TimelineReading,
    showVerifiedHistory: Boolean,
    session: SessionState,
    onUnauthorized: (Int) -> Unit,
): SessionLinkPreviews? {
    val taskAccess = runtime.taskAccess
    val linkTarget = if (showVerifiedHistory) taskAccess.locate(session) else null
    return remember(timelineReading, linkTarget?.owner, linkTarget?.sessionEpoch) {
        linkTarget?.let {
            SessionLinkPreviews(
                runtime.api,
                analytics,
                scope,
                it,
                taskAccess,
                runtime.state,
                onUnauthorized,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ExternalPreviewActions(
    ref: ExternalPreviewRef,
    state: LinkPreviewState?,
    request: ((ExternalPreviewRef) -> Unit)?,
    openPage: (String) -> Unit,
) {
    val context = LocalContext.current
    val label =
        remember(ref) {
            when (ref) {
                is ExternalPreviewRef.GitHubPr -> "${ref.owner}/${ref.repo} #${ref.number}"
                is ExternalPreviewRef.LinearIssue -> "${ref.workspace} · ${ref.identifier}"
            }
        }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (state is LinkPreviewState.Ready) {
            ExternalIssuePreviewPill(data = state.data, onOpenBrowser = openPage)
        }
        if (state is LinkPreviewState.Failed) {
            Text(
                state.notice,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow {
            if (request != null && state !is LinkPreviewState.Ready) {
                TextButton(onClick = { request(ref) }, enabled = state !is LinkPreviewState.Loading) {
                    Text(
                        when (state) {
                            LinkPreviewState.Loading -> "正在读取 $label"
                            is LinkPreviewState.Failed -> "重试预览 $label"
                            else -> "用 Hermes 预览 $label"
                        },
                    )
                }
            }
            HermesIconTouchButton(HermesIcon.Browser, "打开网页 $label", { openPage(ref.canonicalUrl) })
            HermesIconTouchButton(HermesIcon.Copy, "复制链接 $label", {
                copyPlainTextSilently(context, "链接", ref.canonicalUrl)
            })
            if (state is LinkPreviewState.Ready && request != null) {
                HermesIconTouchButton(HermesIcon.Refresh, "刷新预览 $label", { request(ref) })
            }
        }
    }
}
