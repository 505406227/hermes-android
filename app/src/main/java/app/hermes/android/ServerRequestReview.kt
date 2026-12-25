package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.SecureFlagPolicy
import app.hermes.android.designsystem.HermesDesign
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal const val MAX_VERIFIED_SCOPE_ITEMS = 256
internal const val MAX_VERIFIED_SCOPE_ITEM_CHARS = 512

internal enum class ServerRequestRiskLevel {
    HIGH,
    STANDARD,
    NON_ESSENTIAL,
}

internal data class ServerRequestReviewFact(
    val label: String,
    val value: String,
    val monospace: Boolean = false,
)

/**
 * Parses an authorization scope/capability/permission list without silent truncation.
 * Returns `null` (fail closed -> 4404) when the array exceeds safety caps or contains
 * malformed/blank/control-character entries so hidden permissions can never be approved.
 */
internal fun parseVerifiedScopeList(
    array: JSONArray?,
    maxItems: Int = MAX_VERIFIED_SCOPE_ITEMS,
    maxItemChars: Int = MAX_VERIFIED_SCOPE_ITEM_CHARS,
): List<String>? {
    if (array == null) return emptyList()
    if (array.length() > maxItems) return null
    val seen = LinkedHashSet<String>(array.length())
    for (index in 0 until array.length()) {
        val raw = array.opt(index) as? String ?: return null
        val cleaned = raw.trim()
        if (cleaned != raw || cleaned.isEmpty() || cleaned.length > maxItemChars || cleaned.any(Char::isISOControl)) {
            return null
        }
        seen.add(cleaned)
    }
    return seen.toList()
}

/**
 * Strips embedded credentials, query parameters, and fragments from a URL origin before display
 * so sensitive URL tokens never appear in ordinary prompts.
 */
internal fun sanitizeDisplayOrigin(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty() || value.any(Char::isISOControl) || '\\' in value) return ""
    val explicit = "://" in value
    val url = (if (explicit) value else "https://" + value.removePrefix("//")).toHttpUrlOrNull() ?: return ""
    val host = if (':' in url.host) "[${url.host}]" else url.host
    val defaultPort = if (url.isHttps) 443 else 80
    val port = if (url.port == defaultPort) "" else ":${url.port}"
    val scheme = if (explicit) "${url.scheme}://" else ""
    return scheme + host + port
}

/** Extracts only explicitly allowlisted non-secret context fields from `secret.metadata`. */
internal fun safeSecretMetadataFacts(metadata: JSONObject?): List<ServerRequestReviewFact> {
    if (metadata == null) return emptyList()
    val fields =
        listOf(
            "service" to "服务",
            "provider" to "提供方",
            "skill" to "技能",
        )
    return buildList {
        for ((key, label) in fields) {
            val raw = (metadata.opt(key) as? String)?.trim()
            if (!raw.isNullOrEmpty() && raw.none(Char::isISOControl)) {
                add(ServerRequestReviewFact(label, sanitizeFreeTextHostPaths(raw).take(160)))
            }
        }
    }
}

/** Extracts allowlisted non-secret context parameters from `voice.live.grant`. */
internal fun safeVoiceGrantDetails(params: JSONObject): List<ServerRequestReviewFact> {
    val textFields =
        listOf(
            "provider" to "提供方",
            "model" to "模型",
            "voice" to "音色",
            "surface" to "入口",
        )
    return buildList {
        for ((key, label) in textFields) {
            val raw = (params.opt(key) as? String)?.trim()
            if (!raw.isNullOrEmpty() && raw.none(Char::isISOControl)) {
                add(ServerRequestReviewFact(label, sanitizeFreeTextHostPaths(raw).take(160)))
            }
        }
        val ttlSec =
            ((params.opt("ttl_seconds") as? Number) ?: (params.opt("duration_seconds") as? Number))
                ?.toLong()
                ?.takeIf { it in 1L..86_400L }
        if (ttlSec != null) {
            add(ServerRequestReviewFact("有效时长", "$ttlSec 秒"))
        }
    }
}

internal fun ServerRequestPrompt.riskLevel(): ServerRequestRiskLevel =
    when (this) {
        is ServerRequestPrompt.Sudo,
        is ServerRequestPrompt.ConnectionRequest,
        is ServerRequestPrompt.VoiceLiveGrant,
        is ServerRequestPrompt.VaultUnlock,
        is ServerRequestPrompt.VaultSaveLogin,
        -> ServerRequestRiskLevel.HIGH
        is ServerRequestPrompt.TipShow -> ServerRequestRiskLevel.NON_ESSENTIAL
        is ServerRequestPrompt.Secret,
        is ServerRequestPrompt.VaultCode,
        is ServerRequestPrompt.SetupBeat,
        is ServerRequestPrompt.ThemePick,
        is ServerRequestPrompt.Tour,
        -> ServerRequestRiskLevel.STANDARD
    }

