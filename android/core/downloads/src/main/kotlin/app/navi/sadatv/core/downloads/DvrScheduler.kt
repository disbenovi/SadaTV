package app.navi.sadatv.core.downloads

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.DvrJob
import uniffi.tivi_core.DvrScheduleResult
import uniffi.tivi_core.DvrStatus
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import java.io.File
import java.net.URI

/**
 * Bridge over [TiviEngineInterface] for DVR scheduling, recording status persistence,
 * and playback source resolution so [DvrScheduler] and [DvrRecordingService] are unit-testable.
 */
interface DvrEngineBridge {
    fun scheduleDvrRecording(
        channelId: String,
        programId: String?,
        title: String,
        startTs: Long,
        endTs: Long,
        nowTs: Long,
    ): DvrScheduleResult

    fun startInstantDvr(
        channelId: String,
        title: String,
        nowTs: Long,
        maxDurationSecs: Long,
    ): DvrScheduleResult

    fun updateDvrStatus(
        jobId: String,
        status: DvrStatus,
        bytesRecorded: Long,
        localUri: String?,
        errorReason: String?,
    )

    fun cancelDvrJob(jobId: String)

    fun deleteDvrJob(jobId: String): String?

    fun listDvrJobs(): List<DvrJob>

    fun listPendingDvrAlarms(nowTs: Long): List<DvrJob>

    fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource

    fun getAppSettings(): AppSettings
}

class TiviEngineDvrBridge(
    private val engine: TiviEngineInterface,
) : DvrEngineBridge {
    override fun scheduleDvrRecording(
        channelId: String,
        programId: String?,
        title: String,
        startTs: Long,
        endTs: Long,
        nowTs: Long,
    ): DvrScheduleResult = engine.scheduleDvrRecording(
        channelId = channelId,
        programId = programId,
        title = title,
        startTs = startTs,
        endTs = endTs,
        nowTs = nowTs,
    )

    override fun startInstantDvr(
        channelId: String,
        title: String,
        nowTs: Long,
        maxDurationSecs: Long,
    ): DvrScheduleResult = engine.startInstantDvr(
        channelId = channelId,
        title = title,
        nowTs = nowTs,
        maxDurationSecs = maxDurationSecs,
    )

    override fun updateDvrStatus(
        jobId: String,
        status: DvrStatus,
        bytesRecorded: Long,
        localUri: String?,
        errorReason: String?,
    ) {
        engine.updateDvrStatus(
            jobId = jobId,
            status = status,
            bytesRecorded = bytesRecorded,
            localUri = localUri,
            errorReason = errorReason,
        )
    }

    override fun cancelDvrJob(jobId: String) = engine.cancelDvrJob(jobId)

    override fun deleteDvrJob(jobId: String): String? = engine.deleteDvrJob(jobId)

    override fun listDvrJobs(): List<DvrJob> = engine.listDvrJobs()

    override fun listPendingDvrAlarms(nowTs: Long): List<DvrJob> = engine.listPendingDvrAlarms(nowTs)

    override fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = engine.resolvePlaybackSource(streamId, kind, includeHidden)

    override fun getAppSettings(): AppSettings = engine.getAppSettings()
}

/**
 * Abstraction over Android [AlarmManager] and [DvrRecordingService] start/stop hooks
 * for deterministic JVM testing.
 */
interface DvrAlarmGateway {
    fun scheduleExactAlarm(jobId: String, triggerAtMillis: Long)
    fun cancelAlarm(jobId: String)
    fun startRecording(jobId: String)
    fun stopRecording(jobId: String)
}

