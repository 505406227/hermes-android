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
    READING("手机阅读说明", PhonePromptField.MOBILE_READING),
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
        PhonePreview.READING -> value.firstEnabled && value.mobileReading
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
    LaunchedEffect(activeItem, value, chatContract) {
        if (chatContract == NativeChatContract.PlainDesktop) {
            text = DESKTOP_PHONE_PROMPT_NOTICE
            return@LaunchedEffect
        }
        try {
            if (activeItem.field != null) {
                text = previewPhoneField(context, value, requireNotNull(activeItem.field))
            } else {
                val scope = if (activeItem == PhonePreview.FIRST) value.copy(everyEnabled = false) else value
                preview = preparePhonePrompt(context, scope, first = activeItem != PhonePreview.EVERY)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            text = "暂时无法读取此项。"
        }
    }
    val description =
        if (activeItem == PhonePreview.FULL_FIRST) {
            if (activeItem.enabledIn(value)) {
                "以下是手机在新私聊首轮附加的内容。时间等动态值在准备发送时更新。"
            } else {
                "首轮和每轮附加均已关闭。"
            }
        } else {
            val frequency =
                when (activeItem) {
                    PhonePreview.FIRST, PhonePreview.READING, PhonePreview.LANGUAGE -> "新私聊首轮"
                    else -> "每轮私聊"
                }
            val status = if (activeItem.enabledIn(value)) "" else "此项当前关闭。"
            "${status}开启时随${frequency}发给 Hermes 模型。"
        }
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
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        compositePreviews.forEachIndexed { index, tab ->
                            SegmentedButton(
                                selected = activeItem == tab,
                                onClick = { activeItem = tab },
                                shape = SegmentedButtonDefaults.itemShape(index = index, count = compositePreviews.size),
                                icon = {},
                                label = { Text(tab.title, maxLines = 1) },
                            )
                        }
                    }
                }
                Text(
                    text =
                        when (chatContract) {
                            NativeChatContract.PlainDesktop -> "当前连接的实际发送内容"
                            NativeChatContract.SessionAuthority -> description
                            null -> "连接就绪后按实际支持情况发送。普通 Desktop 私聊只发送输入框正文。"
                        },
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (chatContract != NativeChatContract.PlainDesktop && activeItem.enabledIn(value)) {
                    val details = preview?.text?.takeIf { it.isNotBlank() }
                    val prefix =
                        if (details != null) {
                            "带图时，以${photoGuideTitle(details)}和${PHOTO_CAPTION_TITLE}分隔说明与配文。"
                        } else {
                            ""
                        }
                    Text(
                        prefix + "服务器可能把附加内容（含已启用的位置）保存在会话记录中。",
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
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
        confirmButton = { TextButton(onClick = onClose) { Text("关闭") } },
    )
}

@Composable
private fun PromptPreviewRows(preview: PhonePromptPreview) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (preview.rows.isEmpty()) Text("当前设置没有附加内容。")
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
