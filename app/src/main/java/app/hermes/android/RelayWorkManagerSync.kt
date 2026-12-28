package app.hermes.android

import android.app.job.JobScheduler
import android.content.Context
import android.content.SharedPreferences
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

internal const val WORK_RELAY_PERIODIC = "hermes.relay.sync.periodic"
internal const val WORK_RELAY_IMMEDIATE = "hermes.relay.sync.immediate"
internal const val WORK_UPDATE_CHECK_PERIODIC = "hermes.updates.check.periodic"
internal const val WORK_UPDATE_FETCH = "hermes.updates.fetch"
internal const val WORK_CONNECTOR_WAKE_PREFIX = "hermes.connector.wake."
internal const val EXTRA_RELAY_URGENT = "urgent"
internal const val MAX_RELAY_SYNC_RETRIES = 4
internal const val MAX_UPDATE_FETCH_RETRIES = 3

private const val WORK_MIGRATION_PREFS = "hermes_workmanager_migration"
private const val WORK_MIGRATION_DONE_KEY = "legacy_jobscheduler_cancelled_v1"

/** Legacy JobScheduler IDs previously owned by `RelayJobs.kt` and `AndroidUpdates.kt`. */
internal val LEGACY_JOB_SCHEDULER_IDS: List<Int> =
    listOf(
        AndroidUpdates.Hourly,
        AndroidUpdates.Fetch,
        RelayJobs.PERIODIC,
        RelayJobs.IMMEDIATE,
    )

internal fun connectorWakeWorkName(deviceId: String): String = "$WORK_CONNECTOR_WAKE_PREFIX$deviceId"

