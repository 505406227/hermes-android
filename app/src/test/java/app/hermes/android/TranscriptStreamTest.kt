package app.hermes.android

import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class TranscriptStreamTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
    private val routes = MutableStateFlow(wifi)
    private val owner = ServiceAvailability(routes = routes)
    private val consent = RichEmbedConsentStore()
    private val client = RichEmbedMetadataClient(consent, allowLoopbackForTest = true, services = owner)
    private val account = "account"
    private val grant = PhoneProfileAccess()

    private fun media(url: String): TranscriptMediaItem = transcriptMedia("https://media.example/item.mp4").single().copy(sourceUri = url)

    private fun open(server: MockWebServer): TranscriptStream =
        client.playback(
            media(server.url("/movie.mp4?temporary=synthetic").toString()),
            account,
            consent.revision(account),
            "default",
            grant,
        )

    @Test
    fun thePanelOnlyClassifiesMediaWithoutGrantingGenericPreviewOrRetainingUrlsAsIds() {
        val text =
            "https://cdn.example/movie.MP4?key=temporary https://audio.example/a.mp3 " +
                "https://cdn.example/landing https://127.0.0.1/private.mp4 https://who:pass@cdn.example/foo.wav"
        assertTrue(RichEmbedUrlClassifier.extractFromMarkdown(text).isEmpty())
        val cards = transcriptMedia(text)
        assertEquals(listOf(TranscriptMediaKind.VIDEO, TranscriptMediaKind.AUDIO), cards.map { it.kind })
        assertTrue(cards.none { it.autoPlay || it.id.contains("temporary") || it.toString().contains("temporary") })
        assertEquals(cards.map { it.id }, transcriptMedia(text).map { it.id })
        assertFalse(consent.isFetchPermitted(account, RichEmbedProvider.GENERIC_WEB))
    }

    @Test
    fun mapsConsentAndRevocationAreLimitedToThatSiteAndAccount() {
        val apple = RichEmbedUrlClassifier.classify("https://maps.apple.com/?q=a")!!
        val osm = RichEmbedUrlClassifier.classify("https://www.openstreetmap.org/?q=b")!!
        val revision = consent.revision(account, osm)
        consent.allowPreview(account, apple)
        assertTrue(consent.canPreview(account, apple))
        assertFalse(consent.canPreview(account, osm))
        assertFalse(consent.canPreview("other", apple))
        consent.allowPreview(account, osm)
        consent.revokePreview(account, apple)
        assertFalse(consent.canPreview(account, apple))
        assertTrue(consent.canPreview(account, osm))
        assertEquals(revision, consent.revision(account, osm))
        consent.clearAllowed(account)
        assertFalse(consent.canPreview(account, osm))
    }

    @Test
    fun loadingIsExplicitAndSeekingKeepsTheOriginalValidatorAndNoCredentials() {
        MockWebServer().use { server ->
            server.enqueue(segment("abcdefgh", 0))
            server.enqueue(segment("fgh", 5))
            open(server).use { stream ->
                assertEquals(0, server.requestCount)
                stream.prepare()
                val bytes = ByteArray(3)
                assertEquals(3, stream.readAt(0, bytes, 0, bytes.size))
                assertEquals("abc", bytes.decodeToString())
                assertEquals(8L, stream.length)
                assertEquals(3, stream.readAt(5, bytes, 0, bytes.size))
                assertEquals("fgh", bytes.decodeToString())
                assertEquals(-1, stream.readAt(8, bytes, 0, bytes.size))
                assertEquals(2, server.requestCount)
                val first = server.takeRequest()
                assertEquals("GET", first.method)
                assertEquals("bytes=0-", first.getHeader("Range"))
                assertEquals(null, first.getHeader("Cookie"))
                assertEquals(null, first.getHeader("Authorization"))
                val seek = server.takeRequest()
                assertEquals("bytes=5-", seek.getHeader("Range"))
                assertEquals("\"first\"", seek.getHeader("If-Range"))
            }
        }
    }

    @Test
    fun changedSourceRedirectAndMalformedRangeCannotReturnForeignBytes() {
        MockWebServer().use { server ->
            server.enqueue(segment("abcdefgh", 0))
            server.enqueue(segment("efgh", 4).setHeader("ETag", "\"changed\""))
            open(server).use { stream ->
                stream.prepare()
                assertTrue(runCatching { stream.readAt(4, ByteArray(2), 0, 2) }.exceptionOrNull() is IOException)
            }
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/foreign")))
            open(server).use { stream ->
                assertTrue(runCatching { stream.prepare() }.exceptionOrNull() is IOException)
            }
            server.enqueue(segment("bcdefgh", 1))
            open(server).use { stream ->
                assertTrue(runCatching { stream.prepare() }.exceptionOrNull() is IOException)
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun consentRevocationRouteChangesAndProfileLossStopTheDecoderAndNeverReconnectByThemselves() {
        MockWebServer().use { server ->
            consent.setMode(account, RichEmbedPrivacyMode.OFF)
            assertTrue(runCatching { open(server) }.isFailure)
            consent.setMode(account, RichEmbedPrivacyMode.ASK)
            repeat(3) { index ->
                server.enqueue(segment("abcdefgh", 0))
                open(server).use { stream ->
                    stream.prepare()
                    when (index) {
                        0 -> consent.clearAllowed(account)
                        1 -> routes.value = wifi.transition(NetworkEnvironment(RouteKind.MOBILE, validated = true), true)
                        else -> grant.revoke()
                    }
                    assertTrue(runCatching { stream.readAt(3, ByteArray(2), 0, 2) }.exceptionOrNull() is IOException)
                }
            }
            routes.value = wifi
            assertTrue(runCatching { open(server) }.isFailure)
            assertEquals(3, server.requestCount)
        }
    }

    private fun segment(
        value: String,
        start: Int,
    ) = MockResponse()
        .setResponseCode(206)
        .setHeader("Content-Type", "video/mp4")
        .setHeader("ETag", "\"first\"")
        .setHeader("Content-Range", "bytes $start-7/8")
        .setBody(value)
}
