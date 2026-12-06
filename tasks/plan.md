# Implementation Plan: SadaTV

## Overview
Build a clean-room, open-source Android IPTV & VOD application targeting **Android 12+ (`arm64-v8a`, `minSdk 31`, `targetSdk 36`)** with zero tracking, zero cloud/telemetry bloat, a pure-Rust engine (`crates/tivi-core` via UniFFI), AndroidX Media3/ExoPlayer + FFmpeg playback, foreground offline VOD downloads + series auto-sync rules, live stream DVR recording, and a 120Hz Jetpack Compose **Material 3 Expressive** interface.

Fine-grained implementation tasks live in [`tasks/todo.md`](todo.md) and roll up to module epics `#1`–`#5` on `https://github.com/disbenovi/SadaTV`.

## Architecture Decisions
1. **Rust Owns All Parsing, Indexing, Planning & Crypto (`crates/tivi-core`)**: M3U, Xtream (`player_api.php` + `get.php`), Stalker/MAG, and `.xml.gz` XMLTV stream directly into a WAL-mode SQLite + FTS5 database in Rust. Kotlin UI observes lightweight paged queries via UniFFI, keeping GC pressure near zero even on 50,000+ channel playlists.
2. **Zero-Sudo Pinned `Vendor/` Android Toolchain**: For local Linux builds without system-wide SDK installs, `tools/bootstrap-android.sh` provisions SHA-256-verified Temurin OpenJDK 21, Android SDK 36, and NDK r27 inside gitignored `Vendor/`, while scripts honor pre-set CI environment variables (`JAVA_HOME`, `ANDROID_HOME`, `ANDROID_NDK_HOME`).
3. **App-Scoped Media3 Player + Dedicated Multi-View Pool**: `PlayerController` lives at application scope so portrait/landscape rotation, fullscreen transitions, and Picture-in-Picture never tear down the active `ExoPlayer`. `MultiViewController` manages up to 4 concurrent decoders with strict single-audio-focus enforcement.
4. **Keystore-Backed Credential Vault & Sanitized Errors**: Android `KeyStore` generates a hardware-backed 256-bit key used to unwrap `rust-core`'s AES-256-GCM vault key; Rust zeroizes plaintext credentials and strips URLs/query strings from every `TiviError`.
5. **Trunk-Based Git & GitHub Workflow**: Short-lived `feature/<slice>` branches per vertical slice, atomic Conventional Commits verified by `cargo test` / `cargo clippy` / Gradle `testDebugUnitTest` + `lintDebug`, merged cleanly back to `main` and pushed to GitHub.

## Dependency Graph

```text
[Task 1: Rust Vault + SQLite/FTS5 Schema] ──► [Task 2: Streaming M3U/Xtream/Stalker/XMLTV Parsers]
                                                        │
                                                        ▼
[Task 4: Linux Android/NDK + UniFFI Pipeline] ◄── [Task 3: Transactional Repos, Virtual Channels & Planners]
                    │
                    ├──────────────────────────────┐
                    ▼                              ▼
  [Task 5: M3 Expressive Shell + Onboarding]   [Task 6: Media3 PlayerController + Equalizer + PiP]
                    │                              │
                    └──────────────┬───────────────┘
                                   ▼
            [Task 7: Live TV + 2D EPG + Catch-up + 4-Way Multi-View]
                                   │
                    ┌──────────────┼──────────────┐
                    ▼              ▼              ▼
        [Task 8: Home + Search] [Task 9: VOD] [Task 10: Offline VOD Downloads + Auto-Sync]
                                                  │
                                                  ▼
                                   [Task 11: Live DVR + Downloads/DVR Hub]
                                                  │
                                                  ▼
                      [Task 12: Custom Groups, Biometric Lock, Backup & Release APK]
```

## Parallelization Opportunities
- **Parallel Pair A (Foundation)**: Task 1–3 (`rust-core` pure Rust implementation & Linux tests) and Task 4 (`Vendor/` JDK 21 + Android SDK 36 + NDK r27 bootstrap & Gradle project skeleton) have zero mutual blockers until the final UniFFI `.so` bind step at the end of Task 4.
- **Parallel Pair B (Core Playback vs Shell)**: Once Task 4 binds `TiviEngine`, Task 5 (M3 Expressive theme, NavHost, Playlist Onboarding) and Task 6 (`core:player` Media3/ExoPlayer + Equalizer + SleepTimer) touch disjoint modules (`:app` vs `:core:player`) and can run in parallel.
- **Parallel Pair C (Post-Live Slices)**: After Checkpoint 2, Task 8 (Home + FTS5 Search), Task 9 (VOD Catalog + Detail), and Task 10 (`:core:downloads` DownloadService + SyncWorker) touch independent packages/modules.

