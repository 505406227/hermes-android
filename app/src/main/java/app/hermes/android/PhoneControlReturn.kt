package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

/** Only a trip that actually left the app can supply a result. Save the subject digest, never its raw fields. */
internal class PhoneControlReturn(
    private val owner: String?,
    private val revision: Int,
) {
    private var startedAt = 0L
    private var paused = false
    var returnedWithoutAccessibility by mutableStateOf(false)
        private set

    fun clear() {
        startedAt = 0L
        paused = false
        returnedWithoutAccessibility = false
    }

    fun begin(now: Long) {
        clear()
        if (!owner.isNullOrBlank() && now > 0L) startedAt = now
    }

    fun onPause() {
        if (startedAt > 0L) paused = true
    }

    fun resume(
        enabled: Boolean,
        now: Long,
    ): Boolean {
        if (!paused) {
            if (enabled) returnedWithoutAccessibility = false
            return false
        }
        val started = startedAt
        clear()
        if (started <= 0L || now < started) return false
        val action = resolvePhoneControlResume(true, enabled, started, now)
        returnedWithoutAccessibility = action.returnedWithoutAccessibility
        return action.autoEnableNow
    }

    fun snapshot(): List<Any>? {
        if (owner.isNullOrBlank() || !paused && !returnedWithoutAccessibility) return null
        return listOf(owner, revision, startedAt, returnedWithoutAccessibility)
    }

    companion object {
        fun restore(
            values: List<Any>,
            owner: String?,
            revision: Int,
        ): PhoneControlReturn? {
            // rememberSaveable inputs reset live state but are not checked against a restored bundle.
            if (owner.isNullOrBlank() || values.size != 4 || values[0] != owner || values[1] != revision) return null
            val started = values[2] as? Long ?: return null
            val hint = values[3] as? Boolean ?: return null
            if (started < 0L || hint != (started == 0L)) return null
            return PhoneControlReturn(owner, revision).apply {
                startedAt = started
                paused = started > 0L
                returnedWithoutAccessibility = hint
            }
        }
    }
}

@Composable
internal fun rememberPhoneControlReturn(
    owner: String?,
    revision: Int,
): PhoneControlReturn =
    rememberSaveable(
        owner,
        revision,
        saver =
            listSaver<PhoneControlReturn, Any>(
                save = { it.snapshot().orEmpty() },
                restore = { PhoneControlReturn.restore(it, owner, revision) },
            ),
    ) { PhoneControlReturn(owner, revision) }

@Composable
internal fun ObservePhoneControlReturn(
    pending: PhoneControlReturn,
    enabled: () -> Boolean,
    onReady: () -> Unit,
) {
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { pending.onPause() }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (pending.resume(enabled(), System.currentTimeMillis())) onReady()
    }
}
