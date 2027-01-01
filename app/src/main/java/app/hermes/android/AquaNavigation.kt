package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph

/**
 * Pure matte Material 3 Expressive tonal surface (zero glass gradient, zero specular rim).
 * Uses `surfaceContainer*` hierarchy + hairline `outlineVariant` border + restrained matte elevation.
 */
@Composable
internal fun Modifier.matteTonalSurface(
    shape: Shape,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    elevation: Dp = 0.dp,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
): Modifier {
    val elevated =
        if (elevation > 0.dp) {
            shadow(
                elevation = elevation,
                shape = shape,
                clip = false,
                ambientColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f),
                spotColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
            )
        } else {
            this
        }
    return elevated
        .background(containerColor, shape)
        .then(if (borderColor != Color.Transparent) Modifier.border(1.dp, borderColor, shape) else Modifier)
}

@Composable
private fun RailNavigationDestination(
    entry: HomeTab,
    selected: Boolean,
    reads: ConversationReads?,
    modifier: Modifier,
    interactions: MutableInteractionSource,
    select: (HomeTab) -> Unit,
    tagPrefix: String = "home",
) {
    val colors = MaterialTheme.colorScheme
    val ink = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
    Box(
        modifier
            .heightIn(min = 56.dp)
            .testTag("$tagPrefix-${entry.name}")
            .selectable(
                selected,
                interactionSource = interactions,
                indication = null,
                role = Role.Tab,
                onClick = { select(entry) },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Box {
                HermesIconGlyph(entry.icon, null, size = 20.dp, tint = ink)
                if (entry == HomeTab.Management) UpdateDot(Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-2).dp))
            }
            Text(
                entry.localizedTitle(),
                color = ink,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            )
        }
        if (reads != null && entry == HomeTab.Conversations) {
            UnreadBadge(
                reads.total,
                "unread-all",
                reads::prepareMark,
                Modifier.align(Alignment.TopEnd),
                all = true,
                counterAlignment = Alignment.TopEnd,
            )
        }
    }
}

/** Pure matte navigation rail shown exclusively on Medium/Expanded windows (>= 600dp). */
@Composable
internal fun WorkspaceNavigationRail(
    tab: HomeTab,
    select: (HomeTab) -> Unit,
    reads: ConversationReads,
    onSearch: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val large = LocalDensity.current.fontScale > 1.5f
    Column(
        Modifier
            .width(if (large) 92.dp else 78.dp)
            .fillMaxHeight()
            .background(colors.surfaceContainerLow)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 10.dp)
            .testTag("home-navigation-rail"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconButton(onClick = onSearch, modifier = Modifier.size(48.dp).testTag("rail-search")) {
            HermesIconGlyph(
                HermesIcon.Search,
                stringResource(R.string.parity_setup_search),
                tint = colors.primary,
            )
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (entry in HomeTab.entries) {
                val selected = tab == entry
                RailNavigationDestination(
                    entry,
                    selected,
                    reads,
                    Modifier
                        .fillMaxWidth()
                        .background(if (selected) colors.primaryContainer else Color.Transparent, RoundedCornerShape(16.dp)),
                    interactions,
                    select,
                )
            }
        }
    }
}