## Task Summary Index (Canonical Checklist in [`tasks/todo.md`](todo.md))

### Phase 1: Foundation & Rust Core (Modules `#1`, `#2`)
- **Task 1**: Rust workspace, AES-256-GCM vault & SQLite/FTS5 schema *(M)*
- **Task 2**: Streaming M3U, Xtream, Stalker & `.xml.gz` XMLTV parsers *(M)*
- **Task 3**: Transactional catalog/EPG repos, custom groups, virtual 24/7 channels, planners & `.tivibackup` *(M)*
- **Task 4**: Zero-sudo Linux Android/NDK toolchain, Gradle multi-module skeleton & UniFFI `arm64-v8a` bridge *(M)*
- **Checkpoint 1**: Rust suite + Clippy clean; `arm64-v8a` `libtivi_core.so` + Kotlin bindings generated; skeleton APK builds.

### Phase 2: Onboarding, Live TV, 2D EPG & Playback (Modules `#3`, `#5`)
- **Task 5**: Material 3 Expressive theme, Keystore -> `TiviEngine` init & Playlist Onboarding + Demo HLS *(M)*
- **Task 6**: App-scoped Media3/ExoPlayer + FFmpeg `PlayerController`, `MediaSessionService`, Equalizer & Sleep Timer *(M)*
- **Task 7**: Live TV, 2D Horizontal EPG Timeline, Catch-up, Virtual Channels & Gesture/Multi-View Player UI *(M)*
- **Checkpoint 2**: Complete Live TV + EPG + Multi-View + PiP vertical slice verified via unit tests & debug APK build.

### Phase 3: Home, Search, VOD, Offline Downloads & Live DVR (Modules `#4`, `#5`)
- **Task 8**: Home dashboard rails (Continue Watching, Favorites, Recent) & `<15ms` FTS5 Global Search *(S/M)*
- **Task 9**: VOD Movies & Series grids, category filters, rich Detail screen & episode resume tracking *(S/M)*
- **Task 10**: Foreground `VodDownloadService`, offline VOD manager & Series Auto-Download `DownloadSyncWorker` *(M)*
- **Task 11**: Live `DvrRecordingService`, `DvrScheduler` exact EPG alarms & Downloads/DVR Hub UI *(M)*
- **Checkpoint 3**: VOD, offline Airplane-Mode playback routing, series auto-sync rules, and DVR schedules pass tests & lint.

### Phase 4: Power Customization, Security, Backup & Release Packaging (Modules `#1`, `#5`)
- **Task 12**: Custom Groups / Channel Reorder & Hide editor, Biometric/PIN lock, Encrypted Backup/Restore & signed Release APK (`build-apk.sh` + `DEVICE-CHECKLIST.md`) *(M)*
- **Checkpoint 4 (Complete)**: Full test + lint suite green, signed `SadaTV-0.1.2-arm64-v8a.apk` verified by `apksigner` & `verify_apk.py`, `CHANGELOG.md` updated.

## Risks and Mitigations
| Risk | Impact | Mitigation |
|---|---|---|
| Large provider playlists (50k+ streams / 100 MB XMLTV) cause OOM on mobile | High | Stream network/file bytes through `BufRead` + `quick-xml` / line iterators in Rust directly into batched SQLite WAL transactions; enforce hard byte caps. |
| Provider refresh failure wipes user's channel list or breaks favorite/history links | High | Stage incoming sync in temporary/generation-keyed tables inside a SQLite transaction and swap only on success; derive IDs deterministically from `(playlist_id, kind, provider_stream_id)`. |
| Media3 FFmpeg audio extension availability for `arm64-v8a` | Medium | Use Maven-published Jellyfin `org.jellyfin.media3:media3-ffmpeg-decoder` (`arm64-v8a`) with clean fallback to platform MediaCodec if unavailable. |
| UniFFI Kotlin version mismatch with AGP/Kotlin 2.1 | Medium | Pin `uniffi = "0.28"` + JNA `5.14.0@aar` and verify generated Kotlin compiles in Task 4 (fail fast at Checkpoint 1). |
| Forgotten Live DVR recording fills device storage | Medium | Enforce configurable free-space floor (`default: 2 GB` checked every 64 MB) and max recording cap (`default: 4h`). |

## Open Questions
- None.
