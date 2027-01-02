package app.hermes.android

import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf

/** Holds signed-in account metadata fetched from `/api/auth/me`. */
@Stable
internal class AccountIdentityStatusState(
    private val accountInfoState: MutableState<AuthAccountInfo?> = mutableStateOf(null),
) {
    val accountInfo: AuthAccountInfo?
        get() = accountInfoState.value

    fun update(info: AuthAccountInfo?) {
        accountInfoState.value = info
    }

    fun reset() {
        accountInfoState.value = null
    }
}

/** Holds the current foreground server connection health classification. */
@Stable
internal class ServerConnectionHealthState(
    private val statusState: MutableState<ServerHealthState> = mutableStateOf(ServerHealthState.CHECKING),
) {
    val status: ServerHealthState
        get() = statusState.value

    fun update(next: ServerHealthState) {
        statusState.value = next
    }

    fun reset() {
        statusState.value = ServerHealthState.CHECKING
    }
}

/** Tracks invalidations of cached scheduled-task read models. */
@Stable
internal class ScheduleCacheRevisionState(
    private val revisionState: MutableIntState = mutableIntStateOf(0),
) {
    val revision: Int
        get() = revisionState.intValue

    fun bump() {
        revisionState.intValue++
    }

    fun update(value: Int) {
        revisionState.intValue = value
    }

    fun reset() {
        revisionState.intValue = 0
    }
}

/** Tracks whether the network revision changed between foreground server health checks. */
internal class ServerHealthNetworkTracker(
    initialRevision: Int,
) {
    private var lastObservedRevision = initialRevision

    fun consumeChanged(revision: Int): Boolean {
        val changed = lastObservedRevision != revision
        lastObservedRevision = revision
        return changed
    }
}
