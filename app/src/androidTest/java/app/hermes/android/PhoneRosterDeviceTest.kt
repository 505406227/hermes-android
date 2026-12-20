package app.hermes.android

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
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
import java.util.UUID

/** Synthetic folder records only. No picker, media or real account permissions are requested. */
class PhoneRosterDeviceTest {
    @Test
    fun theFirstReadRetiresOnlyTheRemovedBotsSavedFolderBeforeActiveSelectionFails() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val store = context.getSharedPreferences("phone_bot_folders", Context.MODE_PRIVATE)
            val owner = UUID.randomUUID().toString()
            val another = UUID.randomUUID().toString()
            val reminderPrefs = context.accountPreferences("mobile_reminder_roster", owner)

            fun offlinePermission(bot: String) = MobileReminderRoster(context, owner).permits(mobileReminderOwner(owner, bot))
            val iris = PhoneFolders.key(owner, "iris")
            val lily = PhoneFolders.key(owner, "lily")
            val other = PhoneFolders.key(another, "iris")

            fun record(account: String) =
                JSONObject()
                    .put(
                        "owner",
                        phoneTextDigest(account),
                    ).put("tree", "content://test.invalid/$account")
                    .toString()

            var removed = false
            var denied = false
            var missingBeforeFailure = false
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val selection = request.url.encodedPath == "/api/profiles/active"
                        val body =
                            when {
                                selection -> """{"current":"lily","active":"lily"}"""
                                removed -> """{"profiles":[{"name":"lily"}]}"""
                                else -> """{"profiles":[{"name":"iris"},{"name":"lily"}]}"""
                            }
                        if (selection && removed) missingBeforeFailure = !store.contains(iris)
                        val status =
                            when {
                                denied -> 403
                                selection && removed -> 503
                                else -> 200
                            }
                        Response
                            .Builder()
                            .request(request)
                            .code(status)
                            .protocol(Protocol.HTTP_1_1)
                            .message("test")
                            .body(body.toResponseBody())
                            .build()
                    }.build()
            val gateway = NativeGateway("https://test.invalid/".toHttpUrl(), client) { owner }
            try {
                check(
                    store
                        .edit()
                        .putString(
                            iris,
                            record(owner),
                        ).putString(lily, record(owner))
                        .putString(other, record(another))
                        .commit(),
                )
                gateway.installPhoneAccess(context, active = true)
                gateway.profileDirectory()
                assertTrue(store.contains(iris))
                assertEquals(true, offlinePermission("iris"))
                removed = true
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertTrue(missingBeforeFailure)
                assertEquals(false, offlinePermission("iris"))
                assertEquals(true, offlinePermission("lily"))
                removed = false
                gateway.profileDirectory()
                assertEquals(true, offlinePermission("iris"))
                assertFalse(store.contains(iris))
                assertEquals(record(owner), store.getString(lily, null))
                assertEquals(record(another), store.getString(other, null))
                denied = true
                assertTrue(runCatching { gateway.profileDirectory() }.isFailure)
                assertEquals(false, offlinePermission("iris"))
                assertEquals(false, offlinePermission("lily"))
                assertFalse(store.contains(lily))
                assertEquals(record(another), store.getString(other, null))
                denied = false
                gateway.profileDirectory()
                assertEquals(true, offlinePermission("lily"))
                assertFalse(store.contains(lily))
            } finally {
                check(reminderPrefs.edit().clear().commit())
                check(
                    store
                        .edit()
                        .remove(iris)
                        .remove(lily)
                        .remove(other)
                        .commit(),
                )
                client.dispatcher.executorService.shutdown()
            }
        }
}
