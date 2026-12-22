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
    private val schedules = AtomicInteger()
    @Volatile private var latest: ClientRelease? = release
    @Volatile private var offline = false
    @Volatile private var free = false
    @Volatile private var queued: ClientRelease? = null

    private fun build(code: Int) = ClientRelease(
        requireNotNull(StableBuild.from("v1.0.4-$code")), data.size.toLong(), data.toByteString().sha256().hex(), "版本更新",
    )

    private fun controller(
        installed: Long = 35,
        auto: Boolean = true,
        journal: UpdateJournal? = null,
        save: (Boolean) -> Unit = {},
        cancel: () -> Unit = {},
        beforeLookup: () -> Unit = {},
        accepted: () -> Boolean = { true },
        beforeDownload: () -> Unit = {},
    ): AppUpdates {
        val store = AppUpdateStore(folder.root, { item, _, _ ->
            downloads.incrementAndGet()
            beforeDownload()
            Response.Builder().request(Request.Builder().url(item.apkUrl).build())
                .protocol(Protocol.HTTP_1_1).code(200).message("ok").body(data.toResponseBody()).build()
        }) { _, _ -> accepted() }
        return AppUpdates(
            scope, installed,
            ReleaseLookup { _, _, _ ->
                beforeLookup()
                if (offline) throw IOException()
                latest
            },
            store, { free }, { queued = it; schedules.incrementAndGet() }, initialAutomatic = auto,
            persistAutomatic = save, cancelDownloadJob = cancel, journal = journal,
        )
    }

    @Test
    fun skipVersionsAndRecheckIntactPackageOfflineWithoutDownloadingTwice() = runBlocking {
        latest = build(39)
        free = true
        val old = controller(36, accepted = { throw UpdateFailure(UpdateIssue.Archive) })
        old.foreground()
        withTimeout(5000) { old.state.first { it.stage == UpdateStage.Recheck } }
        assertNull(old.forInstaller(latest!!))
        assertTrue(old.backgroundDownload())
        assertTrue(old.check().await())
        assertNull(queued)
        free = false
        offline = true
        val restored = controller(36)
        assertFalse(restored.check().await())
        assertEquals(UpdateStage.Recheck, restored.state.value.stage)
        assertTrue(restored.request(latest!!, false).await())
        assertTrue(restored.forInstaller(latest!!)?.isFile == true)
        assertEquals(1, downloads.get())
    }

    @Test
    fun failedJobPausesAcrossWakeRestartAndConcurrentTapsUntilExplicitRetry() = runBlocking {
        free = true
        val start = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val old = controller {
            start.countDown()
            finish.await(5, TimeUnit.SECONDS)
            throw IOException()
        }
        old.check().await()
        val first = old.request(release, false)
        assertTrue(start.await(5, TimeUnit.SECONDS))
        assertSame(first, old.request(release, false))
        finish.countDown()
        assertFalse(first.await())
        assertTrue(old.backgroundDownload())
        val restored = controller()
        restored.check().await()
        assertEquals(UpdateStage.Retry, restored.state.value.stage)
        assertTrue(restored.backgroundDownload())
        assertEquals(1, downloads.get())
        assertTrue(restored.request(release, false).await())
        assertEquals(2, downloads.get())
    }

    @Test
    fun defaultChecksOnWakeAndHourlyButOnlyDownloadsWhenAsked() = runBlocking {
        free = true
        var clears = 0
        val app = controller(auto = false, cancel = { clears++ })
        assertFalse(app.automatic.value)
        assertEquals(1, clears)
        app.foreground()
        withTimeout(5000) { app.state.first { it.release == release } }
        assertTrue(app.check(automatic = true).await())
        val newer = build(39)
        latest = newer
        assertTrue(app.check(automatic = true).await())
        assertEquals(newer, app.state.value.release)
        assertTrue(schedules.get() >= 1)
        assertNull(queued)
        latest = build(40)
        app.foreground(reconnected = true)
        withTimeout(5000) { app.state.first { it.release == latest } }
        assertTrue(app.check().await())
        assertNull(queued)
        assertTrue(app.backgroundDownload())
        assertEquals(0, downloads.get())
        assertTrue(app.request(latest!!, false).await())
        assertEquals(1, downloads.get())
        assertTrue(app.forInstaller(latest!!)?.isFile == true)
    }

    @Test
    fun onlyTheDownloadJobRequiresOptIn() {
        assertTrue(AndroidUpdates.canRun(AndroidUpdates.Hourly, false))
        assertTrue(AndroidUpdates.canRun(AndroidUpdates.Hourly, true))
        assertFalse(AndroidUpdates.canRun(AndroidUpdates.Fetch, false))
        assertTrue(AndroidUpdates.canRun(AndroidUpdates.Fetch, true))
        assertFalse(AndroidUpdates.canRun(-1, true))
    }

    @Test
    fun updateEligibilitySupportsPrimaryArm64AndX8664AndRejectsUnsupportedAbis() {
        assertEquals(
            ReleaseAbi.ARM64,
            AndroidUpdates.resolveReleaseAbi(arrayOf("arm64-v8a", "armeabi-v7a")),
        )
        assertEquals(
            ReleaseAbi.X86_64,
            AndroidUpdates.resolveReleaseAbi(arrayOf("x86_64", "x86")),
        )
        // Primary ABI wins on x86_64 devices with ARM translation (e.g., Chromebooks/emulators).
        assertEquals(
            ReleaseAbi.X86_64,
            AndroidUpdates.resolveReleaseAbi(arrayOf("x86_64", "arm64-v8a", "x86")),
        )
        assertEquals(
            ReleaseAbi.ARM64,
            AndroidUpdates.resolveReleaseAbi(arrayOf("arm64-v8a", "x86_64")),
        )
        assertNull(AndroidUpdates.resolveReleaseAbi(arrayOf("armeabi-v7a", "armeabi")))
        assertNull(AndroidUpdates.resolveReleaseAbi(arrayOf("x86")))
        assertNull(AndroidUpdates.resolveReleaseAbi(emptyArray()))

        assertTrue(
            AndroidUpdates.isUpdateEligible(
                buildType = "release",
                packageName = "app.hermes.android",
                supportedAbis = arrayOf("arm64-v8a"),
                repository = ClientProject,
            ),
        )
        assertTrue(
            AndroidUpdates.isUpdateEligible(
                buildType = "release",
                packageName = "app.hermes.android",
                supportedAbis = arrayOf("x86_64", "x86"),
                repository = ClientProject,
            ),
        )
        assertFalse(
            AndroidUpdates.isUpdateEligible(
                buildType = "debug",
                packageName = "app.hermes.android",
                supportedAbis = arrayOf("x86_64"),
                repository = ClientProject,
            ),
        )
        assertFalse(
            AndroidUpdates.isUpdateEligible(
                buildType = "release",
                packageName = "app.hermes.android.debug",
                supportedAbis = arrayOf("arm64-v8a"),
                repository = ClientProject,
            ),
        )
        assertFalse(
            AndroidUpdates.isUpdateEligible(
                buildType = "release",
                packageName = "app.hermes.android",
                supportedAbis = arrayOf("armeabi-v7a"),
                repository = ClientProject,
            ),
        )
        assertFalse(
            AndroidUpdates.isUpdateEligible(
                buildType = "release",
                packageName = "app.hermes.android",
                supportedAbis = arrayOf("x86_64"),
                repository = "https://github.com/other/repo",
            ),
        )
    }

    @Test
    fun turningOffDuringDiscoveryKeepsTheResultAndHourlyJobWithoutDownloading() = runBlocking {
        free = true
        val start = CountDownLatch(1)
        val releaseLookup = CountDownLatch(1)
        val changes = mutableListOf<Boolean>()
        val app = controller(auto = false, save = { changes += it }, beforeLookup = {
            start.countDown()
            check(releaseLookup.await(5, TimeUnit.SECONDS))
        })
        app.setAutomatic(true)
        val check = app.check(automatic = true)
        assertTrue(start.await(5, TimeUnit.SECONDS))
        app.setAutomatic(false)
        releaseLookup.countDown()
        assertTrue(check.await())
        assertEquals(listOf(true, false), changes)
        assertEquals(release, app.state.value.release)
        assertEquals(1, schedules.get())
        assertNull(queued)
        assertEquals(0, downloads.get())
        assertTrue(app.check().await())
        assertNull(queued)
    }

    @Test
    fun enablingPreparesTheOfferAndTurningOffPreservesItEvenAfterOfflineRestart() = runBlocking {
        free = true
        val app = controller(auto = false)
        assertTrue(app.check(automatic = true).await())
        assertEquals(0, downloads.get())
        app.setAutomatic(true)
        withTimeout(5000) { app.state.first { it.stage == UpdateStage.Ready } }
        app.setAutomatic(false)
        assertTrue(app.forInstaller(release)?.isFile == true)
        offline = true
        val restored = controller(auto = false)
        assertFalse(restored.check(automatic = true).await())
        assertEquals(release, restored.state.value.release)
        assertEquals(UpdateStage.Ready, restored.state.value.stage)
        assertTrue(restored.forInstaller(release)?.isFile == true)
        assertNull(queued)
        assertEquals(1, downloads.get())
    }

    @Test
    fun delayedDownloadRechecksEvenWhenTheAppProcessSurvived() = runBlocking {
        val app = controller()
        assertTrue(app.check().await())
        assertEquals(release, queued)
        latest = build(40)
        free = true
        assertTrue(app.backgroundDownload())
        assertEquals(latest, app.state.value.release)
        assertTrue(app.forInstaller(latest!!)?.isFile == true)
        assertEquals(1, downloads.get())
    }

    @Test
    fun persistedDownloadChecksLatestBeforeSpendingDataAndKeepsTheOfflineNotice() = runBlocking {
        assertTrue(controller().check().await())
        assertEquals(release, queued)
        free = true
        offline = true
        val restored = controller()
        assertTrue(restored.backgroundDownload())
        assertEquals(release, restored.state.value.release)
        assertNull(queued)
        assertEquals(0, downloads.get())
        latest = build(40)
        offline = false
        val fresh = controller()
        assertTrue(fresh.backgroundDownload())
        assertEquals(latest, fresh.state.value.release)
        assertTrue(fresh.forInstaller(latest!!)?.isFile == true)
        assertEquals(1, downloads.get())
    }

    @Test
    fun offlineReadyPackageSurvivesUntilOneSharedWakeDiscoversTheNewRelease() = runBlocking {
        free = true
        val old = controller(auto = false)
        assertTrue(old.check().await())
        assertTrue(old.request(release, false).await())
        offline = true
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        val app = controller(auto = false, beforeLookup = {
            if (calls.incrementAndGet() == 2) {
                started.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
            }
        })
        assertFalse(app.check(automatic = true).await())
        assertEquals(UpdateStage.Ready, app.state.value.stage)
        assertEquals(release, app.state.value.release)

        offline = false
        latest = build(41)
        app.foreground(reconnected = true)
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val inFlight = app.check(automatic = true)
        repeat(4) {
            app.foreground()
            assertSame(inFlight, app.check(automatic = true))
        }
        assertEquals(UpdateStage.Ready, app.state.value.stage)
        finish.countDown()
        assertTrue(inFlight.await())
        assertEquals(2, calls.get())
        assertNull(app.forInstaller(release))
        assertEquals(latest, app.state.value.release)
        assertEquals(UpdateStage.Available, app.state.value.stage)
        assertNull(queued)
        assertTrue(app.backgroundDownload())
        assertEquals(1, downloads.get())
    }

    @Test
    fun autoTransferStopsOnOptOutAndManualRetryRemainsAvailable() = runBlocking {
        val start = CountDownLatch(1)
        val finish = CountDownLatch(1)
        free = true
        val app = controller {
            start.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
        }
        app.foreground()
        assertTrue(start.await(5, TimeUnit.SECONDS))
        app.setAutomatic(false)
        finish.countDown()
        withTimeout(5000) { app.state.first { it.release == release && it.stage == UpdateStage.Available } }
        assertTrue(app.backgroundDownload())
        assertEquals(1, downloads.get())
        assertTrue(app.request(release, false).await())
        assertEquals(UpdateStage.Ready, app.state.value.stage)
    }

    @Test
    fun explicitDownloadSurvivesSwitchingToManual() = runBlocking {
        val start = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val app = controller {
            start.countDown()
            check(finish.await(5, TimeUnit.SECONDS))
        }
        assertTrue(app.check().await())
        val manual = app.request(release, true)
        assertTrue(start.await(5, TimeUnit.SECONDS))
        app.setAutomatic(false)
        finish.countDown()
        assertTrue(manual.await())
        assertEquals(UpdateStage.Ready, app.state.value.stage)
    }

    @Test
    fun damagedReadyFileOnColdStartPausesInsteadOfSilentlyStartingAgain() = runBlocking {
        val log = folder.newFile("test-events")
        val app = controller(auto = false)
        assertTrue(app.check().await())
        assertTrue(app.request(release, true).await())
        requireNotNull(app.forInstaller(release)).writeBytes(ByteArray(data.size))
        free = true
        val restarted = controller(journal = UpdateJournal(log, 35))
        assertTrue(restarted.check(automatic = true).await())
        assertEquals(UpdateStage.Retry, restarted.state.value.stage)
        assertEquals(UpdateIssue.Digest, restarted.state.value.issue)
        assertTrue(restarted.backgroundDownload())
        assertNull(queued)
        assertEquals(1, downloads.get())
        val report = UpdateJournal(log, 36).report()
        assertTrue(report.contains("恢复更新") && report.contains("[Digest]"))
        assertTrue(report.contains(release.sha256) && report.contains("实际SHA256"))
    }

    @Test
    fun failuresIncludeOriginAndNeverInstallAnUnverifiedPackage() = runBlocking {
        val journal = UpdateJournal(folder.newFile(), 35)
        val app = controller(auto = false, journal = journal, accepted = { throw UpdateFailure(UpdateIssue.Archive) })
        app.check().await()
        assertFalse(app.request(release, true).await())
        assertEquals(UpdateStage.Recheck, app.state.value.stage)
        assertFalse(app.request(release, false).await())
        assertNull(app.forInstaller(release))
        val report = journal.report()
        assertTrue(report.contains("手动下载  系统无法解析安装包"))
        assertTrue(report.contains("复查安装包  系统无法解析安装包"))
        assertTrue(report.contains("35 → 36"))
        assertEquals(1, downloads.get())
    }

    @Test
    fun recheckCannotSpendDataEvenIfAndroidReclaimsTheFileBeforeTheTap() = runBlocking {
        free = true
        val app = controller(auto = false, accepted = { throw UpdateFailure(UpdateIssue.Archive) })
        assertTrue(app.check().await())
        assertFalse(app.request(release, true).await())
        val restored = controller(auto = false)
        assertTrue(restored.check().await())
        assertEquals(UpdateIssue.Archive, restored.state.value.issue)
        assertEquals(UpdateStage.Recheck, restored.state.value.stage)
        assertTrue(folder.root.resolve("${release.fileId}.part.apk").delete())
        assertFalse(restored.request(release, false).await())
        assertEquals(UpdateIssue.Missing, restored.state.value.issue)
        assertEquals(UpdateStage.Retry, restored.state.value.stage)
        assertEquals(1, downloads.get())
        assertTrue(restored.request(release, true).await())
        assertNull(restored.state.value.issue)
        assertEquals(UpdateStage.Ready, restored.state.value.stage)
    }

    @Test
    fun aLegacyPauseMustStillBlockAutomaticRetryAfterUpgrade() = runBlocking {
        val legacy = controller(auto = false)
        assertTrue(legacy.check().await())
        folder.root.resolve("paused").writeText(release.fileId)
        free = true
        val restored = controller(auto = true)
        assertTrue(restored.check(automatic = true).await())
        assertTrue(restored.backgroundDownload())
        assertEquals(UpdateStage.Retry, restored.state.value.stage)
        assertEquals(0, downloads.get())
        assertTrue(restored.request(release, false).await())
        assertEquals(1, downloads.get())
        assertNull(restored.state.value.issue)
    }

    @Test
    fun wrongSignerIsNeverRetriedUntilADifferentPackageArrives() = runBlocking {
        free = true
        val bad = controller(auto = false, accepted = { false })
        assertTrue(bad.check().await())
        assertFalse(bad.request(release, true).await())
        assertEquals(UpdateStage.Blocked, bad.state.value.stage)
        assertEquals(UpdateIssue.Signer, bad.state.value.issue)
        assertFalse(folder.root.resolve("${release.fileId}.part.apk").exists())
        val restored = controller()
        assertTrue(restored.check().await())
        assertEquals(UpdateStage.Blocked, restored.state.value.stage)
        assertTrue(restored.backgroundDownload())
        assertFalse(restored.request(release, true).await())
        assertEquals(1, downloads.get())
        val fixed = build(38)
        latest = fixed
        assertTrue(restored.check().await())
        assertTrue(restored.backgroundDownload())
        assertTrue(restored.forInstaller(fixed)?.isFile == true)
        assertEquals(2, downloads.get())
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
