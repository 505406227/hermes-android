package app.hermes.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.hermes.android.designsystem.HermesReadingSize

@Composable
internal fun FloatingChoice(
    text: String,
    checked: Boolean,
    enabled: Boolean,
    order: Int,
    modifier: Modifier = Modifier,
    flat: Boolean = false,
    select: () -> Unit,
) {
    val reduced = rememberReducedMotion()
    val progress = remember(reduced) { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(progress) {
        if (!reduced) progress.animateTo(1f, tween(165, order.coerceIn(0, 5) * 22, FastOutSlowInEasing))
    }
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val ink =
        when {
            flat && checked -> scheme.onPrimaryContainer
            checked -> scheme.onPrimary
            else -> scheme.onSurface
        }
    val surfaceModifier =
        if (flat) {
            Modifier
                .fillMaxWidth()
                .background(if (checked) scheme.primaryContainer else Color.Transparent, shape)
        } else if (checked) {
            Modifier
                .widthIn(min = 116.dp)
                .matteTonalSurface(
                    shape = shape,
                    containerColor = scheme.primary,
                    elevation = 2.dp,
                    borderColor = Color.Transparent,
                )
        } else {
            Modifier
                .widthIn(min = 116.dp)
                .matteTonalSurface(
                    shape = shape,
                    containerColor = scheme.surfaceContainerHigh,
                    elevation = 2.dp,
                )
        }
    Row(
        modifier
            .graphicsLayer {
                val t = progress.value
                alpha = t
                translationY = if (flat) (1f - t) * 8.dp.toPx() else (1f - t) * 15.dp.toPx()
                scaleX = if (flat) 1f else .94f + .06f * t
                scaleY = scaleX
            }.then(surfaceModifier)
            .clip(shape)
            .selectable(checked, enabled = enabled, role = Role.RadioButton, onClick = select)
            .heightIn(min = if (flat) HandTarget else 40.dp)
            .padding(horizontal = 15.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, if (flat) Alignment.Start else Alignment.CenterHorizontally),
    ) {
        if (checked && !flat) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp), tint = ink)
        Text(
            text,
            modifier = if (flat) Modifier.weight(1f) else Modifier,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = ink.copy(alpha = if (enabled) 1f else .65f),
        )
        if (checked && flat) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(16.dp), tint = scheme.primary)
        if (checked && !flat) Spacer(Modifier.size(16.dp))
    }
}

@Composable
internal fun ReadingSizePicker(
    current: HermesReadingSize,
    choose: (HermesReadingSize) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .testTag("reading-size")
            .clickable(role = Role.Button) { open = true }
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "Aa",
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            fontSize = MaterialTheme.typography.titleMedium.fontSize * current.factor,
        )
        Text(current.label, color = colors.primary, style = MaterialTheme.typography.titleSmall)
        Icon(painterResource(R.drawable.ic_chevron_down), null, Modifier.size(18.dp), tint = colors.primary)
        if (open) {
            Popup(
                popupPositionProvider =
                    remember(gap) {
                        object : PopupPositionProvider {
                            override fun calculatePosition(
                                anchorBounds: IntRect,
                                windowSize: IntSize,
                                layoutDirection: LayoutDirection,
                                popupContentSize: IntSize,
                            ): IntOffset {
                                val width = popupContentSize.width
                                val height = popupContentSize.height
                                val above = anchorBounds.top - height - gap
                                val y = if (above >= gap) above else anchorBounds.bottom + gap
                                return IntOffset(
                                    (anchorBounds.right - width).coerceIn(gap, (windowSize.width - width - gap).coerceAtLeast(gap)),
                                    y.coerceIn(gap, (windowSize.height - height - gap).coerceAtLeast(gap)),
                                )
                            }
                        }
                    },
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(8.dp).selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    for (option in HermesReadingSize.entries) {
                        FloatingChoice(
                            option.label,
                            option == current,
                            true,
                            HermesReadingSize.entries.lastIndex - option.ordinal,
                            Modifier.testTag("reading-${option.name}"),
                        ) {
                            open = false
                            if (current != option) choose(option)
                        }
                    }
                }
            }
        }
    }
}
