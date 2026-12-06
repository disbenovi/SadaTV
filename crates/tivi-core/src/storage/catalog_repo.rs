use std::collections::HashMap;
use std::fs::File;
use std::time::Instant;

use rusqlite::{Connection, OptionalExtension, Row, params};
use zeroize::Zeroizing;

use crate::models::{
    CatchupMode, CategoryItem, ContinueWatchingItem, EpgProgram, LiveChannel, ParsedCatalog,
    PlaylistInput, PlaylistKind, PlaylistSummary, RecentChannelItem, RefreshSummary,
    ResolvedPlaybackSource, SearchHit, SearchResults, SearchScope, StoredCredentials, StreamKind,
    VodEpisode, VodMovie, VodSeries, VodSeriesDetail, VodSortOrder,
};
use crate::parsers::m3u::{detect_xtream_get_php_url, parse_m3u_reader, parse_m3u_str};
use crate::parsers::stalker::{StalkerCredentials, fetch_stalker_catalog, resolve_stalker_link};
use crate::parsers::xtream::{
    XtreamCredentials, fetch_xtream_catalog, fetch_xtream_series_info, fetch_xtream_vod_info,
};
use crate::parsers::{
    MAX_PLAYLIST_PAYLOAD_BYTES, build_http_client, fetch_bounded_bytes, resolve_catchup_url,
};
use crate::storage::schema::map_sqlite_err;
use crate::storage::{new_uuid_hex, now_epoch_secs};
use crate::vault::{Vault, deterministic_id, extract_server_host, validate_url_transport};
use crate::{TiviEngine, TiviError, sanitize_error_text};

pub(crate) struct PlaylistContext {
    pub summary: PlaylistSummary,
    pub creds: StoredCredentials,
    pub vod_active_gen: i64,
}

pub(crate) fn discovered_epg_setting_key(playlist_id: &str) -> String {
    format!("discovered_epg_url:{playlist_id}")
}

pub fn upsert_playlist(
    conn: &mut Connection,
    vault: &Vault,
    input: PlaylistInput,
) -> Result<PlaylistSummary, TiviError> {
    let name = input.name.trim().to_string();
    if name.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Playlist name cannot be empty".to_string(),
        });
    }

    let server_url = input.server_url.trim().to_string();
    validate_url_transport(&server_url, input.allow_cleartext_http)?;
    let server_host = extract_server_host(&server_url)?;

    let custom_epg_url = input
        .custom_epg_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    if let Some(ref epg_url) = custom_epg_url {
        validate_url_transport(epg_url, input.allow_cleartext_http)?;
    }

    let mut username = input
        .username
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let mut password = input
        .password
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let stalker_mac = input
        .stalker_mac
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    if input.kind == PlaylistKind::Xtream {
        if (username.is_none() || password.is_none())
            && let Some(parsed) = detect_xtream_get_php_url(&server_url)
        {
            username = Some(parsed.username);
            password = Some(parsed.password);
        }
        if username.is_none() || password.is_none() {
            return Err(TiviError::InvalidInput {
                reason: "Xtream playlists require username and password".to_string(),
            });
        }
    } else if input.kind == PlaylistKind::Stalker && stalker_mac.is_none() {
        return Err(TiviError::InvalidInput {
            reason: "Stalker playlists require a MAC address".to_string(),
        });
    }

    let user_agent = input
        .user_agent
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let has_custom_epg = custom_epg_url.is_some();

    let creds = StoredCredentials {
        server_url,
        username,
        password,
        stalker_mac,
        custom_epg_url,
    };
    let creds_json =
        Zeroizing::new(
            serde_json::to_string(&creds).map_err(|err| TiviError::Storage {
                reason: sanitize_error_text(&err.to_string()),
            })?,
        );
    let credentials_enc = vault.encrypt_str(&creds_json)?;

    let playlist_id = input
        .id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .unwrap_or_else(new_uuid_hex);
    let now = now_epoch_secs();

    conn.execute(
        "INSERT INTO playlists
         (id, name, kind, server_host, credentials_enc, has_custom_epg, user_agent,
          epg_offset_minutes, allow_cleartext_http, enabled, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, 1, ?10)
         ON CONFLICT(id) DO UPDATE SET
           name = excluded.name,
           kind = excluded.kind,
           server_host = excluded.server_host,
           credentials_enc = excluded.credentials_enc,
           has_custom_epg = excluded.has_custom_epg,
           user_agent = excluded.user_agent,
           epg_offset_minutes = excluded.epg_offset_minutes,
           allow_cleartext_http = excluded.allow_cleartext_http;",
        params![
            playlist_id,
            name,
            input.kind.as_db_str(),
            server_host,
            credentials_enc,
            i64::from(has_custom_epg),
            user_agent,
            input.epg_offset_minutes,
            i64::from(input.allow_cleartext_http),
            now,
        ],
    )
    .map_err(map_sqlite_err)?;

    get_playlist_summary(conn, &playlist_id)?.ok_or(TiviError::NotFound)
}

#[allow(clippy::too_many_arguments)]
pub fn update_playlist_metadata(
    conn: &mut Connection,
    vault: &Vault,
    playlist_id: &str,
    name: &str,
    custom_epg_url: Option<String>,
    user_agent: Option<String>,
    epg_offset_minutes: i32,
    allow_cleartext_http: bool,
    enabled: bool,
) -> Result<PlaylistSummary, TiviError> {
    let trimmed_name = name.trim();
    if trimmed_name.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Playlist name cannot be empty".to_string(),
        });
    }

    let clean_epg = custom_epg_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    if let Some(ref epg_url) = clean_epg {
        validate_url_transport(epg_url, allow_cleartext_http)?;
    }

    let existing_enc: Vec<u8> = conn
        .query_row(
            "SELECT credentials_enc FROM playlists WHERE id = ?1;",
            [playlist_id],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    let existing_json = vault.decrypt_string(&existing_enc)?;
    let mut creds: StoredCredentials =
        serde_json::from_str(&existing_json).map_err(|_| TiviError::Crypto)?;
    creds.custom_epg_url = clean_epg.clone();

    let updated_json =
        Zeroizing::new(
            serde_json::to_string(&creds).map_err(|err| TiviError::Storage {
                reason: sanitize_error_text(&err.to_string()),
            })?,
        );
    let updated_enc = vault.encrypt_str(&updated_json)?;
    let clean_ua = user_agent
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    conn.execute(
        "UPDATE playlists
         SET name = ?1,
             credentials_enc = ?2,
             has_custom_epg = ?3,
             user_agent = ?4,
             epg_offset_minutes = ?5,
             allow_cleartext_http = ?6,
             enabled = ?7
         WHERE id = ?8;",
        params![
            trimmed_name,
            updated_enc,
            i64::from(clean_epg.is_some()),
            clean_ua,
            epg_offset_minutes,
            i64::from(allow_cleartext_http),
            i64::from(enabled),
            playlist_id,
        ],
    )
    .map_err(map_sqlite_err)?;

    get_playlist_summary(conn, playlist_id)?.ok_or(TiviError::NotFound)
}

pub fn list_playlists(conn: &Connection) -> Result<Vec<PlaylistSummary>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT p.id, p.name, p.kind, p.server_host, p.has_custom_epg, p.user_agent,
                    p.epg_offset_minutes, p.allow_cleartext_http,
                    (SELECT COUNT(*) FROM live_channels lc WHERE lc.playlist_id = p.id AND lc.active_gen = p.live_active_gen),
                    (SELECT COUNT(*) FROM vod_movies vm WHERE vm.playlist_id = p.id AND vm.active_gen = p.vod_active_gen),
                    (SELECT COUNT(*) FROM vod_series vs WHERE vs.playlist_id = p.id AND vs.active_gen = p.vod_active_gen),
                    p.last_refreshed_at, p.last_epg_refreshed_at, p.enabled
             FROM playlists p
             ORDER BY p.created_at ASC, p.name ASC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], row_to_playlist_summary)
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn get_playlist_summary(
    conn: &Connection,
    playlist_id: &str,
) -> Result<Option<PlaylistSummary>, TiviError> {
    conn.query_row(
        "SELECT p.id, p.name, p.kind, p.server_host, p.has_custom_epg, p.user_agent,
                p.epg_offset_minutes, p.allow_cleartext_http,
                (SELECT COUNT(*) FROM live_channels lc WHERE lc.playlist_id = p.id AND lc.active_gen = p.live_active_gen),
                (SELECT COUNT(*) FROM vod_movies vm WHERE vm.playlist_id = p.id AND vm.active_gen = p.vod_active_gen),
                (SELECT COUNT(*) FROM vod_series vs WHERE vs.playlist_id = p.id AND vs.active_gen = p.vod_active_gen),
                p.last_refreshed_at, p.last_epg_refreshed_at, p.enabled
         FROM playlists p
         WHERE p.id = ?1;",
        [playlist_id],
        row_to_playlist_summary,
    )
    .optional()
    .map_err(map_sqlite_err)
}

pub fn delete_playlist(conn: &mut Connection, playlist_id: &str) -> Result<Vec<String>, TiviError> {
    let exists: bool = conn
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM playlists WHERE id = ?1);",
            [playlist_id],
            |r| r.get(0),
        )
        .map_err(map_sqlite_err)?;
    if !exists {
        return Err(TiviError::NotFound);
    }

    let tx = conn.transaction().map_err(map_sqlite_err)?;
    let mut uris = Vec::new();
    {
        let mut dl_stmt = tx
            .prepare(
                "SELECT local_uri FROM download_tasks WHERE playlist_id = ?1 AND local_uri IS NOT NULL;",
            )
            .map_err(map_sqlite_err)?;
        let dl_rows = dl_stmt
            .query_map([playlist_id], |r| r.get::<_, String>(0))
            .map_err(map_sqlite_err)?;
        for u in dl_rows {
            let val = u.map_err(map_sqlite_err)?;
            if !val.trim().is_empty() {
                uris.push(val);
            }
        }
    }
    {
        let mut dvr_stmt = tx
            .prepare(
                "SELECT local_uri FROM dvr_jobs WHERE playlist_id = ?1 AND local_uri IS NOT NULL;",
            )
            .map_err(map_sqlite_err)?;
        let dvr_rows = dvr_stmt
            .query_map([playlist_id], |r| r.get::<_, String>(0))
            .map_err(map_sqlite_err)?;
        for u in dvr_rows {
            let val = u.map_err(map_sqlite_err)?;
            if !val.trim().is_empty() {
                uris.push(val);
            }
        }
    }

    tx.execute(
        "DELETE FROM download_tasks WHERE playlist_id = ?1;",
        [playlist_id],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM download_sync_rules WHERE playlist_id = ?1;",
        [playlist_id],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM dvr_jobs WHERE playlist_id = ?1;",
        [playlist_id],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM catalog_fts WHERE playlist_id = ?1;",
        [playlist_id],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM app_settings WHERE key = ?1;",
        [discovered_epg_setting_key(playlist_id)],
    )
    .map_err(map_sqlite_err)?;
    tx.execute("DELETE FROM playlists WHERE id = ?1;", [playlist_id])
        .map_err(map_sqlite_err)?;

    tx.commit().map_err(map_sqlite_err)?;
    Ok(uris)
}

