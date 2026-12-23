package app.hermes.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** A synthetic silent WAV over isolated TLS. The OS decoder and Compose controls are real. */
@RunWith(AndroidJUnit4::class)
class TranscriptMediaDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun silence(): ByteArray {
        val size = 8_000 * 2 * 15
        return ByteBuffer
            .allocate(44 + size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .apply {
                put("RIFF".encodeToByteArray())
                putInt(size + 36)
                put("WAVEfmt ".encodeToByteArray())
                putInt(16)
                putShort(1)
                putShort(1)
                putInt(8_000)
                putInt(16_000)
                putShort(2)
                putShort(16)
                put("data".encodeToByteArray())
                putInt(size)
            }.array()
    }

    @Test
    fun rendersWithoutANetworkCallThenPlaysPausesAndStopsOnRevocation() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val keys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val transport =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .protocols(listOf(Protocol.HTTP_1_1))
                .build()
        val waveform = silence()
        val valid = AtomicBoolean(true)
        val owner = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, validated = true)))
        val consent = RichEmbedConsentStore()
        val memory = TranscriptPlaybackMemory()
        val grant = PhoneProfileAccess()
        val client = RichEmbedMetadataClient(consent, transport, allowLoopbackForTest = true, services = owner)
        MockWebServer().use { server ->
            server.useHttps(keys.sslSocketFactory(), false)
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val start =
                            request
                                .getHeader("Range")
                                ?.removePrefix("bytes=")
                                ?.removeSuffix("-")
                                ?.toIntOrNull()
                        if (request.method != "GET" ||
                            request.path != "/voice.wav" ||
                            start == null ||
                            start !in waveform.indices ||
                            request.getHeader("Authorization") != null ||
                            request.getHeader("Cookie") != null
                        ) {
                            valid.set(false)
                            return MockResponse().setResponseCode(400)
                        }
                        return MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Type", "audio/wav")
                            .setHeader("Content-Range", "bytes $start-" + waveform.lastIndex + "/" + waveform.size)
                            .setBody(Buffer().write(waveform, start, waveform.size - start))
                    }
                }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val media =
                TranscriptMediaItem(
                    id = "synthetic",
                    kind = TranscriptMediaKind.AUDIO,
                    title = "测试音频",
                    sourceUri = "https://127.0.0.1:" + server.port + "/voice.wav",
                    mimeType = "audio/wav",
                    isRemote = true,
                )
            ui.setContent {
                HermesTheme {
                    TranscriptMediaCard(LocalPalette.current, media, "account", memory, consent, client, "default", grant)
                }
            }
            ui.onNodeWithTag("transcript-audio-card").assertIsDisplayed()
            assertEquals(0, server.requestCount)
            ui.onNodeWithContentDescription("切换播放速度，1.0×").performClick()
            ui.onNodeWithText("下次播放时尝试 1.25 倍速。").assertIsDisplayed()
            assertEquals(1f, memory.preferredSpeed("account"))
            assertEquals(0, server.requestCount)
            ui.onNodeWithContentDescription("播放音频").performClick()
            ui.waitUntil(timeoutMillis = 15_000L) {
                ui.onAllNodesWithContentDescription("暂停音频").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(server.requestCount > 0)
            ui.waitUntil(timeoutMillis = 5_000L) { memory.preferredSpeed("account") == 1.25f }
            ui.onNodeWithContentDescription("暂停音频").performClick()
            ui.onNodeWithContentDescription("切换播放速度，1.25×").performClick()
            ui.onNodeWithText("下次播放时尝试 1.5 倍速。").assertIsDisplayed()
            assertEquals(1.25f, memory.preferredSpeed("account"))
            assertEquals(true, memory.recall("account", media.id)?.paused)
            ui.onNodeWithContentDescription("播放音频").performClick()
            ui.waitUntil(timeoutMillis = 5_000L) { memory.preferredSpeed("account") == 1.5f }
            ui.onNodeWithContentDescription("暂停音频").assertIsDisplayed()
            ui.runOnIdle { grant.revoke() }
            ui.waitUntil(timeoutMillis = 5_000L) {
                ui.onAllNodesWithContentDescription("暂停音频").fetchSemanticsNodes().isEmpty()
            }
            assertTrue(valid.get())
            assertTrue(memory.recall("account", media.id)?.paused == true)
        }
        owner.retire()
    }
}
