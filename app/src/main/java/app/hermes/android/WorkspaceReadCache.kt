package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.WeakHashMap

/** Each signed-in account and profile owns separate preferences for confirmed reads. */
internal class WorkspaceReadCache(
    private val prefs: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Request {
        lateinit var result: Deferred<String>
        var readers = 1
    }

    private class Readers {
        val requests = mutableMapOf<String, Request>()
        val accessRevision = MutableStateFlow(0L)
    }

    private val readers = synchronized(stores) { stores.getOrPut(prefs) { Readers() } }
    private val pending = readers.requests
    private val lock get() = pending
    internal val accessRevision: StateFlow<Long> get() = readers.accessRevision

    fun clear() = removeWhere { true }

    internal fun offlineCount(): Int = synchronized(lock) { prefs.all.keys.count { it.startsWith(DATA) } }

    /** Clearing disposable previews cannot reset denial markers or authorize a late response. */
    internal fun clearOffline(current: () -> Boolean = { true }): Boolean =
        synchronized(lock) {
            if (!current()) return false
            val editor = prefs.edit()
            for (key in prefs.all.keys.filter { it.startsWith(DATA) || it.startsWith(TIME) }) {
                if (!current()) return false
                editor.remove(key)
            }
            if (!current()) return false
            val stale = pending.values.toList()
            pending.clear()
            stale.forEach { it.result.cancel(Invalidated()) }
            val committed = editor.commit()
            readers.accessRevision.value++
            committed
        }

    internal fun peek(key: String): String? = prefs.getString(DATA + key, null)

    internal fun confirmedAt(key: String): Long = prefs.getLong(TIME + key, 0L)

    internal fun isBlocked(scope: String): Boolean = prefs.getBoolean(DENIED + scope, false)

    internal fun block(scope: String) {
        synchronized(lock) {
            removeWhere { it.startsWith(scope) }
            prefs.edit().putBoolean(DENIED + scope, true).apply()
            readers.accessRevision.value++
        }
    }

    internal fun unblock(scope: String) {
        if (isBlocked(scope)) prefs.edit().remove(DENIED + scope).apply()
    }

    internal fun removeWhere(matches: (String) -> Boolean) = invalidate(matches, keepData = false)

    internal fun expireWhere(matches: (String) -> Boolean) = invalidate(matches, keepData = true)

    internal fun rewriteCached(
        key: String,
        transform: (String) -> String?,
    ) {
        synchronized(lock) {
            pending.remove(key)?.result?.cancel(Invalidated())
            val raw = prefs.getString(DATA + key, null) ?: return
            val updated = runCatching { transform(raw) }.getOrNull()
            val editor = prefs.edit()
            if (updated == null || updated.length > MAX_ENTRY) {
                editor.remove(DATA + key).remove(TIME + key)
            } else {
                editor.putString(DATA + key, updated).putLong(TIME + key, 0)
            }
            editor.apply()
        }
    }

    private fun invalidate(
        matches: (String) -> Boolean,
        keepData: Boolean,
    ) {
        synchronized(lock) {
            val editor = prefs.edit()
            val keys =
                pending.keys +
                    prefs.all.keys.mapNotNull { raw ->
                        when {
                            raw.startsWith(DATA) -> raw.removePrefix(DATA)
                            raw.startsWith(TIME) -> raw.removePrefix(TIME)
                            raw.startsWith(DENIED) -> raw.removePrefix(DENIED)
                            else -> null
                        }
                    }
            for (key in keys.filter(matches)) {
                pending.remove(key)?.result?.cancel(Invalidated())
                if (keepData && prefs.contains(DATA + key)) editor.putLong(TIME + key, 0) else editor.remove(TIME + key)
                if (!keepData) editor.remove(DATA + key).remove(DENIED + key)
            }
            editor.apply()
        }
    }

    internal suspend fun read(
        key: String,
        force: Boolean,
        onFailure: (Exception) -> Unit = {},
        onPublished: (String) -> Unit = {},
        fetch: suspend () -> String,
    ): String {
        val caller = currentCoroutineContext()
        caller.ensureActive()
        val request =
            synchronized(lock) {
                pending[key]?.also { it.readers++ } ?: run {
                    val at = prefs.getLong(TIME + key, 0)
                    if (!force && at > 0 && now() - at in 0 until FRESH_MILLIS) peek(key)?.let { return it }
                    Request().also { fresh ->
                        // The last reader owns cancellation, so closing a prefetch cannot cut off a foreground reader.
                        fresh.result =
                            CoroutineScope(caller.minusKey(Job)).async(start = CoroutineStart.LAZY) {
                                fill(key, fresh, onFailure, onPublished, fetch)
                            }
                        pending[key] = fresh
                    }
                }
            }
        try {
            return request.result.await()
        } finally {
            synchronized(lock) {
                if (--request.readers == 0 && pending[key] === request) {
                    pending.remove(key)
                    request.result.cancel()
                }
            }
        }
    }

    private suspend fun fill(
        key: String,
        request: Request,
        onFailure: (Exception) -> Unit,
        onPublished: (String) -> Unit,
        fetch: suspend () -> String,
    ): String {
        try {
            val body = fetch()
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                if (pending[key] !== request) throw Invalidated()
                val editor = prefs.edit()
                if (body.length <= MAX_ENTRY) {
                    val otherTimes = prefs.all.filterKeys { it.startsWith(TIME) && it != TIME + key }
                    if (otherTimes.size >= MAX_ENTRIES) {
                        val oldest = otherTimes.minByOrNull { (it.value as? Long) ?: 0 }?.key?.removePrefix(TIME)
                        if (oldest != null) editor.remove(DATA + oldest).remove(TIME + oldest)
                    }
                    editor.putString(DATA + key, body).putLong(TIME + key, now())
                } else {
                    editor.remove(DATA + key).remove(TIME + key)
                }
                editor.apply()
                onPublished(body)
            }
            return body
        } catch (cancelled: CancellationException) {
            synchronized(lock) {
                if (pending[key] === request) pending.remove(key)
            }
            throw cancelled
        } catch (e: Exception) {
            synchronized(lock) {
                if (pending[key] === request) {
                    pending.remove(key)
                    onFailure(e)
                }
            }
            throw e
        } finally {
            synchronized(lock) { if (pending[key] === request) pending.remove(key) }
        }
    }

    private companion object {
        val stores = WeakHashMap<SharedPreferences, Readers>()
        const val DATA = "workspace.data."
        const val TIME = "workspace.time."
        const val DENIED = "workspace.denied."
        const val FRESH_MILLIS = 30_000L
        const val MAX_ENTRIES = 96
        const val MAX_ENTRY = 128 * 1024
    }

    private class Invalidated : CancellationException("Workspace read invalidated")
}
