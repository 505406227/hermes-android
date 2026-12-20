package app.hermes.android

import java.util.concurrent.atomic.AtomicBoolean

/** A single, non-renewable foreground approval. Its time includes navigation and registration. */
internal class MobileActionWindow(
    private val grant: PhoneProfileAccess,
    private val accepted: Long,
    private val present: () -> Boolean,
) {
    val expires = accepted + 5 * 60_000L
    private val closed = AtomicBoolean()

    fun remaining(now: Long): Long {
        if (closed.get()) return 0L
        if (!grant.current || now !in accepted until expires || !present()) close()
        return if (closed.get()) 0L else expires - now
    }

    fun close() {
        closed.set(true)
    }
}
