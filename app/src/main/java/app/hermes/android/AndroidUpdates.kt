package app.hermes.android

import android.Manifest
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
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
import java.util.Locale

internal object AndroidUpdates {
    @Suppress("ktlint:standard:property-naming")
    const val Hourly = 710282

    @Suppress("ktlint:standard:property-naming")
    const val Fetch = 710283
    internal const val ACTION_INSTALL_STATUS = "app.hermes.android.action.UPDATE_INSTALL_STATUS"
    internal const val ACTION_PAUSE_DOWNLOAD = "app.hermes.android.action.UPDATE_PAUSE_DOWNLOAD"
    internal const val EXTRA_FILE_ID = "update_file_id"
    internal const val EXTRA_INSTALL_SESSION_ID = "update_install_session_id"
    internal const val EXTRA_VERSION_LABEL = "update_version_label"
    internal const val EXTRA_DOWNLOADED_BYTES = "update_downloaded_bytes"
    internal const val EXTRA_TOTAL_BYTES = "update_total_bytes"
    internal const val EXTRA_BYTES_PER_SECOND = "update_bytes_per_second"
    internal const val DOWNLOAD_CHANNEL_ID = "app_update_download"
    internal const val DOWNLOAD_NOTIFICATION_ID = 710284
    internal const val INSTALL_CHANNEL_ID = "app_update_install"
    internal const val INSTALL_NOTIFICATION_ID = 710285

    private const val PUBLISHER = "7c84b412aabafe29b9adc2e5f26ffbd8365b68ae062ae66a98a8cde019c57d80"
    private const val PREFS_NAME = "app_updates"
    private const val PREFERENCE = "auto_updates_opt_in"
    private const val PENDING_INSTALL_KEY = "pending_install_after_permission"
    private const val ACTIVE_INSTALL_SESSION_ID_KEY = "active_install_session_id"
    private const val ACTIVE_INSTALL_FILE_ID_KEY = "active_install_file_id"
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var instance: AppUpdates? = null

    @Volatile private var log: UpdateJournal? = null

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

