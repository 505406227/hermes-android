package app.hermes.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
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
    const val Hourly = 710282
    const val Fetch = 710283
    private const val Publisher = "7c84b412aabafe29b9adc2e5f26ffbd8365b68ae062ae66a98a8cde019c57d80"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var instance: AppUpdates? = null

    fun get(context: Context): AppUpdates? {
        if (BuildConfig.BUILD_TYPE != "release" || context.packageName != "app.hermes.android" ||
            "arm64-v8a" !in Build.SUPPORTED_ABIS || context.getString(R.string.client_repository) != ClientProject
        ) return null
        val app = context.applicationContext
        return instance ?: synchronized(this) {
            instance ?: create(app).also { instance = it }
        }
    }

    private const val Preference = "auto_updates_opt_in"
    @Volatile private var log: UpdateJournal? = null

    fun journal(context: Context): UpdateJournal = log ?: synchronized(this) {
        log ?: UpdateJournal(File(context.applicationContext.noBackupFilesDir, "update.events"),
            BuildConfig.VERSION_CODE.toLong()).also { log = it }
    }

    private fun create(app: Context): AppUpdates {
        val settings = app.getSharedPreferences("app_updates", Context.MODE_PRIVATE)
        val transport by lazy { GitHubUpdates() }
        val store = AppUpdateStore(File(app.cacheDir, "client-update"), { item, offset, operation -> transport.download(item, offset, operation) }) { file, target ->
            accepts(app, file, target)
        }
        val publisher by lazy { signedByPublisher(app) }
        return AppUpdates(
            scope, BuildConfig.VERSION_CODE.toLong(),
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
            initialAutomatic = settings.getBoolean(Preference, false),
            persistAutomatic = { settings.edit().putBoolean(Preference, it).apply() },
            cancelSchedule = { cancel(app) },
            journal = journal(app),
        )
    }

    private fun cancel(app: Context) {
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
        scheduler.cancel(Hourly)
        scheduler.cancel(Fetch)
    }

    /** Do not re-register an existing periodic job on every resume: that resets Android's clock. */
    private fun schedule(app: Context, download: Boolean) {
        val scheduler = app.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(app, AppUpdateService::class.java)
        val hourly = scheduler.getPendingJob(Hourly)
        if (hourly == null || hourly.intervalMillis != UpdateInterval || hourly.service != component) {
            check(scheduler.schedule(JobInfo.Builder(Hourly, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(UpdateInterval, 5 * 60_000L)
                .setPersisted(true).build()) == JobScheduler.RESULT_SUCCESS)
        }
        val pending = scheduler.getPendingJob(Fetch)
        if (download && pending == null) {
            check(scheduler.schedule(JobInfo.Builder(Fetch, component)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setRequiresStorageNotLow(true)
                .setPersisted(true).build()) == JobScheduler.RESULT_SUCCESS)
        } else if (!download && pending != null) {
            scheduler.cancel(Fetch)
        }
    }

    @Suppress("DEPRECATION")
    private val flags get() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signer(info: PackageInfo): String? {
        val array = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return array?.singleOrNull()?.toByteArray()?.toByteString()?.sha256()?.hex()
    }

    @Suppress("DEPRECATION")
    fun signedByPublisher(app: Context): Boolean =
        signer(app.packageManager.getPackageInfo(app.packageName, flags)) == Publisher

    @Suppress("DEPRECATION")
    fun accepts(app: Context, file: File, target: ClientRelease): Boolean {
        val manager = app.packageManager
        val current = try {
            manager.getPackageInfo(app.packageName, flags)
        } catch (_: PackageManager.NameNotFoundException) {
            throw UpdateFailure(UpdateIssue.InstalledInfo)
        }
        val next = try {
            manager.getPackageArchiveInfo(file.absolutePath, flags)
        } catch (failure: SecurityException) {
            throw failure
        } catch (_: RuntimeException) {
            throw UpdateFailure(UpdateIssue.Archive)
        } ?: throw UpdateFailure(UpdateIssue.Archive)
        val details = next.applicationInfo ?: throw UpdateFailure(UpdateIssue.AppInfo)
        val nextCode = PackageInfoCompat.getLongVersionCode(next)
        val currentCode = PackageInfoCompat.getLongVersionCode(current)
        if (next.packageName != app.packageName) throw UpdateFailure(UpdateIssue.Package)
        if (next.versionName != target.version) throw UpdateFailure(UpdateIssue.Version)
        if (nextCode != target.code) throw UpdateFailure(UpdateIssue.Build, actual = nextCode)
        if (nextCode <= currentCode) throw UpdateFailure(UpdateIssue.Older, actual = currentCode)
        if (details.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) throw UpdateFailure(UpdateIssue.Debug)
        if (details.minSdkVersion > Build.VERSION.SDK_INT) throw UpdateFailure(UpdateIssue.Sdk, actual = details.minSdkVersion.toLong())
        if (signer(current) != Publisher) throw UpdateFailure(UpdateIssue.InstalledSigner)
        val signature = signer(next) ?: throw UpdateFailure(UpdateIssue.NoSigner)
        return signature == Publisher
    }

    fun installation(app: Context, file: File): Intent {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

class ClientApkProvider : FileProvider()

/** Shared with the foreground coordinator. The job can run while there is no UI or Hermes account. */
class AppUpdateService : JobService() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val workers = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val updates = AndroidUpdates.get(this) ?: return false
        if (!updates.automatic.value) return false
        val id = params.jobId
        if (id != AndroidUpdates.Hourly && id != AndroidUpdates.Fetch) return false
        workers.remove(id)?.cancel()
        workers[id] = scope.launch {
            val retry = try {
                if (id == AndroidUpdates.Hourly) {
                    updates.check(automatic = true).await()
                    false
                } else {
                    !updates.backgroundDownload()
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
