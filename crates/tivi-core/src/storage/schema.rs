use std::time::Duration;

use rusqlite::{Connection, OpenFlags};

use crate::{TiviError, sanitize_error_text};

pub const CURRENT_SCHEMA_VERSION: u32 = 1;

const SCHEMA_V1_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS vault_meta (
    key TEXT PRIMARY KEY,
    value BLOB NOT NULL
);

CREATE TABLE IF NOT EXISTS playlists (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    kind TEXT NOT NULL,
    server_host TEXT NOT NULL,
    credentials_enc BLOB NOT NULL,
    has_custom_epg INTEGER NOT NULL DEFAULT 0,
    user_agent TEXT,
    epg_offset_minutes INTEGER NOT NULL DEFAULT 0,
    allow_cleartext_http INTEGER NOT NULL DEFAULT 0,
    enabled INTEGER NOT NULL DEFAULT 1,
    live_active_gen INTEGER NOT NULL DEFAULT 1,
    vod_active_gen INTEGER NOT NULL DEFAULT 1,
    epg_active_gen INTEGER NOT NULL DEFAULT 1,
    last_refreshed_at INTEGER,
    last_epg_refreshed_at INTEGER,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS categories (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    kind TEXT NOT NULL,
    provider_category_id TEXT NOT NULL,
    name TEXT NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    is_hidden INTEGER NOT NULL DEFAULT 0,
    is_locked INTEGER NOT NULL DEFAULT 0,
    active_gen INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS live_channels (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    provider_stream_id TEXT NOT NULL,
    category_id TEXT,
    category_name TEXT NOT NULL,
    name TEXT NOT NULL,
    stream_number INTEGER,
    logo_url TEXT,
    epg_channel_id TEXT,
    stream_url_enc BLOB NOT NULL,
    catchup_mode TEXT NOT NULL DEFAULT 'NONE',
    catchup_source_enc BLOB,
    catchup_days INTEGER NOT NULL DEFAULT 0,
    sort_order INTEGER NOT NULL DEFAULT 0,
    is_hidden INTEGER NOT NULL DEFAULT 0,
    active_gen INTEGER NOT NULL DEFAULT 1
);

CREATE INDEX IF NOT EXISTS idx_live_playlist_cat
    ON live_channels (playlist_id, category_id, sort_order);

CREATE INDEX IF NOT EXISTS idx_live_epg_id
    ON live_channels (epg_channel_id);

CREATE TABLE IF NOT EXISTS epg_programs (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    channel_id TEXT NOT NULL REFERENCES live_channels(id) ON DELETE CASCADE,
    epg_channel_id TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT,
    category TEXT,
    start_ts INTEGER NOT NULL,
    end_ts INTEGER NOT NULL,
    has_catchup INTEGER NOT NULL DEFAULT 0,
    active_gen INTEGER NOT NULL DEFAULT 1
);

CREATE INDEX IF NOT EXISTS idx_epg_window
    ON epg_programs (channel_id, active_gen, start_ts, end_ts);

CREATE TABLE IF NOT EXISTS vod_movies (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    provider_stream_id TEXT NOT NULL,
    category_id TEXT,
    category_name TEXT NOT NULL,
    title TEXT NOT NULL,
    poster_url TEXT,
    backdrop_url TEXT,
    plot TEXT,
    cast_names TEXT,
    genre TEXT,
    year INTEGER,
    rating REAL,
    duration_secs INTEGER,
    container_extension TEXT,
    stream_url_enc BLOB NOT NULL,
    added_at INTEGER,
    active_gen INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS vod_series (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    provider_series_id TEXT NOT NULL,
    category_id TEXT,
    category_name TEXT NOT NULL,
    title TEXT NOT NULL,
    poster_url TEXT,
    backdrop_url TEXT,
    plot TEXT,
    cast_names TEXT,
    genre TEXT,
    year INTEGER,
    rating REAL,
    added_at INTEGER,
    details_fetched_at INTEGER,
    active_gen INTEGER NOT NULL DEFAULT 1
);

CREATE TABLE IF NOT EXISTS vod_episodes (
    id TEXT PRIMARY KEY,
    series_id TEXT NOT NULL REFERENCES vod_series(id) ON DELETE CASCADE,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    provider_episode_id TEXT NOT NULL,
    season_number INTEGER NOT NULL,
    episode_number INTEGER NOT NULL,
    title TEXT NOT NULL,
    plot TEXT,
    still_url TEXT,
    duration_secs INTEGER,
    container_extension TEXT,
    stream_url_enc BLOB NOT NULL,
    active_gen INTEGER NOT NULL DEFAULT 1
);

CREATE INDEX IF NOT EXISTS idx_ep_series_order
    ON vod_episodes (series_id, season_number, episode_number);

CREATE TABLE IF NOT EXISTS favorites (
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    stream_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    added_at INTEGER NOT NULL,
    PRIMARY KEY (stream_id, kind)
);

CREATE TABLE IF NOT EXISTS watch_history (
    stream_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    playlist_id TEXT NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
    position_ms INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL,
    is_watched INTEGER NOT NULL DEFAULT 0,
    last_watched_at INTEGER NOT NULL,
    PRIMARY KEY (stream_id, kind)
);

CREATE TABLE IF NOT EXISTS custom_groups (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    sort_order INTEGER NOT NULL DEFAULT 0,
    is_hidden INTEGER NOT NULL DEFAULT 0,
    is_locked INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS custom_group_channels (
    group_id TEXT NOT NULL REFERENCES custom_groups(id) ON DELETE CASCADE,
    channel_id TEXT NOT NULL REFERENCES live_channels(id) ON DELETE CASCADE,
    sort_order INTEGER NOT NULL,
    PRIMARY KEY (group_id, channel_id)
);

CREATE TABLE IF NOT EXISTS virtual_channels (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    logo_url TEXT,
    epoch_start_ts INTEGER NOT NULL,
    total_duration_secs INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS virtual_channel_entries (
    id TEXT PRIMARY KEY,
    virtual_channel_id TEXT NOT NULL REFERENCES virtual_channels(id) ON DELETE CASCADE,
    stream_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    title TEXT NOT NULL,
    duration_secs INTEGER NOT NULL,
    sort_order INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS download_tasks (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL,
    stream_id TEXT NOT NULL,
    series_id TEXT,
    title TEXT NOT NULL,
    subtitle TEXT,
    kind TEXT NOT NULL,
    status TEXT NOT NULL,
    bytes_downloaded INTEGER NOT NULL DEFAULT 0,
    total_bytes INTEGER,
    local_uri TEXT,
    error_reason TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_download_stream_kind
    ON download_tasks (stream_id, kind);

CREATE TABLE IF NOT EXISTS download_sync_rules (
    series_id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL,
    series_title TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1,
    keep_unwatched_count INTEGER NOT NULL DEFAULT 3,
    delete_watched INTEGER NOT NULL DEFAULT 1,
    wifi_only INTEGER NOT NULL DEFAULT 1,
    updated_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS dvr_jobs (
    id TEXT PRIMARY KEY,
    playlist_id TEXT NOT NULL,
    channel_id TEXT NOT NULL,
    channel_name TEXT NOT NULL,
    program_id TEXT,
    title TEXT NOT NULL,
    start_ts INTEGER NOT NULL,
    end_ts INTEGER NOT NULL,
    status TEXT NOT NULL,
    bytes_recorded INTEGER NOT NULL DEFAULT 0,
    local_uri TEXT,
    error_reason TEXT,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS app_settings (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE VIRTUAL TABLE IF NOT EXISTS catalog_fts USING fts5(
    item_id UNINDEXED,
    playlist_id UNINDEXED,
    kind,
    category_id UNINDEXED,
    title,
    subtitle,
    tokenize = 'unicode61 remove_diacritics 2',
    prefix = '2 3'
);
"#;

/// Opens a read-write SQLite connection configured with WAL mode and standard pragmas.
pub fn open_writer_connection(db_path: &str) -> Result<Connection, TiviError> {
    let conn = if db_path == ":memory:" {
        Connection::open_in_memory().map_err(map_sqlite_err)?
    } else {
        Connection::open_with_flags(
            db_path,
            OpenFlags::SQLITE_OPEN_READ_WRITE
                | OpenFlags::SQLITE_OPEN_CREATE
                | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )
        .map_err(map_sqlite_err)?
    };
    configure_writer_pragmas(&conn)?;
    Ok(conn)
}

/// Opens a short-lived read-only WAL connection for concurrent UI queries.
pub fn open_reader_connection(db_path: &str) -> Result<Connection, TiviError> {
    let conn = Connection::open_with_flags(
        db_path,
        OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
    )
    .map_err(map_sqlite_err)?;
    configure_reader_pragmas(&conn)?;
    Ok(conn)
}

/// Applies required SQLite pragmas on a read-write connection.
pub fn configure_writer_pragmas(conn: &Connection) -> Result<(), TiviError> {
    conn.busy_timeout(Duration::from_millis(5_000))
        .map_err(map_sqlite_err)?;
    conn.execute_batch(
        "PRAGMA journal_mode = WAL;
         PRAGMA foreign_keys = ON;
         PRAGMA synchronous = NORMAL;
         PRAGMA temp_store = MEMORY;",
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

/// Applies required SQLite pragmas on a read-only WAL connection.
pub fn configure_reader_pragmas(conn: &Connection) -> Result<(), TiviError> {
    conn.busy_timeout(Duration::from_millis(5_000))
        .map_err(map_sqlite_err)?;
    conn.execute_batch(
        "PRAGMA query_only = ON;
         PRAGMA foreign_keys = ON;
         PRAGMA synchronous = NORMAL;
         PRAGMA temp_store = MEMORY;",
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

/// Reads `PRAGMA user_version`.
pub fn schema_version(conn: &Connection) -> Result<u32, TiviError> {
    conn.query_row("PRAGMA user_version;", [], |row| row.get::<_, u32>(0))
        .map_err(map_sqlite_err)
}

/// Applies idempotent schema migrations up to `CURRENT_SCHEMA_VERSION`.
pub fn run_migrations(conn: &Connection) -> Result<(), TiviError> {
    let current = schema_version(conn)?;
    if current > CURRENT_SCHEMA_VERSION {
        return Err(TiviError::Storage {
            reason: format!(
                "Database schema version {current} is newer than supported version {CURRENT_SCHEMA_VERSION}"
            ),
        });
    }
    if current < 1 {
        let tx = conn.unchecked_transaction().map_err(map_sqlite_err)?;
        tx.execute_batch(SCHEMA_V1_SQL).map_err(map_sqlite_err)?;
        tx.execute_batch(&format!("PRAGMA user_version = {CURRENT_SCHEMA_VERSION};"))
            .map_err(map_sqlite_err)?;
        tx.commit().map_err(map_sqlite_err)?;
    }
    Ok(())
}

pub(crate) fn map_sqlite_err(err: rusqlite::Error) -> TiviError {
    TiviError::Storage {
        reason: sanitize_error_text(&err.to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::NamedTempFile;

    #[test]
    fn migrations_create_all_tables_indexes_and_fts5_with_wal() {
        let Ok(tmp) = NamedTempFile::new() else {
            panic!("failed to create temp db");
        };
        let path = tmp.path().to_string_lossy().to_string();

        let Ok(writer) = open_writer_connection(&path) else {
            panic!("writer open should succeed");
        };
        assert!(run_migrations(&writer).is_ok());
        // Idempotent re-run succeeds.
        assert!(run_migrations(&writer).is_ok());
        assert_eq!(schema_version(&writer).ok(), Some(CURRENT_SCHEMA_VERSION));

        let journal_mode: Result<String, _> =
            writer.query_row("PRAGMA journal_mode;", [], |r| r.get(0));
        assert_eq!(journal_mode.ok().as_deref(), Some("wal"));

        let fk_enabled: Result<i64, _> = writer.query_row("PRAGMA foreign_keys;", [], |r| r.get(0));
        assert_eq!(fk_enabled.ok(), Some(1));

        let expected_tables = [
            "vault_meta",
            "playlists",
            "categories",
            "live_channels",
            "epg_programs",
            "vod_movies",
            "vod_series",
            "vod_episodes",
            "favorites",
            "watch_history",
            "custom_groups",
            "custom_group_channels",
            "virtual_channels",
            "virtual_channel_entries",
            "download_tasks",
            "download_sync_rules",
            "dvr_jobs",
            "app_settings",
            "catalog_fts",
        ];

        for table in expected_tables {
            let count: Result<i64, _> = writer.query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?1;",
                [table],
                |r| r.get(0),
            );
            assert_eq!(count.ok(), Some(1), "missing table {table}");
        }

        let expected_indexes = [
            "idx_live_playlist_cat",
            "idx_live_epg_id",
            "idx_epg_window",
            "idx_ep_series_order",
            "idx_download_stream_kind",
        ];
        for idx in expected_indexes {
            let count: Result<i64, _> = writer.query_row(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?1;",
                [idx],
                |r| r.get(0),
            );
            assert_eq!(count.ok(), Some(1), "missing index {idx}");
        }
    }

    #[test]
    fn fts5_and_wal_reader_see_committed_writes_and_reject_writes() {
        let Ok(tmp) = NamedTempFile::new() else {
            panic!("failed to create temp db");
        };
        let path = tmp.path().to_string_lossy().to_string();

        let Ok(writer) = open_writer_connection(&path) else {
            panic!("writer open should succeed");
        };
        assert!(run_migrations(&writer).is_ok());

        let insert_res = writer.execute(
            "INSERT INTO catalog_fts (item_id, playlist_id, kind, category_id, title, subtitle)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
            [
                "chan-1",
                "pl-1",
                "Live",
                "cat-sports",
                "ESPN HD International",
                "Sports Live",
            ],
        );
        assert!(insert_res.is_ok());

        // Read-only WAL connection can query FTS5 while writer connection stays open.
        let Ok(reader) = open_reader_connection(&path) else {
            panic!("reader open should succeed");
        };
        let hit: Result<String, _> = reader.query_row(
            "SELECT item_id FROM catalog_fts WHERE catalog_fts MATCH 'esp*' LIMIT 1;",
            [],
            |r| r.get(0),
        );
        assert_eq!(hit.ok().as_deref(), Some("chan-1"));

        // Reader connection refuses writes.
        let write_attempt = reader.execute(
            "INSERT INTO app_settings (key, value) VALUES ('k', 'v');",
            [],
        );
        assert!(write_attempt.is_err());
    }

    #[test]
    fn rejects_newer_unsupported_schema_version() {
        let Ok(writer) = open_writer_connection(":memory:") else {
            panic!("in-memory writer open should succeed");
        };
        assert!(writer.execute_batch("PRAGMA user_version = 99;").is_ok());
        assert!(matches!(
            run_migrations(&writer),
            Err(TiviError::Storage { .. })
        ));
    }
}
