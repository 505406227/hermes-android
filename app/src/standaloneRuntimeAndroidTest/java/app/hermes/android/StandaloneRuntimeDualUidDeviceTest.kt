package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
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
            assertNotEquals("serviceUid must differ from caller UID", Process.myUid(), ping.serviceUid)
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
    fun test02_invalidExpiredAndWrongScopeGrantsThrowSecurityException() {
        val client = connectClient()
        try {
            // Use generation 1 so this test passes whether AMS recycled or destroyed test01's service instance.
            val valid = makeGrant("grant-valid-2", generation = 1L)
            client.ping(valid, userId, deviceId, botScope)

            val expired =
                makeGrant(
                    grantId = "grant-expired",
                    expiresAtEpochMs = System.currentTimeMillis() - 1_000L,
                    generation = 1L,
                )
            assertSecurityDenied("grant_expired") { client.issueTicket(expired, userId, deviceId, botScope) }

            val wrongUser = makeGrant("grant-wrong-user", user = "other-user", generation = 1L)
            assertSecurityDenied("user_scope_mismatch") { client.issueTicket(wrongUser, userId, deviceId, botScope) }

            val wrongDevice = makeGrant("grant-wrong-device", device = "other-device", generation = 1L)
            assertSecurityDenied("device_scope_mismatch") {
                client.issueTicket(wrongDevice, userId, deviceId, botScope)
            }

            val wrongBot = makeGrant("grant-wrong-bot", bot = "other-bot", generation = 1L)
            assertSecurityDenied("bot_scope_mismatch") { client.issueTicket(wrongBot, userId, deviceId, botScope) }

            val pingOnly = makeGrant("grant-ping-only", ops = listOf(RuntimeOperation.PING), generation = 1L)
            assertSecurityDenied("operation_not_allowed") { client.issueTicket(pingOnly, userId, deviceId, botScope) }
        } finally {
            client.close()
        }
    }

    @Test
    fun test03_stopDropsTicketsAndRefusesSubsequentTicketsWithoutAutoResume() {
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
        assertTrue(context.bindService(intent, probeConnection, Context.BIND_AUTO_CREATE))
        assertTrue(probeConnected.await(5_000L, TimeUnit.MILLISECONDS))
        val probeBinder = requireNotNull(probeBinderRef.get())

        val client = connectClient()
        try {
            val grant = makeGrant("grant-stop-test", generation = 1L)
            val issued = client.issueTicket(grant, userId, deviceId, botScope)
            assertEquals("grant-stop-test", issued.grantId)

            val stop = client.stop(grant, userId, deviceId, botScope)
            assertTrue(stop.stopped)
            assertEquals(1, stop.droppedTickets)
            assertEquals(RuntimeConnectionState.STOPPED, client.state())
            assertEquals(0, client.activeLeaseCount())

            try {
                client.issueTicket(grant, userId, deviceId, botScope)
                fail("Stopped client must fail closed without auto-resuming")
            } catch (_: IllegalStateException) {
                // Expected client-side refusal after stop.
            }

            val postStopPing =
                RuntimePingResponse.fromJsonString(
                    rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_PING, grant),
                )
            assertTrue(postStopPing.stopped)
            assertEquals(0, postStopPing.activeTicketCount)

            assertSecurityDenied("stopped") {
                RuntimeTicketResponse.fromJsonString(
                    rawTransact(probeBinder, StandaloneRuntimeProtocol.TX_ISSUE_TICKET, grant),
                )
            }
        } finally {
            client.close()
            try {
                context.unbindService(probeConnection)
            } catch (_: IllegalArgumentException) {
                // Already unbound.
            }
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
