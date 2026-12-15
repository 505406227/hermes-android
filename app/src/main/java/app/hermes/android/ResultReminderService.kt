package app.hermes.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.UUID

internal data class ResultReminderOwner(
    val storageKey: String,
    val origin: String,
    val userId: String,
)

internal fun Api.reminderOwner(storageKey: String): ResultReminderOwner? {
    val current = identity ?: return null
    if (!AccountStorageScope.forAccount(origin, current).owns(storageKey)) return null
    return ResultReminderOwner(storageKey, origin.toString(), current.userId)
}

internal data class ResultNotification(
    val profile: String,
    val key: String,
)

internal object ResultReminders {
    const val OWNER = "dashboard_account"
    private const val ORIGIN = "dashboard_origin"
    private const val USER = "dashboard_user"
    private const val JOB = 710281
    const val CHANNEL = "mo_task_results"
    private const val ACTION = "app.hermes.android.OPEN_TASK_RESULT"

    fun matches(
        extras: PersistableBundle,
        owner: ResultReminderOwner,
    ): Boolean =
        extras.getString(OWNER) == owner.storageKey &&
            extras.getString(ORIGIN) == owner.origin &&
            extras.getString(USER) == owner.userId

    fun schedule(
        context: Context,
        owner: ResultReminderOwner?,
    ): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        if (owner == null) {
            scheduler.cancel(JOB)
            return true
        }
        if (scheduler.getPendingJob(JOB)?.extras?.let { matches(it, owner) } == true) return true
        val info =
            JobInfo
                .Builder(JOB, ComponentName(context, ResultReminderService::class.java))
                .setExtras(
                    PersistableBundle().apply {
                        putString(OWNER, owner.storageKey)
                        putString(ORIGIN, owner.origin)
                        putString(USER, owner.userId)
                    },
                ).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(15 * 60_000L)
                .setPersisted(true)
                .build()
        return runCatching { scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS }.getOrDefault(false)
    }

    fun enabled(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        val channel =
            NotificationChannel(CHANNEL, "订阅的任务结果", NotificationManager.IMPORTANCE_DEFAULT).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        manager.createNotificationChannel(channel)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun intent(
        context: Context,
        owner: ResultReminderOwner,
        profile: String,
        key: String,
    ): Intent =
        Intent(context, MainActivity::class.java)
            .setAction(ACTION)
            .setData(
                Uri
                    .Builder()
                    .scheme("mo-task-result")
                    .authority("inbox")
                    .appendPath(owner.storageKey)
                    .appendPath(profile)
                    .appendPath(key)
                    .build(),
            ).putExtra(ORIGIN, owner.origin)
            .putExtra(USER, owner.userId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun notify(
        context: Context,
        owner: ResultReminderOwner,
        profile: String,
        key: String,
    ) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (!enabled(context)) return
        val intent = intent(context, owner, profile, key)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification =
            Notification
                .Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.hermes_foreground)
                .setContentTitle("${context.getString(R.string.app_name)} 有新的任务结果")
                .setContentText("点开查看已订阅任务的结果")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify("${owner.storageKey}/$profile/$key", JOB, notification)
        } catch (_: SecurityException) {
            // Android can revoke the notification permission between the check and publication.
        }
    }

    fun cancel(
        context: Context,
        storageKey: String,
        result: TaskResult,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.cancel("$storageKey/${result.source.profile}/${result.key}", JOB)
        // The previous app version used only the account key and result id.
        manager.cancel("$storageKey/${result.key}", JOB)
    }

    fun take(
        intent: Intent?,
        owner: ResultReminderOwner?,
    ): ResultNotification? {
        if (intent?.action != ACTION) return null
        val uri = intent.data
        val origin = intent.getStringExtra(ORIGIN)
        val userId = intent.getStringExtra(USER)
        intent.action = null
        intent.data = null
        intent.removeExtra(ORIGIN)
        intent.removeExtra(USER)
        if (owner == null || origin != owner.origin || userId != owner.userId) return null
        if (uri?.scheme != "mo-task-result" || uri.host != "inbox") return null
        val path = uri.pathSegments
        if (path.size != 3 || path[0] != owner.storageKey || !nativeProfileName.matches(path[1])) return null
        val key = path[2]
        if (runCatching { UUID.fromString(key).toString() }.getOrNull() != key) return null
        return ResultNotification(path[1], key)
    }
}

class ResultReminderService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var check: Job? = null
    private var checkingOwner: ResultReminderOwner? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val sessions = DashboardSessions.get(this)
        val account = sessions.account ?: return false
        val owner = account.reminderOwner
        if (!ResultReminders.matches(params.extras, owner)) return false
        val api = account.api
        if (!api.hasSession()) {
            sessions.signOut(api, LOGIN_EXPIRED_MESSAGE)
            return false
        }
        val inbox = ResultInboxStore.get(this, owner.storageKey)
        if (!inbox.activeFor(owner) ||
            inbox.state.value.subscriptions.values
                .none(ResultSource::canPoll)
        ) {
            return false
        }
        val generation = inbox.generation
        check?.cancel()
        checkingOwner = owner
        check =
            scope.launch {
                try {
                    refreshSubscribedResults(account, inbox)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is ApiException &&
                        failure.httpCode == 401 &&
                        sessions.account === account &&
                        generation == inbox.generation
                    ) {
                        sessions.signOut(api, LOGIN_EXPIRED_MESSAGE)
                    }
                }
                checkingOwner = null
                jobFinished(params, false)
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        checkingOwner?.takeIf { ResultReminders.matches(params.extras, it) }?.let {
            check?.cancel()
            checkingOwner = null
        }
        val active = DashboardSessions.get(this).account ?: return false
        return ResultReminders.matches(params.extras, active.reminderOwner)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