pub fn set_playlist_enabled(
    conn: &mut Connection,
    playlist_id: &str,
    enabled: bool,
) -> Result<(), TiviError> {
    let changed = conn
        .execute(
            "UPDATE playlists SET enabled = ?1 WHERE id = ?2;",
            params![i64::from(enabled), playlist_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub(crate) fn load_playlist_context(
    conn: &Connection,
    vault: &Vault,
    playlist_id: &str,
) -> Result<PlaylistContext, TiviError> {
    let (summary, creds_enc, vod_active_gen): (PlaylistSummary, Vec<u8>, i64) = conn
        .query_row(
            "SELECT p.id, p.name, p.kind, p.server_host, p.has_custom_epg, p.user_agent,
                    p.epg_offset_minutes, p.allow_cleartext_http,
                    (SELECT COUNT(*) FROM live_channels lc WHERE lc.playlist_id = p.id AND lc.active_gen = p.live_active_gen),
                    (SELECT COUNT(*) FROM vod_movies vm WHERE vm.playlist_id = p.id AND vm.active_gen = p.vod_active_gen),
                    (SELECT COUNT(*) FROM vod_series vs WHERE vs.playlist_id = p.id AND vs.active_gen = p.vod_active_gen),
                    p.last_refreshed_at, p.last_epg_refreshed_at, p.enabled,
                    p.credentials_enc, p.vod_active_gen
             FROM playlists p
             WHERE p.id = ?1;",
            [playlist_id],
            |row| {
                let sum = row_to_playlist_summary(row)?;
                Ok((sum, row.get(14)?, row.get(15)?))
            },
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    let json = vault.decrypt_string(&creds_enc)?;
    let creds: StoredCredentials = serde_json::from_str(&json).map_err(|_| TiviError::Crypto)?;

    Ok(PlaylistContext {
        summary,
        creds,
        vod_active_gen,
    })
}

pub fn refresh_playlist(
    engine: &TiviEngine,
    playlist_id: &str,
) -> Result<RefreshSummary, TiviError> {
    let started = Instant::now();
    let ctx =
        engine.with_reader(|conn| load_playlist_context(conn, engine.vault(), playlist_id))?;

    validate_url_transport(&ctx.creds.server_url, ctx.summary.allow_cleartext_http)?;

    let catalog = engine.runtime().block_on(async {
        match ctx.summary.kind {
            PlaylistKind::M3u => {
                let client = build_http_client(
                    ctx.summary.user_agent.as_deref(),
                    ctx.summary.allow_cleartext_http,
                )?;
                let bytes = fetch_bounded_bytes(
                    &client,
                    &ctx.creds.server_url,
                    ctx.summary.allow_cleartext_http,
                    MAX_PLAYLIST_PAYLOAD_BYTES,
                )
                .await?;
                parse_m3u_reader(playlist_id, bytes.as_slice())
            }
            PlaylistKind::Xtream => {
                let creds = XtreamCredentials {
                    server_url: &ctx.creds.server_url,
                    username: ctx.creds.username.as_deref().unwrap_or_default(),
                    password: ctx.creds.password.as_deref().unwrap_or_default(),
                    user_agent: ctx.summary.user_agent.as_deref(),
                    allow_cleartext_http: ctx.summary.allow_cleartext_http,
                };
                fetch_xtream_catalog(playlist_id, &creds).await
            }
            PlaylistKind::Stalker => {
                let creds = StalkerCredentials {
                    portal_url: &ctx.creds.server_url,
                    mac: ctx.creds.stalker_mac.as_deref().unwrap_or_default(),
                    user_agent: ctx.summary.user_agent.as_deref(),
                    allow_cleartext_http: ctx.summary.allow_cleartext_http,
                };
                fetch_stalker_catalog(playlist_id, &creds).await
            }
        }
    })?;

    let now = now_epoch_secs();
    let mut summary = engine.with_writer(|conn| {
        apply_catalog_snapshot(conn, engine.vault(), playlist_id, &catalog, now)
    })?;
    summary.duration_ms = started.elapsed().as_millis() as u64;
    Ok(summary)
}

pub fn import_m3u_text(
    engine: &TiviEngine,
    playlist_id: &str,
    m3u_content: &str,
) -> Result<RefreshSummary, TiviError> {
    let started = Instant::now();
    let exists: bool = engine.with_reader(|conn| {
        conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM playlists WHERE id = ?1);",
            [playlist_id],
            |r| r.get(0),
        )
        .map_err(map_sqlite_err)
    })?;
    if !exists {
        return Err(TiviError::NotFound);
    }

    let catalog = parse_m3u_str(playlist_id, m3u_content)?;
    let now = now_epoch_secs();
    let mut summary = engine.with_writer(|conn| {
        apply_catalog_snapshot(conn, engine.vault(), playlist_id, &catalog, now)
    })?;
    summary.duration_ms = started.elapsed().as_millis() as u64;
    Ok(summary)
}

pub fn import_m3u_file(
    engine: &TiviEngine,
    playlist_id: &str,
    file_path: &str,
) -> Result<RefreshSummary, TiviError> {
    let started = Instant::now();
    let exists: bool = engine.with_reader(|conn| {
        conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM playlists WHERE id = ?1);",
            [playlist_id],
            |r| r.get(0),
        )
        .map_err(map_sqlite_err)
    })?;
    if !exists {
        return Err(TiviError::NotFound);
    }

    let file = File::open(file_path).map_err(|err| TiviError::Storage {
        reason: sanitize_error_text(&err.to_string()),
    })?;
    let catalog = parse_m3u_reader(playlist_id, file)?;
    let now = now_epoch_secs();
    let mut summary = engine.with_writer(|conn| {
        apply_catalog_snapshot(conn, engine.vault(), playlist_id, &catalog, now)
    })?;
    summary.duration_ms = started.elapsed().as_millis() as u64;
    Ok(summary)
}

