package app.hermes.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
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
    val context = LocalContext.current
    val localLocale = LocalHermesLocale.current
    val localResources = LocalResources.current
    val resources =
        remember(context, localLocale, localResources, effectiveLocale) {
            if (effectiveLocale == localLocale) {
                localResources
            } else {
                context.forHermesLocale(effectiveLocale).resources
            }
        }
    val title = resources.getString(R.string.parity_language_title)
    val systemTitle = resources.getString(R.string.parity_language_system)
    val systemDesc = resources.getString(R.string.parity_language_system_desc, systemResolved.nativeName)
    val rtlBadge = resources.getString(R.string.parity_language_rtl_badge)
    val openSystemSettingsLabel = resources.getString(R.string.parity_language_open_system_settings)
    val totalCount = 1 + HermesLocale.explicitLocales.size

    ProfileSettingsLayout(title = title, onBack = onDismiss) {
        SettingsSegmentedGroup {
            LanguageOptionRow(
                title = systemTitle,
                subtitle = systemDesc,
                isRtl = systemResolved.isRtl,
                rtlBadgeText = rtlBadge,
                selected = selectedLocale == HermesLocale.SYSTEM,
                index = 0,
                count = totalCount,
                onClick = { onSelectLocale(HermesLocale.SYSTEM) },
            )
            HermesLocale.explicitLocales.forEachIndexed { offset, locale ->
                LanguageOptionRow(
                    title = locale.nativeName,
                    subtitle = locale.englishName,
                    isRtl = locale.isRtl,
                    rtlBadgeText = rtlBadge,
                    selected = selectedLocale == locale,
                    index = offset + 1,
                    count = totalCount,
                    onClick = { onSelectLocale(locale) },
                )
            }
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
}

@Composable
private fun LanguageOptionRow(
    title: String,
    subtitle: String,
    isRtl: Boolean,
    rtlBadgeText: String,
    selected: Boolean,
    index: Int,
    count: Int,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val container = if (selected) scheme.primaryContainer.copy(alpha = 0.55f) else scheme.surfaceContainerLow

    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = count, containerColor = container)
                .heightIn(min = 58.dp)
                .selectable(
                    selected = selected,
                    role = Role.RadioButton,
                    onClick = onClick,
                ).semantics { this.selected = selected }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
            )
        }
    }
}
