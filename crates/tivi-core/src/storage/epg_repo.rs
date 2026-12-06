use std::collections::HashMap;
use std::fs::File;
use std::io::Read;
use std::time::Instant;

use rusqlite::{Connection, OptionalExtension, params};

use crate::models::{
    CatchupMode, ChannelNowNext, EpgChannelWindow, EpgProgram, LiveChannel, ParsedEpgProgram,
    PlaylistKind, RefreshSummary,
};
use crate::parsers::xmltv::stream_xmltv_reader;
use crate::parsers::xtream::assemble_xtream_xmltv_url;
use crate::parsers::{MAX_XMLTV_COMPRESSED_BYTES, build_http_client, fetch_bounded_to_temp_file};
use crate::storage::catalog_repo::{
    discovered_epg_setting_key, load_playlist_context, row_to_live_channel,
};
use crate::storage::now_epoch_secs;
use crate::storage::schema::map_sqlite_err;
use crate::vault::{deterministic_id, validate_url_transport};
use crate::{TiviEngine, TiviError, sanitize_error_text};

#[derive(Clone)]
struct ChannelEpgTarget {
    channel_id: String,
    has_catchup: bool,
}

pub fn refresh_epg(engine: &TiviEngine, playlist_id: &str) -> Result<RefreshSummary, TiviError> {
    let started = Instant::now();
    let ctx =
        engine.with_reader(|conn| load_playlist_context(conn, engine.vault(), playlist_id))?;

    let discovered_url: Option<String> = engine.with_reader(|conn| {
        conn.query_row(
            "SELECT value FROM app_settings WHERE key = ?1;",
            [discovered_epg_setting_key(playlist_id)],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)
    })?;

    let epg_url = ctx
        .creds
        .custom_epg_url
        .clone()
        .or_else(|| {
            if ctx.summary.kind == PlaylistKind::Xtream {
                Some(assemble_xtream_xmltv_url(
                    &ctx.creds.server_url,
                    ctx.creds.username.as_deref().unwrap_or_default(),
                    ctx.creds.password.as_deref().unwrap_or_default(),
                ))
            } else {
                None
            }
        })
        .or(discovered_url)
        .ok_or_else(|| TiviError::InvalidInput {
            reason: "No EPG URL configured for this playlist".to_string(),
        })?;

    validate_url_transport(&epg_url, ctx.summary.allow_cleartext_http)?;

    let temp_file = engine.runtime().block_on(async {
        let client = build_http_client(
            ctx.summary.user_agent.as_deref(),
            ctx.summary.allow_cleartext_http,
        )?;
        fetch_bounded_to_temp_file(
            &client,
            &epg_url,
            ctx.summary.allow_cleartext_http,
            MAX_XMLTV_COMPRESSED_BYTES,
        )
        .await
    })?;

    let program_count = ingest_xmltv_stream(engine, playlist_id, temp_file)?;

    Ok(RefreshSummary {
        playlist_id: playlist_id.to_string(),
        live_count: ctx.summary.live_count,
        movie_count: ctx.summary.movie_count,
        series_count: ctx.summary.series_count,
        epg_program_count: program_count,
        duration_ms: started.elapsed().as_millis() as u64,
    })
}

pub fn import_xmltv_bytes(
    engine: &TiviEngine,
    playlist_id: &str,
    xml_or_gz_bytes: &[u8],
) -> Result<u32, TiviError> {
    ingest_xmltv_stream(engine, playlist_id, xml_or_gz_bytes)
}

pub fn import_xmltv_file(
    engine: &TiviEngine,
    playlist_id: &str,
    file_path: &str,
) -> Result<u32, TiviError> {
    let file = File::open(file_path).map_err(|err| TiviError::Storage {
        reason: sanitize_error_text(&err.to_string()),
    })?;
    ingest_xmltv_stream(engine, playlist_id, file)
}

