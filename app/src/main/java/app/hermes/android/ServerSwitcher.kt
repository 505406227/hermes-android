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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
                    onClickLabel = "切换服务器",
                    onClick = open,
                    onLongClick = open,
                ).padding(end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "对话",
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
                )
            }
        }
    }
}
