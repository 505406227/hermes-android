package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors

@Immutable
internal data class LiveVoiceCallUiState(
    val serverLabel: String = "本机",
    val profile: String = "default",
    val phase: LiveVoiceCallPhase = LiveVoiceCallPhase.IDLE,
    val config: VoiceConfigSnapshot = VoiceConfigSnapshot(),
    val status: LiveVoiceStatus = LiveVoiceStatus(),
    val selectedMode: LiveVoiceChatMode = LiveVoiceChatMode.AUTO,
    val selectedSttProvider: String = VoiceSttProvider.LOCAL.wireValue,
    val selectedTtsProvider: String = VoiceTtsProvider.EDGE.wireValue,
    val selectedGeminiModel: String = "",
    val selectedGeminiVoice: String = "",
    val selectedElevenLabsVoiceId: String = "",
    val geminiModels: List<GeminiLiveModelInfo> = emptyList(),
    val geminiVoices: List<String> = emptyList(),
    val elevenLabsVoices: List<ElevenLabsVoiceOption> = emptyList(),
    val captions: List<LiveVoiceCaption> = emptyList(),
    val muted: Boolean = false,
    val speakerphone: Boolean = true,
    val loading: Boolean = false,
    val error: String? = null,
    val activeDisclosure: LiveVoiceEngineDisclosure? = null,
    val blockedReason: String? = null,
    val pendingStartConfirmation: LiveVoiceStartPlan.Ready? = null,
    val micPermissionPermanentlyDenied: Boolean = false,
) {
    val inCall: Boolean
        get() =
            phase in
                setOf(
                    LiveVoiceCallPhase.CONNECTING,
                    LiveVoiceCallPhase.LISTENING,
                    LiveVoiceCallPhase.THINKING,
                    LiveVoiceCallPhase.SPEAKING,
                    LiveVoiceCallPhase.INTERRUPTED_BARGE_IN,
                    LiveVoiceCallPhase.MUTED,
                )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LiveVoiceCallScreen(
    state: LiveVoiceCallUiState,
    onStartCall: () -> Unit = {},
    onEndCall: () -> Unit = {},
    onTriggerBargeIn: () -> Unit = {},
    onResumeListening: () -> Unit = {},
    onToggleMute: () -> Unit = {},
    onToggleSpeakerphone: () -> Unit = {},
    onSelectMode: (LiveVoiceChatMode) -> Unit = {},
    onSelectSttProvider: (String) -> Unit = {},
    onSelectTtsProvider: (String) -> Unit = {},
    onSelectGeminiModel: (String) -> Unit = {},
    onSelectGeminiVoice: (String) -> Unit = {},
    onSelectElevenLabsVoice: (String) -> Unit = {},
    onRefreshConfig: () -> Unit = {},
    onOpenSystemTtsSettings: (() -> Unit)? = null,
    onConfirmStartCall: () -> Unit = {},
    onDismissStartConfirmation: () -> Unit = {},
    onOpenMicSettings: (() -> Unit)? = null,
    onBack: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val reducedMotion = rememberReducedMotion()
    var showVoiceSettingsDialog by rememberSaveable { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    val pulseScale =
        if (reducedMotion || state.phase !in setOf(LiveVoiceCallPhase.LISTENING, LiveVoiceCallPhase.SPEAKING)) {
            1f
        } else {
            val transition = rememberInfiniteTransition(label = "liveVoiceOrb")
            val animated by transition.animateFloat(
                initialValue = 0.94f,
                targetValue = 1.08f,
                animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
                label = "liveVoicePulse",
            )
            animated
        }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(scheme.surface)
                .statusBarsPadding()
                .navigationBarsPadding()
                .displayCutoutPadding(),
    ) {
        HermesPageTopBar(
            title = "实时全双工语音",
            onBack = onBack,
            action = {
                HermesIconButton(
                    icon = AppIconName.Settings,
                    contentDescription = "语音模式与音色配置",
                    onClick = { showVoiceSettingsDialog = true },
                )
                HermesIconButton(
                    icon = AppIconName.Refresh,
                    contentDescription = "刷新语音服务状态",
                    onClick = onRefreshConfig,
                    enabled = !state.loading,
                )
            },
        )

        // Scope & resolved engine header
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "${state.serverLabel} · Agent: ${state.profile}",
                    style = MaterialTheme.typography.labelLarge,
                    color = scheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        buildString {
                            append("模式: ${state.selectedMode.label} · 引擎: ${state.status.resolvedEngine.label}")
                            val usingGemini =
                                state.selectedMode == LiveVoiceChatMode.GEMINI_LIVE ||
                                    state.status.resolvedEngine == LiveVoiceChatMode.GEMINI_LIVE
                            if (usingGemini && state.selectedGeminiVoice.isNotBlank()) {
                                append(" · Gemini 音色: ${state.selectedGeminiVoice}")
                            }
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HermesButton(
                text = "系统 TTS",
                style = HermesButtonStyle.Text,
                onClick = {
                    if (onOpenSystemTtsSettings != null) {
                        onOpenSystemTtsSettings()
                    } else {
                        openAndroidTtsSettings(context)
                    }
                },
            )
        }

        // Mode switcher strip
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            state.status.supportedModes.forEach { mode ->
                HermesFilterChip(
                    label = mode.label,
                    selected = state.selectedMode == mode,
                    enabled = !state.inCall,
                    onClick = { onSelectMode(mode) },
                )
            }
        }

        val activeDisclosure = state.activeDisclosure
        if (!state.inCall && (activeDisclosure != null || !state.blockedReason.isNullOrBlank())) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .hermesTonalSurface(HermesSurfaceLevel.Low, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (activeDisclosure != null) {
                    Text(
                        text = "目标服务：${activeDisclosure.externalDestination}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurface,
                    )
                    Text(
                        text = activeDisclosure.billingNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (!state.blockedReason.isNullOrBlank()) {
                    Text(
                        text = state.blockedReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = semantic.danger,
                    )
                }
            }
        }

        if (!state.error.isNullOrBlank()) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(semantic.dangerContainer)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(text = state.error, color = semantic.onDangerContainer, style = MaterialTheme.typography.bodySmall)
                if (state.micPermissionPermanentlyDenied && onOpenMicSettings != null) {
                    HermesButton(
                        text = "前往系统设置开启麦克风",
                        style = HermesButtonStyle.Tonal,
                        onClick = onOpenMicSettings,
                    )
                }
            }
        }

        // Voice activity orb
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val orbBg =
                when (state.phase) {
                    LiveVoiceCallPhase.SPEAKING -> scheme.tertiaryContainer
                    LiveVoiceCallPhase.LISTENING -> scheme.primaryContainer
                    LiveVoiceCallPhase.INTERRUPTED_BARGE_IN -> semantic.warningContainer
                    LiveVoiceCallPhase.ERROR -> semantic.dangerContainer
                    else -> scheme.surfaceContainerHigh
                }
            val orbTint =
                when (state.phase) {
                    LiveVoiceCallPhase.SPEAKING -> scheme.onTertiaryContainer
                    LiveVoiceCallPhase.LISTENING -> scheme.onPrimaryContainer
                    LiveVoiceCallPhase.ERROR -> semantic.onDangerContainer
                    else -> scheme.onSurface
                }
            Box(
                modifier =
                    Modifier
                        .size(88.dp)
                        .graphicsLayer {
                            scaleX = pulseScale
                            scaleY = pulseScale
                        }.clip(CircleShape)
                        .background(orbBg),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    name = if (state.phase == LiveVoiceCallPhase.SPEAKING) AppIconName.Speaker else AppIconName.Mic,
                    size = 34.dp,
                    tint = orbTint,
                )
            }
            Text(
                text = state.phase.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
            )
        }

        // Live captions area
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (state.captions.isEmpty()) {
                item(key = "live_voice_empty") {
                    Text(
                        text = "开始实时语音通话后，这里会实时展示双工字幕与打断状态。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            } else {
                items(state.captions, key = { it.id }) { caption ->
                    LiveVoiceCaptionBubble(caption = caption)
                }
            }
        }

        // Bottom call controls
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.inCall) {
                HermesButton(
                    text = if (state.muted) "取消静音" else "静音",
                    style = HermesButtonStyle.Tonal,
                    onClick = onToggleMute,
                )
                if (state.config.bargeInSupported &&
                    (state.phase == LiveVoiceCallPhase.SPEAKING || state.phase == LiveVoiceCallPhase.THINKING)
                ) {
                    HermesButton(
                        text = "打断",
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Stop,
                        onClick = onTriggerBargeIn,
                    )
                }
                if (state.phase == LiveVoiceCallPhase.INTERRUPTED_BARGE_IN) {
                    HermesButton(
                        text = "继续聆听",
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Mic,
                        onClick = onResumeListening,
                    )
                }
                HermesButton(
                    text = if (state.speakerphone) "扬声器" else "听筒",
                    style = HermesButtonStyle.Tonal,
                    onClick = onToggleSpeakerphone,
                )
                HermesButton(
                    text = "挂断",
                    style = HermesButtonStyle.Danger,
                    onClick = onEndCall,
                )
            } else {
                HermesButton(
                    text = "开始实时语音",
                    leadingIcon = AppIconName.Mic,
                    enabled = !state.loading && state.blockedReason.isNullOrBlank(),
                    onClick = onStartCall,
                )
            }
        }
    }

    val confirmPlan = state.pendingStartConfirmation
    if (confirmPlan != null) {
        AlertDialog(
            onDismissRequest = onDismissStartConfirmation,
            title = { Text("确认发起 ${confirmPlan.targetEngine.label} 通话") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "实例：${state.serverLabel} · Agent：${state.profile}",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        text = "外发目标：${confirmPlan.disclosure.externalDestination}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    confirmPlan.disclosure.authSource?.takeIf { it.isNotBlank() }?.let { src ->
                        Text(
                            text = "凭据来源：$src",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = confirmPlan.disclosure.billingNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = onConfirmStartCall) { Text("确认开始通话") }
            },
            dismissButton = {
                TextButton(onClick = onDismissStartConfirmation) { Text("取消") }
            },
        )
    }

    if (showVoiceSettingsDialog) {
        LiveVoiceProviderConfigDialog(
            state = state,
            onSelectStt = onSelectSttProvider,
            onSelectTts = onSelectTtsProvider,
            onSelectGeminiModel = onSelectGeminiModel,
            onSelectGeminiVoice = onSelectGeminiVoice,
            onSelectElevenLabsVoice = onSelectElevenLabsVoice,
            onOpenSystemTts = {
                if (onOpenSystemTtsSettings != null) {
                    onOpenSystemTtsSettings()
                } else {
                    openAndroidTtsSettings(context)
                }
            },
            onDismiss = { showVoiceSettingsDialog = false },
        )
    }
}

