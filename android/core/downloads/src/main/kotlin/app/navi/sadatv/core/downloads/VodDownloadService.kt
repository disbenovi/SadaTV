package app.navi.sadatv.core.downloads

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Scheduler
import java.lang.ref.WeakReference

/**
 * Process-local registry allowing [VodDownloadService] (including `onTimeout`)
 * and [DownloadSyncWorker] to coordinate with the active [OfflineDownloadManager].
 */
object OfflineDownloadRuntimeRegistry {
    private val lock = Any()
    private var managerRef: WeakReference<OfflineDownloadManager>? = null
    private var syncExecutorProvider: (() -> DownloadSyncExecutor?)? = null

    fun registerManager(manager: OfflineDownloadManager) {
        synchronized(lock) {
            managerRef = WeakReference(manager)
        }
    }

    fun unregisterManager(manager: OfflineDownloadManager) {
        synchronized(lock) {
            if (managerRef?.get() === manager) {
                managerRef = null
            }
        }
    }

    fun currentManager(): OfflineDownloadManager? = synchronized(lock) {
        managerRef?.get()
    }

    fun setSyncExecutorProvider(provider: (() -> DownloadSyncExecutor?)?) {
        synchronized(lock) {
            syncExecutorProvider = provider
        }
    }

    fun resolveSyncExecutor(): DownloadSyncExecutor? = synchronized(lock) {
        syncExecutorProvider?.invoke()
    }

    fun pauseAllActive() {
        currentManager()?.pauseAllActive()
    }
}

/**
 * Foreground Media3 [DownloadService] (`foregroundServiceType="dataSync"`) for adaptive HLS/DASH
 * VOD downloads. Notification text is strictly sanitized and never exposes URLs or credentials.
 */
@OptIn(UnstableApi::class)
class VodDownloadService : DownloadService(
    FOREGROUND_NOTIFICATION_ID,
    DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
    CHANNEL_ID,
    R.string.downloads_notification_channel_name,
    R.string.downloads_notification_channel_description,
) {
    private var notificationHelper: DownloadNotificationHelper? = null

    override fun onCreate() {
        ensureNotificationChannel()
        notificationHelper = DownloadNotificationHelper(this, CHANNEL_ID)
        super.onCreate()
    }

    override fun getDownloadManager(): DownloadManager {
        return DownloadsMedia3Runtime.getInstance(applicationContext).downloadManager
    }

    override fun getScheduler(): Scheduler? = null

    override fun getForegroundNotification(
        downloads: MutableList<Download>,
        notMetRequirements: Int,
    ): Notification {
        val helper = notificationHelper ?: DownloadNotificationHelper(this, CHANNEL_ID).also {
            notificationHelper = it
        }
        val activeCount = downloads.count {
            it.state == Download.STATE_DOWNLOADING ||
                it.state == Download.STATE_QUEUED ||
                it.state == Download.STATE_RESTARTING
        }
        val pausedCount = downloads.count { it.state == Download.STATE_STOPPED }
        val sanitizedMessage = when {
            activeCount > 0 -> "Downloading $activeCount offline title(s)"
            pausedCount > 0 -> "$pausedCount offline download(s) paused"
            else -> "Preparing offline downloads"
        }
        return helper.buildProgressNotification(
            this,
            R.drawable.ic_download_notification,
            null,
            sanitizedMessage,
            downloads,
            notMetRequirements,
        )
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 14+/15+ dataSync foreground service timeout compliance:
        // gracefully pause active downloads and stop the service.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        ) {
            pauseAndStop(startId)
            return
        }
        pauseAndStop(startId)
    }

    private fun pauseAndStop(startId: Int) {
        runCatching {
            DownloadsMedia3Runtime.getInstance(applicationContext).downloadManager.pauseDownloads()
        }
        runCatching {
            OfflineDownloadRuntimeRegistry.pauseAllActive()
        }
        stopSelf(startId)
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.downloads_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.downloads_notification_channel_description)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "offline_vod_downloads"
        const val FOREGROUND_NOTIFICATION_ID = 2001
    }
}