internal fun ServerRequestPrompt.isNonEssential(): Boolean = riskLevel() == ServerRequestRiskLevel.NON_ESSENTIAL

internal fun ServerRequestPrompt.requiresExplicitHighRiskConfirmation(): Boolean =
    this is ServerRequestPrompt.ConnectionRequest || this is ServerRequestPrompt.VoiceLiveGrant

internal data class ServerRequestViewportOverride(
    val maxWidth: Dp? = null,
    val maxHeight: Dp? = null,
    val imeBottomInset: Dp = 0.dp,
)

internal val LocalServerRequestViewport = compositionLocalOf { ServerRequestViewportOverride() }

@Composable
internal fun ServerRequestDialogSurface(
    title: String,
    icon: AppIconName,
    riskBadge: Pair<String, HermesBadgeTone>? = null,
    queueCount: Int = 1,
    testTag: String,
    sensitive: Boolean = false,
    onDismissRequest: () -> Unit,
    actions: @Composable () -> Unit,
    body: @Composable ColumnScope.() -> Unit,
) {
    SelfAppControlGuard.ProtectScreen()
    val colors = HermesDesign.colors
    val spacing = HermesDesign.dimens.spacing
    val shape = RoundedCornerShape(24.dp)
    val fontScale = LocalDensity.current.fontScale
    val viewport = LocalServerRequestViewport.current

    Dialog(
        onDismissRequest = onDismissRequest,
        properties =
            DialogProperties(
                dismissOnBackPress = true,
                dismissOnClickOutside = !sensitive,
                securePolicy = if (sensitive) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
                usePlatformDefaultWidth = false,
            ),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .then(if (viewport.maxWidth != null) Modifier.widthIn(max = viewport.maxWidth) else Modifier)
                    .then(if (viewport.maxHeight != null) Modifier.heightIn(max = viewport.maxHeight) else Modifier)
                    .imePadding()
                    .padding(bottom = viewport.imeBottomInset)
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .testTag(testTag),
                shape = shape,
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
                tonalElevation = 6.dp,
            ) {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val unifiedScroll = maxHeight < 340.dp || fontScale >= 1.5f && maxHeight < 560.dp
                    val innerPadding = if (maxWidth < 340.dp) 14.dp else 20.dp
                    if (unifiedScroll) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState())
                                    .padding(innerPadding),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            ServerRequestHeader(title, icon, riskBadge, queueCount)
                            body()
                            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                            actions()
                        }
                    } else {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(innerPadding),
                            verticalArrangement = Arrangement.spacedBy(spacing.sm),
                        ) {
                            ServerRequestHeader(title, icon, riskBadge, queueCount)
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .weight(1f, fill = false)
                                        .verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(spacing.sm),
                                content = body,
                            )
                            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                            actions()
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServerRequestHeader(
    title: String,
    icon: AppIconName,
    riskBadge: Pair<String, HermesBadgeTone>?,
    queueCount: Int,
) {
    val colors = HermesDesign.colors
    val typography = HermesDesign.typography
    val semantic = HermesDesign.semanticColors
    val iconTint =
        when (riskBadge?.second) {
            HermesBadgeTone.Danger -> semantic.danger
            HermesBadgeTone.Warning -> semantic.warning
            else -> colors.primary
        }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppIcon(name = icon, size = 20.dp, tint = iconTint)
            Text(
                text = title,
                style = typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                modifier = Modifier.weight(1f),
            )
        }
        if (riskBadge != null || queueCount > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (riskBadge != null) {
                    HermesTonalBadge(text = riskBadge.first, tone = riskBadge.second, tabular = false)
                }
                if (queueCount > 1) {
                    HermesTonalBadge(
                        text = "还有 ${queueCount - 1} 项待处理",
                        tone = HermesBadgeTone.Neutral,
                        tabular = false,
                    )
                }
            }
        }
    }
}

