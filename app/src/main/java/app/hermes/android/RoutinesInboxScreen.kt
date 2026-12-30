package app.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class RoutinesInboxFilter(
    val label: String,
) {
    ALL("全部"),
    UNREAD("未读"),
}

internal fun filterRoutinesInboxItems(
    items: List<RoutinesInboxItem>,
    filter: RoutinesInboxFilter,
): List<RoutinesInboxItem> {
    val deduped = deduplicateRoutinesInboxItems(items)
    return when (filter) {
        RoutinesInboxFilter.ALL -> deduped
        RoutinesInboxFilter.UNREAD -> deduped.filter { it.unread && !it.running }
    }
}

internal fun routinesInboxEmptyMessage(filter: RoutinesInboxFilter): String =
    when (filter) {
        RoutinesInboxFilter.ALL -> "还没有定时任务投递的结果"
        RoutinesInboxFilter.UNREAD -> "全部结果都已读完"
    }

internal const val ROUTINE_EMPTY_BODY_NOTICE = "本次定时运行没有生成正文内容。"

internal sealed interface RoutineInboxBodyResult {
    data class Content(
        val text: String,
    ) : RoutineInboxBodyResult

    data object Empty : RoutineInboxBodyResult
}

internal fun routineInboxBodyKey(
    profile: String,
    sessionId: String,
): String = "$profile\u0000$sessionId"

internal fun isRoutineInboxBodyDenied(
    profile: String,
    sessionId: String,
    deniedBodyKeys: Set<String>,
): Boolean =
    routineInboxBodyKey(profile, sessionId) in deniedBodyKeys ||
        "$profile:$sessionId" in deniedBodyKeys

internal fun updateDeniedBodyKeys(
    current: Set<String>,
    profile: String,
    sessionId: String,
    denied: Boolean,
): Set<String> {
    val key = routineInboxBodyKey(profile, sessionId)
    val altKey = "$profile:$sessionId"
    return if (denied) {
        current + key
    } else {
        current - key - altKey
    }
}

internal fun isRoutineInboxBodyEmpty(
    profile: String,
    sessionId: String,
    emptyBodyKeys: Set<String>,
): Boolean =
    routineInboxBodyKey(profile, sessionId) in emptyBodyKeys ||
        "$profile:$sessionId" in emptyBodyKeys

internal fun updateEmptyBodyKeys(
    current: Set<String>,
    profile: String,
    sessionId: String,
    empty: Boolean,
): Set<String> {
    val key = routineInboxBodyKey(profile, sessionId)
    val altKey = "$profile:$sessionId"
    return if (empty) {
        current + key
    } else {
        current - key - altKey
    }
}

internal fun resolveInboxListPreview(
    item: RoutinesInboxItem,
    denied: Boolean,
    emptyBody: Boolean,
): String =
    when {
        denied -> "当前账号无权查看此定时任务正文"
        emptyBody && !item.running -> ROUTINE_EMPTY_BODY_NOTICE
        else -> item.preview.trim().ifBlank { if (item.running) "任务正在执行中…" else "点击查看完整结果" }
    }

internal class RoutinesInboxReadTracker {
    private val inFlightKeys = linkedSetOf<String>()
    private val acknowledgedKeys = linkedSetOf<String>()

    private fun keyFor(item: RoutinesInboxItem): String =
        taskKey(item.profile, item.sessionId, item.jobId.trim(), item.deliveredAtEpochSec.toString())

    fun hasAcknowledged(item: RoutinesInboxItem): Boolean = keyFor(item) in acknowledgedKeys

    fun isInFlight(item: RoutinesInboxItem): Boolean = keyFor(item) in inFlightKeys

    fun shouldTriggerMarkRead(
        inDetail: Boolean,
        item: RoutinesInboxItem,
        bodyMeasured: Boolean,
        isResumed: Boolean,
        online: Boolean = true,
        bodyReady: Boolean = true,
    ): Boolean {
        if (!inDetail) return false
        if (item.running) return false
        if (!item.unread) return false
        if (!online) return false
        if (!bodyMeasured || !bodyReady || !isResumed) return false
        val key = keyFor(item)
        return key !in acknowledgedKeys && key !in inFlightKeys
    }

    fun tryAcquireMarkRead(
        inDetail: Boolean,
        item: RoutinesInboxItem,
        bodyMeasured: Boolean,
        isResumed: Boolean,
        online: Boolean = true,
        bodyReady: Boolean = true,
    ): Boolean {
        if (!shouldTriggerMarkRead(inDetail, item, bodyMeasured, isResumed, online = online, bodyReady = bodyReady)) return false
        return inFlightKeys.add(keyFor(item))
    }

    fun finishMarkRead(
        item: RoutinesInboxItem,
        succeeded: Boolean,
    ) {
        val key = keyFor(item)
        inFlightKeys.remove(key)
        if (succeeded) acknowledgedKeys.add(key)
    }

    suspend fun runMarkReadIfEligible(
        inDetail: Boolean,
        item: RoutinesInboxItem,
        bodyMeasured: Boolean,
        isResumed: Boolean,
        online: Boolean = true,
        bodyReady: Boolean = true,
        onMarkRead: suspend (RoutinesInboxItem) -> Result<Unit>,
    ): Boolean {
        if (!tryAcquireMarkRead(inDetail, item, bodyMeasured, isResumed, online = online, bodyReady = bodyReady)) return false
        var succeeded = false
        try {
            val outcome = onMarkRead(item)
            succeeded = outcome.isSuccess
            return succeeded
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            finishMarkRead(item, succeeded = succeeded)
        }
    }

