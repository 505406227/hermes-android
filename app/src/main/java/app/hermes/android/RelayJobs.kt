package app.hermes.android

import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

internal object RelayJobs {
    internal const val PERIODIC = 710284
    internal const val IMMEDIATE = 710285
    private val revision = AtomicLong()

    /** Cancels legacy JobScheduler jobs once during upgrade to WorkManager 2.12.0. */
    fun cancelLegacyJob(context: Context): Boolean =
        runCatching { RelayWorkManagerSync.migrateFromLegacyJobScheduler(context.applicationContext) }
            .getOrDefault(false)

    /** No scheduled work until the first explicit device enrollment; delegates to WorkManager 2.12.0. */
    fun arm(context: Context): Boolean =
        runCatching {
            RelayWorkManagerSync.armRelayPeriodic(context.applicationContext)
            true
        }.getOrDefault(false)

    internal fun armWithScheduler(
        hasActiveWork: Boolean,
        scheduler: RelayWorkScheduler,
        legacyCanceller: LegacyJobCanceller? = null,
        flagStore: MigrationFlagStore? = null,
    ) {
        if (legacyCanceller != null && flagStore != null) {
            RelayWorkManagerSync.migrateFromLegacyJobScheduler(legacyCanceller, flagStore)
        }
        RelayWorkManagerSync.armRelayPeriodic(hasActiveWork = hasActiveWork, scheduler = scheduler)
    }

    fun request(
        context: Context,
        urgent: Boolean = false,
    ) {
        val app = context.applicationContext
        if (PushRelayStore(app).all().isEmpty() && !RelayFirebaseClient.cleanupPending(app)) {
            runCatching { RelayWorkManagerSync.armRelayPeriodic(app) }
            return
        }
        revision.incrementAndGet()
        runCatching { RelayWorkManagerSync.requestRelayImmediate(app, urgent = urgent) }
    }

    internal fun requestWithScheduler(
        hasActiveWork: Boolean,
        urgent: Boolean,
        scheduler: RelayWorkScheduler,
        legacyCanceller: LegacyJobCanceller? = null,
        flagStore: MigrationFlagStore? = null,
    ) {
        if (legacyCanceller != null && flagStore != null) {
            RelayWorkManagerSync.migrateFromLegacyJobScheduler(legacyCanceller, flagStore)
        }
        if (hasActiveWork) revision.incrementAndGet()
        RelayWorkManagerSync.requestRelayImmediate(
            hasActiveWork = hasActiveWork,
            urgent = urgent,
            scheduler = scheduler,
        )
    }

    suspend fun drain(context: Context): Boolean = drainDetailed(context).complete

    internal suspend fun drainDetailed(context: Context): PushRelayCoordinator.SyncOutcome =
        DeviceNetwork.duringWork(context) { drainPending(context) }

    private suspend fun drainPending(context: Context): PushRelayCoordinator.SyncOutcome {
        var maxRetryMs: Long? = null
        repeat(3) {
            val before = revision.get()
            val outcome = PushRelayCoordinator.syncDetailed(context)
            outcome.retryAfterMs?.takeIf { it > 0L }?.let { wait ->
                maxRetryMs = maxOf(maxRetryMs ?: 0L, wait)
            }
            RelayFirebaseClient.cleanup(context)
            if (before == revision.get()) {
                val effectiveRetry = if (outcome.complete) null else maxRetryMs
                return PushRelayCoordinator.SyncOutcome(outcome.complete, effectiveRetry)
            }
        }
        return PushRelayCoordinator.SyncOutcome(complete = false, retryAfterMs = maxRetryMs)
    }
}

/** Legacy JobService retained for in-place upgrade transitions; migrates immediately to WorkManager. */
class RelaySyncJob : JobService() {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        RelayJobs.cancelLegacyJob(applicationContext)
        val id = params.jobId
        running.remove(id)?.cancel()
        running[id] =
            work.launch {
                val done =
                    try {
                        withTimeoutOrNull(90_000L) { RelayJobs.drain(applicationContext) } == true
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                running.remove(id)
                jobFinished(params, !done && id == RelayJobs.IMMEDIATE)
            }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return params.jobId == RelayJobs.IMMEDIATE
    }

    override fun onDestroy() {
        work.cancel()
        super.onDestroy()
    }
}
