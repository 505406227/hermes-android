package app.hermes.android

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Skippable, replayable Spotlight / Coach Mark / Guided Tour overlay for scene-gated discovery.
 */
@Composable
internal fun FeatureSpotlightOverlay(
    cue: DiscoveryCue?,
    onAcknowledge: (DiscoveryCue) -> Unit,
    onDismissForever: (DiscoveryCue) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = LocalReduceMotion.current
    AnimatedVisibility(
        visible = cue != null,
        enter = if (reduceMotion) EnterTransition.None else fadeIn(),
        exit = if (reduceMotion) ExitTransition.None else fadeOut(),
        modifier = modifier,
    ) {
        val activeCue = cue ?: return@AnimatedVisibility
        var stepIndex by remember(activeCue.id) { mutableIntStateOf(0) }
        val steps = activeCue.tourSteps
        val hasTour = steps.isNotEmpty()
        val currentStep = steps.getOrNull(stepIndex)
        val isLastStep = !hasTour || stepIndex >= steps.lastIndex

        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.56f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onAcknowledge(activeCue) },
                    )
                    .padding(24.dp)
                    .testTag("feature-spotlight-overlay"),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
                        .semantics { liveRegion = LiveRegionMode.Polite },
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 6.dp,
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIcon(AppIconName.Sparkle, size = 20.dp, tint = MaterialTheme.colorScheme.primary)
                            Text(
                                text =
                                    when (activeCue.style) {
                                        DiscoveryCueStyle.GUIDED_TOUR ->
                                            if (hasTour) "功能导览 · ${stepIndex + 1}/${steps.size}" else "功能导览"
                                        DiscoveryCueStyle.COACH_MARK -> "快捷提示"
                                        DiscoveryCueStyle.SPOTLIGHT -> "场景聚焦"
                                        DiscoveryCueStyle.TOOLTIP -> "小贴士"
                                        DiscoveryCueStyle.WHATS_NEW -> "版本更新"
                                    },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        TextButton(onClick = { onDismissForever(activeCue) }) {
                            Text("不再提示")
                        }
                    }

                    Text(
                        text = currentStep?.title ?: activeCue.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = currentStep?.body ?: activeCue.body,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (hasTour && stepIndex > 0) {
                            TextButton(onClick = { stepIndex-- }) {
                                Text("上一步")
                            }
                        }
                        Button(
                            onClick = {
                                if (isLastStep) {
                                    onAcknowledge(activeCue)
                                } else {
                                    stepIndex++
                                }
                            },
                        ) {
                            Text(if (isLastStep) activeCue.actionLabel else "下一步")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Lightweight inline non-blocking contextual tooltip banner for first-time scene arrival.
 */
@Composable
internal fun ContextualTooltipBanner(
    cue: DiscoveryCue?,
    onAcknowledge: (DiscoveryCue) -> Unit,
    onDismiss: (DiscoveryCue) -> Unit,
    modifier: Modifier = Modifier,
) {
    val active = cue ?: return
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(scheme.primaryContainer.copy(alpha = 0.45f))
                .border(1.dp, scheme.primary.copy(alpha = 0.35f), RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("contextual-tooltip-banner"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(AppIconName.Sparkle, size = 20.dp, tint = scheme.primary)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(active.title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Text(active.body, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        TextButton(onClick = { onAcknowledge(active) }) {
            Text(active.actionLabel)
        }
        TextButton(onClick = { onDismiss(active) }) {
            Text("关闭")
        }
    }
}

/**
 * Upgrade-only What's New bottom sheet. Never appears on fresh installs before onboarding completes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WhatsNewSheet(
    release: WhatsNewRelease,
    onDismiss: () -> Unit,
    onTryThemes: (() -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "版本 ${release.versionName}（构建 ${release.versionCode}）",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.primary,
            )
            Text(
                text = release.headline,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            for (item in release.highlights) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    AppIcon(item.icon, size = 22.dp, tint = scheme.primary)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(item.description, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (onTryThemes != null) {
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onTryThemes()
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("体验新主题")
                    }
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("开始使用")
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}

/**
 * Reusable empty-state guidance card with direct action hooks.
 */
@Composable
internal fun DiscoveryEmptyStateCard(
    guide: EmptyStateGuide,
    onPrimaryAction: () -> Unit,
    onSecondaryAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(scheme.surfaceVariant.copy(alpha = 0.45f))
                .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(guide.icon, size = 32.dp, tint = scheme.primary)
        Text(guide.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Text(guide.subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onPrimaryAction) {
                Text(guide.primaryActionLabel)
            }
            if (guide.secondaryActionLabel != null && onSecondaryAction != null) {
                OutlinedButton(onClick = onSecondaryAction) {
                    Text(guide.secondaryActionLabel)
                }
            }
        }
    }
}

/**
 * Settings section allowing users to replay onboarding, reset all contextual tips, or inspect What's New.
 */
@Composable
internal fun OnboardingReplaySettingsSection(
    onReplayOnboarding: () -> Unit,
    onReplayDiscoveryTips: () -> Unit,
    onOpenWhatsNew: () -> Unit,
) {
    SettingsControlSection("上手引导与功能发现") {
        Text(
            "所有引导均可随时跳过或重看，不会重置你的账号、会话或主题设置。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onReplayOnboarding, modifier = Modifier.weight(1f)) {
                Text("重看首次引导")
            }
            OutlinedButton(onClick = onReplayDiscoveryTips, modifier = Modifier.weight(1f)) {
                Text("重置场景提示")
            }
        }
        TextButton(onClick = onOpenWhatsNew) {
            Text("查看当前版本新功能")
        }
    }
}
