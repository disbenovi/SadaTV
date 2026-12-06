use rand::{RngCore, rngs::OsRng};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

use crate::models::{
    AppSettings, BackupSummary, DownloadSyncRule, PlaylistKind, StoredCredentials, StreamKind,
};
use crate::storage::groups_repo::{get_app_settings, update_app_settings};
use crate::storage::schema::map_sqlite_err;
use crate::vault::{
    AES_GCM_NONCE_LEN, AES_GCM_TAG_LEN, PIN_PBKDF2_ITERATIONS, PIN_SALT_LEN, Vault,
    decrypt_with_key, encrypt_with_key, pbkdf2_hmac_sha256,
};
use crate::{TiviError, sanitize_error_text};

const BACKUP_MAGIC: &[u8; 8] = b"TIVIBKP1";
const BACKUP_VERSION: u32 = 1;

#[derive(Serialize, Deserialize, Zeroize, ZeroizeOnDrop)]
struct BackupPlaylist {
    id: String,
    name: String,
    kind_str: String,
    server_host: String,
    creds: StoredCredentials,
    has_custom_epg: bool,
    user_agent: Option<String>,
    epg_offset_minutes: i32,
    allow_cleartext_http: bool,
    enabled: bool,
    created_at: i64,
}

#[derive(Serialize, Deserialize)]
struct BackupCustomGroup {
    id: String,
    name: String,
    sort_order: i32,
    is_hidden: bool,
    is_locked: bool,
}

#[derive(Serialize, Deserialize)]
struct BackupCustomGroupChannel {
    group_id: String,
    channel_id: String,
    sort_order: i32,
}

#[derive(Serialize, Deserialize)]
struct BackupVirtualChannel {
    id: String,
    name: String,
    logo_url: Option<String>,
    epoch_start_ts: i64,
    total_duration_secs: i64,
}

#[derive(Serialize, Deserialize)]
struct BackupVirtualChannelEntry {
    id: String,
    virtual_channel_id: String,
    stream_id: String,
    kind_str: String,
    title: String,
    duration_secs: i64,
    sort_order: i32,
}

#[derive(Serialize, Deserialize)]
struct BackupFavorite {
    playlist_id: String,
    stream_id: String,
    kind_str: String,
    added_at: i64,
}

#[derive(Serialize, Deserialize)]
struct BackupWatchHistory {
    stream_id: String,
    kind_str: String,
    playlist_id: String,
    position_ms: i64,
    duration_ms: i64,
    is_watched: bool,
    last_watched_at: i64,
}

#[derive(Serialize, Deserialize)]
struct BackupSnapshot {
    version: u32,
    exported_at: i64,
    playlists: Vec<BackupPlaylist>,
    custom_groups: Vec<BackupCustomGroup>,
    custom_group_channels: Vec<BackupCustomGroupChannel>,
    virtual_channels: Vec<BackupVirtualChannel>,
    virtual_channel_entries: Vec<BackupVirtualChannelEntry>,
    favorites: Vec<BackupFavorite>,
    watch_history: Vec<BackupWatchHistory>,
    download_sync_rules: Vec<DownloadSyncRule>,
    app_settings: AppSettings,
}

pub fn export_backup(
    conn: &Connection,
    vault: &Vault,
    passphrase: &str,
    now_ts: i64,
) -> Result<Vec<u8>, TiviError> {
    if passphrase.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Backup passphrase cannot be empty".to_string(),
        });
    }

    let playlists = load_backup_playlists(conn, vault)?;
    let custom_groups = load_backup_custom_groups(conn)?;
    let custom_group_channels = load_backup_group_channels(conn)?;
    let virtual_channels = load_backup_virtual_channels(conn)?;
    let virtual_channel_entries = load_backup_virtual_entries(conn)?;
    let favorites = load_backup_favorites(conn)?;
    let watch_history = load_backup_watch_history(conn)?;
    let download_sync_rules = crate::storage::planner::list_download_sync_rules(conn)?;
    let app_settings = get_app_settings(conn)?;

    let snapshot = BackupSnapshot {
        version: BACKUP_VERSION,
        exported_at: now_ts,
        playlists,
        custom_groups,
        custom_group_channels,
        virtual_channels,
        virtual_channel_entries,
        favorites,
        watch_history,
        download_sync_rules,
        app_settings,
    };

    let json_bytes =
        Zeroizing::new(
            serde_json::to_vec(&snapshot).map_err(|err| TiviError::Storage {
                reason: sanitize_error_text(&err.to_string()),
            })?,
        );

    let pass_bytes = Zeroizing::new(passphrase.as_bytes().to_vec());
    let mut salt = [0u8; PIN_SALT_LEN];
    OsRng.fill_bytes(&mut salt);
    let key = pbkdf2_hmac_sha256(&pass_bytes, &salt, PIN_PBKDF2_ITERATIONS);
    let encrypted = encrypt_with_key(&key, &json_bytes)?;

    let mut out = Vec::with_capacity(BACKUP_MAGIC.len() + PIN_SALT_LEN + encrypted.len());
    out.extend_from_slice(BACKUP_MAGIC);
    out.extend_from_slice(&salt);
    out.extend_from_slice(&encrypted);
    Ok(out)
}

