package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.xml.parsers.DocumentBuilderFactory

class Ux11RuntimeLocaleTest {
    private class FakeLocaleBridge(
        var appTags: List<String>? = emptyList(),
        var system: List<Locale> = listOf(Locale.US),
    ) : SystemLocaleBridge {
        override fun getApplicationLocaleTags(): List<String>? = appTags

        override fun setApplicationLocaleTags(tags: List<String>): Boolean {
            appTags = tags
            return true
        }

        override fun getSystemLocales(): List<Locale> = system
    }

    private class MemoryLocaleStore(
        var savedTag: String? = null,
    ) : LocalePreferenceStore {
        override fun readSelectedTag(): String? = savedTag

        override fun writeSelectedTag(tag: String?): Boolean {
            savedTag = tag
            return true
        }
    }

    private class MemoryCredentialStore(
        initial: NativeCredentials? =
            NativeCredentials(
                accessToken = UUID.randomUUID().toString(),
                refreshToken = UUID.randomUUID().toString(),
                expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600,
                userId = "ux11-test-owner",
            ),
    ) : NativeCredentialStore {
        private val slot = AtomicReference(initial)

        override fun read(): NativeCredentials? = slot.get()

        override fun write(credentials: NativeCredentials?) {
            slot.set(credentials)
        }
    }

