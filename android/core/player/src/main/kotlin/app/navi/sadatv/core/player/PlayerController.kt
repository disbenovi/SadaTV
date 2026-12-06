package app.navi.sadatv.core.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import uniffi.tivi_core.AppSettings
import uniffi.tivi_core.LiveChannel
import uniffi.tivi_core.ResolvedPlaybackSource
import uniffi.tivi_core.StreamKind
import uniffi.tivi_core.TiviEngineInterface
import uniffi.tivi_core.TiviException
import uniffi.tivi_core.VirtualNowPlaying
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Thrown when a playback request (initial URI or HTTP redirect) targets `http://`
 * while the playlist's `allowCleartextHttp` flag is `false`.
 * Message intentionally omits URLs and credentials.
 */
class CleartextBlockedException : IOException("Cleartext HTTP is disabled for this playlist")

/**
 * Routing destination selected for a [ResolvedPlaybackSource].
 */
enum class PlaybackRouteKind {
    OFFLINE_CACHE,
    LOCAL_FILE,
    NETWORK,
}

/**
 * OkHttp interceptor enforcing per-playlist `allowCleartextHttp` on initial requests
 * and any server-issued redirects.
 */
class CleartextPolicyInterceptor(
    private val allowCleartextHttpProvider: () -> Boolean,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.scheme.equals("http", ignoreCase = true) && !allowCleartextHttpProvider()) {
            throw CleartextBlockedException()
        }
        return chain.proceed(request)
    }
}

/**
 * Utility for cleartext enforcement, source routing, header parsing,
 * metadata sanitization, and error classification with zero URL/secret leaks.
 */
object PlaybackSanitizer {
    private val secretParamRegex = Regex(
        """(?i)(?:^|[?&;])(username|user|password|pass|pwd|token|auth|key|mac|sid)=""",
    )
    private val userInfoRegex = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*://[^/@\s]+@""")

    fun resolveRouteKind(source: ResolvedPlaybackSource): PlaybackRouteKind {
        if (!source.offlineCacheKey.isNullOrBlank()) {
            return PlaybackRouteKind.OFFLINE_CACHE
        }
        val trimmed = source.uri.trim()
        if (trimmed.startsWith("file://", ignoreCase = true) || trimmed.startsWith("/")) {
            return PlaybackRouteKind.LOCAL_FILE
        }
        return PlaybackRouteKind.NETWORK
    }

    fun validateCleartextPolicy(uri: String, allowCleartextHttp: Boolean) {
        val trimmed = uri.trim().lowercase(Locale.US)
        if (trimmed.startsWith("http://") && !allowCleartextHttp) {
            throw CleartextBlockedException()
        }
    }

    fun normalizeLocalFileUri(uri: String): String {
        val trimmed = uri.trim()
        return if (trimmed.startsWith("/")) {
            Uri.fromFile(File(trimmed)).toString()
        } else {
            trimmed
        }
    }

    fun sanitizeArtworkUrl(artworkUrl: String?): String? {
        val candidate = artworkUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (userInfoRegex.containsMatchIn(candidate)) return null
        if (secretParamRegex.containsMatchIn(candidate)) return null
        val lower = candidate.lowercase(Locale.US)
        if (!lower.startsWith("https://") &&
            !lower.startsWith("http://") &&
            !lower.startsWith("file://") &&
            !lower.startsWith("content://")
        ) {
            return null
        }
        return candidate
    }

    fun buildSanitizedMediaMetadata(
        title: String,
        subtitle: String?,
        artworkUrl: String?,
    ): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
        if (!subtitle.isNullOrBlank()) {
            builder.setSubtitle(subtitle)
        }
        sanitizeArtworkUrl(artworkUrl)?.let { cleanArt ->
            builder.setArtworkUri(Uri.parse(cleanArt))
        }
        return builder.build()
    }

    fun parseHeadersJson(headersJson: String?): Map<String, String> {
        val raw = headersJson?.trim()?.takeIf { it.startsWith("{") && it.endsWith("}") }
            ?: return emptyMap()
        val inner = raw.substring(1, raw.length - 1).trim()
        if (inner.isEmpty()) return emptyMap()

        val result = linkedMapOf<String, String>()
        var idx = 0
        while (idx < inner.length) {
            while (idx < inner.length && (inner[idx].isWhitespace() || inner[idx] == ',')) idx++
            if (idx >= inner.length) break
            val key = readJsonString(inner, idx) ?: break
            idx = key.second
            while (idx < inner.length && inner[idx].isWhitespace()) idx++
            if (idx >= inner.length || inner[idx] != ':') break
            idx++
            while (idx < inner.length && inner[idx].isWhitespace()) idx++
            val value = readJsonString(inner, idx) ?: break
            idx = value.second
            if (key.first.isNotBlank() && !key.first.equals("User-Agent", ignoreCase = true)) {
                result[key.first] = value.first
            }
        }
        return result
    }

    private fun readJsonString(input: String, startIndex: Int): Pair<String, Int>? {
        if (startIndex >= input.length || input[startIndex] != '"') return null
        val sb = StringBuilder()
        var i = startIndex + 1
        while (i < input.length) {
            val ch = input[i]
            if (ch == '\\' && i + 1 < input.length) {
                val next = input[i + 1]
                when (next) {
                    '"', '\\', '/' -> sb.append(next)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(next)
                }
                i += 2
            } else if (ch == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(ch)
                i++
            }
        }
        return null
    }

    fun mapThrowableToErrorCode(error: Throwable): PlayerErrorCode {
        return when (error) {
            is CleartextBlockedException -> PlayerErrorCode.CLEARTEXT_BLOCKED
            is TiviException.CleartextBlocked -> PlayerErrorCode.CLEARTEXT_BLOCKED
            is TiviException.Unauthorized -> PlayerErrorCode.HIDDEN_OR_LOCKED
            is TiviException.NotFound -> PlayerErrorCode.HTTP_NOT_FOUND
            is TiviException.HttpStatus -> mapHttpStatus(error.statusCode.toInt())
            is TiviException.Network -> PlayerErrorCode.NETWORK_ERROR
            is TiviException.Parse -> PlayerErrorCode.SOURCE_FORMAT_ERROR
            is PlaybackException -> mapPlaybackException(error)
            else -> {
                val cause = error.cause
                if (cause != null && cause !== error) {
                    mapThrowableToErrorCode(cause)
                } else {
                    PlayerErrorCode.UNKNOWN
                }
            }
        }
    }

    fun mapPlaybackException(exception: PlaybackException): PlayerErrorCode {
        var cause: Throwable? = exception.cause
        while (cause != null) {
            when (cause) {
                is CleartextBlockedException -> return PlayerErrorCode.CLEARTEXT_BLOCKED
                is HttpDataSource.InvalidResponseCodeException -> {
                    return mapHttpStatus(cause.responseCode)
                }
                is HttpDataSource.HttpDataSourceException -> {
                    return PlayerErrorCode.NETWORK_ERROR
                }
            }
            cause = if (cause.cause !== cause) cause.cause else null
        }

        return when (exception.errorCode) {
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> PlayerErrorCode.CLEARTEXT_BLOCKED
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> PlayerErrorCode.NETWORK_ERROR
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlayerErrorCode.HTTP_NOT_FOUND
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> PlayerErrorCode.SOURCE_FORMAT_ERROR
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> PlayerErrorCode.DECODER_ERROR
            else -> PlayerErrorCode.UNKNOWN
        }
    }

    fun canRetry(code: PlayerErrorCode): Boolean = when (code) {
        PlayerErrorCode.CLEARTEXT_BLOCKED,
        PlayerErrorCode.HIDDEN_OR_LOCKED,
        PlayerErrorCode.OFFLINE_CACHE_MISSING -> false
        else -> true
    }

    private fun mapHttpStatus(statusCode: Int): PlayerErrorCode = when (statusCode) {
        401, 403 -> PlayerErrorCode.HTTP_UNAUTHORIZED
        404, 410 -> PlayerErrorCode.HTTP_NOT_FOUND
        in 500..599 -> PlayerErrorCode.HTTP_SERVER_ERROR
        else -> PlayerErrorCode.NETWORK_ERROR
    }
}

