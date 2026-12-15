package app.hermes.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

@Composable
internal fun visibleResultEntries(
    store: ResultInboxStore,
    caches: WorkspaceReadStores,
    groups: HostedGroups,
    profiles: Collection<String>?,
): List<TaskResult> {
    val state by store.state.collectAsState()
    val denied = mutableSetOf<String>()
    val accessible = state.entries.filter { it.source.visibleTo(profiles) }
    val scheduled = accessible.filter { it.source.kind == ResultKind.Schedule }
    for ((profile, items) in scheduled.groupBy { it.source.profile }) {
        val cache = caches.forProfile(profile)
        val access by cache.accessRevision.collectAsState()
        val blocked = items.filterNot { it.canReadScheduledContent(profile, cache) }.mapTo(hashSetOf()) { it.key }
        denied.addAll(blocked)
        LaunchedEffect(store, cache, access, blocked) {
            if (blocked.isNotEmpty()) {
                store.forget {
                    it.key in blocked ||
                        it.kind == ResultKind.Schedule &&
                        it.profile == profile &&
                        cache.cannotReadJob(
                            it.owner,
                        )
                }
            }
        }
    }
    val rooms = groups.rooms
    return accessible.filter { item ->
        item.key !in denied &&
            (item.source.kind != ResultKind.Group || rooms.any { it.key == item.source.owner && it.members.isNotEmpty() })
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ResultBanner(
    rows: List<TaskResult>,
    onOpen: () -> Unit,
) {
    val count = rows.count { it.unread }
    val first = rows.firstOrNull { it.unread } ?: return
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(scheme.tertiaryContainer)
            .heightIn(min = 48.dp)
            .clickable(onClick = onOpen)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_results),
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = scheme.onTertiaryContainer,
        )
        Text(
            text = "新结果 $count",
            color = scheme.onTertiaryContainer,
            style = MaterialTheme.typography.labelLargeEmphasized.tabular(),
        )
        Text(
            text = first.source.title,
            modifier = Modifier.weight(1f),
            color = scheme.onTertiaryContainer.copy(alpha = 0.85f),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            painter = painterResource(R.drawable.ic_chevron_right),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = scheme.onTertiaryContainer.copy(alpha = 0.75f),
        )
    }
}

@Composable
internal fun ResultReminderAction(
    store: ResultInboxStore,
    source: ResultSource,
    subscribeLabel: String = "订阅此任务的锁屏提醒",
    subscribedLabel: String = "取消此任务的锁屏提醒",
    closeMenu: (() -> Unit)? = null,
) {
    val state by store.state.collectAsState()
    val subscribed = source.key in state.subscriptions
    if (!source.canPoll && !subscribed) {
        Text("此类任务暂不支持后台提醒", style = MaterialTheme.typography.bodySmall)
        return
    }
    val context = LocalContext.current
    var blocked by remember(source.key) { mutableStateOf(false) }
    var unavailable by remember(source.key) { mutableStateOf(false) }

    fun enable() {
        if (ResultReminders.enabled(context)) {
            unavailable = !store.subscribe(source, true)
            blocked = false
            if (!unavailable) closeMenu?.invoke()
        } else {
            blocked = true
        }
    }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            if (allowed) enable() else blocked = true
        }
    val label = if (subscribed) subscribedLabel else subscribeLabel
    val toggle: () -> Unit = {
        if (subscribed) {
            if (store.subscribe(source, false)) closeMenu?.invoke()
        } else if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            enable()
        }
    }
    if (closeMenu != null) {
        ChatMenuItem(label, R.drawable.ic_notification, onClick = toggle)
    } else {
        FilledTonalButton(onClick = toggle) {
            Icon(
                painter = painterResource(R.drawable.ic_notification),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(label)
        }
    }
    if (unavailable) {
        Text(
            text = "暂未订阅成功，请重新查看任务并重试",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (blocked) {
        TextButton(
            onClick = {
                val settings = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                if (settings.resolveActivity(context.packageManager) != null) context.startActivity(settings)
            },
        ) { Text("通知未开启 · 打开系统通知设置") }
    }
}

/** A selection or a failed load is not a reading acknowledgement. Wait for a measured, visible result in a resumed window. */
@Composable
internal fun ResultBody(
    body: String,
    onRead: () -> Unit,
) {
    val acknowledge by rememberUpdatedState(onRead)
    var placed by remember(body) { mutableStateOf(false) }
    SelectionContainer {
        Text(
            text = body,
            modifier = Modifier.onGloballyPositioned { placed = it.isAttached && !it.boundsInWindow().isEmpty },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (placed) WhileReaderFocused(body) { acknowledge() }
}

@Composable
internal fun ResultDialog(
    item: TaskResult,
    profiles: Collection<String>?,
    onRead: () -> Unit,
    onSource: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    if (!item.source.visibleTo(profiles) || item.source.kind == ResultKind.Schedule) return
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.source.title, color = scheme.onSurface) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HermesTonalBadge(
                    text = "${item.label} · ${resultTime(item.occurred)}",
                    tone = HermesBadgeTone.Secondary,
                    tabular = true,
                )
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ResultBody(item.body.ifBlank { "本次任务没有正文" }, onRead)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = onSource?.let { open -> { TextButton(onClick = open) { Text("查看原讨论") } } },
        containerColor = scheme.surfaceContainerHigh,
    )
}