    private fun withHttpsTestServer(
        handler: (RecordedRequest) -> MockResponse,
        block: suspend (MockWebServer, OkHttpClient, HttpUrl) -> Unit,
    ) = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                    },
                ).build()
        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
                }
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start(loopback, 0)
            val origin =
                server
                    .url("/")
                    .newBuilder()
                    .host("localhost")
                    .build()
            try {
                block(server, client, origin)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun acceptLanguageHeaderFormatsEnZhCnAndArabicAndDefaultsSafely() {
        val bridge = FakeLocaleBridge(appTags = emptyList(), system = listOf(Locale.US))
        val store = MemoryLocaleStore()
        val manager = AppLocaleManager(bridge, store)

        assertEquals("en", manager.acceptLanguageHeader())

        manager.selectLocale(HermesLocale.ZH_CN)
        assertEquals("zh-CN,en;q=0.8", manager.acceptLanguageHeader())

        manager.selectLocale(HermesLocale.AR)
        assertEquals("ar,en;q=0.8", manager.acceptLanguageHeader())

        manager.selectLocale(HermesLocale.EN)
        assertEquals("en", manager.acceptLanguageHeader())

        // SYSTEM resolves against system locale list.
        bridge.system = listOf(Locale.SIMPLIFIED_CHINESE)
        manager.selectLocale(HermesLocale.SYSTEM)
        assertEquals("zh-CN,en;q=0.8", manager.acceptLanguageHeader())

        bridge.system = listOf(Locale.forLanguageTag("ar-EG"))
        manager.syncFromSystem()
        assertEquals("ar,en;q=0.8", manager.acceptLanguageHeader())

        assertEquals("en", formatAcceptLanguageHeader(HermesLocale.SYSTEM))
        assertNull(defaultAcceptLanguageHeader(null))
    }

    @Test
    fun syncFromSystemRefreshesActiveGuideNoticeLocale() {
        val bridge = FakeLocaleBridge(appTags = emptyList(), system = listOf(Locale.US))
        val manager = AppLocaleManager(bridge, MemoryLocaleStore())
        val posted = mutableListOf<Triple<GuideNoticeTickets.Ticket, HermesLocale, HermesLocale>>()
        val context =
            object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this

                override fun getPackageName(): String = "app.hermes.android"

                override fun getSystemServiceName(serviceClass: Class<*>): String? = null

                override fun getSystemService(name: String): Any? = null
            }
        val notice =
            GuideNotice(
                context = context,
                pause = {},
                resume = {},
                stop = {},
                resolveLocale = { manager.effectiveLocale.value },
                canNotify = { true },
                publishNotification = { ticket, locale ->
                    posted.add(Triple(ticket, locale, manager.effectiveLocale.value))
                },
                cancelNotification = {},
            )
        try {
            notice.update(paused = true, watching = false, active = false, pauseReason = GuidePauseReason.UserTouch)
            assertEquals(1, posted.size)
            assertEquals(HermesLocale.EN, posted[0].second)

            bridge.system = listOf(Locale.forLanguageTag("ar-EG"))
            assertEquals(HermesLocale.AR, manager.syncFromSystem())

            assertEquals(2, posted.size)
            assertEquals(HermesLocale.AR, posted[1].second)
            assertEquals(HermesLocale.AR, posted[1].third)
            assertNotEquals(posted[0].first.id, posted[1].first.id)
            assertEquals(GuideNoticeStatus.Paused, posted[1].first.status)
            assertEquals(GuidePauseReason.UserTouch, posted[1].first.pauseReason)
        } finally {
            notice.close()
        }
    }

    @Test
    fun apiSendsAcceptLanguageMatchingActiveLocaleAndRespectsExplicitOverride() {
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        withHttpsTestServer(
            handler = { request ->
                recorded.add(request)
                if (request.path?.startsWith("/api/sessions/s1/messages") == true) {
                    MockResponse().setResponseCode(200).setBody(
                        """{"profile":"default","session_id":"s1","pagination":{"order":"latest",""" +
                            """"limit":20,"offset":0,"returned":0,"has_more":false},"messages":[]}""",
                    )
                } else {
                    MockResponse().setResponseCode(200).setBody("{}")
                }
            },
        ) { _, transport, origin ->
            val manager = AppLocaleManager(FakeLocaleBridge(system = listOf(Locale.US)), MemoryLocaleStore())
            val auth = HermesNativeAuth(origin, transport, MemoryCredentialStore())
            val api =
                Api(
                    origin = origin,
                    transport = transport,
                    auth = auth,
                    acceptLanguageProvider = { manager.acceptLanguageHeader() },
                )
            try {
                val target = requireNotNull(origin.resolve("/api/test"))

                manager.selectLocale(HermesLocale.ZH_CN)
                api.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }

                manager.selectLocale(HermesLocale.AR)
                api.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }

                val outcome =
                    api.getSessionMessagesOutcome(
                        sessionId = "s1",
                        profile = "default",
                        limit = 20,
                        offset = 0,
                    )
                assertTrue(outcome is SessionMessagesOutcome.Success)

                manager.selectLocale(HermesLocale.EN)
                api.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }

                // Explicit caller-supplied header (canonical and lowercase) must win over active locale.
                manager.selectLocale(HermesLocale.AR)
                val explicitFr =
                    Request
                        .Builder()
                        .url(target)
                        .header("Accept-Language", "fr-FR")
                        .build()
                api.authenticatedHttpClient
                    .newCall(explicitFr)
                    .execute()
                    .use { assertEquals(200, it.code) }
                val explicitDe =
                    Request
                        .Builder()
                        .url(target)
                        .header("accept-language", "de")
                        .build()
                api.authenticatedHttpClient
                    .newCall(explicitDe)
                    .execute()
                    .use { assertEquals(200, it.code) }

                assertEquals(6, recorded.size)
                assertEquals("zh-CN,en;q=0.8", recorded[0].getHeader("Accept-Language"))
                assertEquals("ar,en;q=0.8", recorded[1].getHeader("Accept-Language"))
                assertEquals("ar,en;q=0.8", recorded[2].getHeader("Accept-Language"))
                assertEquals("en", recorded[3].getHeader("Accept-Language"))
                assertEquals("fr-FR", recorded[4].getHeader("Accept-Language"))
                assertEquals(listOf("fr-FR"), recorded[4].headers.values("Accept-Language"))
                assertEquals("de", recorded[5].getHeader("Accept-Language"))
                assertEquals(listOf("de"), recorded[5].headers.values("Accept-Language"))
            } finally {
                api.deactivate()
            }

            // Default Api without Android Context omits header and never crashes.
            val uninitializedAuth = HermesNativeAuth(origin, transport, MemoryCredentialStore())
            val uninitializedApi = Api(origin, transport, uninitializedAuth)
            val failingProviderAuth = HermesNativeAuth(origin, transport, MemoryCredentialStore())
            val failingProviderApi =
                Api(
                    origin = origin,
                    transport = transport,
                    auth = failingProviderAuth,
                    acceptLanguageProvider = { error("locale unavailable") },
                )
            val blankProviderAuth = HermesNativeAuth(origin, transport, MemoryCredentialStore())
            val blankProviderApi =
                Api(
                    origin = origin,
                    transport = transport,
                    auth = blankProviderAuth,
                    acceptLanguageProvider = { "   " },
                )
            try {
                val target = requireNotNull(origin.resolve("/api/default"))
                uninitializedApi.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }
                failingProviderApi.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }
                blankProviderApi.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }
                assertNull(recorded[6].getHeader("Accept-Language"))
                assertNull(recorded[7].getHeader("Accept-Language"))
                assertNull(recorded[8].getHeader("Accept-Language"))
            } finally {
                uninitializedApi.deactivate()
                failingProviderApi.deactivate()
                blankProviderApi.deactivate()
            }
        }
    }

    @Test
    fun companionTermuxApiSendsConfiguredAcceptLanguageAndDefaultsSafelyWithoutContext() {
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        recorded.add(request)
                        return MockResponse().setResponseCode(200).setBody("{}")
                    }
                }
            server.start(InetAddress.getLoopbackAddress(), 0)
            val origin = "http://127.0.0.1:${server.port}".toHttpUrl()
            val accepted =
                validateTermuxLoopbackEndpoint(origin.toString(), true, true) as TermuxEndpointValidation.Accepted
            val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
            val defaultAuth = HermesNativeAuth.forCompanionTermux(accepted, transport, MemoryCredentialStore())
            val defaultApi = Api.forCompanionTermux(accepted, transport, defaultAuth, photoContext = null)
            val customAuth = HermesNativeAuth.forCompanionTermux(accepted, transport, MemoryCredentialStore())
            val customApi =
                Api.forCompanionTermux(
                    endpoint = accepted,
                    transport = transport,
                    auth = customAuth,
                    photoContext = null,
                    acceptLanguageProvider = { "ar,en;q=0.8" },
                )
            try {
                val target = requireNotNull(origin.resolve("/api/health"))
                defaultApi.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }
                customApi.authenticatedHttpClient
                    .newCall(Request.Builder().url(target).build())
                    .execute()
                    .use { assertEquals(200, it.code) }
                assertNull(recorded[0].getHeader("Accept-Language"))
                assertEquals("ar,en;q=0.8", recorded[1].getHeader("Accept-Language"))
            } finally {
                defaultApi.deactivate()
                customApi.deactivate()
                transport.dispatcher.executorService.shutdown()
                transport.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun workspaceWidgetProviderHandlesLocaleChangedSafelyWithoutWidgetManager() {
        val provider = WorkspaceWidgetProvider()
        val context = ContextWrapper(null)
        provider.onReceive(context, Intent(Intent.ACTION_LOCALE_CHANGED))
        provider.onReceive(context, null)
        WorkspaceWidgets.refresh(context, redraw = true)
    }

    @Test
    fun manifestDeclaresLocalizedProcessTextLabelAndWidgetLocaleChangedAction() {
        val manifestFile =
            listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
                .firstOrNull(File::isFile)
                ?: error("Could not locate app/src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)

        val activities = doc.getElementsByTagName("activity")
        var processTextLabel: String? = null
        for (i in 0 until activities.length) {
            val el = activities.item(i) as Element
            if (el.getAttribute("android:name") == ".ProcessTextActivity") {
                processTextLabel = el.getAttribute("android:label")
            }
        }
        assertEquals("@string/process_text_ask_hermes", processTextLabel)

        val receivers = doc.getElementsByTagName("receiver")
        var widgetActions = emptyList<String>()
        for (i in 0 until receivers.length) {
            val el = receivers.item(i) as Element
            if (el.getAttribute("android:name") == ".WorkspaceWidgetProvider") {
                val actions = el.getElementsByTagName("action")
                widgetActions =
                    (0 until actions.length).map { (actions.item(it) as Element).getAttribute("android:name") }
            }
        }
        assertTrue(widgetActions.contains("android.appwidget.action.APPWIDGET_UPDATE"))
        assertTrue(widgetActions.contains("android.intent.action.LOCALE_CHANGED"))
    }
}
