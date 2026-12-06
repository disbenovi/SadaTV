# SadaTV — Agent & Contributor Rules

Open-source, 100% local-first, clean-room Android IPTV & VOD client targeting **Android 12+ (`minSdk = 31`, `targetSdk = 36`, `arm64-v8a`)**.

## Non-Negotiable Boundaries
- **Clean-room**: Keep third-party reference directories (`reference/`) gitignored and out of tracked source/build artifacts. Never copy proprietary code, assets, icons, or ML models, patch licensing, or implement DRM circumvention.
- **Zero bloat / zero tracking**: All IPTV/VOD features (unlimited playlists, custom XMLTV, offline VOD downloads + series sync rules, live DVR, multi-view, PiP, custom groups, virtual channels, equalizer, biometric lock) are first-class local features. No ads, analytics, Crashlytics, billing SDKs, or cloud accounts.
- **Credential & URL hygiene**: Never log or display raw provider URLs, usernames, passwords, tokens, or query strings in UI errors, logs, or commit messages. Encrypt stored credentials at rest via AES-256-GCM backed by Android Keystore.
- **Transactional imports**: Refresh failures preserve the last-good catalog and EPG state; channel and stream IDs remain deterministic across refreshes.

## Architecture & Workflow
- **Rust Core (`crates/tivi-core`)**: Streaming parsers (M3U, Xtream, Stalker, `.xml.gz` XMLTV), SQLite + FTS5 catalog/EPG/history/favorites/custom-groups/virtual-channels engine, download & DVR planners, AES-256-GCM vault, exposed to Kotlin via UniFFI (`libtivi_core.so`).
- **Android Shell (`android/`)**: Thin Jetpack Compose Material 3 Expressive UI + AndroidX Media3/ExoPlayer + foreground `VodDownloadService` & `DvrRecordingService`.
- **Git & GitHub (`https://github.com/disbenovi/SadaTV`)**: Trunk-based workflow (`main` always green, short-lived `feature/*` / `fix/*` branches, atomic Conventional Commits, tests verified before every commit, `CHANGELOG.md` updated alongside user-facing changes).
