package app.hermes.android

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okio.ByteString.Companion.toByteString
import java.io.File

internal object AndroidUpdates {
    @Suppress("ktlint:standard:property-naming")
    const val Hourly = 710282

    @Suppress("ktlint:standard:property-naming")
    const val Fetch = 710283
    private const val PUBLISHER = "7c84b412aabafe29b9adc2e5f26ffbd8365b68ae062ae66a98a8cde019c57d80"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var instance: AppUpdates? = null

    internal fun resolveReleaseAbi(supportedAbis: Array<String> = Build.SUPPORTED_ABIS): ReleaseAbi? =
        ReleaseAbi.fromSupportedAbis(supportedAbis)

    internal fun isUpdateEligible(
        buildType: String,
        packageName: String,
        supportedAbis: Array<String>,
        repository: String,
    ): Boolean =
        buildType == "release" &&
            packageName == "app.hermes.android" &&
            resolveReleaseAbi(supportedAbis) != null &&
            repository == ClientProject

    fun get(context: Context): AppUpdates? {
        val abi = resolveReleaseAbi(Build.SUPPORTED_ABIS) ?: return null
        if (
            !isUpdateEligible(
                buildType = BuildConfig.BUILD_TYPE,
                packageName = context.packageName,
                supportedAbis = Build.SUPPORTED_ABIS,
                repository = context.getString(R.string.client_repository),
            )
        ) {
            return null
        }
        val app = context.applicationContext
        return instance ?: synchronized(this) {
            instance ?: create(app, abi).also { instance = it }
        }
    }

    private const val PREFERENCE = "auto_updates_opt_in"

    @Volatile private var log: UpdateJournal? = null

    fun journal(context: Context): UpdateJournal =
        log ?: synchronized(this) {
            log ?: UpdateJournal(
                File(context.applicationContext.noBackupFilesDir, "update.events"),
                BuildConfig.VERSION_CODE.toLong(),
            ).also { log = it }
        }

    private fun create(
        app: Context,
        abi: ReleaseAbi,
    ): AppUpdates {
        val settings = app.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
        val services = ServiceAvailability()
        val transport by lazy { GitHubUpdates(abi = abi, services = services) }
        val store =
            AppUpdateStore(
                File(app.cacheDir, "client-update"),
                { item, offset, operation -> transport.download(item, offset, operation) },
            ) { file, target ->
                accepts(app, file, target)
            }
        val publisher by lazy { signedByPublisher(app) }
        return AppUpdates(
            scope,
            BuildConfig.VERSION_CODE.toLong(),
            ReleaseLookup { installed, cached, operation ->
                if (!publisher) throw UpdateFailure(UpdateIssue.InstalledSigner)
                transport.latest(installed, cached, operation)
            },
            store,
            unmetered = {
                val network = app.getSystemService(ConnectivityManager::class.java)
                network?.activeNetwork != null && !network.isActiveNetworkMetered
            },
            schedule = { next -> if (publisher) schedule(app, next != null) },
            initialAutomatic = settings.getBoolean(PREFERENCE, false),
            persistAutomatic = { settings.edit().putBoolean(PREFERENCE, it).apply() },
            cancelDownloadJob = { cancelLegacyJob(app) },
            journal = journal(app),
            services = services,
        )
    }

    fun canRun(
        job: Int,
        automatic: Boolean,
    ) = job == Hourly || (job == Fetch && automatic)

    /** Cancels WorkManager update fetch and any legacy JobScheduler update jobs on upgrade. */
    fun cancelLegacyJob(app: Context) {
        runCatching { RelayWorkManagerSync.cancelUpdateDownload(app) }
        runCatching { RelayWorkManagerSync.migrateFromLegacyJobScheduler(app) }
        runCatching { app.getSystemService(JobScheduler::class.java)?.cancel(Fetch) }
    }