    internal fun formatTransferBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1_000_000L -> String.format(Locale.US, "%.1f MB", safe / 1_000_000.0)
            safe >= 1_000L -> String.format(Locale.US, "%.0f KB", safe / 1_000.0)
            else -> "$safe B"
        }
    }

    internal fun formatTransferSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond <= 0L) return ""
        return when {
            bytesPerSecond >= 1_000_000L -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / 1_000_000.0)
            bytesPerSecond >= 1_000L -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1_000.0)
            else -> "$bytesPerSecond B/s"
        }
    }

    internal fun installSessionErrorMessage(
        status: Int,
        legacyMessage: String? = null,
    ): String? =
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> null
            PackageInstaller.STATUS_FAILURE_ABORTED -> "已取消安装"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "手机存储空间不足，无法完成安装"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "与已安装应用的签名或版本冲突，请先核对来源"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "此安装包与当前设备或系统版本不兼容"
            PackageInstaller.STATUS_FAILURE_INVALID -> "安装包解析失败或已损坏，请重新下载"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "系统阻止了安装，请检查安全设置"
            else -> legacyMessage?.takeIf { it.isNotBlank() }?.let { "安装未完成：$it" } ?: "安装未完成，请重试"
        }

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

    fun hasPendingInstallAfterPermission(context: Context): Boolean {
        val updates = get(context) ?: return false
        return updates.pendingInstallFileId() != null
    }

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
        val settings = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val services = ServiceAvailability()
        val transport by lazy { GitHubUpdates(abi = abi, services = services) }
        val storeRoot = File(app.filesDir, "client-update")
        val legacyCacheDir = File(app.cacheDir, "client-update")
        val store =
            AppUpdateStore(
                storeRoot,
                { item, offset, operation -> transport.download(item, offset, operation) },
            ) { file, target ->
                accepts(app, file, target)
            }
        scope.launch { store.migrateLegacyCache(legacyCacheDir) }
        val publisher by lazy { signedByPublisher(app) }
        val initialSessionId = settings.getInt(ACTIVE_INSTALL_SESSION_ID_KEY, PackageInstaller.SessionInfo.INVALID_ID)
        val initialSessionFileId = settings.getString(ACTIVE_INSTALL_FILE_ID_KEY, null)
        val initialActiveSession =
            if (initialSessionId != PackageInstaller.SessionInfo.INVALID_ID && !initialSessionFileId.isNullOrBlank()) {
                ActiveInstallSession(initialSessionId, initialSessionFileId)
            } else {
                null
            }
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
            onDownloadProgress = { active, target, downloaded, total, bps ->
                updateDownloadNotificationService(app, active, target, downloaded, total, bps)
            },
            initialPendingInstallFileId = settings.getString(PENDING_INSTALL_KEY, null),
            persistPendingInstallFileId = { fileId ->
                settings
                    .edit()
                    .apply {
                        if (fileId == null) remove(PENDING_INSTALL_KEY) else putString(PENDING_INSTALL_KEY, fileId)
                    }.apply()
            },
            initialActiveInstallSession = initialActiveSession,
            persistActiveInstallSession = { session ->
                persistActiveInstallSession(app, session)
            },
            abandonInstallSession = { sessionId, fileId ->
                cancelInstallConfirmationNotification(app, sessionId, fileId)
                runCatching { app.packageManager.packageInstaller.abandonSession(sessionId) }
            },
        )
    }

    private fun clearActiveInstallSessionIfMatches(
        app: Context,
        sessionId: Int,
        fileId: String,
    ) {
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedId = prefs.getInt(ACTIVE_INSTALL_SESSION_ID_KEY, PackageInstaller.SessionInfo.INVALID_ID)
        val storedFile = prefs.getString(ACTIVE_INSTALL_FILE_ID_KEY, null)
        if (storedId == sessionId && storedFile == fileId) {
            prefs
                .edit()
                .remove(ACTIVE_INSTALL_SESSION_ID_KEY)
                .remove(ACTIVE_INSTALL_FILE_ID_KEY)
                .apply()
        }
    }

    private fun persistActiveInstallSession(
        app: Context,
        session: ActiveInstallSession?,
    ) {
        app
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (session == null) {
                    remove(ACTIVE_INSTALL_SESSION_ID_KEY)
                    remove(ACTIVE_INSTALL_FILE_ID_KEY)
                } else {
                    putInt(ACTIVE_INSTALL_SESSION_ID_KEY, session.sessionId)
                    putString(ACTIVE_INSTALL_FILE_ID_KEY, session.fileId)
                }
            }.apply()
    }

    @Volatile
    private var downloadServiceActive = false

    @Volatile
    private var lastDownloadNotifyMs = 0L

    @Volatile
    private var activeDownloadPauseHook: (() -> Unit)? = null

    internal fun markDownloadServiceStopped() {
        downloadServiceActive = false
        lastDownloadNotifyMs = 0L
    }

    internal fun registerDownloadPauseHook(hook: (() -> Unit)?) {
        activeDownloadPauseHook = hook
    }

    internal fun handleDownloadServiceTimeout(context: Context) {
        markDownloadServiceStopped()
        val hook = activeDownloadPauseHook
        if (hook != null) {
            runCatching { hook() }
        } else {
            runCatching { get(context)?.pauseManualDownload() }
        }
    }

    internal fun isAppProcessForeground(context: Context): Boolean =
        runCatching {
            val manager = context.getSystemService(ActivityManager::class.java) ?: return@runCatching false
            val pid = android.os.Process.myPid()
            manager.runningAppProcesses
                ?.any { info ->
                    info.pid == pid && info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                } == true
        }.getOrDefault(false)

    internal fun installNotificationTag(
        sessionId: Int,
        fileId: String,
    ): String = "install:$sessionId:$fileId"

    internal fun cancelInstallConfirmationNotification(
        context: Context,
        sessionId: Int,
        fileId: String,
    ) {
        runCatching {
            context.applicationContext
                .getSystemService(NotificationManager::class.java)
                ?.cancel(installNotificationTag(sessionId, fileId), INSTALL_NOTIFICATION_ID)
        }
    }

    internal fun postInstallConfirmationNotification(
        context: Context,
        confirmIntent: Intent,
        target: ClientRelease?,
        sessionId: Int? = null,
        updates: AppUpdates? = null,
        fileId: String? = target?.fileId,
    ): Boolean {
        val app = context.applicationContext
        val resolvedFileId = fileId?.takeIf(String::isNotBlank) ?: target?.fileId
        if (sessionId != null &&
            !resolvedFileId.isNullOrBlank() &&
            updates != null &&
            !updates.matchesActiveInstallSession(sessionId, resolvedFileId)
        ) {
            return false
        }
        if (app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(
                INSTALL_CHANNEL_ID,
                "应用更新安装确认",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "安装包准备就绪后点击打开系统安装确认界面"
            },
        )
        val pending =
            PendingIntent.getActivity(
                app,
                sessionId ?: INSTALL_NOTIFICATION_ID,
                confirmIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val versionSuffix =
            target
                ?.version
                ?.takeIf(String::isNotBlank)
                ?.let { " v$it" }
                .orEmpty()
        val notification =
            NotificationCompat
                .Builder(app, INSTALL_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_download)
                .setContentTitle("Hermes 更新$versionSuffix 已就绪")
                .setContentText("点击打开系统安装确认界面")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
        val tag =
            if (sessionId != null && !resolvedFileId.isNullOrBlank()) {
                installNotificationTag(sessionId, resolvedFileId)
            } else {
                null
            }
        return runCatching {
            if (tag != null) {
                manager.notify(tag, INSTALL_NOTIFICATION_ID, notification)
            } else {
                manager.notify(INSTALL_NOTIFICATION_ID, notification)
            }
            true
        }.getOrDefault(false)
    }

    internal fun handlePendingUserActionInstall(
        context: Context,
        confirmIntent: Intent?,
        target: ClientRelease?,
        updates: AppUpdates?,
        isForeground: Boolean = isAppProcessForeground(context),
        startConfirmActivity: (Intent) -> Unit = { intent -> context.startActivity(intent) },
        postFallbackNotification: ((Intent) -> Boolean)? = null,
        fileId: String? = target?.fileId,
        sessionId: Int? = null,
    ): Boolean {
        if (updates != null && target != null) updates.setPreparingInstall(target, false)
        if (confirmIntent == null) {
            updates?.reportInstallOutcome(
                target = target,
                error = "系统未返回安装确认页面，请重试",
                fileId = fileId,
                sessionId = sessionId,
            )
            return false
        }
        val notifyFallback: (Intent) -> Boolean = { intent ->
            postFallbackNotification?.invoke(intent)
                ?: postInstallConfirmationNotification(
                    context = context,
                    confirmIntent = intent,
                    target = target,
                    sessionId = sessionId,
                    updates = updates,
                    fileId = fileId,
                )
        }
        confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (isForeground) {
            val launched = runCatching { startConfirmActivity(confirmIntent) }
            if (launched.isSuccess) return true
            if (notifyFallback(confirmIntent)) return true
            updates?.reportInstallOutcome(
                target = target,
                error = "未能打开系统安装确认界面，请返回应用重试",
                failure = launched.exceptionOrNull() as? Exception,
                fileId = fileId,
                sessionId = sessionId,
            )
            return false
        }
        if (notifyFallback(confirmIntent)) return true
        updates?.reportInstallOutcome(
            target = target,
            error = "应用处于后台，请返回应用再次点击「立即安装」",
            fileId = fileId,
            sessionId = sessionId,
        )
        return false
    }

    internal fun dispatchInstallStatusValues(
        action: String?,
        sessionId: Int,
        fileId: String?,
        status: Int,
        statusMessage: String?,
        updates: AppUpdates?,
        onPendingUserAction: (ClientRelease?) -> Boolean,
        cancelInstallNotification: () -> Unit,
    ): Boolean {
        if (action != ACTION_INSTALL_STATUS) return false
        if (updates == null || !updates.matchesActiveInstallSession(sessionId, fileId)) return false
        val target =
            updates.state.value.release
                ?.takeIf { it.fileId == fileId }
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            return onPendingUserAction(target)
        }
        cancelInstallNotification()
        val message = installSessionErrorMessage(status, statusMessage)
        updates.reportInstallOutcome(
            target = target,
            error = message,
            failure = if (message != null) UpdateFailure(UpdateIssue.Unavailable) else null,
            fileId = fileId,
            sessionId = sessionId,
        )
        return true
    }

    internal fun dispatchInstallStatus(
        context: Context,
        intent: Intent,
        updates: AppUpdates? = get(context),
        isForeground: Boolean = isAppProcessForeground(context),
        startConfirmActivity: (Intent) -> Unit = { confirm -> context.startActivity(confirm) },
        postFallbackNotification: ((Intent, ClientRelease?) -> Boolean)? = null,
        cancelInstallNotification: () -> Unit = {
            val sid =
                intent.getIntExtra(
                    PackageInstaller.EXTRA_SESSION_ID,
                    intent.getIntExtra(EXTRA_INSTALL_SESSION_ID, PackageInstaller.SessionInfo.INVALID_ID),
                )
            val fid = intent.getStringExtra(EXTRA_FILE_ID)
            if (sid != PackageInstaller.SessionInfo.INVALID_ID && !fid.isNullOrBlank()) {
                cancelInstallConfirmationNotification(context, sid, fid)
            }
        },
    ): Boolean {
        val sessionId =
            intent.getIntExtra(
                PackageInstaller.EXTRA_SESSION_ID,
                intent.getIntExtra(EXTRA_INSTALL_SESSION_ID, PackageInstaller.SessionInfo.INVALID_ID),
            )
        val fileId = intent.getStringExtra(EXTRA_FILE_ID)
        return dispatchInstallStatusValues(
            action = intent.action,
            sessionId = sessionId,
            fileId = fileId,
            status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE),
            statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
            updates = updates,
            onPendingUserAction = { target ->
                val confirmIntent = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                handlePendingUserActionInstall(
                    context = context,
                    confirmIntent = confirmIntent,
                    target = target,
                    updates = updates,
                    isForeground = isForeground,
                    startConfirmActivity = startConfirmActivity,
                    postFallbackNotification = { confirm ->
                        postFallbackNotification?.invoke(confirm, target)
                            ?: postInstallConfirmationNotification(
                                context = context,
                                confirmIntent = confirm,
                                target = target,
                                sessionId = sessionId,
                                updates = updates,
                                fileId = fileId,
                            )
                    },
                    fileId = fileId,
                    sessionId = sessionId,
                )
            },
            cancelInstallNotification = cancelInstallNotification,
        )
    }

    internal fun pauseIntentRequestCode(fileId: String?): Int = fileId?.takeIf(String::isNotBlank)?.hashCode() ?: 0

    internal fun shouldStopDownloadServiceOnPause(
        updates: AppUpdates?,
        fileId: String?,
    ): Boolean = updates == null || updates.pauseManualDownload(fileId)

    internal fun buildDownloadNotification(
        context: Context,
        version: String,
        downloaded: Long,
        total: Long,
        bps: Long,
        fileId: String? = null,
    ): Notification {
        val percent = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
        val speed = formatTransferSpeed(bps)
        val detail =
            buildString {
                if (total > 0L) {
                    append("${formatTransferBytes(downloaded)} / ${formatTransferBytes(total)}")
                } else {
                    append("准备下载…")
                }
                if (speed.isNotEmpty()) append(" · $speed")
            }
        val pauseActionIntent =
            Intent(context, AppUpdateDownloadService::class.java)
                .setAction(ACTION_PAUSE_DOWNLOAD)
                .setData(
                    Uri
                        .Builder()
                        .scheme("hermes-update")
                        .authority("pause")
                        .appendPath(fileId.orEmpty())
                        .build(),
                ).apply {
                    if (!fileId.isNullOrBlank()) putExtra(EXTRA_FILE_ID, fileId)
                }
        val pauseIntent =
            PendingIntent.getService(
                context,
                pauseIntentRequestCode(fileId),
                pauseActionIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val openApp =
            PendingIntent.getActivity(
                context,
                1,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        return NotificationCompat
            .Builder(context, DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(if (version.isNotEmpty()) "正在下载更新 $version" else "正在下载更新")
            .setContentText(detail)
            .setProgress(100, percent, total <= 0L)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(0, "暂停", pauseIntent)
            .build()
    }

    private fun updateDownloadNotificationService(
        app: Context,
        active: Boolean,
        target: ClientRelease?,
        downloaded: Long,
        total: Long,
        bps: Long,
    ) {
        if (!active || target == null) {
            markDownloadServiceStopped()
            runCatching { app.stopService(Intent(app, AppUpdateDownloadService::class.java)) }
            return
        }
        val version = "${target.version}（${target.code}）"
        val now = SystemClock.elapsedRealtime()
        if (!downloadServiceActive) {
            downloadServiceActive = true
            lastDownloadNotifyMs = now
            val intent =
                Intent(app, AppUpdateDownloadService::class.java)
                    .putExtra(EXTRA_FILE_ID, target.fileId)
                    .putExtra(EXTRA_VERSION_LABEL, version)
                    .putExtra(EXTRA_DOWNLOADED_BYTES, downloaded)
                    .putExtra(EXTRA_TOTAL_BYTES, total)
                    .putExtra(EXTRA_BYTES_PER_SECOND, bps)
            runCatching { app.startForegroundService(intent) }.onFailure { markDownloadServiceStopped() }
            return
        }
        val done = total > 0L && downloaded >= total
        if (!done && now - lastDownloadNotifyMs < 1000L) return
        lastDownloadNotifyMs = now
        runCatching {
            app
                .getSystemService(NotificationManager::class.java)
                ?.notify(
                    DOWNLOAD_NOTIFICATION_ID,
                    buildDownloadNotification(app, version, downloaded, total, bps, fileId = target.fileId),
                )
        }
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

    /** Primary Android 14+ install path via PackageInstaller.Session for reliable overwrite updates and status codes. */
    fun installViaSession(
        app: Context,
        file: File,
        target: ClientRelease,
    ) {
        val activeUpdates = get(app)
        if (activeUpdates != null && activeUpdates.isWithdrawn(target.fileId)) {
            throw CancellationException("安装包已撤回")
        }
        val installer = app.packageManager.packageInstaller
        val params =
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(app.packageName)
                setSize(file.length())
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        val sessionId = installer.createSession(params)
        var committed = false
        val copyHandle =
            if (activeUpdates != null) {
                activeUpdates.beginInstallSessionCopy(sessionId, target.fileId)
                    ?: run {
                        runCatching { installer.abandonSession(sessionId) }
                        throw CancellationException("安装包已撤回或已被新版本替换")
                    }
            } else {
                persistActiveInstallSession(app, ActiveInstallSession(sessionId, target.fileId))
                null
            }
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0L, file.length()).use { out ->
                    file.inputStream().use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            if (copyHandle?.cancelled == true ||
                                (activeUpdates != null && !activeUpdates.matchesActiveInstallSession(sessionId, target.fileId))
                            ) {
                                throw CancellationException("安装包已撤回或已被新版本替换")
                            }
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (copyHandle?.cancelled == true ||
                                (activeUpdates != null && !activeUpdates.matchesActiveInstallSession(sessionId, target.fileId))
                            ) {
                                throw CancellationException("安装包已撤回或已被新版本替换")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    session.fsync(out)
                }
                if (activeUpdates != null && !activeUpdates.canCommitInstallSession(sessionId, target.fileId)) {
                    throw CancellationException("安装包已撤回或已被新版本替换")
                }
                val statusIntent =
                    Intent(ACTION_INSTALL_STATUS)
                        .setComponent(ComponentName(app, AppUpdateInstallReceiver::class.java))
                        .putExtra(EXTRA_INSTALL_SESSION_ID, sessionId)
                        .putExtra(EXTRA_FILE_ID, target.fileId)
                val pending =
                    PendingIntent.getBroadcast(
                        app,
                        sessionId,
                        statusIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                session.commit(pending.intentSender)
                committed = true
            }
        } finally {
            if (!committed) {
                cancelInstallConfirmationNotification(app, sessionId, target.fileId)
                if (activeUpdates != null) {
                    activeUpdates.clearActiveInstallSession(sessionId = sessionId, fileId = target.fileId)
                } else {
                    clearActiveInstallSessionIfMatches(app, sessionId, target.fileId)
                }
                runCatching { installer.abandonSession(sessionId) }
            }
        }
    }

    fun installation(
        app: Context,
        file: File,
    ): Intent {
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            .apply {
                clipData = ClipData.newRawUri("Hermes Android APK", uri)
            }
    }
}

class ClientApkProvider : FileProvider()

/** Receives PackageInstaller.Session confirmation prompts and final status/error codes. */
class AppUpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        AndroidUpdates.dispatchInstallStatus(context, intent)
    }
}

