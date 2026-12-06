# Task Checklist: SadaTV

Module Epics: `#1` (`android-toolchain`), `#2` (`rust-core`), `#3` (`player-engine`), `#4` (`downloads-dvr`), `#5` (`material-app`).

---

## Phase 1: Foundation & Rust Core

### - [x] Task 1: Rust workspace, AES-256-GCM vault & SQLite/FTS5 schema (Epic `#2`)
**Description:** Initialize the `crates/tivi-core` Rust workspace (`#![deny(clippy::unwrap_used)]`), implement `vault.rs` (AES-256-GCM credential encryption + `Zeroize`), sanitized `TiviError`, and `storage/schema.rs` (SQLite WAL schema + FTS5 virtual tables + migrations).

**Acceptance criteria:**
- [x] AES-256-GCM encrypt/decrypt round-trips credentials and rejects tampered ciphertexts or wrong keys with `TiviError::Crypto`.
- [x] SQLite WAL database initializes cleanly with tables for playlists, channels, EPG programs, VOD movies/series/episodes, favorites, watch history, custom groups, virtual channels, download rules, DVR jobs, and FTS5 search index.
- [x] `TiviError` formatting never includes raw URLs, usernames, passwords, or tokens.

**Verification:**
- [x] Tests pass: `cargo test --manifest-path crates/Cargo.toml`
- [x] Lint clean: `cargo clippy --manifest-path crates/Cargo.toml --all-targets -- -D warnings`

**Dependencies:** None

**Files likely touched:**
- `crates/Cargo.toml`
- `crates/tivi-core/Cargo.toml`
- `crates/tivi-core/src/lib.rs`
- `crates/tivi-core/src/vault.rs`
- `crates/tivi-core/src/storage/schema.rs`

**Estimated scope:** Medium (5 files)

---

### - [x] Task 2: Streaming M3U, Xtream Codes, Stalker & `.xml.gz` XMLTV parsers (Epic `#2`)
**Description:** Implement memory-bounded streaming parsers in `crates/tivi-core/src/parsers/` for `#EXTM3U` (including `tvg-*`, `group-title`, `catchup*`, `get.php` recognition, live vs VOD detection), Xtream `player_api.php` tolerant JSON models, Stalker/MAG portal responses, and plain/gzipped XMLTV schedules with timezone/offset handling.

**Acceptance criteria:**
- [x] Parses 25,000-channel M3U and 100,000-program `.xml.gz` fixtures within spec latency/memory bounds without panicking on malformed lines/tags.
- [x] Tolerates Xtream JSON quirks (mixed string/number IDs, null ratings/posters, nested episode maps, HLS stream URL preference).
- [x] Resolves catch-up URL templates (`${start}`, `{utc}`, `{duration}`, Xtream timeshift URLs) accurately.

**Verification:**
- [x] Tests pass: `cargo test --manifest-path crates/Cargo.toml --test parsers_integration`
- [x] Lint clean: `cargo clippy --manifest-path crates/Cargo.toml --all-targets -- -D warnings`

**Dependencies:** Task 1

**Files likely touched:**
- `crates/tivi-core/src/models.rs`
- `crates/tivi-core/src/parsers/m3u.rs`
- `crates/tivi-core/src/parsers/xtream.rs`
- `crates/tivi-core/src/parsers/stalker.rs`
- `crates/tivi-core/src/parsers/xmltv.rs`

**Estimated scope:** Medium (5 files)

---

### - [x] Task 3: Transactional catalog/EPG repos, virtual channels, planners & `.tivibackup` (Epic `#2`)
**Description:** Implement transactional SQLite repositories (preserving last-good state on network/parse failure and keeping deterministic stream IDs), horizontal EPG window queries, custom groups/hidden state, Virtual 24/7 Channels loop scheduler, series auto-download & DVR planners, encrypted `.tivibackup` export/import, and the UniFFI `TiviEngine` API.

**Acceptance criteria:**
- [x] Simulated HTTP 500 or corrupt response during playlist/EPG refresh leaves prior channels, favorites, custom order, and watch history untouched.
- [x] FTS5 search across 50k items returns ranked Live, EPG, Movie, and Series hits in `<15ms`.
- [x] Series auto-download planner (`keepUnwatchedCount`, `deleteWatched`), Virtual Channel "playing right now" offset resolver, and encrypted `.tivibackup` round-trip pass integration tests.

