package app.navi.sadatv.core.downloads

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters

object DvrReceiversContract {
    const val ACTION_TRIGGER_DVR_ALARM = "app.navi.sadatv.action.TRIGGER_DVR_ALARM"
    const val EXTRA_JOB_ID = "extra_dvr_job_id"
    const val RESCHEDULE_WORK_NAME = "sadatv_dvr_reschedule"
}

/**
 * Triggered by [android.app.AlarmManager] when a scheduled EPG DVR recording starts.
 */
class DvrAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != DvrReceiversContract.ACTION_TRIGGER_DVR_ALARM) return
        val jobId = intent.getStringExtra(DvrReceiversContract.EXTRA_JOB_ID)
        if (jobId.isNullOrBlank()) return
        DvrRecordingService.startRecording(context, jobId)
    }
}

/**
 * Re-registers pending DVR alarms after device reboot or app update without blocking
 * the broadcast receiver main thread.
 */
class DvrBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED
        ) {
            val request = OneTimeWorkRequestBuilder<DvrRescheduleWorker>().build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                DvrReceiversContract.RESCHEDULE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }
    }
}

class DvrRescheduleWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val scheduler = DvrRuntimeRegistry.getSchedulerOrNull() ?: return Result.success()
        runCatching { scheduler.reschedulePendingAlarms() }
        return Result.success()
    }
}
