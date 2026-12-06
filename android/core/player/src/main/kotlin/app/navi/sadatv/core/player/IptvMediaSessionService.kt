package app.navi.sadatv.core.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.lang.ref.WeakReference

/**
 * Lightweight process-local bridge connecting the app-scoped [PlayerController]
 * with [IptvMediaSessionService] so system media controls, lock-screen notifications,
 * Bluetooth/headset keys, and PiP share the single active [Player] instance.
 */
object PlayerSessionRegistry {
    private val lock = Any()
    private var controllerRef: WeakReference<PlayerController>? = null
    private var serviceRef: WeakReference<IptvMediaSessionService>? = null
    private var sessionActivityProvider: (() -> PendingIntent?)? = null

    fun setSessionActivityProvider(provider: (() -> PendingIntent?)?) {
        synchronized(lock) {
            sessionActivityProvider = provider
            serviceRef?.get()?.updateSessionActivity(provider?.invoke())
        }
    }

    internal fun registerController(controller: PlayerController) {
        synchronized(lock) {
            controllerRef = WeakReference(controller)
        }
    }

    internal fun unregisterController(controller: PlayerController) {
        synchronized(lock) {
            if (controllerRef?.get() === controller) {
                controllerRef = null
            }
        }
    }

    internal fun attachService(service: IptvMediaSessionService) {
        synchronized(lock) {
            serviceRef = WeakReference(service)
        }
    }

    internal fun detachService(service: IptvMediaSessionService) {
        synchronized(lock) {
            if (serviceRef?.get() === service) {
                serviceRef = null
            }
        }
    }

    internal fun currentPlayer(): Player? = synchronized(lock) {
        controllerRef?.get()?.asMedia3Player()
    }

    internal fun currentSessionActivity(): PendingIntent? = synchronized(lock) {
        sessionActivityProvider?.invoke()
    }

    internal fun notifyPlayerAvailable(player: Player?) {
        val service = synchronized(lock) { serviceRef?.get() }
        if (player != null) {
            service?.bindAppPlayer(player)
        }
    }

    internal fun notifyMetadataChanged(metadata: MediaMetadata?) {
        val service = synchronized(lock) { serviceRef?.get() }
        service?.onSanitizedMetadataUpdated(metadata)
    }
}

/**
 * Foreground [MediaSessionService] exposing lock-screen, Bluetooth/headset,
 * and Picture-in-Picture media session controls with strictly sanitized metadata.
 */
@OptIn(UnstableApi::class)
class IptvMediaSessionService : MediaSessionService() {
    private var mediaSession: MediaSession? = null
    private var fallbackPlayer: ExoPlayer? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(CHANNEL_ID)
                .setNotificationId(NOTIFICATION_ID)
                .build(),
        )

        PlayerSessionRegistry.attachService(this)

        val player = PlayerSessionRegistry.currentPlayer() ?: createFallbackPlayer().also {
            fallbackPlayer = it
        }

        val builder = MediaSession.Builder(this, player)
            .setCallback(SanitizedMediaSessionCallback())
        PlayerSessionRegistry.currentSessionActivity()?.let { pendingIntent ->
            builder.setSessionActivity(pendingIntent)
        }
        mediaSession = builder.build().also { session ->
            addSession(session)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.playbackState == Player.STATE_IDLE) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        PlayerSessionRegistry.detachService(this)
        mediaSession?.let { session ->
            removeSession(session)
            session.release()
        }
        mediaSession = null
        fallbackPlayer?.release()
        fallbackPlayer = null
        super.onDestroy()
    }

    internal fun bindAppPlayer(player: Player) {
        val session = mediaSession ?: return
        if (session.player !== player) {
            session.setPlayer(player)
            fallbackPlayer?.release()
            fallbackPlayer = null
        }
    }

    internal fun updateSessionActivity(pendingIntent: PendingIntent?) {
        if (pendingIntent != null) {
            mediaSession?.setSessionActivity(pendingIntent)
        }
    }

    internal fun onSanitizedMetadataUpdated(metadata: MediaMetadata?) {
        // Media3 MediaSession derives notification title/subtitle/artwork directly from
        // the active Player's sanitized MediaItem.MediaMetadata; trigger notification sync if needed.
        val session = mediaSession ?: return
        if (metadata != null) {
            onUpdateNotification(session, session.player.isPlaying)
        }
    }

    private fun createFallbackPlayer(): ExoPlayer {
        return ExoPlayer.Builder(applicationContext).build()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Background and Picture-in-Picture media playback controls"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private class SanitizedMediaSessionCallback : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): com.google.common.util.concurrent.ListenableFuture<MutableList<MediaItem>> {
            // Strip any external URIs/extras and keep only sanitized metadata fields.
            val sanitized = mediaItems.map { item ->
                val cleanMeta = PlaybackSanitizer.buildSanitizedMediaMetadata(
                    title = item.mediaMetadata.title?.toString().orEmpty(),
                    subtitle = item.mediaMetadata.subtitle?.toString(),
                    artworkUrl = item.mediaMetadata.artworkUri?.toString(),
                )
                MediaItem.Builder()
                    .setMediaId(item.mediaId)
                    .setMediaMetadata(cleanMeta)
                    .build()
            }.toMutableList()
            return com.google.common.util.concurrent.Futures.immediateFuture(sanitized)
        }
    }

    companion object {
        const val CHANNEL_ID = "iptv_playback"
        const val CHANNEL_NAME = "Playback Controls"
        const val NOTIFICATION_ID = 1001
    }
}
