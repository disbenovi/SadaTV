package app.navi.sadatv.core.player

import androidx.media3.exoplayer.source.MediaSource

/**
 * Bridge interface allowing `:core:player` to consume offline HLS/DASH entries
 * stored in `:core:downloads`'s singleton Media3 `SimpleCache` + `DownloadManager`
 * without introducing a circular Gradle dependency (`:core:downloads` depends on `:core:player`).
 */
interface OfflineMediaSourceProvider {
    fun createOfflineMediaSource(cacheKey: String, uri: String): MediaSource?
}
