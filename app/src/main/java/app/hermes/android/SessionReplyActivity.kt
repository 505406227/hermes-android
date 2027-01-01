package app.hermes.android

import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBubbleBoundsSpec
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconTouchButton
import app.hermes.android.designsystem.HermesTheme

internal const val EXTRA_BUBBLE_AUTO_VOICE = "hermes.bubble.auto_voice"

/** Pure matte foreground bottom sheet for bubble reply, dictation, draft recovery and confirmations. */
class SessionReplyActivity : ComponentActivity() {
    private val ticket get() = intent.getStringExtra(PHONE_ASSIST_TOKEN)
    private var requestingAudioPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestingAudioPermission = savedInstanceState?.getBoolean(KEY_REQUESTING_AUDIO_PERMISSION, false) == true
        if (SessionBubbleHost.editing(ticket) == null) {
            SessionBubbleHost.current?.takeIf { !it.isAvailable() }?.close()
            return finish()
        }
        configureSheetWindow()
        setFinishOnTouchOutside(true)
        setContent {
            ProvideActivityHermesLocale {
                val host = SessionBubbleHost.editing(ticket)
                if (host == null) {
                    LaunchedEffect(Unit) { finish() }
                    return@ProvideActivityHermesLocale
                }
                SelfAppControlGuard.ProtectScreen()
                BackHandler { finish() }
                HermesTheme(host.appearance) {
                    val scheme = HermesDesign.colors
                    val spacing = HermesDesign.dimens.spacing
                    val spec = HermesBubbleBoundsSpec.Default
                    val draft = host.draft
                    var listening by remember { mutableStateOf(false) }
                    var autoVoiceConsumed by rememberSaveable { mutableStateOf(false) }
                    val autoVoiceRequested = intent.getBooleanExtra(EXTRA_BUBBLE_AUTO_VOICE, false)
                    LaunchedEffect(draft.recovery != null) {
                        if (draft.recovery != null) {
                            autoVoiceConsumed = true
                            requestingAudioPermission = false
                        }
                    }
                    val blocked = blockedCommandNotice(draft.text)
                    val sheetShape = RoundedCornerShape(topStart = spec.cornerRadius, topEnd = spec.cornerRadius)

                    Surface(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .imePadding()
                                .navigationBarsPadding(),
                        shape = sheetShape,
                        color = scheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, scheme.outlineVariant),
                        tonalElevation = 0.dp,
                        shadowElevation = 0.dp,
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = spacing.lg)
                                    .padding(bottom = spacing.md),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            HermesBottomSheetHandle()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = host.session.displayTitle.ifBlank { "回到会话" },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = scheme.onSurface,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .clickable { host.openConversation(ticket) }
                                            .padding(vertical = 10.dp),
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
                                Surface(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 48.dp)
                                            .clickable(role = Role.Button) { host.openConversation(ticket) },
                                    shape = RoundedCornerShape(HermesDesign.dimens.radii.pill),
                                    color = scheme.secondaryContainer,
                                    contentColor = scheme.onSecondaryContainer,
                                    tonalElevation = 0.dp,
                                    shadowElevation = 0.dp,
                                ) {
                                    Row(
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = spacing.lg, vertical = 12.dp),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "回到会话处理待确认请求",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                            normalizeBubbleReply(host.session.bubbleAnswer())?.let { replyText ->
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(HermesDesign.dimens.radii.card),
                                    color = scheme.surfaceContainer,
                                    tonalElevation = 0.dp,
                                    shadowElevation = 0.dp,
                                ) {
                                    SelectionContainer {
                                        Text(
                                            text = replyText,
                                            color = scheme.onSurface,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier =
                                                Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(max = spec.keyboardBodyMaxHeight)
                                                    .verticalScroll(rememberScrollState())
                                                    .padding(horizontal = spacing.md, vertical = 10.dp),
                                        )
                                    }
                                }
                            }
                            val saved = draft.recovery
                            if (saved != null) {
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(HermesDesign.dimens.radii.card),
                                    color = scheme.surfaceContainer,
                                    border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.65f)),
                                    tonalElevation = 0.dp,
                                    shadowElevation = 0.dp,
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(spacing.md),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = if (saved.uncertain) "上次发送结果待核对，请先查看原会话" else "有未发送的气泡草稿",
                                            color = scheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                        SelectionContainer {
                                            Text(
                                                text = saved.text,
                                                color = scheme.onSurface,
                                                style = MaterialTheme.typography.bodyMedium,
                                                modifier =
                                                    Modifier
                                                        .fillMaxWidth()
                                                        .heightIn(max = 144.dp)
                                                        .verticalScroll(rememberScrollState()),
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            HermesButton(
                                                text = "丢弃",
                                                onClick = { draft.resolveRecovery(false) },
                                                style = HermesButtonStyle.Text,
                                                destructive = true,
                                            )
                                            HermesButton(
                                                text = "恢复到输入框",
                                                onClick = { draft.resolveRecovery(true) },
                                                style = HermesButtonStyle.Tonal,
                                            )
                                        }
                                    }
                                }
                            } else {
                                GuideField(
                                    value = draft.text,
                                    recording = { listening = it },
                                    enabled = !draft.sending,
                                    autoStartVoice = autoVoiceRequested && !autoVoiceConsumed,
                                    onAutoVoiceConsumed = { autoVoiceConsumed = true },
                                    onAudioPermissionRequestChange = { requestingAudioPermission = it },
                                    canListen = { SessionBubbleHost.editing(ticket) != null },
                                ) { draft.text = it }
                            }
                            (draft.failure ?: blocked)?.let { message ->
                                Text(
                                    text = message,
                                    color = scheme.error,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val action = host.action
                                val turn = host.session.live
                                HermesButton(
                                    text = "收起",
                                    onClick = { finish() },
                                    style = HermesButtonStyle.Tonal,
                                )
                                HermesButton(
                                    text = action?.let { if (draft.text.isLongBubbleText()) "${it.label}全文" else it.label } ?: "暂不可发送",
                                    onClick = { host.send(ticket, action, turn) },
                                    style = HermesButtonStyle.Primary,
                                    leadingIcon =
                                        if (action == ComposerAction.Send ||
                                            action == ComposerAction.Queue ||
                                            action == ComposerAction.Interject
                                        ) {
                                            AppIconName.Send
                                        } else {
                                            null
                                        },
                                    enabled =
                                        action != null &&
                                            !listening &&
                                            !draft.sending &&
                                            draft.recovery == null &&
                                            draft.text.isNotBlank() &&
                                            blocked == null,
                                )
                            }
                        }
                    }
                }
            }
        }
        configureSheetWindow()
    }

    override fun onStart() {
        super.onStart()
        if (SessionBubbleHost.editing(ticket) == null) {
            SessionBubbleHost.current?.takeIf { !it.isAvailable() }?.close()
            finish()
            return
        }
        configureSheetWindow()
    }

    override fun onResume() {
        super.onResume()
        if (SessionBubbleHost.editing(ticket) == null) {
            SessionBubbleHost.current?.takeIf { !it.isAvailable() }?.close()
            finish()
        }
    }

    private fun configureSheetWindow() {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(0.28f)
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.setGravity(Gravity.BOTTOM)
        window.decorView.setPadding(0, 0, 0, 0)
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_REQUESTING_AUDIO_PERMISSION, requestingAudioPermission)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        if (!isFinishing &&
            !isChangingConfigurations &&
            (!requestingAudioPermission || SessionBubbleHost.editing(ticket) == null)
        ) {
            finish()
        }
        super.onStop()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) SessionBubbleHost.dismissEditor(ticket)
        super.onDestroy()
    }

    private companion object {
        const val KEY_REQUESTING_AUDIO_PERMISSION = "requesting_audio_permission"
    }
}
