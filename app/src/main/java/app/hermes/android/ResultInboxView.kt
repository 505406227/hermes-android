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
            (item.source.kind != ResultKind.Group || rooms.any {
                it.key == item.source.owner && it.profile == item.source.profile && it.members.isNotEmpty() && groups.canReadRoom(it)
            })
    }
}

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
