# Spec: `material-app`

## Objective
Build the flagship Android 12+ (`arm64-v8a`) application (`android/app`) using **Jetpack Compose Material 3 Expressive**, delivering silky 120Hz navigation, Dynamic Color + optional pitch-black AMOLED theme, predictive back gestures, and unrestricted access to Home, Live TV + Horizontal EPG + Virtual Channels, Movies & Series VOD, Instant FTS5 Global Search, Offline Downloads & DVR Hub, Custom Groups / Biometric Lock, and Encrypted Local Backup.

## Tech Stack
- **UI Toolkit**: Jetpack Compose BOM `2025.x` / `androidx.compose.material3` (Material 3 Expressive motion, expressive navigation bar, `ModalBottomSheet`, shared-element transitions)
- **Architecture**: Single-Activity (`MainActivity`), Kotlin `StateFlow`, Jetpack Navigation Compose (type-safe Kotlin Serialization routes), Coil `3.x` (bounded memory/disk poster & channel logo cache)
- **Security**: `androidx.biometric:biometric` (hardware fingerprint / biometric unlock + fallback 4–6 digit PIN for hidden/locked categories & profiles) + Android `KeyStore` `AES/GCM/NoPadding` master key feeding `rust-core` vault

## Commands
```bash
# Run ViewModel & UI state unit tests
bash tools/gradle.sh :app:testDebugUnitTest

# Run Android Lint across app
bash tools/gradle.sh :app:lintDebug

# Build & verify signed release APK
bash tools/build-apk.sh
```

## Project Structure
```text
android/app/
  build.gradle.kts
  src/main/
    AndroidManifest.xml
    kotlin/app/navi/sadatv/
      MainActivity.kt               → Edge-to-edge 120Hz host, predictive back, PiP lifecycle hooks
      SadaTvApp.kt                  → App-level DI container, Keystore -> Rust TiviEngine init
      designsystem/                 → Material 3 Expressive theme (Dynamic Color, AMOLED dark, typography, spring specs)
      navigation/                   → Type-safe NavHost + docked/floating expressive bottom bar & mini-player bar
      feature/
        onboarding/                 → Add/Edit Playlist (Xtream login, M3U URL/file, Stalker MAC, custom XMLTV URL, demo stream)
        home/                       → Continue Watching rail, Pinned Favorites, Recent Live Channels, On-Now Sports/Featured, Newly Added VOD
        live/                       → Category chips, Custom Groups, Channel list + synchronized 2D Horizontal EPG Timeline, Catch-up badge, Virtual 24/7 Channels
        vod/                        → Movies & Series poster grids, genre/provider filters, rich Detail screen (seasons/episodes, cast, ratings, Download & Series Auto-Sync toggle)
        search/                     → Instant FTS5 global search across Live Channels, EPG Programs (live & catch-up), Movies, and Series
        downloads/                  → Active transfers, Offline Library, Series Auto-Download rules, Scheduled & Recorded DVR items, Storage meter
        player/                     → Inline + Fullscreen gesture player (brightness/volume vertical swipes, double-tap seek, channel zap drawer, Multi-View 2-4 grid, Equalizer sheet, Subtitles/Audio sheet, PiP, Record button)
        settings/                   → Playlist manager, Custom Groups & Channel Reorder/Hide editor, Biometric/PIN lock, Theme (Material You / AMOLED), Player & Buffer tuning, Encrypted .tivibackup Export/Import, Open-source licenses
```

## Code Style
Stateless, previewable `@Composable` screens driven by immutable `UiState` + single `onAction` lambda, edge-to-edge insets, and expressive spring physics:
```kotlin
@Composable
fun HomeScreen(
    uiState: HomeUiState,
    onAction: (HomeAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Pure Material 3 Expressive rendering — no ViewModels or side-effects inside stateless screen
}
```

## Testing Strategy
- **ViewModel unit tests (`:app:testDebugUnitTest`)**: Onboarding validation (Xtream/M3U/Stalker), Home rails aggregation, Live EPG timeline viewport math, VOD detail episode/download actions, PIN/Biometric lock gating of hidden categories, and Settings backup/restore flows.
- **Release verification**: `bash tools/build-apk.sh` + `docs/DEVICE-CHECKLIST.md` covering Android 12+ installation, 120Hz EPG scrolling, PiP, Multi-View, offline Airplane Mode playback, and DVR capture.

## Boundaries
- **Always do**: Support edge-to-edge system bars and display cutouts; ensure every screen has clean empty, loading, and sanitized error states; provide a built-in public HLS demo option so UI/playback can be tested immediately before adding a personal playlist.
- **Ask first**: Adding external network calls to third-party metadata APIs (TMDB/OpenSubtitles) — keep 100% provider/local-only by default unless requested.
- **Never do**: Include paywall banners, locked toggles, analytics trackers, or third-party proprietary icons/drawables.

## Success Criteria
1. Launches into a polished Material 3 Expressive interface on Android 12+ (`arm64-v8a`) with Dynamic Color + optional pitch-black AMOLED mode and smooth 120Hz scrolling across 10,000+ channels.
2. Supports adding/switching unlimited M3U, Xtream, and Stalker playlists + custom XMLTV EPG URLs, with encrypted credential storage.
3. Exposes every power feature natively: 2D EPG timeline, Catch-up, VOD Movies/Series, Offline Downloads + Series Auto-Sync, Live DVR, 4-way Multi-View, PiP, Hardware Equalizer, Custom Groups, Virtual 24/7 Channels, Biometric Lock, and Encrypted Local Backup/Restore.

## Open Questions
- None (strictly focused on IPTV/VOD playlists: Xtream, M3U, Stalker, and XMLTV).
