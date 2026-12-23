package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesIconGlyph

@Composable
internal fun Modifier.glassSurface(
    shape: Shape,
    elevation: Dp = 8.dp,
): Modifier {
    val colors = MaterialTheme.colorScheme
    val night = colors.surface.luminance() < .4f
    val top = if (night) colors.surfaceContainerHighest else colors.surfaceContainerLowest
    val bottom = if (night) colors.surfaceContainer else colors.surfaceContainerLow
    val rim =
        Brush.linearGradient(
            listOf(Color.White.copy(if (night) .26f else .98f), colors.primary.copy(.14f), colors.tertiary.copy(.22f)),
        )
    return shadow(elevation, shape, clip = false, ambientColor = colors.primary, spotColor = colors.onSurface.copy(.32f))
        .background(Brush.verticalGradient(listOf(top, bottom)), shape)
        .border(1.dp, rim, shape)
}

@Composable
internal fun Modifier.foldedAccent(shape: Shape): Modifier {
    val colors = MaterialTheme.colorScheme
    val ink = colors.primary
    val edge = lerp(ink, colors.onPrimaryContainer, .38f)
    return clip(shape).drawWithCache {
        val w = size.width
        val h = size.height
        val fill = Brush.linearGradient(listOf(ink, lerp(ink, edge, .32f), edge))
        val light =
            Path().apply {
                moveTo(w * .35f, 0f)
                lineTo(w, 0f)
                lineTo(w * .73f, h)
                close()
            }
        val fold =
            Path().apply {
                moveTo(w * .73f, h)
                lineTo(w, 0f)
                lineTo(w, h)
                close()
            }
        onDrawBehind {
            drawRect(fill)
            drawPath(light, Color.White.copy(.095f))
            drawPath(fold, Color.Black.copy(.09f))
        }
    }
}

@Composable
internal fun HomeNavigationBar(
    tab: HomeTab,
    select: (HomeTab) -> Unit,
    reads: ConversationReads? = null,
    motion: SlidingMotion,
) {
    val tabs = HomeTab.entries
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        GlassTrack(
            motion = motion,
            count = tabs.size,
            modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth().testTag("home-navigation"),
            navigation = true,
            pressed = pressed,
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectableGroup()
                    .slideSelection(motion, tabs.size, tab.ordinal) { select(tabs[it]) },
            ) {
                for (entry in tabs) {
                    NavigationDestination(entry, entry == tab, reads, Modifier.weight(1f), interactions, select)
                }
            }
        }
    }
}

@Composable
internal fun DrawerNavigation(select: (HomeTab) -> Unit) {
    val interactions = remember { MutableInteractionSource() }
    Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 4.dp)) {
        for (entry in HomeTab.entries) {
            NavigationDestination(
                entry,
                entry == HomeTab.Conversations,
                null,
                Modifier.weight(1f),
                interactions,
                select,
                tagPrefix = "drawer",
            )
        }
    }
}

@Composable
private fun NavigationDestination(
    entry: HomeTab,
    selected: Boolean,
    reads: ConversationReads?,
    modifier: Modifier,
    interactions: MutableInteractionSource,
    select: (HomeTab) -> Unit,
    tagPrefix: String = "home",
) {
    val colors = MaterialTheme.colorScheme
    val ink = if (selected) colors.primary else colors.onSurfaceVariant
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
                HermesIconGlyph(entry.icon, null, size = 22.dp, tint = ink)
                if (entry == HomeTab.Management) UpdateDot(Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-2).dp))
            }
            Text(
                entry.label,
                color = ink,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            )
        }
        if (reads != null && entry == HomeTab.Conversations) {
            // Keep the entire drag target inside its tab. Only the smaller counter sits at its outer corner.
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
            HermesIconGlyph(HermesIcon.Search, "搜索对话和功能", tint = colors.primary)
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (entry in HomeTab.entries) {
                val selected = tab == entry
                NavigationDestination(
                    entry,
                    selected,
                    reads,
                    Modifier
                        .fillMaxWidth()
                        .background(if (selected) colors.primaryContainer else Color.Transparent, RoundedCornerShape(20.dp)),
                    interactions,
                    select,
                )
            }
        }
    }
}