/** Keeps manual 275 MB APK downloads running smoothly with live notification progress and pause support. */
class AppUpdateDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        if (intent?.action == AndroidUpdates.ACTION_PAUSE_DOWNLOAD) {
            val fileId = intent.getStringExtra(AndroidUpdates.EXTRA_FILE_ID)
            if (AndroidUpdates.shouldStopDownloadServiceOnPause(AndroidUpdates.get(applicationContext), fileId)) {
                AndroidUpdates.markDownloadServiceStopped()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                AndroidUpdates.DOWNLOAD_CHANNEL_ID,
                "应用更新下载",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                description = "手动下载新版 Hermes Android 安装包时显示进度"
            },
        )
        val fileId = intent?.getStringExtra(AndroidUpdates.EXTRA_FILE_ID)
        val version = intent?.getStringExtra(AndroidUpdates.EXTRA_VERSION_LABEL).orEmpty()
        val downloaded = intent?.getLongExtra(AndroidUpdates.EXTRA_DOWNLOADED_BYTES, 0L) ?: 0L
        val total = intent?.getLongExtra(AndroidUpdates.EXTRA_TOTAL_BYTES, 0L) ?: 0L
        val bps = intent?.getLongExtra(AndroidUpdates.EXTRA_BYTES_PER_SECOND, 0L) ?: 0L
        val notification = AndroidUpdates.buildDownloadNotification(this, version, downloaded, total, bps, fileId = fileId)
        runCatching {
            startForeground(
                AndroidUpdates.DOWNLOAD_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        }.onFailure {
            AndroidUpdates.markDownloadServiceStopped()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        AndroidUpdates.handleDownloadServiceTimeout(applicationContext)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        AndroidUpdates.handleDownloadServiceTimeout(applicationContext)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        AndroidUpdates.markDownloadServiceStopped()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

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