@Composable
internal fun ServerRequestFactList(
    facts: List<ServerRequestReviewFact>,
    modifier: Modifier = Modifier,
) {
    if (facts.isEmpty()) return
    val colors = HermesDesign.colors
    val typography = HermesDesign.typography
    val boxShape = RoundedCornerShape(12.dp)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(boxShape)
                .background(colors.surfaceContainerLow, boxShape)
                .border(1.dp, colors.outlineVariant.copy(alpha = 0.55f), boxShape)
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        facts.forEach { fact ->
            Column(
                modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = fact.label,
                    style = typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = fact.value,
                    style = if (fact.monospace) HermesCodeTextStyle else typography.bodyMedium,
                    color = colors.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun ServerRequestCodePreview(
    label: String,
    text: String,
    emptyWarning: String? = null,
    modifier: Modifier = Modifier,
) {
    val colors = HermesDesign.colors
    val typography = HermesDesign.typography
    val semantic = HermesDesign.semanticColors
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = typography.labelSmall,
            color = colors.onSurfaceVariant,
            fontWeight = FontWeight.Medium,
        )
        if (text.isBlank()) {
            val warningText = emptyWarning ?: "未提供"
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(semantic.warning.copy(alpha = 0.14f), shape)
                        .border(1.dp, semantic.warning.copy(alpha = 0.5f), shape)
                        .padding(10.dp),
            ) {
                Text(text = warningText, style = typography.bodySmall, color = colors.onSurface)
            }
        } else {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(
                            if (colors.surface.luminance() <
                                0.5f
                            ) {
                                colors.surfaceContainerHigh
                            } else {
                                colors.surfaceContainerLowest
                            },
                            shape,
                        ).border(1.dp, colors.outlineVariant.copy(alpha = 0.5f), shape)
                        .padding(10.dp),
            ) {
                Text(
                    text = text,
                    style = HermesCodeTextStyle,
                    color = colors.onSurface,
                )
            }
        }
    }
}

/**
 * Renders the COMPLETE permission/scope list without ellipsis or silent truncation.
 * Lives inside the dialog's single scroll container so every scope item is inspectable
 * even on 320 dp screens with 2.0x font scale.
 */
