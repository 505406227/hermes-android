package app.hermes.android

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesStateTone
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The Compose list may predate a completed login or sign-out. Read this site's current
// credentials on selection, then discard the result if the request changed during IO.
internal class SavedServerSwitch(
    private val server: DashboardServer,
    private val readUserId: (DashboardServer) -> String?,
) {
    suspend fun signedInIfCurrent(stillCurrent: () -> Boolean): Boolean? {
        if (!stillCurrent()) return null
        val signedIn = withContext(Dispatchers.IO) { readUserId(server) != null }
        return signedIn.takeIf { stillCurrent() }
    }
}

/** A previous observation is not a successful check on this attempt. */
internal data class ServerConnectionStatus(
    val text: String,
    val tone: HermesStateTone,
) {
    @Composable
    fun dotColor(): Color {
        val colors = LocalHermesSemanticColors.current
        return when (tone) {
            HermesStateTone.Ok, HermesStateTone.Live -> colors.success
            HermesStateTone.Warn -> colors.warning
            HermesStateTone.Error -> colors.danger
            HermesStateTone.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    }
}

internal fun serverConnectionStatus(
    resources: Resources,
    origin: String,
    sample: ServerHealthSnapshot?,
    check: ServerCheck,
    local: Boolean,
    current: Boolean,
): ServerConnectionStatus {
    fun text(
        @StringRes resId: Int,
    ) = resources.getString(resId)
    if (local) {
        return if (current) {
            ServerConnectionStatus(text(R.string.parity_site_local_running), HermesStateTone.Live)
        } else {
            ServerConnectionStatus(text(R.string.parity_top_run_phone), HermesStateTone.Neutral)
        }
    }
    val health = sample?.takeIf { it.originKey == origin }
    val webappDaemonOff = health?.state == ServerHealthState.GATEWAY_STOPPED && health.webappConnected
    val key =
        when (health?.state) {
            ServerHealthState.HEALTHY -> R.string.parity_site_online
            ServerHealthState.GATEWAY_STOPPED ->
                if (webappDaemonOff) R.string.parity_site_connected_gateway_off else R.string.parity_site_stopped
            ServerHealthState.DEGRADED -> R.string.parity_site_degraded
            ServerHealthState.UNREACHABLE -> R.string.parity_site_unreachable
            ServerHealthState.UNKNOWN -> R.string.parity_site_unknown
            ServerHealthState.CHECKING -> R.string.parity_site_checking
            null -> R.string.parity_site_none
        }
    if (check.checking || check.issue != null) {
        val status =
            when {
                check.checking -> text(R.string.parity_site_checking)
                check.issue == ServiceIssue.TLS -> text(R.string.parity_site_secure_failed)
                else -> text(R.string.parity_site_failed)
            }
        val detail =
            if (health?.checkedAt != null && health.state != ServerHealthState.CHECKING) {
                resources.getString(R.string.parity_site_prior, status, text(key))
            } else {
                status
            }
        return ServerConnectionStatus(detail, if (check.checking) HermesStateTone.Neutral else HermesStateTone.Warn)
    }
    val tone =
        when (health?.state) {
            ServerHealthState.HEALTHY -> HermesStateTone.Ok
            ServerHealthState.GATEWAY_STOPPED -> if (webappDaemonOff) HermesStateTone.Neutral else HermesStateTone.Warn
            ServerHealthState.DEGRADED -> HermesStateTone.Warn
            ServerHealthState.UNREACHABLE -> HermesStateTone.Error
            ServerHealthState.UNKNOWN, ServerHealthState.CHECKING, null -> HermesStateTone.Neutral
        }
    val latency = health?.latencyMs
    val label =
        if (tone == HermesStateTone.Ok && latency != null && latency >= 0L) {
            resources.getString(R.string.parity_site_latency, latency)
        } else {
            text(key)
        }
    return ServerConnectionStatus(label, tone)
}

internal fun SidebarServerQuickOption.connectionStatus(resources: Resources) =
    serverConnectionStatus(resources, originKey, health, healthCheck, isLocal, isCurrent)

internal fun SettingsServerEntry.connectionStatus(resources: Resources) =
    serverConnectionStatus(resources, originKey, health, healthCheck, isLocal, isCurrent)

internal class ServerSwitcher(
    val servers: List<SidebarServerQuickOption>,
    val select: (String) -> Unit,
    val manage: () -> Unit,
    val refresh: () -> Unit = {},
)

@Composable
internal fun MessageHeading(
    sites: ServerSwitcher,
    compact: Boolean,
) {
    var opened by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val open = {
        sites.refresh()
        opened = true
    }
    Box(contentAlignment = Alignment.CenterStart) {
        Row(
            Modifier
                .testTag("messages-servers")
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(14.dp))
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.parity_site_switch),
                    onClick = open,
                    onLongClick = open,
                ).padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.parity_nav_chats),
                color = colors.onSurface,
                style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Icon(
                painterResource(R.drawable.ic_chevron_down),
                null,
                Modifier.padding(start = 5.dp).size(18.dp).rotate(if (opened) 180f else 0f),
                tint = colors.onSurfaceVariant,
            )
        }
        if (opened) {
            DropdownMenu(
                expanded = opened,
                onDismissRequest = { opened = false },
                modifier = Modifier.widthIn(min = 248.dp, max = 330.dp).heightIn(max = 380.dp).testTag("messages-server-list"),
                shape = RoundedCornerShape(20.dp),
                containerColor = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                SidebarServerQuickSwitcherPanel(
                    servers = sites.servers,
                    onSelectServer = { key ->
                        opened = false
                        sites.select(key)
                    },
                    onOpenServerSettings = {
                        opened = false
                        sites.manage()
                    },
                    onDismiss = { opened = false },
                )
            }
        }
    }
}
