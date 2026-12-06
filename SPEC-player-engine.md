# Spec: `player-engine`

## Objective
Deliver a rock-solid, low-latency Android media playback module (`android/core/player`) powered by AndroidX Media3 / ExoPlayer + FFmpeg decoding and `MediaSessionService` that handles Live TV sub-second zapping, VOD Movies/Series resume, Catch-up time-shifted streams, Multi-View (up to 4 concurrent streams), Picture-in-Picture, audio/subtitle track selection, playback speed, sleep timer, and hardware Equalizer on Android 12+ (`arm64-v8a`) devices.

## Tech Stack
- **Kotlin `2.1.x` + Coroutines `1.10.x`**
- **AndroidX Media3 `1.5.x`**:
  - `media3-exoplayer`, `media3-exoplayer-hls`, `media3-exoplayer-dash`, `media3-exoplayer-rtsp`
  - `media3-datasource-okhttp` (with per-playlist custom `User-Agent` & HTTP headers)
  - `media3-session` (`IptvMediaSessionService` for background audio, lock-screen controls, Bluetooth/headset keys)
  - Jellyfin Media3 FFmpeg Extension (`org.jellyfin.media3:media3-ffmpeg-decoder`, `arm64-v8a` AC3/EAC3/DTS/TrueHD/MP2/FLAC audio decode, GPL-3.0)
- **Android AudioFX**: `android.media.audiofx.Equalizer` & `LoudnessEnhancer` bound to ExoPlayer `audioSessionId`

## Commands
```bash
# Run unit tests for player state machine, track selection, multi-view slot manager, and catch-up seeking
bash tools/gradle.sh :core:player:testDebugUnitTest

# Lint player module
bash tools/gradle.sh :core:player:lintDebug
```

## Project Structure
```text
android/core/player/
  build.gradle.kts
  src/main/kotlin/app/navi/sadatv/core/player/
    PlayerController.kt         → App-scoped playback state holder (survives rotation, fullscreen, PiP)
    PlaybackUiState.kt          → Immutable StateFlow model (stream info, tracks, buffering, aspect mode, error)
    MultiViewController.kt      → Manages up to 4 ExoPlayer instances (1 active audio focus + instant focus swap)
    IptvMediaSessionService.kt  → Foreground MediaSessionService for background/PiP/system media controls
    EqualizerController.kt      → Hardware 5/10-band Equalizer + LoudnessEnhancer presets persisted per profile
    SleepTimerManager.kt        → Countdown timer with graceful fade-out & pause
  src/test/kotlin/              → Pure Kotlin StateFlow & controller tests with fake Player backends
```

## Code Style
Unidirectional `StateFlow` state exposure, lifecycle-independent player ownership (entering/exiting fullscreen or PiP never recreates the `ExoPlayer` instance), and sanitized playback errors:
```kotlin
sealed interface PlaybackLoadState {
    data object Idle : PlaybackLoadState
    data object Buffering : PlaybackLoadState
    data class Ready(val isPlaying: Boolean) : PlaybackLoadState
    data class Failed(val code: PlayerErrorCode, val canRetry: Boolean) : PlaybackLoadState
}
```

## Testing Strategy
- **Controller unit tests (`testDebugUnitTest`)**: Verify channel up/down zapping history, VOD resume position persistence (`>=5s` watched, `<95%` marks resume; `>=95%` marks watched), Multi-View slot add/remove/swap-audio-focus invariants (never >1 unmuted slot), Catch-up live-edge fallback, and sleep timer auto-pause.
- **On-device verification**: HLS & MPEG-TS live stream zapping, MKV/MP4 VOD with multi-audio & embedded/SRT subtitles, PiP transition on home swipe, and 2–4 tile Multi-View.

## Boundaries
- **Always do**: Release inactive Multi-View decoders immediately on slot close; bind `Equalizer` safely with fallback if hardware audioFX throws `RuntimeException`; respect per-playlist `allowCleartextHttp` toggle.
- **Ask first**: Bundling additional native codecs or external player intent handoffs beyond standard `ACTION_VIEW`.
- **Never do**: Tie `ExoPlayer` lifecycle to a Composable disposal that fires during rotation/fullscreen transitions; expose stream URLs or credentials in `MediaMetadata` or error toasts; implement Widevine/DRM circumvention.

## Success Criteria
1. Fullscreen, portrait/landscape rotation, and Picture-in-Picture transitions preserve active playback with zero rebuffering.
2. Live channel zapping (previous/next channel swipe or overlay picker) switches streams cleanly and records recent channel history in `rust-core`.
3. VOD playback automatically resumes from saved timestamp, updates watch progress every 5s, and supports Fit / Fill / Zoom / 16:9 / 4:3 display modes, `0.25x`–`2.0x` speed, audio/subtitle track switching, and hardware Equalizer + Dialogue Boost.
4. Multi-View plays 2 to 4 streams simultaneously with single-tap audio focus switching and fullscreen promotion.

## Open Questions
- None.