pub fn apply_catalog_snapshot(
    conn: &mut Connection,
    vault: &Vault,
    playlist_id: &str,
    catalog: &ParsedCatalog,
    now_ts: i64,
) -> Result<RefreshSummary, TiviError> {
    let (cur_live_gen, cur_vod_gen): (i64, i64) = conn
        .query_row(
            "SELECT live_active_gen, vod_active_gen FROM playlists WHERE id = ?1;",
            [playlist_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    let next_live_gen = cur_live_gen + 1;
    let next_vod_gen = cur_vod_gen + 1;

    let tx = conn.transaction().map_err(map_sqlite_err)?;

    {
        let mut cat_stmt = tx
            .prepare(
                "INSERT INTO categories
                 (id, playlist_id, kind, provider_category_id, name, sort_order, is_hidden, is_locked, active_gen)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0, 0, ?7)
                 ON CONFLICT(id) DO UPDATE SET
                   name = excluded.name,
                   sort_order = excluded.sort_order,
                   active_gen = excluded.active_gen;",
            )
            .map_err(map_sqlite_err)?;
        for cat in &catalog.categories {
            let active_gen = if cat.kind == StreamKind::Live {
                next_live_gen
            } else {
                next_vod_gen
            };
            cat_stmt
                .execute(params![
                    cat.id,
                    playlist_id,
                    cat.kind.as_db_str(),
                    cat.provider_category_id,
                    cat.name,
                    cat.sort_order,
                    active_gen,
                ])
                .map_err(map_sqlite_err)?;
        }
    }

    {
        let mut live_stmt = tx
            .prepare(
                "INSERT INTO live_channels
                 (id, playlist_id, provider_stream_id, category_id, category_name, name, stream_number,
                  logo_url, epg_channel_id, stream_url_enc, catchup_mode, catchup_source_enc, catchup_days,
                  sort_order, is_hidden, active_gen)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, 0, ?15)
                 ON CONFLICT(id) DO UPDATE SET
                   provider_stream_id = excluded.provider_stream_id,
                   category_id = excluded.category_id,
                   category_name = excluded.category_name,
                   name = excluded.name,
                   stream_number = excluded.stream_number,
                   logo_url = excluded.logo_url,
                   epg_channel_id = excluded.epg_channel_id,
                   stream_url_enc = excluded.stream_url_enc,
                   catchup_mode = excluded.catchup_mode,
                   catchup_source_enc = excluded.catchup_source_enc,
                   catchup_days = excluded.catchup_days,
                   active_gen = excluded.active_gen;",
            )
            .map_err(map_sqlite_err)?;
        for ch in &catalog.live_channels {
            let stream_enc = vault.encrypt_str(&ch.stream_url)?;
            let catchup_src_enc = match ch.catchup_source.as_deref() {
                Some(src) if !src.trim().is_empty() => Some(vault.encrypt_str(src)?),
                _ => None,
            };
            live_stmt
                .execute(params![
                    ch.id,
                    playlist_id,
                    ch.provider_stream_id,
                    ch.category_id,
                    ch.category_name,
                    ch.name,
                    ch.stream_number,
                    ch.logo_url,
                    ch.epg_channel_id,
                    stream_enc,
                    ch.catchup_mode.as_db_str(),
                    catchup_src_enc,
                    ch.catchup_days,
                    ch.sort_order,
                    next_live_gen,
                ])
                .map_err(map_sqlite_err)?;
        }
    }

    {
        let mut movie_stmt = tx
            .prepare(
                "INSERT INTO vod_movies
                 (id, playlist_id, provider_stream_id, category_id, category_name, title, poster_url,
                  backdrop_url, plot, cast_names, genre, year, rating, duration_secs, container_extension,
                  stream_url_enc, added_at, active_gen)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18)
                 ON CONFLICT(id) DO UPDATE SET
                   category_id = excluded.category_id,
                   category_name = excluded.category_name,
                   title = excluded.title,
                   poster_url = COALESCE(excluded.poster_url, vod_movies.poster_url),
                   backdrop_url = COALESCE(excluded.backdrop_url, vod_movies.backdrop_url),
                   plot = COALESCE(excluded.plot, vod_movies.plot),
                   cast_names = COALESCE(excluded.cast_names, vod_movies.cast_names),
                   genre = COALESCE(excluded.genre, vod_movies.genre),
                   year = COALESCE(excluded.year, vod_movies.year),
                   rating = COALESCE(excluded.rating, vod_movies.rating),
                   duration_secs = COALESCE(excluded.duration_secs, vod_movies.duration_secs),
                   container_extension = COALESCE(excluded.container_extension, vod_movies.container_extension),
                   stream_url_enc = excluded.stream_url_enc,
                   added_at = COALESCE(excluded.added_at, vod_movies.added_at),
                   active_gen = excluded.active_gen;",
            )
            .map_err(map_sqlite_err)?;
        for movie in &catalog.vod_movies {
            let stream_enc = vault.encrypt_str(&movie.stream_url)?;
            movie_stmt
                .execute(params![
                    movie.id,
                    playlist_id,
                    movie.provider_stream_id,
                    movie.category_id,
                    movie.category_name,
                    movie.title,
                    movie.poster_url,
                    movie.backdrop_url,
                    movie.plot,
                    movie.cast,
                    movie.genre,
                    movie.year,
                    movie.rating,
                    movie.duration_secs,
                    movie.container_extension,
                    stream_enc,
                    movie.added_at,
                    next_vod_gen,
                ])
                .map_err(map_sqlite_err)?;
        }
    }

    {
        let mut series_stmt = tx
            .prepare(
                "INSERT INTO vod_series
                 (id, playlist_id, provider_series_id, category_id, category_name, title, poster_url,
                  backdrop_url, plot, cast_names, genre, year, rating, added_at, active_gen)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15)
                 ON CONFLICT(id) DO UPDATE SET
                   category_id = excluded.category_id,
                   category_name = excluded.category_name,
                   title = excluded.title,
                   poster_url = COALESCE(excluded.poster_url, vod_series.poster_url),
                   backdrop_url = COALESCE(excluded.backdrop_url, vod_series.backdrop_url),
                   plot = COALESCE(excluded.plot, vod_series.plot),
                   cast_names = COALESCE(excluded.cast_names, vod_series.cast_names),
                   genre = COALESCE(excluded.genre, vod_series.genre),
                   year = COALESCE(excluded.year, vod_series.year),
                   rating = COALESCE(excluded.rating, vod_series.rating),
                   added_at = COALESCE(excluded.added_at, vod_series.added_at),
                   active_gen = excluded.active_gen;",
            )
            .map_err(map_sqlite_err)?;
        for series in &catalog.vod_series {
            series_stmt
                .execute(params![
                    series.id,
                    playlist_id,
                    series.provider_series_id,
                    series.category_id,
                    series.category_name,
                    series.title,
                    series.poster_url,
                    series.backdrop_url,
                    series.plot,
                    series.cast,
                    series.genre,
                    series.year,
                    series.rating,
                    series.added_at,
                    next_vod_gen,
                ])
                .map_err(map_sqlite_err)?;
        }
    }

    tx.execute(
        "UPDATE playlists
         SET live_active_gen = ?1, vod_active_gen = ?2, last_refreshed_at = ?3
         WHERE id = ?4;",
        params![next_live_gen, next_vod_gen, now_ts, playlist_id],
    )
    .map_err(map_sqlite_err)?;

    tx.execute(
        "DELETE FROM live_channels WHERE playlist_id = ?1 AND active_gen != ?2;",
        params![playlist_id, next_live_gen],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM vod_movies WHERE playlist_id = ?1 AND active_gen != ?2;",
        params![playlist_id, next_vod_gen],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM vod_series WHERE playlist_id = ?1 AND active_gen != ?2;",
        params![playlist_id, next_vod_gen],
    )
    .map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM categories
         WHERE playlist_id = ?1
           AND ((kind = 'LIVE' AND active_gen != ?2)
                OR (kind != 'LIVE' AND active_gen != ?3));",
        params![playlist_id, next_live_gen, next_vod_gen],
    )
    .map_err(map_sqlite_err)?;

    if let Some(ref epg_url) = catalog.discovered_epg_url {
        tx.execute(
            "INSERT INTO app_settings (key, value) VALUES (?1, ?2)
             ON CONFLICT(key) DO UPDATE SET value = excluded.value;",
            params![discovered_epg_setting_key(playlist_id), epg_url],
        )
        .map_err(map_sqlite_err)?;
    }

    // Sync FTS5 catalog rows for LIVE, MOVIE, SERIES.
    tx.execute(
        "DELETE FROM catalog_fts WHERE playlist_id = ?1 AND kind IN ('LIVE', 'MOVIE', 'SERIES');",
        [playlist_id],
    )
    .map_err(map_sqlite_err)?;
    {
        let mut fts_stmt = tx
            .prepare(
                "INSERT INTO catalog_fts (item_id, playlist_id, kind, category_id, title, subtitle)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6);",
            )
            .map_err(map_sqlite_err)?;
        for ch in &catalog.live_channels {
            fts_stmt
                .execute(params![
                    ch.id,
                    playlist_id,
                    "LIVE",
                    ch.category_id.as_deref().unwrap_or(""),
                    ch.name,
                    ch.category_name,
                ])
                .map_err(map_sqlite_err)?;
        }
        for m in &catalog.vod_movies {
            fts_stmt
                .execute(params![
                    m.id,
                    playlist_id,
                    "MOVIE",
                    m.category_id.as_deref().unwrap_or(""),
                    m.title,
                    m.category_name,
                ])
                .map_err(map_sqlite_err)?;
        }
        for s in &catalog.vod_series {
            fts_stmt
                .execute(params![
                    s.id,
                    playlist_id,
                    "SERIES",
                    s.category_id.as_deref().unwrap_or(""),
                    s.title,
                    s.category_name,
                ])
                .map_err(map_sqlite_err)?;
        }
    }

    tx.commit().map_err(map_sqlite_err)?;

    Ok(RefreshSummary {
        playlist_id: playlist_id.to_string(),
        live_count: catalog.live_channels.len() as u32,
        movie_count: catalog.vod_movies.len() as u32,
        series_count: catalog.vod_series.len() as u32,
        epg_program_count: 0,
        duration_ms: 0,
    })
}

pub fn list_categories(
    conn: &Connection,
    playlist_id: Option<&str>,
    kind: StreamKind,
    include_hidden: bool,
) -> Result<Vec<CategoryItem>, TiviError> {
    let kind_str = kind.as_db_str();
    let count_expr = match kind {
        StreamKind::Movie => {
            "(SELECT COUNT(*) FROM vod_movies vm WHERE vm.category_id = c.id AND vm.active_gen = p.vod_active_gen)"
        }
        StreamKind::Series => {
            "(SELECT COUNT(*) FROM vod_series vs WHERE vs.category_id = c.id AND vs.active_gen = p.vod_active_gen)"
        }
        _ => {
            if include_hidden {
                "(SELECT COUNT(*) FROM live_channels lc WHERE lc.category_id = c.id AND lc.active_gen = p.live_active_gen)"
            } else {
                "(SELECT COUNT(*) FROM live_channels lc WHERE lc.category_id = c.id AND lc.active_gen = p.live_active_gen AND lc.is_hidden = 0)"
            }
        }
    };
    let gen_filter = if kind == StreamKind::Live {
        "c.active_gen = p.live_active_gen"
    } else {
        "c.active_gen = p.vod_active_gen"
    };
    let hidden_filter = if include_hidden {
        ""
    } else {
        " AND c.is_hidden = 0 AND c.is_locked = 0"
    };
    let pl_filter = if playlist_id.is_some() {
        " AND c.playlist_id = ?2"
    } else {
        ""
    };

    let sql = format!(
        "SELECT c.id, c.playlist_id, c.kind, c.name, {count_expr} AS item_count, c.sort_order, c.is_hidden, c.is_locked
         FROM categories c
         JOIN playlists p ON p.id = c.playlist_id
         WHERE p.enabled = 1 AND c.kind = ?1 AND {gen_filter}{hidden_filter}{pl_filter}
         ORDER BY c.sort_order ASC, c.name ASC;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let map_row = |row: &Row<'_>| -> rusqlite::Result<CategoryItem> {
        let k_str: String = row.get(2)?;
        Ok(CategoryItem {
            id: row.get(0)?,
            playlist_id: row.get(1)?,
            kind: StreamKind::from_db_str(&k_str).unwrap_or(kind),
            name: row.get(3)?,
            item_count: row.get::<_, i64>(4)?.max(0) as u32,
            sort_order: row.get(5)?,
            is_hidden: row.get::<_, i64>(6)? != 0,
            is_locked: row.get::<_, i64>(7)? != 0,
        })
    };

    let mut out = Vec::new();
    if let Some(pid) = playlist_id {
        let rows = stmt
            .query_map(params![kind_str, pid], map_row)
            .map_err(map_sqlite_err)?;
        for r in rows {
            out.push(r.map_err(map_sqlite_err)?);
        }
    } else {
        let rows = stmt
            .query_map(params![kind_str], map_row)
            .map_err(map_sqlite_err)?;
        for r in rows {
            out.push(r.map_err(map_sqlite_err)?);
        }
    }
    Ok(out)
}

