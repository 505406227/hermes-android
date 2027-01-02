package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.ensureMinimumContrast

@StringRes
internal fun SessionDisplayStatus.localizedLabelRes(): Int? =
    when (this) {
        SessionDisplayStatus.Thinking -> R.string.chat_misc_status_thinking
        SessionDisplayStatus.NeedsConfirmation -> R.string.chat_misc_status_needs_confirmation
        SessionDisplayStatus.Unsent -> R.string.chat_misc_status_unsent
        SessionDisplayStatus.Unconfirmed -> R.string.chat_misc_status_unconfirmed
        SessionDisplayStatus.Failed -> R.string.chat_misc_status_failed
        SessionDisplayStatus.Syncing, SessionDisplayStatus.Idle, SessionDisplayStatus.ReadOnly -> null
    }

internal fun SessionDisplayStatus.localizedLabel(resources: Resources): String? = localizedLabelRes()?.let(resources::getString)

internal fun SessionDisplayStatus.localizedLabel(
    context: Context,
    locale: HermesLocale,
): String? = localizedLabel(context.forHermesLocale(locale).resources)

internal fun SessionDisplayStatus.localizedLabel(locale: HermesLocale): String? {
    fun translated(
        en: String,
        ar: String,
    ): String? =
        when (locale) {
            HermesLocale.ZH_CN, HermesLocale.SYSTEM -> label
            HermesLocale.AR -> ar
            else -> en
        }

    return when (this) {
        SessionDisplayStatus.Thinking -> translated("Thinking", "جارٍ التفكير")
        SessionDisplayStatus.NeedsConfirmation -> translated("Needs confirmation", "بانتظار التأكيد")
        SessionDisplayStatus.Unsent -> translated("Unsent", "لم يُرسل")
        SessionDisplayStatus.Unconfirmed -> translated("Delivery unknown", "التسليم غير مؤكد")
        SessionDisplayStatus.Failed -> translated("Failed", "فشل")
        SessionDisplayStatus.Syncing, SessionDisplayStatus.Idle, SessionDisplayStatus.ReadOnly -> null
    }
}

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
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val localizedResources = remember(context, locale, configuration) { context.forHermesLocale(locale).resources }
    val status = execution?.localizedLabel(localizedResources)
    val narrow = LocalDensity.current.fontScale > 1.45f
    Column(
        modifier
            .padding(horizontal = 4.dp, vertical = if (compactHeight) 0.dp else 4.dp)
            .semantics(mergeDescendants = true) { heading() },
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                title.ifBlank { stringResource(R.string.parity_chat_new) },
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
