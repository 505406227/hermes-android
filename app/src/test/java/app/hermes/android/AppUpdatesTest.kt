package app.hermes.android

import android.content.pm.PackageInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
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
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AppUpdatesTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val data = "apk".encodeToByteArray()
    private val release = build(36)
    private val downloads = AtomicInteger()
    private val schedules = AtomicInteger()

    @Volatile
    private var latest: ClientRelease? = release

    @Volatile
    private var offline = false

    @Volatile
    private var free = false

    @Volatile
    private var queued: ClientRelease? = null

    private fun build(code: Int) =
        ClientRelease(
            requireNotNull(StableBuild.from("v1.0.4-$code")),
            data.size.toLong(),
            data.toByteString().sha256().hex(),
            "版本更新",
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
        val store =
            AppUpdateStore(folder.root, { item, _, _ ->
                downloads.incrementAndGet()
                beforeDownload()
                Response
                    .Builder()
                    .request(Request.Builder().url(item.apkUrl).build())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("ok")
                    .body(data.toResponseBody())
                    .build()
            }) { _, _ -> accepted() }
        return AppUpdates(
            scope,
            installed,
            ReleaseLookup { _, _, _ ->
                beforeLookup()
                if (offline) throw IOException()
                latest
            },
            store,
            { free },
            {
                queued = it
                schedules.incrementAndGet()
            },
            initialAutomatic = auto,
            persistAutomatic = save,
            cancelDownloadJob = cancel,
            journal = journal,
        )
    }

    @Test
    fun skipVersionsAndRecheckIntactPackageOfflineWithoutDownloadingTwice() =
        runBlocking {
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
    fun failedJobPausesAcrossWakeRestartAndConcurrentTapsUntilExplicitRetry() =
        runBlocking {
            free = true
            val start = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val old =
                controller {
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
    fun defaultChecksOnWakeAndHourlyButOnlyDownloadsWhenAsked() =
        runBlocking {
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
    fun turningOffDuringDiscoveryKeepsTheResultAndHourlyJobWithoutDownloading() =
        runBlocking {
            free = true
            val start = CountDownLatch(1)
            val releaseLookup = CountDownLatch(1)
            val changes = mutableListOf<Boolean>()
            val app =
                controller(auto = false, save = { changes += it }, beforeLookup = {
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
    fun enablingPreparesTheOfferAndTurningOffPreservesItEvenAfterOfflineRestart() =
        runBlocking {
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
    fun delayedDownloadRechecksEvenWhenTheAppProcessSurvived() =
        runBlocking {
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
    fun persistedDownloadChecksLatestBeforeSpendingDataAndKeepsTheOfflineNotice() =
        runBlocking {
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
    fun offlineReadyPackageSurvivesUntilOneSharedWakeDiscoversTheNewRelease() =
        runBlocking {
            free = true
            val old = controller(auto = false)
            assertTrue(old.check().await())
            assertTrue(old.request(release, false).await())
            offline = true
            val started = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val calls = AtomicInteger()
            val app =
                controller(auto = false, beforeLookup = {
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
    fun autoTransferStopsOnOptOutAndManualRetryRemainsAvailable() =
        runBlocking {
            val start = CountDownLatch(1)
            val finish = CountDownLatch(1)
            free = true
            val app =
                controller {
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
    fun explicitDownloadSurvivesSwitchingToManual() =
        runBlocking {
            val start = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val app =
                controller {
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
    fun damagedReadyFileOnColdStartPausesInsteadOfSilentlyStartingAgain() =
        runBlocking {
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
    fun failuresIncludeOriginAndNeverInstallAnUnverifiedPackage() =
        runBlocking {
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
    fun recheckCannotSpendDataEvenIfAndroidReclaimsTheFileBeforeTheTap() =
        runBlocking {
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
    fun aLegacyPauseMustStillBlockAutomaticRetryAfterUpgrade() =
        runBlocking {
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
    fun wrongSignerIsNeverRetriedUntilADifferentPackageArrives() =
        runBlocking {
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

    @Test
    fun userPausePersistsPerFileIdAcrossRestartAndNewerReleaseClearsIt() =
        runBlocking {
            free = true
            val start = CountDownLatch(1)
            val block = CountDownLatch(1)
            val app =
                controller(auto = true, beforeDownload = {
                    start.countDown()
                    check(block.await(5, TimeUnit.SECONDS))
                })
            assertTrue(app.check().await())
            val first = app.request(release, allowMetered = true)
            assertTrue(start.await(5, TimeUnit.SECONDS))
            app.pauseManualDownload(release.fileId)
            block.countDown()
            assertFalse(first.await())
            assertEquals(UpdateStage.Paused, app.state.value.stage)
            assertEquals(1, downloads.get())

            // Cold restart + foreground + backgroundDownload + setAutomatic(true) issue 0 downloads.
            val restarted = controller(auto = false)
            assertTrue(restarted.check().await())
            assertEquals(UpdateStage.Paused, restarted.state.value.stage)
            restarted.setAutomatic(true)
            assertTrue(restarted.backgroundDownload())
            restarted.foreground(reconnected = true)
            assertEquals(1, downloads.get())

            // Explicit manual request resumes and clears pause.
            val resumed = controller(auto = true)
            assertTrue(resumed.check().await())
            assertEquals(UpdateStage.Paused, resumed.state.value.stage)
            assertTrue(resumed.request(release, allowMetered = true).await())
            assertEquals(UpdateStage.Ready, resumed.state.value.stage)
            assertEquals(2, downloads.get())

            // Pause on old fileId does NOT block a newer fileId.
            val pausedOld = controller(auto = true)
            assertTrue(pausedOld.check().await())
            val oldStore = AppUpdateStore(folder.root, { _, _, _ -> error("unused") }) { _, _ -> true }
            oldStore.markUserPaused(release)
            val newer = build(42)
            latest = newer
            val withNewer = controller(auto = true)
            assertTrue(withNewer.check().await())
            assertEquals(newer, withNewer.state.value.release)
            assertEquals(UpdateStage.Available, withNewer.state.value.stage)
            assertFalse(oldStore.isUserPaused(newer))
        }

    @Test
    fun installStatusMatchingRejectsStaleSessionAndFileIdAndSurvivesRecreate() =
        runBlocking {
            val pkgA = build(36)
            val pkgB = build(37)
            var persisted: ActiveInstallSession? = null
            val first =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> pkgB },
                    store =
                        AppUpdateStore(folder.root, { item, _, _ ->
                            Response
                                .Builder()
                                .request(Request.Builder().url(item.apkUrl).build())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("ok")
                                .body(data.toResponseBody())
                                .build()
                        }) { _, _ -> true },
                    unmetered = { true },
                    schedule = {},
                    initialActiveInstallSession = persisted,
                    persistActiveInstallSession = { persisted = it },
                )
            assertTrue(first.check().await())
            first.recordActiveInstallSession(sessionId = 2, fileId = pkgB.fileId)
            assertEquals(ActiveInstallSession(2, pkgB.fileId), persisted)

            // Simulate process recreate with persisted ActiveInstallSession.
            val recreated =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> pkgB },
                    store =
                        AppUpdateStore(folder.root, { item, _, _ ->
                            Response
                                .Builder()
                                .request(Request.Builder().url(item.apkUrl).build())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("ok")
                                .body(data.toResponseBody())
                                .build()
                        }) { _, _ -> true },
                    unmetered = { true },
                    schedule = {},
                    initialActiveInstallSession = persisted,
                    persistActiveInstallSession = { persisted = it },
                )
            assertTrue(recreated.check().await())
            var pendingLaunched = 0
            var cancelledNotif = 0

            // Stale fileId A (even with matching sessionId) ignored.
            assertFalse(
                AndroidUpdates.dispatchInstallStatusValues(
                    action = AndroidUpdates.ACTION_INSTALL_STATUS,
                    sessionId = 2,
                    fileId = pkgA.fileId,
                    status = PackageInstaller.STATUS_PENDING_USER_ACTION,
                    statusMessage = null,
                    updates = recreated,
                    onPendingUserAction = {
                        pendingLaunched++
                        true
                    },
                    cancelInstallNotification = { cancelledNotif++ },
                ),
            )
            // Stale sessionId 1 with matching fileId B ignored.
            assertFalse(
                AndroidUpdates.dispatchInstallStatusValues(
                    action = AndroidUpdates.ACTION_INSTALL_STATUS,
                    sessionId = 1,
                    fileId = pkgB.fileId,
                    status = PackageInstaller.STATUS_FAILURE_ABORTED,
                    statusMessage = null,
                    updates = recreated,
                    onPendingUserAction = {
                        pendingLaunched++
                        true
                    },
                    cancelInstallNotification = { cancelledNotif++ },
                ),
            )
            assertEquals(0, pendingLaunched)
            assertEquals(0, cancelledNotif)
            assertNull(recreated.state.value.installError)
            assertEquals(ActiveInstallSession(2, pkgB.fileId), recreated.activeInstallSession())

            // Matching sessionId 2 + fileId B is handled and clears persisted session on terminal status.
            assertTrue(
                AndroidUpdates.dispatchInstallStatusValues(
                    action = AndroidUpdates.ACTION_INSTALL_STATUS,
                    sessionId = 2,
                    fileId = pkgB.fileId,
                    status = PackageInstaller.STATUS_FAILURE_ABORTED,
                    statusMessage = null,
                    updates = recreated,
                    onPendingUserAction = {
                        pendingLaunched++
                        true
                    },
                    cancelInstallNotification = { cancelledNotif++ },
                ),
            )
            assertEquals(1, cancelledNotif)
            assertEquals("已取消安装", recreated.state.value.installError)
            assertNull(persisted)
        }

    @Test
    fun downgradeIsIgnoredAndWithdrawnIsDistinctFromOffline() =
        runBlocking {
            // Downgrade (code <= installed) is never recommended.
            latest = build(34)
            val noDowngrade = controller(installed = 35, auto = false)
            assertTrue(noDowngrade.check().await())
            assertNull(noDowngrade.state.value.release)

            // Seed a valid Ready APK for release (v1.0.4-36) with an active install session.
            latest = release
            free = true
            val seeder = controller(installed = 35, auto = false)
            assertTrue(seeder.check().await())
            assertTrue(seeder.request(release, allowMetered = true).await())
            assertEquals(UpdateStage.Ready, seeder.state.value.stage)
            val readyApk = requireNotNull(seeder.forInstaller(release))
            assertTrue(readyApk.isFile)
            var abandonedSession: Int? = null
            var persistedSession: ActiveInstallSession? = ActiveInstallSession(7, release.fileId)

            fun makeApp(feed: ReleaseLookup): AppUpdates =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = feed,
                    store =
                        AppUpdateStore(folder.root, { item, _, _ ->
                            Response
                                .Builder()
                                .request(Request.Builder().url(item.apkUrl).build())
                                .protocol(Protocol.HTTP_1_1)
                                .code(410)
                                .message("Gone")
                                .body(ByteArray(0).toResponseBody())
                                .build()
                        }) { _, _ -> true },
                    unmetered = { true },
                    schedule = {},
                    initialActiveInstallSession = persistedSession,
                    persistActiveInstallSession = { persistedSession = it },
                    abandonInstallSession = { id, _ -> abandonedSession = id },
                )

            // L4 / H1: /releases/latest 404 (tag = null) must NOT wipe valid Ready APK.
            val latest404 = makeApp(ReleaseLookup { _, _, _ -> throw UpdateFailure(UpdateIssue.Withdrawn, http = 404) })
            assertFalse(latest404.check().await())
            assertEquals(UpdateStage.Ready, latest404.state.value.stage)
            assertNull(latest404.state.value.issue)
            assertTrue(readyApk.isFile)
            assertEquals(ActiveInstallSession(7, release.fileId), persistedSession)

            // H1: newer pointer tag 404 (v1.0.4-99) must NOT pause/delete valid cached release (v1.0.4-36).
            val newerTag404 =
                makeApp(ReleaseLookup { _, _, _ -> throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = "v1.0.4-99") })
            assertFalse(newerTag404.check().await())
            assertEquals(UpdateStage.Ready, newerTag404.state.value.stage)
            assertNull(newerTag404.state.value.issue)
            assertTrue(readyApk.isFile)
            assertNull(abandonedSession)
            assertEquals(ActiveInstallSession(7, release.fileId), persistedSession)

            // H1: matching tag 404 marks release Blocked/Withdrawn, deletes APK, clears & abandons OS session.
            val matchingTag404 =
                makeApp(ReleaseLookup { _, _, _ -> throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = release.build.tag) })
            assertFalse(matchingTag404.check().await())
            assertEquals(UpdateStage.Blocked, matchingTag404.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, matchingTag404.state.value.issue)
            assertFalse(readyApk.exists())
            assertNull(persistedSession)
            assertEquals(7, abandonedSession)

            // Persisted Withdrawn survives restart.
            offline = true
            val restartedWithdrawn = controller(installed = 35, auto = false)
            assertFalse(restartedWithdrawn.check().await())
            assertEquals(UpdateStage.Blocked, restartedWithdrawn.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, restartedWithdrawn.state.value.issue)

            // H1: automatic check must NOT clear Withdrawn; manual check clears back to Available (not Ready).
            val recovered = makeApp(ReleaseLookup { _, _, _ -> release })
            assertTrue(recovered.check(automatic = true).await())
            assertEquals(UpdateStage.Blocked, recovered.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, recovered.state.value.issue)
            assertTrue(recovered.check(automatic = false).await())
            assertEquals(UpdateStage.Available, recovered.state.value.stage)
            assertNull(recovered.state.value.issue)

            // Offline IOException on a separate Available cache does NOT mark it Withdrawn.
            val otherRoot = folder.newFolder("offline-only")
            val otherStore =
                AppUpdateStore(otherRoot, { item, _, _ ->
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            offline = false
            val onlineSeed =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> release },
                    store = otherStore,
                    unmetered = { false },
                    schedule = {},
                )
            assertTrue(onlineSeed.check().await())
            offline = true
            val offlineApp =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> throw IOException("offline") },
                    store = otherStore,
                    unmetered = { false },
                    schedule = {},
                )
            assertFalse(offlineApp.check().await())
            assertEquals(UpdateStage.Available, offlineApp.state.value.stage)
            assertNull(offlineApp.state.value.issue)
        }

    @Test
    fun pauseWithoutActiveTransferDoesNotOverwriteRetryRecheckOrLowSpace() =
        runBlocking {
            // Seed Retry state.
            val retryRoot = folder.newFolder("retry-guard")
            val retryStore =
                AppUpdateStore(retryRoot, { _, _, _ -> throw IOException("boom") }) { _, _ -> true }
            val retryApp =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> release },
                    store = retryStore,
                    unmetered = { true },
                    schedule = {},
                )
            assertTrue(retryApp.check().await())
            assertFalse(retryApp.request(release, allowMetered = true).await())
            assertEquals(UpdateStage.Retry, retryApp.state.value.stage)
            retryApp.pauseManualDownload(release.fileId)
            kotlinx.coroutines.delay(50L)
            assertEquals(UpdateStage.Retry, retryApp.state.value.stage)
            assertFalse(retryStore.isUserPaused(release))
        }

    @Test
    fun withdrawnSameVersionDifferentBuildStopsDownloadAndCopyAndBlocksLateAOverwritingB() =
        runBlocking {
            // Same versionName ("1.0.4"), different build (36 vs 37).
            val pkgA = build(36)
            val pkgB = build(37)
            assertEquals(pkgA.version, pkgB.version)
            val abandoned = mutableListOf<Pair<Int, String>>()
            var persisted: ActiveInstallSession? = null
            val dlEntered = CountDownLatch(1)
            val dlRelease = CountDownLatch(1)
            var feedResult: () -> ClientRelease? = { pkgA }
            val appStore =
                AppUpdateStore(folder.newFolder("withdraw-lifecycle"), { item, _, _ ->
                    dlEntered.countDown()
                    dlRelease.await(5, TimeUnit.SECONDS)
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            val updates =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> feedResult() },
                    store = appStore,
                    unmetered = { true },
                    schedule = {},
                    initialActiveInstallSession = persisted,
                    persistActiveInstallSession = { persisted = it },
                    abandonInstallSession = { sid, fid -> abandoned += sid to fid },
                )
            assertTrue(updates.check().await())
            updates.markPendingInstallAfterPermission(pkgA.fileId)
            val copyHandle =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> pkgA },
                    store = appStore,
                    unmetered = { true },
                    schedule = {},
                )
            assertTrue(copyHandle.check().await())
            val dlJob = copyHandle.request(pkgA, allowMetered = true)
            assertTrue(dlEntered.await(5, TimeUnit.SECONDS))
            dlRelease.countDown()
            assertTrue(dlJob.await())
            val readyWait = withTimeout(5_000L) { copyHandle.state.first { it.stage == UpdateStage.Ready } }
            assertEquals(UpdateStage.Ready, readyWait.stage)
            val op = requireNotNull(copyHandle.beginInstallSessionCopy(sessionId = 10, fileId = pkgA.fileId))
            assertTrue(copyHandle.canCommitInstallSession(10, pkgA.fileId))
            copyHandle.markPendingInstallAfterPermission(pkgA.fileId)

            // Confirm late HTTP 200 download finishing after withdrawal of same fileId NEVER flips back to Ready.
            val lateEntered = CountDownLatch(1)
            val lateRelease = CountDownLatch(1)
            var lateFeed: () -> ClientRelease? = { pkgA }
            val lateStore =
                AppUpdateStore(folder.newFolder("late-200-after-withdraw"), { item, _, _ ->
                    lateEntered.countDown()
                    lateRelease.await(5, TimeUnit.SECONDS)
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            val lateUpdates =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> lateFeed() },
                    store = lateStore,
                    unmetered = { true },
                    schedule = {},
                )
            assertTrue(lateUpdates.check().await())
            val lateDl = lateUpdates.request(pkgA, allowMetered = true)
            assertTrue(lateEntered.await(5, TimeUnit.SECONDS))
            lateFeed = { throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = pkgA.build.tag) }
            assertFalse(lateUpdates.check().await())
            lateRelease.countDown()
            assertFalse(lateDl.await())
            assertEquals(UpdateStage.Blocked, lateUpdates.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, lateUpdates.state.value.issue)
            assertNull(lateUpdates.forInstaller(pkgA))

            // #1102: Offline rebuild from the exact same directory after late download cleanup MUST stay Blocked/Withdrawn.
            val offlineRebuild =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> throw IOException("offline") },
                    store = lateStore,
                    unmetered = { false },
                    schedule = {},
                )
            assertFalse(offlineRebuild.check(automatic = true).await())
            assertEquals(UpdateStage.Blocked, offlineRebuild.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, offlineRebuild.state.value.issue)
            assertTrue(offlineRebuild.isWithdrawn(pkgA.fileId))

            // #1102: Discovering newer pkgB while pkgA has a pending install confirmation explicitly cancels A's notification.
            val supersededAbandoned = mutableListOf<Pair<Int, String>>()
            val supersedeRoot = folder.newFolder("supersede-notif")
            val supersedeStore =
                AppUpdateStore(supersedeRoot, { item, _, _ ->
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            var supersedeFeed: () -> ClientRelease? = { pkgA }
            val supersedeUpdates =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> supersedeFeed() },
                    store = supersedeStore,
                    unmetered = { true },
                    schedule = {},
                    abandonInstallSession = { sid, fid -> supersededAbandoned += sid to fid },
                )
            assertTrue(supersedeUpdates.check().await())
            supersedeUpdates.recordActiveInstallSession(sessionId = 30, fileId = pkgA.fileId)
            supersedeFeed = { pkgB }
            assertTrue(supersedeUpdates.check().await())
            assertEquals(listOf(30 to pkgA.fileId), supersededAbandoned)
            assertNull(supersedeUpdates.activeInstallSession())
            assertEquals(
                pkgB.fileId,
                supersedeUpdates.state.value.release
                    ?.fileId,
            )
            assertEquals(UpdateStage.Available, supersedeUpdates.state.value.stage)

            // #1105: A confirmed withdrawn -> B Ready/Installing -> automatic late A must NOT replace/clear B!
            val lateARoot = folder.newFolder("withdrawn-a-active-b")
            val lateAAbandoned = mutableListOf<Pair<Int, String>>()
            var lateAFeed: () -> ClientRelease? = { pkgA }
            val lateAStore =
                AppUpdateStore(lateARoot, { item, _, _ ->
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            val lateAUpdates =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> lateAFeed() },
                    store = lateAStore,
                    unmetered = { true },
                    schedule = {},
                    abandonInstallSession = { sid, fid -> lateAAbandoned += sid to fid },
                )
            assertTrue(lateAUpdates.check().await())
            lateAFeed = { throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = pkgA.build.tag) }
            assertFalse(lateAUpdates.check().await())
            assertTrue(lateAUpdates.isWithdrawn(pkgA.fileId))

            lateAFeed = { pkgB }
            assertTrue(lateAUpdates.check().await())
            assertTrue(lateAUpdates.request(pkgB, allowMetered = true).await())
            assertEquals(UpdateStage.Ready, lateAUpdates.state.value.stage)
            val bCopy = requireNotNull(lateAUpdates.beginInstallSessionCopy(sessionId = 40, fileId = pkgB.fileId))
            lateAUpdates.markPendingInstallAfterPermission(pkgB.fileId)

            // Late automatic check delivers withdrawn pkgA again: B's Ready state, copy handle, session, and pending auth stay intact.
            lateAFeed = { pkgA }
            assertFalse(lateAUpdates.check(automatic = true).await())
            assertEquals(
                pkgB.fileId,
                lateAUpdates.state.value.release
                    ?.fileId,
            )
            assertEquals(UpdateStage.Ready, lateAUpdates.state.value.stage)
            assertNull(lateAUpdates.state.value.issue)
            assertEquals(ActiveInstallSession(40, pkgB.fileId), lateAUpdates.activeInstallSession())
            assertEquals(pkgB.fileId, lateAUpdates.pendingInstallFileId())
            assertFalse(bCopy.cancelled)
            assertTrue(lateAUpdates.canCommitInstallSession(40, pkgB.fileId))
            assertTrue(lateAAbandoned.isEmpty())
            assertTrue(lateAStore.ready(pkgB))

            // Late automatic 200 for withdrawn pkgA AFTER old.release became null or switched to pkgB must stay Blocked/Withdrawn.
            lateFeed = { null }
            assertTrue(lateUpdates.check(automatic = true).await())
            assertNull(lateUpdates.state.value.release)
            lateFeed = { pkgA }
            assertTrue(lateUpdates.check(automatic = true).await())
            assertEquals(UpdateStage.Blocked, lateUpdates.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, lateUpdates.state.value.issue)
            // Fresh manual check clears withdrawnFileIds cleanly to Available (never Ready).
            assertTrue(lateUpdates.check(automatic = false).await())
            assertEquals(UpdateStage.Available, lateUpdates.state.value.stage)
            assertNull(lateUpdates.state.value.issue)

            // Confirm withdrawal of pkgA while notification/copy active -> cancels copy, clears pending-auth, blocks pkgA.
            val withdrawA =
                ReleaseLookup { _, _, _ ->
                    throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = pkgA.build.tag)
                }
            val withdrawnCheck =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = withdrawA,
                    store = appStore,
                    unmetered = { true },
                    schedule = {},
                    initialPendingInstallFileId = pkgA.fileId,
                    initialActiveInstallSession = ActiveInstallSession(10, pkgA.fileId),
                    abandonInstallSession = { sid, fid -> abandoned += sid to fid },
                )
            assertTrue(withdrawnCheck.check().await().not())
            assertEquals(UpdateStage.Blocked, withdrawnCheck.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, withdrawnCheck.state.value.issue)
            assertNull(withdrawnCheck.pendingInstallFileId())
            assertNull(withdrawnCheck.activeInstallSession())
            assertTrue(abandoned.contains(10 to pkgA.fileId))
            // Copy handle scoped check: late A cannot commit after withdrawal.
            copyHandle.clearActiveInstallSession(10, pkgA.fileId)
            assertTrue(op.cancelled)
            assertFalse(copyHandle.canCommitInstallSession(10, pkgA.fileId))

            // Late A notification/outcome must NEVER affect newer active pkgB.
            feedResult = { pkgB }
            assertTrue(updates.check().await())
            updates.recordActiveInstallSession(sessionId = 20, fileId = pkgB.fileId)
            var pendingPrompted = 0
            assertFalse(
                AndroidUpdates.dispatchInstallStatusValues(
                    action = AndroidUpdates.ACTION_INSTALL_STATUS,
                    sessionId = 10,
                    fileId = pkgA.fileId,
                    status = PackageInstaller.STATUS_PENDING_USER_ACTION,
                    statusMessage = null,
                    updates = updates,
                    onPendingUserAction = {
                        pendingPrompted++
                        true
                    },
                    cancelInstallNotification = {},
                ),
            )
            assertEquals(0, pendingPrompted)
            assertEquals(ActiveInstallSession(20, pkgB.fileId), updates.activeInstallSession())
            assertEquals(
                pkgB.fileId,
                updates.state.value.release
                    ?.fileId,
            )
            assertFalse(
                AndroidUpdates.installNotificationTag(10, pkgA.fileId) ==
                    AndroidUpdates.installNotificationTag(20, pkgB.fileId),
            )

            // Withdrawn release missing current ABI asset: HEAD 404 -> Withdrawn, HEAD 500 -> Metadata (transient distinct).
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String) = listOf(loopback)
                        },
                    ).build()
            try {
                MockWebServer().use { server ->
                    server.useHttps(serverKeys.sslSocketFactory(), false)
                    var headCode = 404
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when {
                                    request.method == "HEAD" &&
                                        request.path
                                            ?.contains("/releases/latest") == true ->
                                        MockResponse()
                                            .setResponseCode(302)
                                            .setHeader("Location", "https://github.com/505406227/hermes-android/releases/tag/v1.0.4-36")
                                    request.path!!.contains("/releases/tags/v1.0.4-36") ->
                                        MockResponse().setBody(
                                            """{"tag_name":"v1.0.4-36","prerelease":false,"draft":false,"assets":[""" +
                                                """{"name":"Hermes-Android-1.0.4-36-x86_64.apk","state":"uploaded"}]}""",
                                        )
                                    request.method == "HEAD" -> MockResponse().setResponseCode(headCode)
                                    else -> MockResponse().setResponseCode(404)
                                }
                        }
                    server.start(loopback, 0)
                    val routedHttp =
                        http
                            .newBuilder()
                            .addInterceptor { chain ->
                                val u = chain.request().url
                                val target =
                                    server
                                        .url(u.encodedPath)
                                        .newBuilder()
                                        .query(u.encodedQuery)
                                        .build()
                                chain.proceed(
                                    chain
                                        .request()
                                        .newBuilder()
                                        .url(target)
                                        .build(),
                                )
                            }.build()
                    val gh = GitHubUpdates(routedHttp, abi = ReleaseAbi.ARM64)
                    val err404 =
                        runCatching { gh.latest(35, null, UpdateRequest()) }
                            .exceptionOrNull() as? UpdateFailure
                    assertEquals(UpdateIssue.Withdrawn, err404?.issue)
                    assertEquals("v1.0.4-36", err404?.tag)

                    headCode = 500
                    val err500 =
                        runCatching { gh.latest(35, null, UpdateRequest()) }
                            .exceptionOrNull() as? UpdateFailure
                    assertEquals(UpdateIssue.Metadata, err500?.issue)
                }
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }

    @After
    fun close() = scope.cancel()

    @Test
    fun coldStartCachesAnOfferButOnlyAnExplicitTapCanUseMobileData() =
        runBlocking {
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
    fun automaticFetchDoesNotRepeatOnEachResumeAndAnOfflineCheckKeepsReadyState() =
        runBlocking {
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
    fun overlappingWakeAndHourlyTriggerShareOnlyThePendingNetworkCall() =
        runBlocking {
            val started = CountDownLatch(1)
            val allow = CountDownLatch(1)
            val calls = AtomicInteger()
            val app =
                controller(beforeLookup = {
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
    fun restoringConnectivityDuringAFailedWakeChecksAgainWithoutAnHourOfWaiting() =
        runBlocking {
            val started = CountDownLatch(1)
            val allowFailure = CountDownLatch(1)
            val lookups = AtomicInteger()
            free = true
            val app =
                controller(beforeLookup = {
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
    fun aSlowOldTransferCannotTakeOverOrInstallAfterANewerRelease() =
        runBlocking {
            val started = CountDownLatch(1)
            val allow = CountDownLatch(1)
            val app =
                controller(beforeDownload = {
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

    @Test
    fun withdrawnAPersistsAcrossProcessRecreationAndDoesNotOverwriteActiveB() =
        runBlocking {
            val sharedRoot = folder.newFolder("withdrawn-a-active-b")
            val releaseA = build(36)
            val releaseB = build(37)
            val storeA =
                AppUpdateStore(sharedRoot, { item, _, _ ->
                    val code = if (item.fileId == releaseA.fileId) 410 else 200
                    val body = if (code == 200) "apk-b".toByteArray() else ByteArray(0)
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message(if (code == 410) "Gone" else "OK")
                        .body(body.toResponseBody())
                        .build()
                }) { _, _ -> true }
            val seedA =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> releaseA },
                    store = storeA,
                    unmetered = { false },
                    schedule = {},
                )
            assertTrue(seedA.check().await())
            val withdrawA =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = releaseA.build.tag) },
                    store = storeA,
                    unmetered = { false },
                    schedule = {},
                )
            assertFalse(withdrawA.check().await())
            assertEquals(UpdateStage.Blocked, withdrawA.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, withdrawA.state.value.issue)
            assertTrue(releaseA.fileId in storeA.loadWithdrawnIds())

            val switchToB =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> releaseB },
                    store = storeA,
                    unmetered = { false },
                    schedule = {},
                )
            assertTrue(switchToB.check(automatic = false).await())
            assertEquals(
                releaseB.fileId,
                switchToB.state.value.release
                    ?.fileId,
            )

            val recreated =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> releaseA },
                    store = storeA,
                    unmetered = { false },
                    schedule = {},
                )
            assertFalse(recreated.check(automatic = true).await())
            assertEquals(
                releaseB.fileId,
                recreated.state.value.release
                    ?.fileId,
            )
            assertTrue(recreated.isWithdrawn(releaseA.fileId))
            assertFalse(recreated.isWithdrawn(releaseB.fileId))
        }

    @Test
    fun pauseRejectsStaleFileIdAndKeepsDistinctRequestCodes() =
        runBlocking {
            val pkgA = build(36)
            val pkgB = build(37)
            assertFalse(AndroidUpdates.pauseIntentRequestCode(pkgA.fileId) == AndroidUpdates.pauseIntentRequestCode(pkgB.fileId))
            val dlEntered = CountDownLatch(1)
            val dlRelease = CountDownLatch(1)
            val store =
                AppUpdateStore(folder.newFolder("pause-stale-a"), { item, _, _ ->
                    dlEntered.countDown()
                    dlRelease.await(5, TimeUnit.SECONDS)
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            val app =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> pkgB },
                    store = store,
                    unmetered = { true },
                    schedule = {},
                )
            assertTrue(app.check().await())
            val job = app.request(pkgB, allowMetered = true)
            assertTrue(dlEntered.await(5, TimeUnit.SECONDS))
            assertFalse(app.pauseManualDownload(pkgA.fileId))
            assertFalse(AndroidUpdates.shouldStopDownloadServiceOnPause(app, pkgA.fileId))
            assertTrue(AndroidUpdates.shouldStopDownloadServiceOnPause(app, pkgB.fileId))
            dlRelease.countDown()
            assertFalse(job.await())
            assertEquals(UpdateStage.Paused, app.state.value.stage)
        }

    @Test
    fun withdrawnPersistsAcrossEmptyAutoAndOfflineRebuildEvenWithoutPausedMarker() =
        runBlocking {
            val pkgA = build(36)
            val root = folder.newFolder("withdrawn-no-paused")
            val store =
                AppUpdateStore(root, { item, _, _ ->
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("ok")
                        .body(data.toResponseBody())
                        .build()
                }) { _, _ -> true }
            var feed: () -> ClientRelease? = { pkgA }
            val first =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> feed() },
                    store = store,
                    unmetered = { false },
                    schedule = {},
                )
            assertTrue(first.check().await())
            feed = { throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = pkgA.build.tag) }
            assertFalse(first.check().await())
            assertTrue(first.isWithdrawn(pkgA.fileId))

            // Simulate empty automatic result clearing paused marker, followed by late automatic A and offline rebuild.
            store.clearPausedIfMatches(pkgA)
            feed = { pkgA }
            assertTrue(first.check(automatic = true).await())
            assertEquals(UpdateStage.Blocked, first.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, first.state.value.issue)

            val offlineRebuilt =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> throw IOException("offline") },
                    store = store,
                    unmetered = { false },
                    schedule = {},
                )
            assertFalse(offlineRebuilt.check(automatic = true).await())
            assertEquals(UpdateStage.Blocked, offlineRebuilt.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, offlineRebuilt.state.value.issue)
            assertTrue(offlineRebuilt.isWithdrawn(pkgA.fileId))
            assertFalse(offlineRebuilt.request(pkgA, allowMetered = true).await())
        }

    @Test
    fun concurrentManualCheckIsNotDroppedWhileAutomaticCheckIsInFlight() =
        runBlocking {
            val pkgA = build(36)
            val root = folder.newFolder("concurrent-manual-auto")
            val store = AppUpdateStore(root, { _, _, _ -> error("unused") }) { _, _ -> true }
            val autoStarted = CountDownLatch(1)
            val autoRelease = CountDownLatch(1)
            val calls = AtomicInteger(0)
            var feed: () -> ClientRelease? = { pkgA }
            val app =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed =
                        ReleaseLookup { _, _, req ->
                            if (calls.incrementAndGet() == 1) {
                                assertTrue(req.automatic)
                                autoStarted.countDown()
                                autoRelease.await(5, TimeUnit.SECONDS)
                                throw UpdateFailure(UpdateIssue.Withdrawn, http = 404, tag = pkgA.build.tag)
                            }
                            assertFalse(req.automatic)
                            feed()
                        },
                    store = store,
                    unmetered = { false },
                    schedule = {},
                )
            val autoCheck = app.check(automatic = true)
            assertTrue(autoStarted.await(5, TimeUnit.SECONDS))
            val manualCheck = app.check(automatic = false)
            assertFalse(autoCheck === manualCheck)
            assertTrue(manualCheck === app.check(automatic = false))
            autoRelease.countDown()
            assertFalse(autoCheck.await())
            assertTrue(manualCheck.await())
            assertEquals(2, calls.get())
            assertEquals(UpdateStage.Available, app.state.value.stage)
            assertNull(app.state.value.issue)
        }

    @Test
    fun api429AndMissingSha256SumsRequiresApkHead404BeforeMarkingWithdrawn() =
        runBlocking {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String) = listOf(loopback)
                        },
                    ).build()
            try {
                MockWebServer().use { server ->
                    server.useHttps(serverKeys.sslSocketFactory(), false)
                    var apkHeadCode = 200
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when {
                                    request.method == "HEAD" &&
                                        request.path
                                            ?.contains("/releases/latest") == true ->
                                        MockResponse()
                                            .setResponseCode(302)
                                            .setHeader(
                                                "Location",
                                                "https://github.com/505406227/hermes-android/releases/tag/v1.0.4-36",
                                            )
                                    request.path?.contains("/releases/tags/v1.0.4-36") == true ->
                                        MockResponse().setResponseCode(429)
                                    request.path?.endsWith("SHA256SUMS.txt") == true ->
                                        MockResponse().setResponseCode(404)
                                    request.method == "HEAD" ->
                                        MockResponse().setResponseCode(apkHeadCode)
                                    else -> MockResponse().setResponseCode(404)
                                }
                        }
                    server.start(loopback, 0)
                    val routedHttp =
                        http
                            .newBuilder()
                            .addInterceptor { chain ->
                                val u = chain.request().url
                                val target =
                                    server
                                        .url(u.encodedPath)
                                        .newBuilder()
                                        .query(u.encodedQuery)
                                        .build()
                                chain.proceed(
                                    chain
                                        .request()
                                        .newBuilder()
                                        .url(target)
                                        .build(),
                                )
                            }.build()
                    val gh = GitHubUpdates(routedHttp, abi = ReleaseAbi.ARM64)

                    val head200Err =
                        runCatching { gh.latest(35, null, UpdateRequest(automatic = false)) }
                            .exceptionOrNull() as? UpdateFailure
                    assertEquals(UpdateIssue.Metadata, head200Err?.issue)

                    apkHeadCode = 404
                    val head404Err =
                        runCatching { gh.latest(35, null, UpdateRequest(automatic = false)) }
                            .exceptionOrNull() as? UpdateFailure
                    assertEquals(UpdateIssue.Withdrawn, head404Err?.issue)
                }
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }

    @Test
    fun knownReadyReleaseStillVerifiesApkHeadAndStaysNonWithdrawnOffline() =
        runBlocking {
            val loopback = InetAddress.getLoopbackAddress()
            val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverKeys = HandshakeCertificates.Builder().heldCertificate(cert).build()
            val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
            val http =
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String) = listOf(loopback)
                        },
                    ).build()
            try {
                MockWebServer().use { server ->
                    server.useHttps(serverKeys.sslSocketFactory(), false)
                    var apkHeadMode = "404"
                    val apkHeadHits = AtomicInteger(0)
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse =
                                when {
                                    request.method == "HEAD" &&
                                        request.path
                                            ?.contains("/releases/latest") == true ->
                                        MockResponse()
                                            .setResponseCode(302)
                                            .setHeader(
                                                "Location",
                                                "https://github.com/505406227/hermes-android/releases/tag/v1.0.4-36",
                                            )
                                    request.method == "HEAD" -> {
                                        apkHeadHits.incrementAndGet()
                                        if (apkHeadMode == "404") {
                                            MockResponse().setResponseCode(404)
                                        } else {
                                            MockResponse().setSocketPolicy(
                                                okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START,
                                            )
                                        }
                                    }
                                    else -> MockResponse().setResponseCode(500)
                                }
                        }
                    server.start(loopback, 0)
                    val routedHttp =
                        http
                            .newBuilder()
                            .addInterceptor { chain ->
                                val u = chain.request().url
                                val target =
                                    server
                                        .url(u.encodedPath)
                                        .newBuilder()
                                        .query(u.encodedQuery)
                                        .build()
                                chain.proceed(
                                    chain
                                        .request()
                                        .newBuilder()
                                        .url(target)
                                        .build(),
                                )
                            }.build()
                    val knownWithNotes =
                        ClientRelease(
                            requireNotNull(StableBuild.from("v1.0.4-36", ReleaseAbi.ARM64)),
                            data.size.toLong(),
                            data.toByteString().sha256().hex(),
                            "已有发行说明",
                        )

                    // Unchanged latest tag with withdrawn APK asset HEAD 404 MUST throw Withdrawn even with known notes.
                    val gh404 = GitHubUpdates(routedHttp, abi = ReleaseAbi.ARM64, services = ServiceAvailability())
                    val withdrawnErr =
                        runCatching { gh404.latest(35, knownWithNotes, UpdateRequest(automatic = true)) }
                            .exceptionOrNull() as? UpdateFailure
                    assertEquals(UpdateIssue.Withdrawn, withdrawnErr?.issue)
                    assertEquals(1, apkHeadHits.get())

                    // Isolated ServiceAvailability ensures the second APK HEAD actually executes without 404 backoff.
                    apkHeadMode = "disconnect"
                    val ghOffline = GitHubUpdates(routedHttp, abi = ReleaseAbi.ARM64, services = ServiceAvailability())
                    assertEquals(knownWithNotes, ghOffline.latest(35, knownWithNotes, UpdateRequest(automatic = true)))
                    assertEquals(2, apkHeadHits.get())
                }
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }

    @Test
    fun manualCheckStartedBeforeWithdrawalCannotClearItAndRestartAbandonsStaleSession() =
        runBlocking {
            val pkgA = build(36)
            // Simulate download 404 withdrawal happening concurrently with an in-flight manual check.
            val staleStore =
                AppUpdateStore(folder.newFolder("withdrawal-epoch-404"), { item, _, _ ->
                    Response
                        .Builder()
                        .request(Request.Builder().url(item.apkUrl).build())
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body(ByteArray(0).toResponseBody())
                        .build()
                }) { _, _ -> true }
            val raceEntered = CountDownLatch(1)
            val raceRelease = CountDownLatch(1)
            val raceApp =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed =
                        ReleaseLookup { _, _, req ->
                            if (!req.automatic) {
                                raceEntered.countDown()
                                raceRelease.await(5, TimeUnit.SECONDS)
                            }
                            pkgA
                        },
                    store = staleStore,
                    unmetered = { false },
                    schedule = {},
                )
            assertTrue(raceApp.check(automatic = true).await())
            val inFlightManual = raceApp.check(automatic = false)
            assertTrue(raceEntered.await(5, TimeUnit.SECONDS))
            assertFalse(raceApp.request(pkgA, allowMetered = true).await())
            assertTrue(raceApp.isWithdrawn(pkgA.fileId))
            raceRelease.countDown()
            assertTrue(inFlightManual.await())
            assertTrue(raceApp.isWithdrawn(pkgA.fileId))
            assertEquals(UpdateStage.Blocked, raceApp.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, raceApp.state.value.issue)

            // Process restart with persisted withdrawn-ids + stale active session & pending install for A.
            staleStore.save(pkgA)
            staleStore.recordWithdrawn(pkgA.fileId)
            var persistedSession: ActiveInstallSession? = ActiveInstallSession(77, pkgA.fileId)
            var persistedPending: String? = pkgA.fileId
            val restartedAbandoned = mutableListOf<Pair<Int, String>>()
            val restarted =
                AppUpdates(
                    scope = scope,
                    installed = 35,
                    feed = ReleaseLookup { _, _, _ -> throw IOException("offline") },
                    store = staleStore,
                    unmetered = { false },
                    schedule = {},
                    initialPendingInstallFileId = persistedPending,
                    persistPendingInstallFileId = { persistedPending = it },
                    initialActiveInstallSession = persistedSession,
                    persistActiveInstallSession = { persistedSession = it },
                    abandonInstallSession = { sid, fid -> restartedAbandoned += sid to fid },
                )
            assertFalse(restarted.check(automatic = true).await())
            assertEquals(UpdateStage.Blocked, restarted.state.value.stage)
            assertEquals(UpdateIssue.Withdrawn, restarted.state.value.issue)
            assertNull(restarted.activeInstallSession())
            assertNull(restarted.pendingInstallFileId())
            assertNull(persistedSession)
            assertNull(persistedPending)
            assertEquals(listOf(77 to pkgA.fileId), restartedAbandoned)
        }

    @Test
    fun shouldResetPreparingInstallOnResumeResetsOnlyAfterPauseWhenNotBusyAndMatchingRelease() {
        assertTrue(
            shouldResetPreparingInstallOnResume(
                preparingInstall = true,
                localBusy = false,
                activeReleaseMatches = true,
                pausedAfterPreparing = true,
            ),
        )
        assertFalse(
            shouldResetPreparingInstallOnResume(
                preparingInstall = true,
                localBusy = true,
                activeReleaseMatches = true,
                pausedAfterPreparing = true,
            ),
        )
        assertFalse(
            shouldResetPreparingInstallOnResume(
                preparingInstall = true,
                localBusy = false,
                activeReleaseMatches = true,
                pausedAfterPreparing = false,
            ),
        )
        assertFalse(
            shouldResetPreparingInstallOnResume(
                preparingInstall = true,
                localBusy = false,
                activeReleaseMatches = false,
                pausedAfterPreparing = true,
            ),
        )
        assertFalse(
            shouldResetPreparingInstallOnResume(
                preparingInstall = false,
                localBusy = false,
                activeReleaseMatches = true,
                pausedAfterPreparing = true,
            ),
        )
    }
}