#[allow(clippy::too_many_arguments)]
pub fn query_live_channels(
    conn: &Connection,
    playlist_id: Option<&str>,
    category_id: Option<&str>,
    custom_group_id: Option<&str>,
    include_hidden: bool,
    query: Option<&str>,
    limit: u32,
    offset: u32,
) -> Result<Vec<LiveChannel>, TiviError> {
    let mut sql = String::from(
        "SELECT lc.id, lc.playlist_id, lc.provider_stream_id, lc.category_id, lc.category_name,
                lc.name, lc.stream_number, lc.logo_url, lc.epg_channel_id, lc.catchup_mode,
                lc.catchup_days, CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                lc.is_hidden, lc.sort_order
         FROM live_channels lc
         JOIN playlists p ON p.id = lc.playlist_id
         LEFT JOIN categories cat ON cat.id = lc.category_id
         LEFT JOIN favorites f ON f.stream_id = lc.id AND f.kind = 'LIVE'",
    );

    let mut bind_values: Vec<rusqlite::types::Value> = Vec::new();
    if let Some(cg_id) = custom_group_id {
        sql.push_str(
            " JOIN custom_group_channels cgc ON cgc.channel_id = lc.id
              JOIN custom_groups cg ON cg.id = cgc.group_id",
        );
        bind_values.push(rusqlite::types::Value::Text(cg_id.to_string()));
    }

    sql.push_str(" WHERE p.enabled = 1 AND lc.active_gen = p.live_active_gen");

    if custom_group_id.is_some() {
        sql.push_str(" AND cgc.group_id = ?1");
        if !include_hidden {
            sql.push_str(" AND cg.is_hidden = 0 AND cg.is_locked = 0");
        }
    }

    if !include_hidden {
        sql.push_str(
            " AND lc.is_hidden = 0 AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0",
        );
    }

    if let Some(pid) = playlist_id {
        bind_values.push(rusqlite::types::Value::Text(pid.to_string()));
        sql.push_str(&format!(" AND lc.playlist_id = ?{}", bind_values.len()));
    }
    if let Some(cid) = category_id {
        bind_values.push(rusqlite::types::Value::Text(cid.to_string()));
        sql.push_str(&format!(" AND lc.category_id = ?{}", bind_values.len()));
    }
    if let Some(q) = query.map(str::trim).filter(|s| !s.is_empty()) {
        let pattern = format!("%{}%", q.to_lowercase());
        bind_values.push(rusqlite::types::Value::Text(pattern));
        sql.push_str(&format!(" AND LOWER(lc.name) LIKE ?{}", bind_values.len()));
    }

    if custom_group_id.is_some() {
        sql.push_str(" ORDER BY cgc.sort_order ASC, lc.name ASC");
    } else {
        sql.push_str(" ORDER BY lc.sort_order ASC, lc.name ASC");
    }

    let safe_limit = i64::from(limit.max(1));
    let safe_offset = i64::from(offset);
    bind_values.push(rusqlite::types::Value::Integer(safe_limit));
    sql.push_str(&format!(" LIMIT ?{}", bind_values.len()));
    bind_values.push(rusqlite::types::Value::Integer(safe_offset));
    sql.push_str(&format!(" OFFSET ?{}", bind_values.len()));

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(rusqlite::params_from_iter(bind_values), row_to_live_channel)
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn query_vod_movies(
    conn: &Connection,
    playlist_id: Option<&str>,
    category_id: Option<&str>,
    include_hidden: bool,
    sort: VodSortOrder,
    limit: u32,
    offset: u32,
) -> Result<Vec<VodMovie>, TiviError> {
    let mut sql = String::from(
        "SELECT vm.id, vm.playlist_id, vm.provider_stream_id, vm.category_id, vm.category_name,
                vm.title, vm.poster_url, vm.backdrop_url, vm.plot, vm.cast_names, vm.genre,
                vm.year, vm.rating, vm.duration_secs, vm.container_extension,
                CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                COALESCE(wh.position_ms, 0), COALESCE(wh.duration_ms, 0), COALESCE(wh.is_watched, 0),
                CASE WHEN dt.status = 'COMPLETED' THEN 1 ELSE 0 END AS is_downloaded,
                vm.added_at
         FROM vod_movies vm
         JOIN playlists p ON p.id = vm.playlist_id
         LEFT JOIN categories cat ON cat.id = vm.category_id
         LEFT JOIN favorites f ON f.stream_id = vm.id AND f.kind = 'MOVIE'
         LEFT JOIN watch_history wh ON wh.stream_id = vm.id AND wh.kind = 'MOVIE'
         LEFT JOIN download_tasks dt ON dt.stream_id = vm.id AND dt.kind = 'MOVIE'
         WHERE p.enabled = 1 AND vm.active_gen = p.vod_active_gen",
    );

    let mut bind_values: Vec<rusqlite::types::Value> = Vec::new();
    if !include_hidden {
        sql.push_str(" AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0");
    }
    if let Some(pid) = playlist_id {
        bind_values.push(rusqlite::types::Value::Text(pid.to_string()));
        sql.push_str(&format!(" AND vm.playlist_id = ?{}", bind_values.len()));
    }
    if let Some(cid) = category_id {
        bind_values.push(rusqlite::types::Value::Text(cid.to_string()));
        sql.push_str(&format!(" AND vm.category_id = ?{}", bind_values.len()));
    }

    let order_by = match sort {
        VodSortOrder::Default => "vm.rowid ASC",
        VodSortOrder::TitleAsc => "vm.title COLLATE NOCASE ASC",
        VodSortOrder::TitleDesc => "vm.title COLLATE NOCASE DESC",
        VodSortOrder::AddedDesc => "COALESCE(vm.added_at, 0) DESC, vm.title COLLATE NOCASE ASC",
        VodSortOrder::RatingDesc => "COALESCE(vm.rating, 0.0) DESC, vm.title COLLATE NOCASE ASC",
        VodSortOrder::YearDesc => "COALESCE(vm.year, 0) DESC, vm.title COLLATE NOCASE ASC",
    };
    sql.push_str(&format!(" ORDER BY {order_by}"));

    bind_values.push(rusqlite::types::Value::Integer(i64::from(limit.max(1))));
    sql.push_str(&format!(" LIMIT ?{}", bind_values.len()));
    bind_values.push(rusqlite::types::Value::Integer(i64::from(offset)));
    sql.push_str(&format!(" OFFSET ?{}", bind_values.len()));

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(rusqlite::params_from_iter(bind_values), row_to_vod_movie)
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn query_vod_series(
    conn: &Connection,
    playlist_id: Option<&str>,
    category_id: Option<&str>,
    include_hidden: bool,
    sort: VodSortOrder,
    limit: u32,
    offset: u32,
) -> Result<Vec<VodSeries>, TiviError> {
    let mut sql = String::from(
        "SELECT vs.id, vs.playlist_id, vs.provider_series_id, vs.category_id, vs.category_name,
                vs.title, vs.poster_url, vs.backdrop_url, vs.plot, vs.cast_names, vs.genre,
                vs.year, vs.rating,
                CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                vs.added_at
         FROM vod_series vs
         JOIN playlists p ON p.id = vs.playlist_id
         LEFT JOIN categories cat ON cat.id = vs.category_id
         LEFT JOIN favorites f ON f.stream_id = vs.id AND f.kind = 'SERIES'
         WHERE p.enabled = 1 AND vs.active_gen = p.vod_active_gen",
    );

    let mut bind_values: Vec<rusqlite::types::Value> = Vec::new();
    if !include_hidden {
        sql.push_str(" AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0");
    }
    if let Some(pid) = playlist_id {
        bind_values.push(rusqlite::types::Value::Text(pid.to_string()));
        sql.push_str(&format!(" AND vs.playlist_id = ?{}", bind_values.len()));
    }
    if let Some(cid) = category_id {
        bind_values.push(rusqlite::types::Value::Text(cid.to_string()));
        sql.push_str(&format!(" AND vs.category_id = ?{}", bind_values.len()));
    }

    let order_by = match sort {
        VodSortOrder::Default => "vs.rowid ASC",
        VodSortOrder::TitleAsc => "vs.title COLLATE NOCASE ASC",
        VodSortOrder::TitleDesc => "vs.title COLLATE NOCASE DESC",
        VodSortOrder::AddedDesc => "COALESCE(vs.added_at, 0) DESC, vs.title COLLATE NOCASE ASC",
        VodSortOrder::RatingDesc => "COALESCE(vs.rating, 0.0) DESC, vs.title COLLATE NOCASE ASC",
        VodSortOrder::YearDesc => "COALESCE(vs.year, 0) DESC, vs.title COLLATE NOCASE ASC",
    };
    sql.push_str(&format!(" ORDER BY {order_by}"));

    bind_values.push(rusqlite::types::Value::Integer(i64::from(limit.max(1))));
    sql.push_str(&format!(" LIMIT ?{}", bind_values.len()));
    bind_values.push(rusqlite::types::Value::Integer(i64::from(offset)));
    sql.push_str(&format!(" OFFSET ?{}", bind_values.len()));

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(rusqlite::params_from_iter(bind_values), row_to_vod_series)
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn get_vod_movie_detail(
    engine: &TiviEngine,
    movie_id: &str,
    fetch_remote: bool,
) -> Result<VodMovie, TiviError> {
    let movie = engine
        .with_reader(|conn| get_movie_row(conn, movie_id))?
        .ok_or(TiviError::NotFound)?;

    if fetch_remote && movie.plot.is_none() {
        let ctx = engine
            .with_reader(|conn| load_playlist_context(conn, engine.vault(), &movie.playlist_id))?;
        if ctx.summary.kind == PlaylistKind::Xtream {
            let creds = XtreamCredentials {
                server_url: &ctx.creds.server_url,
                username: ctx.creds.username.as_deref().unwrap_or_default(),
                password: ctx.creds.password.as_deref().unwrap_or_default(),
                user_agent: ctx.summary.user_agent.as_deref(),
                allow_cleartext_http: ctx.summary.allow_cleartext_http,
            };
            if let Ok(info) = engine
                .runtime()
                .block_on(fetch_xtream_vod_info(&creds, &movie.provider_stream_id))
                && let Some(meta) = info.info
            {
                engine.with_writer(|conn| {
                    conn.execute(
                        "UPDATE vod_movies
                         SET backdrop_url = COALESCE(?1, backdrop_url),
                             plot = COALESCE(?2, plot),
                             cast_names = COALESCE(?3, cast_names),
                             genre = COALESCE(?4, genre),
                             year = COALESCE(?5, year),
                             rating = COALESCE(?6, rating),
                             duration_secs = COALESCE(?7, duration_secs),
                             poster_url = COALESCE(?8, poster_url)
                         WHERE id = ?9;",
                        params![
                            meta.backdrop_path,
                            meta.plot,
                            meta.cast.or(meta.actors),
                            meta.genre,
                            meta.year.or(meta.releasedate),
                            meta.rating,
                            meta.duration_secs.filter(|&d| d > 0),
                            meta.movie_image,
                            movie_id,
                        ],
                    )
                    .map_err(map_sqlite_err)?;
                    Ok(())
                })?;
            }
        }
    }

    engine
        .with_reader(|conn| get_movie_row(conn, movie_id))?
        .ok_or(TiviError::NotFound)
}

pub fn get_vod_series_detail(
    engine: &TiviEngine,
    series_id: &str,
    fetch_remote: bool,
) -> Result<VodSeriesDetail, TiviError> {
    let (series, episodes, details_fetched_at) = engine.with_reader(|conn| {
        let series = get_series_row(conn, series_id)?.ok_or(TiviError::NotFound)?;
        let fetched_at: Option<i64> = conn
            .query_row(
                "SELECT details_fetched_at FROM vod_series WHERE id = ?1;",
                [series_id],
                |r| r.get(0),
            )
            .map_err(map_sqlite_err)?;
        let eps = list_series_episodes(conn, series_id)?;
        Ok((series, eps, fetched_at))
    })?;

    if fetch_remote && (details_fetched_at.is_none() || episodes.is_empty()) {
        let ctx = engine
            .with_reader(|conn| load_playlist_context(conn, engine.vault(), &series.playlist_id))?;
        if ctx.summary.kind == PlaylistKind::Xtream {
            let creds = XtreamCredentials {
                server_url: &ctx.creds.server_url,
                username: ctx.creds.username.as_deref().unwrap_or_default(),
                password: ctx.creds.password.as_deref().unwrap_or_default(),
                user_agent: ctx.summary.user_agent.as_deref(),
                allow_cleartext_http: ctx.summary.allow_cleartext_http,
            };
            let (meta_opt, parsed_eps) = engine.runtime().block_on(fetch_xtream_series_info(
                &series.playlist_id,
                &creds,
                &series.provider_series_id,
                series_id,
            ))?;
            let now = now_epoch_secs();
            engine.with_writer(|conn| {
                let tx = conn.transaction().map_err(map_sqlite_err)?;
                if let Some(meta) = meta_opt {
                    tx.execute(
                        "UPDATE vod_series
                         SET backdrop_url = COALESCE(?1, backdrop_url),
                             plot = COALESCE(?2, plot),
                             cast_names = COALESCE(?3, cast_names),
                             genre = COALESCE(?4, genre),
                             year = COALESCE(?5, year),
                             rating = COALESCE(?6, rating),
                             poster_url = COALESCE(?7, poster_url),
                             details_fetched_at = ?8
                         WHERE id = ?9;",
                        params![
                            meta.backdrop_path,
                            meta.plot,
                            meta.cast,
                            meta.genre,
                            meta.year,
                            meta.rating,
                            meta.cover,
                            now,
                            series_id,
                        ],
                    )
                    .map_err(map_sqlite_err)?;
                } else {
                    tx.execute(
                        "UPDATE vod_series SET details_fetched_at = ?1 WHERE id = ?2;",
                        params![now, series_id],
                    )
                    .map_err(map_sqlite_err)?;
                }

                let mut ep_stmt = tx
                    .prepare(
                        "INSERT INTO vod_episodes
                         (id, series_id, playlist_id, provider_episode_id, season_number, episode_number,
                          title, plot, still_url, duration_secs, container_extension, stream_url_enc, active_gen)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)
                         ON CONFLICT(id) DO UPDATE SET
                           season_number = excluded.season_number,
                           episode_number = excluded.episode_number,
                           title = excluded.title,
                           plot = COALESCE(excluded.plot, vod_episodes.plot),
                           still_url = COALESCE(excluded.still_url, vod_episodes.still_url),
                           duration_secs = COALESCE(excluded.duration_secs, vod_episodes.duration_secs),
                           container_extension = COALESCE(excluded.container_extension, vod_episodes.container_extension),
                           stream_url_enc = excluded.stream_url_enc,
                           active_gen = excluded.active_gen;",
                    )
                    .map_err(map_sqlite_err)?;
                for ep in parsed_eps {
                    let enc = engine.vault().encrypt_str(&ep.stream_url)?;
                    ep_stmt
                        .execute(params![
                            ep.id,
                            ep.series_id,
                            series.playlist_id,
                            ep.provider_episode_id,
                            ep.season_number,
                            ep.episode_number,
                            ep.title,
                            ep.plot,
                            ep.still_url,
                            ep.duration_secs,
                            ep.container_extension,
                            enc,
                            ctx.vod_active_gen,
                        ])
                        .map_err(map_sqlite_err)?;
                }
                drop(ep_stmt);
                tx.commit().map_err(map_sqlite_err)?;
                Ok(())
            })?;
        }
    }

    engine.with_reader(|conn| {
        let series = get_series_row(conn, series_id)?.ok_or(TiviError::NotFound)?;
        let episodes = list_series_episodes(conn, series_id)?;
        let sync_rule = conn
            .query_row(
                "SELECT series_id, playlist_id, series_title, enabled, keep_unwatched_count, delete_watched, wifi_only, updated_at
                 FROM download_sync_rules WHERE series_id = ?1;",
                [series_id],
                |row| {
                    Ok(crate::models::DownloadSyncRule {
                        series_id: row.get(0)?,
                        playlist_id: row.get(1)?,
                        series_title: row.get(2)?,
                        enabled: row.get::<_, i64>(3)? != 0,
                        keep_unwatched_count: row.get::<_, i64>(4)?.max(0) as u32,
                        delete_watched: row.get::<_, i64>(5)? != 0,
                        wifi_only: row.get::<_, i64>(6)? != 0,
                        updated_at: row.get(7)?,
                    })
                },
            )
            .optional()
            .map_err(map_sqlite_err)?;
        Ok(VodSeriesDetail {
            series,
            episodes,
            sync_rule,
        })
    })
}

pub fn resolve_playback_source(
    engine: &TiviEngine,
    stream_id: &str,
    kind: StreamKind,
    include_hidden: bool,
) -> Result<ResolvedPlaybackSource, TiviError> {
    if kind == StreamKind::Dvr {
        return engine.with_reader(|conn| {
            let (playlist_id, title, local_uri_opt): (String, String, Option<String>) = conn
                .query_row(
                    "SELECT playlist_id, title, local_uri FROM dvr_jobs WHERE id = ?1;",
                    [stream_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()
                .map_err(map_sqlite_err)?
                .ok_or(TiviError::NotFound)?;
            let local_uri = local_uri_opt
                .filter(|s| !s.trim().is_empty())
                .ok_or(TiviError::NotFound)?;
            let resume_pos = query_resume_position(conn, stream_id, StreamKind::Dvr)?;
            Ok(ResolvedPlaybackSource {
                stream_id: stream_id.to_string(),
                playlist_id,
                kind: StreamKind::Dvr,
                title,
                uri: local_uri,
                is_local_offline: true,
                offline_cache_key: None,
                user_agent: None,
                headers_json: None,
                allow_cleartext_http: false,
                resume_position_ms: resume_pos,
                duration_ms: None,
            })
        });
    }

    let resolved = engine.with_reader(|conn| {
        let (playlist_id, title, stream_url_enc, duration_secs, hidden_flag): (
            String,
            String,
            Vec<u8>,
            Option<i64>,
            bool,
        ) = match kind {
            StreamKind::Live => conn
                .query_row(
                    "SELECT lc.playlist_id, lc.name, lc.stream_url_enc, NULL,
                            (lc.is_hidden != 0 OR COALESCE(cat.is_hidden, 0) != 0 OR COALESCE(cat.is_locked, 0) != 0)
                     FROM live_channels lc
                     LEFT JOIN categories cat ON cat.id = lc.category_id
                     WHERE lc.id = ?1;",
                    [stream_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get::<_, i64>(4)? != 0)),
                )
                .optional()
                .map_err(map_sqlite_err)?
                .ok_or(TiviError::NotFound)?,
            StreamKind::Movie => conn
                .query_row(
                    "SELECT vm.playlist_id, vm.title, vm.stream_url_enc, vm.duration_secs,
                            (COALESCE(cat.is_hidden, 0) != 0 OR COALESCE(cat.is_locked, 0) != 0)
                     FROM vod_movies vm
                     LEFT JOIN categories cat ON cat.id = vm.category_id
                     WHERE vm.id = ?1;",
                    [stream_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get::<_, i64>(4)? != 0)),
                )
                .optional()
                .map_err(map_sqlite_err)?
                .ok_or(TiviError::NotFound)?,
            StreamKind::Episode => conn
                .query_row(
                    "SELECT ve.playlist_id, ve.title, ve.stream_url_enc, ve.duration_secs,
                            (COALESCE(cat.is_hidden, 0) != 0 OR COALESCE(cat.is_locked, 0) != 0)
                     FROM vod_episodes ve
                     JOIN vod_series vs ON vs.id = ve.series_id
                     LEFT JOIN categories cat ON cat.id = vs.category_id
                     WHERE ve.id = ?1;",
                    [stream_id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get::<_, i64>(4)? != 0)),
                )
                .optional()
                .map_err(map_sqlite_err)?
                .ok_or(TiviError::NotFound)?,
            _ => {
                return Err(TiviError::InvalidInput {
                    reason: "Unsupported stream kind for playback resolution".to_string(),
                });
            }
        };

        if hidden_flag && !include_hidden {
            return Err(TiviError::Unauthorized);
        }

        let ctx = load_playlist_context(conn, engine.vault(), &playlist_id)?;
        let resume_position_ms = query_resume_position(conn, stream_id, kind)?;

        // Check completed offline download first.
        let offline_uri: Option<String> = if matches!(kind, StreamKind::Movie | StreamKind::Episode) {
            conn.query_row(
                "SELECT local_uri FROM download_tasks WHERE stream_id = ?1 AND kind = ?2 AND status = 'COMPLETED';",
                params![stream_id, kind.as_db_str()],
                |r| r.get(0),
            )
            .optional()
            .map_err(map_sqlite_err)?
            .flatten()
            .filter(|s: &String| !s.trim().is_empty())
        } else {
            None
        };

        Ok((
            ctx,
            title,
            stream_url_enc,
            duration_secs,
            resume_position_ms,
            offline_uri,
        ))
    })?;

    let (ctx, title, stream_url_enc, duration_secs, resume_position_ms, offline_uri) = resolved;
    let decrypted_uri = engine.vault().decrypt_string(&stream_url_enc)?;

    if let Some(local) = offline_uri {
        if let Some(cache_key) = local
            .strip_prefix("cache://")
            .or_else(|| local.strip_prefix("simplecache://"))
        {
            return Ok(ResolvedPlaybackSource {
                stream_id: stream_id.to_string(),
                playlist_id: ctx.summary.id,
                kind,
                title,
                uri: decrypted_uri.to_string(),
                is_local_offline: true,
                offline_cache_key: Some(cache_key.to_string()),
                user_agent: ctx.summary.user_agent,
                headers_json: None,
                allow_cleartext_http: ctx.summary.allow_cleartext_http,
                resume_position_ms,
                duration_ms: duration_secs.map(|d| d * 1_000),
            });
        }
        return Ok(ResolvedPlaybackSource {
            stream_id: stream_id.to_string(),
            playlist_id: ctx.summary.id,
            kind,
            title,
            uri: local,
            is_local_offline: true,
            offline_cache_key: None,
            user_agent: ctx.summary.user_agent,
            headers_json: None,
            allow_cleartext_http: ctx.summary.allow_cleartext_http,
            resume_position_ms,
            duration_ms: duration_secs.map(|d| d * 1_000),
        });
    }

    let mut final_uri = decrypted_uri.to_string();
    if ctx.summary.kind == PlaylistKind::Stalker && !final_uri.contains("://") {
        let creds = StalkerCredentials {
            portal_url: &ctx.creds.server_url,
            mac: ctx.creds.stalker_mac.as_deref().unwrap_or_default(),
            user_agent: ctx.summary.user_agent.as_deref(),
            allow_cleartext_http: ctx.summary.allow_cleartext_http,
        };
        let stream_type = if kind == StreamKind::Live {
            "itv"
        } else {
            "vod"
        };
        final_uri =
            engine
                .runtime()
                .block_on(resolve_stalker_link(&creds, stream_type, &final_uri))?;
    }

    validate_url_transport(&final_uri, ctx.summary.allow_cleartext_http)?;

    Ok(ResolvedPlaybackSource {
        stream_id: stream_id.to_string(),
        playlist_id: ctx.summary.id,
        kind,
        title,
        uri: final_uri,
        is_local_offline: false,
        offline_cache_key: None,
        user_agent: ctx.summary.user_agent,
        headers_json: None,
        allow_cleartext_http: ctx.summary.allow_cleartext_http,
        resume_position_ms,
        duration_ms: duration_secs.map(|d| d * 1_000),
    })
}

pub fn resolve_catchup_source(
    engine: &TiviEngine,
    channel_id: &str,
    start_ts: i64,
    end_ts: i64,
    include_hidden: bool,
) -> Result<ResolvedPlaybackSource, TiviError> {
    let (
        playlist_id,
        name,
        stream_url_enc,
        catchup_mode,
        catchup_source_enc,
        epg_offset_minutes,
        user_agent,
        allow_cleartext_http,
        hidden_flag,
    ) = engine.with_reader(|conn| {
        conn.query_row(
            "SELECT lc.playlist_id, lc.name, lc.stream_url_enc, lc.catchup_mode, lc.catchup_source_enc,
                    p.epg_offset_minutes, p.user_agent, p.allow_cleartext_http,
                    (lc.is_hidden != 0 OR COALESCE(cat.is_hidden, 0) != 0 OR COALESCE(cat.is_locked, 0) != 0)
             FROM live_channels lc
             JOIN playlists p ON p.id = lc.playlist_id
             LEFT JOIN categories cat ON cat.id = lc.category_id
             WHERE lc.id = ?1;",
            [channel_id],
            |r| {
                let mode_str: String = r.get(3)?;
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Vec<u8>>(2)?,
                    CatchupMode::from_db_str(&mode_str),
                    r.get::<_, Option<Vec<u8>>>(4)?,
                    r.get::<_, i32>(5)?,
                    r.get::<_, Option<String>>(6)?,
                    r.get::<_, i64>(7)? != 0,
                    r.get::<_, i64>(8)? != 0,
                ))
            },
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)
    })?;

    if hidden_flag && !include_hidden {
        return Err(TiviError::Unauthorized);
    }

    let base_url = engine.vault().decrypt_string(&stream_url_enc)?;
    let catchup_src = match catchup_source_enc {
        Some(blob) => Some(engine.vault().decrypt_string(&blob)?),
        None => None,
    };

    let offset_secs = i64::from(epg_offset_minutes) * 60;
    let raw_start = start_ts - offset_secs;
    let raw_end = end_ts - offset_secs;
    let now_ts = now_epoch_secs();

    let resolved_url = resolve_catchup_url(
        &base_url,
        catchup_mode,
        catchup_src.as_deref().map(String::as_str),
        raw_start,
        raw_end,
        now_ts,
    )?;
    validate_url_transport(&resolved_url, allow_cleartext_http)?;

    Ok(ResolvedPlaybackSource {
        stream_id: channel_id.to_string(),
        playlist_id,
        kind: StreamKind::Catchup,
        title: name,
        uri: resolved_url,
        is_local_offline: false,
        offline_cache_key: None,
        user_agent,
        headers_json: None,
        allow_cleartext_http,
        resume_position_ms: 0,
        duration_ms: Some((end_ts - start_ts).max(0) * 1_000),
    })
}

