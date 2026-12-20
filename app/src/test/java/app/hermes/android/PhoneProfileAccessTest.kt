package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneProfileAccessTest {
    @Test
    fun verifiedRemovalTakesEffectEvenWhenTheSecondReadFails() =
        runBlocking {
            var profiles = listOf("iris", "lily")
            var status = 200
            var selection = 200
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val active = request.url.encodedPath == "/api/profiles/active"
                val body = if (active) {
                    """{"active":"lily","current":"lily"}"""
                } else {
                    val rows = profiles.joinToString(",") { """{"name":"$it"}""" }
                    """{"profiles":[$rows]}"""
                }
                Response.Builder().request(request).code(if (active) selection else status)
                    .protocol(Protocol.HTTP_1_1).message("fixture").body(body.toResponseBody()).build()
            }.build()
            val gateway = NativeGateway("https://phone.invalid/".toHttpUrl(), client) { "test" }
            try {
                gateway.profileDirectory()
                val first = gateway.phoneProfileAccess("iris")
                val other = gateway.withProfile("lily").phoneProfileAccess("lily")
                var stops = 0
                first.onRevoked { stops++ }
                status = 503
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertTrue(first.current && other.current)
                status = 200
                profiles = listOf("lily")
                selection = 503
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertEquals(1, stops)
                assertFalse(first.current)
                assertFalse(gateway.phoneProfileAccess("iris").current)
                assertSame(other, gateway.phoneProfileAccess("lily"))
                profiles = listOf("iris", "lily")
                selection = 200
                gateway.profileDirectory()
                val second = gateway.phoneProfileAccess("iris")
                assertNotSame(first, second)
                assertTrue(second.current && other.current)
                status = 403
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertFalse(second.current || other.current)
                status = 200
                gateway.profileDirectory()
                val third = gateway.phoneProfileAccess("iris")
                assertTrue(third.current)
                gateway.invalidateAuthentication()
                assertFalse(third.current)
                assertEquals(1, stops)
            } finally {
                client.dispatcher.executorService.shutdown()
            }
        }
}
