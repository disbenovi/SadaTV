# Changelog

All notable changes to **SadaTV** are documented in this file, grouped by user-facing impact (`Added`, `Changed`, `Fixed`, `Removed`, `Security`).

## [0.1.2] - 2026-12-05

### Added
- Rebranded application and package identity to **SadaTV** (`app.navi.sadatv`) with a redesigned Material You adaptive and monochrome launcher icon.
- Enabled R8 minification and resource shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`) with explicit UniFFI/JNA, Navigation, and Media3 FFmpeg keep rules.
- Added GNU General Public License v3.0 (`LICENSE`), public `README.md` with captured app screenshots, and GitHub Actions CI & Release workflows (`.github/workflows/ci.yml`, `.github/workflows/release.yml`).

### Fixed
- Fixed VOD Series detail screen returning "Requested playlist or item was not found" by passing `StreamKind.SERIES` (instead of `StreamKind.EPISODE`) from Series, Movies, Search, and Settings category lists.

## [0.1.1] - 2026-12-05

### Fixed
- Fixed `Connection error: error decoding response body` on real-world Xtream/M3U panels by disabling `reqwest` auto-gzip (using manual magic-byte `MultiGzDecoder` with raw fallback), switching to HTTP/1.1 with transient retry on `Connection: close`, stripping UTF-8 BOMs, raising playlist payload cap to 128 MB, and fetching Xtream catalog endpoints sequentially so per-account connection limits aren't tripped.

## [0.1.0] - 2026-12-05

### Added
- **Rust Core (`crates/tivi-core` via UniFFI)**: Streaming M3U, Xtream Codes (`player_api.php` + `get.php`), Stalker/MAG, and `.xml.gz` XMLTV parsers; transactional WAL SQLite + FTS5 `<15ms` search & 2D EPG index; custom groups, Virtual 24/7 Channels, series auto-download & DVR planners; AES-256-GCM credential vault and encrypted `.tivibackup` export/import.
- **Zero-Sudo Linux Android Build (`tools/`)**: Pinned `Vendor/` JDK 21, Android SDK 36, NDK r27, `cargo-ndk` `arm64-v8a` 16 KiB-aligned builds, local release signing (`tools/build-apk.sh`), and `tools/verify_apk.py` validator.
- **Media3 / ExoPlayer Playback (`:core:player`)**: App-scoped rotation/PiP-safe `PlayerController`, FFmpeg audio decoding, `IptvMediaSessionService`, 2–4 stream `MultiViewController`, hardware Equalizer + LoudnessEnhancer, and Sleep Timer.
- **Offline Downloads & Live DVR (`:core:downloads`)**: Foreground `VodDownloadService` (Media3 adaptive HLS/DASH + resumable OkHttp direct MP4/MKV), `DownloadSyncWorker` series auto-download rules (`keepUnwatchedCount`, `deleteWatched`, Wi-Fi only), `DvrRecordingService` (MPEG-TS/HLS capture with 4h cap & 64 MiB periodic storage-floor checks), and `DvrScheduler` exact EPG alarms with reboot recovery.
- **Material 3 Expressive UI (`:app`)**: 120Hz Dynamic Color + pitch-black AMOLED dark theme, Playlist Onboarding + 1-tap Demo HLS, Home Continue Watching / Favorites / Recent rails, Live TV + 2D Horizontal EPG Timeline + Virtual Channels, VOD Movies & Series poster grids & details, FTS5 Global Search, Downloads & DVR Hub, Custom Groups / Hide / Biometric & PIN privacy lock, and Encrypted Backup Settings.
- **Documentation**: 5-module capability map & specifications, and on-device verification checklist (`docs/DEVICE-CHECKLIST.md`).

### Security
- Hardware-backed Android Keystore master key unwrapping Rust AES-256-GCM vault; salted PBKDF2 PIN storage; cleartext HTTP blocked by default per playlist; sanitized errors and notifications preventing URL/credential leakage.