    fun clear() {
        inFlightKeys.clear()
        acknowledgedKeys.clear()
    }
}

@Immutable
internal data class RoutinesInboxReplyState(
    val draft: String = "",
    val sending: Boolean = false,
    val error: String? = null,
)

internal fun canEditInboxReply(
    item: RoutinesInboxItem,
    state: RoutinesInboxReplyState,
): Boolean = !item.running && !state.sending

internal fun canSubmitInboxReply(
    item: RoutinesInboxItem,
    state: RoutinesInboxReplyState,
    online: Boolean,
    hasReplyHandler: Boolean,
): Boolean = !item.running && !state.sending && online && hasReplyHandler && state.draft.trim().isNotEmpty()

internal class InboxReplySubmitGuard {
    var inFlight: Boolean = false
        private set
    private var nextToken: Int = 0
    var activeToken: Int = 0
        private set

    fun tryAcquire(): Int? {
        if (inFlight) return null
        inFlight = true
        val token = ++nextToken
        activeToken = token
        return token
    }

    fun isActive(token: Int): Boolean = inFlight && activeToken == token

    fun release(token: Int) {
        if (activeToken == token) {
            inFlight = false
        }
    }
}

private class ActiveDetailHolder {
    var active: Boolean = true
}

internal fun inboxReplyPlaceholder(item: RoutinesInboxItem): String =
    if (item.running) {
        "定时任务仍在运行，完成后可转到聊天续写"
    } else {
        "输入回复，转到聊天续写…"
    }

internal fun beginInboxReplySubmit(
    item: RoutinesInboxItem,
    state: RoutinesInboxReplyState,
    online: Boolean,
): RoutinesInboxReplyState =
    when {
        item.running -> state.copy(sending = false, error = "定时任务仍在运行，完成后可转到聊天续写")
        state.sending -> state
        state.draft.trim().isEmpty() -> state
        !online -> state.copy(sending = false, error = "当前离线，草稿已保留，联网后可转到聊天续写")
        else -> state.copy(sending = true, error = null)
    }

internal fun updateInboxReplyDraft(
    item: RoutinesInboxItem,
    state: RoutinesInboxReplyState,
    nextDraft: String,
    saveReplyDraft: (String, String, String) -> Unit,
): RoutinesInboxReplyState {
    saveReplyDraft(item.profile, item.sessionId, nextDraft)
    return state.copy(draft = nextDraft, error = null)
}

@Immutable
internal data class RoutinesInboxBodyState(
    val loadedBody: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val denied: Boolean = false,
    val suppressPreview: Boolean = false,
    val emptyBody: Boolean = false,
)

internal fun initialInboxBodyState(
    initiallyDenied: Boolean,
    hasLoader: Boolean,
    initiallyEmpty: Boolean = false,
): RoutinesInboxBodyState =
    RoutinesInboxBodyState(
        loadedBody = null,
        loading = hasLoader,
        error = if (initiallyDenied) "当前账号无权查看此定时任务正文" else null,
        denied = initiallyDenied,
        suppressPreview = initiallyDenied || initiallyEmpty,
        emptyBody = !initiallyDenied && initiallyEmpty,
    )

internal fun beginInboxBodyLoad(state: RoutinesInboxBodyState): RoutinesInboxBodyState =
    state.copy(
        loading = true,
        error = null,
    )

internal fun finishInboxBodyLoadResult(
    state: RoutinesInboxBodyState,
    result: Result<RoutineInboxBodyResult>,
): RoutinesInboxBodyState =
    result.fold(
        onSuccess = { body ->
            when (body) {
                RoutineInboxBodyResult.Empty ->
                    RoutinesInboxBodyState(
                        loadedBody = null,
                        loading = false,
                        error = null,
                        denied = false,
                        suppressPreview = true,
                        emptyBody = true,
                    )
                is RoutineInboxBodyResult.Content -> {
                    val empty = body.text.isBlank()
                    RoutinesInboxBodyState(
                        loadedBody = if (empty) null else body.text,
                        loading = false,
                        error = null,
                        denied = false,
                        suppressPreview = empty,
                        emptyBody = empty,
                    )
                }
            }
        },
        onFailure = { failure ->
            if (isInboxBodyAuthOrPermissionFailure(failure)) {
                RoutinesInboxBodyState(
                    loadedBody = null,
                    loading = false,
                    error = failure.message?.takeIf { it.isNotBlank() } ?: "当前账号无权查看此定时任务正文",
                    denied = true,
                    suppressPreview = true,
                    emptyBody = false,
                )
            } else {
                state.copy(
                    loading = false,
                    error =
                        failure.message?.takeIf { it.isNotBlank() }
                            ?: if (state.denied) "当前账号无权查看此定时任务正文" else "完整正文加载失败，请重试",
                    suppressPreview = true,
                )
            }
        },
    )

