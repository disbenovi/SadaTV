# SadaTV

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Android 12+](https://img.shields.io/badge/Android-12%2B%20(minSdk%2031)-3DDC84.svg)](https://developer.android.com/about/versions/12)
[![ABI arm64-v8a](https://img.shields.io/badge/ABI-arm64--v8a%20(16%20KiB)-informational.svg)](https://developer.android.com/guide/practices/page-sizes)

**SadaTV** (*"Our TV"* in Punjabi) is an open-source, local-first Android IPTV & VOD player built with a Rust core engine and a Jetpack Compose Material 3 Expressive UI.

> **Bring your own playlist — no media or channels included.**
>
> SadaTV is a client-side media player only and includes **no media, channels, playlists, or EPG data**. You must supply your own legally obtained M3U, Xtream Codes, or Stalker sources. A 1-tap public test-stream demo (Big Buck Bunny / Tears of Steel / Apple fMP4 / Shaka Angel One) is included for evaluation.

---

## Features

- **Playlist & EPG Engine (`crates/tivi-core`)**: Streaming M3U / `#EXTM3U`, Xtream Codes (`player_api.php` + `get.php`), Stalker/MAG portals, and `.xml` / `.xml.gz` XMLTV EPG parsing backed by WAL-mode SQLite + FTS5 instant search.
- **Encrypted Local Vault**: Hardware-backed Android Keystore unwrapping an AES-256-GCM Rust credential vault; salted PBKDF2 PIN & Biometric category/group lock; encrypted `.tivibackup` local export/import.
- **Media3 / ExoPlayer + FFmpeg**: Live TV channel zapping, VOD Movies & Series with resume tracking, Catch-up TV, up to 4-way Multi-View, Picture-in-Picture, audio/subtitle switching, playback speed, sleep timer, and hardware Equalizer.
- **Offline Downloads & Live DVR**: Background VOD movie/episode downloads, per-series Auto-Download Sync rules (`keepUnwatchedCount`, `deleteWatched`, Wi-Fi only), and instant/EPG-scheduled Live TV DVR recording.
- **Material 3 Expressive UI**: Dynamic Color + optional pitch-black AMOLED dark theme, custom channel groups, Virtual 24/7 Channels, and zero ads, analytics, or paywalls.

---

## Screenshots

| Onboarding | Home | Live TV & 2D EPG |
| :---: | :---: | :---: |
| ![Onboarding](docs/screenshots/01-onboarding.png) | ![Home](docs/screenshots/02-home.png) | ![Live TV & 2D EPG](docs/screenshots/03-live-epg.png) |

| VOD Catalog | Downloads & DVR | Settings |
| :---: | :---: | :---: |
| ![VOD Catalog](docs/screenshots/04-vod-catalog.png) | ![Downloads & DVR](docs/screenshots/05-downloads-dvr.png) | ![Settings](docs/screenshots/06-settings.png) |

---

## Target Platform & Limitations

- **Android 12+** (`minSdk = 31`, `targetSdk = 36`)
- **`arm64-v8a` only** (16 KiB ELF page-aligned native Rust library)
- **Mobile-first touch UI** — designed for phones and tablets; there is **no Android TV / Leanback D-pad navigation UI yet**.

---

## Support Boundaries

> Built for my own use and shared publicly as open-source software. Pull requests and bug reports are welcome, but **no support is provided for specific IPTV providers, third-party streams, or playlists**.

Please do not open issues requesting playlists, provider credentials, stream sources, or provider-specific troubleshooting.

---

## Installation

### Option 1: GitHub Releases (Direct APK)
1. Download the latest `SadaTV-<version>-arm64-v8a.apk` (and optional `.sha256` checksum) from [GitHub Releases](https://github.com/disbenovi/SadaTV/releases).
2. Verify the SHA-256 checksum if desired, then install the APK on your Android 12+ (`arm64-v8a`) device.

### Option 2: Obtainium (Recommended for Automatic Updates)
1. Install [Obtainium](https://obtainium.imranr.dev/).
2. Add app source URL: `https://github.com/disbenovi/SadaTV`.
3. Official release APKs on `disbenovi/SadaTV` are signed with the maintainer's persistent release key so Obtainium can perform seamless **in-place upgrades** without uninstalling or losing local playlists/downloads. *(Note: builds from third-party forks without the release signing secrets fall back to an ephemeral CI key and cannot upgrade in-place over official releases.)*

---

## Architecture & Build from Source

### Stack Overview
- **`crates/tivi-core`** (Rust + UniFFI + SQLite/FTS5): Streaming playlist/XMLTV ingestion, catalog & 2D EPG storage, search indexing, download/DVR planners, encrypted backups, and AES-256-GCM vault compiled to `libtivi_core.so` (`aarch64-linux-android`, 16 KiB page-aligned).
- **`android/core/player`** (AndroidX Media3 + Jellyfin FFmpeg decoder): App-scoped `PlayerController`, `MultiViewController`, `IptvMediaSessionService`, `EqualizerController`, and `SleepTimerManager`.
- **`android/core/downloads`** (Media3 `DownloadService` + WorkManager + AlarmManager): Offline VOD downloads, series auto-download sync, and Live TV DVR recording.
- **`android/app`** (Jetpack Compose Material 3 Expressive + Navigation Compose + Coil 3 + Biometric): Single-activity mobile UI (`app.navi.sadatv`).

### Prerequisites
- Linux `x86_64` host (or GitHub Actions `ubuntu-latest`)
- Rust stable toolchain with `aarch64-linux-android` target + `cargo-ndk`
- JDK 21 (Eclipse Temurin)
- Android SDK `platforms;android-36`, `build-tools;36.0.0`, `ndk;27.2.12479018`
- Python 3 (for APK verification)

On a fresh Linux host without system-wide Java/Android SDK installs, you can provision everything locally into gitignored `Vendor/` (no `sudo` required):

```bash
bash tools/bootstrap-android.sh
```

### Canonical Build & Test Commands

```bash
# 1. Run Rust unit & integration tests + strict Clippy lints
cargo test --manifest-path crates/Cargo.toml --all-targets
cargo clippy --manifest-path crates/Cargo.toml --all-targets -- -D warnings

# 2. Build Rust arm64-v8a native library (16 KiB aligned) + Kotlin UniFFI bindings
bash tools/build-rust-android.sh

# 3. Run Python APK validator unit tests
python3 -m unittest discover -s tools -p 'test_*.py'

# 4. Run Android JVM unit tests & Android Lint
bash tools/gradle.sh testDebugUnitTest lintDebug

# 5. Build, sign, and verify the release APK
bash tools/build-apk.sh
python3 tools/verify_apk.py build/SadaTV-0.1.2-arm64-v8a.apk --verify-signature
```

---

## License

SadaTV is licensed under the **GNU General Public License v3.0** ([`LICENSE`](LICENSE)).

This project links [`org.jellyfin.media3:media3-ffmpeg-decoder`](https://github.com/jellyfin/jellyfin-androidx-media) (`GPL-3.0`) for software audio decoding alongside AndroidX Media3, Coil, OkHttp, and Rust ecosystem crates.
