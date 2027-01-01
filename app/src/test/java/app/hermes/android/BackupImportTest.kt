package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

class BackupImportTest {
    private val receipt = SpawnedActionReceipt(true, 71, "import", "current")

    private fun destination(allowed: () -> Boolean = { true }) = BackupImportTarget("https://test.invalid:444", "rose", "changed", allowed)

    @Test fun cancellationOrRecreationCannotDonateAResultToTheNextPicker() =
        runTest {
            val first = destination()
            val cancelled = requireNotNull(first.begin())
            assertNull(first.begin())
            first.finish(cancelled)
            val next = requireNotNull(first.begin())
            first.finish(cancelled)
            assertSame(next, first.selection)
            first.close()
            val reopened = destination()
            val current = requireNotNull(reopened.begin())
            for ((target, ticket) in listOf(first to next, reopened to next, reopened to cancelled)) {
                val failure = runCatching { target.restore(ticket, { error("must not read") }) { _, _, _ -> error("must not upload") } }
                assertTrue(failure.exceptionOrNull() is ApiException)
            }
            assertSame(current, reopened.selection)
            assertNull(first.begin())
        }

    @Test fun oneSelectionAllowsOneReadAndOneSubmissionEvenWithReentrantResults() =
        runTest {
            val target = destination()
            val ticket = requireNotNull(target.begin())
            var reads = 0
            var uploads = 0

            suspend fun attempt() =
                target.restore(
                    ticket,
                    read = {
                        reads++
                        "backup.zip" to byteArrayOf(80, 75, 3, 4)
                    },
                    upload = { _, _, guard ->
                        guard.verify()
                        uploads++
                        receipt
                    },
                )
            val result =
                target.restore(
                    ticket,
                    read = {
                        assertTrue(runCatching { attempt() }.exceptionOrNull() is ApiException)
                        reads++
                        "backup.zip" to byteArrayOf(80, 75, 3, 4)
                    },
                    upload = { _, _, guard ->
                        assertNull(target.begin())
                        guard.verify()
                        uploads++
                        receipt
                    },
                )
            assertSame(receipt, result)
            assertTrue(runCatching { attempt() }.exceptionOrNull() is ApiException)
            assertEquals(1, reads)
            assertEquals(1, uploads)
        }

    @Test fun lossOfTheOriginalGrantStopsTheReadTheUploadOrTheFinalWrite() =
        runTest {
            for (step in 0..2) {
                var generation = 1
                val target = destination { generation == 1 }
                val ticket = requireNotNull(target.begin())
                val trace = mutableListOf<String>()
                if (step == 0) generation++
                val result =
                    runCatching {
                        target.restore(
                            ticket,
                            read = {
                                trace += "read"
                                if (step == 1) generation++
                                "backup.zip" to byteArrayOf(80, 75, 3, 4)
                            },
                            upload = { _, _, guard ->
                                trace += "prepare"
                                generation++
                                guard.verify()
                                trace += "sent"
                                receipt
                            },
                        )
                    }
                assertTrue(result.exceptionOrNull() is ApiException)
                assertEquals(listOf("read", "prepare").take(step), trace)
                target.finish(ticket)
                assertNull(target.selection)
            }
        }

    @Test fun aCancelledCallCannotUseItsGuardOrReleaseTheNextSelection() =
        runTest {
            val target = destination()
            val ticket = requireNotNull(target.begin())
            val captured = CompletableDeferred<NativeWriteGuard>()
            val job =
                async {
                    try {
                        target.restore(ticket, { "backup.zip" to byteArrayOf(80, 75, 3, 4) }) { _, _, guard ->
                            captured.complete(guard)
                            kotlinx.coroutines.awaitCancellation()
                        }
                    } finally {
                        target.finish(ticket)
                    }
                }
            val guard = captured.await()
            job.cancelAndJoin()
            assertNull(target.selection)
            val next = requireNotNull(target.begin())
            assertTrue(runCatching { guard.verify() }.exceptionOrNull() is CancellationException)
            assertSame(next, target.selection)
        }

    @Test fun anUnreadableOrOversizedZipNeverStartsUploadOrReturnsProviderDetails() =
        runTest {
            for (failure in listOf(OutOfMemoryError(), IllegalArgumentException("size"), SecurityException("content://private"))) {
                val target = destination()
                val ticket = requireNotNull(target.begin())
                val rejected =
                    runCatching {
                        target.restore(ticket, { throw failure }) { _, _, _ -> error("must not upload") }
                    }.exceptionOrNull()
                assertTrue(rejected is BackupImportReadFailure)
                assertEquals(failure !is SecurityException, (rejected as BackupImportReadFailure).sizeOrMemory)
                assertNull(rejected.message)
                assertNull(rejected.cause)
            }
        }