/**
 * Bridge over [TiviEngineInterface] allowing pure unit testing without JNI native libraries.
 */
interface PlaybackEngineBridge {
    fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource

    fun resolveCatchupSource(
        channelId: String,
        startTs: Long,
        endTs: Long,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource

    fun resolveVirtualChannelNow(
        virtualChannelId: String,
        nowTs: Long,
    ): VirtualNowPlaying

    fun recordWatchProgress(
        playlistId: String,
        streamId: String,
        kind: StreamKind,
        positionMs: Long,
        durationMs: Long,
        nowTs: Long,
    )

    fun getAppSettings(): AppSettings
}

class TiviEnginePlaybackBridge(
    private val engine: TiviEngineInterface,
) : PlaybackEngineBridge {
    override fun resolvePlaybackSource(
        streamId: String,
        kind: StreamKind,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = engine.resolvePlaybackSource(streamId, kind, includeHidden)

    override fun resolveCatchupSource(
        channelId: String,
        startTs: Long,
        endTs: Long,
        includeHidden: Boolean,
    ): ResolvedPlaybackSource = engine.resolveCatchupSource(channelId, startTs, endTs, includeHidden)

    override fun resolveVirtualChannelNow(
        virtualChannelId: String,
        nowTs: Long,
    ): VirtualNowPlaying = engine.resolveVirtualChannelNow(virtualChannelId, nowTs)

    override fun recordWatchProgress(
        playlistId: String,
        streamId: String,
        kind: StreamKind,
        positionMs: Long,
        durationMs: Long,
        nowTs: Long,
    ) {
        engine.recordWatchProgress(playlistId, streamId, kind, positionMs, durationMs, nowTs)
    }

    override fun getAppSettings(): AppSettings = engine.getAppSettings()
}

data class TracksSnapshot(
    val audioTracks: List<MediaTrackInfo> = emptyList(),
    val subtitleTracks: List<MediaTrackInfo> = emptyList(),
    val videoTracks: List<MediaTrackInfo> = emptyList(),
)

interface PlayerBackendListener {
    fun onPlaybackStateChanged(playbackState: Int, isPlaying: Boolean) {}
    fun onTracksChanged(tracks: TracksSnapshot) {}
    fun onAudioSessionIdChanged(audioSessionId: Int) {}
    fun onPlaybackError(code: PlayerErrorCode) {}
}

/**
 * Injectable player backend abstraction implemented by [ExoPlayerBackend] on Android
 * and deterministic fakes in JVM unit tests.
 */
interface PlayerBackend {
    val currentPositionMs: Long
    val durationMs: Long
    val bufferedPositionMs: Long
    val isPlaying: Boolean
    val playbackState: Int
    val audioSessionId: Int
    var volume: Float

    fun prepareSource(
        source: ResolvedPlaybackSource,
        metadata: MediaMetadata,
        startPositionMs: Long,
        offlineMediaSourceProvider: OfflineMediaSourceProvider?,
    )

    fun play()
    fun pause()
    fun stop()
    fun seekTo(positionMs: Long)
    fun setPlaybackSpeed(speed: Float)
    fun getTracks(): TracksSnapshot
    fun selectAudioTrack(groupIndex: Int, trackIndex: Int)
    fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int)
    fun disableSubtitles()
    fun attachToPlayerView(playerView: PlayerView, aspectMode: AspectMode)
    fun detachFromPlayerView(playerView: PlayerView)
    fun applyAspectMode(playerView: PlayerView, aspectMode: AspectMode)
    fun asMedia3Player(): Player?
    fun addListener(listener: PlayerBackendListener)
    fun removeListener(listener: PlayerBackendListener)
    fun release()
}

fun interface PlayerBackendFactory {
    fun create(bufferMinMs: Int, bufferMaxMs: Int): PlayerBackend
}

/**
 * Custom [DefaultRenderersFactory] integrating Jellyfin Media3 FFmpeg audio decoding
 * (`AC3`, `EAC3`, `DTS`, `TrueHD`, `MP2`, `FLAC`) with automatic fallback to platform codecs.
 */
@OptIn(UnstableApi::class)
class TiviRenderersFactory(
    context: Context,
) : DefaultRenderersFactory(context) {
    init {
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
        setEnableDecoderFallback(true)
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(
            context,
            extensionRendererMode,
            mediaCodecSelector,
            enableDecoderFallback,
            audioSink,
            eventHandler,
            eventListener,
            out,
        )

        if (extensionRendererMode == EXTENSION_RENDERER_MODE_OFF) return

        val available = runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)
        if (!available) return

        try {
            val renderer = FfmpegAudioRenderer(eventHandler, eventListener, audioSink)
            if (extensionRendererMode == EXTENSION_RENDERER_MODE_PREFER) {
                out.add(0, renderer)
            } else {
                out.add(renderer)
            }
        } catch (_: Throwable) {
            // Graceful fallback to DefaultRenderersFactory hardware/platform audio renderers
        }
    }
}