internal fun resolveInboxDetailBody(
    loadedBody: String?,
    preview: String,
    running: Boolean,
    denied: Boolean,
    failed: Boolean = false,
    emptyBody: Boolean = false,
): String =
    when {
        denied -> "当前账号无权查看此定时任务正文。"
        emptyBody && !running -> ROUTINE_EMPTY_BODY_NOTICE
        !loadedBody.isNullOrBlank() -> loadedBody
        failed -> "完整正文加载失败，请稍后重试。"
        preview.trim().isNotBlank() -> preview.trim()
        running -> "该定时任务正在运行，完成后将展示完整结果。"
        else -> "本次定时任务暂无可展示正文。"
    }

internal fun resolveInboxShareableBody(
    bodyState: RoutinesInboxBodyState,
    preview: String,
): String? =
    when {
        bodyState.denied || bodyState.emptyBody || bodyState.suppressPreview -> null
        !bodyState.error.isNullOrBlank() -> null
        !bodyState.loadedBody.isNullOrBlank() -> bodyState.loadedBody
        bodyState.loading -> null
        preview.isNotBlank() -> preview
        else -> null
    }

internal fun isInboxBodyAuthOrPermissionFailure(failure: Throwable): Boolean =
    (failure is ApiException && failure.httpCode in setOf(401, 403, 404)) ||
        (
            failure is NativeGatewayRpcException &&
                (failure.code == 4003 || failure.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found"))
        )

internal fun finishInboxReplySubmit(
    state: RoutinesInboxReplyState,
    result: Result<Unit>,
    item: RoutinesInboxItem? = null,
    clearReplyDraft: (String, String) -> Unit = { _, _ -> },
    currentItem: RoutinesInboxItem? = item,
    submittedDraft: String? = null,
    isCurrentTarget: Boolean = true,
): RoutinesInboxReplyState {
    if (!isCurrentTarget) return state
    if (item != null && currentItem != null && (item.profile != currentItem.profile || item.sessionId != currentItem.sessionId)) {
        return state
    }
    return result.fold(
        onSuccess = {
            if (submittedDraft != null && state.draft != submittedDraft) {
                state.copy(sending = false, error = null)
            } else {
                if (item != null) clearReplyDraft(item.profile, item.sessionId)
                RoutinesInboxReplyState(draft = "", sending = false, error = null)
            }
        },
        onFailure = { failure ->
            state.copy(
                sending = false,
                error = failure.message?.takeIf { it.isNotBlank() } ?: ROUTINE_CONTINUE_FAILED_MESSAGE,
            )
        },
    )
}

internal fun formatInboxTimestamp(
    epochSec: Long,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    if (epochSec !in 1L..MAX_SAFE_INBOX_EPOCH_SEC) return ""
    return runCatching {
        val instant = Instant.ofEpochSecond(epochSec)
        val elapsed = Duration.between(instant, now)
        if (!elapsed.isNegative) {
            val minutes = elapsed.toMinutes()
            if (minutes < 1L) return@runCatching "刚刚"
            if (minutes < 60L) return@runCatching "${minutes}分钟前"
        }
        val local = instant.atZone(zone)
        val today = now.atZone(zone)
        val pattern =
            when {
                local.toLocalDate() == today.toLocalDate() -> "HH:mm"
                local.year == today.year -> "MM-dd HH:mm"
                else -> "yyyy-MM-dd HH:mm"
            }
        DateTimeFormatter.ofPattern(pattern).withZone(zone).format(instant)
    }.getOrDefault("")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RoutinesInboxScreen(
    snapshot: RoutinesInboxSnapshot,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    p: Palette = LocalPalette.current,
    online: Boolean = true,
    showProfileBadge: Boolean = false,
    profileLabels: Map<String, String> = emptyMap(),
    avatars: Map<String, Bitmap> = emptyMap(),
    loadBodyResult: (suspend (RoutinesInboxItem) -> Result<RoutineInboxBodyResult>)? = null,
    onMarkRead: (suspend (RoutinesInboxItem) -> Result<Unit>)? = null,
    onReplyAndContinue: (suspend (RoutinesInboxItem, String) -> Result<Unit>)? = null,
    loadReplyDraft: (String, String) -> String = { _, _ -> "" },
    saveReplyDraft: (String, String, String) -> Unit = { _, _, _ -> },
    clearReplyDraft: (String, String) -> Unit = { _, _ -> },
    deniedBodyKeys: Set<String> = emptySet(),
    onBodyDeniedChanged: (profile: String, sessionId: String, denied: Boolean) -> Unit = { _, _, _ -> },
    emptyBodyKeys: Set<String> = emptySet(),
    onBodyEmptyChanged: (profile: String, sessionId: String, empty: Boolean) -> Unit = { _, _, _ -> },
    isSplitSecondary: Boolean = false,
    authGeneration: Int? = null,
) {
    var filterName by rememberSaveable { mutableStateOf(RoutinesInboxFilter.ALL.name) }
    var selectedSessionId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedProfile by rememberSaveable { mutableStateOf<String?>(null) }
    val readTracker = remember { RoutinesInboxReadTracker() }
    var localDeniedBodyKeys by remember { mutableStateOf(emptySet<String>()) }
    var localEmptyBodyKeys by remember { mutableStateOf(emptySet<String>()) }
    val effectiveDeniedBodyKeys = remember(deniedBodyKeys, localDeniedBodyKeys) { deniedBodyKeys + localDeniedBodyKeys }
    val effectiveEmptyBodyKeys = remember(emptyBodyKeys, localEmptyBodyKeys) { emptyBodyKeys + localEmptyBodyKeys }
    val filter = RoutinesInboxFilter.valueOf(filterName)
    val dedupedItems = remember(snapshot.items) { deduplicateRoutinesInboxItems(snapshot.items) }
    val selectedItem =
        remember(dedupedItems, selectedSessionId, selectedProfile) {
            selectedSessionId?.let { sid ->
                dedupedItems.firstOrNull {
                    it.sessionId == sid && (selectedProfile == null || it.profile == selectedProfile)
                }
            }
        }

    if (selectedItem != null) {
        RoutinesInboxDetailScreen(
            item = selectedItem,
            p = p,
            online = online,
            profileLabel = profileLabels[selectedItem.profile]?.takeIf { it.isNotBlank() } ?: selectedItem.profile,
            avatar = avatars[selectedItem.profile],
            readTracker = readTracker,
            loadBodyResult = loadBodyResult,
            onMarkRead = onMarkRead,
            onReplyAndContinue = onReplyAndContinue,
            loadReplyDraft = loadReplyDraft,
            saveReplyDraft = saveReplyDraft,
            clearReplyDraft = clearReplyDraft,
            initiallyDenied = isRoutineInboxBodyDenied(selectedItem.profile, selectedItem.sessionId, effectiveDeniedBodyKeys),
            onBodyDeniedChanged = { profile, sessionId, denied ->
                localDeniedBodyKeys = updateDeniedBodyKeys(localDeniedBodyKeys, profile, sessionId, denied)
                onBodyDeniedChanged(profile, sessionId, denied)
            },
            initiallyEmpty = isRoutineInboxBodyEmpty(selectedItem.profile, selectedItem.sessionId, effectiveEmptyBodyKeys),
            onBodyEmptyChanged = { profile, sessionId, empty ->
                localEmptyBodyKeys = updateEmptyBodyKeys(localEmptyBodyKeys, profile, sessionId, empty)
                onBodyEmptyChanged(profile, sessionId, empty)
            },
            onBack = {
                selectedSessionId = null
                selectedProfile = null
            },
            isSplitSecondary = isSplitSecondary,
            authGeneration = authGeneration,
            modifier = modifier,
        )
        return
    }

    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val reducedMotion = rememberReducedMotion()
    var userRefreshing by remember { mutableStateOf(false) }
    LaunchedEffect(userRefreshing, snapshot.loading) {
        if (userRefreshing && !snapshot.loading) {
            kotlinx.coroutines.delay(300L)
            userRefreshing = false
        }
    }
    val visibleItems = remember(dedupedItems, filter) { filterRoutinesInboxItems(dedupedItems, filter) }
    val runningMarkedUnread = remember(snapshot.items) { snapshot.items.count { it.running && it.unread } }
    val visibleUnreadCount = remember(dedupedItems) { dedupedItems.count { it.unread && !it.running } }
    val unreadBadgeCount = maxOf((snapshot.unreadCount - runningMarkedUnread).coerceAtLeast(0), visibleUnreadCount)

    if (!isSplitSecondary) {
        BackHandler(onBack = onBack)
    }

    Column(
        modifier = modifier.fillMaxSize().background(scheme.surface),
    ) {
        if (!isSplitSecondary) {
            HermesPageTopBar(
                title = "定时收件箱",
                onBack = onBack,
            )
        }
        Box(Modifier.fillMaxWidth().height(6.dp), contentAlignment = Alignment.Center) {
            if (snapshot.loading && visibleItems.isNotEmpty() && !userRefreshing) {
                if (reducedMotion) {
                    LinearProgressIndicator(
                        Modifier.fillMaxWidth(),
                        trackColor = scheme.surfaceContainerHighest,
                    )
                } else {
                    LinearWavyProgressIndicator(
                        Modifier.fillMaxWidth(),
                        trackColor = scheme.surfaceContainerHighest,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HermesFilterChip(
                label = RoutinesInboxFilter.ALL.label,
                selected = filter == RoutinesInboxFilter.ALL,
                onClick = { filterName = RoutinesInboxFilter.ALL.name },
            )
            HermesFilterChip(
                label = if (unreadBadgeCount > 0) "未读 ($unreadBadgeCount)" else "未读",
                selected = filter == RoutinesInboxFilter.UNREAD,
                onClick = { filterName = RoutinesInboxFilter.UNREAD.name },
            )
        }

        PullToRefreshBox(
            isRefreshing = userRefreshing && snapshot.loading,
            onRefresh = {
                userRefreshing = true
                onRefresh()
            },
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
            ) {
                if (!online) {
                    item(key = "offline-notice") {
                        SettingsNoticeCard(
                            text = "当前离线，联网后可刷新定时收件箱。",
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                }
                if (!snapshot.error.isNullOrBlank()) {
                    item(key = "error-notice") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SettingsNoticeCard(
                                text = snapshot.error,
                                tone = HermesBadgeTone.Danger,
                            )
                            OutlinedButton(
                                onClick = onRefresh,
                                enabled = !snapshot.loading,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("重试")
                            }
                        }
                    }
                }
                if (snapshot.loading && visibleItems.isEmpty()) {
                    item(key = "loading-card") {
                        HermesShimmerList(
                            count = 4,
                            lines = 2,
                            showLeadingCircle = showProfileBadge,
                        )
                    }
                } else if (visibleItems.isEmpty()) {
                    item(key = "empty-card") {
                        HermesEmptyState(
                            icon = HermesIcon.Inbox,
                            title = routinesInboxEmptyMessage(filter),
                            description =
                                if (filter == RoutinesInboxFilter.ALL) {
                                    "定时任务运行完成后，结果会投递到这里"
                                } else {
                                    "可以切回「全部」查看历史投递"
                                },
                        )
                    }
                } else {
                    itemsIndexed(
                        items = visibleItems,
                        key = { _, item -> "${item.profile}:${item.sessionId}" },
                    ) { index, item ->
                        val botLabel = profileLabels[item.profile]?.takeIf { it.isNotBlank() } ?: item.profile
                        val stateLabel =
                            when {
                                item.running -> "运行中"
                                item.unread -> "未读"
                                else -> "已读"
                            }
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = index, count = visibleItems.size)
                                    .heightIn(min = 68.dp)
                                    .testTag("routines-inbox-item-${item.profile}-${item.sessionId}")
                                    .clickable(
                                        role = Role.Button,
                                        onClickLabel = if (item.running) "查看运行进度" else "查看定时结果",
                                    ) {
                                        selectedSessionId = item.sessionId
                                        selectedProfile = item.profile
                                    }.semantics(mergeDescendants = true) {
                                        stateDescription = stateLabel
                                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (item.unread && !item.running) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(scheme.primary),
                                    )
                                }
                                Text(
                                    text = item.jobName.ifBlank { "定时任务结果" },
                                    modifier = Modifier.weight(1f),
                                    color = scheme.onSurface,
                                    style = if (item.unread) typography.titleSmallEmphasized else typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.running) {
                                    HermesTonalBadge(text = "运行中", tone = HermesBadgeTone.Waiting, tabular = false)
                                }
                                val timeText = formatInboxTimestamp(item.deliveredAtEpochSec)
                                if (timeText.isNotEmpty()) {
                                    Text(
                                        text = timeText,
                                        color = scheme.onSurfaceVariant,
                                        style = typography.labelSmall.tabular(),
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (showProfileBadge && botLabel.isNotBlank()) {
                                    BotAvatar(bitmap = avatars[item.profile], size = 18.dp, botKey = item.profile)
                                    HermesTonalBadge(text = botLabel, tone = HermesBadgeTone.Secondary, tabular = false)
                                }
                                val bodyDenied = isRoutineInboxBodyDenied(item.profile, item.sessionId, effectiveDeniedBodyKeys)
                                val bodyEmpty = isRoutineInboxBodyEmpty(item.profile, item.sessionId, effectiveEmptyBodyKeys)
                                Text(
                                    text = resolveInboxListPreview(item = item, denied = bodyDenied, emptyBody = bodyEmpty),
                                    modifier = Modifier.weight(1f),
                                    color = scheme.onSurfaceVariant,
                                    style = typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun RoutinesInboxDetailScreen(
    item: RoutinesInboxItem,
    p: Palette,
    online: Boolean,
    profileLabel: String,
    avatar: Bitmap?,
    readTracker: RoutinesInboxReadTracker,
    loadBodyResult: (suspend (RoutinesInboxItem) -> Result<RoutineInboxBodyResult>)? = null,
    onMarkRead: (suspend (RoutinesInboxItem) -> Result<Unit>)? = null,
    onReplyAndContinue: (suspend (RoutinesInboxItem, String) -> Result<Unit>)? = null,
    loadReplyDraft: (String, String) -> String = { _, _ -> "" },
    saveReplyDraft: (String, String, String) -> Unit = { _, _, _ -> },
    clearReplyDraft: (String, String) -> Unit = { _, _ -> },
    initiallyDenied: Boolean = false,
    onBodyDeniedChanged: (profile: String, sessionId: String, denied: Boolean) -> Unit = { _, _, _ -> },
    initiallyEmpty: Boolean = false,
    onBodyEmptyChanged: (profile: String, sessionId: String, empty: Boolean) -> Unit = { _, _, _ -> },
    onBack: () -> Unit,
    isSplitSecondary: Boolean = false,
    authGeneration: Int? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val owner = LocalActivity.current as? LifecycleOwner
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val reducedMotion = rememberReducedMotion()

    var bodyState by remember(item.profile, item.sessionId) {
        mutableStateOf(
            initialInboxBodyState(
                initiallyDenied = initiallyDenied,
                hasLoader = loadBodyResult != null,
                initiallyEmpty = initiallyEmpty,
            ),
        )
    }
    var reloadNonce by remember(item.profile, item.sessionId) { mutableIntStateOf(0) }
    var containerMeasured by remember(item.profile, item.sessionId) { mutableStateOf(false) }
    var markReadError by remember(item.profile, item.sessionId, item.deliveredAtEpochSec, item.running) {
        mutableStateOf<String?>(null)
    }
    var markReadBusy by remember(item.profile, item.sessionId, item.deliveredAtEpochSec, item.running) {
        mutableStateOf(false)
    }

    var replyState by remember(item.profile, item.sessionId, authGeneration) {
        mutableStateOf(RoutinesInboxReplyState(draft = loadReplyDraft(item.profile, item.sessionId)))
    }
    val submitGuard = remember(item.profile, item.sessionId, authGeneration) { InboxReplySubmitGuard() }
    val activeHolder = remember(item.profile, item.sessionId, authGeneration) { ActiveDetailHolder() }
    DisposableEffect(item.profile, item.sessionId, authGeneration) {
        activeHolder.active = true
        onDispose { activeHolder.active = false }
    }
    val latestMarkRead by rememberUpdatedState(onMarkRead)
    val latestItem by rememberUpdatedState(item)
    val latestAuthGeneration by rememberUpdatedState(authGeneration)
    val latestSaveReplyDraft by rememberUpdatedState(saveReplyDraft)
    val latestClearReplyDraft by rememberUpdatedState(clearReplyDraft)
    val latestOnBodyDeniedChanged by rememberUpdatedState(onBodyDeniedChanged)
    val latestOnBodyEmptyChanged by rememberUpdatedState(onBodyEmptyChanged)

    LaunchedEffect(item.profile, item.sessionId, initiallyDenied) {
        if (initiallyDenied && !bodyState.denied) {
            bodyState =
                bodyState.copy(
                    loadedBody = null,
                    error = bodyState.error ?: "当前账号无权查看此定时任务正文",
                    denied = true,
                    suppressPreview = true,
                    emptyBody = false,
                )
        }
    }

    LaunchedEffect(item.profile, item.sessionId, initiallyEmpty, item.running) {
        if (initiallyEmpty && !item.running && !bodyState.denied && !bodyState.emptyBody) {
            bodyState =
                bodyState.copy(
                    loadedBody = null,
                    suppressPreview = true,
                    emptyBody = true,
                )
        }
    }

    LaunchedEffect(item.profile, item.sessionId, item.running, item.deliveredAtEpochSec, loadBodyResult, reloadNonce) {
        val loader = loadBodyResult
        if (loader == null) {
            bodyState = bodyState.copy(loading = false)
            return@LaunchedEffect
        }
        bodyState = beginInboxBodyLoad(bodyState)
        val outcome =
            try {
                loader(item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        val nextState = finishInboxBodyLoadResult(bodyState, outcome)
        bodyState =
            if (item.running && nextState.emptyBody) {
                nextState.copy(emptyBody = false, suppressPreview = false)
            } else {
                nextState
            }
        if (outcome.isSuccess) {
            latestOnBodyDeniedChanged(item.profile, item.sessionId, false)
            if (!item.running) {
                latestOnBodyEmptyChanged(item.profile, item.sessionId, nextState.emptyBody)
            }
        } else if (nextState.denied) {
            latestOnBodyEmptyChanged(item.profile, item.sessionId, false)
            latestOnBodyDeniedChanged(item.profile, item.sessionId, true)
        }
    }

    val bodyReadyForRead =
        !item.running &&
            online &&
            containerMeasured &&
            !bodyState.denied &&
            !bodyState.loading &&
            bodyState.error.isNullOrBlank()

    suspend fun acknowledgeCurrentRead() {
        val current = latestItem
        val callback = latestMarkRead ?: return
        if (!readTracker.shouldTriggerMarkRead(
                inDetail = true,
                item = current,
                bodyMeasured = containerMeasured,
                isResumed = true,
                online = online,
                bodyReady = !bodyState.denied && !bodyState.loading && bodyState.error.isNullOrBlank(),
            )
        ) {
            return
        }
        markReadBusy = true
        markReadError = null
        var failureMessage: String? = null
        try {
            val ok =
                readTracker.runMarkReadIfEligible(
                    inDetail = true,
                    item = current,
                    bodyMeasured = containerMeasured,
                    isResumed = true,
                    online = online,
                    bodyReady = !bodyState.denied && !bodyState.loading && bodyState.error.isNullOrBlank(),
                ) { target ->
                    val outcome =
                        try {
                            callback(target)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (err: Exception) {
                            Result.failure(err)
                        }
                    outcome.exceptionOrNull()?.let { err ->
                        failureMessage = err.message?.takeIf(String::isNotBlank) ?: "未确认已读状态，可手动重试"
                    }
                    outcome
                }
            if (!ok && failureMessage != null) {
                markReadError = failureMessage
            }
        } finally {
            markReadBusy = false
        }
    }

    LaunchedEffect(
        item.profile,
        item.sessionId,
        item.jobId,
        item.deliveredAtEpochSec,
        item.running,
        item.unread,
        online,
        bodyReadyForRead,
        owner,
    ) {
        if (!bodyReadyForRead || !item.unread) return@LaunchedEffect
        if (owner == null) {
            acknowledgeCurrentRead()
        } else {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                acknowledgeCurrentRead()
            }
        }
    }

    val effectiveBody =
        resolveInboxDetailBody(
            loadedBody = bodyState.loadedBody,
            preview = item.preview,
            running = item.running,
            denied = bodyState.denied,
            failed = !bodyState.error.isNullOrBlank() || (bodyState.suppressPreview && !bodyState.emptyBody),
            emptyBody = bodyState.emptyBody,
        )
    val shareableBody =
        resolveInboxShareableBody(
            bodyState = bodyState,
            preview = item.preview,
        )

    BackHandler(onBack = { if (!replyState.sending) onBack() })

    Column(
        modifier = modifier.fillMaxSize().background(scheme.surface),
    ) {
        if (!isSplitSecondary) {
            HermesPageTopBar(
                title = item.jobName.ifBlank { "定时结果详情" },
                onBack = onBack,
                backEnabled = !replyState.sending,
            ) {
                ListeningAction(
                    body = shareableBody.orEmpty(),
                    title = item.jobName,
                    profile = item.profile,
                    jobId = item.jobId,
                    session = item.sessionId,
                )
                IconButton(
                    onClick = { shareableBody?.let { copyInboxText(context, it) } },
                    enabled = shareableBody != null,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_reply_copy),
                        contentDescription = "复制正文",
                        modifier = Modifier.size(20.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = { shareableBody?.let { shareInboxText(context, item.jobName, it) } },
                    enabled = shareableBody != null,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_share),
                        contentDescription = "分享正文",
                        modifier = Modifier.size(20.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                HermesButton(
                    text = "返回列表",
                    onClick = onBack,
                    style = HermesButtonStyle.Text,
                    leadingIcon = AppIconName.Back,
                    enabled = !replyState.sending,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ListeningAction(
                        body = shareableBody.orEmpty(),
                        title = item.jobName,
                        profile = item.profile,
                        jobId = item.jobId,
                        session = item.sessionId,
                    )
                    HermesIconButton(
                        icon = AppIconName.Copy,
                        contentDescription = "复制正文",
                        compact = true,
                        enabled = shareableBody != null,
                        onClick = { shareableBody?.let { copyInboxText(context, it) } },
                    )
                    HermesIconButton(
                        icon = AppIconName.Share,
                        contentDescription = "分享正文",
                        compact = true,
                        enabled = shareableBody != null,
                        onClick = { shareableBody?.let { shareInboxText(context, item.jobName, it) } },
                    )
                }
            }
        }

        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val statusBadge =
                when {
                    item.running -> "运行中" to HermesBadgeTone.Waiting
                    item.unread -> "未读" to HermesBadgeTone.Primary
                    else -> "已读" to HermesBadgeTone.Neutral
                }
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .testTag("routines-inbox-detail-status")
                        .semantics(mergeDescendants = true) {
                            stateDescription = statusBadge.first
                        }.padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BotAvatar(bitmap = avatar, size = 34.dp, botKey = item.profile)
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = profileLabel.ifBlank { item.profile },
                        color = scheme.onSurface,
                        style = typography.titleSmallEmphasized,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val timeText = formatInboxTimestamp(item.deliveredAtEpochSec)
                    if (timeText.isNotEmpty()) {
                        Text(
                            text = timeText,
                            color = scheme.onSurfaceVariant,
                            style = typography.bodySmall.tabular(),
                        )
                    }
                }
                HermesTonalBadge(
                    text = statusBadge.first,
                    tone = statusBadge.second,
                    tabular = false,
                )
            }

            if (!item.running && item.unread && !markReadError.isNullOrBlank() && onMarkRead != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingsNoticeCard(text = markReadError.orEmpty(), tone = HermesBadgeTone.Warning)
                    OutlinedButton(
                        onClick = { scope.launch { acknowledgeCurrentRead() } },
                        enabled = online && !markReadBusy && bodyReadyForRead,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("routines-inbox-mark-read-retry"),
                    ) {
                        Text("标为已读")
                    }
                }
            }

            if (!bodyState.error.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SettingsNoticeCard(text = bodyState.error.orEmpty(), tone = HermesBadgeTone.Warning)
                    OutlinedButton(
                        onClick = { reloadNonce++ },
                        enabled = !bodyState.loading,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("重新加载正文")
                    }
                }
            }

            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .testTag("routines-inbox-detail-body")
                        .padding(16.dp)
                        .onGloballyPositioned { coords ->
                            if (coords.isAttached && !coords.boundsInWindow().isEmpty) {
                                containerMeasured = true
                            }
                        },
            ) {
                val showInlineShimmer =
                    bodyState.loading &&
                        bodyState.loadedBody.isNullOrBlank() &&
                        !bodyState.denied &&
                        bodyState.error.isNullOrBlank()
                if (showInlineShimmer) {
                    val previewText = item.preview.trim()
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (previewText.isNotEmpty()) {
                            SelectionContainer {
                                AssistantMessageBody(p = p, source = previewText)
                            }
                            listOf(0.86f, 0.64f).forEach { fraction ->
                                HermesShimmerBox(
                                    modifier = Modifier.fillMaxWidth(fraction).height(12.dp),
                                    shape = RoundedCornerShape(6.dp),
                                )
                            }
                        } else {
                            listOf(0.52f, 0.90f, 0.78f, 0.62f).forEach { fraction ->
                                HermesShimmerBox(
                                    modifier = Modifier.fillMaxWidth(fraction).height(12.dp),
                                    shape = RoundedCornerShape(6.dp),
                                )
                            }
                        }
                    }
                } else {
                    SelectionContainer {
                        DeliveryDocumentHost(item.profile, item.sessionId, allowed = {
                            !bodyState.denied && !bodyState.loading && bodyState.error.isNullOrBlank()
                        }) {
                            AssistantMessageBody(p = p, source = effectiveBody)
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .background(scheme.surface)
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!replyState.error.isNullOrBlank()) {
                SettingsNoticeCard(text = replyState.error.orEmpty(), tone = HermesBadgeTone.Danger)
            }
            val capsuleShape = RoundedCornerShape(26.dp)
            val editable = canEditInboxReply(item, replyState) && !bodyState.denied
            val submittable =
                !item.running &&
                    !bodyState.denied &&
                    !replyState.sending &&
                    replyState.draft.trim().isNotEmpty() &&
                    onReplyAndContinue != null
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesFloat(p, capsuleShape)
                        .clip(capsuleShape)
                        .background(scheme.surfaceContainerHigh, capsuleShape)
                        .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.weight(1f).heightIn(min = 40.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (replyState.draft.isEmpty()) {
                        Text(
                            text = inboxReplyPlaceholder(item),
                            color = scheme.onSurfaceVariant,
                            style = typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = replyState.draft,
                        onValueChange = { nextDraft ->
                            if (canEditInboxReply(item, replyState) && !bodyState.denied) {
                                replyState = updateInboxReplyDraft(item, replyState, nextDraft, latestSaveReplyDraft)
                            }
                        },
                        enabled = editable,
                        maxLines = 4,
                        textStyle = typography.bodyLarge.copy(color = if (editable) scheme.onSurface else scheme.onSurfaceVariant),
                        cursorBrush = SolidColor(scheme.primary),
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .testTag("routines-inbox-reply-input")
                                .semantics {
                                    contentDescription = inboxReplyPlaceholder(item)
                                    stateDescription =
                                        when {
                                            item.running -> "任务运行中，暂不可续写"
                                            bodyState.denied -> "无权查看正文，暂不可续写"
                                            replyState.sending -> "正在转到聊天续写"
                                            else -> "可输入续写内容"
                                        }
                                },
                    )
                }
                FilledIconButton(
                    onClick = {
                        if (submitGuard.inFlight || replyState.sending || bodyState.denied || onReplyAndContinue == null) {
                            return@FilledIconButton
                        }
                        val submittedItem = item
                        val submittedAuth = latestAuthGeneration
                        val nextState = beginInboxReplySubmit(submittedItem, replyState, online)
                        if (!nextState.sending) {
                            replyState = nextState
                            return@FilledIconButton
                        }
                        val token = submitGuard.tryAcquire() ?: return@FilledIconButton
                        replyState = nextState
                        val submittedDraft = nextState.draft
                        val trimmed = submittedDraft.trim()
                        scope.launch {
                            try {
                                if (!activeHolder.active ||
                                    !submitGuard.isActive(token) ||
                                    latestAuthGeneration != submittedAuth
                                ) {
                                    return@launch
                                }
                                val outcome =
                                    try {
                                        onReplyAndContinue(submittedItem, trimmed)
                                    } catch (cancelled: CancellationException) {
                                        if (activeHolder.active &&
                                            submitGuard.isActive(token) &&
                                            latestAuthGeneration == submittedAuth
                                        ) {
                                            replyState = replyState.copy(sending = false)
                                        }
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        Result.failure(failure)
                                    }
                                val isCurrentTarget =
                                    activeHolder.active &&
                                        submitGuard.isActive(token) &&
                                        latestAuthGeneration == submittedAuth
                                replyState =
                                    finishInboxReplySubmit(
                                        state = replyState,
                                        result = outcome,
                                        item = submittedItem,
                                        clearReplyDraft = latestClearReplyDraft,
                                        currentItem = latestItem,
                                        submittedDraft = submittedDraft,
                                        isCurrentTarget = isCurrentTarget,
                                    )
                            } finally {
                                submitGuard.release(token)
                            }
                        }
                    },
                    enabled = submittable,
                    colors =
                        IconButtonDefaults.filledIconButtonColors(
                            containerColor = scheme.primary,
                            contentColor = scheme.onPrimary,
                            disabledContainerColor = scheme.surfaceContainerHighest,
                            disabledContentColor = scheme.onSurfaceVariant,
                        ),
                    modifier =
                        Modifier
                            .size(48.dp)
                            .testTag("routines-inbox-reply-send")
                            .semantics {
                                contentDescription = if (replyState.sending) "正在转到聊天续写" else "转到聊天续写"
                                stateDescription =
                                    when {
                                        item.running -> "任务运行中，暂不可续写"
                                        bodyState.denied -> "无权续写"
                                        replyState.sending -> "正在转到聊天"
                                        submittable -> "可转到聊天续写"
                                        else -> "不可续写"
                                    }
                            },
                ) {
                    if (replyState.sending) {
                        if (reducedMotion) {
                            Icon(
                                painter = painterResource(R.drawable.ic_send),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            LoadingIndicator(modifier = Modifier.size(18.dp), color = scheme.onPrimary)
                        }
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_send),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun copyInboxText(
    context: Context,
    text: String,
) {
    runCatching {
        val manager = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        manager.setPrimaryClip(ClipData.newPlainText("定时任务结果", text))
    }.onFailure {
        Toast.makeText(context, "复制失败", Toast.LENGTH_SHORT).show()
    }
}

private fun shareInboxText(
    context: Context,
    title: String,
    text: String,
) {
    val share =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, text)
        }
    runCatching {
        context.startActivity(Intent.createChooser(share, "分享定时任务结果"))
    }
}
