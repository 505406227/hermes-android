package app.hermes.android

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue

/** Tracks the selected bot profile inside the Settings workspace across recreation. */
@Stable
internal class SettingsProfileSelectionState(
    initialProfile: String?,
) {
    var selectedProfile: String? by mutableStateOf(initialProfile)
        private set

    fun select(profile: String?) {
        selectedProfile = profile
    }

    companion object {
        // Wrap in a single-element list so an explicit null selection survives SaveableStateRegistry.
        val Saver: Saver<SettingsProfileSelectionState, Any> =
            listSaver<SettingsProfileSelectionState, String?>(
                save = { listOf(it.selectedProfile) },
                restore = { SettingsProfileSelectionState(it.firstOrNull()) },
            )
    }
}