    internal fun scheduleUpdatesViaWorkManager(
        automaticDownload: Boolean,
        scheduler: RelayWorkScheduler,
        legacyCanceller: LegacyJobCanceller? = null,
        flagStore: MigrationFlagStore? = null,
    ) {
        if (legacyCanceller != null && flagStore != null) {
            RelayWorkManagerSync.migrateFromLegacyJobScheduler(legacyCanceller, flagStore)
        }
        RelayWorkManagerSync.scheduleUpdates(
            automaticDownload = automaticDownload,
            scheduler = scheduler,
        )
    }

    /** Delegates periodic update checks and unmetered APK fetches to WorkManager 2.12.0 (`KEEP` preserves clock). */
    private fun schedule(
        app: Context,
        download: Boolean,
    ) {
        runCatching { RelayWorkManagerSync.scheduleUpdates(app, automaticDownload = download) }
    }

    private val signingFlags
        get() = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())

    private fun signer(info: PackageInfo): String? =
        info.signingInfo
            ?.apkContentsSigners
            ?.singleOrNull()
            ?.toByteArray()
            ?.toByteString()
            ?.sha256()
            ?.hex()

    fun signedByPublisher(app: Context): Boolean = signer(app.packageManager.getPackageInfo(app.packageName, signingFlags)) == PUBLISHER

    fun accepts(
        app: Context,
        file: File,
        target: ClientRelease,
    ): Boolean {
        val manager = app.packageManager
        val current =
            try {
                manager.getPackageInfo(app.packageName, signingFlags)
            } catch (_: PackageManager.NameNotFoundException) {
                throw UpdateFailure(UpdateIssue.InstalledInfo)
            }
        val next =
            try {
                manager.getPackageArchiveInfo(file.absolutePath, signingFlags)
            } catch (failure: SecurityException) {
                throw failure
            } catch (_: RuntimeException) {
                throw UpdateFailure(UpdateIssue.Archive)
            } ?: throw UpdateFailure(UpdateIssue.Archive)
        val details = next.applicationInfo ?: throw UpdateFailure(UpdateIssue.AppInfo)
        val nextCode = next.longVersionCode
        val currentCode = current.longVersionCode
        if (next.packageName != app.packageName) throw UpdateFailure(UpdateIssue.Package)
        if (next.versionName != target.version) throw UpdateFailure(UpdateIssue.Version)
        if (nextCode != target.code) throw UpdateFailure(UpdateIssue.Build, actual = nextCode)
        if (nextCode <= currentCode) throw UpdateFailure(UpdateIssue.Older, actual = currentCode)
        if (details.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) throw UpdateFailure(UpdateIssue.Debug)
        if (details.minSdkVersion > Build.VERSION.SDK_INT) throw UpdateFailure(UpdateIssue.Sdk, actual = details.minSdkVersion.toLong())
        if (signer(current) != PUBLISHER) throw UpdateFailure(UpdateIssue.InstalledSigner)
        val signature = signer(next) ?: throw UpdateFailure(UpdateIssue.NoSigner)
        return signature == PUBLISHER
    }

    fun installation(
        app: Context,
        file: File,
    ): Intent {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

class ClientApkProvider : FileProvider()

/** Shared with the foreground coordinator. The job can run while there is no UI or Hermes account. */
class AppUpdateService : JobService() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val workers = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        runCatching { RelayWorkManagerSync.migrateFromLegacyJobScheduler(applicationContext) }
        val updates = AndroidUpdates.get(this) ?: return false
        val id = params.jobId
        if (!AndroidUpdates.canRun(id, updates.automatic.value)) return false
        workers.remove(id)?.cancel()
        workers[id] =
            scope.launch {
                val retry =
                    try {
                        DeviceNetwork.duringWork(applicationContext) {
                            if (id == AndroidUpdates.Hourly) {
                                updates.check(automatic = true).await()
                                false
                            } else {
                                !updates.backgroundDownload()
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        updates.automatic.value && id == AndroidUpdates.Fetch
                    }
                workers.remove(id)
                jobFinished(params, retry)
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        workers.remove(params.jobId)?.cancel()
        return params.jobId == AndroidUpdates.Fetch && AndroidUpdates.get(this)?.automatic?.value == true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
