# Capability Map: SadaTV (Android 12+ / arm64-v8a)

Clean-room open-source Android IPTV & VOD client for **Android 12+ (`arm64-v8a`)**, built on a **Rust Core (`crates/tivi-core` via UniFFI)** + **thin Jetpack Compose Material 3 Expressive & Media3/ExoPlayer shell**, with every IPTV/VOD feature natively unlocked and 100% local-first.

| Module id | Responsibility | Depends on |
|---|---|---|
| `android-toolchain` | Reproducible user-space Linux build setup (`Vendor/` pinned OpenJDK 21, Android SDK 36, NDK r27, `cargo-ndk` `aarch64-linux-android`, Gradle wrapper, release signing key) + gitignore hygiene so `Vendor/`, `build/`, and signing keystores never enter git | — |
| `rust-core` | Pure-Rust engine (`crates/tivi-core`) exposed via UniFFI: streaming M3U / Xtream Codes (`player_api.php` + `get.php`) / Stalker / gzipped XMLTV parsers, SQLite + FTS5 instant catalog/EPG/search/favorites/history/custom-groups/virtual-channels store, series auto-download rule planner, DVR schedule engine, and AES-256-GCM credential vault | — |
| `player-engine` | AndroidX Media3 / ExoPlayer + FFmpeg extension + `MediaSessionService`: sub-second Live TV zapping, VOD Movies/Series, Catch-up TV, Multi-View (up to 4 simultaneous streams), Picture-in-Picture, audio/subtitle track switcher, playback speed, sleep timer, and hardware Equalizer | `android-toolchain`, `rust-core` |
| `downloads-dvr` | Foreground `VodDownloadService` + `WorkManager` offline downloader (Movies + Series auto-download sync rules: `keepUnwatchedCount`, `deleteWatched`, pause/resume/cancel, offline playback) + `DvrRecordingService` & `AlarmManager` scheduled/instant live stream recording | `android-toolchain`, `rust-core`, `player-engine` |
| `material-app` | Jetpack Compose **Material 3 Expressive** UI (120Hz spring motion, Dynamic Color + AMOLED pitch-black option, predictive back, floating nav bar): Home (Continue Watching, Favorites, Recent), Live TV + horizontal EPG grid + Virtual Channels, Movies & Series VOD catalogs, instant FTS5 Global Search, Downloads & DVR hub, Custom Groups / Hidden Categories / Biometric PIN lock, and encrypted local backup/restore | `android-toolchain`, `rust-core`, `player-engine`, `downloads-dvr` |

**Build order:** `android-toolchain`, `rust-core` → `player-engine` → `downloads-dvr` → `material-app`
