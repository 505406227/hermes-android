package app.hermes.android

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

internal enum class TranscriptDisplayMode(
    val label: String,
) {
    Expanded("全部展开"),
    Partial("部分详细"),
    Collapsed("全部折叠"),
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
    private val prefs: SharedPreferences,
) {
    var choice by mutableStateOf(
        TranscriptDisplayChoice(
            TranscriptDisplayMode.entries.firstOrNull { it.name == prefs.getString(MODE_KEY, null) } ?: TranscriptDisplayMode.Collapsed,
            prefs.getInt(REVISION_KEY, 0),
        ),
    )
        private set

    fun select(mode: TranscriptDisplayMode) {
        val next = TranscriptDisplayChoice(mode, choice.revision + 1)
        prefs
            .edit()
            .putString(MODE_KEY, mode.name)
            .putInt(REVISION_KEY, next.revision)
            .apply()
        choice = next
    }

    internal fun stageTransfer(
        changes: PreferenceChanges,
        mode: TranscriptDisplayMode,
    ) {
        val next = TranscriptDisplayChoice(mode, choice.revision + 1)
        changes.stage(prefs, mapOf(MODE_KEY to mode.name, REVISION_KEY to next.revision)) { choice = next }
    }

    private companion object {
        const val MODE_KEY = "transcript_display_mode"
        const val REVISION_KEY = "transcript_display_revision"
    }
}

@Composable
internal fun rememberTranscriptDisplay(prefs: SharedPreferences): TranscriptDisplaySettings =
    remember(prefs) { TranscriptDisplaySettings(prefs) }
