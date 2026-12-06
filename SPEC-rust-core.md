# Spec: `rust-core`

## Objective
Implement `crates/tivi-core`, a high-throughput, memory-bounded Rust engine exposed via UniFFI that handles all playlist ingestion, streaming parsers, local SQLite + FTS5 catalog/EPG indexing, custom groups & virtual 24/7 channels, catch-up URL resolution, series auto-download rule planning, DVR schedule calculation, and AES-256-GCM credential encryption.

## Tech Stack
- **Language**: Rust 2024 edition (`rustc 1.99.1`)
- **Crates**:
  - `uniffi = "0.28"` (Kotlin FFI bindings)
  - `rusqlite = { version = "0.32", features = ["bundled"] }` (bundled SQLite 3.46+ with FTS5)
  - `reqwest = { version = "0.12", default-features = false, features = ["rustls-tls", "stream", "gzip", "json"] }`
  - `tokio = { version = "1", features = ["rt-multi-thread", "macros", "fs", "sync", "time"] }`
  - `quick-xml = "0.37"` + `flate2 = "1.0"` (streaming XMLTV & `.xml.gz` parser)
  - `serde = { version = "1", features = ["derive"] }`, `serde_json = "1"`
  - `aes-gcm = "0.10"`, `rand = "0.8"`, `sha2 = "0.10"`, `Zeroize = "1.8"`
  - `thiserror = "2.0"`

## Commands
```bash
# Run full Rust unit + integration test suite natively on Linux x86_64
~/.cargo/bin/cargo test --manifest-path crates/Cargo.toml --all-targets

# Run Clippy strict lints (zero warnings)
~/.cargo/bin/cargo clippy --manifest-path crates/Cargo.toml --all-targets -- -D warnings

# Format check
~/.cargo/bin/cargo fmt --manifest-path crates/Cargo.toml -- --check
```

## Project Structure
```text
crates/
  Cargo.toml             → Workspace manifest
  tivi-core/
    Cargo.toml
    src/
      lib.rs             → UniFFI exported TiviEngine facade & sanitized error types
      vault.rs           → AES-256-GCM envelope encryption using caller-supplied Android Keystore 32-byte key
      models.rs          → Playlist, LiveChannel, VodMovie, Series, Episode, EpgProgram, VirtualChannel, DownloadRule, DvrJob
      parsers/
        m3u.rs           → Streaming #EXTM3U parser (tvg-id, tvg-logo, group-title, catchup, catchup-source, get.php detection, live vs VOD classification)
        xtream.rs        → Xtream Codes player_api.php client & tolerant JSON decoders (string/int IDs, direct_source, tv_archive, HLS preference)
        stalker.rs       → Stalker / MAG portal handshake, profile, ITV genres/channels, VOD, and ordered-link resolution
        xmltv.rs         → Streaming XMLTV (.xml & .xml.gz) parser with timezone offset & guide time-shift adjustment
      storage/
        schema.rs        → Transactional SQLite WAL schema + FTS5 virtual tables for sub-10ms global search
        catalog_repo.rs  → Transactional refresh (atomic swap preserving stable IDs, favorites, watch progress, custom order, hidden flags)
        epg_repo.rs      → Horizontal timeline window queries (channel batch × [start_ts, end_ts]) & now/next lookup
        groups_repo.rs   → Custom groups, hidden categories/channels, per-group manual sort order, and Virtual 24/7 Channels (scheduled loops)
        planner.rs       → Series auto-download sync planner (keepUnwatchedCount, deleteWatched) & DVR conflict/schedule resolver
        backup.rs        → Encrypted .tivibackup snapshot export & import
    tests/               → Integration tests with realistic M3U, Xtream, Stalker, and gzipped XMLTV fixtures (zero real network)
```

## Code Style
Idiomatic, panic-free library code (`#![deny(clippy::unwrap_used)]` in `src/`), streaming byte readers bounded by explicit size caps, and sanitized error surfaces that never leak provider credentials:
```rust
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum TiviError {
    #[error("Network request failed ({status_code})")]
    HttpStatus { status_code: u16 },
    #[error("Invalid playlist format: {reason}")]
    Parse { reason: String },
    #[error("Storage error: {reason}")]
    Storage { reason: String },
    #[error("Vault decryption failed")]
    Crypto,
}
```

## Testing Strategy
- **Unit & property tests (`src/**`)**: Parser edge cases (malformed `#EXTINF`, mixed string/integer Xtream `stream_id`, large 64-bit IDs, gzipped XMLTV with `+0200` offsets, catch-up URL template substitution `${start}`, `{utc}`, `{duration}`).
- **Integration tests (`tests/`)**: Mock HTTP server (`tokio::net::TcpListener`) verifying transactional refresh rollback on HTTP 500, HTTP downgrade rejection unless `allow_cleartext` is enabled for that playlist, FTS5 search across 50,000 channels + VOD titles in `<15ms`, series auto-download diff calculation, and encrypted backup round-trips.
- **Coverage bar**: `>=85%` line coverage on `parsers/`, `storage/`, and `vault.rs`.

## Boundaries
- **Always do**: Enforce hard memory/stream limits (64 MB playlist/JSON, 128 MB compressed XMLTV streamed in chunks); keep channel/VOD IDs deterministic (`sha256(playlist_id || kind || provider_stream_id)`); zeroize plaintext credentials after encryption; run `cargo test` and `cargo clippy` before every commit.
- **Ask first**: Adding heavy native C/C++ dependencies beyond bundled SQLite, or changing the SQLite schema without a migration in `schema.rs`.
- **Never do**: Use `.unwrap()` or `.expect()` in library runtime paths; log or return URLs containing `username=`, `password=`, or tokens; wipe existing catalog rows before new refresh data has finished parsing.

## Success Criteria
1. Parses a 25,000-entry `#EXTM3U` fixture in `<150ms` and a 100,000-program `.xml.gz` XMLTV fixture in `<600ms` with bounded memory (`<64 MB` RSS delta).
2. Supports unlimited playlists across **M3U**, **Xtream Codes**, and **Stalker/MAG** sources, plus custom per-playlist **XMLTV EPG** overrides.
3. FTS5 search across Live Channels, Current/Upcoming EPG Programs, Movies, and Series returns ranked hits in `<15ms`.
4. Failed provider/EPG refreshes leave existing catalog, favorites, custom groups, and watch history 100% intact.
5. `cargo test` and `cargo clippy -- -D warnings` pass with zero warnings.

## Open Questions
- None.