pub fn import_backup(
    conn: &mut Connection,
    vault: &Vault,
    passphrase: &str,
    payload: &[u8],
) -> Result<BackupSummary, TiviError> {
    if passphrase.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Backup passphrase cannot be empty".to_string(),
        });
    }
    let min_len = BACKUP_MAGIC.len() + PIN_SALT_LEN + AES_GCM_NONCE_LEN + AES_GCM_TAG_LEN;
    if payload.len() < min_len || &payload[..BACKUP_MAGIC.len()] != BACKUP_MAGIC {
        return Err(TiviError::Crypto);
    }

    let salt = &payload[BACKUP_MAGIC.len()..BACKUP_MAGIC.len() + PIN_SALT_LEN];
    let encrypted = &payload[BACKUP_MAGIC.len() + PIN_SALT_LEN..];

    let pass_bytes = Zeroizing::new(passphrase.as_bytes().to_vec());
    let key = pbkdf2_hmac_sha256(&pass_bytes, salt, PIN_PBKDF2_ITERATIONS);
    let decrypted = decrypt_with_key(&key, encrypted)?;

    let snapshot: BackupSnapshot =
        serde_json::from_slice(&decrypted).map_err(|_| TiviError::Crypto)?;

    let tx = conn.transaction().map_err(map_sqlite_err)?;

    for pl in &snapshot.playlists {
        let kind_norm = PlaylistKind::from_db_str(&pl.kind_str)
            .unwrap_or(PlaylistKind::M3u)
            .as_db_str();
        let creds_json =
            Zeroizing::new(
                serde_json::to_string(&pl.creds).map_err(|err| TiviError::Storage {
                    reason: sanitize_error_text(&err.to_string()),
                })?,
            );
        let creds_enc = vault.encrypt_str(&creds_json)?;
        tx.execute(
            "INSERT INTO playlists
             (id, name, kind, server_host, credentials_enc, has_custom_epg, user_agent,
              epg_offset_minutes, allow_cleartext_http, enabled, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               kind = excluded.kind,
               server_host = excluded.server_host,
               credentials_enc = excluded.credentials_enc,
               has_custom_epg = excluded.has_custom_epg,
               user_agent = excluded.user_agent,
               epg_offset_minutes = excluded.epg_offset_minutes,
               allow_cleartext_http = excluded.allow_cleartext_http,
               enabled = excluded.enabled;",
            params![
                pl.id,
                pl.name,
                kind_norm,
                pl.server_host,
                creds_enc,
                i64::from(pl.has_custom_epg),
                pl.user_agent,
                pl.epg_offset_minutes,
                i64::from(pl.allow_cleartext_http),
                i64::from(pl.enabled),
                pl.created_at,
            ],
        )
        .map_err(map_sqlite_err)?;
    }

    for cg in &snapshot.custom_groups {
        tx.execute(
            "INSERT INTO custom_groups (id, name, sort_order, is_hidden, is_locked)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               sort_order = excluded.sort_order,
               is_hidden = excluded.is_hidden,
               is_locked = excluded.is_locked;",
            params![
                cg.id,
                cg.name,
                cg.sort_order,
                i64::from(cg.is_hidden),
                i64::from(cg.is_locked),
            ],
        )
        .map_err(map_sqlite_err)?;
    }

    for cgc in &snapshot.custom_group_channels {
        tx.execute(
            "INSERT OR IGNORE INTO custom_group_channels (group_id, channel_id, sort_order)
             SELECT ?1, id, ?3 FROM live_channels WHERE id = ?2;",
            params![cgc.group_id, cgc.channel_id, cgc.sort_order],
        )
        .map_err(map_sqlite_err)?;
    }

    for vc in &snapshot.virtual_channels {
        tx.execute(
            "INSERT INTO virtual_channels (id, name, logo_url, epoch_start_ts, total_duration_secs)
             VALUES (?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(id) DO UPDATE SET
               name = excluded.name,
               logo_url = excluded.logo_url,
               epoch_start_ts = excluded.epoch_start_ts,
               total_duration_secs = excluded.total_duration_secs;",
            params![
                vc.id,
                vc.name,
                vc.logo_url,
                vc.epoch_start_ts,
                vc.total_duration_secs,
            ],
        )
        .map_err(map_sqlite_err)?;
    }

    for entry in &snapshot.virtual_channel_entries {
        let kind_norm = StreamKind::from_db_str(&entry.kind_str)
            .unwrap_or(StreamKind::Movie)
            .as_db_str();
        tx.execute(
            "INSERT INTO virtual_channel_entries
             (id, virtual_channel_id, stream_id, kind, title, duration_secs, sort_order)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(id) DO UPDATE SET
               stream_id = excluded.stream_id,
               kind = excluded.kind,
               title = excluded.title,
               duration_secs = excluded.duration_secs,
               sort_order = excluded.sort_order;",
            params![
                entry.id,
                entry.virtual_channel_id,
                entry.stream_id,
                kind_norm,
                entry.title,
                entry.duration_secs,
                entry.sort_order,
            ],
        )
        .map_err(map_sqlite_err)?;
    }

    for fav in &snapshot.favorites {
        let kind_norm = StreamKind::from_db_str(&fav.kind_str)
            .unwrap_or(StreamKind::Live)
            .as_db_str();
        tx.execute(
            "INSERT INTO favorites (playlist_id, stream_id, kind, added_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(stream_id, kind) DO UPDATE SET
               playlist_id = excluded.playlist_id,
               added_at = excluded.added_at;",
            params![fav.playlist_id, fav.stream_id, kind_norm, fav.added_at],
        )
        .map_err(map_sqlite_err)?;
    }

    for wh in &snapshot.watch_history {
        let kind_norm = StreamKind::from_db_str(&wh.kind_str)
            .unwrap_or(StreamKind::Movie)
            .as_db_str();
        tx.execute(
            "INSERT INTO watch_history
             (stream_id, kind, playlist_id, position_ms, duration_ms, is_watched, last_watched_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)
             ON CONFLICT(stream_id, kind) DO UPDATE SET
               playlist_id = excluded.playlist_id,
               position_ms = excluded.position_ms,
               duration_ms = excluded.duration_ms,
               is_watched = excluded.is_watched,
               last_watched_at = excluded.last_watched_at;",
            params![
                wh.stream_id,
                kind_norm,
                wh.playlist_id,
                wh.position_ms,
                wh.duration_ms,
                i64::from(wh.is_watched),
                wh.last_watched_at,
            ],
        )
        .map_err(map_sqlite_err)?;
    }

    for rule in &snapshot.download_sync_rules {
        tx.execute(
            "INSERT INTO download_sync_rules
             (series_id, playlist_id, series_title, enabled, keep_unwatched_count, delete_watched, wifi_only, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)
             ON CONFLICT(series_id) DO UPDATE SET
               playlist_id = excluded.playlist_id,
               series_title = excluded.series_title,
               enabled = excluded.enabled,
               keep_unwatched_count = excluded.keep_unwatched_count,
               delete_watched = excluded.delete_watched,
               wifi_only = excluded.wifi_only,
               updated_at = excluded.updated_at;",
            params![
                rule.series_id,
                rule.playlist_id,
                rule.series_title,
                i64::from(rule.enabled),
                i64::from(rule.keep_unwatched_count),
                i64::from(rule.delete_watched),
                i64::from(rule.wifi_only),
                rule.updated_at,
            ],
        )
        .map_err(map_sqlite_err)?;
    }

    tx.commit().map_err(map_sqlite_err)?;
    update_app_settings(conn, &snapshot.app_settings)?;

    Ok(BackupSummary {
        version: snapshot.version,
        exported_at: snapshot.exported_at,
        playlist_count: snapshot.playlists.len() as u32,
        custom_group_count: snapshot.custom_groups.len() as u32,
        virtual_channel_count: snapshot.virtual_channels.len() as u32,
        favorite_count: snapshot.favorites.len() as u32,
        history_count: snapshot.watch_history.len() as u32,
        sync_rule_count: snapshot.download_sync_rules.len() as u32,
    })
}

fn load_backup_playlists(
    conn: &Connection,
    vault: &Vault,
) -> Result<Vec<BackupPlaylist>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, name, kind, server_host, credentials_enc, has_custom_epg, user_agent,
                    epg_offset_minutes, allow_cleartext_http, enabled, created_at
             FROM playlists;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
                row.get::<_, Vec<u8>>(4)?,
                row.get::<_, i64>(5)? != 0,
                row.get::<_, Option<String>>(6)?,
                row.get::<_, i32>(7)?,
                row.get::<_, i64>(8)? != 0,
                row.get::<_, i64>(9)? != 0,
                row.get::<_, i64>(10)?,
            ))
        })
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for r in rows {
        let (
            id,
            name,
            kind_str,
            server_host,
            creds_enc,
            has_custom_epg,
            user_agent,
            epg_offset_minutes,
            allow_cleartext_http,
            enabled,
            created_at,
        ) = r.map_err(map_sqlite_err)?;
        let json = vault.decrypt_string(&creds_enc)?;
        let creds: StoredCredentials =
            serde_json::from_str(&json).map_err(|_| TiviError::Crypto)?;
        out.push(BackupPlaylist {
            id,
            name,
            kind_str,
            server_host,
            creds,
            has_custom_epg,
            user_agent,
            epg_offset_minutes,
            allow_cleartext_http,
            enabled,
            created_at,
        });
    }
    Ok(out)
}

