package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast

/** Keep the recipient and the instance independently legible even for long user-supplied names. */
@Composable
internal fun TranscriptDisplayTitle(
    title: String,
    instance: String,
    botLabel: String?,
    showIdentity: Boolean,
    execution: SessionDisplayStatus?,
    compactHeight: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val locale = LocalHermesLocale.current
    val status =
        when (execution) {
            SessionDisplayStatus.Thinking ->
                when (locale) {
                    HermesLocale.EN -> "Thinking"
                    HermesLocale.AR -> "جارٍ التفكير"
                    else -> "思考中"
                }
            SessionDisplayStatus.NeedsConfirmation ->
                when (locale) {
                    HermesLocale.EN -> "Needs confirmation"
                    HermesLocale.AR -> "بانتظار التأكيد"
                    else -> "待确认"
                }
            SessionDisplayStatus.Unsent ->
                when (locale) {
                    HermesLocale.EN -> "Unsent"
                    HermesLocale.AR -> "لم يُرسل"
                    else -> "未发出"
                }
            SessionDisplayStatus.Unconfirmed ->
                when (locale) {
                    HermesLocale.EN -> "Unconfirmed"
                    HermesLocale.AR -> "غير مؤكد"
                    else -> "送达待核对"
                }
            SessionDisplayStatus.Failed ->
                when (locale) {
                    HermesLocale.EN -> "Failed"
                    HermesLocale.AR -> "فشل"
                    else -> "失败"
                }
            SessionDisplayStatus.Syncing, SessionDisplayStatus.Idle, SessionDisplayStatus.ReadOnly, null -> null
        }
    val narrow = LocalDensity.current.fontScale > 1.45f
    Column(
        modifier
            .padding(horizontal = 4.dp, vertical = if (compactHeight) 0.dp else 4.dp)
            .semantics(mergeDescendants = true) { heading() },
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                title.ifBlank { hermesString(AppStringKey.CHAT_NEW) },
                Modifier.weight(1f, fill = false),
                style = if (compactHeight || narrow) typography.titleSmall else typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (status != null) {
                val ink =
                    when (execution) {
                        SessionDisplayStatus.Thinking -> colors.primary
                        SessionDisplayStatus.Failed -> LocalHermesSemanticColors.current.danger
                        else -> LocalHermesSemanticColors.current.warning
                    }
                Text(
                    status,
                    Modifier.testTag("chat-execution-state"),
                    color = ensureMinimumContrast(ink, colors.surface),
                    style = typography.labelMedium,
                    maxLines = 1,
                )
            }
        }
        if (showIdentity) ConversationRecipient(instance, botLabel)
    }
}

@Composable
internal fun ConversationRecipient(
    instance: String,
    botLabel: String?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val secondary = ensureMinimumContrast(colors.onSurfaceVariant, colors.surface)
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (!botLabel.isNullOrBlank()) {
            Text(
                botLabel,
                Modifier.weight(1f, fill = false).testTag("chat-bot-label"),
                color = secondary,
                style = typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(" · ", color = secondary, style = typography.labelMedium)
        }
        Text(
            instance,
            Modifier.weight(1f, fill = false).testTag("chat-instance"),
            color = secondary,
            style = typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
