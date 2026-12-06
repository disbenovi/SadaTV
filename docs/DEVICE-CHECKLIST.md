# On-Device Verification Checklist (Android 12+ / arm64-v8a)

Run these checks after installing `build/SadaTV-0.1.2-arm64-v8a.apk` via:

```bash
adb install -r build/SadaTV-0.1.2-arm64-v8a.apk
```

## 1. First Launch, Vault & Onboarding
- [ ] App launches edge-to-edge at 120Hz with Material You Dynamic Color (verify AMOLED pitch-black toggle in Settings → Appearance).
- [ ] Add Demo HLS playlist (1 tap) and confirm immediate Live TV playback without entering credentials.
- [ ] Add personal M3U / Xtream Codes / Stalker playlist + custom XMLTV EPG URL; confirm credentials persist across force-close & relaunch (Android Keystore + Rust AES-256-GCM vault).
- [ ] Verify HTTP-only playlist is blocked by default until `Allow HTTP sources` is explicitly toggled on for that playlist.

## 2. Live TV, 2D EPG & Playback
- [ ] Scroll 2D Horizontal EPG Timeline smoothly across categories and time slots; confirm Catch-up badge launches time-shifted playback.
- [ ] Create a Virtual 24/7 Channel and verify it starts at the computed live offset.
- [ ] In Player: verify vertical brightness/volume swipes, double-tap seek, Fit/Fill/Zoom modes, Audio/Subtitle track picker, Hardware Equalizer presets, Sleep Timer, and fullscreen rotation with zero rebuffering.
- [ ] Swipe Home during playback and verify Picture-in-Picture (PiP) + lock-screen `MediaSession` controls.
- [ ] Open Multi-View with 2–4 streams; confirm single active audio focus and tap-to-swap audio / promote to fullscreen.

## 3. VOD, Search, Offline Downloads & Live DVR
- [ ] Open Global Search and verify instant (`<15ms`) ranked results across Live Channels, EPG Programs, Movies, and Series.
- [ ] Open a Movie and Series Detail screen; resume playback after seeking and confirm Continue Watching updates on Home.
- [ ] Queue an offline Movie/Episode download; verify foreground notification progress, Pause/Resume, toggle **Airplane Mode**, and confirm seamless offline playback.
- [ ] Enable Series Auto-Download Sync (`keep N unwatched`, `delete watched`) and run `Sync Now` from Downloads & DVR Hub.
- [ ] Trigger Instant Live DVR recording (and a scheduled EPG timer); confirm foreground notification, Stop action, local `.ts` playback offline, and delete cleanup.

## 4. Privacy Lock & Encrypted Backup
- [ ] Set a 4–6 digit PIN and enable Biometric unlock in Settings; lock/hide a category and verify Biometric/PIN gate protects Group Editor.
- [ ] Export an encrypted `.tivibackup` file via Android SAF with a passphrase, then test Restore to confirm playlists, favorites, custom groups, and rules round-trip cleanly.
