package app.hermes.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
internal data class BotMentionCandidate(
    val profile: String,
    val displayName: String = profile,
    val isSeatedInGroup: Boolean = false,
)

@Immutable
internal data class BotMentionMatch(
    val atIndex: Int,
    val endIndex: Int,
    val query: String,
)

/**
 * Extracts an active `@query` mention token ending at [cursorIndex].
 * Strictly mutually exclusive with `/` slash command overlay.
 */
internal fun extractBotMentionMatch(
    input: String,
    cursorIndex: Int = input.length,
): BotMentionMatch? {
    if (input.trimStart().startsWith("/") || extractSlashOverlayQuery(input) != null) return null
    val safeCursor = cursorIndex.coerceIn(0, input.length)
    if (safeCursor == 0) return null
    var i = safeCursor - 1
    while (i >= 0) {
        val ch = input[i]
        if (ch == '@') {
            val validBoundary = i == 0 || input[i - 1].isWhitespace()
            if (!validBoundary) return null
            val query = input.substring(i + 1, safeCursor)
            if (query.any { it.isWhitespace() }) return null
            return BotMentionMatch(atIndex = i, endIndex = safeCursor, query = query)
        }
        if (ch.isWhitespace()) return null
        i--
    }
    return null
}

/**
 * Filters visible authorized Bot candidates by [query].
 * Group-seated members (`isSeatedInGroup == true`) are always pinned to the front.
 */
internal fun filterBotMentionCandidates(
    query: String,
    candidates: List<BotMentionCandidate>,
): List<BotMentionCandidate> {
    if (candidates.isEmpty()) return emptyList()
    val q = query.trim().lowercase()
    val matched =
        if (q.isEmpty()) {
            candidates
        } else {
            candidates.filter { candidate ->
                candidate.profile.lowercase().contains(q) ||
                    candidate.displayName.lowercase().contains(q)
            }
        }
    return matched.sortedByDescending { it.isSeatedInGroup }
}

internal fun applyBotMentionSelection(
    input: String,
    match: BotMentionMatch,
    candidate: BotMentionCandidate,
): String {
    val safeStart = match.atIndex.coerceIn(0, input.length)
    val safeEnd = match.endIndex.coerceIn(safeStart, input.length)
    val before = input.substring(0, safeStart)
    val after = input.substring(safeEnd)
    val insertion = "@${candidate.profile} "
    val trimmedAfter = if (after.startsWith(" ")) after.substring(1) else after
    return before + insertion + trimmedAfter
}

@Composable
internal fun BotMentionOverlay(
    input: String,
    candidates: List<BotMentionCandidate>,
    onSelect: (BotMentionMatch, BotMentionCandidate) -> Unit,
    modifier: Modifier = Modifier,
    cursorIndex: Int = input.length,
) {
    val match = remember(input, cursorIndex) { extractBotMentionMatch(input, cursorIndex) } ?: return
    val filtered = remember(match.query, candidates) { filterBotMentionCandidates(match.query, candidates) }
    if (filtered.isEmpty()) return

    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp)
                .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        filtered.forEach { candidate ->
            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed) 0.96f else 1f,
                animationSpec = if (reducedMotion) snap() else tween(120),
                label = "mentionChipScale",
            )
            val containerColor = if (candidate.isSeatedInGroup) scheme.primaryContainer else scheme.surfaceContainerHigh
            val textColor = if (candidate.isSeatedInGroup) scheme.onPrimaryContainer else scheme.onSurface
            val label =
                if (candidate.displayName.isNotBlank() && !candidate.displayName.equals(candidate.profile, ignoreCase = true)) {
                    "@${candidate.profile} · ${candidate.displayName}"
                } else {
                    "@${candidate.profile}"
                }

            val pillShape = RoundedCornerShape(12.dp)
            Box(
                modifier =
                    Modifier
                        .heightIn(min = HandTarget)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            role = Role.Button,
                        ) {
                            onSelect(match, candidate)
                        }.semantics {
                            role = Role.Button
                            contentDescription = "提及 $label"
                        },
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier =
                        Modifier
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            }.height(34.dp)
                            .clip(pillShape)
                            .background(containerColor, pillShape)
                            .border(
                                width = 0.5.dp,
                                color =
                                    if (candidate.isSeatedInGroup) {
                                        scheme.primary.copy(alpha = 0.25f)
                                    } else {
                                        scheme.outlineVariant.copy(alpha = 0.65f)
                                    },
                                shape = pillShape,
                            ).indication(interactionSource, LocalIndication.current)
                            .padding(start = 6.dp, end = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BotAvatar(
                        botKey = candidate.profile,
                        size = 20.dp,
                    )
                    Text(
                        text = label,
                        color = textColor,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = if (candidate.isSeatedInGroup) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
