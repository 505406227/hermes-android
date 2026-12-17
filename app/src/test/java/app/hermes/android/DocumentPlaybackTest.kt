package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

class DocumentPlaybackTest {
    @Test
    fun proseStillTypesButAnEntireDocumentIsOneVisualStep() {
        val body = "开头\n~~~html\n<html><p>页面</p></html>\n~~~\n正文"
        val clock = DocumentReveal()
        val doc = messageDocuments(body).single()
        assertEquals(1, clock.end(body, 1))
        assertEquals(doc.start, clock.end(body, doc.start))
        assertEquals(doc.end, clock.end(body, doc.start + 1))
        assertEquals(doc.end + 1, clock.end(body, doc.end + 1))
        val partial = body.substringBefore("</p>")
        assertEquals(partial.length, clock.end(partial, doc.start + 1))
        assertEquals(doc.end, clock.end(body, partial.length + 1))
        val text = "~~~python\nprint(5)\n~~~"
        assertEquals(2, clock.end(text, 2))
    }

    @Test
    fun typingOrLeavingThePlayerConsumesAutoplay() {
        val auto = InlinePlayback.Auto
        val still = InlinePlayback.Still
        assertEquals(auto, auto.update(true, true, true, false, false))
        val stops = listOf(
            auto.update(true, true, true, true, false),
            auto.update(true, true, false, false, false),
            auto.update(true, false, true, false, false),
            auto.update(false, true, true, false, false),
            auto.update(true, true, true, false, true),
        )
        for (stopped in stops) {
            assertEquals(still, stopped)
            assertEquals(still, stopped.update(true, true, true, false, false))
        }
        assertEquals(InlinePlayback.Manual, InlinePlayback.Manual.update(true, true, false, false, true))
        assertEquals(still, InlinePlayback.Manual.update(false, true, false, false, false))
    }

    @Test
    fun storageIsStableOnlyForTheSameDocument() {
        val first = previewId("a", "thread:1", 0, 0, "page")
        assertEquals(first, previewId("a", "thread:1", 0, 0, "page"))
        assertNotEquals(first, previewId("b", "thread:1", 0, 0, "page"))
        assertNotEquals(first, previewId("a", "thread:2", 0, 0, "page"))
        assertNotEquals(first, previewId("a", "thread:1", 1, 0, "page"))
        assertNotEquals(first, previewId("a", "thread:1", 0, 1, "page"))
        assertNotEquals(first, previewId("a", "thread:1", 0, 0, "changed"))
        assertTrue(first.matches(Regex("[a-f0-9]{64}")))
    }

    @Test
    fun aspectRatioUsesTheActualColumnAndKeepsHugePagesScrollable() {
        val size = PreviewDimensions.parse("hermes-size:900:1200")!!
        assertEquals(480f, size.inlineHeight(360f, 800f), .1f)
        assertEquals(720f, size.inlineHeight(780f, 400f), .1f)
        for (bad in listOf("hermes-size:1:-2", "hermes-size:0:5", "Other", "hermes-size:100:123456789")) {
            assertNull(PreviewDimensions.parse(bad))
        }
    }

    @Test
    fun theTransientOriginNeverServesOtherRequestsOrAllowsExternalConnections() {
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            fun send(path: String, host: String = "127.0.0.1:${server.localPort}"): String {
                Socket(server.inetAddress, server.localPort).use { client ->
                    client.soTimeout = 2000
                    client.getOutputStream().write("GET $path HTTP/1.1\r\nHost: $host\r\n\r\n".toByteArray())
                    server.accept().use {
                        if (!PreviewOrigin.serve(it, "/a/index.html", "demo".toByteArray())) return ""
                    }
                    return client.getInputStream().bufferedReader().readText()
                }
            }
            assertEquals("", send("/b/index.html"))
            assertEquals("", send("/a/index.html", "example.org"))
            val actual = send("/a/index.html")
            assertTrue(actual.contains("Cache-Control: no-store"))
            assertTrue(actual.contains("connect-src 'none'"))
            assertTrue(actual.endsWith("\r\n\r\ndemo"))
            assertFalse(actual.contains("Access-Control-Allow-Origin"))
        }
    }
}
