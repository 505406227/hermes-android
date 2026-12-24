package app.hermes.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal fun sharePlainText(
    context: Context,
    text: String,
    subject: String? = null,
): Boolean {
    if (text.isBlank()) return false
    return try {
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                if (!subject.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, subject.take(120))
            }
        val chooser =
            Intent.createChooser(intent, "分享内容").apply {
                if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(chooser)
        true
    } catch (_: RuntimeException) {
        Toast.makeText(context, "无法打开系统分享", Toast.LENGTH_SHORT).show()
        false
    }
}

@Composable
internal fun CopyMessageButton(
    text: String,
    reply: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (text.isBlank()) return
    val context = LocalContext.current
    var copied by remember(text) { mutableIntStateOf(0) }
    if (copied > 0) {
        LaunchedEffect(copied) {
            delay(700)
            copied = 0
        }
    }
    HermesIconButton(
        icon = AppIconName.Copy,
        feedback = copied,
        contentDescription = if (reply) "复制回答" else "复制消息",
        compact = true,
        tint = if (copied > 0) LocalActionAccent.current else Color.Unspecified,
        onClick = { if (copyPlainTextSilently(context, if (reply) "回答" else "消息", text)) copied++ },
        modifier = modifier.semantics { if (copied > 0) stateDescription = "已复制" },
    )
}

@Composable
internal fun ShareMessageButton(
    text: String,
    reply: Boolean = false,
    onShare: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (text.isBlank() && onShare == null) return
    val context = LocalContext.current
    HermesIconButton(
        icon = AppIconName.Share,
        contentDescription = if (reply) "分享回答" else "分享消息",
        compact = true,
        onClick = {
            if (onShare != null) {
                onShare()
            } else {
                sharePlainText(context, text)
            }
        },
        modifier = modifier,
    )
}

@Composable
internal fun OwnMessageActions(
    text: String,
    onRewrite: (() -> Unit)?,
    onShare: (() -> Unit)? = null,
    showShare: Boolean = true,
    modifier: Modifier = Modifier,
) {
    if (text.isBlank()) return
    DisableSelection {
        Row(
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier.testTag("own-message-actions"),
        ) {
            CopyMessageButton(text)
            if (onRewrite != null) {
                HermesIconButton(AppIconName.Edit, "编辑", compact = true, onClick = onRewrite)
            }
            if (showShare) {
                ShareMessageButton(text = text, reply = false, onShare = onShare)
            }
        }
    }
}

@Composable
internal fun SingleMessageReaderDialog(
    text: String,
    onDismiss: () -> Unit,
) {
    WorkspaceDialog(onClose = onDismiss) {
        Column(Modifier.testTag("single-message")) {
            HermesPageTopBar("消息原文", onBack = onDismiss) {
                ExportDocument(text)
                CopyMessageButton(text, modifier = Modifier.testTag("single-copy"))
            }
            val scroll = if (text.length > 8192) Modifier else Modifier.verticalScroll(rememberScrollState())
            SelectionContainer(Modifier.fillMaxWidth().weight(1f).then(scroll)) {
                if (text.length > 8192) {
                    TranscriptTextReader(text, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp))
                } else {
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Nested controls get first refusal on down and on the first tap. Only a confirmed
 * second release opens the reader. Long presses, scrolling and pinch stay native.
 */
@Composable
internal fun ReadableMessage(
    text: String,
    onTap: () -> Unit = {},
    content: @Composable () -> Unit,
) {
    if (text.isBlank()) {
        content()
        return
    }
    var focused by remember(text) { mutableStateOf(false) }
    val tap by rememberUpdatedState(onTap)
    Box(
        Modifier
            .semantics {
                customActions =
                    listOf(
                        CustomAccessibilityAction("单独阅读") {
                            focused = true
                            true
                        },
                    )
            }.pointerInput(text) {
                var previous = -1L
                var previousPoint = Offset.Zero
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Main)
                    val time = down.uptimeMillis - previous
                    val double =
                        previous >= 0L &&
                            time in viewConfiguration.doubleTapMinTimeMillis..viewConfiguration.doubleTapTimeoutMillis &&
                            (down.position - previousPoint).getDistance() <= 48.dp.toPx()
                    previous = -1L
                    // Selectable text consumes the second up during Main. Claim that
                    // release before it reaches the text, but leave both downs alone.
                    val pass = if (double) PointerEventPass.Initial else PointerEventPass.Main
                    do {
                        val event = awaitPointerEvent(pass)
                        val touch = event.changes.singleOrNull() ?: return@awaitEachGesture
                        if (touch.id != down.id ||
                            touch.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
                            (touch.position - down.position).getDistance() > viewConfiguration.touchSlop
                        ) {
                            return@awaitEachGesture
                        }
                        if (!touch.pressed) {
                            if (touch.isConsumed) return@awaitEachGesture
                            if (double) {
                                touch.consume()
                                focused = true
                            } else {
                                previous = touch.uptimeMillis
                                previousPoint = touch.position
                                tap()
                            }
                        }
                    } while (touch.pressed)
                }
            },
    ) { content() }
    if (focused) {
        SingleMessageReaderDialog(text = text, onDismiss = { focused = false })
    }
}
