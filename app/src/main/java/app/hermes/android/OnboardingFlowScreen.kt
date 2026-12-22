package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Progressive, skippable, single-handed first-run onboarding flow (Section X).
 *
 * Covers connection choice (local / hosted / self-hosted), provider setup entry, first agent,
 * contextual permission rationales (without auto-prompting system permissions), Make-It-Yours
 * OKLCH theme preview, and starter ideas that pre-fill the composer without auto-sending.
 */
@Composable
internal fun OnboardingFlowScreen(
    snapshot: OnboardingSnapshot,
    onSelectConnection: (OnboardingConnectionChoice) -> Unit,
    onOpenProviderSetup: (OnboardingConnectionChoice) -> Unit,
    onUpdateAgentName: (String) -> Unit,
    onRequestPermission: (OnboardingPermissionPreview) -> Unit,
    onSelectTheme: (presetId: String, accent: AccentSelection) -> Unit,
    onSelectStarterIdea: (OnboardingStarterIdea) -> Unit,
    onAdvance: () -> Unit,
    onPrevious: () -> Unit,
    onSkip: () -> Unit,
    onComplete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val step = snapshot.currentStep
    val totalSteps = OnboardingStep.entries.size

    Surface(
        modifier = modifier.fillMaxSize().testTag("onboarding-flow-screen"),
        color = scheme.background,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
        ) {
            // Top bar: progressive pill dots + always-accessible Skip
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    for (entry in OnboardingStep.entries) {
                        val active = entry == step
                        val done = entry in snapshot.completedSteps
                        Box(
                            modifier =
                                Modifier
                                    .width(if (active) 20.dp else 6.dp)
                                    .height(6.dp)
                                    .clip(CircleShape)
                                    .background(
                                        when {
                                            active -> scheme.primary
                                            done -> scheme.primary.copy(alpha = 0.45f)
                                            else -> scheme.outlineVariant
                                        },
                                    ),
                        )
                    }
                }
                TextButton(
                    onClick = onSkip,
                    modifier = Modifier.testTag("onboarding-skip"),
                ) {
                    Text(if (snapshot.replaying) "关闭" else "跳过")
                }
            }

            Spacer(Modifier.height(12.dp))
            Text(
                text = "第 ${step.ordinal + 1} / $totalSteps 步",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.primary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = step.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onBackground,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = step.subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))

            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (step) {
                    OnboardingStep.WELCOME_CONNECTION ->
                        ConnectionChoiceStep(
                            selected = snapshot.selectedConnection,
                            onSelect = onSelectConnection,
                        )
                    OnboardingStep.PROVIDER_SETUP ->
                        ProviderSetupStep(
                            connection = snapshot.selectedConnection ?: OnboardingConnectionChoice.LOCAL_DEVICE,
                            onConfigureProvider = onOpenProviderSetup,
                        )
                    OnboardingStep.FIRST_AGENT ->
                        FirstAgentStep(
                            initialName = snapshot.selectedAgentName,
                            onNameChange = onUpdateAgentName,
                        )
                    OnboardingStep.CONTEXTUAL_PERMISSIONS ->
                        ContextualPermissionsStep(onRequest = onRequestPermission)
                    OnboardingStep.BASIC_PREFERENCES ->
                        MakeItYoursStep(
                            selectedPresetId = snapshot.selectedPresetId,
                            selectedAccent = snapshot.selectedAccent,
                            onSelectTheme = onSelectTheme,
                        )
                    OnboardingStep.FIRST_CHAT_STARTERS ->
                        StarterIdeasStep(
                            ideas = OnboardingDefaults.starterIdeas,
                            onPick = { idea ->
                                onSelectStarterIdea(idea)
                                onComplete()
                            },
                        )
                }
            }

            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (step.previous() != null) {
                    OutlinedButton(
                        onClick = onPrevious,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("上一步")
                    }
                }
                val isLast = step.next() == null
                Button(
                    onClick = if (isLast) onComplete else onAdvance,
                    modifier = Modifier.weight(1.4f).testTag("onboarding-primary-next"),
                ) {
                    Text(if (isLast) "进入对话" else "继续")
                }
            }
        }
    }
}

@Composable
private fun ConnectionChoiceStep(
    selected: OnboardingConnectionChoice?,
    onSelect: (OnboardingConnectionChoice) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    for (choice in OnboardingConnectionChoice.entries) {
        val active = selected == choice
        val icon =
            when (choice) {
                OnboardingConnectionChoice.LOCAL_DEVICE -> AppIconName.Bolt
                OnboardingConnectionChoice.HOSTED_CLOUD -> AppIconName.Cloud
                OnboardingConnectionChoice.SELF_HOSTED -> AppIconName.Server
            }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (active) scheme.primaryContainer.copy(alpha = 0.55f) else scheme.surfaceVariant.copy(alpha = 0.5f))
                    .border(
                        width = if (active) 2.dp else 1.dp,
                        color = if (active) scheme.primary else scheme.outlineVariant,
                        shape = RoundedCornerShape(16.dp),
                    )
                    .clickable(role = Role.RadioButton) { onSelect(choice) }
                    .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(icon, size = 24.dp, tint = if (active) scheme.primary else scheme.onSurfaceVariant)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(choice.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(choice.description, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            if (active) AppIcon(AppIconName.Check, size = 20.dp, tint = scheme.primary)
        }
    }
}