    @Test fun cancellationAndUnrelatedErrorsEscapeTheReadBoundary() =
        runTest {
            for (failure in listOf(CancellationException(), AssertionError())) {
                val target = destination()
                val ticket = requireNotNull(target.begin())
                val thrown =
                    runCatching {
                        target.restore(ticket, { throw failure }) { _, _, _ -> error("must not upload") }
                    }.exceptionOrNull()
                assertSame(failure, thrown)
            }
            val target = destination()
            val ticket = requireNotNull(target.begin())
            val unrelated = OutOfMemoryError()
            val thrown =
                runCatching {
                    target.restore(ticket, { "test.zip" to byteArrayOf(80, 75, 3, 4) }) { _, _, _ -> throw unrelated }
                }.exceptionOrNull()
            assertSame(unrelated, thrown)
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun sendingThreadChecksPageOnMainAndRejectsRevocationDuringThatCheck() =
        runBlocking {
            val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val sender = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            Dispatchers.setMain(main)
            try {
                withContext(main) {
                    val ui = Thread.currentThread()
                    val permissions = DeliveryRevocations()
                    var page = true
                    var revokeOnReturn = false
                    val target =
                        destination {
                            assertSame(ui, Thread.currentThread())
                            if (revokeOnReturn) permissions.revoke("rose")
                            page
                        }
                    val ticket = requireNotNull(target.begin(permissions.capture("rose", emptySet())))
                    val failure =
                        runCatching {
                            target.restore(ticket, { "backup.zip" to byteArrayOf(80, 75, 3, 4) }) { _, _, guard ->
                                withContext(sender) { guard.verify() }
                                page = false
                                val stale = withContext(sender) { runCatching { guard.verify() }.exceptionOrNull() }
                                assertTrue(stale is ApiException)
                                page = true
                                revokeOnReturn = true
                                withContext(sender) { guard.verify() }
                                error("must not submit after revocation")
                            }
                        }.exceptionOrNull()
                    assertTrue(revokeOnReturn)
                    assertTrue(failure is ApiException)
                }
            } finally {
                Dispatchers.resetMain()
                sender.close()
                main.close()
            }
        }

    @Test fun aSuccessfulExitMustBelongToTheConfirmedImport() {
        val status = BackgroundActionStatus("import", false, 0, 71, "current", emptyList())
        assertTrue(status.matchesImportReceipt(receipt))
        assertTrue(status.copy(actionId = null).matchesImportReceipt(receipt.copy(actionId = null)))
        assertTrue(status.copy(pid = null).matchesImportReceipt(receipt.copy(pid = null)))
        assertFalse(status.matchesImportReceipt(receipt.copy(ok = false)))
        assertFalse(status.copy(actionId = "old").matchesImportReceipt(receipt))
        assertFalse(status.copy(pid = 77).matchesImportReceipt(receipt))
        assertFalse(status.copy(name = "backup").matchesImportReceipt(receipt))
        assertFalse(status.copy(pid = null, actionId = null).matchesImportReceipt(receipt))
    }

    @Test fun localeProviderUpdatesInstanceAndExpiredWithoutReplacingTargetOrTicket() =
        runTest {
            var label = "This phone"
            var expired = "Destination changed"
            val target =
                BackupImportTarget(
                    instanceProvider = { label },
                    profile = "rose",
                    expiredProvider = { expired },
                    permitted = { true },
                )
            val ticket = requireNotNull(target.begin())
            assertEquals("This phone", target.instance)
            assertTrue(target.current)

            label = "この端末"
            expired = "宛先が変更されました"
            assertEquals("この端末", target.instance)
            assertTrue(target.current)
            assertSame(ticket, target.selection)

            // Reusing a claimed ticket reports the updated localized message while preserving identity.
            target.restore(ticket, { "backup.zip" to byteArrayOf(1) }) { _, _, _ -> receipt }
            val failure =
                runCatching {
                    target.restore(ticket, { error("must not read") }) { _, _, _ -> error("must not upload") }
                }.exceptionOrNull()
            assertTrue(failure is ApiException)
            assertEquals("宛先が変更されました", failure?.message)
        }
}
