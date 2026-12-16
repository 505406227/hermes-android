package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppUpdatesTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val data = "apk".encodeToByteArray()
    private val release = build(36)
    private val downloads = AtomicInteger()
    @Volatile private var latest: ClientRelease? = release
    @Volatile private var offline = false
    @Volatile private var free = false
    @Volatile private var queued: ClientRelease? = null

    private fun build(code: Int) = ClientRelease(
        requireNotNull(StableBuild.from("v1.0.4-$code")), data.size.toLong(), data.toByteString().sha256().hex(), "版本更新",
    )

    private fun controller(
        installed: Long = 35,
        beforeLookup: () -> Unit = {},
        beforeDownload: () -> Unit = {},
    ): AppUpdates {
        val store = AppUpdateStore(folder.root, { item, _ ->
            downloads.incrementAndGet()
            beforeDownload()
            Response.Builder().request(Request.Builder().url(item.apkUrl).build())
                .protocol(Protocol.HTTP_1_1).code(200).message("ok").body(data.toResponseBody()).build()
        }) { _, _ -> true }
        return AppUpdates(
            scope, installed,
            ReleaseLookup { _, _ ->
                beforeLookup()
                if (offline) throw IOException()
                latest
            },
            store, { free }, { queued = it },
        )
    }

    @After
    fun close() = scope.cancel()

    @Test
    fun coldStartCachesAnOfferButOnlyAnExplicitTapCanUseMobileData() = runBlocking {
        val app = controller()
        app.foreground()
        withTimeout(5000) { app.state.first { it.release == release } }
        assertTrue(app.check().await())
        assertEquals(release, queued)
        assertFalse(app.backgroundDownload())
        assertEquals(0, downloads.get())
        assertTrue(app.request(release, allowMetered = true).await())
        assertEquals(UpdateStage.Ready, app.state.value.stage)
        assertEquals(1, downloads.get())
        offline = true
        val restarted = controller()
        assertFalse(restarted.check().await())
        assertEquals(UpdateStage.Ready, restarted.state.value.stage)
        val apk = requireNotNull(restarted.forInstaller(release))
        assertTrue(apk.isFile)
        assertNull(queued)
        val upgraded = controller(36)
        upgraded.check().await()
        assertNull(upgraded.state.value.release)
        assertFalse(apk.exists())
    }

    @Test
    fun automaticFetchDoesNotRepeatOnEachResumeAndAnOfflineCheckKeepsReadyState() = runBlocking {
        free = true
        val app = controller()
        app.foreground()
        withTimeout(5000) { app.state.first { it.stage == UpdateStage.Ready } }
        app.foreground()
        app.check().await()
        app.backgroundDownload()
        offline = true
        assertFalse(app.check().await())
        assertTrue(app.forInstaller(release)?.isFile == true)
        assertEquals(1, downloads.get())
        offline = false
        latest = null
        assertTrue(app.check().await())
        assertNull(app.forInstaller(release))
        assertNull(app.state.value.release)
    }

    @Test
    fun overlappingWakeAndHourlyTriggerShareOnlyThePendingNetworkCall() = runBlocking {
        val started = CountDownLatch(1)
        val allow = CountDownLatch(1)
        val calls = AtomicInteger()
        val app = controller(beforeLookup = {
            calls.incrementAndGet()
            started.countDown()
            check(allow.await(5, TimeUnit.SECONDS))
        })
        val first = app.check()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertSame(first, app.check())
        allow.countDown()
        assertTrue(first.await())
        assertTrue(app.check().await())
        assertEquals(2, calls.get())
    }

    @Test
    fun restoringConnectivityDuringAFailedWakeChecksAgainWithoutAnHourOfWaiting() = runBlocking {
        val started = CountDownLatch(1)
        val allowFailure = CountDownLatch(1)
        val lookups = AtomicInteger()
        free = true
        val app = controller(beforeLookup = {
            if (lookups.incrementAndGet() == 1) {
                started.countDown()
                check(allowFailure.await(5, TimeUnit.SECONDS))
                throw IOException("Old network disconnected")
            }
        })
        app.foreground()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        app.foreground(reconnected = true)
        allowFailure.countDown()
        withTimeout(5000) { app.state.first { it.stage == UpdateStage.Ready } }
        assertEquals(2, lookups.get())
        assertEquals(1, downloads.get())
    }

    @Test
    fun aSlowOldTransferCannotTakeOverOrInstallAfterANewerRelease() = runBlocking {
        val started = CountDownLatch(1)
        val allow = CountDownLatch(1)
        val app = controller(beforeDownload = {
            started.countDown()
            check(allow.await(5, TimeUnit.SECONDS))
        })
        assertTrue(app.check().await())
        val first = app.request(release, allowMetered = true)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val newer = build(37)
        latest = newer
        assertTrue(app.check().await())
        allow.countDown()
        assertFalse(first.await())
        assertEquals(newer, app.state.value.release)
        assertEquals(UpdateStage.Available, app.state.value.stage)
        assertNull(app.forInstaller(release))
        free = true
        assertTrue(app.backgroundDownload())
        assertEquals(UpdateStage.Ready, app.state.value.stage)
        assertNull(app.forInstaller(release))
    }
}