/**
 * Real Media3 [ExoPlayer] backend with FFmpeg audio decoding, per-source OkHttp `User-Agent`,
 * strict `allowCleartextHttp` enforcement, and `OfflineMediaSourceProvider` / `file://` routing.
 */
@OptIn(UnstableApi::class)
class ExoPlayerBackend(
    context: Context,
    bufferMinMs: Int = DEFAULT_BUFFER_MIN_MS,
    bufferMaxMs: Int = DEFAULT_BUFFER_MAX_MS,
    private val baseOkHttpClient: OkHttpClient = defaultOkHttpClient(),
) : PlayerBackend {

    private val appContext = context.applicationContext
    private val allowCleartextCurrent = AtomicBoolean(false)
    private val currentUserAgent = AtomicReference<String?>(null)
    private val currentHeaders = AtomicReference<Map<String, String>>(emptyMap())

    private val trackSelector = DefaultTrackSelector(appContext)
    private val okHttpClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .addInterceptor(CleartextPolicyInterceptor { allowCleartextCurrent.get() })
        .addInterceptor { chain ->
            val builder = chain.request().newBuilder()
            currentUserAgent.get()?.takeIf { it.isNotBlank() }?.let { ua ->
                builder.header("User-Agent", ua)
            }
            currentHeaders.get().forEach { (key, value) ->
                builder.header(key, value)
            }
            chain.proceed(builder.build())
        }
        .build()

    private val okHttpDataSourceFactory = OkHttpDataSource.Factory(okHttpClient)
    private val networkMediaSourceFactory = DefaultMediaSourceFactory(
        DefaultDataSource.Factory(appContext, okHttpDataSourceFactory),
    )
    private val localMediaSourceFactory = DefaultMediaSourceFactory(
        DefaultDataSource.Factory(appContext),
    )

    private val exoPlayer: ExoPlayer = ExoPlayer.Builder(
        appContext,
        TiviRenderersFactory(appContext),
    )
        .setTrackSelector(trackSelector)
        .setLoadControl(buildLoadControl(bufferMinMs, bufferMaxMs))
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()

    private val listeners = linkedSetOf<PlayerBackendListener>()

    private val media3Listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            notifyState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            notifyState()
        }

        override fun onTracksChanged(tracks: Tracks) {
            val snapshot = extractTracks(tracks)
            listeners.toList().forEach { it.onTracksChanged(snapshot) }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            listeners.toList().forEach { it.onAudioSessionIdChanged(audioSessionId) }
        }

        override fun onPlayerError(error: PlaybackException) {
            val code = PlaybackSanitizer.mapPlaybackException(error)
            listeners.toList().forEach { it.onPlaybackError(code) }
        }
    }

    init {
        exoPlayer.addListener(media3Listener)
    }

    override val currentPositionMs: Long
        get() = exoPlayer.currentPosition.coerceAtLeast(0L)

    override val durationMs: Long
        get() {
            val raw = exoPlayer.duration
            return if (raw == C.TIME_UNSET || raw < 0L) 0L else raw
        }

    override val bufferedPositionMs: Long
        get() = exoPlayer.bufferedPosition.coerceAtLeast(0L)

    override val isPlaying: Boolean
        get() = exoPlayer.isPlaying

    override val playbackState: Int
        get() = exoPlayer.playbackState

    override val audioSessionId: Int
        get() = exoPlayer.audioSessionId

    override var volume: Float
        get() = exoPlayer.volume
        set(value) {
            exoPlayer.volume = value.coerceIn(0f, 1f)
        }

    override fun prepareSource(
        source: ResolvedPlaybackSource,
        metadata: MediaMetadata,
        startPositionMs: Long,
        offlineMediaSourceProvider: OfflineMediaSourceProvider?,
    ) {
        val routeKind = PlaybackSanitizer.resolveRouteKind(source)
        val safeStartMs = startPositionMs.coerceAtLeast(0L)

        when (routeKind) {
            PlaybackRouteKind.OFFLINE_CACHE -> {
                val cacheKey = source.offlineCacheKey.orEmpty()
                val offlineMediaSource = offlineMediaSourceProvider
                    ?.createOfflineMediaSource(cacheKey, source.uri)
                if (offlineMediaSource != null) {
                    exoPlayer.setMediaSource(offlineMediaSource, safeStartMs)
                    exoPlayer.prepare()
                    exoPlayer.playWhenReady = true
                } else {
                    listeners.toList().forEach {
                        it.onPlaybackError(PlayerErrorCode.OFFLINE_CACHE_MISSING)
                    }
                }
            }

            PlaybackRouteKind.LOCAL_FILE -> {
                val normalizedUri = PlaybackSanitizer.normalizeLocalFileUri(source.uri)
                val item = MediaItem.Builder()
                    .setUri(normalizedUri)
                    .setMediaMetadata(metadata)
                    .build()
                val mediaSource = localMediaSourceFactory.createMediaSource(item)
                exoPlayer.setMediaSource(mediaSource, safeStartMs)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }

            PlaybackRouteKind.NETWORK -> {
                PlaybackSanitizer.validateCleartextPolicy(source.uri, source.allowCleartextHttp)
                allowCleartextCurrent.set(source.allowCleartextHttp)
                currentUserAgent.set(source.userAgent?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT)
                val parsedHeaders = PlaybackSanitizer.parseHeadersJson(source.headersJson)
                currentHeaders.set(parsedHeaders)
                okHttpDataSourceFactory.setUserAgent(currentUserAgent.get())
                okHttpDataSourceFactory.setDefaultRequestProperties(parsedHeaders)

                val item = MediaItem.Builder()
                    .setUri(source.uri)
                    .setMediaMetadata(metadata)
                    .build()
                val mediaSource = networkMediaSourceFactory.createMediaSource(item)
                exoPlayer.setMediaSource(mediaSource, safeStartMs)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
            }
        }
    }

    override fun play() {
        exoPlayer.playWhenReady = true
        exoPlayer.play()
    }

    override fun pause() {
        exoPlayer.pause()
    }

    override fun stop() {
        exoPlayer.stop()
        exoPlayer.clearMediaItems()
    }

    override fun seekTo(positionMs: Long) {
        exoPlayer.seekTo(positionMs.coerceAtLeast(0L))
    }

    override fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        exoPlayer.playbackParameters = PlaybackParameters(clamped)
    }

    override fun getTracks(): TracksSnapshot = extractTracks(exoPlayer.currentTracks)

    override fun selectAudioTrack(groupIndex: Int, trackIndex: Int) {
        selectTrackForType(C.TRACK_TYPE_AUDIO, groupIndex, trackIndex)
    }

    override fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) {
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
        selectTrackForType(C.TRACK_TYPE_TEXT, groupIndex, trackIndex)
    }

    override fun disableSubtitles() {
        trackSelector.parameters = trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
    }

    override fun attachToPlayerView(playerView: PlayerView, aspectMode: AspectMode) {
        if (playerView.player !== exoPlayer) {
            playerView.player = exoPlayer
        }
        applyAspectMode(playerView, aspectMode)
    }

    override fun detachFromPlayerView(playerView: PlayerView) {
        if (playerView.player === exoPlayer) {
            playerView.player = null
        }
    }

    override fun applyAspectMode(playerView: PlayerView, aspectMode: AspectMode) {
        val contentFrame = playerView.findViewById<AspectRatioFrameLayout>(
            androidx.media3.ui.R.id.exo_content_frame,
        )
        when (aspectMode) {
            AspectMode.FIT -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
            AspectMode.FILL -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
            }
            AspectMode.ZOOM -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            }
            AspectMode.RATIO_16_9 -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                contentFrame?.setAspectRatio(16f / 9f)
            }
            AspectMode.RATIO_4_3 -> {
                playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                contentFrame?.setAspectRatio(4f / 3f)
            }
        }
    }

    override fun asMedia3Player(): Player = exoPlayer

    override fun addListener(listener: PlayerBackendListener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: PlayerBackendListener) {
        listeners.remove(listener)
    }

    override fun release() {
        exoPlayer.removeListener(media3Listener)
        listeners.clear()
        exoPlayer.release()
    }

    private fun notifyState() {
        val state = exoPlayer.playbackState
        val playing = exoPlayer.isPlaying
        listeners.toList().forEach { it.onPlaybackStateChanged(state, playing) }
    }

    private fun selectTrackForType(trackType: Int, groupIndex: Int, trackIndex: Int) {
        val groups = exoPlayer.currentTracks.groups
        val group = groups.getOrNull(groupIndex) ?: return
        if (group.type != trackType || trackIndex !in 0 until group.length) return
        val override = TrackSelectionOverride(group.mediaTrackGroup, listOf(trackIndex))
        trackSelector.parameters = trackSelector.buildUponParameters()
            .setOverrideForType(override)
            .build()
    }

    private fun extractTracks(tracks: Tracks): TracksSnapshot {
        val audio = mutableListOf<MediaTrackInfo>()
        val subtitle = mutableListOf<MediaTrackInfo>()
        val video = mutableListOf<MediaTrackInfo>()

        tracks.groups.forEachIndexed { groupIdx, group ->
            val kind = when (group.type) {
                C.TRACK_TYPE_AUDIO -> MediaTrackKind.AUDIO
                C.TRACK_TYPE_TEXT -> MediaTrackKind.SUBTITLE
                C.TRACK_TYPE_VIDEO -> MediaTrackKind.VIDEO
                else -> null
            } ?: return@forEachIndexed

            for (trackIdx in 0 until group.length) {
                val format = group.getTrackFormat(trackIdx)
                val label = format.label?.takeIf { it.isNotBlank() }
                    ?: format.language?.takeIf { it.isNotBlank() }
                    ?: when (kind) {
                        MediaTrackKind.AUDIO -> "Audio ${audio.size + 1}"
                        MediaTrackKind.SUBTITLE -> "Subtitle ${subtitle.size + 1}"
                        MediaTrackKind.VIDEO -> {
                            if (format.width > 0 && format.height > 0) {
                                "${format.width}x${format.height}"
                            } else {
                                "Video ${video.size + 1}"
                            }
                        }
                    }

                val info = MediaTrackInfo(
                    id = format.id ?: "${kind.name}-$groupIdx-$trackIdx",
                    groupIndex = groupIdx,
                    trackIndex = trackIdx,
                    kind = kind,
                    label = label,
                    language = format.language,
                    codecs = format.codecs,
                    bitrate = format.bitrate,
                    width = format.width,
                    height = format.height,
                    channelCount = format.channelCount,
                    isSelected = group.isTrackSelected(trackIdx),
                    isSupported = group.isTrackSupported(trackIdx),
                )
                when (kind) {
                    MediaTrackKind.AUDIO -> audio.add(info)
                    MediaTrackKind.SUBTITLE -> subtitle.add(info)
                    MediaTrackKind.VIDEO -> video.add(info)
                }
            }
        }

        return TracksSnapshot(
            audioTracks = audio,
            subtitleTracks = subtitle,
            videoTracks = video,
        )
    }

    companion object {
        const val DEFAULT_BUFFER_MIN_MS = 15_000
        const val DEFAULT_BUFFER_MAX_MS = 50_000
        const val MIN_SPEED = 0.25f
        const val MAX_SPEED = 2.0f
        const val DEFAULT_USER_AGENT = "SadaTV/0.1.2 (Android; Media3)"

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        private fun buildLoadControl(minMs: Int, maxMs: Int): DefaultLoadControl {
            val safeMin = minMs.coerceIn(2_500, 60_000)
            val safeMax = maxMs.coerceIn(safeMin, 120_000)
            val playbackStart = minOf(2_500, safeMin)
            val rebuffer = minOf(5_000, safeMin)
            return DefaultLoadControl.Builder()
                .setBufferDurationsMs(safeMin, safeMax, playbackStart, rebuffer)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
        }
    }
}

