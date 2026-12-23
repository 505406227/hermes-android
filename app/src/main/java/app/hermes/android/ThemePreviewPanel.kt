package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.HermesWallpaperKind
import app.hermes.android.designsystem.LocalHermesSemanticColors

@Composable
internal fun ThemeQuickStatusBar(
    summary: String,
    canUndo: Boolean,
    feedback: String,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = summary,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (canUndo) {
                TextButton(onClick = onUndo) {
                    Text("撤销")
                }
            }
        }
        if (feedback.isNotBlank()) {
            Text(
                text = feedback,
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (feedback.startsWith("已")) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.error
                    },
            )
        }
    }
}

@Composable
internal fun ThemePresetPeekCard(
    name: String,
    subtitle: String,
    tokens: ThemeColorTokens,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val borderColor = if (selected) tokens.accentPrimary.toComposeColor() else tokens.borderDefault.toComposeColor()
    val borderWidth = if (selected) 2.dp else 1.dp
    Column(
        modifier =
            Modifier
                .width(136.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(tokens.bgPrimary.toComposeColor())
                .border(borderWidth, borderColor, RoundedCornerShape(16.dp))
                .semantics {
                    this.selected = selected
                    contentDescription = "$name：$subtitle"
                }.clickable(role = Role.RadioButton, onClick = onClick)
                .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(16.dp).clip(CircleShape).background(tokens.accentPrimary.toComposeColor()))
            Box(Modifier.size(14.dp).clip(CircleShape).background(tokens.accentSecondary.toComposeColor()))
            Box(Modifier.size(14.dp).clip(CircleShape).background(tokens.bgSecondary.toComposeColor()))
        }
        Text(
            text = name,
            color = tokens.textPrimary.toComposeColor(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = subtitle,
            color = tokens.textMuted.toComposeColor(),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ThemeSwatchMiniBadge(tokens: ThemeColorTokens) {
    Box(
        modifier =
            Modifier
                .size(36.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tokens.bgPrimary.toComposeColor())
                .border(1.dp, tokens.borderDefault.toComposeColor(), RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(tokens.accentPrimary.toComposeColor()),
        )
    }
}

@Composable
internal fun ThemeThumbnail(
    name: String,
    appearance: HermesThemePackSpec,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val edge = if (selected) scheme.primary else scheme.outlineVariant
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier
            .width(108.dp)
            .clip(shape)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .border(
                if (selected) 2.dp else 1.dp,
                edge,
                shape,
            ).padding(7.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HermesTheme(appearance) {
            val palette = MaterialTheme.colorScheme
            val shade =
                if (appearance.wallpaperKind == HermesWallpaperKind.Photo || !appearance.shows(HermesWallpaperArea.Chat)) {
                    Modifier
                } else {
                    Modifier.readingWallpaper(HermesWallpaperArea.Chat, style = appearance, preview = true)
                }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surfaceContainer)
                    .then(shade)
                    .padding(7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.align(Alignment.End).size(40.dp, 11.dp).background(palette.primary, RoundedCornerShape(7.dp)))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    AppIcon(
                        if (appearance.wallpaperKind ==
                            HermesWallpaperKind.Photo
                        ) {
                            AppIconName.Photo
                        } else {
                            AppIconName.Robot
                        },
                        size = 17.dp,
                        tint = palette.primary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(43.dp, 4.dp).background(palette.onSurfaceVariant.copy(alpha = .65f), RoundedCornerShape(3.dp)))
                        Box(Modifier.size(28.dp, 4.dp).background(palette.onSurfaceVariant.copy(alpha = .4f), RoundedCornerShape(3.dp)))
                    }
                }
            }
        }
        Text(
            name,
            style = MaterialTheme.typography.labelLarge,
            color = if (selected) scheme.primary else scheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun AppearanceChatPreview(
    appearance: HermesThemePackSpec,
    pending: PendingWallpaper? = null,
    modifier: Modifier = Modifier,
    title: String = "聊天外观预览",
    showCodeSample: Boolean = false,
) {
    HermesTheme(appearance) {
        val scheme = MaterialTheme.colorScheme
        val spacing = HermesDesign.dimens.spacing
        val wallpaperModifier =
            if (appearance.shows(HermesWallpaperArea.Chat)) {
                Modifier.readingWallpaper(
                    area = HermesWallpaperArea.Chat,
                    style = appearance,
                    preview = true,
                    pending = pending,
                )
            } else {
                Modifier
            }
        Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = scheme.surfaceContainerLow) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .then(wallpaperModifier)
                    .padding(spacing.cardPadding),
                verticalArrangement = Arrangement.spacedBy(spacing.sm),
            ) {
                Text(
                    title,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                ReadingDensity {
                    Surface(
                        modifier = Modifier.align(Alignment.End),
                        shape = userMessageShape(),
                        color = scheme.primaryContainer,
                    ) {
                        Text(
                            "周末想去江边走走。",
                            Modifier.padding(horizontal = spacing.bubbleHorizontal, vertical = spacing.bubbleVertical),
                            color = scheme.onPrimaryContainer,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    Text(
                        "从老码头出发，沿江往西走半小时，刚好能赶上日落。回程可以穿过公园，顺路去街角的面包店。",
                        modifier = Modifier.assistantReadingSurface(),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (showCodeSample) {
                        val semantic = LocalHermesSemanticColors.current
                        val palette = LocalPalette.current
                        val isDark = palette.bg.luminance() < 0.5f
                        val syntaxColors =
                            remember(scheme, semantic, isDark, appearance.themePack) {
                                resolveCodeSyntaxColors(
                                    scheme = scheme,
                                    semantic = semantic,
                                    isDark = isDark,
                                    dynamicColor = appearance.themePack == HermesThemePack.Dynamic,
                                )
                            }
                        val sampleCode = "val theme = retintTheme(base, accent) // 配色"
                        val highlighted =
                            remember(sampleCode, syntaxColors) {
                                highlightCode(sampleCode, "kotlin", syntaxColors, streaming = false)
                            }
                        val codeShape = RoundedCornerShape(16.dp)
                        Box(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(codeShape)
                                    .background(syntaxColors.background, codeShape)
                                    .testTag("theme-preview-code")
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = highlighted,
                                color = syntaxColors.plain,
                                style = HermesCodeTextStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