@Composable
private fun ProviderSetupStep(
    connection: OnboardingConnectionChoice,
    onConfigureProvider: (OnboardingConnectionChoice) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val hint =
        when (connection) {
            OnboardingConnectionChoice.LOCAL_DEVICE ->
                "本机模式支持直接登录 Nous / Codex / MiniMax / Grok，或填入 OpenAI、Claude、Gemini、DeepSeek、Ollama 等接口。"
            OnboardingConnectionChoice.HOSTED_CLOUD ->
                "登录后会自动同步你云端实例的模型与可用额度，也可随时在设置中追加自定义提供商。"
            OnboardingConnectionChoice.SELF_HOSTED ->
                "连接你的自托管站点后将直接复用服务端已配置的模型列表与权限策略。"
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.surfaceVariant.copy(alpha = 0.5f))
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(connection.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(hint, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
        OutlinedButton(
            onClick = { onConfigureProvider(connection) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("立即配置连接与模型")
        }
        Text(
            "也可以先点「继续」完成预览，稍后在「设置 → 模型与提供商」中配置。",
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun FirstAgentStep(
    initialName: String,
    onNameChange: (String) -> Unit,
) {
    var draft by rememberSaveable { mutableStateOf(initialName) }
    val presets = listOf("Hermes", "开发搭档", "阅读与研究", "日程管家")
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = draft,
            onValueChange = {
                draft = it.take(48)
                onNameChange(draft)
            },
            label = { Text("首个助手名称") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (preset in presets) {
                FilterChip(
                    selected = draft == preset,
                    onClick = {
                        draft = preset
                        onNameChange(preset)
                    },
                    label = { Text(preset) },
                )
            }
        }
    }
}

@Composable
private fun ContextualPermissionsStep(onRequest: (OnboardingPermissionPreview) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    for (perm in OnboardingPermissionPreview.entries) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.surfaceVariant.copy(alpha = 0.45f))
                    .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(perm.icon, size = 22.dp, tint = scheme.primary)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(perm.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(perm.rationale, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            TextButton(onClick = { onRequest(perm) }) {
                Text("按需开启")
            }
        }
    }
}

@Composable
private fun MakeItYoursStep(
    selectedPresetId: String,
    selectedAccent: AccentSelection,
    onSelectTheme: (String, AccentSelection) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val featured =
        remember {
            listOf(
                ThemePresetCatalog.windowLight,
                ThemePresetCatalog.forest,
                ThemePresetCatalog.nous,
                ThemePresetCatalog.catppuccin,
                ThemePresetCatalog.github,
                ThemePresetCatalog.midnight,
            )
        }
    val previewPack =
        remember(selectedPresetId, selectedAccent) {
            val preset = ThemePresetCatalog.byId(selectedPresetId) ?: ThemePresetCatalog.windowLight
            ThemePackV2(
                id = preset.id,
                name = preset.name,
                presetId = preset.id,
                accent = selectedAccent,
                tintBackground = true,
            )
        }
    val previewTokens = remember(previewPack, isDark) { previewPack.resolveTokens(isDark) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Mini OKLCH live preview
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(previewTokens.bgPrimary.toComposeColor())
                    .border(1.dp, previewTokens.borderDefault.toComposeColor(), RoundedCornerShape(16.dp))
                    .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = previewPack.name,
                color = previewTokens.textPrimary.toComposeColor(),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Box(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(previewTokens.bgUserBubble.toComposeColor())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "你好 Hermes，一起开始吧！",
                    color = previewTokens.textPrimary.toComposeColor(),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (preset in featured) {
                FilterChip(
                    selected = selectedPresetId == preset.id,
                    onClick = { onSelectTheme(preset.id, selectedAccent) },
                    label = { Text(preset.name) },
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = selectedAccent == AccentSelection.ThemeDefault,
                onClick = { onSelectTheme(selectedPresetId, AccentSelection.ThemeDefault) },
                label = { Text("默认色") },
            )
            for (swatch in AccentSwatch.entries) {
                val color = (parseHexArgb(swatch.hex(isDark)) ?: 0xFF3B82F6.toInt()).toComposeColor()
                FilterChip(
                    selected = selectedAccent == AccentSelection.Preset(swatch),
                    onClick = { onSelectTheme(selectedPresetId, AccentSelection.Preset(swatch)) },
                    leadingIcon = { Box(Modifier.size(12.dp).clip(CircleShape).background(color)) },
                    label = { Text(swatch.label) },
                )
            }
        }
    }
}

@Composable
private fun StarterIdeasStep(
    ideas: List<OnboardingStarterIdea>,
    onPick: (OnboardingStarterIdea) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    for (idea in ideas) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(scheme.surfaceVariant.copy(alpha = 0.5f))
                    .border(1.dp, scheme.outlineVariant, RoundedCornerShape(16.dp))
                    .clickable { onPick(idea) }
                    .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(idea.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(idea.category, style = MaterialTheme.typography.labelSmall, color = scheme.primary)
            }
            Text(idea.prompt, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
    }
}