fn load_backup_custom_groups(conn: &Connection) -> Result<Vec<BackupCustomGroup>, TiviError> {
    let mut stmt = conn
        .prepare("SELECT id, name, sort_order, is_hidden, is_locked FROM custom_groups;")
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(BackupCustomGroup {
                id: row.get(0)?,
                name: row.get(1)?,
                sort_order: row.get(2)?,
                is_hidden: row.get::<_, i64>(3)? != 0,
                is_locked: row.get::<_, i64>(4)? != 0,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn load_backup_group_channels(
    conn: &Connection,
) -> Result<Vec<BackupCustomGroupChannel>, TiviError> {
    let mut stmt = conn
        .prepare("SELECT group_id, channel_id, sort_order FROM custom_group_channels;")
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(BackupCustomGroupChannel {
                group_id: row.get(0)?,
                channel_id: row.get(1)?,
                sort_order: row.get(2)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn load_backup_virtual_channels(conn: &Connection) -> Result<Vec<BackupVirtualChannel>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, name, logo_url, epoch_start_ts, total_duration_secs FROM virtual_channels;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(BackupVirtualChannel {
                id: row.get(0)?,
                name: row.get(1)?,
                logo_url: row.get(2)?,
                epoch_start_ts: row.get(3)?,
                total_duration_secs: row.get(4)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn load_backup_virtual_entries(
    conn: &Connection,
) -> Result<Vec<BackupVirtualChannelEntry>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, virtual_channel_id, stream_id, kind, title, duration_secs, sort_order
             FROM virtual_channel_entries;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(BackupVirtualChannelEntry {
                id: row.get(0)?,
                virtual_channel_id: row.get(1)?,
                stream_id: row.get(2)?,
                kind_str: row.get(3)?,
                title: row.get(4)?,
                duration_secs: row.get(5)?,
                sort_order: row.get(6)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn load_backup_favorites(conn: &Connection) -> Result<Vec<BackupFavorite>, TiviError> {
    let mut stmt = conn
        .prepare("SELECT playlist_id, stream_id, kind, added_at FROM favorites;")
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(BackupFavorite {
                playlist_id: row.get(0)?,
                stream_id: row.get(1)?,
                kind_str: row.get(2)?,
                added_at: row.get(3)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn load_backup_watch_history(conn: &Connection) -> Result<Vec<BackupWatchHistory>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT stream_id, kind, playlist_id, position_ms, duration_ms, is_watched, last_watched_at
             FROM watch_history;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(BackupWatchHistory {
                stream_id: row.get(0)?,
                kind_str: row.get(1)?,
                playlist_id: row.get(2)?,
                position_ms: row.get(3)?,
                duration_ms: row.get(4)?,
                is_watched: row.get::<_, i64>(5)? != 0,
                last_watched_at: row.get(6)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}
