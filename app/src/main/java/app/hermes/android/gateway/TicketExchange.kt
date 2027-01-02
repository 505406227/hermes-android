package app.hermes.android.gateway

import java.util.concurrent.ExecutorService
import app.hermes.android.runtime.engine.awaitTicket as engineAwaitTicket

/** Failure to obtain one single-use ticket does not invalidate other sessions. */
internal fun awaitTicket(
    serial: ExecutorService,
    timeoutMillis: Long = 12_000L,
    exchange: () -> String?,
): String = engineAwaitTicket(serial, timeoutMillis, exchange)
