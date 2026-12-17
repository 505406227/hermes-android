package app.hermes.android.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class TicketExchangeTest {
    @Test
    fun aRefusedOrLateTicketNeverReachesTheNextCaller() {
        val serial = Executors.newSingleThreadExecutor()
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val interrupted = AtomicBoolean()
        try {
            assertThrows(IOException::class.java) { awaitTicket(serial) { null } }
            assertEquals("next", awaitTicket(serial) { "next" })
            assertThrows(IOException::class.java) {
                awaitTicket(serial, timeoutMillis = 750) {
                    started.countDown()
                    try {
                        release.await(10, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        interrupted.set(true)
                    }
                    "late"
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            release.countDown()
            assertEquals("fresh", awaitTicket(serial) { "fresh" })
            assertFalse(interrupted.get())
        } finally {
            release.countDown()
            serial.shutdownNow()
        }
    }
}
