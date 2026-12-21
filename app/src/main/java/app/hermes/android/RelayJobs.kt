package app.hermes.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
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

    private fun job(
        context: Context,
        id: Int,
    ) = JobInfo
        .Builder(id, ComponentName(context, RelaySyncJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)

    /** No scheduled service until the first explicit device enrollment. */
    fun arm(context: Context): Boolean =
        runCatching {
            val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
            if (PushRelayStore(context).all().isEmpty() && !RelayFirebaseClient.cleanupPending(context)) {
                if (jobs.getPendingJob(PERIODIC) != null) jobs.cancel(PERIODIC)
                return@runCatching true
            }
            if (jobs.getPendingJob(PERIODIC) == null) {
                val periodic = job(context, PERIODIC).setPeriodic(JobInfo.getMinPeriodMillis()).setPersisted(true).build()
                return@runCatching jobs.schedule(periodic) == JobScheduler.RESULT_SUCCESS
            }
            true
        }.getOrDefault(false)

    fun request(
        context: Context,
        urgent: Boolean = false,
    ) {
        if (PushRelayStore(context).all().isEmpty() && !RelayFirebaseClient.cleanupPending(context)) return
        revision.incrementAndGet()
        arm(context)
        runCatching {
            val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
            if (jobs.getPendingJob(IMMEDIATE) != null) return
            if (urgent) {
                val expedited = job(context, IMMEDIATE).setExpedited(true).build()
                if (runCatching { jobs.schedule(expedited) }.getOrNull() == JobScheduler.RESULT_SUCCESS) return
            }
            jobs.schedule(job(context, IMMEDIATE).build())
        }
    }

    suspend fun drain(context: Context): Boolean {
        repeat(3) {
            val before = revision.get()
            val complete = PushRelayCoordinator.sync(context)
            RelayFirebaseClient.cleanup(context)
            if (before == revision.get()) return complete
        }
        return false
    }
}

class RelaySyncJob : JobService() {
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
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