class AndroidDvrAlarmGateway(
    context: Context,
) : DvrAlarmGateway {
    private val appContext = context.applicationContext
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    override fun scheduleExactAlarm(jobId: String, triggerAtMillis: Long) {
        val pendingIntent = buildAlarmPendingIntent(jobId)
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }
        if (canExact) {
            runCatching {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent,
                )
            }.onFailure {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent,
                )
            }
        } else {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent,
            )
        }
    }

    override fun cancelAlarm(jobId: String) {
        val pendingIntent = buildAlarmPendingIntent(jobId)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    override fun startRecording(jobId: String) {
        DvrRecordingService.startRecording(appContext, jobId)
    }

    override fun stopRecording(jobId: String) {
        DvrRecordingService.stopRecording(appContext, jobId)
    }

    private fun buildAlarmPendingIntent(jobId: String): PendingIntent {
        val intent = Intent(appContext, DvrAlarmReceiver::class.java).apply {
            action = DvrReceiversContract.ACTION_TRIGGER_DVR_ALARM
            putExtra(DvrReceiversContract.EXTRA_JOB_ID, jobId)
        }
        val requestCode = (jobId.hashCode() and 0x7fffffff)
        return PendingIntent.getBroadcast(
            appContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/**
 * Coordinates instant and EPG-scheduled Live TV DVR recordings, enforcing disk-space
 * reserves, hard duration caps, conflict visibility, and boot-time alarm recovery.
 */
class DvrScheduler(
    private val bridge: DvrEngineBridge,
    private val alarmGateway: DvrAlarmGateway,
    private val storageGuard: OfflineStorageGuard,
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    fun startInstantRecording(
        channelId: String,
        title: String,
    ): Result<DvrScheduleResult> = runCatching {
        val settings = bridge.getAppSettings()
        val storageCheck = storageGuard.checkStorage(reserveBytes = settings.storageReserveBytes)
        if (!storageCheck.allowed) {
            throw InsufficientStorageException(storageCheck.message)
        }
        val nowTs = clockEpochSeconds()
        val maxDurationSecs = settings.dvrMaxDurationSecs.coerceIn(MIN_DURATION_SECS, HARD_MAX_DURATION_SECS)
        val result = bridge.startInstantDvr(
            channelId = channelId,
            title = title,
            nowTs = nowTs,
            maxDurationSecs = maxDurationSecs,
        )
        alarmGateway.startRecording(result.job.id)
        result
    }

    fun scheduleProgramRecording(
        channelId: String,
        programId: String?,
        title: String,
        startTs: Long,
        endTs: Long,
    ): Result<DvrScheduleResult> = runCatching {
        val settings = bridge.getAppSettings()
        val storageCheck = storageGuard.checkStorage(reserveBytes = settings.storageReserveBytes)
        if (!storageCheck.allowed) {
            throw InsufficientStorageException(storageCheck.message)
        }
        val nowTs = clockEpochSeconds()
        val maxDurationSecs = settings.dvrMaxDurationSecs.coerceIn(MIN_DURATION_SECS, HARD_MAX_DURATION_SECS)
        val effectiveStart = startTs.coerceAtLeast(nowTs)
        val cappedEnd = endTs.coerceAtMost(effectiveStart + maxDurationSecs)
        if (cappedEnd <= effectiveStart) {
            throw IllegalArgumentException("Recording end time must be after start time")
        }

        val result = bridge.scheduleDvrRecording(
            channelId = channelId,
            programId = programId,
            title = title,
            startTs = effectiveStart,
            endTs = cappedEnd,
            nowTs = nowTs,
        )
        if (result.job.startTs <= nowTs + IMMEDIATE_START_LEAD_SECS) {
            alarmGateway.startRecording(result.job.id)
        } else {
            alarmGateway.scheduleExactAlarm(result.job.id, result.job.startTs * 1000L)
        }
        result
    }

    fun cancelRecording(jobId: String): Result<Unit> = runCatching {
        alarmGateway.cancelAlarm(jobId)
        alarmGateway.stopRecording(jobId)
        bridge.cancelDvrJob(jobId)
    }

    fun deleteRecording(jobId: String): Result<Boolean> = runCatching {
        alarmGateway.cancelAlarm(jobId)
        alarmGateway.stopRecording(jobId)
        val localUri = bridge.deleteDvrJob(jobId)
        if (localUri != null) {
            deleteLocalFile(localUri)
        } else {
            false
        }
    }

    fun reschedulePendingAlarms(): Int {
        val nowTs = clockEpochSeconds()
        val pending = bridge.listPendingDvrAlarms(nowTs)
        var scheduledCount = 0
        for (job in pending) {
            if (job.status != DvrStatus.SCHEDULED) continue
            if (job.endTs <= nowTs) {
                bridge.updateDvrStatus(
                    jobId = job.id,
                    status = DvrStatus.FAILED,
                    bytesRecorded = job.bytesRecorded,
                    localUri = job.localUri,
                    errorReason = "Missed scheduled recording window while device was offline",
                )
                continue
            }
            if (job.startTs <= nowTs + IMMEDIATE_START_LEAD_SECS) {
                alarmGateway.startRecording(job.id)
            } else {
                alarmGateway.scheduleExactAlarm(job.id, job.startTs * 1000L)
            }
            scheduledCount++
        }
        return scheduledCount
    }

    fun listJobs(): List<DvrJob> = bridge.listDvrJobs()

    private fun deleteLocalFile(uriString: String): Boolean {
        val file = runCatching {
            if (uriString.startsWith("file:")) File(URI(uriString)) else File(uriString)
        }.getOrNull() ?: return false
        return if (file.exists()) file.delete() else false
    }

    companion object {
        const val MIN_DURATION_SECS: Long = 60L
        const val HARD_MAX_DURATION_SECS: Long = 14_400L // 4 hours
        const val IMMEDIATE_START_LEAD_SECS: Long = 5L
    }
}
