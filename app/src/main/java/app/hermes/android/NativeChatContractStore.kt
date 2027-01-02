package app.hermes.android

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap

/** Holds observed [NativeChatContract] entries keyed by bot profile for the current account scope. */
@Stable
internal class NativeChatContractStore(
    private val entries: SnapshotStateMap<String, NativeChatContract> = mutableStateMapOf(),
) {
    val contracts: SnapshotStateMap<String, NativeChatContract>
        get() = entries

    fun contractFor(profile: String?): NativeChatContract? = profile?.let(entries::get)

    fun record(
        profile: String,
        contract: NativeChatContract,
    ) {
        entries[profile] = contract
    }

    fun clear() {
        entries.clear()
    }
}
