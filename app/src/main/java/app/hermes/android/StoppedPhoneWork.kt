package app.hermes.android

import android.content.SharedPreferences
import org.json.JSONArray
import java.util.concurrent.ConcurrentHashMap

internal const val STOPPED_PHONE_WORK = "stopped_phone_executions"

/** A stop revokes only one authenticated execution, including on sockets that
 * have not attached yet. Never persist a command, server name, session or text. */
internal class StoppedPhoneWork(
    private val storage: (() -> SharedPreferences?)? = null,
) {
    private val stopped = ConcurrentHashMap.newKeySet<String>()
    private val durable = ConcurrentHashMap.newKeySet<String>()

    private fun key(
        identity: String?,
        target: RunningTarget,
    ): String {
        val run = target.admission
        return phoneTextDigest(
            JSONArray(listOf(identity.orEmpty(), target.profile, target.sessionId, target.epoch, run.id, run.generation)).toString(),
        )
    }

    fun block(
        identity: String?,
        target: RunningTarget,
    ): Boolean {
        val id = key(identity, target)
        stopped.add(id)
        if (id in durable || storage == null) return true
        // Mark in memory before any disk work. A failed commit must never
        // roll back the running process's stop or count as a durable record.
        val saved = runCatching { storage.invoke()?.edit()?.putBoolean(id, true)?.commit() == true }.getOrDefault(false)
        if (saved) durable.add(id)
        return saved
    }

    fun blocks(
        identity: String?,
        target: RunningTarget,
    ): Boolean {
        val id = key(identity, target)
        if (id in stopped) return true
        val read = storage ?: return false
        // The check runs before accepting a device frame, not after the
        // asynchronous prompt receipt or UI reattachment. Fail closed if the
        // marker store cannot be read.
        val blocked = runCatching { read()?.getBoolean(id, false) }.getOrNull() ?: return true
        if (blocked) stopped.add(id)
        return blocked || id in stopped
    }
}