**Verification:**
- [x] Tests pass: `cargo test --manifest-path crates/Cargo.toml --all-targets`
- [x] Lint clean: `cargo clippy --manifest-path crates/Cargo.toml --all-targets -- -D warnings`

**Dependencies:** Task 1, Task 2

**Files likely touched:**
- `crates/tivi-core/src/storage/catalog_repo.rs`
- `crates/tivi-core/src/storage/epg_repo.rs`
- `crates/tivi-core/src/storage/groups_repo.rs`
- `crates/tivi-core/src/storage/planner.rs`
- `crates/tivi-core/src/storage/backup.rs`

**Estimated scope:** Medium (5 files)

---

### - [x] Task 4: Zero-sudo Linux Android/NDK bootstrap, Gradle skeleton & UniFFI `arm64-v8a` bridge (Epic `#1`)
**Description:** Create `tools/bootstrap-android.sh` (pinned SHA-256 OpenJDK 21, Android SDK 36, NDK r27, `cargo-ndk`, `aarch64-linux-android` under gitignored `Vendor/`), multi-module Gradle setup (`:app`, `:core:rust`, `:core:player`, `:core:downloads`), `tools/build-rust-android.sh` (producing `libtivi_core.so` + Kotlin UniFFI bindings), and `tools/verify_apk.py`.

**Acceptance criteria:**
- [x] `bash tools/bootstrap-android.sh` provisions `Vendor/` idempotently without `sudo`.
- [x] `bash tools/build-rust-android.sh` compiles `libtivi_core.so` (`arm64-v8a`) and generates Kotlin bindings in `android/core/rust`.
- [x] `bash tools/gradle.sh :core:rust:assembleDebug` and `python3 -m unittest discover -s tools -p 'test_*.py'` succeed; `git status` shows zero untracked vendor/binary leaks.

**Verification:**
- [x] Validator tests pass: `python3 -m unittest discover -s tools -p 'test_*.py'`
- [x] Rust JNI + Gradle build succeeds: `bash tools/build-rust-android.sh && bash tools/gradle.sh assembleDebug`

**Dependencies:** Task 3 (for final UniFFI binding step; toolchain bootstrap itself can run in parallel with Tasks 1–3)

**Files likely touched:**
- `tools/bootstrap-android.sh`
- `tools/build-rust-android.sh`
- `tools/gradle.sh`
- `tools/verify_apk.py`
- `android/settings.gradle.kts`

**Estimated scope:** Medium (5 files + Gradle module manifests)

---

## Checkpoint 1: After Tasks 1–4 (Foundation)
- [x] `cargo test --manifest-path crates/Cargo.toml --all-targets` passes 100%
- [x] `cargo clippy --manifest-path crates/Cargo.toml --all-targets -- -D warnings` has 0 warnings
- [x] `libtivi_core.so` (`arm64-v8a`) + UniFFI Kotlin bindings compile cleanly inside Gradle `assembleDebug`
- [x] Epics `#1`, `#2` verified

---

## Phase 2: Onboarding, Live TV, 2D EPG & Playback

### - [x] Task 5: Material 3 Expressive shell, Keystore vault init & Playlist Onboarding + Demo HLS (Epic `#5`)
**Description:** Build `MainActivity` (edge-to-edge 120Hz, predictive back), `SadaTvApp` (Android Keystore AES key wrapping `TiviEngine`), Material 3 Expressive theme (Dynamic Color + true-AMOLED pitch black toggle), bottom/floating navigation shell, and Playlist Onboarding (Xtream login, M3U URL/file, Stalker MAC, custom XMLTV URL, and 1-tap Demo HLS playlist).

**Acceptance criteria:**
- [x] First launch offers Xtream / M3U / Stalker / Demo HLS setup with client-side validation and sanitized error banners.
- [x] Android Keystore wraps the 32-byte vault key passed to `TiviEngine` on startup.
- [x] Material 3 Expressive theme supports Dynamic Color and pitch-black AMOLED dark mode.

