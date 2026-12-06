use rusqlite::{Connection, OptionalExtension, params};

use crate::models::{
    AppSettings, CustomGroup, StreamKind, VirtualChannel, VirtualChannelEntry,
    VirtualChannelItemInput, VirtualNowPlaying,
};
use crate::storage::new_uuid_hex;
use crate::storage::schema::map_sqlite_err;
use crate::vault::{hash_pin, verify_pin as vault_verify_pin};
use crate::{TiviError, sanitize_error_text};

const APP_SETTINGS_KEY: &str = "app_settings_v1";
const PIN_HASH_META_KEY: &str = "pin_hash";

pub fn create_custom_group(conn: &mut Connection, name: &str) -> Result<CustomGroup, TiviError> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Custom group name cannot be empty".to_string(),
        });
    }

    let id = new_uuid_hex();
    let max_order: i32 = conn
        .query_row(
            "SELECT COALESCE(MAX(sort_order), 0) FROM custom_groups;",
            [],
            |r| r.get(0),
        )
        .map_err(map_sqlite_err)?;
    let sort_order = max_order + 1;

    conn.execute(
        "INSERT INTO custom_groups (id, name, sort_order, is_hidden, is_locked)
         VALUES (?1, ?2, ?3, 0, 0);",
        params![id, trimmed, sort_order],
    )
    .map_err(map_sqlite_err)?;

    Ok(CustomGroup {
        id,
        name: trimmed.to_string(),
        sort_order,
        channel_count: 0,
        is_hidden: false,
        is_locked: false,
    })
}

