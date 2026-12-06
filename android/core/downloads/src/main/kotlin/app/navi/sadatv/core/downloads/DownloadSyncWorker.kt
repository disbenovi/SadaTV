package app.navi.sadatv.core.downloads

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

data class SyncExecutionSummary(
    val queuedCount: Int = 0,
    val deletedCount: Int = 0,
    val skippedWifiCount: Int = 0,
    val skippedStorageCount: Int = 0,
    val failedCount: Int = 0,
)

/**
 * Pure coordinator executing `TiviEngine.computeDownloadSyncPlan()` actions
 * across [OfflineDownloadManager] and [OfflineStorageGuard].
 */
class DownloadSyncExecutor(
    private val engineBridge: DownloadEngineBridge,
    private val downloadManager: OfflineDownloadManager,
    private val storageGuard: OfflineStorageGuard,
    private val isUnmeteredWifi: () -> Boolean = { true },
) {
    suspend fun execute(): SyncExecutionSummary {
        val plan = engineBridge.computeDownloadSyncPlan()
        val rulesBySeries = engineBridge.listDownloadSyncRules().associateBy { it.seriesId }

        var queuedCount = 0
        var deletedCount = 0
        var skippedWifiCount = 0
        var skippedStorageCount = 0
        var failedCount = 0

        // Execute DELETE actions first to reclaim disk space before queueing new episodes.
        val deleteActions = plan.filter { it.actionKind.equals(ACTION_DELETE, ignoreCase = true) }
        val queueActions = plan.filter { it.actionKind.equals(ACTION_QUEUE, ignoreCase = true) }

        for (action in deleteActions) {
            val taskId = action.downloadTaskId
            if (taskId.isNullOrBlank()) continue
            try {
                downloadManager.deleteDownload(taskId)
                deletedCount++
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                failedCount++
            }
        }

        val reserveBytes = runCatching { engineBridge.getAppSettings().storageReserveBytes }
            .getOrDefault(OfflineStorageGuard.DEFAULT_RESERVE_BYTES)

        for (action in queueActions) {
            val rule = rulesBySeries[action.seriesId]
            if (rule?.wifiOnly == true && !isUnmeteredWifi()) {
                skippedWifiCount++
                continue
            }

            if (!storageGuard.checkStorage(reserveBytes = reserveBytes).allowed) {
                skippedStorageCount++
                continue
            }

            try {
                downloadManager.queueEpisode(
                    playlistId = action.playlistId,
                    episodeId = action.episodeId,
                    includeHidden = false,
                )
                queuedCount++
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: InsufficientStorageException) {
                skippedStorageCount++
            } catch (_: Throwable) {
                failedCount++
            }
        }

        return SyncExecutionSummary(
            queuedCount = queuedCount,
            deletedCount = deletedCount,
            skippedWifiCount = skippedWifiCount,
            skippedStorageCount = skippedStorageCount,
            failedCount = failedCount,
        )
    }

    companion object {
        const val ACTION_QUEUE = "QUEUE"
        const val ACTION_DELETE = "DELETE"
    }
}

/**
 * WorkManager [CoroutineWorker] executing background series auto-download sync plans
 * (`keepUnwatchedCount`, `deleteWatched`, `wifiOnly`) via [DownloadSyncExecutor].
 */
class DownloadSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val executor = OfflineDownloadRuntimeRegistry.resolveSyncExecutor()
            ?: OfflineDownloadRuntimeRegistry.currentManager()?.let { manager ->
                manager.createSyncExecutor(isUnmeteredWifi = { isUnmeteredNetworkConnected(applicationContext) })
            }
            ?: return Result.success()

        return try {
            executor.execute()
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    companion object {
        const val PERIODIC_WORK_NAME = "sadatv_vod_download_sync_periodic"
        const val IMMEDIATE_WORK_NAME = "sadatv_vod_download_sync_now"
        private const val PERIODIC_INTERVAL_HOURS = 6L
        private const val MAX_RETRY_ATTEMPTS = 3

        fun enqueuePeriodicSync(
            context: Context,
            wifiOnly: Boolean = true,
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
                )
                .setRequiresStorageNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<DownloadSyncWorker>(
                PERIODIC_INTERVAL_HOURS,
                TimeUnit.HOURS,
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
        }

        fun runSyncNow(
            context: Context,
            wifiOnly: Boolean = false,
        ) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
                )
                .build()

            val request = OneTimeWorkRequestBuilder<DownloadSyncWorker>()
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                IMMEDIATE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        internal fun isUnmeteredNetworkConnected(context: Context): Boolean {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }
}
