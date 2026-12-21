package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SavedServerSwitchTest {
    private val first = DashboardServer("https://a.invalid/".toHttpUrl())
    private val second = DashboardServer("https://b.invalid/".toHttpUrl())

    @Test
    fun loginCompletionUsesNewCredentialsBeforeTheListRecomposes() =
        runBlocking {
            val caller = Thread.currentThread()
            val saved = mutableMapOf(first to "first")
            val displayed = saved.keys.toSet()
            val request =
                SavedServerSwitch(second) { site ->
                    assertNotSame(caller, Thread.currentThread())
                    assertEquals(second, site)
                    saved[site]
                }
            saved[second] = "second"
            assertFalse(second in displayed)
            assertEquals(true, request.signedInIfCurrent { true })
        }

    @Test
    fun signOutIsRespectedEvenWhileTheListStillShowsAnAccount() =
        runBlocking {
            val saved = mutableMapOf(first to "first", second to "second")
            val displayed = saved.keys.toSet()
            val request = SavedServerSwitch(second, saved::get)
            saved.remove(second)
            assertTrue(second in displayed)
            assertEquals(false, request.signedInIfCurrent { true })
        }

    @Test
    fun replacingTheSameSelectionOrRevokingAccessDiscardsLateResults() =
        runBlocking {
            val pending = AtomicReference<SavedServerSwitch>()
            val replacement = SavedServerSwitch(second) { "new" }
            val original =
                SavedServerSwitch(second) {
                    pending.set(replacement)
                    "old"
                }
            pending.set(original)
            assertNull(original.signedInIfCurrent { pending.get() === original })
            assertEquals(true, replacement.signedInIfCurrent { pending.get() === replacement })

            val revision = AtomicInteger()
            val revoked =
                SavedServerSwitch(second) {
                    revision.incrementAndGet()
                    "old"
                }
            assertNull(revoked.signedInIfCurrent { revision.get() == 0 })
            val abandoned = SavedServerSwitch(second) { error("Must not read an abandoned selection") }
            assertNull(abandoned.signedInIfCurrent { false })
        }
}
