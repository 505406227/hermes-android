package app.hermes.android

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Tracks which session parameter menu is currently open for the active conversation. */
@Stable
internal class SessionParameterMenuState {
    var activeMenu: SessionMenu? by mutableStateOf(null)
        private set

    fun open(menu: SessionMenu) {
        activeMenu = menu
    }

    fun openModels() {
        activeMenu = SessionMenu.Models
    }

    fun openReasoning() {
        activeMenu = SessionMenu.Reasoning
    }

    fun openContextUsage() {
        activeMenu = SessionMenu.Usage
    }

    fun dismiss() {
        activeMenu = null
    }
}
