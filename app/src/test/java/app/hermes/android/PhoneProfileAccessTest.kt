package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PhoneProfileAccessTest {
    @Test
    fun verifiedRemovalTakesEffectEvenWhenTheSecondReadFails() =
        runBlocking {
            var profiles = listOf("iris", "lily")
            var status = 200
            var selection = 200
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val active = request.url.encodedPath == "/api/profiles/active"
                        val body =
                            if (active) {
                                """{"active":"lily","current":"lily"}"""
                            } else {
                                val rows = profiles.joinToString(",") { """{"name":"$it"}""" }
                                """{"profiles":[$rows]}"""
                            }
                        Response
                            .Builder()
                            .request(request)
                            .code(if (active) selection else status)
                            .protocol(
                                Protocol.HTTP_1_1,
                            ).message("fixture")
                            .body(body.toResponseBody())
                            .build()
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
                assertEquals(listOf("lily"), gateway.knownDirectory?.profiles)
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
                assertEquals(emptyList<String>(), gateway.knownDirectory?.profiles)
                assertEquals(null, gateway.currentProfile)
                status = 200
                gateway.profileDirectory()
                val third = gateway.phoneProfileAccess("iris")
                assertTrue(third.current)
                selection = 401
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertFalse(third.current)
                assertEquals(emptyList<String>(), gateway.knownDirectory?.profiles)
                selection = 503
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertFalse(gateway.phoneProfileAccess("lily").current)
                assertEquals(emptyList<String>(), gateway.knownDirectory?.profiles)
                selection = 200
                gateway.profileDirectory()
                val fourth = gateway.phoneProfileAccess("iris")
                assertTrue(fourth.current)
                gateway.invalidateAuthentication()
                assertFalse(fourth.current)
                assertEquals(1, stops)
            } finally {
                client.dispatcher.executorService.shutdown()
            }
        }

    @Test
    fun cancellationOrMalformedSelectionCannotRestoreRemovedProfiles() =
        runBlocking {
            for (cancel in listOf(true, false)) {
                val secondRead = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                var narrow = false
                val client =
                    OkHttpClient
                        .Builder()
                        .addInterceptor { chain ->
                            val request = chain.request()
                            val body =
                                when {
                                    request.url.encodedPath == "/api/profiles" && narrow ->
                                        """{"profiles":[{"name":"lily"}]}"""
                                    request.url.encodedPath == "/api/profiles" ->
                                        """{"profiles":[{"name":"iris"},{"name":"lily"}]}"""
                                    narrow -> {
                                        secondRead.complete(Unit)
                                        if (cancel) release.await(5, TimeUnit.SECONDS)
                                        """{"active":1}"""
                                    }
                                    else -> """{"active":"iris","current":"iris"}"""
                                }
                            Response
                                .Builder()
                                .request(request)
                                .code(200)
                                .protocol(
                                    Protocol.HTTP_1_1,
                                ).message("fixture")
                                .body(body.toResponseBody())
                                .build()
                        }.build()
                val gateway =
                    NativeGateway("https://phone.invalid/".toHttpUrl(), client) { "synthetic" }
                try {
                    gateway.profileDirectory()
                    val old = gateway.phoneProfileAccess("iris")
                    val retained = gateway.phoneProfileAccess("lily")
                    narrow = true
                    val refresh = async { runCatching { gateway.profileDirectory() } }
                    withTimeout(4_000L) { secondRead.await() }
                    assertFalse(old.current)
                    assertEquals(listOf("lily"), gateway.knownDirectory?.profiles)
                    assertEquals(null, gateway.currentProfile)
                    if (cancel) refresh.cancelAndJoin() else assertTrue(refresh.await().isFailure)
                    release.countDown()
                    assertFalse(gateway.phoneProfileAccess("iris").current)
                    assertSame(retained, gateway.phoneProfileAccess("lily"))
                    narrow = false
                    gateway.profileDirectory()
                    assertTrue(gateway.phoneProfileAccess("iris").current)
                    assertFalse(old.current)
                    assertSame(retained, gateway.phoneProfileAccess("lily"))
                } finally {
                    release.countDown()
                    client.dispatcher.executorService.shutdown()
                }
            }
        }
}
