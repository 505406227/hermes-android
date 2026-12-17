package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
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

@Composable
internal fun ProfileSettingsPromptPreview(
    item: PhonePreview,
    value: PhonePrompts,
    chatContract: NativeChatContract? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val showCompositeTabs = item in compositePreviews
    var activeItem by remember(item) { mutableStateOf(item) }
    var text by remember(activeItem, value, chatContract) { mutableStateOf<String?>(null) }
    var preview by remember(activeItem, value, chatContract) { mutableStateOf<PhonePromptPreview?>(null) }
    var refresh by remember(activeItem, value, chatContract) { mutableStateOf(0) }
    var loading by remember(activeItem, value, chatContract) { mutableStateOf(true) }
    LaunchedEffect(activeItem, value, chatContract, refresh) {
        if (chatContract == NativeChatContract.PlainDesktop) {
            text = DESKTOP_PHONE_PROMPT_NOTICE
            return@LaunchedEffect
        }
        try {
            if (activeItem.field != null) {
                text = previewPhoneField(context, value, requireNotNull(activeItem.field), refresh > 0)
            } else {
                val scope = if (activeItem == PhonePreview.FIRST) value.copy(everyEnabled = false) else value
                preview = preparePhonePrompt(context, scope, first = activeItem != PhonePreview.EVERY, freshLocation = refresh > 0)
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
    val includesLocation = value.everyEnabled && value.location &&
        activeItem in listOf(PhonePreview.LOCATION, PhonePreview.FULL_FIRST, PhonePreview.EVERY)
    val scheme = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = scheme.surfaceContainerHigh,
        title = { Text(if (showCompositeTabs) "预览发送内容" else activeItem.title) },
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
                if (chatContract != NativeChatContract.PlainDesktop) {
                    if (!activeItem.enabledIn(value)) Text("已关闭", color = scheme.onSurfaceVariant)
                    if (includesLocation) {
                        Text("位置可能保存在聊天记录中", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .background(scheme.surfaceContainerLow)
                            .padding(14.dp),
                ) {
                    val current = preview
                    if (current != null) {
                        PromptPreviewRows(current)
                    } else {
                        SelectionContainer {
                            Text(
                                text = text ?: "正在读取…",
                                color = scheme.onSurface,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (chatContract != NativeChatContract.PlainDesktop && activeItem.enabledIn(value) &&
                (includesLocation || activeItem in listOf(PhonePreview.TIME, PhonePreview.DEVICE, PhonePreview.EVERY, PhonePreview.FULL_FIRST))
            ) {
                TextButton(enabled = !loading, onClick = { loading = true; refresh++ }) {
                    Text(if (loading) "更新中…" else "刷新")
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
            val labelColor =
                when {
                    !conflict -> scheme.onSurfaceVariant
                    scheme.surface.luminance() < 0.4f -> Color(0xFFFFB66E)
                    else -> Color(0xFFA54400)
                }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clickable { open = !open }
                    .padding(vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = row.title + " · " + row.reason + if (open) "  ▴" else "  ▾",
                    color = labelColor,
                    style = MaterialTheme.typography.labelLarge,
                )
                if (open) {
                    val subtitle =
                        if (conflict) {
                            "已采用「${row.winner}」，此区块不发送。"
                        } else {
                            "本次未发送此区块。"
                        }
                    Text(subtitle, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    if (row.source.isNotEmpty()) {
                        Text(row.source, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