**Verification:**
- [x] Unit tests pass: `bash tools/gradle.sh :app:testDebugUnitTest`
- [x] Build succeeds: `bash tools/gradle.sh :app:assembleDebug`

**Dependencies:** Task 4

**Files likely touched:**
- `android/app/src/main/kotlin/app/navi/sadatv/MainActivity.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/SadaTvApp.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/designsystem/Theme.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/navigation/TiviNavHost.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/onboarding/OnboardingScreen.kt`

**Estimated scope:** Medium (5 files)

---

### - [x] Task 6: App-scoped Media3/ExoPlayer + FFmpeg `PlayerController`, PiP, Equalizer & Sleep Timer (Epic `#3`)
**Description:** Implement `:core:player` with app-scoped `PlayerController` (ExoPlayer + Jellyfin Media3 FFmpeg audio decoder + OkHttp per-playlist `User-Agent`/cleartext policy), `IptvMediaSessionService` (background audio & PiP actions), `MultiViewController` (2–4 stream pool with single audio focus), `EqualizerController` (5/10-band EQ + LoudnessEnhancer), and `SleepTimerManager`.

**Acceptance criteria:**
- [x] `PlayerController` survives configuration/fullscreen/PiP transitions without recreating `ExoPlayer` or dropping frames.
- [x] `MultiViewController` enforces `<=4` active slots and guarantees at most 1 unmuted slot at any instant.
- [x] VOD progress auto-saves every 5s (`>=95%` marks watched) and live channel zapping updates recent history in `TiviEngine`.

**Verification:**
- [x] Tests pass: `bash tools/gradle.sh :core:player:testDebugUnitTest`
- [x] Lint clean: `bash tools/gradle.sh :core:player:lintDebug`

**Dependencies:** Task 4

**Files likely touched:**
- `android/core/player/src/main/kotlin/app/navi/sadatv/core/player/PlayerController.kt`
- `android/core/player/src/main/kotlin/app/navi/sadatv/core/player/MultiViewController.kt`
- `android/core/player/src/main/kotlin/app/navi/sadatv/core/player/IptvMediaSessionService.kt`
- `android/core/player/src/main/kotlin/app/navi/sadatv/core/player/EqualizerController.kt`
- `android/core/player/src/main/kotlin/app/navi/sadatv/core/player/SleepTimerManager.kt`

**Estimated scope:** Medium (5 files)

---

### - [x] Task 7: Live TV, 2D Horizontal EPG Timeline, Catch-up, Virtual Channels & Gesture/Multi-View Player UI (Epics `#3`, `#5`)
**Description:** Build the Live TV & Guide experience (category chips, channel list, synchronized 2D Horizontal EPG Timeline with Catch-up playback badges and Virtual 24/7 Channels creation/playback) plus the inline/fullscreen Gesture Player (vertical brightness/volume swipes, double-tap seek, channel zap drawer, Fit/Fill/Zoom modes, Audio/Subtitle picker, Equalizer sheet, PiP, and 2–4 tile Multi-View grid).

**Acceptance criteria:**
- [x] 2D EPG timeline lazily renders channel rows × time blocks smoothly for 10,000+ channel catalogs and launches Catch-up playback on past catch-up-enabled programs.
- [x] Virtual 24/7 Channels compute current scheduled item + seek offset and play like live channels.
- [x] Gesture player controls auto-hide after 4s of playback, stay visible while paused/buffering, and support instant switching into 2–4 stream Multi-View or PiP.

**Verification:**
- [x] Tests pass: `bash tools/gradle.sh :app:testDebugUnitTest`
- [x] Lint & build clean: `bash tools/gradle.sh :app:lintDebug :app:assembleDebug`

**Dependencies:** Task 5, Task 6

**Files likely touched:**
- `android/app/src/main/kotlin/app/navi/sadatv/feature/live/LiveScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/live/EpgTimelineGrid.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/live/VirtualChannelSheet.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/player/PlayerScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/player/MultiViewScreen.kt`

**Estimated scope:** Medium (5 files)

---