pub fn rename_custom_group(
    conn: &mut Connection,
    group_id: &str,
    name: &str,
) -> Result<(), TiviError> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Custom group name cannot be empty".to_string(),
        });
    }
    let changed = conn
        .execute(
            "UPDATE custom_groups SET name = ?1 WHERE id = ?2;",
            params![trimmed, group_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn delete_custom_group(conn: &mut Connection, group_id: &str) -> Result<(), TiviError> {
    let changed = conn
        .execute("DELETE FROM custom_groups WHERE id = ?1;", [group_id])
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn list_custom_groups(
    conn: &Connection,
    include_hidden: bool,
) -> Result<Vec<CustomGroup>, TiviError> {
    let sql = if include_hidden {
        "SELECT cg.id, cg.name, cg.sort_order,
                (SELECT COUNT(*) FROM custom_group_channels cgc
                 JOIN live_channels lc ON lc.id = cgc.channel_id
                 JOIN playlists p ON p.id = lc.playlist_id
                 WHERE cgc.group_id = cg.id AND p.enabled = 1 AND lc.active_gen = p.live_active_gen) AS cnt,
                cg.is_hidden, cg.is_locked
         FROM custom_groups cg
         ORDER BY cg.sort_order ASC, cg.name ASC;"
    } else {
        "SELECT cg.id, cg.name, cg.sort_order,
                (SELECT COUNT(*) FROM custom_group_channels cgc
                 JOIN live_channels lc ON lc.id = cgc.channel_id
                 JOIN playlists p ON p.id = lc.playlist_id
                 LEFT JOIN categories cat ON cat.id = lc.category_id
                 WHERE cgc.group_id = cg.id AND p.enabled = 1 AND lc.active_gen = p.live_active_gen
                   AND lc.is_hidden = 0 AND COALESCE(cat.is_hidden, 0) = 0 AND COALESCE(cat.is_locked, 0) = 0) AS cnt,
                cg.is_hidden, cg.is_locked
         FROM custom_groups cg
         WHERE cg.is_hidden = 0 AND cg.is_locked = 0
         ORDER BY cg.sort_order ASC, cg.name ASC;"
    };

    let mut stmt = conn.prepare(sql).map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(CustomGroup {
                id: row.get(0)?,
                name: row.get(1)?,
                sort_order: row.get(2)?,
                channel_count: row.get::<_, i64>(3)?.max(0) as u32,
                is_hidden: row.get::<_, i64>(4)? != 0,
                is_locked: row.get::<_, i64>(5)? != 0,
            })
        })
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for item in rows {
        out.push(item.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn set_custom_group_channels(
    conn: &mut Connection,
    group_id: &str,
    channel_ids: &[String],
) -> Result<(), TiviError> {
    let exists: bool = conn
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM custom_groups WHERE id = ?1);",
            [group_id],
            |r| r.get(0),
        )
        .map_err(map_sqlite_err)?;
    if !exists {
        return Err(TiviError::NotFound);
    }

    let tx = conn.transaction().map_err(map_sqlite_err)?;
    tx.execute(
        "DELETE FROM custom_group_channels WHERE group_id = ?1;",
        [group_id],
    )
    .map_err(map_sqlite_err)?;

    {
        let mut insert_stmt = tx
            .prepare(
                "INSERT OR IGNORE INTO custom_group_channels (group_id, channel_id, sort_order)
                 SELECT ?1, id, ?3 FROM live_channels WHERE id = ?2;",
            )
            .map_err(map_sqlite_err)?;
        for (idx, cid) in channel_ids.iter().enumerate() {
            insert_stmt
                .execute(params![group_id, cid, (idx as i32) + 1])
                .map_err(map_sqlite_err)?;
        }
    }

    tx.commit().map_err(map_sqlite_err)?;
    Ok(())
}

pub fn reorder_category_channels(
    conn: &mut Connection,
    category_id: &str,
    ordered_channel_ids: &[String],
) -> Result<(), TiviError> {
    let exists: bool = conn
        .query_row(
            "SELECT EXISTS(SELECT 1 FROM categories WHERE id = ?1);",
            [category_id],
            |r| r.get(0),
        )
        .map_err(map_sqlite_err)?;
    if !exists {
        return Err(TiviError::NotFound);
    }

    let tx = conn.transaction().map_err(map_sqlite_err)?;
    {
        let mut stmt = tx
            .prepare("UPDATE live_channels SET sort_order = ?1 WHERE id = ?2 AND category_id = ?3;")
            .map_err(map_sqlite_err)?;
        for (idx, ch_id) in ordered_channel_ids.iter().enumerate() {
            stmt.execute(params![(idx as i32) + 1, ch_id, category_id])
                .map_err(map_sqlite_err)?;
        }
    }
    tx.commit().map_err(map_sqlite_err)?;
    Ok(())
}

pub fn set_category_visibility(
    conn: &mut Connection,
    category_id: &str,
    is_hidden: bool,
) -> Result<(), TiviError> {
    let changed = conn
        .execute(
            "UPDATE categories SET is_hidden = ?1 WHERE id = ?2;",
            params![i64::from(is_hidden), category_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn set_category_lock(
    conn: &mut Connection,
    category_id: &str,
    is_locked: bool,
) -> Result<(), TiviError> {
    let changed = conn
        .execute(
            "UPDATE categories SET is_locked = ?1 WHERE id = ?2;",
            params![i64::from(is_locked), category_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn set_channel_hidden(
    conn: &mut Connection,
    channel_id: &str,
    is_hidden: bool,
) -> Result<(), TiviError> {
    let changed = conn
        .execute(
            "UPDATE live_channels SET is_hidden = ?1 WHERE id = ?2;",
            params![i64::from(is_hidden), channel_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

// ============================================================================
// Parental / Privacy PIN Management (PBKDF2-HMAC-SHA256)
// ============================================================================

pub fn has_pin_configured(conn: &Connection) -> Result<bool, TiviError> {
    let row: Option<Vec<u8>> = conn
        .query_row(
            "SELECT value FROM vault_meta WHERE key = ?1;",
            [PIN_HASH_META_KEY],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?;
    Ok(row.is_some())
}

pub fn set_pin(conn: &mut Connection, pin: &str) -> Result<(), TiviError> {
    if has_pin_configured(conn)? {
        return Err(TiviError::Unauthorized);
    }
    let hashed = hash_pin(pin)?;
    conn.execute(
        "INSERT INTO vault_meta (key, value) VALUES (?1, ?2);",
        params![PIN_HASH_META_KEY, hashed],
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

pub fn change_pin(
    conn: &mut Connection,
    old_pin: Option<&str>,
    new_pin: &str,
    biometric_authorized: bool,
) -> Result<(), TiviError> {
    authorize_pin_mutation(conn, old_pin, biometric_authorized)?;
    let hashed = hash_pin(new_pin)?;
    conn.execute(
        "INSERT INTO vault_meta (key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value;",
        params![PIN_HASH_META_KEY, hashed],
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

pub fn clear_pin(
    conn: &mut Connection,
    old_pin: Option<&str>,
    biometric_authorized: bool,
) -> Result<(), TiviError> {
    authorize_pin_mutation(conn, old_pin, biometric_authorized)?;
    conn.execute(
        "DELETE FROM vault_meta WHERE key = ?1;",
        [PIN_HASH_META_KEY],
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

pub fn verify_pin(conn: &Connection, pin: &str) -> Result<bool, TiviError> {
    let Some(stored): Option<Vec<u8>> = conn
        .query_row(
            "SELECT value FROM vault_meta WHERE key = ?1;",
            [PIN_HASH_META_KEY],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?
    else {
        return Ok(false);
    };
    vault_verify_pin(pin, &stored)
}

fn authorize_pin_mutation(
    conn: &Connection,
    old_pin: Option<&str>,
    biometric_authorized: bool,
) -> Result<(), TiviError> {
    let Some(stored): Option<Vec<u8>> = conn
        .query_row(
            "SELECT value FROM vault_meta WHERE key = ?1;",
            [PIN_HASH_META_KEY],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?
    else {
        return Ok(());
    };

    if biometric_authorized {
        return Ok(());
    }
    let Some(candidate) = old_pin else {
        return Err(TiviError::Unauthorized);
    };
    if vault_verify_pin(candidate, &stored)? {
        Ok(())
    } else {
        Err(TiviError::Unauthorized)
    }
}

// ============================================================================
// Virtual 24/7 Channels
// ============================================================================

pub fn create_virtual_channel(
    conn: &mut Connection,
    name: &str,
    logo_url: Option<&str>,
    epoch_start_ts: i64,
    items: &[VirtualChannelItemInput],
) -> Result<VirtualChannel, TiviError> {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Virtual channel name cannot be empty".to_string(),
        });
    }
    if items.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Virtual channel requires at least one item".to_string(),
        });
    }

    let vc_id = new_uuid_hex();
    let mut resolved_entries: Vec<VirtualChannelEntry> = Vec::with_capacity(items.len());
    let mut total_duration_secs: i64 = 0;

    for (idx, item) in items.iter().enumerate() {
        let (title, duration_secs) = resolve_virtual_item_meta(conn, &item.stream_id, item.kind)?;
        total_duration_secs = total_duration_secs.saturating_add(duration_secs);
        resolved_entries.push(VirtualChannelEntry {
            id: new_uuid_hex(),
            virtual_channel_id: vc_id.clone(),
            stream_id: item.stream_id.clone(),
            kind: item.kind,
            title,
            duration_secs,
            sort_order: (idx as i32) + 1,
        });
    }

    let clean_logo = logo_url
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    let tx = conn.transaction().map_err(map_sqlite_err)?;
    tx.execute(
        "INSERT INTO virtual_channels (id, name, logo_url, epoch_start_ts, total_duration_secs)
         VALUES (?1, ?2, ?3, ?4, ?5);",
        params![
            vc_id,
            trimmed,
            clean_logo,
            epoch_start_ts,
            total_duration_secs
        ],
    )
    .map_err(map_sqlite_err)?;

    {
        let mut stmt = tx
            .prepare(
                "INSERT INTO virtual_channel_entries
                 (id, virtual_channel_id, stream_id, kind, title, duration_secs, sort_order)
                 VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7);",
            )
            .map_err(map_sqlite_err)?;
        for entry in &resolved_entries {
            stmt.execute(params![
                entry.id,
                entry.virtual_channel_id,
                entry.stream_id,
                entry.kind.as_db_str(),
                entry.title,
                entry.duration_secs,
                entry.sort_order,
            ])
            .map_err(map_sqlite_err)?;
        }
    }
    tx.commit().map_err(map_sqlite_err)?;

    Ok(VirtualChannel {
        id: vc_id,
        name: trimmed.to_string(),
        logo_url: clean_logo,
        epoch_start_ts,
        total_duration_secs,
        item_count: resolved_entries.len() as u32,
    })
}

fn resolve_virtual_item_meta(
    conn: &Connection,
    stream_id: &str,
    kind: StreamKind,
) -> Result<(String, i64), TiviError> {
    let res: Option<(String, Option<i64>)> = match kind {
        StreamKind::Movie => conn
            .query_row(
                "SELECT title, duration_secs FROM vod_movies WHERE id = ?1;",
                [stream_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(map_sqlite_err)?,
        StreamKind::Episode => conn
            .query_row(
                "SELECT title, duration_secs FROM vod_episodes WHERE id = ?1;",
                [stream_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(map_sqlite_err)?,
        StreamKind::Live => conn
            .query_row(
                "SELECT name, NULL FROM live_channels WHERE id = ?1;",
                [stream_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(map_sqlite_err)?,
        _ => {
            return Err(TiviError::InvalidInput {
                reason: "Unsupported stream kind for virtual channel".to_string(),
            });
        }
    };

    let Some((title, dur_opt)) = res else {
        return Err(TiviError::NotFound);
    };
    let default_dur = match kind {
        StreamKind::Movie => 5_400,
        StreamKind::Episode => 2_700,
        _ => 1_800,
    };
    let duration_secs = dur_opt.filter(|&d| d > 0).unwrap_or(default_dur);
    Ok((title, duration_secs))
}

pub fn list_virtual_channels(conn: &Connection) -> Result<Vec<VirtualChannel>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT vc.id, vc.name, vc.logo_url, vc.epoch_start_ts, vc.total_duration_secs,
                    (SELECT COUNT(*) FROM virtual_channel_entries vce WHERE vce.virtual_channel_id = vc.id)
             FROM virtual_channels vc
             ORDER BY vc.name ASC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(VirtualChannel {
                id: row.get(0)?,
                name: row.get(1)?,
                logo_url: row.get(2)?,
                epoch_start_ts: row.get(3)?,
                total_duration_secs: row.get(4)?,
                item_count: row.get::<_, i64>(5)?.max(0) as u32,
            })
        })
        .map_err(map_sqlite_err)?;

    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn list_virtual_channel_entries(
    conn: &Connection,
    virtual_channel_id: &str,
) -> Result<Vec<VirtualChannelEntry>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, virtual_channel_id, stream_id, kind, title, duration_secs, sort_order
             FROM virtual_channel_entries
             WHERE virtual_channel_id = ?1
             ORDER BY sort_order ASC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([virtual_channel_id], |row| {
            let kind_str: String = row.get(3)?;
            let kind = StreamKind::from_db_str(&kind_str).unwrap_or(StreamKind::Movie);
            Ok(VirtualChannelEntry {
                id: row.get(0)?,
                virtual_channel_id: row.get(1)?,
                stream_id: row.get(2)?,
                kind,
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

pub fn delete_virtual_channel(
    conn: &mut Connection,
    virtual_channel_id: &str,
) -> Result<(), TiviError> {
    let changed = conn
        .execute(
            "DELETE FROM virtual_channels WHERE id = ?1;",
            [virtual_channel_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn resolve_virtual_channel_now(
    conn: &Connection,
    virtual_channel_id: &str,
    now_ts: i64,
) -> Result<VirtualNowPlaying, TiviError> {
    let (epoch_start_ts, total_duration_secs): (i64, i64) = conn
        .query_row(
            "SELECT epoch_start_ts, total_duration_secs FROM virtual_channels WHERE id = ?1;",
            [virtual_channel_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    let entries = list_virtual_channel_entries(conn, virtual_channel_id)?;
    if entries.is_empty() || total_duration_secs <= 0 {
        return Err(TiviError::NotFound);
    }

    let loop_pos = (now_ts - epoch_start_ts).rem_euclid(total_duration_secs);
    let mut acc: i64 = 0;

    for (idx, entry) in entries.iter().enumerate() {
        let dur = entry.duration_secs.max(1);
        if acc + dur > loop_pos {
            let offset_secs = loop_pos - acc;
            let remaining_secs = dur - offset_secs;
            let next_entry = if entries.len() > 1 {
                Some(entries[(idx + 1) % entries.len()].clone())
            } else {
                Some(entry.clone())
            };
            return Ok(VirtualNowPlaying {
                virtual_channel_id: virtual_channel_id.to_string(),
                entry: entry.clone(),
                seek_offset_ms: offset_secs * 1_000,
                ends_at_ts: now_ts + remaining_secs,
                next_entry,
            });
        }
        acc += dur;
    }

    let first = entries[0].clone();
    Ok(VirtualNowPlaying {
        virtual_channel_id: virtual_channel_id.to_string(),
        seek_offset_ms: 0,
        ends_at_ts: now_ts + first.duration_secs.max(1),
        next_entry: entries.get(1).cloned().or_else(|| Some(first.clone())),
        entry: first,
    })
}

// ============================================================================
// App Settings
// ============================================================================

pub fn get_app_settings(conn: &Connection) -> Result<AppSettings, TiviError> {
    let raw: Option<String> = conn
        .query_row(
            "SELECT value FROM app_settings WHERE key = ?1;",
            [APP_SETTINGS_KEY],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?;

    match raw {
        Some(json) => serde_json::from_str(&json).map_err(|err| TiviError::Storage {
            reason: sanitize_error_text(&err.to_string()),
        }),
        None => Ok(AppSettings::default()),
    }
}

pub fn update_app_settings(conn: &mut Connection, settings: &AppSettings) -> Result<(), TiviError> {
    if settings.storage_reserve_bytes < 0
        || settings.dvr_max_duration_secs <= 0
        || settings.buffer_min_ms <= 0
        || settings.buffer_max_ms < settings.buffer_min_ms
    {
        return Err(TiviError::InvalidInput {
            reason: "Invalid app settings values".to_string(),
        });
    }
    let json = serde_json::to_string(settings).map_err(|err| TiviError::Storage {
        reason: sanitize_error_text(&err.to_string()),
    })?;
    conn.execute(
        "INSERT INTO app_settings (key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value;",
        params![APP_SETTINGS_KEY, json],
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}
