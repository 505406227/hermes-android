package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** In-memory registration. Selection is per login and Bot, independent of any folder or bubble. */
internal class PhoneComputerAccess(
    private val owner: String,
    private val profile: String,
    val deviceId: String,
    private val access: PhoneProfileAccess,
    private val onTurnEnded: (String?, PhoneCallScope?) -> Unit = { _, _ -> },
    private val handle: suspend (PhoneCallScope, PhoneComputerCall, () -> Boolean) -> JSONObject,
) {
    private val operations = Mutex()

    fun register() {
        check(current?.access?.current != true)
        current = this
    }

    fun close() {
        if (current === this) current = null
    }

    fun notifyTurnEnded(
        sessionId: String?,
        completedScope: PhoneCallScope? = null,
    ) {
        if (current === this && access.current) {
            onTurnEnded(sessionId, completedScope)
        }
    }

    fun execution(
        scope: PhoneCallScope,
        detail: String,
        valid: () -> Boolean,
    ): PhoneExecution? {
        if (current !== this || !access.current) return null

        fun live() = current === this && access.current && valid()
        return phoneComputerExecution(detail, ::live) { call ->
            operations.withLock {
                withContext(Dispatchers.Main.immediate) {
                    if (!live()) throw SecurityException()
                    handle(scope, call, ::live)
                }
            }
        }
    }

    companion object {
        @Volatile private var current: PhoneComputerAccess? = null

        fun lookup(
            owner: String,
            profile: String,
        ) = current?.takeIf {
            it.owner == owner && it.profile == profile && it.access.current
        }
    }
}
