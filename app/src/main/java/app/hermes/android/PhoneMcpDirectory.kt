package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

/** Keeps the last authorized phone directory while its page is hidden or refreshing. */
internal class PhoneMcpDirectory(
    private val permitted: () -> Boolean,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val load: suspend () -> List<PhoneServer>,
) {
    private var revision = 0L
    private var checkedAt: Long? = null
    var rows by mutableStateOf<List<PhoneServer>?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var changing by mutableStateOf(false)
        private set
    var needsCheck by mutableStateOf(false)
        private set

    private data class Tools(
        val items: List<String>,
        val at: Long,
    )

    private val tools = mutableMapOf<PhoneServer, Tools>()

    fun clear() {
        revision++
        rows = null
        checkedAt = null
        tools.clear()
        failed = true
        loading = false
        needsCheck = false
    }

    private fun allowed(): Boolean {
        if (permitted()) return true
        clear()
        return false
    }

    private suspend fun read(request: Long): List<PhoneServer>? =
        try {
            load().also { result -> require(result.distinctBy { it.name }.size == result.size) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (revision == request && failure.isBotPermissionDenied()) clear()
            null
        }

    suspend fun refresh(force: Boolean = false) {
        if (!allowed() || loading || changing) return
        if (!force && !needsCheck && checkedAt?.let { elapsedMillis() - it in 0L until 30_000L } == true) return
        val request = ++revision
        loading = true
        try {
            val result = read(request)
            if (!allowed() || revision != request) return
            failed = result == null
            if (result != null) {
                rows = result
                checkedAt = elapsedMillis()
                needsCheck = false
                tools.clear()
            }
        } finally {
            if (revision == request) loading = false
        }
    }

    suspend fun serverTools(
        server: PhoneServer,
        read: suspend () -> List<String>,
    ): List<String>? {
        if (!allowed() || server !in rows.orEmpty()) return null
        tools[server]?.takeIf { elapsedMillis() - it.at in 0L until 30_000L }?.let { return it.items }
        val request = revision
        val result =
            try {
                read()
            } catch (failure: Exception) {
                if (revision == request) {
                    if (failure.isBotPermissionDenied()) {
                        clear()
                    } else if (failure is PhoneMcpTargetChangedException) {
                        tools.remove(server)
                        checkedAt = null
                    }
                }
                throw failure
            }
        if (!allowed() || request != revision || server !in rows.orEmpty()) return null
        tools[server] = Tools(result, elapsedMillis())
        return result
    }

    /** A missing write response is reconciled with one read. Never issue the change twice. */
    suspend fun change(
        project: (List<PhoneServer>) -> List<PhoneServer>,
        work: suspend () -> Unit,
    ): Boolean {
        if (!allowed() || changing || needsCheck) return false
        val before = rows ?: return false
        val expected = project(before)
        if (expected == before) return false
        val transaction = ++revision
        checkedAt = null
        loading = false
        changing = true
        rows = expected
        tools.clear()
        try {
            val acknowledged =
                try {
                    work()
                    true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure.isBotPermissionDenied()) {
                        clear()
                        return false
                    }
                    false
                }
            if (!allowed() || revision != transaction) return false
            val result = read(transaction)
            if (!allowed() || revision != transaction) return false
            if (result != null) checkedAt = elapsedMillis()
            needsCheck = !acknowledged && result == null
            failed = result == null
            rows = result ?: if (acknowledged) expected else before
            return acknowledged || result != null && expected.size <= before.size && result.toSet() == expected.toSet()
        } catch (cancelled: CancellationException) {
            if (allowed() && revision == transaction) {
                rows = before
                needsCheck = true
            }
            throw cancelled
        } finally {
            changing = false
        }
    }
}
