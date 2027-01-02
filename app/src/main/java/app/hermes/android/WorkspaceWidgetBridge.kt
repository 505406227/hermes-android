package app.hermes.android

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.core.util.Consumer
import kotlinx.coroutines.delay

/** Reuse the existing inbox. A widget never starts its own session, result or profile reads. */
@Composable
internal fun rememberWorkspaceWidgetEnabled(
    activity: MainActivity,
    account: DashboardAccount?,
): Boolean {
    LaunchedEffect(activity, account) { WorkspaceWidgets.refresh(activity) }
    return account != null && WorkspaceWidgets.enabled
}

internal fun widgetReasonForRow(
    row: MessageFeedRow,
    approvals: Set<String>,
    waiting: Set<String>,
): WidgetReason? {
    val key = row.room?.key ?: row.local?.key
    val summary = row.summary
    return when {
        key in approvals -> WidgetReason.Approval
        key in waiting ||
            summary.status == MessageStatus.Waiting ||
            row.item.sessionIds.any(waiting::contains) -> WidgetReason.Input
        summary.unreadItems.results.isEmpty() -> null
        summary.status == MessageStatus.Failed -> WidgetReason.Failed
        else -> WidgetReason.Result
    }
}

private fun widgetConversations(
    rows: List<MessageFeedRow>,
    inbox: List<InboxItem>,
): List<WidgetConversation> {
    val approvals = mutableSetOf<String>()
    val waiting = mutableSetOf<String>()
    for (item in inbox) {
        when (val target = item.target) {
            is InboxTarget.Prompt -> {
                waiting.add(target.sessionKey)
                if (target.section?.startsWith("approval:") == true) approvals.add(target.sessionKey)
            }
            is InboxTarget.Group -> {
                waiting.add(target.room.key)
                if (target.action?.kind == "approval") approvals.add(target.room.key)
            }
            is InboxTarget.Directory -> waiting.add(target.entry.sessionId)
        }
    }
    return rows.mapNotNull { row ->
        val profile = row.profile ?: return@mapNotNull null
        val summary = row.summary
        val reason = widgetReasonForRow(row, approvals, waiting)
        WidgetConversation(row.key, profile, summary.time, summary.unread, reason, row.room != null, row.archived)
    }
}

private class WidgetLaunch(
    val token: String,
)

@Composable
internal fun WorkspaceWidgetBridge(
    activity: MainActivity,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    homeNav: RootHomeNavigationOwner,
    feedController: RootMessageFeedController,
    inboxItems: List<InboxItem>,
    visible: Boolean = true,
) {
    val account = identity.dashboardAccount
    if (!visible || account == null) return
    val profiles = workspace.profiles
    val access = workspace.access
    val minimal = identity.minimal
    val denied = profiles.directoryDenied || profiles.loginExpired
    val preferred = access.nextRoute()
    val bots = feedController.botFilterOptions.filter { access.canChat(it.profile) }
    val owner = account.storage.key
    val authorized = profiles.directoryVerified && !denied && activity.dashboard.account === account
    val labels = if (authorized) bots.associate { it.profile to it.label } else emptyMap()
    val visibleRows =
        if (authorized) feedController.feed.filter { it.profile in labels && (!minimal || it.room == null) } else emptyList()
    val effectiveUnread = if (minimal) null else feedController.totals.count
    val display =
        if (authorized) {
            workspaceWidgetState(
                owner,
                preferred,
                labels,
                widgetConversations(visibleRows, inboxItems),
                minimal,
                effectiveUnread,
            )
        } else {
            WorkspaceWidgetState()
        }
    val effectiveLocale = LocalHermesLocale.current
    LaunchedEffect(activity, account, effectiveLocale) {
        WorkspaceWidgets.refresh(activity, locale = effectiveLocale)
    }
    SideEffect {
        if (activity.dashboard.account === account) {
            WorkspaceWidgets.publish(activity, account, display, effectiveLocale)
        }
    }

    var request by remember(activity, account) { mutableStateOf<WidgetLaunch?>(null) }
    DisposableEffect(activity, account) {
        val listener =
            Consumer<Intent> { intent ->
                request =
                    WorkspaceWidgets
                        .take(activity, intent)
                        ?.takeIf { it == WIDGET_MESSAGES || it == WIDGET_NEW || it.startsWith(widgetOwner(owner)) }
                        ?.let(::WidgetLaunch)
            }
        activity.intent?.let(listener::accept)
        activity.addOnNewIntentListener(listener)
        onDispose { activity.removeOnNewIntentListener(listener) }
    }
    val launch = request ?: return
    val token = launch.token
    val profile =
        when (token) {
            WIDGET_NEW -> labels.keys.firstOrNull { widgetToken(owner, it) == display.newChat }
            WIDGET_MESSAGES -> null
            else -> labels.keys.firstOrNull { widgetToken(owner, it) == token }
        }
    val row =
        if (profile == null && token != WIDGET_MESSAGES) {
            visibleRows.firstOrNull { widgetToken(owner, it.profile.orEmpty(), it.key) == token }
        } else {
            null
        }
    val openMessages by rememberUpdatedState<() -> Unit> {
        homeNav.backToMessages()
        homeNav.navigateTab(HomeTab.Conversations)
    }
    val openNewChat by rememberUpdatedState<(String) -> Unit> { targetProfile ->
        homeNav.sessionNavigation.openBotDraft(targetProfile, feedController.uiAuth)
    }
    val allowed by rememberUpdatedState(homeNav::canChangeTab)
    val latestOnOpen by rememberUpdatedState(feedController.openMessage)
    LaunchedEffect(launch, authorized, denied, profile, row?.key) {
        // Cold start may restore the roster before the requested row. Wait only for existing UI state.
        if (token != WIDGET_MESSAGES && !denied && profile == null && row == null) delay(5000L)
        if (request !== launch || activity.dashboard.account !== account) return@LaunchedEffect
        request = null
        if (!allowed()) return@LaunchedEffect
        when {
            row != null -> latestOnOpen(row)
            profile != null -> openNewChat(profile)
            else -> openMessages()
        }
    }
}