@Composable
internal fun ServerRequestScopeList(
    title: String,
    scopes: List<String>,
    emptyWarning: String,
    tagPrefix: String,
    modifier: Modifier = Modifier,
) {
    val colors = HermesDesign.colors
    val typography = HermesDesign.typography
    val semantic = HermesDesign.semanticColors
    val boxShape = RoundedCornerShape(12.dp)

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            HermesTonalBadge(
                text = if (scopes.isEmpty()) "未声明" else "${scopes.size} 项",
                tone = if (scopes.isEmpty()) HermesBadgeTone.Warning else HermesBadgeTone.Secondary,
                tabular = false,
            )
        }
        if (scopes.isEmpty()) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(boxShape)
                        .background(semantic.warning.copy(alpha = 0.14f), boxShape)
                        .border(1.dp, semantic.warning.copy(alpha = 0.5f), boxShape)
                        .padding(10.dp),
            ) {
                Text(text = emptyWarning, style = typography.bodySmall, color = colors.onSurface)
            }
        } else {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .clip(boxShape)
                        .background(
                            if (colors.surface.luminance() <
                                0.5f
                            ) {
                                colors.surfaceContainerHigh
                            } else {
                                colors.surfaceContainerLowest
                            },
                            boxShape,
                        ).border(1.dp, colors.outlineVariant.copy(alpha = 0.55f), boxShape)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                scopes.forEachIndexed { index, scope ->
                    Text(
                        text = "${index + 1}. $scope",
                        style = HermesCodeTextStyle,
                        color = colors.onSurface,
                        maxLines = Int.MAX_VALUE,
                        modifier = Modifier.fillMaxWidth().testTag("$tagPrefix-$index"),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ServerRequestHighRiskBanner(
    text: String,
    modifier: Modifier = Modifier,
) {
    val semantic = HermesDesign.semanticColors
    val typography = HermesDesign.typography
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(shape)
                .background(semantic.dangerContainer, shape)
                .border(1.dp, semantic.danger.copy(alpha = 0.6f), shape)
                .padding(10.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(name = AppIconName.Shield, size = 18.dp, tint = semantic.danger)
        Text(
            text = text,
            style = typography.bodySmall,
            color = semantic.onDangerContainer,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * Adaptive action bar: stacks full-width buttons cleanly on narrow widths or large font scale
 * so no button text clips or overflows at 320 dp + 2.0x text size.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServerRequestActionBar(
    primaryLabel: String,
    primaryEnabled: Boolean,
    primaryStyle: HermesButtonStyle = HermesButtonStyle.Primary,
    onPrimary: () -> Unit,
    secondaryLabel: String? = null,
    secondaryEnabled: Boolean = true,
    secondaryStyle: HermesButtonStyle = HermesButtonStyle.Tonal,
    onSecondary: (() -> Unit)? = null,
    tertiaryLabel: String? = null,
    tertiaryEnabled: Boolean = true,
    onTertiary: (() -> Unit)? = null,
    primaryTestTag: String? = null,
    secondaryTestTag: String? = null,
    tertiaryTestTag: String? = null,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val stacked = maxWidth < 360.dp || fontScale >= 1.5f
        if (stacked) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = primaryLabel,
                    style = primaryStyle,
                    enabled = primaryEnabled,
                    onClick = onPrimary,
                    maxLines = Int.MAX_VALUE,
                    centerWrappedLabel = true,
                    modifier = Modifier.fillMaxWidth().let { if (primaryTestTag != null) it.testTag(primaryTestTag) else it },
                )
                if (secondaryLabel != null && onSecondary != null) {
                    HermesButton(
                        text = secondaryLabel,
                        style = secondaryStyle,
                        enabled = secondaryEnabled,
                        onClick = onSecondary,
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                        modifier = Modifier.fillMaxWidth().let { if (secondaryTestTag != null) it.testTag(secondaryTestTag) else it },
                    )
                }
                if (tertiaryLabel != null && onTertiary != null) {
                    HermesButton(
                        text = tertiaryLabel,
                        style = HermesButtonStyle.Text,
                        enabled = tertiaryEnabled,
                        onClick = onTertiary,
                        maxLines = Int.MAX_VALUE,
                        centerWrappedLabel = true,
                        modifier = Modifier.fillMaxWidth().let { if (tertiaryTestTag != null) it.testTag(tertiaryTestTag) else it },
                    )
                }
            }
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (tertiaryLabel != null && onTertiary != null) {
                    HermesButton(
                        text = tertiaryLabel,
                        style = HermesButtonStyle.Text,
                        enabled = tertiaryEnabled,
                        onClick = onTertiary,
                        maxLines = Int.MAX_VALUE,
                        modifier = if (tertiaryTestTag != null) Modifier.testTag(tertiaryTestTag) else Modifier,
                    )
                }
                if (secondaryLabel != null && onSecondary != null) {
                    HermesButton(
                        text = secondaryLabel,
                        style = secondaryStyle,
                        enabled = secondaryEnabled,
                        onClick = onSecondary,
                        maxLines = Int.MAX_VALUE,
                        modifier = if (secondaryTestTag != null) Modifier.testTag(secondaryTestTag) else Modifier,
                    )
                }
                HermesButton(
                    text = primaryLabel,
                    style = primaryStyle,
                    enabled = primaryEnabled,
                    onClick = onPrimary,
                    maxLines = Int.MAX_VALUE,
                    modifier = if (primaryTestTag != null) Modifier.testTag(primaryTestTag) else Modifier,
                )
            }
        }
    }
}

/**
 * Non-focus-stealing overlay for skippable tips (`tip.show`) and delivery failure notices.
 * Uses `PopupProperties(focusable = false)` so active editors and IME stay undisturbed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServerRequestNonFocusableBanner(
    title: String,
    body: String,
    tone: HermesBadgeTone = HermesBadgeTone.Neutral,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    dismissLabel: String = "知道了",
    onDismiss: () -> Unit,
    tag: String,
) {
    val dimens = HermesDesign.dimens
    val scheme = MaterialTheme.colorScheme
    val semantic = HermesDesign.semanticColors
    val typography = HermesDesign.typography
    val viewport = LocalServerRequestViewport.current
    val shape = RoundedCornerShape(dimens.radii.card)
    val containerColor =
        if (tone == HermesBadgeTone.Danger) semantic.dangerContainer else scheme.surfaceContainerHigh
    val contentColor =
        if (tone == HermesBadgeTone.Danger) semantic.onDangerContainer else scheme.onSurface
    val borderColor =
        if (tone == HermesBadgeTone.Danger) semantic.danger.copy(alpha = 0.6f) else scheme.outlineVariant

    Popup(
        alignment = Alignment.TopCenter,
        properties =
            PopupProperties(
                focusable = false,
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
            ),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .then(if (viewport.maxWidth != null) Modifier.widthIn(max = viewport.maxWidth) else Modifier)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            Surface(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                        .border(1.dp, borderColor, shape)
                        .testTag(tag),
                shape = shape,
                color = containerColor,
                contentColor = contentColor,
                shadowElevation = 4.dp,
            ) {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = title,
                            style = typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                            modifier = Modifier.weight(1f),
                        )
                        HermesIconButton(
                            icon = AppIconName.Close,
                            contentDescription = "关闭提示",
                            onClick = onDismiss,
                        )
                    }
                    if (body.isNotBlank()) {
                        Text(
                            text = body,
                            style = typography.bodySmall,
                            color = contentColor,
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (!actionLabel.isNullOrBlank() && onAction != null) {
                            HermesButton(
                                text = actionLabel,
                                style = HermesButtonStyle.Tonal,
                                onClick = onAction,
                                maxLines = Int.MAX_VALUE,
                            )
                        }
                        HermesButton(
                            text = dismissLabel,
                            style = HermesButtonStyle.Text,
                            onClick = onDismiss,
                            maxLines = Int.MAX_VALUE,
                        )
                    }
                }
            }
        }
    }
}