@Composable
private fun LiveVoiceCaptionBubble(caption: LiveVoiceCaption) {
    val scheme = MaterialTheme.colorScheme
    val level =
        when (caption.speaker) {
            LiveCaptionSpeaker.USER -> HermesSurfaceLevel.High
            LiveCaptionSpeaker.ASSISTANT -> HermesSurfaceLevel.Low
            LiveCaptionSpeaker.SYSTEM -> HermesSurfaceLevel.Lowest
        }
    val prefix =
        when (caption.speaker) {
            LiveCaptionSpeaker.USER -> "我"
            LiveCaptionSpeaker.ASSISTANT -> "Hermes"
            LiveCaptionSpeaker.SYSTEM -> "系统"
        }
    val suffix =
        buildString {
            if (!caption.isFinal) append(" · 识别中…")
            if (caption.interrupted) append(" · [已打断]")
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesTonalSurface(level, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = "$prefix$suffix",
            style = MaterialTheme.typography.labelSmall,
            color = if (caption.speaker == LiveCaptionSpeaker.USER) scheme.primary else scheme.onSurfaceVariant,
        )
        Text(
            text = caption.text,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurface,
        )
    }
}

@Composable
private fun LiveVoiceProviderConfigDialog(
    state: LiveVoiceCallUiState,
    onSelectStt: (String) -> Unit,
    onSelectTts: (String) -> Unit,
    onSelectGeminiModel: (String) -> Unit,
    onSelectGeminiVoice: (String) -> Unit,
    onSelectElevenLabsVoice: (String) -> Unit,
    onOpenSystemTts: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("语音引擎与音色设置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("语音识别 (STT)", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    state.config.availableSttProviders.forEach { provider ->
                        val label = VoiceSttProvider.fromWire(provider)?.label ?: provider
                        HermesFilterChip(
                            label = label,
                            selected = state.selectedSttProvider == provider,
                            onClick = { onSelectStt(provider) },
                        )
                    }
                }
                Text("语音合成 (TTS)", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    state.config.availableTtsProviders.forEach { provider ->
                        val label = VoiceTtsProvider.fromWire(provider)?.label ?: provider
                        HermesFilterChip(
                            label = label,
                            selected = state.selectedTtsProvider == provider,
                            onClick = { onSelectTts(provider) },
                        )
                    }
                }
                if (state.geminiModels.isNotEmpty()) {
                    Text("Gemini Live 模型", style = MaterialTheme.typography.labelLarge)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        state.geminiModels.forEach { model ->
                            HermesFilterChip(
                                label = model.displayName,
                                selected = state.selectedGeminiModel == model.id,
                                onClick = { onSelectGeminiModel(model.id) },
                            )
                        }
                    }
                }
                if (state.geminiVoices.isNotEmpty() || state.selectedGeminiVoice.isNotBlank()) {
                    Text("Gemini Live 音色", style = MaterialTheme.typography.labelLarge)
                    if (state.geminiVoices.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            state.geminiVoices.forEach { voice ->
                                HermesFilterChip(
                                    label = voice,
                                    selected = state.selectedGeminiVoice == voice,
                                    onClick = { onSelectGeminiVoice(voice) },
                                )
                            }
                        }
                    } else {
                        Text(
                            text = "当前音色：${state.selectedGeminiVoice}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (state.elevenLabsVoices.isNotEmpty()) {
                    Text("ElevenLabs 音色", style = MaterialTheme.typography.labelLarge)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        state.elevenLabsVoices.forEach { voice ->
                            HermesFilterChip(
                                label = voice.name,
                                selected = state.selectedElevenLabsVoiceId == voice.voiceId,
                                onClick = { onSelectElevenLabsVoice(voice.voiceId) },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                HermesButton(
                    text = "打开 Android 系统 TTS 语音设置",
                    style = HermesButtonStyle.Tonal,
                    onClick = onOpenSystemTts,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}
