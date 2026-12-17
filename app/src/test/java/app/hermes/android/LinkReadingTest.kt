package app.hermes.android

import app.hermes.android.gateway.PublicLinks
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class LinkReadingTest {
    private fun client(
        code: Int,
        body: String = "site error",
        redirect: String? = null,
    ) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        assertEquals("site.example", request.url.host)
        assertNull(request.url.fragment)
        assertNull(request.header("Cookie"))
        assertNull(request.header("Authorization"))
        assertTrue(request.header("Accept").orEmpty().contains("text/html"))
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .message("result")
            .code(code)
            .body(body.toResponseBody("text/html; charset=utf-8".toMediaType()))
            .apply { if (redirect != null) header("Location", redirect) }
            .build()
    }.build()

    @Test
    fun distinguishesMissingPagesFromConnectionFailuresAndKeepsErrorBodiesOut() {
        val url = "https://site.example/deals#price"
        val success = PublicLinks.read(url, client(200, "<p>正文</p>"))
        assertEquals(200, success.status)
        assertEquals("text/html; charset=UTF-8", success.type)
        assertEquals("<p>正文</p>", success.bytes.decodeToString())
        for ((site, expected) in listOf(404 to 404, 410 to 404, 401 to 403, 403 to 403, 429 to 429, 502 to 503)) {
            val res = PublicLinks.read(url, client(site))
            assertEquals(expected, res.status)
            assertTrue(res.bytes.isEmpty())
        }
        val offline = OkHttpClient.Builder().addInterceptor { throw UnknownHostException() }.build()
        val timeout = OkHttpClient.Builder().addInterceptor { throw SocketTimeoutException() }.build()
        assertEquals(502, PublicLinks.read(url, offline).status)
        assertEquals(504, PublicLinks.read(url, timeout).status)
        assertEquals(413, PublicLinks.read(url, client(200, "x".repeat(2_097_153))).status)
    }

    @Test
    fun rejectsNonPublicAndCredentialedRedirectsBeforeFollowingThem() {
        val url = "https://site.example/"
        for (bad in listOf("http://site.example/", "https://10.1.1.1/", "https://site.example/?api_key=secret")) {
            assertEquals(400, PublicLinks.read(bad, client(200)).status)
            assertEquals(400, PublicLinks.read(url, client(302, redirect = bad)).status)
        }
        assertEquals(508, PublicLinks.read(url, client(301, redirect = "/again")).status)
    }

    @Test
    fun clippedHistoryOnlyShowsCompleteHumanReadableHeadings() {
        val page = """{"title": "News \"today\"", "untrusted_text": "${"x".repeat(1800)}", "truncated": false}"""
        assertEquals("News \"today\"", readingResult(page.take(DEFAULT_HISTORY_TOOL_PREVIEW_CHARS), false))
        assertTrue(readingResult(page, false).orEmpty().contains("x".repeat(1800)))
        assertEquals("Blog", readingResult("""{"feed":"Blog","untrusted_entries":[{"title":"cut""", false))
        assertNull(readingResult("""{"title":"unfinished""", false))
        assertNull(readingResult("""{"output":"internal"}""", false))
    }

    @Test
    fun neverPresentsAnOldAmbiguousErrorAsEvidenceOfBlocking() {
        val old = """{"error":"Unable to read this public feed. Check that it is a direct HTTPS feed URL."}"""
        assertEquals("这次没能读到内容。", readingResult(old, true))
        assertEquals("网站上找不到这个页面。", readingResult("""{"error":"网站上找不到这个页面。"}""", true))
        assertEquals("新闻\n\n正文", readingResult("""{"title":"新闻","untrusted_text":"正文"}""", false))
        assertEquals("一\n二", readingResult("""{"untrusted_entries":[{"title":"一"},{"title":"二"}]}""", false))
        assertEquals("site.example", linkHost("""{"url":"https://site.example/article?private=1"}"""))
        assertNull(linkHost("not a domain name"))
    }
}