// ============================================================================
// FTS5 Global Search
// ============================================================================

fn build_safe_fts_query_for_kind(raw: &str, kind: &str) -> Option<String> {
    let mut terms = Vec::new();
    let mut current = String::new();
    for ch in raw.chars() {
        if ch.is_alphanumeric() {
            current.push(ch);
        } else if !current.is_empty() {
            terms.push(format!("{{title subtitle}} : \"{}\"*", current));
            current.clear();
            if terms.len() >= 8 {
                break;
            }
        }
    }
    if !current.is_empty() && terms.len() < 8 {
        terms.push(format!("{{title subtitle}} : \"{}\"*", current));
    }
    if terms.is_empty() {
        None
    } else {
        Some(format!("kind : {kind} AND {}", terms.join(" AND ")))
    }
}

pub fn search(
    conn: &Connection,
    query: &str,
    scope: SearchScope,
    include_hidden: bool,
    now_ts: i64,
    limit_per_group: u32,
) -> Result<SearchResults, TiviError> {
    let started = Instant::now();
    let limit = i64::from(limit_per_group.max(1));
    let candidate_limit = (limit * 8).max(200);

    let live_hits = if matches!(scope, SearchScope::All | SearchScope::Live) {
        match build_safe_fts_query_for_kind(query, "LIVE") {
            Some(q) => search_live(conn, &q, include_hidden, candidate_limit, limit)?,
            None => Vec::new(),
        }
    } else {
        Vec::new()
    };

    let epg_hits = if matches!(scope, SearchScope::All | SearchScope::Epg) {
        match build_safe_fts_query_for_kind(query, "EPG") {
            Some(q) => search_epg(conn, &q, include_hidden, now_ts, candidate_limit, limit)?,
            None => Vec::new(),
        }
    } else {
        Vec::new()
    };

    let movie_hits = if matches!(scope, SearchScope::All | SearchScope::Movie) {
        match build_safe_fts_query_for_kind(query, "MOVIE") {
            Some(q) => search_movies(conn, &q, include_hidden, candidate_limit, limit)?,
            None => Vec::new(),
        }
    } else {
        Vec::new()
    };

    let series_hits = if matches!(scope, SearchScope::All | SearchScope::Series) {
        match build_safe_fts_query_for_kind(query, "SERIES") {
            Some(q) => search_series(conn, &q, include_hidden, candidate_limit, limit)?,
            None => Vec::new(),
        }
    } else {
        Vec::new()
    };

    Ok(SearchResults {
        live_hits,
        epg_hits,
        movie_hits,
        series_hits,
        elapsed_ms: started.elapsed().as_millis() as u64,
    })
}

