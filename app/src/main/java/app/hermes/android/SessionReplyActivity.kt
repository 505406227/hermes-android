package app.hermes.android

import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleBoundsSpec
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesTheme

/** This small foreground dialog never requests access to another app. */
class SessionReplyActivity : ComponentActivity() {
    private val ticket get() = intent.getStringExtra(PHONE_ASSIST_TOKEN)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (SessionBubbleHost.editing(ticket) == null) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setGravity(Gravity.BOTTOM)
        setFinishOnTouchOutside(true)
        setContent {
            val host = SessionBubbleHost.editing(ticket)
            if (host == null) {
                LaunchedEffect(Unit) { finish() }
                return@setContent
            }
            BackHandler { finish() }
            HermesTheme(host.appearance) {
                val draft = host.draft
                var listening by remember { mutableStateOf(false) }
                val blocked = blockedCommandNotice(draft.text)
                val spec = HermesBubbleBoundsSpec.Default
                val spacing = HermesDesign.dimens.spacing
                Surface(shape = RoundedCornerShape(spec.cornerRadius)) {
                    Column(
                        Modifier.padding(horizontal = spacing.lg, vertical = spacing.sm).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                host.session.displayTitle.ifBlank { "回到会话" },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleMedium,
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .clickable { host.openConversation(ticket) }
                                        .padding(vertical = 12.dp),
                            )
                            HermesIconTouchButton(
                                icon = HermesIcon.Trash,
                                contentDescription = "关闭气泡",
                                onClick = {
                                    host.close()
                                    finish()
                                },
                            )
                        }
                        if (host.pendingConfirmation) {
                            Button(onClick = { host.openConversation(ticket) }, modifier = Modifier.fillMaxWidth()) {
                                Text("回到会话处理待确认请求")
                            }
                        }
                        host.session.bubbleAnswer()?.let {
                            SelectionContainer {
                                Text(it, Modifier.heightIn(max = spec.keyboardBodyMaxHeight).verticalScroll(rememberScrollState()))
                            }
                        }
                        val saved = draft.recovery
                        if (saved != null) {
                            Text(if (saved.uncertain) "上次发送结果待核对，请先查看原会话" else "有未发送的气泡草稿")
                            SelectionContainer {
                                Text(saved.text, Modifier.heightIn(max = 144.dp).verticalScroll(rememberScrollState()))
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                TextButton(onClick = { draft.resolveRecovery(false) }) { Text("丢弃") }
                                TextButton(onClick = { draft.resolveRecovery(true) }) { Text("恢复到输入框") }
                            }
                        } else {
                            GuideField(draft.text, { listening = it }, enabled = !draft.sending) { draft.text = it }
                        }
                        (draft.failure ?: blocked)?.let { message ->
                            Text(message, color = MaterialTheme.colorScheme.error)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            val action = host.action
                            val turn = host.session.live
                            TextButton(onClick = { finish() }) { Text("收起") }
                            Button(
                                onClick = { host.send(ticket, action, turn) },
                                enabled = action != null && !listening && !draft.sending && draft.text.isNotBlank() && blocked == null,
                            ) { Text(action?.let { if (draft.text.isLongBubbleText()) "${it.label}全文" else it.label } ?: "暂不可发送") }
                        }
                    }
                }
            }
        }
    }

    override fun onStop() {
        if (!isFinishing && !isChangingConfigurations) finish()
        super.onStop()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) SessionBubbleHost.editing(ticket)?.dismiss(ticket)
        super.onDestroy()
    }
}
