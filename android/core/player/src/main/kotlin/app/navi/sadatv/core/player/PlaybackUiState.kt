package app.navi.sadatv.core.player

import uniffi.tivi_core.StreamKind

/**
 * Sanitized playback lifecycle states exposed to Compose UI.
 * Never includes raw stream URLs, query parameters, or credentials.
 */
sealed interface PlaybackLoadState {
    data object Idle : PlaybackLoadState
    data object Buffering : PlaybackLoadState
    data class Ready(val isPlaying: Boolean) : PlaybackLoadState
    data class Failed(
        val code: PlayerErrorCode,
        val canRetry: Boolean,
    ) : PlaybackLoadState
}

/**
 * Sanitized error codes mapped from Rust [uniffi.tivi_core.TiviException]
 * and Media3 [androidx.media3.common.PlaybackException].
 */
enum class PlayerErrorCode {
    CLEARTEXT_BLOCKED,
    NETWORK_ERROR,
    HTTP_UNAUTHORIZED,
    HTTP_NOT_FOUND,
    HTTP_SERVER_ERROR,
    SOURCE_FORMAT_ERROR,
    DECODER_ERROR,
    OFFLINE_CACHE_MISSING,
    HIDDEN_OR_LOCKED,
    UNKNOWN,
}

/**
 * Supported video surface scaling and aspect ratio modes.
 */
enum class AspectMode(val displayName: String) {
    FIT("Fit"),
    FILL("Fill"),
    ZOOM("Zoom"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3"),
}

enum class MediaTrackKind {
    AUDIO,
    SUBTITLE,
    VIDEO,
}

/**
 * Immutable audio, subtitle, or video track representation.
 */
data class MediaTrackInfo(
    val id: String,
    val groupIndex: Int,
    val trackIndex: Int,
    val kind: MediaTrackKind,
    val label: String,
    val language: String? = null,
    val codecs: String? = null,
    val bitrate: Int = -1,
    val width: Int = -1,
    val height: Int = -1,
    val channelCount: Int = -1,
    val isSelected: Boolean = false,
    val isSupported: Boolean = true,
)

/**
 * Sanitized metadata and live playback telemetry for the currently active stream.
 * Contains no stream URIs or authentication secrets.
 */
data class ActivePlaybackInfo(
    val streamId: String,
    val playlistId: String,
    val kind: StreamKind,
    val title: String,
    val subtitle: String? = null,
    val artworkUrl: String? = null,
    val isLive: Boolean = false,
    val isLocalOffline: Boolean = false,
    val isCatchup: Boolean = false,
    val virtualChannelId: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isMuted: Boolean = false,
    val aspectMode: AspectMode = AspectMode.FIT,
    val audioTracks: List<MediaTrackInfo> = emptyList(),
    val subtitleTracks: List<MediaTrackInfo> = emptyList(),
    val videoTracks: List<MediaTrackInfo> = emptyList(),
    val audioSessionId: Int = 0,
)

/**
 * Top-level immutable UI state for the primary app-scoped [PlayerController].
 */
data class PlaybackUiState(
    val loadState: PlaybackLoadState = PlaybackLoadState.Idle,
    val active: ActivePlaybackInfo? = null,
    val aspectMode: AspectMode = AspectMode.FIT,
    val playbackSpeed: Float = 1.0f,
    val isFullscreen: Boolean = false,
    val isInPip: Boolean = false,
    val canZapPrevious: Boolean = false,
    val canZapNext: Boolean = false,
    val currentChannelIndex: Int = -1,
    val channelQueueSize: Int = 0,
)

/**
 * State of a single Multi-View tile slot (up to 4 concurrent streams).
 */
data class MultiViewSlotState(
    val slotId: String,
    val index: Int,
    val streamId: String,
    val playlistId: String,
    val kind: StreamKind,
    val title: String,
    val subtitle: String? = null,
    val artworkUrl: String? = null,
    val loadState: PlaybackLoadState = PlaybackLoadState.Buffering,
    val isMuted: Boolean = true,
    val isPrimaryAudio: Boolean = false,
    val aspectMode: AspectMode = AspectMode.FIT,
)

/**
 * Aggregate immutable state for [MultiViewController].
 */
data class MultiViewUiState(
    val slots: List<MultiViewSlotState> = emptyList(),
    val activeAudioSlotId: String? = null,
    val maxSlots: Int = 4,
    val isAtCapacity: Boolean = false,
)

/**
 * Single frequency band in the hardware [EqualizerController].
 */
data class EqualizerBandState(
    val bandIndex: Int,
    val centerFreqHz: Int,
    val levelMillibels: Int,
    val minLevelMillibels: Int,
    val maxLevelMillibels: Int,
)

/**
 * Built-in equalizer presets persisted per profile via [uniffi.tivi_core.AppSettings].
 */
enum class EqualizerPreset(
    val presetName: String,
    val bandWeights: List<Float>,
    val defaultLoudnessBoostMb: Int = 0,
) {
    FLAT("Flat", listOf(0f, 0f, 0f, 0f, 0f), 0),
    CINEMA("Cinema", listOf(0.4f, 0.2f, 0f, 0.2f, 0.4f), 250),
    SPORTS("Sports", listOf(0.2f, 0.1f, 0.35f, 0.3f, 0.2f), 200),
    NEWS("News", listOf(-0.2f, 0.1f, 0.45f, 0.5f, 0.15f), 350),
    VOICE_BOOST("Voice Boost", listOf(-0.35f, 0.15f, 0.65f, 0.6f, 0.2f), 750),
    BASS_BOOST("Bass Boost", listOf(0.8f, 0.5f, 0.05f, -0.05f, 0f), 150),
    ;

    companion object {
        fun fromName(name: String?): EqualizerPreset? {
            if (name.isNullOrBlank()) return null
            return entries.firstOrNull { it.presetName.equals(name.trim(), ignoreCase = true) }
        }
    }
}

/**
 * Immutable state exposed by [EqualizerController].
 */
data class EqualizerState(
    val isAvailable: Boolean = false,
    val isEnabled: Boolean = false,
    val presetName: String = EqualizerPreset.FLAT.presetName,
    val availablePresets: List<String> = EqualizerPreset.entries.map { it.presetName },
    val bands: List<EqualizerBandState> = emptyList(),
    val loudnessBoostMb: Int = 0,
    val maxLoudnessBoostMb: Int = 1500,
)

/**
 * Immutable countdown and fade-out state exposed by [SleepTimerManager].
 */
data class SleepTimerState(
    val isActive: Boolean = false,
    val remainingMillis: Long = 0L,
    val totalMillis: Long = 0L,
    val isFadingOut: Boolean = false,
    val currentVolumeMultiplier: Float = 1.0f,
)
