package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking

/** Document providers may include private URIs in exceptions. None leave the read step. */
internal class BackupImportReadFailure(
    val sizeOrMemory: Boolean,
) : Exception()

/** Main-thread picker ownership. A new page never inherits the previous page's permission to restore. */
internal class BackupImportTarget(
    private val instanceProvider: () -> String,
    val profile: String,
    private val expiredProvider: () -> String,
    private val permitted: () -> Boolean,
) {
    constructor(
        instance: String,
        profile: String,
        expired: String,
        permitted: () -> Boolean,
    ) : this(
        instanceProvider = { instance },
        profile = profile,
        expiredProvider = { expired },
        permitted = permitted,
    )

    val instance: String get() = instanceProvider()
    private val expired: String get() = expiredProvider()
    private val ownerThread = Thread.currentThread()

    class Ticket internal constructor(
        private val retained: () -> Boolean,
    ) {
        internal var claimed = false

        @Volatile internal var revoked = false
        internal val live get() = !revoked && retained()
    }

    var selection by mutableStateOf<Ticket?>(null)
        private set

    @Volatile private var retired = false
    val current get() = !retired && profile.isNotBlank() && profile == profile.trim() && permitted()

    fun begin(retained: () -> Boolean = { true }): Ticket? {
        if (selection != null || !current || !retained()) return null
        return Ticket(retained).also { selection = it }
    }

    fun finish(ticket: Ticket) {
        ticket.revoked = true
        if (selection === ticket) selection = null
    }

    fun close() {
        retired = true
        selection?.revoked = true
        selection = null
    }

    suspend fun restore(
        ticket: Ticket,
        read: suspend () -> Pair<String, ByteArray>,
        upload: suspend (String, ByteArray, NativeWriteGuard) -> SpawnedActionReceipt,
    ): SpawnedActionReceipt {
        if (ticket !== selection || ticket.claimed) throw ApiException(expired)
        ticket.claimed = true
        val caller = currentCoroutineContext()

        fun verifyLive() {
            caller.ensureActive()
            if (retired || !ticket.live) throw ApiException(expired)
        }

        fun verifyPage() {
            verifyLive()
            if (ticket !== selection || !current) throw ApiException(expired)
        }

        val guard =
            NativeWriteGuard {
                // The UI caller checks directly. Only OkHttp, outside application locks, waits for Main.
                if (Thread.currentThread() === ownerThread) {
                    verifyPage()
                } else {
                    verifyLive()
                    runBlocking(Dispatchers.Main.immediate) { verifyPage() }
                    verifyLive()
                }
            }
        guard.verify()
        val (fileName, bytes) =
            try {
                read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OutOfMemoryError) {
                // The bounded reader can still exceed the available heap while copying a ZIP.
                throw BackupImportReadFailure(true)
            } catch (error: Exception) {
                throw BackupImportReadFailure(error is IllegalArgumentException)
            }
        guard.verify()
        val receipt = upload(fileName, bytes, guard)
        guard.verify()
        return receipt
    }
}

/** v1.1.2 status is keyed by action name. A successful exit without a matching job is inconclusive. */
internal fun BackgroundActionStatus.matchesImportReceipt(receipt: SpawnedActionReceipt): Boolean {
    if (!receipt.ok || receipt.name != "import" || name != receipt.name || !matchesReceipt(receipt)) return false
    return (receipt.pid != null && pid == receipt.pid) ||
        (!receipt.actionId.isNullOrBlank() && actionId == receipt.actionId)
}
