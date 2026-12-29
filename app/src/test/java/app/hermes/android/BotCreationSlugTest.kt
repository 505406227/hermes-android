package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class BotCreationSlugTest {
    @Test
    fun chineseOnlyTitleProducesDeterministicValidFallbackSlugAndAvoidsCollisions() {
        val slug = suggestBotId("小雨")
        assertTrue("Expected valid bot-xxxxxx slug, got '$slug'", Regex("^bot-[0-9a-f]{6}$").matches(slug))
        assertTrue(nativeProfileName.matches(slug))
        assertEquals(slug, suggestBotId("小雨"))
        assertEquals(slug, suggestBotId("  小雨  "))

        val collisionFree = suggestBotId("小雨", existingIds = setOf(slug))
        assertEquals("$slug-2", collisionFree)
        assertTrue(nativeProfileName.matches(collisionFree))

        val dir = NativeProfileDirectory("default", listOf("default", slug))
        assertNull(BotCreation(source = "default", id = collisionFree, title = "小雨").problem(dir))
    }

    @Test
    fun asciiMixedBlankAndReservedTitlesBehaveCleanly() {
        assertEquals("my-bot", suggestBotId("My Bot"))
        assertEquals("dev", suggestBotId("小雨 Dev"))
        assertEquals("", suggestBotId("   "))

        val reservedFallback = suggestBotId("default")
        assertNotEquals("default", reservedFallback)
        assertTrue(Regex("^bot-[0-9a-f]{6}$").matches(reservedFallback))
        assertTrue(nativeProfileName.matches(reservedFallback))

        val dir = NativeProfileDirectory("default", listOf("default"))
        assertNull(BotCreation(source = "default", id = reservedFallback, title = "default").problem(dir))
    }

    @Test
    fun stoppingWaitPreservesPendingCreationAcrossSharedPreferencesAndNeverAutoResends() =
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val sharedPrefs = BotProfilePreferences(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "acct")
            val visibleProfiles = mutableListOf("default")
            val store =
                BotProfileStore(
                    client =
                        BotProfileClient { _, operation, _ ->
                            when (operation) {
                                "profiles.list" ->
                                    JSONObject().put("profiles", JSONArray(visibleProfiles.map { JSONObject().put("name", it) }))
                                else -> JSONObject()
                            }
                        },
                    loadDirectory = { NativeProfileDirectory("default", visibleProfiles.toList()) },
                    dispatcher = dispatcher,
                )
            val slug = suggestBotId("小雨")
            val spec = BotCreation(source = "default", id = slug, title = "小雨")
            val submitCount = AtomicInteger(0)
            val submitStarted = CompletableDeferred<Unit>()
            val submitBlock = CompletableDeferred<BotCreationReceipt>()
            val homeProvisioner =
                BotProvisioner(store, sharedPrefs) {
                    submitCount.incrementAndGet()
                    submitStarted.complete(Unit)
                    submitBlock.await()
                }

            val waitJob =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    homeProvisioner.create(spec)
                }
            submitStarted.await()
            assertTrue(sharedPrefs.hasUnconfirmedCreation(slug))

            // Stopping wait cancels the caller coroutine; pending flag MUST remain persisted and never auto-resend.
            waitJob.cancel(CancellationException("user stopped wait"))
            advanceUntilIdle()
            assertTrue(sharedPrefs.hasUnconfirmedCreation(slug))
            assertEquals(1, submitCount.get())

            // Reopening from Bot Management with the same BotProfilePreferences blocks duplicate creation.
            val managementProvisioner =
                BotProvisioner(store, sharedPrefs) {
                    submitCount.incrementAndGet()
                    BotCreationReceipt(warningCount = 0)
                }
            val blocked = runCatching { managementProvisioner.create(spec) }.exceptionOrNull()
            assertTrue(blocked is BotProfileProblem)
            assertEquals(1, submitCount.get())

            // Clearing pending creation is refused once the bot appears in the live directory.
            visibleProfiles.add(slug)
            val refusedClear = runCatching { managementProvisioner.clearUnresolvedAfterReview(slug) }.exceptionOrNull()
            assertTrue(refusedClear is BotProfileProblem)
            assertTrue(sharedPrefs.hasUnconfirmedCreation(slug))

            // Only after verifying absence from the live directory can the pending record be cleared.
            visibleProfiles.remove(slug)
            managementProvisioner.clearUnresolvedAfterReview(slug)
            assertFalse(sharedPrefs.hasUnconfirmedCreation(slug))
        }

    @Test
    fun preSendBackoffOrGuardAbortClearsPendingCreationWhilePostSendDisconnectKeepsIt() =
        runTest {
            assertTrue(isPreSendBotCreationAbort(ServiceReadDeferred(ServiceIssue.SERVER, retryAtMs = 5_000L)))
            assertTrue(isPreSendBotCreationAbort(IllegalArgumentException("bad spec")))
            assertTrue(isPreSendBotCreationAbort(IllegalStateException("guard changed")))
            assertTrue(isPreSendBotCreationAbort(ApiException("rejected", 400, maybeAccepted = false)))
            assertFalse(isPreSendBotCreationAbort(ApiException("lost", 503, maybeAccepted = true)))

            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val sharedPrefs = BotProfilePreferences(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "acct")
            val store =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> JSONObject().put("profiles", JSONArray()) },
                    loadDirectory = { NativeProfileDirectory("default", listOf("default")) },
                    dispatcher = dispatcher,
                )
            val slug = suggestBotId("小雨")
            val spec = BotCreation(source = "default", id = slug, title = "小雨")

            // Pre-send deferral clears the pending flag (nothing was sent on the wire).
            val deferredProvisioner =
                BotProvisioner(store, sharedPrefs) {
                    throw ServiceReadDeferred(ServiceIssue.SERVER, retryAtMs = 1_000L)
                }
            assertTrue(runCatching { deferredProvisioner.create(spec) }.exceptionOrNull() is ServiceReadDeferred)
            assertFalse(sharedPrefs.hasUnconfirmedCreation(slug))

            // Pre-send guard abort (IllegalStateException unwrapped from NativeWriteGuardAbortedException) also clears pending flag.
            val guardProvisioner =
                BotProvisioner(store, sharedPrefs) {
                    throw IllegalStateException("account changed")
                }
            assertTrue(runCatching { guardProvisioner.create(spec) }.exceptionOrNull() is IllegalStateException)
            assertFalse(sharedPrefs.hasUnconfirmedCreation(slug))

            // Post-send disconnect (maybeAccepted = true) keeps the pending flag intact.
            val disconnectProvisioner =
                BotProvisioner(store, sharedPrefs) {
                    throw ApiException("no receipt", maybeAccepted = true)
                }
            val result = disconnectProvisioner.create(spec)
            assertFalse(result.confirmed)
            assertTrue(sharedPrefs.hasUnconfirmedCreation(slug))
        }
}
