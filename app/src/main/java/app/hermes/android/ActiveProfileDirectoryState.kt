package app.hermes.android

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap

/**
 * Tracks per-profile directory activity stream liveness so the directory router and observation
 * observers share a single account/auth/libraryIndex-scoped snapshot map.
 *
 * Values preserve tri-state semantics used by observers: `true` when the stream is active,
 * `false` when a snapshot cleared it, and absent when unknown or reset.
 */
@Stable
internal class ActiveProfileDirectoryState(
    private val states: SnapshotStateMap<String?, Boolean> = mutableStateMapOf(),
) {
    val activeByProfile: SnapshotStateMap<String?, Boolean>
        get() = states

    fun isActive(profile: String?): Boolean = states[profile] == true

    fun markActive(
        profile: String?,
        active: Boolean,
    ) {
        states[profile] = active
    }

    fun remove(profile: String?): Boolean? = states.remove(profile)

    fun clear() {
        states.clear()
    }
}
