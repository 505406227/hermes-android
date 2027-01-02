package app.hermes.android

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** Tracks the saved parallel comparison branch count for the active route. */
@Stable
internal class ParallelBranchCounterState {
    var count: Int by mutableIntStateOf(0)
        private set

    fun update(value: Int) {
        count = value
    }

    fun reset() {
        count = 0
    }
}