## Checkpoint 2: After Tasks 5–7 (Live TV & Playback Vertical Slice)
- [x] End-to-end flow works: Onboarding -> Playlist/XMLTV ingest -> Live TV + 2D EPG -> Fullscreen/PiP/Multi-View/Equalizer playback
- [x] `:core:player:testDebugUnitTest`, `:app:testDebugUnitTest`, and `lintDebug` pass
- [x] Epics `#3`, `#5` verified

---

## Phase 3: Home, Search, VOD, Offline Downloads & Live DVR

### - [x] Task 8: Home dashboard rails & instant `<15ms` FTS5 Global Search (Epic `#5`)
**Description:** Implement the Home screen (Continue Watching VOD rail with progress bars, Pinned Favorite Channels, Recent Live Channels, On-Now highlights, Mini-Player bar) and the dedicated Global Search screen querying `rust-core` FTS5 across Live Channels, Current/Catch-up EPG Programs, Movies, and Series with filter chips.

**Acceptance criteria:**
- [x] Home displays live Continue Watching, Favorites, and Recent Channels rails updated reactively after playback.
- [x] Typing in Global Search debounces (`120ms`) and renders grouped Live, EPG, Movie, and Series matches from `rust-core` FTS5.

**Verification:**
- [x] Tests pass: `bash tools/gradle.sh :app:testDebugUnitTest`
- [x] Lint clean: `bash tools/gradle.sh :app:lintDebug`

**Dependencies:** Task 7

**Files likely touched:**
- `android/app/src/main/kotlin/app/navi/sadatv/feature/home/HomeScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/home/HomeViewModel.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/search/SearchScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/search/SearchViewModel.kt`

**Estimated scope:** Medium (4 files)

---

### - [x] Task 9: VOD Movies & Series catalog grids, Detail screen & episode resume tracking (Epic `#5`)
**Description:** Implement the On-Demand Movies & TV Series screens with lazy poster grids, playlist/category filters, sort options, and rich Detail screen (backdrop, synopsis, rating, cast, season selector, episode list with watched/resume progress bars, Play/Resume button, Download action, and Series Auto-Download rule configuration).

**Acceptance criteria:**
- [x] Movies and Series load lazily per category/provider without blocking Live TV navigation; Xtream movie/series details fetch on demand and cache in `rust-core`.
- [x] Episode list displays exact resume progress, watched checkmarks, and offline-downloaded badges.

**Verification:**
- [x] Tests pass: `bash tools/gradle.sh :app:testDebugUnitTest`
- [x] Lint clean: `bash tools/gradle.sh :app:lintDebug`

**Dependencies:** Task 6, Task 7

**Files likely touched:**
- `android/app/src/main/kotlin/app/navi/sadatv/feature/vod/VodCatalogScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/vod/VodDetailScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/vod/VodViewModel.kt`

**Estimated scope:** Medium (3 files)

---

### - [x] Task 10: Foreground `VodDownloadService`, offline VOD manager & Series Auto-Download `DownloadSyncWorker` (Epic `#4`)
**Description:** Implement `:core:downloads` offline VOD downloading (Media3 `DownloadService` for HLS/DASH + resumable OkHttp chunk downloader for direct MP4/MKV files), `OfflineStorageGuard` (`>=2 GB` free disk reserve), local-file playback routing in `PlayerController` when offline, and `DownloadSyncWorker` executing per-series `keepUnwatchedCount` & `deleteWatched` rules.

**Acceptance criteria:**
- [x] Movies and episodes support queue, foreground notification progress, pause, resume, cancel, delete, and offline playback when network is disconnected.
- [x] `DownloadSyncWorker` queues the next `N` unwatched episodes of subscribed series and cleans up watched episodes when `deleteWatched = true`.
- [x] Downloads pause/refuse cleanly with a clear message when free disk space drops below the configured floor.

**Verification:**
- [x] Tests pass: `bash tools/gradle.sh :core:downloads:testDebugUnitTest`
- [x] Lint clean: `bash tools/gradle.sh :core:downloads:lintDebug`

**Dependencies:** Task 6, Task 9

**Files likely touched:**
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/VodDownloadService.kt`
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/OfflineDownloadManager.kt`
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/DownloadSyncWorker.kt`
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/OfflineStorageGuard.kt`

**Estimated scope:** Medium (4 files)

---

