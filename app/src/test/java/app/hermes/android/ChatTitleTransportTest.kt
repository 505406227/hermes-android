package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Real HTTPS to an isolated loopback server, through both native authentication and the final write guard. */
class ChatTitleTransportTest {
    private class Fixture(
        loopback: Boolean = false,
    ) : AutoCloseable {
        val events = CopyOnWriteArrayList<String>()
        val routes = MutableStateFlow(NetworkEnvironment(kind = RouteKind.WIFI, epoch = 1L))
        val services = ServiceAvailability(loopback = loopback, routes = routes)

        @Volatile
        var onRequest: (String) -> Unit = {}

        @Volatile
        var onNetwork: (String) -> Unit = {}

        private val loopbackAddress = InetAddress.getLoopbackAddress()
        private val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        private val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
        private val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        private val snapshot = """{"profile":"alpha","session_id":"tip","exists":true,"runtime_revision":4,"runtime_generation":1}"""
        private val server =
            MockWebServer().apply {
                dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val method = request.method.orEmpty()
                            events += method + " " + request.path.orEmpty().substringBefore('?')
                            if (request.getHeader("Authorization") != "Bearer local") return MockResponse().setResponseCode(403)
                            onRequest(method)
                            val body =
                                when (method) {
                                    "GET" -> snapshot
                                    "PATCH" -> """{"ok":true,"profile":"alpha","session_id":"tip","title":"新标题"}"""
                                    else -> return MockResponse().setResponseCode(405)
                                }
                            return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
                        }
                    }
                useHttps(serverKeys.sslSocketFactory(), false)
                start(loopbackAddress, 0)
            }

        val requestCount get() = server.requestCount
        private val url =
            server
                .url("/")
                .newBuilder()
                .host("localhost")
                .build()
        private val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = listOf(loopbackAddress)
                    },
                ).addNetworkInterceptor { chain ->
                    onNetwork(chain.request().method)
                    chain.proceed(chain.request())
                }.build()
        private val credentials =
            object : NativeCredentialStore {
                override fun read() = NativeCredentials("local", "test", 4_000_000_000L, "reader")

                override fun write(credentials: NativeCredentials?) = error("Unexpected authentication change")
            }
        private val api = Api(url, client, HermesNativeAuth(url, client, credentials))
        private var roster = listOf("other", "alpha")
        val profiles =
            BotProfileStore(
                BotProfileClient(api.nativeGateway),
                { NativeProfileDirectory(roster.first(), roster) },
                dispatcher = Dispatchers.Unconfined,
            ).also { runBlocking { it.refreshDirectory() } }

        fun rotateGrant() {
            val original = requireNotNull(profiles.avatarGrant("alpha"))
            runBlocking {
                roster = listOf("other")
                profiles.refreshDirectory()
                check(profiles.avatarGrant("alpha") == null)
                roster = listOf("other", "alpha")
                profiles.refreshDirectory()
            }
            check(requireNotNull(profiles.avatarGrant("alpha")) != original)
        }

        fun switchAuthentication() = api.nativeGateway.invalidateAuthentication()

        private val scope = CoroutineScope(Dispatchers.Unconfined)
        val sprint = SprintWorkspaceController(OfflineComposerFixture(), api, "reader", scope, { 3 }, { true })
        private val tip = profileSessionKey("alpha", "tip")
        private val row =
            SessionSidebarItem(
                key = "session:$tip",
                title = "原始标题",
                status = null,
                selected = true,
                lastActiveAt = 1L,
                onSelect = {},
                sessionIds = setOf(tip),
                profileName = "alpha",
                sourceChannel = "gateway",
            )

        suspend fun save(writable: () -> Boolean = services.captureTitleRoute()): Result<Unit> =
            sprint.renameRemoteSession(
                row,
                "新标题",
                3,
                api.captureTitleAccess(row.resolvedProfileName(), profiles),
                writable,
                onUpdated = { profile, id, title -> events += "updated $profile/$id $title" },
                onUnauthorized = { error("Unexpected sign-out") },
            )

        override fun close() {
            scope.cancel()
            profiles.close()
            services.retire()
            api.deactivate()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            server.close()
        }
    }

    private val read = "GET /api/sessions/tip/mutation-snapshot"
    private val saved = listOf(read, "PATCH /api/sessions/tip", "updated alpha/tip 新标题")

    @Test
    fun noPatchAfterTheNetworkChangesBetweenTheSnapshotAndTheWrite() =
        runBlocking {
            Fixture().use { f ->
                val tap = f.services.captureTitleRoute()
                f.onRequest = { f.routes.value = NetworkEnvironment(kind = RouteKind.MOBILE, epoch = 2L) }
                assertTrue(f.save(tap).isFailure)
                assertEquals(listOf(read), f.events)
                assertEquals(1, f.requestCount)
                assertTrue(f.save(tap).isFailure)
                assertEquals(listOf(read), f.events)
                assertTrue(f.save().isSuccess)
                assertEquals(listOf(read) + saved, f.events)
            }
        }

    @Test
    fun localServiceDoesNotRequireADeviceNetworkAndRemoteSavesDo() =
        runBlocking {
            for (local in listOf(false, true)) {
                Fixture(loopback = local).use { f ->
                    val tap = f.services.captureTitleRoute()
                    f.routes.value = NetworkEnvironment(kind = RouteKind.NONE, epoch = 2L)
                    assertEquals(local, f.save(tap).isSuccess)
                    assertEquals(if (local) saved else emptyList<String>(), f.events)
                    assertEquals(if (local) 2 else 0, f.requestCount)
                }
            }
        }

    @Test
    fun onlyAConfirmedSaveForTheSameGrantSurvivesALostConnection() =
        runBlocking {
            for (revoke in listOf(false, true)) {
                Fixture().use { f ->
                    f.onRequest = { method ->
                        if (method == "PATCH") {
                            f.routes.value = NetworkEnvironment(kind = RouteKind.NONE, epoch = 2L)
                            if (revoke) {
                                f.sprint.setDirectoryDenied("alpha", true)
                                f.sprint.setDirectoryDenied("alpha", false)
                            }
                        }
                    }
                    assertEquals(!revoke, f.save().isSuccess)
                    assertEquals(if (revoke) saved.take(2) else saved, f.events)
                    assertEquals(2, f.requestCount)
                }
            }
        }

    @Test
    fun directoryRevocationAndRegrantDuringTheReadDoesNotAuthorizeAPatch() =
        runBlocking {
            Fixture().use { f ->
                f.onRequest = {
                    f.sprint.setDirectoryDenied("alpha", true)
                    f.sprint.setDirectoryDenied("alpha", false)
                }
                assertTrue(f.save().isFailure)
                assertEquals(listOf(read), f.events)
            }
        }

    @Test
    fun removedAndRestoredProfileOrChangedLoginCannotSendOrPublishAnEarlierRename() =
        runBlocking {
            for (login in listOf(false, true)) {
                for (at in listOf("GET", "PATCH")) {
                    Fixture().use { f ->
                        f.onRequest = { method ->
                            if (method == at) {
                                if (login) f.switchAuthentication() else f.rotateGrant()
                            }
                        }
                        assertTrue("login=$login changed at $at", f.save().isFailure)
                        val expected = if (at == "GET") 1 else 2
                        assertEquals(expected, f.requestCount)
                        assertEquals(saved.take(expected), f.events)
                    }
                }
            }
        }

    @Test
    fun switchingProfileGrantJustBeforeTheNetworkGuardAlsoStopsThePatch() =
        runBlocking {
            Fixture().use { f ->
                val armed = AtomicBoolean()
                f.onNetwork = { method ->
                    if (method == "PATCH") {
                        f.rotateGrant()
                        armed.set(true)
                    }
                }
                assertTrue(f.save().isFailure)
                assertTrue(armed.get())
                assertEquals(1, f.requestCount)
                assertEquals(listOf(read), f.events)
                f.onNetwork = {}
                assertTrue(f.save().isSuccess)
                assertEquals(3, f.requestCount)
                assertEquals(listOf(read) + saved, f.events)
            }
        }
}
