package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BotProfileFooter(
    store: BotProfileStore,
    profile: String?,
    visible: Boolean,
    onSelect: (String?) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var picker by remember(store) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(store, visible) {
        if (visible) {
            try {
                store.refreshIfStale(profile)
            } catch (e: Exception) {
                botProfileFeedback(e)
            }
        } else {
            picker = false
        }
    }
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val directory = store.directory
    val name =
        profile?.takeIf { !store.directoryDenied && (directory == null || it in directory.profiles) }
            ?: directory?.defaultProfile
    val label = name?.let { store.summaries[it]?.label ?: it } ?: "Dashboard 默认 Bot"
    val subtitle = name?.takeIf { it != label } ?: "下一次新私聊 Bot"

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            onClick = { picker = true },
            modifier =
                Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
                    .semantics { contentDescription = "切换 Bot" },
            shape = MaterialTheme.shapes.medium,
            color = scheme.surfaceContainerHigh,
            contentColor = scheme.onSurface,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BotAvatar(botKey = name, size = 36.dp, bitmap = name?.let(store.avatars::get))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = label,
                        style = typography.titleSmallEmphasized,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        style = typography.labelSmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                AppIcon(
                    name = AppIconName.ChevronRight,
                    size = 16.dp,
                    tint = scheme.onSurfaceVariant,
                )
            }
        }
        HermesIconButton(
            icon = AppIconName.Settings,
            contentDescription = "设置",
            onClick = onOpenSettings,
        )
    }

    if (picker && visible) {
        BotProfilePicker(
            store = store,
            selected = name,
            onRetry = {
                scope.launch {
                    try {
                        store.refresh(profile)
                    } catch (e: Exception) {
                        botProfileFeedback(e)
                    }
                }
            },
            onDismiss = { picker = false },
        ) {
            picker = false
            onSelect(it)
        }
    }
}
