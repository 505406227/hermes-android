package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun BotProfilePicker(
    store: BotProfileStore,
    selected: String?,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    title: String = "选择私聊 Bot",
    onSelect: (String?) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val allowed = store.directory?.profiles
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(250L)
            refreshing = false
        }
    }

    fun refresh() {
        refreshing = true
        store.chatUnavailable.toList().forEach(store::retryChat)
        onRetry()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = scheme.surfaceContainerHigh,
        titleContentColor = scheme.onSurface,
        textContentColor = scheme.onSurfaceVariant,
        title = {
            Text(
                text = title,
                style = typography.titleLargeEmphasized,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    store.directoryDenied || store.loginExpired -> Unit
                    allowed == null ->
                        ProfileChoice(
                            label = "默认 Bot",
                            subtitle = null,
                            profile = null,
                            avatar = null,
                            selected = selected == null,
                            index = 0,
                            count = 1,
                            select = { onSelect(null) },
                        )
                    allowed.isEmpty() ->
                        Text(
                            text = "暂无可选 Bot",
                            style = typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    else ->
                        RefreshableContent(refreshing = refreshing, onRefresh = ::refresh) {
                            LazyColumn(
                                modifier = Modifier.heightIn(max = 360.dp),
                                verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                            ) {
                                itemsIndexed(allowed, key = { _, name -> name }) { index, name ->
                                    val label = store.summaries[name]?.label ?: name
                                    ProfileChoice(
                                        label = label,
                                        subtitle = if (name in store.chatUnavailable) "当前不可对话" else null,
                                        profile = name,
                                        avatar = store.avatars[name],
                                        selected = name == selected,
                                        index = index,
                                        count = allowed.size,
                                        select = { onSelect(name) },
                                    )
                                }
                            }
                        }
                }
                val error = store.directoryError.ifEmpty { if (store.directoryDenied) "当前账号无权访问 Bot 名单" else "" }
                if (error.isNotBlank()) {
                    Text(
                        text = error,
                        style = typography.bodySmall,
                        color = scheme.error,
                    )
                }
            }
        },
        confirmButton = {
            HermesButton(
                text = "关闭",
                onClick = onDismiss,
                style = HermesButtonStyle.Tonal,
            )
        },
        dismissButton = {
            if (allowed.isNullOrEmpty() || store.directoryError.isNotBlank() || store.chatUnavailable.isNotEmpty()) {
                HermesButton(
                    text = "重试",
                    onClick = ::refresh,
                    style = HermesButtonStyle.Primary,
                )
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ProfileChoice(
    label: String,
    subtitle: String?,
    profile: String?,
    avatar: Bitmap?,
    selected: Boolean,
    index: Int,
    count: Int,
    select: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shape = hermesSegmentedShape(index = index, count = count, outerRadius = 18.dp, innerRadius = 6.dp)
    val container = if (selected) scheme.secondaryContainer else scheme.surfaceContainerLow
    val labelColor = if (selected) scheme.onSecondaryContainer else scheme.onSurface
    val subColor = if (selected) scheme.onSecondaryContainer.copy(alpha = 0.80f) else scheme.onSurfaceVariant

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .clip(shape)
                .background(container, shape)
                .selectable(selected = selected, role = Role.RadioButton, onClick = select)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BotAvatar(profile, size = 36.dp, bitmap = avatar)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = label,
                style = if (selected) typography.titleSmallEmphasized else typography.titleSmall,
                color = labelColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = typography.bodySmall,
                    color = subColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        RadioButton(
            selected = selected,
            onClick = null,
            colors =
                RadioButtonDefaults.colors(
                    selectedColor = scheme.primary,
                    unselectedColor = scheme.onSurfaceVariant,
                ),
        )
    }
}
