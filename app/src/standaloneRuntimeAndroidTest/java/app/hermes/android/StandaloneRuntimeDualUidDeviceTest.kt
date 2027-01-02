package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Dual-UID slice-1 instrumentation test.
 *
 * Requires both `:app` and `:runtime` APKs built with `-PenableStandaloneRuntime=true` and signed
 * with the same key (debug builds fall back to `:runtime`'s own signing certificate digest).
 *
 * Note: verifying rejection of a third-party caller signed with a DIFFERENT key requires
 * installing a separate probe APK on the test host/emulator.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@RunWith(AndroidJUnit4::class)
class StandaloneRuntimeDualUidDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val runtimePackage =
        if (BuildConfig.DEBUG) {
            StandaloneRuntimeProtocol.DEBUG_RUNTIME_PACKAGE
        } else {
            StandaloneRuntimeProtocol.RUNTIME_PACKAGE
        }

    private val userId = "user-slice1"
    private val deviceId = "device-slice1"
    private val botScope = "bot-slice1"

    private fun makeGrant(
        grantId: String,
        user: String = userId,
        device: String = deviceId,
        bot: String = botScope,
        ops: Collection<RuntimeOperation> =
            listOf(
                RuntimeOperation.PING,
                RuntimeOperation.ISSUE_TICKET,
                RuntimeOperation.REVOKE_GRANT,
                RuntimeOperation.STOP,
            ),
        expiresAtEpochMs: Long = System.currentTimeMillis() + 60_000L,
        generation: Long = 0L,
        revoked: Boolean = false,
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = grantId,
            userId = user,
            deviceId = device,
            botScope = bot,
            allowedOps = ops,
            expiresAtEpochMs = expiresAtEpochMs,
            revocationGeneration = generation,
            revoked = revoked,
        )

    private fun connectClient(): StandaloneRuntimeClient {
        val client = StandaloneRuntimeClient(context, runtimePackage)
        assertTrue("bindService to $runtimePackage must succeed", client.connect())
        assertTrue("StandaloneRuntimeService must connect within timeout", client.awaitConnected(5_000L))
        return client
    }

    @Test
    fun test01_distinctUidPingAndScopedTicketIssuanceAndRevocation() {
        val client = connectClient()
        try {
            val adminGrant = makeGrant("grant-admin-1", generation = 0L)
            val ping = client.ping(adminGrant, userId, deviceId, botScope)
            val runtimeUid =
                context.packageManager
                    .getApplicationInfo(runtimePackage, PackageManager.ApplicationInfoFlags.of(0L))
                    .uid
            assertNotEquals("serviceUid must differ from caller UID", Process.myUid(), ping.serviceUid)
            assertEquals("serviceUid must match installed runtime package UID", runtimeUid, ping.serviceUid)
            assertEquals(Process.myUid(), ping.callingUid)
            assertEquals(false, ping.stopped)

            val ticketGrant = makeGrant("grant-ticket-1", generation = 0L)
            val ticket = client.issueTicket(ticketGrant, userId, deviceId, botScope)
            assertEquals(ping.serviceUid, ticket.serviceUid)
            assertEquals(Process.myUid(), ticket.callingUid)
            assertEquals("grant-ticket-1", ticket.grantId)
            assertEquals(1, client.activeLeaseCount())

            val revoke =
                client.revokeGrant(
                    grant = adminGrant,
                    expectedUserId = userId,
                    expectedDeviceId = deviceId,
                    expectedBotScope = botScope,
                    targetGrantId = "grant-ticket-1",
                    bumpGeneration = false,
                )
            assertEquals(1, revoke.droppedTickets)
            assertEquals(0, client.activeLeaseCount())

            try {
                client.issueTicket(ticketGrant, userId, deviceId, botScope)
                fail("Revoked grant must throw SecurityException")
            } catch (expected: SecurityException) {
                assertTrue(expected.message.orEmpty().contains("grant_revoked"))
            }

            val bumpGrant = makeGrant("grant-admin-gen1", generation = 1L)
            val bump =
                client.revokeGrant(
                    grant = adminGrant,
                    expectedUserId = userId,
                    expectedDeviceId = deviceId,
                    expectedBotScope = botScope,
                    targetGrantId = "",
                    bumpGeneration = true,
                )
            assertEquals(1L, bump.minGeneration)
            try {
                client.issueTicket(adminGrant, userId, deviceId, botScope)
                fail("Pre-bump generation grant must throw SecurityException")
            } catch (expected: SecurityException) {
                assertTrue(expected.message.orEmpty().contains("generation_revoked"))
            }
            val nextTicket = client.issueTicket(bumpGrant, userId, deviceId, botScope)
            assertEquals(1L, nextTicket.generation)
        } finally {
            client.close()
        }
    }

    @Test
    fun test02_revokedGrantAndGenerationPersistAcrossCloseAndRebind() {
        val adminGrant = makeGrant("grant-persist-admin", generation = 1L)
        val nextGeneration: Long
        val client = connectClient()
        try {
            val revoke =
                client.revokeGrant(
                    grant = adminGrant,
                    expectedUserId = userId,
                    expectedDeviceId = deviceId,
                    expectedBotScope = botScope,
                    targetGrantId = "grant-persist-target",
                    bumpGeneration = true,
                )
            nextGeneration = revoke.minGeneration
            assertTrue("generation must advance after bump", nextGeneration >= 1L)
        } finally {
            // Releases the sole binding so onUnbind/onDestroy runs before the fresh rebind below.
            client.close()
        }

        val rebound = connectClient()
        try {
            val revokedAtNewGen = makeGrant("grant-persist-target", generation = nextGeneration)
            assertSecurityDenied("grant_revoked") {
                rebound.issueTicket(revokedAtNewGen, userId, deviceId, botScope)
            }

            val staleGeneration = makeGrant("grant-persist-stale", generation = nextGeneration - 1L)
            assertSecurityDenied("generation_revoked") {
                rebound.issueTicket(staleGeneration, userId, deviceId, botScope)
            }

            val freshGrant = makeGrant("grant-persist-fresh", generation = nextGeneration)
            val ping = rebound.ping(freshGrant, userId, deviceId, botScope)
            assertEquals(nextGeneration, ping.minGeneration)
            assertEquals(false, ping.stopped)
            val ticket = rebound.issueTicket(freshGrant, userId, deviceId, botScope)
            assertEquals(nextGeneration, ticket.generation)
        } finally {
            rebound.close()
        }
    }

    @Test
    fun test03_invalidExpiredAndWrongScopeGrantsThrowSecurityException() {
        val client = connectClient()
        try {
            // Use generation 2 so this test passes both after test01+test02 and when run standalone.
            val valid = makeGrant("grant-valid-3", generation = 2L)
            client.ping(valid, userId, deviceId, botScope)

            val expired =
                makeGrant(
                    grantId = "grant-expired",
                    expiresAtEpochMs = System.currentTimeMillis() - 1_000L,
                    generation = 2L,
                )
            assertSecurityDenied("grant_expired") { client.issueTicket(expired, userId, deviceId, botScope) }

            val wrongUser = makeGrant("grant-wrong-user", user = "other-user", generation = 2L)
            assertSecurityDenied("user_scope_mismatch") { client.issueTicket(wrongUser, userId, deviceId, botScope) }

            val wrongDevice = makeGrant("grant-wrong-device", device = "other-device", generation = 2L)
            assertSecurityDenied("device_scope_mismatch") {
                client.issueTicket(wrongDevice, userId, deviceId, botScope)
            }

            val wrongBot = makeGrant("grant-wrong-bot", bot = "other-bot", generation = 2L)
            assertSecurityDenied("bot_scope_mismatch") { client.issueTicket(wrongBot, userId, deviceId, botScope) }

            val pingOnly = makeGrant("grant-ping-only", ops = listOf(RuntimeOperation.PING), generation = 2L)
            assertSecurityDenied("operation_not_allowed") { client.issueTicket(pingOnly, userId, deviceId, botScope) }
        } finally {
            client.close()
        }
    }

    @Test
    fun test04_stopDropsTicketsAndRefusesSubsequentTicketsWithoutAutoResume() {
        val probeBinderRef = AtomicReference<IBinder?>()
        val probeConnected = CountDownLatch(1)
        val probeConnection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName?,
                    service: IBinder?,
                ) {
                    probeBinderRef.set(service)
                    probeConnected.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    probeBinderRef.set(null)
                }
            }
        val intent =
            Intent().apply {
                component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
            }
        val seedGrant = makeGrant("grant-stop-seed", generation = 2L)
        val preStopGrant: RuntimeIpcGrant
        val postStopGeneration: Long
        val probeBound = context.bindService(intent, probeConnection, Context.BIND_AUTO_CREATE)
        try {
            assertTrue(probeBound)
            assertTrue(probeConnected.await(5_000L, TimeUnit.MILLISECONDS))
            val probeBinder = requireNotNull(probeBinderRef.get())

            val client = connectClient()
            try {
                // Anchor preStopGrant to the live minGeneration so this test passes both in suite and standalone.
                val liveGeneration = client.ping(seedGrant, userId, deviceId, botScope).minGeneration
                preStopGrant = makeGrant("grant-stop-test", generation = liveGeneration)
                val issued = client.issueTicket(preStopGrant, userId, deviceId, botScope)
                assertEquals("grant-stop-test", issued.grantId)

                val stop = client.stop(preStopGrant, userId, deviceId, botScope)
                assertTrue(stop.stopped)
                assertEquals(1, stop.droppedTickets)
                assertTrue("stop() must advance minGeneration", stop.minGeneration > preStopGrant.revocationGeneration)
                postStopGeneration = stop.minGeneration
                assertEquals(RuntimeConnectionState.STOPPED, client.state())
                assertEquals(0, client.activeLeaseCount())

                try {
                    client.issueTicket(preStopGrant, userId, deviceId, botScope)
                    fail("Stopped client must fail closed without auto-resuming")
                } catch (_: IllegalStateException) {
                    // Expected client-side refusal after stop.
                }

                assertSecurityDenied("generation_revoked") {
                    rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_PING, preStopGrant)
                }

                val postStopGrant = makeGrant("grant-post-stop", generation = postStopGeneration)
                val postStopPing =
                    RuntimePingResponse.fromJsonString(
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_PING, postStopGrant),
                    )
                assertTrue(postStopPing.stopped)
                assertEquals(0, postStopPing.activeTicketCount)

                assertSecurityDenied("stopped") {
                    RuntimeTicketResponse.fromJsonString(
                        rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_ISSUE_TICKET, postStopGrant),
                    )
                }
            } finally {
                client.close()
            }
        } finally {
            if (probeBound) {
                try {
                    context.unbindService(probeConnection)
                } catch (_: IllegalArgumentException) {
                    // Already unbound.
                }
            }
        }

        // Rebind starts a fresh session where pre-stop grants stay denied and higher generation succeeds.
        val rebound = connectClient()
        try {
            assertSecurityDenied("generation_revoked") {
                rebound.issueTicket(preStopGrant, userId, deviceId, botScope)
            }
            val freshGrant = makeGrant("grant-after-stop-rebind", generation = postStopGeneration)
            val ping = rebound.ping(freshGrant, userId, deviceId, botScope)
            assertEquals(false, ping.stopped)
            assertEquals(postStopGeneration, ping.minGeneration)
        } finally {
            rebound.close()
        }
    }

    private fun assertSecurityDenied(
        expectedReason: String,
        block: () -> Unit,
    ) {
        try {
            block()
            fail("Expected SecurityException containing '$expectedReason'")
        } catch (expected: SecurityException) {
            assertTrue(
                "Expected '$expectedReason' in '${expected.message}'",
                expected.message.orEmpty().contains(expectedReason),
            )
        }
    }

    private fun rawTransact(
        binder: IBinder,
        code: Int,
        grant: RuntimeIpcGrant,
    ): String {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(StandaloneRuntimeProtocol.DESCRIPTOR)
            data.writeString(grant.toJsonString())
            data.writeString(userId)
            data.writeString(deviceId)
            data.writeString(botScope)
            assertTrue(binder.transact(code, data, reply, 0))
            reply.readException()
            requireNotNull(reply.readString())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