internal fun buildRelayPeriodicWorkRequest(): PeriodicWorkRequest =
    PeriodicWorkRequestBuilder<RelaySyncWorker>(15, TimeUnit.MINUTES)
        .setConstraints(
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        .addTag(WORK_RELAY_PERIODIC)
        .build()

internal fun buildRelayImmediateWorkRequest(urgent: Boolean): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<RelaySyncWorker>()
        .setConstraints(
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        .setInputData(workDataOf(EXTRA_RELAY_URGENT to urgent))
        .apply {
            if (urgent) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.addTag(WORK_RELAY_IMMEDIATE)
        .build()

internal fun buildUpdateCheckWorkRequest(): PeriodicWorkRequest =
    PeriodicWorkRequestBuilder<AppUpdateCheckWorker>(
        UpdateInterval,
        TimeUnit.MILLISECONDS,
        5L * 60_000L,
        TimeUnit.MILLISECONDS,
    ).setConstraints(
        Constraints
            .Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build(),
    ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .addTag(WORK_UPDATE_CHECK_PERIODIC)
        .build()

internal fun buildUpdateFetchWorkRequest(): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<AppUpdateFetchWorker>()
        .setConstraints(
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresStorageNotLow(true)
                .build(),
        ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .addTag(WORK_UPDATE_FETCH)
        .build()

internal fun buildConnectorWakeWorkRequest(
    deviceId: String,
    profile: String? = null,
    initialDelayMs: Long = 0L,
    retryAttempt: Int = 0,
): OneTimeWorkRequest {
    val validated = ConnectorWakePayload(deviceId = deviceId, profile = profile)
    return OneTimeWorkRequestBuilder<MobileConnectorWakeWorker>()
        .setConstraints(
            Constraints
                .Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build(),
        ).apply {
            if (initialDelayMs > 0L) {
                setInitialDelay(initialDelayMs, TimeUnit.MILLISECONDS)
            } else {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
        .setInputData(
            workDataOf(
                EXTRA_CONNECTOR_WAKE_DEVICE_ID to validated.deviceId,
                EXTRA_CONNECTOR_WAKE_PROFILE to validated.profile.orEmpty(),
                EXTRA_CONNECTOR_WAKE_RETRY_ATTEMPT to retryAttempt,
            ),
        ).addTag(connectorWakeWorkName(validated.deviceId))
        .build()
}

internal interface RelayWorkScheduler {
    fun enqueueUniquePeriodic(
        uniqueWorkName: String,
        policy: ExistingPeriodicWorkPolicy,
        request: PeriodicWorkRequest,
    )

    fun enqueueUniqueOneTime(
        uniqueWorkName: String,
        policy: ExistingWorkPolicy,
        request: OneTimeWorkRequest,
    )

    fun enqueueConnectorWake(
        uniqueWorkName: String,
        request: OneTimeWorkRequest,
    ) = enqueueUniqueOneTime(uniqueWorkName, ExistingWorkPolicy.KEEP, request)

    fun cancelUniqueWork(uniqueWorkName: String)
}

internal class AndroidWorkManagerScheduler(
    context: Context,
) : RelayWorkScheduler {
    private val manager by lazy { WorkManager.getInstance(context.applicationContext) }

    override fun enqueueUniquePeriodic(
        uniqueWorkName: String,
        policy: ExistingPeriodicWorkPolicy,
        request: PeriodicWorkRequest,
    ) {
        manager.enqueueUniquePeriodicWork(uniqueWorkName, policy, request)
    }

    override fun enqueueUniqueOneTime(
        uniqueWorkName: String,
        policy: ExistingWorkPolicy,
        request: OneTimeWorkRequest,
    ) {
        manager.enqueueUniqueWork(uniqueWorkName, policy, request)
    }

    override fun cancelUniqueWork(uniqueWorkName: String) {
        manager.cancelUniqueWork(uniqueWorkName)
    }
}

internal interface LegacyJobCanceller {
    fun cancelJob(jobId: Int)
}

internal class AndroidLegacyJobCanceller(
    context: Context,
) : LegacyJobCanceller {
    private val scheduler = context.applicationContext.getSystemService(JobScheduler::class.java)

    override fun cancelJob(jobId: Int) {
        runCatching { scheduler?.cancel(jobId) }
    }
}

internal interface MigrationFlagStore {
    fun isMigrated(): Boolean

    fun markMigrated()
}

internal class SharedPrefsMigrationFlagStore(
    private val prefs: SharedPreferences,
) : MigrationFlagStore {
    override fun isMigrated(): Boolean = prefs.getBoolean(WORK_MIGRATION_DONE_KEY, false)

    override fun markMigrated() {
        prefs.edit().putBoolean(WORK_MIGRATION_DONE_KEY, true).commit()
    }
}

/**
 * T5 WorkManager 2.12.0 migration engine replacing raw `JobScheduler` usage in `RelayJobs.kt`
 * and `AndroidUpdates.kt`. Provides unique-work deduplication, exponential backoff, expedited
 * wake execution, and one-time upgrade cleanup of all 4 legacy JobScheduler IDs.
 */
internal object RelayWorkManagerSync {
    fun migrateFromLegacyJobScheduler(
        canceller: LegacyJobCanceller,
        flagStore: MigrationFlagStore,
    ): Boolean {
        if (flagStore.isMigrated()) return false
        for (jobId in LEGACY_JOB_SCHEDULER_IDS) {
            canceller.cancelJob(jobId)
        }
        flagStore.markMigrated()
        return true
    }

    fun migrateFromLegacyJobScheduler(context: Context): Boolean {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(WORK_MIGRATION_PREFS, Context.MODE_PRIVATE)
        return migrateFromLegacyJobScheduler(
            canceller = AndroidLegacyJobCanceller(app),
            flagStore = SharedPrefsMigrationFlagStore(prefs),
        )
    }

    /** Arms periodic relay sync when enrolled or cleanup is pending; cancels when idle. */
    fun armRelayPeriodic(
        hasActiveWork: Boolean,
        scheduler: RelayWorkScheduler,
    ) {
        if (!hasActiveWork) {
            scheduler.cancelUniqueWork(WORK_RELAY_PERIODIC)
            return
        }
        scheduler.enqueueUniquePeriodic(
            uniqueWorkName = WORK_RELAY_PERIODIC,
            policy = ExistingPeriodicWorkPolicy.KEEP,
            request = buildRelayPeriodicWorkRequest(),
        )
    }

    fun armRelayPeriodic(context: Context) {
        val app = context.applicationContext
        migrateFromLegacyJobScheduler(app)
        val hasWork = PushRelayStore(app).all().isNotEmpty() || RelayFirebaseClient.cleanupPending(app)
        armRelayPeriodic(hasActiveWork = hasWork, scheduler = AndroidWorkManagerScheduler(app))
    }

    /** Enqueues deduplicated immediate/expedited relay sync work. */
    fun requestRelayImmediate(
        hasActiveWork: Boolean,
        urgent: Boolean,
        scheduler: RelayWorkScheduler,
    ) {
        if (!hasActiveWork) {
            scheduler.cancelUniqueWork(WORK_RELAY_PERIODIC)
            scheduler.cancelUniqueWork(WORK_RELAY_IMMEDIATE)
            return
        }
        armRelayPeriodic(hasActiveWork = true, scheduler = scheduler)
        val policy = if (urgent) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP
        scheduler.enqueueUniqueOneTime(
            uniqueWorkName = WORK_RELAY_IMMEDIATE,
            policy = policy,
            request = buildRelayImmediateWorkRequest(urgent = urgent),
        )
    }

    fun requestRelayImmediate(
        context: Context,
        urgent: Boolean = false,
    ) {
        val app = context.applicationContext
        migrateFromLegacyJobScheduler(app)
        val hasWork = PushRelayStore(app).all().isNotEmpty() || RelayFirebaseClient.cleanupPending(app)
        requestRelayImmediate(
            hasActiveWork = hasWork,
            urgent = urgent,
            scheduler = AndroidWorkManagerScheduler(app),
        )
    }

    /** Schedules periodic update checks with `KEEP` (never resets interval) and unmetered fetch when enabled. */
    fun scheduleUpdates(
        automaticDownload: Boolean,
        scheduler: RelayWorkScheduler,
    ) {
        scheduler.enqueueUniquePeriodic(
            uniqueWorkName = WORK_UPDATE_CHECK_PERIODIC,
            policy = ExistingPeriodicWorkPolicy.KEEP,
            request = buildUpdateCheckWorkRequest(),
        )
        if (automaticDownload) {
            scheduler.enqueueUniqueOneTime(
                uniqueWorkName = WORK_UPDATE_FETCH,
                policy = ExistingWorkPolicy.KEEP,
                request = buildUpdateFetchWorkRequest(),
            )
        } else {
            scheduler.cancelUniqueWork(WORK_UPDATE_FETCH)
        }
    }

    fun scheduleUpdates(
        context: Context,
        automaticDownload: Boolean,
    ) {
        val app = context.applicationContext
        migrateFromLegacyJobScheduler(app)
        scheduleUpdates(
            automaticDownload = automaticDownload,
            scheduler = AndroidWorkManagerScheduler(app),
        )
    }

    fun cancelUpdateDownload(scheduler: RelayWorkScheduler) {
        scheduler.cancelUniqueWork(WORK_UPDATE_FETCH)
    }

    fun cancelUpdateDownload(context: Context) {
        cancelUpdateDownload(AndroidWorkManagerScheduler(context.applicationContext))
    }
}

private const val EXTRA_RELAY_SYNC_RETRY_ATTEMPT = "relay_sync_retry_attempt"

internal fun relaySyncWorkerOutcome(
    done: Boolean,
    runAttemptCount: Int,
): ListenableWorker.Result =
    when {
        done -> ListenableWorker.Result.success()
        runAttemptCount < MAX_RELAY_SYNC_RETRIES -> ListenableWorker.Result.retry()
        else -> ListenableWorker.Result.failure()
    }

class RelaySyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val scheduledAttempt = inputData.getInt(EXTRA_RELAY_SYNC_RETRY_ATTEMPT, 0)
        val effectiveAttempt = scheduledAttempt + runAttemptCount
        val outcome =
            try {
                withTimeoutOrNull(90_000L) { RelayJobs.drainDetailed(applicationContext) }
                    ?: PushRelayCoordinator.SyncOutcome(complete = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                PushRelayCoordinator.SyncOutcome(complete = false)
            }
        val delayMs = outcome.retryAfterMs?.takeIf { it > 0L }
        if (!outcome.complete && delayMs != null && effectiveAttempt < MAX_RELAY_SYNC_RETRIES) {
            val delayed =
                OneTimeWorkRequestBuilder<RelaySyncWorker>()
                    .setConstraints(
                        Constraints
                            .Builder()
                            .setRequiredNetworkType(NetworkType.CONNECTED)
                            .build(),
                    ).setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .setInputData(workDataOf(EXTRA_RELAY_SYNC_RETRY_ATTEMPT to (effectiveAttempt + 1)))
                    .addTag(WORK_RELAY_IMMEDIATE)
                    .build()
            val scheduled =
                runCatching {
                    WorkManager
                        .getInstance(applicationContext)
                        .enqueueUniqueWork(
                            WORK_RELAY_IMMEDIATE,
                            ExistingWorkPolicy.APPEND_OR_REPLACE,
                            delayed,
                        ).result
                        .get(5, TimeUnit.SECONDS)
                    true
                }.getOrDefault(false)
            return if (scheduled) Result.success() else Result.retry()
        }
        return relaySyncWorkerOutcome(done = outcome.complete, runAttemptCount = effectiveAttempt)
    }
}

class AppUpdateCheckWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val updates = AndroidUpdates.get(applicationContext) ?: return Result.success()
        return try {
            DeviceNetwork.duringWork(applicationContext) { updates.check(automatic = true).await() }
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Result.success()
        }
    }
}

class AppUpdateFetchWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val updates = AndroidUpdates.get(applicationContext) ?: return Result.success()
        if (!updates.automatic.value) return Result.success()
        val downloaded =
            try {
                DeviceNetwork.duringWork(applicationContext) { updates.backgroundDownload() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        return when {
            downloaded -> Result.success()
            updates.automatic.value && runAttemptCount < MAX_UPDATE_FETCH_RETRIES -> Result.retry()
            else -> Result.success()
        }
    }
}
