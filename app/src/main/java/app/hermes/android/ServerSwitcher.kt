package app.hermes.android

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal class ServerSwitcher(
    val servers: List<SidebarServerQuickOption>,
    val select: (String) -> Unit,
    val manage: () -> Unit,
)

/** A single origin stays a plain heading. Neither a short tap nor a long press moves the tab row. */
@Composable
internal fun MessageHeading(sites: ServerSwitcher) {
    val multiple = sites.servers.size > 1
    var opened by remember(multiple) { mutableStateOf(false) }
    val open = { opened = true }
    Box(contentAlignment = Alignment.CenterStart) {
        Text(
            "消息",
            modifier =
                if (multiple) {
                    Modifier
                        .pointerInput(Unit) { detectTapGestures(onLongPress = { open() }) }
                        .semantics {
                            onLongClick("切换服务器") {
                                open()
                                true
                            }
                        }
                } else {
                    Modifier
                },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        if (opened) {
            DropdownMenu(
                expanded = opened,
                onDismissRequest = { opened = false },
                modifier = Modifier.widthIn(max = 330.dp).heightIn(max = 380.dp),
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