fn search_live(
    conn: &Connection,
    fts_query: &str,
    include_hidden: bool,
    candidate_limit: i64,
    limit: i64,
) -> Result<Vec<SearchHit>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND lc.is_hidden = 0 AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };
    let sql = format!(
        "WITH candidates AS (
             SELECT item_id, bm25(catalog_fts) AS rank
             FROM catalog_fts
             WHERE catalog_fts MATCH ?1
             LIMIT ?2
         )
         SELECT lc.id, lc.playlist_id, lc.name, lc.category_name, lc.logo_url, c.rank
         FROM candidates c
         JOIN live_channels lc ON lc.id = c.item_id
         JOIN playlists p ON p.id = lc.playlist_id
         LEFT JOIN categories cat ON cat.id = lc.category_id
         WHERE p.enabled = 1 AND lc.active_gen = p.live_active_gen{hidden_clause}
         ORDER BY c.rank ASC
         LIMIT ?3;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(params![fts_query, candidate_limit, limit], |row| {
            Ok(SearchHit {
                id: row.get(0)?,
                playlist_id: row.get(1)?,
                kind: StreamKind::Live,
                title: row.get(2)?,
                subtitle: row.get(3)?,
                artwork_url: row.get(4)?,
                channel_id: Some(row.get(0)?),
                start_ts: None,
                end_ts: None,
                rank: row.get(5)?,
            })
        })
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn search_epg(
    conn: &Connection,
    fts_query: &str,
    include_hidden: bool,
    now_ts: i64,
    candidate_limit: i64,
    limit: i64,
) -> Result<Vec<SearchHit>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND lc.is_hidden = 0 AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };
    let sql = format!(
        "WITH candidates AS (
             SELECT item_id, bm25(catalog_fts) AS rank
             FROM catalog_fts
             WHERE catalog_fts MATCH ?1
             LIMIT ?2
         )
         SELECT ep.id, ep.playlist_id, ep.title, lc.name, lc.logo_url, ep.channel_id,
                ep.start_ts + (p.epg_offset_minutes * 60) AS adj_start,
                ep.end_ts + (p.epg_offset_minutes * 60) AS adj_end,
                c.rank
         FROM candidates c
         JOIN epg_programs ep ON ep.id = c.item_id
         JOIN live_channels lc ON lc.id = ep.channel_id
         JOIN playlists p ON p.id = ep.playlist_id
         LEFT JOIN categories cat ON cat.id = lc.category_id
         WHERE p.enabled = 1
           AND ep.active_gen = p.epg_active_gen
           AND lc.active_gen = p.live_active_gen
           {hidden_clause}
           AND (
               (ep.end_ts + (p.epg_offset_minutes * 60)) >= ?3
               OR (ep.has_catchup = 1 AND lc.catchup_days > 0
                   AND (ep.end_ts + (p.epg_offset_minutes * 60)) >= (?3 - lc.catchup_days * 86400))
           )
         ORDER BY c.rank ASC
         LIMIT ?4;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(params![fts_query, candidate_limit, now_ts, limit], |row| {
            Ok(SearchHit {
                id: row.get(0)?,
                playlist_id: row.get(1)?,
                kind: StreamKind::Catchup,
                title: row.get(2)?,
                subtitle: row.get(3)?,
                artwork_url: row.get(4)?,
                channel_id: row.get(5)?,
                start_ts: row.get(6)?,
                end_ts: row.get(7)?,
                rank: row.get(8)?,
            })
        })
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn search_movies(
    conn: &Connection,
    fts_query: &str,
    include_hidden: bool,
    candidate_limit: i64,
    limit: i64,
) -> Result<Vec<SearchHit>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };
    let sql = format!(
        "WITH candidates AS (
             SELECT item_id, bm25(catalog_fts) AS rank
             FROM catalog_fts
             WHERE catalog_fts MATCH ?1
             LIMIT ?2
         )
         SELECT vm.id, vm.playlist_id, vm.title, vm.category_name, vm.poster_url, c.rank
         FROM candidates c
         JOIN vod_movies vm ON vm.id = c.item_id
         JOIN playlists p ON p.id = vm.playlist_id
         LEFT JOIN categories cat ON cat.id = vm.category_id
         WHERE p.enabled = 1 AND vm.active_gen = p.vod_active_gen{hidden_clause}
         ORDER BY c.rank ASC
         LIMIT ?3;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(params![fts_query, candidate_limit, limit], |row| {
            Ok(SearchHit {
                id: row.get(0)?,
                playlist_id: row.get(1)?,
                kind: StreamKind::Movie,
                title: row.get(2)?,
                subtitle: row.get(3)?,
                artwork_url: row.get(4)?,
                channel_id: None,
                start_ts: None,
                end_ts: None,
                rank: row.get(5)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn search_series(
    conn: &Connection,
    fts_query: &str,
    include_hidden: bool,
    candidate_limit: i64,
    limit: i64,
) -> Result<Vec<SearchHit>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };
    let sql = format!(
        "WITH candidates AS (
             SELECT item_id, bm25(catalog_fts) AS rank
             FROM catalog_fts
             WHERE catalog_fts MATCH ?1
             LIMIT ?2
         )
         SELECT vs.id, vs.playlist_id, vs.title, vs.category_name, vs.poster_url, c.rank
         FROM candidates c
         JOIN vod_series vs ON vs.id = c.item_id
         JOIN playlists p ON p.id = vs.playlist_id
         LEFT JOIN categories cat ON cat.id = vs.category_id
         WHERE p.enabled = 1 AND vs.active_gen = p.vod_active_gen{hidden_clause}
         ORDER BY c.rank ASC
         LIMIT ?3;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(params![fts_query, candidate_limit, limit], |row| {
            Ok(SearchHit {
                id: row.get(0)?,
                playlist_id: row.get(1)?,
                kind: StreamKind::Series,
                title: row.get(2)?,
                subtitle: row.get(3)?,
                artwork_url: row.get(4)?,
                channel_id: None,
                start_ts: None,
                end_ts: None,
                rank: row.get(5)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

// ============================================================================
// Favorites & Watch History
// ============================================================================

pub fn set_favorite(
    conn: &mut Connection,
    playlist_id: &str,
    stream_id: &str,
    kind: StreamKind,
    is_favorite: bool,
) -> Result<(), TiviError> {
    let kind_str = kind.as_db_str();
    if is_favorite {
        let now = now_epoch_secs();
        conn.execute(
            "INSERT INTO favorites (playlist_id, stream_id, kind, added_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(stream_id, kind) DO UPDATE SET
               playlist_id = excluded.playlist_id,
               added_at = excluded.added_at;",
            params![playlist_id, stream_id, kind_str, now],
        )
        .map_err(map_sqlite_err)?;
    } else {
        conn.execute(
            "DELETE FROM favorites WHERE stream_id = ?1 AND kind = ?2;",
            params![stream_id, kind_str],
        )
        .map_err(map_sqlite_err)?;
    }
    Ok(())
}

pub fn list_favorite_channels(
    conn: &Connection,
    include_hidden: bool,
) -> Result<Vec<LiveChannel>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND lc.is_hidden = 0 AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };
    let sql = format!(
        "SELECT lc.id, lc.playlist_id, lc.provider_stream_id, lc.category_id, lc.category_name,
                lc.name, lc.stream_number, lc.logo_url, lc.epg_channel_id, lc.catchup_mode,
                lc.catchup_days, 1 AS is_fav, lc.is_hidden, lc.sort_order
         FROM favorites f
         JOIN live_channels lc ON lc.id = f.stream_id
         JOIN playlists p ON p.id = lc.playlist_id
         LEFT JOIN categories cat ON cat.id = lc.category_id
         WHERE f.kind = 'LIVE' AND p.enabled = 1 AND lc.active_gen = p.live_active_gen{hidden_clause}
         ORDER BY f.added_at DESC, lc.name ASC;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], row_to_live_channel)
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn record_watch_progress(
    conn: &mut Connection,
    playlist_id: &str,
    stream_id: &str,
    kind: StreamKind,
    position_ms: i64,
    duration_ms: i64,
    now_ts: i64,
) -> Result<(), TiviError> {
    let pos = position_ms.max(0);
    let dur = duration_ms.max(0);
    let is_watched = dur > 0 && (pos.saturating_mul(100) >= dur.saturating_mul(95));

    conn.execute(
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
            stream_id,
            kind.as_db_str(),
            playlist_id,
            pos,
            dur,
            i64::from(is_watched),
            now_ts,
        ],
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

pub fn list_continue_watching(
    conn: &Connection,
    include_hidden: bool,
    limit: u32,
) -> Result<Vec<ContinueWatchingItem>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };

    let sql = format!(
        "SELECT item.stream_id, item.playlist_id, item.kind, item.title, item.subtitle,
                item.artwork_url, item.series_id, item.position_ms, item.duration_ms, item.last_watched_at
         FROM (
             SELECT wh.stream_id, wh.playlist_id, 'MOVIE' AS kind, vm.title, vm.category_name AS subtitle,
                    vm.poster_url AS artwork_url, NULL AS series_id, wh.position_ms, wh.duration_ms, wh.last_watched_at
             FROM watch_history wh
             JOIN vod_movies vm ON vm.id = wh.stream_id
             JOIN playlists p ON p.id = vm.playlist_id
             LEFT JOIN categories cat ON cat.id = vm.category_id
             WHERE wh.kind = 'MOVIE' AND wh.position_ms >= 5000 AND wh.is_watched = 0
               AND p.enabled = 1 AND vm.active_gen = p.vod_active_gen{hidden_clause}
             UNION ALL
             SELECT wh.stream_id, wh.playlist_id, 'EPISODE' AS kind, ve.title,
                    vs.title || ' • S' || printf('%02d', ve.season_number) || 'E' || printf('%02d', ve.episode_number) AS subtitle,
                    COALESCE(ve.still_url, vs.poster_url) AS artwork_url,
                    ve.series_id, wh.position_ms, wh.duration_ms, wh.last_watched_at
             FROM watch_history wh
             JOIN vod_episodes ve ON ve.id = wh.stream_id
             JOIN vod_series vs ON vs.id = ve.series_id
             JOIN playlists p ON p.id = ve.playlist_id
             LEFT JOIN categories cat ON cat.id = vs.category_id
             WHERE wh.kind = 'EPISODE' AND wh.position_ms >= 5000 AND wh.is_watched = 0
               AND p.enabled = 1 AND vs.active_gen = p.vod_active_gen AND ve.active_gen = p.vod_active_gen{hidden_clause}
         ) item
         ORDER BY item.last_watched_at DESC
         LIMIT ?1;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([i64::from(limit.max(1))], |row| {
            let kind_str: String = row.get(2)?;
            Ok(ContinueWatchingItem {
                stream_id: row.get(0)?,
                playlist_id: row.get(1)?,
                kind: StreamKind::from_db_str(&kind_str).unwrap_or(StreamKind::Movie),
                title: row.get(3)?,
                subtitle: row.get(4)?,
                artwork_url: row.get(5)?,
                series_id: row.get(6)?,
                position_ms: row.get(7)?,
                duration_ms: row.get(8)?,
                last_watched_at: row.get(9)?,
            })
        })
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn list_recent_live_channels(
    conn: &Connection,
    include_hidden: bool,
    now_ts: i64,
    limit: u32,
) -> Result<Vec<RecentChannelItem>, TiviError> {
    let hidden_clause = if include_hidden {
        ""
    } else {
        " AND lc.is_hidden = 0 AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0"
    };
    let sql = format!(
        "SELECT lc.id, lc.playlist_id, lc.provider_stream_id, lc.category_id, lc.category_name,
                lc.name, lc.stream_number, lc.logo_url, lc.epg_channel_id, lc.catchup_mode,
                lc.catchup_days, CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                lc.is_hidden, lc.sort_order, wh.last_watched_at
         FROM watch_history wh
         JOIN live_channels lc ON lc.id = wh.stream_id
         JOIN playlists p ON p.id = lc.playlist_id
         LEFT JOIN categories cat ON cat.id = lc.category_id
         LEFT JOIN favorites f ON f.stream_id = lc.id AND f.kind = 'LIVE'
         WHERE wh.kind = 'LIVE' AND p.enabled = 1 AND lc.active_gen = p.live_active_gen{hidden_clause}
         ORDER BY wh.last_watched_at DESC
         LIMIT ?1;"
    );

    let mut stmt = conn.prepare(&sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([i64::from(limit.max(1))], |row| {
            let channel = row_to_live_channel(row)?;
            let last_watched_at: i64 = row.get(14)?;
            Ok((channel, last_watched_at))
        })
        .map_err(map_sqlite_err)?;

    let mut items = Vec::new();
    let mut channel_ids = Vec::new();
    for r in rows {
        let (ch, ts) = r.map_err(map_sqlite_err)?;
        channel_ids.push(ch.id.clone());
        items.push((ch, ts));
    }

    let now_next_list = crate::storage::epg_repo::get_now_next(conn, &channel_ids, now_ts)?;
    let mut now_map: HashMap<String, Option<EpgProgram>> = now_next_list
        .into_iter()
        .map(|entry| (entry.channel_id, entry.now))
        .collect();

    Ok(items
        .into_iter()
        .map(|(channel, last_watched_at)| {
            let now_program = now_map.remove(&channel.id).flatten();
            RecentChannelItem {
                channel,
                last_watched_at,
                now_program,
            }
        })
        .collect())
}

// ============================================================================
// Internal Row Mappers & Helpers
// ============================================================================

fn get_movie_row(conn: &Connection, movie_id: &str) -> Result<Option<VodMovie>, TiviError> {
    conn.query_row(
        "SELECT vm.id, vm.playlist_id, vm.provider_stream_id, vm.category_id, vm.category_name,
                vm.title, vm.poster_url, vm.backdrop_url, vm.plot, vm.cast_names, vm.genre,
                vm.year, vm.rating, vm.duration_secs, vm.container_extension,
                CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                COALESCE(wh.position_ms, 0), COALESCE(wh.duration_ms, 0), COALESCE(wh.is_watched, 0),
                CASE WHEN dt.status = 'COMPLETED' THEN 1 ELSE 0 END AS is_downloaded,
                vm.added_at
         FROM vod_movies vm
         LEFT JOIN favorites f ON f.stream_id = vm.id AND f.kind = 'MOVIE'
         LEFT JOIN watch_history wh ON wh.stream_id = vm.id AND wh.kind = 'MOVIE'
         LEFT JOIN download_tasks dt ON dt.stream_id = vm.id AND dt.kind = 'MOVIE'
         WHERE vm.id = ?1;",
        [movie_id],
        row_to_vod_movie,
    )
    .optional()
    .map_err(map_sqlite_err)
}

fn get_series_row(conn: &Connection, series_id: &str) -> Result<Option<VodSeries>, TiviError> {
    conn.query_row(
        "SELECT vs.id, vs.playlist_id, vs.provider_series_id, vs.category_id, vs.category_name,
                vs.title, vs.poster_url, vs.backdrop_url, vs.plot, vs.cast_names, vs.genre,
                vs.year, vs.rating,
                CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                vs.added_at
         FROM vod_series vs
         LEFT JOIN favorites f ON f.stream_id = vs.id AND f.kind = 'SERIES'
         WHERE vs.id = ?1;",
        [series_id],
        row_to_vod_series,
    )
    .optional()
    .map_err(map_sqlite_err)
}

fn list_series_episodes(conn: &Connection, series_id: &str) -> Result<Vec<VodEpisode>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT ve.id, ve.series_id, ve.playlist_id, ve.provider_episode_id, ve.season_number,
                    ve.episode_number, ve.title, ve.plot, ve.still_url, ve.duration_secs,
                    ve.container_extension, COALESCE(wh.position_ms, 0), COALESCE(wh.duration_ms, 0),
                    COALESCE(wh.is_watched, 0),
                    CASE WHEN dt.status = 'COMPLETED' THEN 1 ELSE 0 END AS is_downloaded
             FROM vod_episodes ve
             LEFT JOIN watch_history wh ON wh.stream_id = ve.id AND wh.kind = 'EPISODE'
             LEFT JOIN download_tasks dt ON dt.stream_id = ve.id AND dt.kind = 'EPISODE'
             WHERE ve.series_id = ?1
             ORDER BY ve.season_number ASC, ve.episode_number ASC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([series_id], |row| {
            Ok(VodEpisode {
                id: row.get(0)?,
                series_id: row.get(1)?,
                playlist_id: row.get(2)?,
                provider_episode_id: row.get(3)?,
                season_number: row.get(4)?,
                episode_number: row.get(5)?,
                title: row.get(6)?,
                plot: row.get(7)?,
                still_url: row.get(8)?,
                duration_secs: row.get(9)?,
                container_extension: row.get(10)?,
                resume_position_ms: row.get(11)?,
                duration_ms: row.get(12)?,
                is_watched: row.get::<_, i64>(13)? != 0,
                is_downloaded: row.get::<_, i64>(14)? != 0,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

fn query_resume_position(
    conn: &Connection,
    stream_id: &str,
    kind: StreamKind,
) -> Result<i64, TiviError> {
    let row: Option<(i64, i64)> = conn
        .query_row(
            "SELECT position_ms, is_watched FROM watch_history WHERE stream_id = ?1 AND kind = ?2;",
            params![stream_id, kind.as_db_str()],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(map_sqlite_err)?;
    Ok(match row {
        Some((pos, watched)) if watched == 0 && pos > 0 => pos,
        _ => 0,
    })
}

fn row_to_playlist_summary(row: &Row<'_>) -> rusqlite::Result<PlaylistSummary> {
    let kind_str: String = row.get(2)?;
    Ok(PlaylistSummary {
        id: row.get(0)?,
        name: row.get(1)?,
        kind: PlaylistKind::from_db_str(&kind_str).unwrap_or(PlaylistKind::M3u),
        server_host: row.get(3)?,
        has_custom_epg: row.get::<_, i64>(4)? != 0,
        user_agent: row.get(5)?,
        epg_offset_minutes: row.get(6)?,
        allow_cleartext_http: row.get::<_, i64>(7)? != 0,
        live_count: row.get::<_, i64>(8)?.max(0) as u32,
        movie_count: row.get::<_, i64>(9)?.max(0) as u32,
        series_count: row.get::<_, i64>(10)?.max(0) as u32,
        last_refreshed_at: row.get(11)?,
        last_epg_refreshed_at: row.get(12)?,
        enabled: row.get::<_, i64>(13)? != 0,
    })
}

pub(crate) fn row_to_live_channel(row: &Row<'_>) -> rusqlite::Result<LiveChannel> {
    let catchup_str: String = row.get(9)?;
    Ok(LiveChannel {
        id: row.get(0)?,
        playlist_id: row.get(1)?,
        provider_stream_id: row.get(2)?,
        category_id: row.get(3)?,
        category_name: row.get(4)?,
        name: row.get(5)?,
        stream_number: row.get(6)?,
        logo_url: row.get(7)?,
        epg_channel_id: row.get(8)?,
        catchup_mode: CatchupMode::from_db_str(&catchup_str),
        catchup_days: row.get(10)?,
        is_favorite: row.get::<_, i64>(11)? != 0,
        is_hidden: row.get::<_, i64>(12)? != 0,
        sort_order: row.get(13)?,
    })
}

fn row_to_vod_movie(row: &Row<'_>) -> rusqlite::Result<VodMovie> {
    Ok(VodMovie {
        id: row.get(0)?,
        playlist_id: row.get(1)?,
        provider_stream_id: row.get(2)?,
        category_id: row.get(3)?,
        category_name: row.get(4)?,
        title: row.get(5)?,
        poster_url: row.get(6)?,
        backdrop_url: row.get(7)?,
        plot: row.get(8)?,
        cast: row.get(9)?,
        genre: row.get(10)?,
        year: row.get(11)?,
        rating: row.get(12)?,
        duration_secs: row.get(13)?,
        container_extension: row.get(14)?,
        is_favorite: row.get::<_, i64>(15)? != 0,
        resume_position_ms: row.get(16)?,
        duration_ms: row.get(17)?,
        is_watched: row.get::<_, i64>(18)? != 0,
        is_downloaded: row.get::<_, i64>(19)? != 0,
        added_at: row.get(20)?,
    })
}

fn row_to_vod_series(row: &Row<'_>) -> rusqlite::Result<VodSeries> {
    Ok(VodSeries {
        id: row.get(0)?,
        playlist_id: row.get(1)?,
        provider_series_id: row.get(2)?,
        category_id: row.get(3)?,
        category_name: row.get(4)?,
        title: row.get(5)?,
        poster_url: row.get(6)?,
        backdrop_url: row.get(7)?,
        plot: row.get(8)?,
        cast: row.get(9)?,
        genre: row.get(10)?,
        year: row.get(11)?,
        rating: row.get(12)?,
        is_favorite: row.get::<_, i64>(13)? != 0,
        added_at: row.get(14)?,
    })
}

#[allow(dead_code)]
pub(crate) fn deterministic_epg_program_id(
    playlist_id: &str,
    channel_id: &str,
    start_ts: i64,
) -> String {
    deterministic_id(playlist_id, "epg", &format!("{channel_id}:{start_ts}"))
}
