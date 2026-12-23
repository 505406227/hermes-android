package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors

private val cardShape = RoundedCornerShape(20.dp)

@Composable
internal fun AssistantCardView(
    p: Palette,
    card: AssistantCard,
) {
    when (card) {
        is AssistantCard.Choices -> ChoicesCard(p, card)
        is AssistantCard.Callout -> CalloutCard(p, card)
    }
}

/** 选项卡：点一项等于把它作为回复发出去。发出后其余项变灰，防止连点。 */
@Composable
private fun ChoicesCard(
    p: Palette,
    card: AssistantCard.Choices,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val actions = LocalCardActions.current
    var chosen by remember(card) { mutableStateOf<Int?>(null) }
    val enabled = actions != null && actions.canChoose && chosen == null
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        card.title?.let { Text(it, color = p.ink2, style = typography.labelMedium) }
        card.options.forEachIndexed { index, option ->
            val picked = chosen == index
            val shape = RoundedCornerShape(16.dp)
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clip(shape)
                    .background(if (picked) scheme.primaryContainer else p.surface, shape)
                    .then(if (picked) Modifier.border(1.5.dp, p.accent, shape) else Modifier)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = "选择：$option") {
                        chosen = index
                        actions?.onChoose?.invoke(option)
                    }.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    option,
                    Modifier.weight(1f),
                    color =
                        when {
                            picked -> scheme.onPrimaryContainer
                            enabled -> p.ink
                            else -> p.ink2
                        },
                    style = typography.bodyMedium,
                )
                if (picked) {
                    Text("✓", color = scheme.onPrimaryContainer, style = typography.titleSmall, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

/** 提示条：色调容器配合圆角强调条，语义色随主题与动态色自动协调。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CalloutCard(
    p: Palette,
    card: AssistantCard.Callout,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val typography = MaterialTheme.typography
    val (tint, softContainer) =
        when (card.kind) {
            CalloutKind.Info -> p.accent to scheme.secondaryContainer
            CalloutKind.Tip, CalloutKind.Success -> semantic.success to semantic.successContainer
            CalloutKind.Warn -> semantic.warning to semantic.warningContainer
            CalloutKind.Danger -> semantic.danger to semantic.dangerContainer
        }
    val containerColor = lerp(p.surface, softContainer, 0.50f)
    val text =
        remember(card, p) {
            val blocks = assistantRichBlocks(card.text)
            if (blocks.isEmpty()) {
                assistantAnnotatedText(listOf(AssistantRun(card.text)), p, false) {}
            } else {
                val runs = blocks.flatMapIndexed { i, b -> (if (i > 0) listOf(AssistantRun("\n")) else emptyList()) + b.runs }
                assistantAnnotatedText(runs, p, false) {}
            }
        }
    val shape = RoundedCornerShape(16.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .padding(vertical = 4.dp)
            .clip(shape)
            .background(containerColor, shape)
            .padding(horizontal = 12.dp, vertical = 11.dp)
            .semantics { contentDescription = card.title ?: "提示" },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .width(3.5.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(2.dp))
                .background(tint),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            card.title?.let { Text(it, color = p.ink, style = typography.titleSmallEmphasized) }
            Text(text, color = p.ink, style = typography.bodyMedium)
        }
    }
}
