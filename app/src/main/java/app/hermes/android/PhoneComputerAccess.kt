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
    private val handle: suspend (PhoneCallScope, PhoneComputerCall, () -> Boolean) -> JSONObject,
) {
    private val operations = Mutex()

    fun register() {
        check(current == null)
        current = this
    }

    fun close() {
        if (current === this) current = null
    }

    fun execution(scope: PhoneCallScope, detail: String, valid: () -> Boolean): PhoneExecution? {
        if (current !== this) return null
        fun live() = current === this && valid()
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
        fun lookup(owner: String, profile: String) = current?.takeIf { it.owner == owner && it.profile == profile }
    }
}
