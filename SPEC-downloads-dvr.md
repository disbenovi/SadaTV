# Spec: `downloads-dvr`

## Objective
Provide reliable, background-capable offline VOD downloads (Movies & Series episodes, including automatic per-series download sync rules) and Live TV DVR recording (instant "Record Now" + scheduled EPG timer recordings) in `android/core/downloads`, coordinated with `rust-core` planning & indexing.

## Tech Stack
- **AndroidX Media3 Downloads**: `ExoPlayer` `DownloadManager`, `DownloadService` (`FOREGROUND_SERVICE_DATA_SYNC`), `SimpleCache` (`NoOpCacheEvictor` for pinned offline media)
- **AndroidX WorkManager `2.10.x`**: `DownloadSyncWorker` (periodic & Wi-Fi/charging-aware series auto-download sync)
- **Android AlarmManager & Foreground Service**: `DvrAlarmReceiver`, `DvrBootReceiver`, `DvrRecordingService` (stream segment/TS capture to app-private or user-selected SAF directory with `WakeLock` / `WifiLock`)

## Commands
```bash
# Run unit tests for download queue state, series sync rule execution, storage quota guards, and DVR recording lifecycle
bash tools/gradle.sh :core:downloads:testDebugUnitTest

# Lint downloads & DVR module
bash tools/gradle.sh :core:downloads:lintDebug
```

## Project Structure
```text
android/core/downloads/
  build.gradle.kts
  src/main/kotlin/app/navi/sadatv/core/downloads/
    VodDownloadService.kt       → Media3 foreground DownloadService with rich progress & pause/resume/cancel actions
    OfflineDownloadManager.kt   → Bridges Media3 DownloadManager + direct HTTP file downloads (MKV/MP4/HLS) with rust-core state
    DownloadSyncWorker.kt       → Applies rust-core series rules (keepUnwatchedCount, deleteWatched) in background
    DvrRecordingService.kt      → Captures live MPEG-TS / HLS streams to local .ts/.mp4 files with stop/duration limits
    DvrScheduler.kt             → Schedules exact alarms from EPG programmes & reschedules on BOOT_COMPLETED
  src/test/kotlin/              → Unit tests for queue transitions, free-space guards, series sync actions, and DVR timers
```

## Code Style
Explicit state transitions persisted in `rust-core` so UI progress bars, offline badges, and `PlayerController` local-file routing stay synchronized even across process death:
```kotlin
data class DownloadTaskItem(
    val id: String,
    val playlistId: String,
    val streamId: String,
    val title: String,
    val kind: DownloadMediaKind, // MOVIE, EPISODE
    val status: DownloadStatus,  // QUEUED, DOWNLOADING, PAUSED, COMPLETED, FAILED
    val bytesDownloaded: Long,
    val totalBytes: Long?,
    val localUri: String?,
)
```

## Testing Strategy
- **Unit tests (`testDebugUnitTest` + `rust-core/planner.rs`)**:
  - Series sync rules: e.g. `keepUnwatchedCount = 3, deleteWatched = true` queues S01E02–S01E04 and deletes S01E01 once marked `>=95%` watched.
  - Storage guard: refuses/pauses downloads & DVR recordings when free disk space drops below configurable reserve (`default: 2 GB`).
  - DVR schedule recovery after simulated device reboot (`ACTION_BOOT_COMPLETED`) and overlapping timer handling.
- **On-device verification**: Download a VOD MP4/MKV & HLS stream, toggle Airplane Mode on an Android 12+ device, and verify seamless offline playback + resume position tracking.

## Boundaries
- **Always do**: Check available disk space before starting and every 64 MB during DVR capture; enforce a hard max DVR duration (`default: 4 hours`) so forgotten recordings never fill device storage; clean up partial temp files on user cancel/delete.
- **Ask first**: Writing outside app-specific storage unless user explicitly picks a SAF folder in Settings.
- **Never do**: Download DRM-protected streams or bypass stream encryption; leak provider URLs/credentials in foreground notification text.

## Success Criteria
1. Users can download any VOD Movie or Series Episode (or whole Season) with live notification progress, pause, resume, cancel, and one-tap offline playback in Airplane Mode.
2. Per-series **Auto-Download Sync** (`keep N unwatched`, `auto-delete watched`, `Wi-Fi only`) automatically maintains the next unwatched episodes locally.
3. Users can tap **Record** on a live channel or schedule a future EPG program recording, play back completed recordings offline, and manage disk usage from the Downloads & DVR hub.

## Open Questions
- None.
