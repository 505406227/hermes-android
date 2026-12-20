package app.hermes.android

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic folder records only. No picker, media or real account permissions are requested. */
class PhoneRosterDeviceTest {
    @Test
    fun theFirstReadRetiresOnlyTheRemovedBotsSavedFolderBeforeActiveSelectionFails() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = context.getSharedPreferences("phone_bot_folders", Context.MODE_PRIVATE)
        val owner = UUID.randomUUID().toString()
        val another = UUID.randomUUID().toString()
        val iris = PhoneFolders.key(owner, "iris")
        val lily = PhoneFolders.key(owner, "lily")
        val other = PhoneFolders.key(another, "iris")
        fun record(account: String) = JSONObject().put(
            "owner",
            phoneTextDigest(account)
        ).put("tree", "content://test.invalid/$account").toString()

        var removed = false
        var missingBeforeFailure = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val selection = request.url.encodedPath == "/api/profiles/active"
            val body = when {
                selection -> """{"current":"lily","active":"lily"}"""
                removed -> """{"profiles":[{"name":"lily"}]}"""
                else -> """{"profiles":[{"name":"iris"},{"name":"lily"}]}"""
            }
            if (selection && removed) missingBeforeFailure = !store.contains(iris)
            Response.Builder().request(request).code(if (selection && removed) 503 else 200)
                .protocol(Protocol.HTTP_1_1).message("test").body(body.toResponseBody()).build()
        }.build()
        val gateway = NativeGateway("https://test.invalid/".toHttpUrl(), client) { owner }
        try {
            check(
                store.edit().putString(
                    iris,
                    record(owner)
                ).putString(lily, record(owner)).putString(other, record(another)).commit()
            )
            gateway.installPhoneAccess(context, active = true)
            gateway.profileDirectory()
            assertTrue(store.contains(iris))
            removed = true
            assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
            assertTrue(missingBeforeFailure)
            removed = false
            gateway.profileDirectory()
            assertFalse(store.contains(iris))
            assertEquals(record(owner), store.getString(lily, null))
            assertEquals(record(another), store.getString(other, null))
        } finally {
            check(store.edit().remove(iris).remove(lily).remove(other).commit())
            client.dispatcher.executorService.shutdown()
        }
    }
}
