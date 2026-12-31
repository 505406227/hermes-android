package app.hermes.android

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
    locale: HermesLocale,
    origin: String,
    sample: ServerHealthSnapshot?,
    check: ServerCheck,
    local: Boolean,
    current: Boolean,
): ServerConnectionStatus {
    fun text(key: AppStringKey) = AppStrings.resolve(locale, key)
    if (local) {
        return if (current) {
            ServerConnectionStatus(text(AppStringKey.SITE_LOCAL_RUNNING), HermesStateTone.Live)
        } else {
            ServerConnectionStatus(text(AppStringKey.TOP_RUN_PHONE), HermesStateTone.Neutral)
        }
    }
    val health = sample?.takeIf { it.originKey == origin }
    val webappDaemonOff = health?.state == ServerHealthState.GATEWAY_STOPPED && health.webappConnected
    val key =
        when (health?.state) {
            ServerHealthState.HEALTHY -> AppStringKey.SITE_ONLINE
            ServerHealthState.GATEWAY_STOPPED -> if (webappDaemonOff) AppStringKey.SITE_CONNECTED_GATEWAY_OFF else AppStringKey.SITE_STOPPED
            ServerHealthState.DEGRADED -> AppStringKey.SITE_DEGRADED
            ServerHealthState.UNREACHABLE -> AppStringKey.SITE_UNREACHABLE
            ServerHealthState.UNKNOWN -> AppStringKey.SITE_UNKNOWN
            ServerHealthState.CHECKING -> AppStringKey.SITE_CHECKING
            null -> AppStringKey.SITE_NONE
        }
    if (check.checking || check.issue != null) {
        val status =
            when {
                check.checking -> text(AppStringKey.SITE_CHECKING)
                check.issue == ServiceIssue.TLS -> text(AppStringKey.SITE_SECURE_FAILED)
                else -> text(AppStringKey.SITE_FAILED)
            }
        val detail =
            if (health?.checkedAt != null && health.state != ServerHealthState.CHECKING) {
                AppStrings.resolve(locale, AppStringKey.SITE_PRIOR, status, text(key))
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
            AppStrings.resolve(locale, AppStringKey.SITE_LATENCY, latency)
        } else {
            text(key)
        }
    return ServerConnectionStatus(label, tone)
}

internal fun SidebarServerQuickOption.connectionStatus(locale: HermesLocale) =
    serverConnectionStatus(locale, originKey, health, healthCheck, isLocal, isCurrent)

internal fun SettingsServerEntry.connectionStatus(locale: HermesLocale) =
    serverConnectionStatus(locale, originKey, health, healthCheck, isLocal, isCurrent)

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
                    onClickLabel = hermesString(AppStringKey.SITE_SWITCH),
                    onClick = open,
                    onLongClick = open,
                ).padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                hermesString(AppStringKey.NAV_CHATS),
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
