package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.edit

internal enum class TranscriptDisplayMode(
    val labelKey: AppStringKey,
) {
    Expanded(AppStringKey.TOOLS_EXPAND),
    Partial(AppStringKey.TOOLS_PARTIAL),
    Collapsed(AppStringKey.TOOLS_COLLAPSE),
    ;

    val label: String get() = AppStrings.resolve(HermesLocale.ZH_CN, labelKey)
}

internal data class TranscriptDisplayChoice(
    val mode: TranscriptDisplayMode = TranscriptDisplayMode.Collapsed,
    val revision: Int = 0,
) {
    fun expanded(
        part: Part.Reasoning,
        defaultOpen: Boolean = false,
    ): Boolean {
        if (part.userExpanded != null && currentOverride(part.displayRevision)) return part.userExpanded
        return mode == TranscriptDisplayMode.Expanded || mode == TranscriptDisplayMode.Partial && defaultOpen
    }

    fun expanded(part: Part.Tool): Boolean {
        if (part.displayRevision == revision || revision == 0 && part.displayRevision == null && part.open) return part.open
        return mode == TranscriptDisplayMode.Expanded
    }

    private fun currentOverride(overrideRevision: Int?): Boolean = overrideRevision == revision || overrideRevision == null && revision == 0
}

internal val LocalTranscriptDisplay = compositionLocalOf { TranscriptDisplayChoice() }

internal class TranscriptDisplaySettings(
    internal val prefs: SharedPreferences,
) {
    internal fun storedMode(): TranscriptDisplayMode {
        val name =
            try {
                prefs.getString(MODE_KEY, null)
            } catch (_: ClassCastException) {
                null
            }
        return TranscriptDisplayMode.entries.firstOrNull { it.name == name } ?: TranscriptDisplayMode.Collapsed
    }

    internal fun storedRevision(): Int =
        try {
            prefs.getInt(REVISION_KEY, 0)
        } catch (_: ClassCastException) {
            0
        }

    private fun readChoice() = TranscriptDisplayChoice(storedMode(), storedRevision())

    var choice by mutableStateOf(readChoice())
        private set

    fun select(mode: TranscriptDisplayMode) {
        prefs.withPreferenceWriter {
            val next = TranscriptDisplayChoice(mode, storedRevision() + 1)
            prefs.edit {
                putString(MODE_KEY, mode.name)
                putInt(REVISION_KEY, next.revision)
            }
            choice = next
        }
    }

    internal fun stageTransfer(
        changes: PreferenceChanges,
        mode: TranscriptDisplayMode,
    ) {
        changes.stage(prefs, mapOf(MODE_KEY to mode.name, REVISION_KEY to storedRevision() + 1)) { choice = readChoice() }
    }

    private companion object {
        const val MODE_KEY = "transcript_display_mode"
        const val REVISION_KEY = "transcript_display_revision"
    }
}

@Composable
internal fun rememberTranscriptDisplay(prefs: SharedPreferences): TranscriptDisplaySettings =
    remember(prefs) { TranscriptDisplaySettings(prefs) }
