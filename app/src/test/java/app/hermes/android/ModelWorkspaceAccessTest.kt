package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** The production controller, roster, account partition and request checks run together.
 * HTTP fixtures intercept before DNS. The preferences proxy never touches Android storage. */
class ModelWorkspaceAccessTest {
    private class Fixture(
        val context: OfflineComposerFixture = OfflineComposerFixture(),
        identity: String = "alice",
        host: String = "localhost",
    ) : AutoCloseable {
        private val credentials = NativeCredentials("local", "test", 4_000_000_000L, identity)
        val origin = "https://$host/".toHttpUrl()
        val key = AccountStorageScope.forAccount(origin, credentials.account).key
        val calls = CopyOnWriteArrayList<String>()

        @Volatile var code = 200
        private val transport =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    calls.add(chain.request().method + " " + chain.request().url.encodedPath)
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("Synthetic")
                        .body("""{"provider":"one","model":"only"}""".toResponseBody())
                        .build()
                }.build()
        private val auth =
            HermesNativeAuth(
                origin,
                transport,
                object : NativeCredentialStore {
                    override fun read() = credentials

                    override fun write(credentials: NativeCredentials?) = error("Unexpected credential write")
                },
            )
        val api = Api(origin, transport, auth)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        var generation = 7
        var logged = true
        var roster = listOf("work", "other")
        var failure: Exception? = null
        var rosterReads = 0
        var signedOut = 0
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile RPC") },
                loadDirectory = {
                    rosterReads++
                    failure?.let { throw it }
                    NativeProfileDirectory(roster.first(), roster)
                },
                dispatcher = Dispatchers.Unconfined,
            )

        fun controller(storage: String = key) =
            SprintWorkspaceController(
                context,
                api,
                storage,
                scope,
                { generation },
                { logged },
                isProfileAllowed = {
                    canDisplayBotProfile(it, profiles.directory, profiles.directoryVerified, profiles.directoryDenied)
                },
                modelProfiles = profiles,
            )

        val sprint = controller()
        val prefs = sprint.modelDefaults("work")

        fun access(owner: SprintWorkspaceController = sprint) =
            owner.modelAccess("work", generation, profiles, profiles.avatarGrant("work")) { signedOut++ }

        fun models(owner: ModelWorkspaceAccess) = ModelAdvancedClient(origin, transport, owner) { "work" }

        fun page(owner: ModelWorkspaceAccess) = AdvancedModelWorkspace(models(owner), prefs, "work", scope)

        suspend fun verify() {
            failure = null
            profiles.refreshDirectory()
        }

        suspend fun fail(error: Exception = IOException("offline")) {
            failure = error
            assertTrue(runCatching { profiles.refreshDirectory() }.isFailure)
        }

        suspend fun blockedReadPaths(owner: ModelWorkspaceAccess) {
            val provider = ProviderManagementClient(origin, transport, owner) { "work" }
            val local = LocalModelsClient(origin, transport, "work", owner)
            assertTrue(runCatching { provider.listProviderEnvStatus() }.isFailure)
            assertTrue(runCatching { local.fetchCatalog() }.isFailure)
            assertTrue(runCatching { models(owner).getModelInfo() }.isFailure)
            assertTrue(runCatching { models(owner).setAuxiliaryModel("review", "one", "m") }.isFailure)
            assertTrue(calls.isEmpty())
        }

        override fun close() {
            profiles.close()
            api.deactivate()
        }
    }

    @Test
    fun outageKeepsTheLocalEditorRejectsAllRemotePathsAndDoesNotReplayOnRecovery() =
        runBlocking {
            Fixture().use { f ->
                f.verify()
                f.prefs.rememberBoth("one", "m", "low", "normal")
                f.sprint.modelDefaults("other").rememberBoth("one", "m", "medium", "normal")
                val owner = f.access()
                val page = f.page(owner)
                page.load(ModelAdvancedTab.PREFERENCES)
                assertEquals("m", page.remembered.single().model)
                page.open { }
                f.fail()
                assertEquals(ModelPermission.Cached, owner.permission)
                assertEquals(ModelPermission.Cached, f.access().permission)
                assertEquals(0, (runCatching { owner.verify() }.exceptionOrNull() as ApiException).httpCode)
                owner.verifyLocal()
                f.blockedReadPaths(owner)
                var writes = 0
                page.submit {
                    writes++
                    "unexpected"
                }
                assertNotNull(page.editor)
                assertFalse(page.revoked)
                assertEquals("m", page.remembered.single().model)
                page.submit(local = true) {
                    f.prefs.rememberBoth("one", "m", "high", "fast")
                    "saved locally"
                }
                assertNull(page.editor)
                assertEquals("high", f.prefs.get("one", "m")?.reasoningEffort)
                assertEquals(
                    "medium",
                    f.sprint
                        .modelDefaults("other")
                        .get("one", "m")
                        ?.reasoningEffort,
                )
                page.load(ModelAdvancedTab.PREFERENCES)
                assertEquals("fast", page.remembered.single().fastMode)
                f.failure = null
                owner.recheck()
                assertEquals(ModelPermission.Current, owner.permission)
                assertEquals(3, f.rosterReads)
                assertEquals(0, writes)
                assertTrue(f.calls.isEmpty())
                assertEquals("only", f.models(owner).getModelInfo().model)
                assertEquals(listOf("GET /api/model/info"), f.calls)
            }
        }

    @Test
    fun unknownRosterNeverReadsPreferencesAndAnEarlierOwnerCannotAcquireANewGrant() =
        runBlocking {
            Fixture().use { f ->
                f.prefs.rememberBoth("one", "hidden", "low", "normal")
                f.fail()
                val unknown = f.access()
                assertEquals(ModelPermission.Pending, unknown.permission)
                val page = f.page(unknown)
                page.load(ModelAdvancedTab.PREFERENCES)
                assertFalse(page.revoked)
                assertTrue(page.remembered.isEmpty())
                f.blockedReadPaths(unknown)
                f.failure = null
                unknown.recheck()
                assertEquals(ModelPermission.Revoked, unknown.permission)
                val current = f.access()
                current.verifyLocal()
                val restored = f.page(current)
                restored.load(ModelAdvancedTab.PREFERENCES)
                assertEquals("hidden", restored.remembered.single().model)
                assertTrue(f.calls.isEmpty())
            }
        }

    @Test
    fun actualHttpDenialRetiresThePageAndUnauthorizedOnlyReportsItsOwnLogin() =
        runBlocking {
            for (code in listOf(403, 401)) {
                Fixture().use { f ->
                    f.verify()
                    val access = f.access()
                    f.code = code
                    val error = runCatching { f.models(access).getModelInfo() }.exceptionOrNull() as ApiException
                    assertEquals(code, error.httpCode)
                    assertEquals(ModelPermission.Revoked, access.permission)
                    assertEquals(if (code == 401) 1 else 0, f.signedOut)
                    f.verify()
                    assertTrue(runCatching { access.verifyLocal() }.isFailure)
                    assertTrue(runCatching { f.models(access).getModelInfo() }.isFailure)
                    assertEquals(1, f.calls.size)
                }
            }
        }

    @Test
    fun removalReadditionAndExplicitDirectoryDenialNeverRetargetAnOpenEditor() =
        runBlocking {
            Fixture().use { f ->
                f.verify()
                val owner = f.access()
                f.prefs.rememberBoth("one", "m", "low", "normal")
                val page = f.page(owner)
                page.load(ModelAdvancedTab.PREFERENCES)
                page.open { }
                f.roster = listOf("other")
                f.verify()
                f.roster = listOf("work", "other")
                f.verify()
                assertEquals(ModelPermission.Revoked, owner.permission)
                page.submit(local = true) {
                    f.prefs.clearModel("one", "m")
                    "forbidden"
                }
                assertTrue(page.revoked)
                assertNull(page.editor)
                assertTrue(page.remembered.isEmpty())
                assertEquals("low", f.prefs.get("one", "m")?.reasoningEffort)
                val current = f.access()
                current.verifyLocal()
                f.fail(ApiException("denied", 403))
                assertEquals(ModelPermission.Revoked, current.permission)
                assertTrue(runCatching { current.recheck() }.isFailure)
                assertEquals(4, f.rosterReads)
                assertTrue(f.calls.isEmpty())
            }
        }

    @Test
    fun loginStorageHostProfileEpochAndDisposalIndependentlyFenceLocalAccess() =
        runBlocking {
            Fixture().use { f ->
                f.verify()
                f.prefs.rememberBoth("one", "m", "high", "normal")
                Fixture(f.context, identity = "bob").use { other ->
                    other.verify()
                    other.access().verifyLocal()
                    assertEquals(ModelPermission.Revoked, other.access(f.sprint).permission)
                    assertTrue(other.prefs.listAll().isEmpty())
                    assertEquals(ModelPermission.Revoked, other.access(other.controller(f.key)).permission)
                }
                Fixture(f.context, host = "127.0.0.1").use { other ->
                    other.verify()
                    assertTrue(other.prefs.listAll().isEmpty())
                    assertEquals(ModelPermission.Revoked, other.access(other.controller(f.key)).permission)
                }
                var owner = f.access()
                owner.retire()
                assertEquals(ModelPermission.Revoked, owner.permission)
                owner = f.access()
                f.sprint.clearPrivateAuthorityCachesForProfile("work")
                assertEquals(ModelPermission.Revoked, owner.permission)
                owner = f.access()
                f.generation++
                assertEquals(ModelPermission.Revoked, owner.permission)
                owner = f.access()
                f.api.nativeGateway.invalidateAuthentication()
                assertEquals(ModelPermission.Revoked, owner.permission)
                owner = f.access()
                f.api.services.restrictProfiles(setOf("other"))
                assertEquals(ModelPermission.Revoked, owner.permission)
                f.api.services.restrictProfiles(setOf("work"))
                owner = f.access()
                f.sprint.modelCatalogIssues["work"] = ControlIssue.Denied
                assertEquals(ModelPermission.Revoked, owner.permission)
                f.sprint.modelCatalogIssues.clear()
                owner = f.access()
                f.logged = false
                assertEquals(ModelPermission.Revoked, owner.permission)
                assertTrue(f.calls.isEmpty())
            }
        }

    @Test
    fun catalogKeepsAReadOnlySnapshotOnlyForTheSameEligibleOwner() =
        runBlocking {
            Fixture().use { f ->
                f.verify()
                val access = f.access()
                val original = ModelCatalogSnapshot(emptyList(), currentProvider = "one", currentModel = "a")
                val receipt = AdmittedModelCatalog(original) { access.permission.local }
                f.fail()
                assertEquals(original, receipt.visible(ControlIssue.Offline))
                assertEquals(original, receipt.visible(ControlIssue.Unknown))
                assertNull(receipt.visible(ControlIssue.Denied))
                assertFalse(f.sprint.canChangeModel("work", f.generation))
                f.roster = listOf("other")
                f.verify()
                f.roster = listOf("work", "other")
                f.verify()
                assertNull(receipt.visible(null))
                assertTrue(f.calls.isEmpty())
            }
        }

    @Test
    fun appRestrictionAndOfflineOnlyBlockTheRemoteInstanceAndNeverTriggerARequest() {
        val route = MutableStateFlow(NetworkEnvironment(kind = RouteKind.NONE))
        val remote = ModelWorkspaceAccess(ServiceAvailability(routes = route), "work", "synthetic", { true }, {})
        val loopback = ModelWorkspaceAccess(ServiceAvailability(local = true, routes = route), "work", "synthetic", { true }, {})
        remote.verifyLocal()
        loopback.verify()
        assertEquals(ServiceIssue.OFFLINE, (runCatching { remote.verify() }.exceptionOrNull() as ServiceReadDeferred).issue)
        route.value = NetworkEnvironment(RouteKind.WIFI, blocked = true)
        loopback.verify()
        assertEquals(ServiceIssue.APP_RESTRICTED, (runCatching { remote.verify() }.exceptionOrNull() as ServiceReadDeferred).issue)
        route.value = NetworkEnvironment(RouteKind.WIFI)
        remote.verify()
    }
}