private sealed interface PlaybackRequest {
    data class Standard(
        val streamId: String,
        val kind: StreamKind,
        val subtitle: String?,
        val artworkUrl: String?,
        val includeHidden: Boolean,
    ) : PlaybackRequest

    data class Catchup(
        val channelId: String,
        val startTs: Long,
        val endTs: Long,
        val title: String?,
        val subtitle: String?,
        val artworkUrl: String?,
        val includeHidden: Boolean,
    ) : PlaybackRequest

    data class VirtualChannel(
        val virtualChannelId: String,
        val channelTitle: String?,
        val artworkUrl: String?,
        val includeHidden: Boolean,
    ) : PlaybackRequest
}

/**
 * App-scoped playback state holder surviving configuration changes, fullscreen toggles,
 * and Picture-in-Picture transitions without recreating `ExoPlayer`.
 */
class PlayerController(
    private val engineBridge: PlaybackEngineBridge,
    private val backendFactory: PlayerBackendFactory,
    @Volatile private var offlineMediaSourceProvider: OfflineMediaSourceProvider? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockNowMs: () -> Long = { System.currentTimeMillis() },
    private val progressSaveIntervalMs: Long = PROGRESS_SAVE_INTERVAL_MS,
    private val equalizerController: EqualizerController = EqualizerController(),
) {
    constructor(
        context: Context,
        engine: TiviEngineInterface,
        offlineMediaSourceProvider: OfflineMediaSourceProvider? = null,
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        engineBridge = TiviEnginePlaybackBridge(engine),
        backendFactory = PlayerBackendFactory { minMs, maxMs ->
            ExoPlayerBackend(context, minMs, maxMs)
        },
        offlineMediaSourceProvider = offlineMediaSourceProvider,
        scope = scope,
        ioDispatcher = ioDispatcher,
    )

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    val equalizer: EqualizerController
        get() = equalizerController

    val sleepTimer: SleepTimerManager = SleepTimerManager(
        scope = scope,
        onVolumeMultiplierChanged = { multiplier ->
            sleepVolumeMultiplier = multiplier.coerceIn(0f, 1f)
            applyEffectiveVolume()
        },
        onTimerExpired = {
            pause()
        },
    )

    private var backend: PlayerBackend? = null
    private var loadJob: Job? = null
    private var progressTickerJob: Job? = null
    private var playbackGeneration: Long = 0L
    private var isReleased: Boolean = false

    private var userMuted: Boolean = false
    private var sleepVolumeMultiplier: Float = 1.0f

    private var channelQueue: List<LiveChannel> = emptyList()
    private var currentChannelIndex: Int = -1
    private var queueIncludeHidden: Boolean = false
    private var lastRequest: PlaybackRequest? = null
    private var activeSource: ResolvedPlaybackSource? = null
    private var activeVirtualChannelId: String? = null
    private var liveHistoryRecordedForCurrent: Boolean = false

    private val backendListener = object : PlayerBackendListener {
        override fun onPlaybackStateChanged(playbackState: Int, isPlaying: Boolean) {
            val loadState = when (playbackState) {
                Player.STATE_IDLE -> {
                    if (_uiState.value.loadState is PlaybackLoadState.Failed) {
                        _uiState.value.loadState
                    } else {
                        PlaybackLoadState.Idle
                    }
                }
                Player.STATE_BUFFERING -> PlaybackLoadState.Buffering
                Player.STATE_READY -> PlaybackLoadState.Ready(isPlaying = isPlaying)
                Player.STATE_ENDED -> {
                    flushVodProgressOnEnd()
                    PlaybackLoadState.Ready(isPlaying = false)
                }
                else -> PlaybackLoadState.Idle
            }

            syncTelemetryFromBackend(loadState = loadState)
        }

        override fun onTracksChanged(tracks: TracksSnapshot) {
            _uiState.update { state ->
                val current = state.active ?: return@update state
                state.copy(
                    active = current.copy(
                        audioTracks = tracks.audioTracks,
                        subtitleTracks = tracks.subtitleTracks,
                        videoTracks = tracks.videoTracks,
                    ),
                )
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            equalizerController.attachToAudioSession(audioSessionId)
            _uiState.update { state ->
                val current = state.active ?: return@update state
                state.copy(active = current.copy(audioSessionId = audioSessionId))
            }
        }

        override fun onPlaybackError(code: PlayerErrorCode) {
            progressTickerJob?.cancel()
            _uiState.update { state ->
                state.copy(
                    loadState = PlaybackLoadState.Failed(
                        code = code,
                        canRetry = PlaybackSanitizer.canRetry(code),
                    ),
                )
            }
        }
    }

    init {
        PlayerSessionRegistry.registerController(this)
    }

    fun setOfflineMediaSourceProvider(provider: OfflineMediaSourceProvider?) {
        offlineMediaSourceProvider = provider
    }

    fun playStream(
        streamId: String,
        kind: StreamKind,
        subtitle: String? = null,
        artworkUrl: String? = null,
        includeHidden: Boolean = false,
    ) {
        if (isReleased) return
        val request = PlaybackRequest.Standard(
            streamId = streamId,
            kind = kind,
            subtitle = subtitle,
            artworkUrl = PlaybackSanitizer.sanitizeArtworkUrl(artworkUrl),
            includeHidden = includeHidden,
        )
        startRequest(request)
    }

    fun playLiveChannel(
        channel: LiveChannel,
        includeHidden: Boolean = false,
    ) {
        playChannelList(listOf(channel), startIndex = 0, includeHidden = includeHidden)
    }

    fun playChannelList(
        channels: List<LiveChannel>,
        startIndex: Int = 0,
        includeHidden: Boolean = false,
    ) {
        if (isReleased || channels.isEmpty()) return
        val boundedIndex = startIndex.coerceIn(0, channels.lastIndex)
        channelQueue = channels
        currentChannelIndex = boundedIndex
        queueIncludeHidden = includeHidden
        updateQueueNavState()

        val channel = channels[boundedIndex]
        playStream(
            streamId = channel.id,
            kind = StreamKind.LIVE,
            subtitle = channel.categoryName,
            artworkUrl = channel.logoUrl,
            includeHidden = includeHidden,
        )
    }

    fun zapNext(): Boolean {
        if (channelQueue.isEmpty()) return false
        val nextIndex = if (currentChannelIndex < 0) 0 else (currentChannelIndex + 1) % channelQueue.size
        return zapToIndex(nextIndex)
    }

    fun zapPrevious(): Boolean {
        if (channelQueue.isEmpty()) return false
        val prevIndex = if (currentChannelIndex <= 0) channelQueue.lastIndex else currentChannelIndex - 1
        return zapToIndex(prevIndex)
    }

    fun zapToIndex(index: Int): Boolean {
        if (isReleased || index !in channelQueue.indices) return false
        currentChannelIndex = index
        updateQueueNavState()
        val channel = channelQueue[index]
        playStream(
            streamId = channel.id,
            kind = StreamKind.LIVE,
            subtitle = channel.categoryName,
            artworkUrl = channel.logoUrl,
            includeHidden = queueIncludeHidden,
        )
        return true
    }

    fun playCatchup(
        channelId: String,
        startTs: Long,
        endTs: Long,
        title: String? = null,
        subtitle: String? = null,
        artworkUrl: String? = null,
        includeHidden: Boolean = false,
    ) {
        if (isReleased) return
        val request = PlaybackRequest.Catchup(
            channelId = channelId,
            startTs = startTs,
            endTs = endTs,
            title = title,
            subtitle = subtitle,
            artworkUrl = PlaybackSanitizer.sanitizeArtworkUrl(artworkUrl),
            includeHidden = includeHidden,
        )
        startRequest(request)
    }

    fun playVirtualChannel(
        virtualChannelId: String,
        channelTitle: String? = null,
        artworkUrl: String? = null,
        includeHidden: Boolean = false,
    ) {
        if (isReleased) return
        val request = PlaybackRequest.VirtualChannel(
            virtualChannelId = virtualChannelId,
            channelTitle = channelTitle,
            artworkUrl = PlaybackSanitizer.sanitizeArtworkUrl(artworkUrl),
            includeHidden = includeHidden,
        )
        startRequest(request)
    }

    fun retry() {
        val req = lastRequest ?: return
        startRequest(req)
    }

    fun play() {
        val player = backend ?: return
        player.play()
        syncTelemetryFromBackend(loadState = PlaybackLoadState.Ready(isPlaying = true))
    }

    fun pause() {
        val player = backend ?: return
        flushCurrentVodProgress()
        player.pause()
        syncTelemetryFromBackend(loadState = PlaybackLoadState.Ready(isPlaying = false))
    }

    fun togglePlayPause() {
        val player = backend ?: return
        if (player.isPlaying) {
            pause()
        } else {
            play()
        }
    }

    fun stop() {
        loadJob?.cancel()
        progressTickerJob?.cancel()
        flushCurrentVodProgress()
        backend?.stop()
        activeSource = null
        activeVirtualChannelId = null
        liveHistoryRecordedForCurrent = false
        _uiState.update {
            it.copy(
                loadState = PlaybackLoadState.Idle,
                active = null,
            )
        }
        PlayerSessionRegistry.notifyMetadataChanged(null)
    }

    fun seekTo(positionMs: Long) {
        val player = backend ?: return
        val clamped = positionMs.coerceAtLeast(0L)
        player.seekTo(clamped)
        syncTelemetryFromBackend()
        flushCurrentVodProgress()
    }

    fun seekBy(deltaMs: Long) {
        val player = backend ?: return
        val target = (player.currentPositionMs + deltaMs).coerceAtLeast(0L)
        seekTo(target)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(ExoPlayerBackend.MIN_SPEED, ExoPlayerBackend.MAX_SPEED)
        backend?.setPlaybackSpeed(clamped)
        _uiState.update { state ->
            state.copy(
                playbackSpeed = clamped,
                active = state.active?.copy(playbackSpeed = clamped),
            )
        }
    }

    fun setMuted(muted: Boolean) {
        userMuted = muted
        applyEffectiveVolume()
        _uiState.update { state ->
            state.copy(active = state.active?.copy(isMuted = muted))
        }
    }

    fun toggleMute() {
        setMuted(!userMuted)
    }

    fun setAspectMode(mode: AspectMode) {
        _uiState.update { state ->
            state.copy(
                aspectMode = mode,
                active = state.active?.copy(aspectMode = mode),
            )
        }
    }

    fun selectAudioTrack(groupIndex: Int, trackIndex: Int) {
        val player = backend ?: return
        player.selectAudioTrack(groupIndex, trackIndex)
        refreshTracksFromBackend()
    }

    fun selectSubtitleTrack(groupIndex: Int, trackIndex: Int) {
        val player = backend ?: return
        player.selectSubtitleTrack(groupIndex, trackIndex)
        refreshTracksFromBackend()
    }

    fun disableSubtitles() {
        val player = backend ?: return
        player.disableSubtitles()
        refreshTracksFromBackend()
    }

    fun setFullscreen(fullscreen: Boolean) {
        _uiState.update { it.copy(isFullscreen = fullscreen) }
    }

    fun setPictureInPicture(inPip: Boolean) {
        _uiState.update { it.copy(isInPip = inPip) }
    }

    fun attachPlayerView(playerView: PlayerView) {
        val player = getOrCreateBackend()
        player.attachToPlayerView(playerView, _uiState.value.aspectMode)
    }

    fun detachPlayerView(playerView: PlayerView) {
        backend?.detachFromPlayerView(playerView)
    }

    fun applyAspectModeToView(playerView: PlayerView) {
        backend?.applyAspectMode(playerView, _uiState.value.aspectMode)
    }

    fun asMedia3Player(): Player? = getOrCreateBackend().asMedia3Player()

    fun release() {
        if (isReleased) return
        isReleased = true
        loadJob?.cancel()
        progressTickerJob?.cancel()
        flushCurrentVodProgress()
        sleepTimer.release()
        equalizerController.release()
        backend?.removeListener(backendListener)
        backend?.release()
        backend = null
        activeSource = null
        PlayerSessionRegistry.unregisterController(this)
        _uiState.value = PlaybackUiState()
    }

    private fun startRequest(request: PlaybackRequest) {
        flushCurrentVodProgress()
        loadJob?.cancel()
        progressTickerJob?.cancel()
        lastRequest = request
        val generation = ++playbackGeneration
        liveHistoryRecordedForCurrent = false
        activeVirtualChannelId = (request as? PlaybackRequest.VirtualChannel)?.virtualChannelId

        _uiState.update { it.copy(loadState = PlaybackLoadState.Buffering) }

        loadJob = scope.launch {
            try {
                val resolvedBundle = withContext(ioDispatcher) {
                    resolveRequestOnIo(request)
                }
                if (generation != playbackGeneration || !isActive || isReleased) return@launch

                val (source, startPosMs, displayTitle, displaySubtitle, cleanArtwork, settings) =
                    resolvedBundle

                // Enforce cleartext policy up front for network URIs before touching PlayerBackend.
                if (PlaybackSanitizer.resolveRouteKind(source) == PlaybackRouteKind.NETWORK) {
                    PlaybackSanitizer.validateCleartextPolicy(source.uri, source.allowCleartextHttp)
                }

                val player = getOrCreateBackend(settings)
                activeSource = source
                applyEffectiveVolume()
                player.setPlaybackSpeed(_uiState.value.playbackSpeed)

                val metadata = PlaybackSanitizer.buildSanitizedMediaMetadata(
                    title = displayTitle,
                    subtitle = displaySubtitle,
                    artworkUrl = cleanArtwork,
                )

                val tracks = player.getTracks()
                val isLiveStream = source.kind == StreamKind.LIVE ||
                    activeVirtualChannelId != null
                val initialDurationMs = (source.durationMs ?: 0L).coerceAtLeast(0L)

                _uiState.update { state ->
                    state.copy(
                        loadState = PlaybackLoadState.Buffering,
                        active = ActivePlaybackInfo(
                            streamId = source.streamId,
                            playlistId = source.playlistId,
                            kind = source.kind,
                            title = displayTitle,
                            subtitle = displaySubtitle,
                            artworkUrl = cleanArtwork,
                            isLive = isLiveStream,
                            isLocalOffline = source.isLocalOffline,
                            isCatchup = source.kind == StreamKind.CATCHUP,
                            virtualChannelId = activeVirtualChannelId,
                            positionMs = startPosMs,
                            durationMs = initialDurationMs,
                            bufferedPositionMs = 0L,
                            playbackSpeed = state.playbackSpeed,
                            isMuted = userMuted,
                            aspectMode = state.aspectMode,
                            audioTracks = tracks.audioTracks,
                            subtitleTracks = tracks.subtitleTracks,
                            videoTracks = tracks.videoTracks,
                            audioSessionId = player.audioSessionId,
                        ),
                    )
                }

                PlayerSessionRegistry.notifyMetadataChanged(metadata)
                equalizerController.applyPreset(settings.eqPreset)
                equalizerController.attachToAudioSession(player.audioSessionId)

                player.prepareSource(
                    source = source,
                    metadata = metadata,
                    startPositionMs = startPosMs,
                    offlineMediaSourceProvider = offlineMediaSourceProvider,
                )

                if (source.kind == StreamKind.LIVE && activeVirtualChannelId == null) {
                    recordLiveHistoryOnce(source)
                }

                if (shouldTrackVodProgress(source)) {
                    startProgressTicker()
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (generation != playbackGeneration || isReleased) return@launch
                val code = PlaybackSanitizer.mapThrowableToErrorCode(t)
                _uiState.update {
                    it.copy(
                        loadState = PlaybackLoadState.Failed(
                            code = code,
                            canRetry = PlaybackSanitizer.canRetry(code),
                        ),
                    )
                }
            }
        }
    }

    private data class ResolvedBundle(
        val source: ResolvedPlaybackSource,
        val startPositionMs: Long,
        val title: String,
        val subtitle: String?,
        val artworkUrl: String?,
        val settings: AppSettings,
    )

    private fun resolveRequestOnIo(request: PlaybackRequest): ResolvedBundle {
        val settings = runCatching { engineBridge.getAppSettings() }.getOrElse {
            AppSettings(
                amoledBlack = false,
                storageReserveBytes = 2_147_483_648L,
                dvrMaxDurationSecs = 14_400L,
                bufferMinMs = ExoPlayerBackend.DEFAULT_BUFFER_MIN_MS,
                bufferMaxMs = ExoPlayerBackend.DEFAULT_BUFFER_MAX_MS,
                biometricLockEnabled = false,
                eqPreset = EqualizerPreset.FLAT.presetName,
            )
        }

        return when (request) {
            is PlaybackRequest.Standard -> {
                val source = engineBridge.resolvePlaybackSource(
                    streamId = request.streamId,
                    kind = request.kind,
                    includeHidden = request.includeHidden,
                )
                val startPos = computeVodStartPositionMs(source)
                ResolvedBundle(
                    source = source,
                    startPositionMs = startPos,
                    title = source.title,
                    subtitle = request.subtitle,
                    artworkUrl = request.artworkUrl,
                    settings = settings,
                )
            }

            is PlaybackRequest.Catchup -> {
                val source = engineBridge.resolveCatchupSource(
                    channelId = request.channelId,
                    startTs = request.startTs,
                    endTs = request.endTs,
                    includeHidden = request.includeHidden,
                )
                ResolvedBundle(
                    source = source,
                    startPositionMs = 0L,
                    title = request.title?.takeIf { it.isNotBlank() } ?: source.title,
                    subtitle = request.subtitle,
                    artworkUrl = request.artworkUrl,
                    settings = settings,
                )
            }

            is PlaybackRequest.VirtualChannel -> {
                val nowSec = clockNowMs() / 1_000L
                val nowPlaying = engineBridge.resolveVirtualChannelNow(
                    virtualChannelId = request.virtualChannelId,
                    nowTs = nowSec,
                )
                val source = engineBridge.resolvePlaybackSource(
                    streamId = nowPlaying.entry.streamId,
                    kind = nowPlaying.entry.kind,
                    includeHidden = request.includeHidden,
                )
                val title = request.channelTitle?.takeIf { it.isNotBlank() }
                    ?: nowPlaying.entry.title
                val subtitle = buildString {
                    append(nowPlaying.entry.title)
                    nowPlaying.nextEntry?.let { next ->
                        append(" • Next: ")
                        append(next.title)
                    }
                }
                ResolvedBundle(
                    source = source,
                    startPositionMs = nowPlaying.seekOffsetMs.coerceAtLeast(0L),
                    title = title,
                    subtitle = subtitle,
                    artworkUrl = request.artworkUrl,
                    settings = settings,
                )
            }
        }
    }

    private fun computeVodStartPositionMs(source: ResolvedPlaybackSource): Long {
        if (!shouldTrackVodProgress(source)) return 0L
        val resume = source.resumePositionMs.coerceAtLeast(0L)
        if (resume <= 0L) return 0L
        val dur = source.durationMs ?: 0L
        return if (dur > 0L && resume * 100L >= dur * WATCHED_THRESHOLD_PERCENT) {
            0L
        } else {
            resume
        }
    }

    private fun shouldTrackVodProgress(source: ResolvedPlaybackSource): Boolean {
        if (activeVirtualChannelId != null) return false
        return source.kind == StreamKind.MOVIE ||
            source.kind == StreamKind.EPISODE ||
            source.kind == StreamKind.DVR
    }

    private fun recordLiveHistoryOnce(source: ResolvedPlaybackSource) {
        if (liveHistoryRecordedForCurrent) return
        liveHistoryRecordedForCurrent = true
        val nowSec = clockNowMs() / 1_000L
        scope.launch(ioDispatcher) {
            runCatching {
                engineBridge.recordWatchProgress(
                    playlistId = source.playlistId,
                    streamId = source.streamId,
                    kind = StreamKind.LIVE,
                    positionMs = 0L,
                    durationMs = 0L,
                    nowTs = nowSec,
                )
            }
        }
    }

    private fun startProgressTicker() {
        progressTickerJob?.cancel()
        val interval = progressSaveIntervalMs.coerceAtLeast(500L)
        progressTickerJob = scope.launch {
            while (isActive) {
                delay(interval)
                val player = backend ?: break
                val source = activeSource ?: break
                if (!shouldTrackVodProgress(source)) break
                syncTelemetryFromBackend()
                if (player.isPlaying) {
                    persistVodProgressAsync(
                        source = source,
                        positionMs = player.currentPositionMs,
                        durationMs = resolveEffectiveDurationMs(player, source),
                    )
                }
            }
        }
    }

    private fun flushCurrentVodProgress() {
        val player = backend ?: return
        val source = activeSource ?: return
        if (!shouldTrackVodProgress(source)) return
        val pos = player.currentPositionMs
        val dur = resolveEffectiveDurationMs(player, source)
        if (pos <= 0L && dur <= 0L) return
        persistVodProgressAsync(source, pos, dur)
    }

    private fun flushVodProgressOnEnd() {
        progressTickerJob?.cancel()
        val player = backend ?: return
        val source = activeSource ?: return
        if (!shouldTrackVodProgress(source)) return
        val dur = resolveEffectiveDurationMs(player, source)
        val pos = if (dur > 0L) dur else player.currentPositionMs
        persistVodProgressAsync(source, pos, dur)
    }

    private fun persistVodProgressAsync(
        source: ResolvedPlaybackSource,
        positionMs: Long,
        durationMs: Long,
    ) {
        val nowSec = clockNowMs() / 1_000L
        val safePos = positionMs.coerceAtLeast(0L)
        val safeDur = durationMs.coerceAtLeast(0L)
        scope.launch(ioDispatcher) {
            runCatching {
                engineBridge.recordWatchProgress(
                    playlistId = source.playlistId,
                    streamId = source.streamId,
                    kind = source.kind,
                    positionMs = safePos,
                    durationMs = safeDur,
                    nowTs = nowSec,
                )
            }
        }
    }

    private fun resolveEffectiveDurationMs(
        player: PlayerBackend,
        source: ResolvedPlaybackSource,
    ): Long {
        val playerDur = player.durationMs
        return if (playerDur > 0L) playerDur else (source.durationMs ?: 0L).coerceAtLeast(0L)
    }

    private fun getOrCreateBackend(settings: AppSettings? = null): PlayerBackend {
        backend?.let { return it }
        val minMs = settings?.bufferMinMs ?: ExoPlayerBackend.DEFAULT_BUFFER_MIN_MS
        val maxMs = settings?.bufferMaxMs ?: ExoPlayerBackend.DEFAULT_BUFFER_MAX_MS
        val created = backendFactory.create(minMs, maxMs)
        created.addListener(backendListener)
        backend = created
        applyEffectiveVolume()
        PlayerSessionRegistry.notifyPlayerAvailable(created.asMedia3Player())
        return created
    }

    private fun applyEffectiveVolume() {
        val effective = if (userMuted) 0f else sleepVolumeMultiplier.coerceIn(0f, 1f)
        backend?.volume = effective
    }

    private fun refreshTracksFromBackend() {
        val tracks = backend?.getTracks() ?: return
        _uiState.update { state ->
            val active = state.active ?: return@update state
            state.copy(
                active = active.copy(
                    audioTracks = tracks.audioTracks,
                    subtitleTracks = tracks.subtitleTracks,
                    videoTracks = tracks.videoTracks,
                ),
            )
        }
    }

    private fun syncTelemetryFromBackend(loadState: PlaybackLoadState? = null) {
        val player = backend ?: return
        val source = activeSource
        _uiState.update { state ->
            val current = state.active
            val updatedActive = current?.copy(
                positionMs = player.currentPositionMs,
                durationMs = if (player.durationMs > 0L) {
                    player.durationMs
                } else {
                    (source?.durationMs ?: current.durationMs).coerceAtLeast(0L)
                },
                bufferedPositionMs = player.bufferedPositionMs,
                audioSessionId = player.audioSessionId,
            )
            state.copy(
                loadState = loadState ?: state.loadState,
                active = updatedActive,
            )
        }
    }

    private fun updateQueueNavState() {
        val hasMultiple = channelQueue.size > 1
        _uiState.update {
            it.copy(
                canZapPrevious = hasMultiple,
                canZapNext = hasMultiple,
                currentChannelIndex = currentChannelIndex,
                channelQueueSize = channelQueue.size,
            )
        }
    }

    companion object {
        const val PROGRESS_SAVE_INTERVAL_MS = 5_000L
        const val WATCHED_THRESHOLD_PERCENT = 95L
    }
}
