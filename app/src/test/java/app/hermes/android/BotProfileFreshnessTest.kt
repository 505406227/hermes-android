package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BotProfileFreshnessTest {
    private class Source {
        var names = listOf("one", "two")
        var directoryReads = 0
        var offline = false
        var now = 0L
        var model = "alpha"
        var provider = "test"
        var mode = "manual"
        var approvalError: ApiException? = null
        var profileError: ApiException? = null
        var start: CompletableDeferred<Unit>? = null
        var resume: CompletableDeferred<Unit>? = null
        val calls = mutableListOf<Pair<String, String>>()

        fun store(dispatcher: CoroutineDispatcher) =
            BotProfileStore(
                client =
                    BotProfileClient { profile, operation, params ->
                        calls += profile to operation
                        when (operation) {
                            "profiles.list" -> {
                                profileError?.let { throw it }
                                JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", profile)))
                            }
                            "profiles.describe" -> {
                                start?.complete(Unit)
                                resume?.await()
                                JSONObject()
                                    .put("name", profile)
                                    .put("description", profile)
                                    .put("soul", "")
                                    .put("model", JSONObject().put("default", model).put("provider", provider))
                            }
                            "config.get" -> {
                                start?.complete(Unit)
                                resume?.await()
                                approvalError?.let { throw it }
                                JSONObject().put("value", mode)
                            }
                            "config.set" -> {
                                mode = params.getString("value")
                                JSONObject()
                            }
                            "profiles.configure" -> {
                                model = params.getString("model")
                                provider = params.getString("provider")
                                JSONObject().put("ok", true).put("applied", JSONObject().put("model", true))
                            }
                            else -> error(operation)
                        }
                    },
                loadDirectory = {
                    directoryReads++
                    if (offline) throw ApiException("offline")
                    NativeProfileDirectory(names.first(), names)
                },
                dispatcher = dispatcher,
                elapsedMillis = { now },
            )
    }

    @Test
    fun detailsReadOnlyTheSelectedBotJoinInflightAndRefreshAfterExpiry() =
        runTest {
            val source = Source()
            val store = source.store(StandardTestDispatcher(testScheduler))
            try {
                source.start = CompletableDeferred()
                source.resume = CompletableDeferred()
                val first = async { store.refreshProfileIfStale("one") }
                source.start!!.await()
                val second = async { store.refreshProfileIfStale("one") }
                source.resume!!.complete(Unit)
                first.await()
                second.await()
                store.refreshProfileIfStale("one")
                assertEquals(listOf("one" to "profiles.list", "one" to "profiles.describe"), source.calls)
                store.refreshProfileIfStale("two")
                assertEquals(1, source.directoryReads)
                assertEquals("two", store.details["two"]?.description)
                store.refreshIfStale()
                assertEquals(1, source.directoryReads)
                assertEquals(4, source.calls.size)
                source.now = 30_001
                store.refreshProfileIfStale("one")
                assertEquals(2, source.directoryReads)
                assertEquals(2, source.calls.count { it == ("one" to "profiles.describe") })
            } finally {
                store.close()
            }
        }

    @Test
    fun offlinePreflightPreservesTheModelDraftAndChangedProviderRequiresReview() =
        runTest {
            val source = Source()
            val store = source.store(StandardTestDispatcher(testScheduler))
            val field = BotProfileField.Model
            try {
                val before = store.reload("one")
                val grant = store.profileGrant("one")
                val draft = BotFieldDraft("beta", "test", before.fieldSignature(field))
                store.stageDraft("one", field, grant, draft)
                var writing = false
                source.offline = true
                val failed = runCatching { store.save("one", before, field, "beta", "test", false, grant) { writing = true } }
                assertTrue(failed.exceptionOrNull() is ApiException)
                assertFalse(writing)
                assertFalse(store.directoryVerified)
                assertEquals(grant, store.avatarGrant("one"))
                assertEquals(draft, store.draft("one", field, grant))
                assertEquals(before, store.details["one"])
                source.offline = false
                source.provider = "other"
                val conflict = runCatching { store.save("one", before, field, "beta", "test", false, grant) { writing = true } }
                assertTrue(conflict.exceptionOrNull() is BotProfileProblem)
                assertFalse(writing)
                val current = store.details.getValue("one")
                assertNotEquals(draft.baseline, current.fieldSignature(field))
                assertEquals(before.fieldSignature(BotProfileField.Soul), current.fieldSignature(BotProfileField.Soul))
                assertEquals(draft, store.draft("one", field, grant))
                store.save("one", current, field, "beta", "test", false, grant) { writing = true }
                assertTrue(writing)
                assertEquals(1, source.calls.count { it.second == "profiles.configure" })
                assertEquals("beta", store.details.getValue("one").model)
            } finally {
                store.close()
            }
        }

    @Test
    fun cachedApprovalIsOnlyForDisplayAndFailedWritesAreNeverAssumedSuccessful() =
        runTest {
            val source = Source()
            val store = source.store(StandardTestDispatcher(testScheduler))
            try {
                store.refreshDirectory()
                repeat(3) { assertEquals(BotApprovalMode.Manual, store.readApprovalIfStale("one")) }
                assertEquals(1, source.calls.size)
                source.mode = "smart"
                assertEquals(BotApprovalMode.Smart, store.approvalMode("one"))
                assertEquals(BotApprovalMode.Smart, store.cachedApproval("one"))
                source.approvalError = ApiException("temporary", 503)
                assertTrue(runCatching { store.readApprovalIfStale("one", true) }.isFailure)
                assertEquals(BotApprovalMode.Smart, store.cachedApproval("one"))
                assertTrue(runCatching { store.approvalMode("one", BotApprovalMode.Manual) }.isFailure)
                assertNull(store.cachedApproval("one"))
                source.approvalError = null
                assertEquals(BotApprovalMode.Manual, store.readApprovalIfStale("one"))
                store.approvalMode("one", BotApprovalMode.Smart)
                val afterWrite = source.calls.size
                assertEquals(BotApprovalMode.Smart, store.readApprovalIfStale("one"))
                assertEquals(afterWrite, source.calls.size)
                source.approvalError = ApiException("denied", 403)
                source.now = 31_000L
                assertTrue(runCatching { store.readApprovalIfStale("one") }.isFailure)
                assertNull(store.cachedApproval("one"))
            } finally {
                store.close()
            }
        }

    @Test
    fun aSingleBotDenialRetiresItsTemplateBindingButANetworkFailureDoesNot() =
        runTest {
            val source = Source()
            val store = source.store(StandardTestDispatcher(testScheduler))
            val templates = TaskTemplateStore(SectionGhFakeSharedPreferences())
            store.onProfileDenied = templates::retireProfile
            val first = TaskTemplate("a", "第一", "私人任务", "one", null)
            val second = first.copy(id = "b", profile = "two")
            try {
                assertTrue(templates.save(first))
                assertTrue(templates.save(second))
                source.profileError = ApiException("unavailable", 503)
                assertTrue(runCatching { store.reload("one") }.isFailure)
                assertTrue(templates.current(first))
                source.profileError = ApiException("denied", 403)
                assertTrue(runCatching { store.reload("one") }.isFailure)
                assertFalse(templates.current(first))
                source.profileError = null
                store.reload("one")
                assertTrue(templates.entries.single { it.id == first.id }.ownerRetired)
                assertTrue(templates.current(second))
            } finally {
                store.close()
            }
        }

    @Test
    fun restoredNameDoesNotInheritTheOldDraftOrLateApproval() =
        runTest {
            val source = Source()
            val store = source.store(StandardTestDispatcher(testScheduler))
            try {
                val before = store.reload("one")
                val field = BotProfileField.Model
                val grant = store.profileGrant("one")
                val draft = BotFieldDraft("private", "example", before.fieldSignature(field))
                store.stageDraft("one", field, grant, draft)
                source.start = CompletableDeferred()
                source.resume = CompletableDeferred()
                val stale = async { runCatching { store.readApprovalIfStale("one") } }
                source.start!!.await()
                source.names = listOf("two")
                store.refreshDirectory()
                assertNull(store.details["one"])
                source.names = listOf("one", "two")
                store.refreshDirectory()
                source.resume!!.complete(Unit)
                assertTrue(stale.await().isFailure)
                assertNull(store.cachedApproval("one"))
                assertNotEquals(grant, store.profileGrant("one"))
                store.stageDraft("one", field, grant, draft)
                assertNull(store.draft("one", field, store.profileGrant("one")))
                assertTrue(runCatching { store.save("one", before, field, "beta", "test", false, grant) }.isFailure)
                assertFalse(source.calls.any { it.second == "profiles.configure" })
            } finally {
                store.close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun adoptedLiveDirectoryVerifiesChatWithoutFakingThirtySecondFreshness() =
        runTest {
            val source = Source()
            val dispatcher = StandardTestDispatcher(testScheduler)
            val httpClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val body =
                            when (request.url.encodedPath) {
                                "/api/profiles" -> """{"profiles":[{"name":"one"},{"name":"two"}]}"""
                                "/api/profiles/active" -> """{"active":"one","current":"one"}"""
                                else -> "{}"
                            }
                        Response
                            .Builder()
                            .request(request)
                            .code(200)
                            .protocol(Protocol.HTTP_1_1)
                            .message("synthetic")
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            val gateway = NativeGateway(phoneOrigin, httpClient) { "device-user" }
            val store =
                BotProfileStore(
                    gateway = gateway,
                    client =
                        BotProfileClient { profile, operation, _ ->
                            source.calls += profile to operation
                            when (operation) {
                                "profiles.list" -> JSONObject().put("profiles", JSONArray().put(JSONObject().put("name", profile)))
                                "profiles.describe" ->
                                    JSONObject()
                                        .put("name", profile)
                                        .put("description", profile)
                                        .put("soul", "")
                                        .put("model", JSONObject().put("default", source.model).put("provider", source.provider))
                                else -> error(operation)
                            }
                        },
                    loadDirectory = {
                        source.directoryReads++
                        NativeProfileDirectory(source.names.first(), source.names)
                    },
                    dispatcher = dispatcher,
                    elapsedMillis = { source.now },
                )
            Dispatchers.setMain(dispatcher)
            try {
                // Without a live gateway fetch, adoption must fail closed.
                assertFalse(store.adoptVerifiedDirectory(gateway, gateway.authenticationGeneration))
                assertFalse(store.directoryVerified)
                assertFalse(store.canStartChat("one"))

                // After a real gateway directory fetch (as enterPhone performs), adoption verifies chat immediately,
                // yet keeps directoryReadAt unset so freshness-gated refreshes do not assume a 30s grace window.
                withContext(Dispatchers.IO) { gateway.profileDirectory() }
                assertTrue(store.adoptVerifiedDirectory(gateway, gateway.authenticationGeneration))
                assertTrue(store.directoryVerified)
                assertTrue(store.canStartChat("one"))
                assertNotNull(store.avatarGrant("one"))
                val grant = store.profileGrant("one")
                assertTrue(store.hasModelPreferenceReceipt("one", grant))
                assertEquals(0, source.directoryReads)

                // Even at now = 0L, refreshProfileIfStale must still read the live directory rather than skipping for 30s.
                store.refreshProfileIfStale("one")
                assertEquals(1, source.directoryReads)
                // Once that refresh completes, directoryReadAt is genuinely fresh within 30s and expires after 30s.
                store.refreshProfileIfStale("two")
                assertEquals(1, source.directoryReads)
                source.now = 30_001L
                store.refreshProfileIfStale("one")
                assertEquals(2, source.directoryReads)

                // Invalidating gateway authentication immediately revokes chat and rejects re-adoption.
                val staleAuth = gateway.authenticationGeneration
                gateway.invalidateAuthentication()
                assertFalse(store.canStartChat("one"))
                assertFalse(store.adoptVerifiedDirectory(gateway, staleAuth))
            } finally {
                try {
                    store.close()
                    gateway.invalidateAuthentication()
                    httpClient.dispatcher.executorService.shutdown()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }
}
