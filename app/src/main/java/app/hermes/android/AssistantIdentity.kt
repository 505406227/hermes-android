package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp

internal val LocalAvatarDirectory = staticCompositionLocalOf<BotProfileStore?> { null }

@Composable
internal fun AccountSurface(
    profiles: BotProfileStore,
    modifier: Modifier = Modifier,
    library: AccountLibrary? = null,
    mobileActions: MobileActionChat? = null,
    guidance: GuidanceHost? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    CompositionLocalProvider(
        LocalAvatarDirectory provides profiles,
        LocalDeliveryActions provides library,
        LocalMobileActions provides mobileActions,
        LocalGuidance provides guidance,
    ) {
        if (guidance != null) GuidanceDriver(guidance)
        Box(modifier = modifier.observeGuidance(guidance), content = content)
    }
}

internal fun avatarInitial(
    id: String,
    summaries: Map<String, BotProfileSummary> = emptyMap(),
    remote: Boolean = false,
): String? {
    val visibleName = if (remote || id.isBlank()) null else summaries[id]?.label
    val clean = (visibleName ?: id).trim()
    if (clean.isEmpty() || clean == "default") return null
    val first = clean.codePointAt(0)
    if (!Character.isLetterOrDigit(first)) return null
    return String(Character.toChars(Character.toUpperCase(first)))
}

@Composable
internal fun SmallAvatar(
    botKey: String,
    modifier: Modifier = Modifier,
    size: Dp,
    isRemote: Boolean = false,
    contentDescription: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val label = contentDescription
    val directory = LocalAvatarDirectory.current
    val labels = directory?.takeIf { it.avatarGrant(botKey) != null }?.summaries.orEmpty()
    val initial = avatarInitial(botKey, labels, isRemote)
    // Keep the tint stable when the display name changes. Only status dots encode run state.
    val tone =
        when {
            isRemote -> 1
            initial == null -> 0
            else -> (botKey.hashCode() ushr 1) % 4
        }
    val (surface, ink) =
        when (tone) {
            1 -> colors.secondaryContainer to colors.onSecondaryContainer
            2 -> colors.tertiaryContainer to colors.onTertiaryContainer
            3 -> colors.surfaceContainerHighest to colors.onSurface
            else -> colors.primaryContainer to colors.onPrimaryContainer
        }
    Box(
        modifier =
            modifier.size(size).background(surface, CircleShape).clearAndSetSemantics {
                if (label != null) this.contentDescription = label
            },
        contentAlignment = Alignment.Center,
    ) {
        if (initial == null) {
            Icon(painterResource(R.drawable.ic_robot), null, Modifier.size(size * .58f), tint = ink)
        } else {
            val textSize = with(LocalDensity.current) { (size * .43f).toSp() }
            Text(initial, color = ink, fontSize = textSize, lineHeight = textSize, maxLines = 1, softWrap = false)
        }
    }
}
