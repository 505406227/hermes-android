package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class DeliveryAccessTest {
    @Test
    fun pickerCannotBorrowRestoredProfileOrPhysicalSessionAccess() =
        runBlocking {
            val permissions = DeliveryRevocations()

            fun original() =
                PendingDelivery(
                    "account",
                    byteArrayOf(1),
                    permissions.capture("a", setOf("s", "alias")),
                    null,
                )
            var opens = 0
            val document = original()
            permissions.revoke("b")
            permissions.revoke("a", "other")
            document.revalidate("account")
            assertFalse(document.allowed("new-account"))
            permissions.revoke("a", "alias")
            assertTrue(original().allowed("account"))
            assertTrue(runCatching { document.revalidate("account") }.isFailure)
            assertTrue(
                runCatching {
                    document.write({ "account" }) {
                        opens++
                        ByteArrayOutputStream()
                    }
                }.isFailure,
            )
            assertEquals(0, opens)
            val second = original()
            permissions.revoke("a")
            assertFalse(second.allowed("account"))
            val third = original()
            permissions.reset()
            assertFalse(third.allowed("account"))
        }

    @Test
    fun recheckRevocationIsObservedBeforeOpeningAndAfterEveryWrite() =
        runBlocking {
            val grants = DeliveryRevocations()

            fun lease() = grants.capture("a", setOf("source"))
            val payload = ByteArray(100_000)
            val invalid = PendingDelivery("user", payload, lease()) { grants.revoke("a") }
            assertTrue(runCatching { invalid.revalidate("user") }.isFailure)
            val current = PendingDelivery("user", payload, lease(), null)
            val target =
                object : ByteArrayOutputStream() {
                    override fun write(
                        bytes: ByteArray,
                        off: Int,
                        len: Int,
                    ) {
                        super.write(bytes, off, len)
                        grants.revoke("a", "source")
                    }
                }
            assertTrue(runCatching { current.write({ "user" }) { target } }.isFailure)
            assertEquals(32 * 1024, target.size())
        }

    @Test
    fun cancellationDuringABlockingWriteDoesNotPermitAnotherBlock() =
        runBlocking {
            val delivery = PendingDelivery("a", ByteArray(100_000), { true }, null)
            val target = ByteArrayOutputStream()
            val job =
                async {
                    val running = this
                    delivery.write({ "a" }) {
                        object : ByteArrayOutputStream() {
                            override fun write(
                                bytes: ByteArray,
                                off: Int,
                                len: Int,
                            ) {
                                target.write(bytes, off, len)
                                running.cancel()
                            }
                        }
                    }
                }
            assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
            assertEquals(32 * 1024, target.size())
        }
}
