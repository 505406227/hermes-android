package app.hermes.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/**
 * Builds the direct Android 14+ (API 34+) per-app language settings Intent (`ACTION_APP_LOCALE_SETTINGS`)
 * so users who want OS-level language management jump directly to Hermes's own subpage.
 */
internal fun buildAppLocaleSettingsIntent(packageName: String): Intent =
    Intent(Settings.ACTION_APP_LOCALE_SETTINGS).apply {
        data = Uri.fromParts("package", packageName, null)
    }

internal fun openAppLocaleSettings(context: Context): Boolean =
    runCatching {
        val intent = buildAppLocaleSettingsIntent(context.packageName)
        if (context !is android.app.Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    }.getOrDefault(false)

/**
 * Settings language picker supporting Android 14+ native per-app language switching
 * (`LocaleManager`), RTL preview indicator for Arabic (`ar`), and immediate application
 * without process-restart loops.
 */
@Composable
internal fun LanguageSettingsSheet(
    selectedLocale: HermesLocale,
    effectiveLocale: HermesLocale,
    systemLocales: List<Locale>,
    onSelectLocale: (HermesLocale) -> Unit,
    onDismiss: () -> Unit,
    onOpenSystemAppLanguageSettings: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val systemResolved = resolveEffectiveLocale(HermesLocale.SYSTEM, systemLocales)
    val title = AppStrings.resolve(effectiveLocale, AppStringKey.LANGUAGE_TITLE)
    val systemTitle = AppStrings.resolve(effectiveLocale, AppStringKey.LANGUAGE_SYSTEM)
    val systemDesc =
        AppStrings.resolve(
            effectiveLocale,
            AppStringKey.LANGUAGE_SYSTEM_DESC,
            systemResolved.nativeName,
        )
    val rtlBadge = AppStrings.resolve(effectiveLocale, AppStringKey.LANGUAGE_RTL_BADGE)
    val nativeNote = AppStrings.resolve(effectiveLocale, AppStringKey.LANGUAGE_NATIVE_NOTE)
    val openSystemSettingsLabel = AppStrings.resolve(effectiveLocale, AppStringKey.LANGUAGE_OPEN_SYSTEM_SETTINGS)
    val closeLabel = AppStrings.resolve(effectiveLocale, AppStringKey.ACTION_CLOSE)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(text = title, style = MaterialTheme.typography.titleLarge)
                if (effectiveLocale.isRtl) {
                    HermesTonalBadge(text = "RTL", tone = HermesBadgeTone.Tertiary, tabular = false)
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = nativeNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )

                LanguageOptionRow(
                    title = systemTitle,
                    subtitle = systemDesc,
                    tag = "system",
                    isRtl = systemResolved.isRtl,
                    rtlBadgeText = rtlBadge,
                    selected = selectedLocale == HermesLocale.SYSTEM,
                    onClick = { onSelectLocale(HermesLocale.SYSTEM) },
                )

                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))

                HermesLocale.explicitLocales.forEach { locale ->
                    LanguageOptionRow(
                        title = locale.nativeName,
                        subtitle = locale.englishName,
                        tag = locale.bcp47Tag,
                        isRtl = locale.isRtl,
                        rtlBadgeText = rtlBadge,
                        selected = selectedLocale == locale,
                        onClick = { onSelectLocale(locale) },
                    )
                }

                if (onOpenSystemAppLanguageSettings != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    HermesButton(
                        text = openSystemSettingsLabel,
                        onClick = onOpenSystemAppLanguageSettings,
                        style = HermesButtonStyle.Tonal,
                        leadingIcon = AppIconName.Translate,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(closeLabel)
            }
        },
    )
}

@Composable
private fun LanguageOptionRow(
    title: String,
    subtitle: String,
    tag: String,
    isRtl: Boolean,
    rtlBadgeText: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (selected) scheme.primaryContainer.copy(alpha = 0.55f) else scheme.surfaceContainerLow
    val borderColor = if (selected) scheme.primary else scheme.outlineVariant.copy(alpha = 0.45f)

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = HandTarget)
                .clip(RoundedCornerShape(14.dp))
                .background(container, RoundedCornerShape(14.dp))
                .border(1.dp, borderColor, RoundedCornerShape(14.dp))
                .selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = onClick,
                ).semantics { this.selected = selected }
                .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = scheme.onSurface,
                )
                if (isRtl) {
                    HermesTonalBadge(text = rtlBadgeText, tone = HermesBadgeTone.Tertiary, tabular = false)
                }
            }
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = scheme.onSurfaceVariant,
            )
        }
        HermesTonalBadge(text = tag, tone = HermesBadgeTone.Neutral, tabular = false)
    }
}