fn ingest_xmltv_stream<R: Read>(
    engine: &TiviEngine,
    playlist_id: &str,
    reader: R,
) -> Result<u32, TiviError> {
    let (next_gen, exact_map, lower_map) = engine.with_reader(|conn| {
        let (epg_gen, live_gen): (i64, i64) = conn
            .query_row(
                "SELECT epg_active_gen, live_active_gen FROM playlists WHERE id = ?1;",
                [playlist_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(map_sqlite_err)?
            .ok_or(TiviError::NotFound)?;

        let mut exact: HashMap<String, Vec<ChannelEpgTarget>> = HashMap::new();
        let mut lower: HashMap<String, Vec<ChannelEpgTarget>> = HashMap::new();
        let mut stmt = conn
            .prepare(
                "SELECT id, epg_channel_id, catchup_mode, catchup_days
                 FROM live_channels
                 WHERE playlist_id = ?1 AND active_gen = ?2 AND epg_channel_id IS NOT NULL;",
            )
            .map_err(map_sqlite_err)?;
        let rows = stmt
            .query_map(params![playlist_id, live_gen], |row| {
                let cid: String = row.get(0)?;
                let epg_id: String = row.get(1)?;
                let catchup_str: String = row.get(2)?;
                let catchup_days: i32 = row.get(3)?;
                let has_catchup =
                    CatchupMode::from_db_str(&catchup_str) != CatchupMode::None && catchup_days > 0;
                Ok((
                    epg_id,
                    ChannelEpgTarget {
                        channel_id: cid,
                        has_catchup,
                    },
                ))
            })
            .map_err(map_sqlite_err)?;

        for item in rows {
            let (epg_id, target) = item.map_err(map_sqlite_err)?;
            let trimmed = epg_id.trim();
            if trimmed.is_empty() {
                continue;
            }
            exact
                .entry(trimmed.to_string())
                .or_default()
                .push(target.clone());
            lower
                .entry(trimmed.to_ascii_lowercase())
                .or_default()
                .push(target);
        }

        Ok((epg_gen + 1, exact, lower))
    })?;

    // Purge any leftover staging rows for next_gen before streaming.
    engine.with_writer(|conn| {
        conn.execute(
            "DELETE FROM epg_programs WHERE playlist_id = ?1 AND active_gen = ?2;",
            params![playlist_id, next_gen],
        )
        .map_err(map_sqlite_err)?;
        Ok(())
    })?;

    let mut matched_count: u32 = 0;

    let stream_result = stream_xmltv_reader(reader, 2_000, |batch| {
        let inserted = insert_epg_batch(
            engine,
            playlist_id,
            next_gen,
            &exact_map,
            &lower_map,
            &batch,
        )?;
        matched_count = matched_count.saturating_add(inserted);
        Ok(())
    });

    if let Err(err) = stream_result {
        // Roll back only staging next_gen rows; prior active_gen remains untouched.
        let _ = engine.with_writer(|conn| {
            conn.execute(
                "DELETE FROM epg_programs WHERE playlist_id = ?1 AND active_gen = ?2;",
                params![playlist_id, next_gen],
            )
            .map_err(map_sqlite_err)?;
            Ok(())
        });
        return Err(err);
    }

    let now = now_epoch_secs();
    engine.with_writer(|conn| {
        let tx = conn.transaction().map_err(map_sqlite_err)?;
        tx.execute(
            "UPDATE playlists SET epg_active_gen = ?1, last_epg_refreshed_at = ?2 WHERE id = ?3;",
            params![next_gen, now, playlist_id],
        )
        .map_err(map_sqlite_err)?;

        tx.execute(
            "DELETE FROM epg_programs WHERE playlist_id = ?1 AND active_gen != ?2;",
            params![playlist_id, next_gen],
        )
        .map_err(map_sqlite_err)?;

        tx.execute(
            "DELETE FROM catalog_fts WHERE playlist_id = ?1 AND kind = 'EPG';",
            [playlist_id],
        )
        .map_err(map_sqlite_err)?;

        tx.execute(
            "INSERT INTO catalog_fts (item_id, playlist_id, kind, category_id, title, subtitle)
             SELECT ep.id, ep.playlist_id, 'EPG', COALESCE(lc.category_id, ''), ep.title, lc.name
             FROM epg_programs ep
             JOIN live_channels lc ON lc.id = ep.channel_id
             WHERE ep.playlist_id = ?1 AND ep.active_gen = ?2;",
            params![playlist_id, next_gen],
        )
        .map_err(map_sqlite_err)?;

        tx.commit().map_err(map_sqlite_err)?;
        Ok(())
    })?;

    Ok(matched_count)
}

fn insert_epg_batch(
    engine: &TiviEngine,
    playlist_id: &str,
    next_gen: i64,
    exact_map: &HashMap<String, Vec<ChannelEpgTarget>>,
    lower_map: &HashMap<String, Vec<ChannelEpgTarget>>,
    batch: &[ParsedEpgProgram],
) -> Result<u32, TiviError> {
    if batch.is_empty() {
        return Ok(0);
    }

    engine.with_writer(|conn| {
        let tx = conn.transaction().map_err(map_sqlite_err)?;
        let mut inserted: u32 = 0;
        {
            let mut stmt = tx
                .prepare_cached(
                    "INSERT INTO epg_programs
                     (id, playlist_id, channel_id, epg_channel_id, title, description, category, start_ts, end_ts, has_catchup, active_gen)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)
                     ON CONFLICT(id) DO UPDATE SET
                       title = excluded.title,
                       description = excluded.description,
                       category = excluded.category,
                       end_ts = excluded.end_ts,
                       has_catchup = excluded.has_catchup,
                       active_gen = excluded.active_gen;",
                )
                .map_err(map_sqlite_err)?;

            for prog in batch {
                let targets = exact_map
                    .get(&prog.epg_channel_id)
                    .or_else(|| lower_map.get(&prog.epg_channel_id.to_ascii_lowercase()));
                let Some(channels) = targets else {
                    continue;
                };
                for target in channels {
                    let id = deterministic_id(
                        playlist_id,
                        "epg",
                        &format!("{}:{}:{}", target.channel_id, prog.start_ts, next_gen),
                    );
                    stmt.execute(params![
                        id,
                        playlist_id,
                        target.channel_id,
                        prog.epg_channel_id,
                        prog.title,
                        prog.description,
                        prog.category,
                        prog.start_ts,
                        prog.end_ts,
                        i64::from(target.has_catchup),
                        next_gen,
                    ])
                    .map_err(map_sqlite_err)?;
                    inserted = inserted.saturating_add(1);
                }
            }
        }
        tx.commit().map_err(map_sqlite_err)?;
        Ok(inserted)
    })
}

pub fn query_epg_window(
    conn: &Connection,
    channel_ids: &[String],
    start_ts: i64,
    end_ts: i64,
) -> Result<Vec<EpgChannelWindow>, TiviError> {
    if channel_ids.is_empty() || end_ts <= start_ts {
        return Ok(Vec::new());
    }

    let mut ch_stmt = conn
        .prepare_cached(
            "SELECT lc.id, lc.playlist_id, lc.provider_stream_id, lc.category_id, lc.category_name,
                    lc.name, lc.stream_number, lc.logo_url, lc.epg_channel_id, lc.catchup_mode,
                    lc.catchup_days, CASE WHEN f.stream_id IS NOT NULL THEN 1 ELSE 0 END AS is_fav,
                    lc.is_hidden, lc.sort_order
             FROM live_channels lc
             JOIN playlists p ON p.id = lc.playlist_id
             LEFT JOIN favorites f ON f.stream_id = lc.id AND f.kind = 'LIVE'
             WHERE lc.id = ?1 AND lc.active_gen = p.live_active_gen;",
        )
        .map_err(map_sqlite_err)?;

    let mut prog_stmt = conn
        .prepare_cached(
            "SELECT ep.id, ep.channel_id, ep.epg_channel_id, ep.title, ep.description, ep.category,
                    ep.start_ts + (p.epg_offset_minutes * 60) AS adj_start,
                    ep.end_ts + (p.epg_offset_minutes * 60) AS adj_end,
                    ep.has_catchup
             FROM epg_programs ep
             JOIN playlists p ON p.id = ep.playlist_id
             WHERE ep.channel_id = ?1
               AND ep.active_gen = p.epg_active_gen
               AND (ep.end_ts + (p.epg_offset_minutes * 60)) > ?2
               AND (ep.start_ts + (p.epg_offset_minutes * 60)) < ?3
             ORDER BY adj_start ASC;",
        )
        .map_err(map_sqlite_err)?;

    let mut out = Vec::with_capacity(channel_ids.len());
    for cid in channel_ids {
        let Some(channel): Option<LiveChannel> = ch_stmt
            .query_row([cid], row_to_live_channel)
            .optional()
            .map_err(map_sqlite_err)?
        else {
            continue;
        };

        let rows = prog_stmt
            .query_map(params![cid, start_ts, end_ts], |row| {
                Ok(EpgProgram {
                    id: row.get(0)?,
                    channel_id: row.get(1)?,
                    epg_channel_id: row.get(2)?,
                    title: row.get(3)?,
                    description: row.get(4)?,
                    category: row.get(5)?,
                    start_ts: row.get(6)?,
                    end_ts: row.get(7)?,
                    has_catchup: row.get::<_, i64>(8)? != 0,
                })
            })
            .map_err(map_sqlite_err)?;

        let mut programs = Vec::new();
        for r in rows {
            programs.push(r.map_err(map_sqlite_err)?);
        }
        out.push(EpgChannelWindow { channel, programs });
    }

    Ok(out)
}

pub fn get_now_next(
    conn: &Connection,
    channel_ids: &[String],
    now_ts: i64,
) -> Result<Vec<ChannelNowNext>, TiviError> {
    if channel_ids.is_empty() {
        return Ok(Vec::new());
    }

    let mut now_stmt = conn
        .prepare_cached(
            "SELECT ep.id, ep.channel_id, ep.epg_channel_id, ep.title, ep.description, ep.category,
                    ep.start_ts + (p.epg_offset_minutes * 60) AS adj_start,
                    ep.end_ts + (p.epg_offset_minutes * 60) AS adj_end,
                    ep.has_catchup
             FROM epg_programs ep
             JOIN playlists p ON p.id = ep.playlist_id
             WHERE ep.channel_id = ?1
               AND ep.active_gen = p.epg_active_gen
               AND (ep.start_ts + (p.epg_offset_minutes * 60)) <= ?2
               AND (ep.end_ts + (p.epg_offset_minutes * 60)) > ?2
             ORDER BY adj_start ASC
             LIMIT 1;",
        )
        .map_err(map_sqlite_err)?;

    let mut next_stmt = conn
        .prepare_cached(
            "SELECT ep.id, ep.channel_id, ep.epg_channel_id, ep.title, ep.description, ep.category,
                    ep.start_ts + (p.epg_offset_minutes * 60) AS adj_start,
                    ep.end_ts + (p.epg_offset_minutes * 60) AS adj_end,
                    ep.has_catchup
             FROM epg_programs ep
             JOIN playlists p ON p.id = ep.playlist_id
             WHERE ep.channel_id = ?1
               AND ep.active_gen = p.epg_active_gen
               AND (ep.start_ts + (p.epg_offset_minutes * 60)) > ?2
             ORDER BY adj_start ASC
             LIMIT 1;",
        )
        .map_err(map_sqlite_err)?;

    let mut out = Vec::with_capacity(channel_ids.len());
    for cid in channel_ids {
        let now_prog = now_stmt
            .query_row(params![cid, now_ts], row_to_epg_program)
            .optional()
            .map_err(map_sqlite_err)?;
        let next_anchor = now_prog.as_ref().map(|p| p.start_ts).unwrap_or(now_ts);
        let next_prog = next_stmt
            .query_row(params![cid, next_anchor], row_to_epg_program)
            .optional()
            .map_err(map_sqlite_err)?;

        out.push(ChannelNowNext {
            channel_id: cid.clone(),
            now: now_prog,
            next: next_prog,
        });
    }

    Ok(out)
}

fn row_to_epg_program(row: &rusqlite::Row<'_>) -> rusqlite::Result<EpgProgram> {
    Ok(EpgProgram {
        id: row.get(0)?,
        channel_id: row.get(1)?,
        epg_channel_id: row.get(2)?,
        title: row.get(3)?,
        description: row.get(4)?,
        category: row.get(5)?,
        start_ts: row.get(6)?,
        end_ts: row.get(7)?,
        has_catchup: row.get::<_, i64>(8)? != 0,
    })
}