### - [x] Task 11: Live `DvrRecordingService`, `DvrScheduler` EPG timers & Downloads/DVR Hub UI (Epics `#4`, `#5`)
**Description:** Implement instant "Record Now" and EPG-scheduled Live TV stream recording (`DvrRecordingService` with `WakeLock`/`WifiLock`, 4-hour max cap & disk guard, `DvrScheduler` + `DvrAlarmReceiver` + `DvrBootReceiver`), plus the unified Downloads & DVR Hub screen (Active Queue, Offline Movies/Episodes, Series Auto-Sync Rules, Scheduled & Completed DVR Recordings, Storage Meter).

**Acceptance criteria:**
- [x] Instant and EPG-scheduled recordings capture live HLS/MPEG-TS streams to local files, survive reboot rescheduling, and play back offline with full seek support.
- [x] Downloads & DVR Hub shows live byte progress, disk usage breakdown, series sync rules, and scheduled DVR timers.

**Verification:**
- [x] Tests pass: `bash tools/gradle.sh :core:downloads:testDebugUnitTest :app:testDebugUnitTest`
- [x] Lint & build clean: `bash tools/gradle.sh lintDebug assembleDebug`

**Dependencies:** Task 7, Task 10

**Files likely touched:**
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/DvrRecordingService.kt`
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/DvrScheduler.kt`
- `android/core/downloads/src/main/kotlin/app/navi/sadatv/core/downloads/DvrReceivers.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/downloads/DownloadsDvrScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/downloads/DownloadsDvrViewModel.kt`

**Estimated scope:** Medium (5 files)

---

## Checkpoint 3: After Tasks 8–11 (VOD, Search, Downloads & DVR)
- [x] All Rust + Android unit tests pass (`cargo test` + `gradle testDebugUnitTest`)
- [x] Offline playback routing, series auto-sync rules, and DVR timer scheduling verified
- [x] Epics `#4`, `#5` verified

---

## Phase 4: Power Customization, Security, Backup & Release APK

### - [x] Task 12: Custom Groups editor, Biometric/PIN lock, Encrypted Backup & signed Release APK (Epics `#1`, `#5`)
**Description:** Implement Settings & Power Customization (Playlist manager + guide time-shift offset, Custom Groups creation, drag-to-reorder channels, Hide/Lock categories behind Biometric / fallback PIN gate, Encrypted `.tivibackup` export/import via Android SAF, Open-source licenses screen), `tools/build-apk.sh` release signing + SHA-256 verification, and `docs/DEVICE-CHECKLIST.md`.

**Acceptance criteria:**
- [x] Hidden/locked categories and settings require Biometric or fallback PIN authentication before appearing in Live/VOD/Search results.
- [x] Encrypted `.tivibackup` exports and restores playlists, custom groups, favorites, watch history, and rules across installs.
- [x] `bash tools/build-apk.sh` outputs `build/SadaTV-0.1.2-arm64-v8a.apk` passing `apksigner verify` and `python3 tools/verify_apk.py`.

**Verification:**
- [x] Full test & lint gate: `cargo test --manifest-path crates/Cargo.toml --all-targets && bash tools/gradle.sh testDebugUnitTest lintDebug`
- [x] Signed release APK build & verification: `bash tools/build-apk.sh && python3 tools/verify_apk.py build/SadaTV-0.1.2-arm64-v8a.apk --verify-signature`

**Dependencies:** Task 8, Task 11

**Files likely touched:**
- `android/app/src/main/kotlin/app/navi/sadatv/feature/settings/SettingsScreen.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/settings/GroupEditorSheet.kt`
- `android/app/src/main/kotlin/app/navi/sadatv/feature/settings/BiometricPinGate.kt`
- `tools/build-apk.sh`
- `docs/DEVICE-CHECKLIST.md`

**Estimated scope:** Medium (5 files)

---

## Checkpoint 4: Complete (Release Ready)
- [x] All 12 tasks checked off, Rust + Android tests & lint 100% green
- [x] Signed `build/SadaTV-0.1.2-arm64-v8a.apk` + `.sha256` produced and verified (`adb install` ready)
- [x] `CHANGELOG.md` updated and `v0.1.2` prepared for public release
