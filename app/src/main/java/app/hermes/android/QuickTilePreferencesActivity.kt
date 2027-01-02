package app.hermes.android

import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Handles Android `TileService.ACTION_QS_TILE_PREFERENCES` when the user long-presses
 * the Hermes Quick Settings tile to choose its launch mode.
 */
class QuickTilePreferencesActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isValidQuickTilePreferencesIntent(intent, packageName)) {
            finish()
            return
        }
        window.setBackgroundDrawableResource(android.R.color.transparent)

        val prefs = applicationContext.getSharedPreferences(QUICK_TILE_PREFS, Context.MODE_PRIVATE)
        setContent {
            ProvideActivityHermesLocale {
                BackHandler { finish() }
                HermesAppTheme(remember { HermesThemePreferences.create(applicationContext) }) {
                    val currentMode = remember { HermesQuickTilePrefs.readMode(prefs) }
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp)
                                    .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.quick_tile_prefs_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Column(
                                modifier = Modifier.fillMaxWidth().selectableGroup(),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                QuickTileActionMode.entries.forEach { mode ->
                                    val selected = mode == currentMode
                                    Row(
                                        modifier =
                                            Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(12.dp))
                                                .selectable(
                                                    selected = selected,
                                                    role = Role.RadioButton,
                                                    onClick = {
                                                        HermesQuickTilePrefs.setMode(
                                                            this@QuickTilePreferencesActivity,
                                                            mode,
                                                        )
                                                        finish()
                                                    },
                                                ).padding(horizontal = 8.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        RadioButton(
                                            selected = selected,
                                            onClick = null,
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = stringResource(mode.titleRes()),
                                                style = MaterialTheme.typography.bodyLarge,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                            )
                                            Text(
                                                text = stringResource(mode.subtitleRes()),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(onClick = { finish() }) {
                                    Text(stringResource(R.string.parity_action_cancel))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun QuickTileActionMode.titleRes(): Int =
    when (this) {
        QuickTileActionMode.NEW_CHAT -> R.string.quick_tile_prefs_mode_new_chat
        QuickTileActionMode.LIVE_VOICE -> R.string.quick_tile_prefs_mode_live_voice
        QuickTileActionMode.COMMAND_CENTER -> R.string.quick_tile_prefs_mode_command_center
        QuickTileActionMode.LAST_CHAT -> R.string.quick_tile_prefs_mode_last_chat
    }

private fun QuickTileActionMode.subtitleRes(): Int =
    when (this) {
        QuickTileActionMode.NEW_CHAT -> R.string.quick_tile_prefs_mode_new_chat_desc
        QuickTileActionMode.LIVE_VOICE -> R.string.quick_tile_prefs_mode_live_voice_desc
        QuickTileActionMode.COMMAND_CENTER -> R.string.quick_tile_prefs_mode_command_center_desc
        QuickTileActionMode.LAST_CHAT -> R.string.quick_tile_prefs_mode_last_chat_desc
    }
