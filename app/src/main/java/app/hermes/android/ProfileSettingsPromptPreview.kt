package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.LocalHermesSemanticColors
import kotlinx.coroutines.CancellationException

internal enum class PhonePreview(
    val title: String,
    val field: PhonePromptField? = null,
) {
    FULL_FIRST("首次对话"),
    FIRST("首轮附加"),
    EVERY("每轮对话"),
    LANGUAGE("界面语言", PhonePromptField.LANGUAGE),
    TIME("时间", PhonePromptField.TIME),
    TIME_ZONE("时区", PhonePromptField.TIME_ZONE),
    LOCATION("位置", PhonePromptField.LOCATION),
    DEVICE("手机状态", PhonePromptField.DEVICE_STATE),
}

private val compositePreviews = listOf(PhonePreview.FULL_FIRST, PhonePreview.EVERY)

private fun PhonePreview.enabledIn(value: PhonePrompts): Boolean =
    when (this) {
        PhonePreview.FULL_FIRST -> value.firstEnabled || value.everyEnabled
        PhonePreview.FIRST -> value.firstEnabled
        PhonePreview.EVERY -> value.everyEnabled
        PhonePreview.LANGUAGE -> value.firstEnabled && value.language
        PhonePreview.TIME -> value.everyEnabled && value.time
        PhonePreview.TIME_ZONE -> value.everyEnabled && value.timeZone
        PhonePreview.LOCATION -> value.everyEnabled && value.location
        PhonePreview.DEVICE -> value.everyEnabled && value.deviceState
    }

internal fun PhonePreview.canRefresh(value: PhonePrompts): Boolean {
    if (!enabledIn(value)) return false
    if (field != null) return this == PhonePreview.LOCATION || this == PhonePreview.TIME || this == PhonePreview.DEVICE
    if (this != PhonePreview.FIRST &&
        value.everyEnabled &&
        (value.time || value.deviceState || value.location || "{{时间}}" in value.everyTurn)
    ) {
        return true
    }
    if (this != PhonePreview.EVERY && value.firstEnabled && "{{时间}}" in value.firstTurn) return true
    return value.activeBlocks(first = this != PhonePreview.EVERY).any { block ->
        (this != PhonePreview.FIRST || block.phase == PromptPhase.First) &&
            (block.conditions.isNotEmpty() || PromptVariable.entries.any { (it.time || it.sensor) && it.token in block.body })
    }
}

@Composable
internal fun ProfileSettingsPromptPreview(
    item: PhonePreview,
    value: PhonePrompts,
    chatContract: NativeChatContract? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val showCompositeTabs = item in compositePreviews
    var activeItem by rememberSaveable(item) { mutableStateOf(item) }
    var refresh by remember(activeItem, value, chatContract) { mutableStateOf(0) }
    var consumed by remember(activeItem, value, chatContract) { mutableStateOf(0) }
    val includesLocation =
        chatContract != NativeChatContract.PlainDesktop &&
            value.everyEnabled &&
            value.location &&
            activeItem in listOf(PhonePreview.LOCATION, PhonePreview.FULL_FIRST, PhonePreview.EVERY)
    // Never keep a precise location on screen after the user downgrades or revokes access in Android.
    val locationAccess =
        if (includesLocation) {
            val resume = rememberProfileResumeRevision()
            remember(context, value.precision, resume, refresh) {
                when {
                    context.allowsPhoneLocation(value, value.precision) -> value.precision
                    context.allowsPhoneLocation(value, PhoneLocationPrecision.APPROXIMATE) -> PhoneLocationPrecision.APPROXIMATE
                    else -> null
                }
            }
        } else {
            null
        }
    var text by remember(activeItem, value, chatContract, locationAccess) { mutableStateOf<String?>(null) }
    var preview by remember(activeItem, value, chatContract, locationAccess) { mutableStateOf<PhonePromptPreview?>(null) }
    var loading by remember(activeItem, value, chatContract, locationAccess) { mutableStateOf(true) }
    LaunchedEffect(activeItem, value, chatContract, locationAccess, refresh) {
        loading = true
        val manual = refresh != consumed
        consumed = refresh
        try {
            if (chatContract == NativeChatContract.PlainDesktop) {
                text = DESKTOP_PHONE_PROMPT_NOTICE
            } else if (activeItem.field == null && !activeItem.enabledIn(value)) {
                text = "已关闭"
            } else if (activeItem.field != null) {
                text =
                    if (includesLocation && locationAccess == null) {
                        "暂时没有定位"
                    } else {
                        previewPhoneField(context, value, requireNotNull(activeItem.field), manual)
                    }
            } else {
                val scope =
                    when {
                        activeItem == PhonePreview.FIRST -> value.copy(everyEnabled = false)
                        includesLocation && locationAccess == null -> value.copy(location = false)
                        else -> value
                    }
                preview = preparePhonePrompt(context, scope, first = activeItem != PhonePreview.EVERY, freshLocation = manual)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            preview = null
            text = "暂时无法读取"
        } finally {
            loading = false
        }
    }
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            val title = if (showCompositeTabs) "预览发送内容" else activeItem.title
            val off = activeItem.field != null && !activeItem.enabledIn(value) && chatContract != NativeChatContract.PlainDesktop
            Text(if (off) "$title · 已关闭" else title)
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (showCompositeTabs) {
                    HermesSegmentedControl(
                        options = compositePreviews.map { it.title },
                        selectedIndex = compositePreviews.indexOf(activeItem),
                        onSelect = { activeItem = compositePreviews[it] },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (locationAccess != null) {
                    Text("位置可能保存在聊天记录中", style = MaterialTheme.typography.bodySmall)
                }
                val current = preview
                if (current == null && text == null) {
                    HermesShimmerCard(lines = 3)
                } else {
                    Box(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(MaterialTheme.shapes.medium)
                                .background(scheme.surfaceContainerLow)
                                .padding(14.dp),
                    ) {
                        if (current != null) {
                            PromptPreviewRows(current)
                        } else {
                            SelectionContainer {
                                Text(
                                    text = text.orEmpty(),
                                    color = scheme.onSurface,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (chatContract != NativeChatContract.PlainDesktop && activeItem.canRefresh(value)) {
                TextButton(enabled = !loading, onClick = {
                    loading = true
                    refresh++
                }) {
                    Text("刷新")
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}

@Composable
private fun PromptPreviewRows(preview: PhonePromptPreview) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (preview.rows.isEmpty()) Text("无附加内容")
        for ((index, row) in preview.rows.withIndex()) {
            if (row.reason == null) {
                SelectionContainer { Text(row.text, style = MaterialTheme.typography.bodyMedium) }
                continue
            }
            var open by remember(row, index) { mutableStateOf(false) }
            val conflict = row.winner != null
            val scheme = MaterialTheme.colorScheme
            val semantic = LocalHermesSemanticColors.current
            val labelColor = if (conflict) semantic.warning else scheme.onSurfaceVariant
            val expandable = conflict || row.source.isNotBlank()
            val details =
                if (expandable) {
                    Modifier.clickable { open = !open }.semantics { stateDescription = if (open) "已展开" else "已折叠" }
                } else {
                    Modifier
                }
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(details)
                    .padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text =
                        row.title + " · " + row.reason +
                            if (!expandable) {
                                ""
                            } else if (open) {
                                "  ▴"
                            } else {
                                "  ▾"
                            },
                    color = labelColor,
                    style = MaterialTheme.typography.labelLarge,
                )
                if (open) {
                    if (conflict) {
                        Text("已采用「${row.winner}」", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                    if (row.source.isNotEmpty()) {
                        Text(row.source, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
