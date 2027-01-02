package app.hermes.android.runtime.engine

import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/** Failure to obtain one single-use ticket does not invalidate other sessions. */
fun awaitTicket(
    serial: ExecutorService,
    timeoutMillis: Long = 12_000L,
    exchange: () -> String?,
): String {
    val pending = serial.submit<String?> { exchange() }
    val ticket =
        try {
            pending.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: Exception) {
            // Skip work still queued. Never interrupt an exchange that already owns the pipe.
            pending.cancel(false)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw IOException("grant unavailable", error)
        }
    return ticket ?: throw IOException("grant unavailable")
}
