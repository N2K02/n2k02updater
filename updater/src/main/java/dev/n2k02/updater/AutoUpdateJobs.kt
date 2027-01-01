package dev.n2k02.updater

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Job

/** System-coalesced opt-in checks, no new WorkManager dependency or always-running service.
 * Hosts MUST register the current configured controller from Application.onCreate.
 * If the process has no registered, fully initialized host guard, the job does nothing.
 */
internal object AutoUpdateJobs {
    const val CHECK_INTERVAL_MS = 60L * 60 * 1000
    private const val JOB_ID = 0x4e324b02
    private var current: UpdaterController? = null
    fun register(context: Context, controller: UpdaterController, enabled: Boolean) {
        current = controller
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (!enabled) {
            runCatching { scheduler.cancel(JOB_ID) }
            return
        }
        if (runCatching { scheduler.getPendingJob(JOB_ID) }.getOrNull() != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, AutoUpdateJobService::class.java))
            .setPeriodic(CHECK_INTERVAL_MS, 15L * 60 * 1000)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setRequiresBatteryNotLow(true)
            .build()
        runCatching { scheduler.schedule(job) }
    }

    fun currentController(): UpdaterController? = current
}

/** Protected by the system signature-level BIND_JOB_SERVICE permission. */
class AutoUpdateJobService : JobService() {
    private var owner: UpdaterController? = null
    private var job: Job? = null
    private var parameters: JobParameters? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onStartJob(params: JobParameters): Boolean {
        val controller = AutoUpdateJobs.currentController() ?: return false
        val work = controller.beginScheduledAutoCheck() ?: return false
        owner = controller
        job = work
        parameters = params
        work.invokeOnCompletion {
            main.post {
                if (job === work && parameters === params) {
                    owner = null
                    job = null
                    parameters = null
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val active = job
        val controller = owner
        job = null
        owner = null
        parameters = null
        if (active != null) controller?.stopScheduledAutoCheck(active)
        return false // existing periodic job, not an immediate retry storm
    }
}
