use rusqlite::{Connection, OptionalExtension, Row, params};

use crate::models::{
    DownloadMediaKind, DownloadPlanAction, DownloadStatus, DownloadSyncRule, DownloadTaskItem,
    DvrJob, DvrScheduleResult, DvrStatus, StreamKind,
};
use crate::storage::schema::map_sqlite_err;
use crate::storage::{new_uuid_hex, now_epoch_secs};
use crate::{TiviError, sanitize_error_text};

pub fn enqueue_download(
    conn: &mut Connection,
    playlist_id: &str,
    stream_id: &str,
    kind: DownloadMediaKind,
) -> Result<DownloadTaskItem, TiviError> {
    let (title, subtitle, series_id) = match kind {
        DownloadMediaKind::Movie => conn
            .query_row(
                "SELECT title, category_name, NULL FROM vod_movies WHERE id = ?1 AND playlist_id = ?2;",
                params![stream_id, playlist_id],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?, r.get::<_, Option<String>>(2)?)),
            )
            .optional()
            .map_err(map_sqlite_err)?
            .ok_or(TiviError::NotFound)?,
        DownloadMediaKind::Episode => conn
            .query_row(
                "SELECT e.title,
                        s.title || ' • S' || printf('%02d', e.season_number) || 'E' || printf('%02d', e.episode_number),
                        e.series_id
                 FROM vod_episodes e
                 JOIN vod_series s ON s.id = e.series_id
                 WHERE e.id = ?1 AND e.playlist_id = ?2;",
                params![stream_id, playlist_id],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?, r.get::<_, Option<String>>(2)?)),
            )
            .optional()
            .map_err(map_sqlite_err)?
            .ok_or(TiviError::NotFound)?,
    };

    let kind_str = kind.as_db_str();
    let existing: Option<DownloadTaskItem> = conn
        .query_row(
            "SELECT id, playlist_id, stream_id, series_id, title, subtitle, kind, status,
                    bytes_downloaded, total_bytes, local_uri, error_reason, created_at, updated_at
             FROM download_tasks
             WHERE stream_id = ?1 AND kind = ?2;",
            params![stream_id, kind_str],
            row_to_download_task,
        )
        .optional()
        .map_err(map_sqlite_err)?;

    let now = now_epoch_secs();
    if let Some(mut task) = existing {
        if matches!(
            task.status,
            DownloadStatus::Completed | DownloadStatus::Queued | DownloadStatus::Downloading
        ) {
            return Ok(task);
        }
        conn.execute(
            "UPDATE download_tasks
             SET status = 'QUEUED', error_reason = NULL, updated_at = ?1
             WHERE id = ?2;",
            params![now, task.id],
        )
        .map_err(map_sqlite_err)?;
        task.status = DownloadStatus::Queued;
        task.error_reason = None;
        task.updated_at = now;
        return Ok(task);
    }

    let id = new_uuid_hex();
    conn.execute(
        "INSERT INTO download_tasks
         (id, playlist_id, stream_id, series_id, title, subtitle, kind, status, bytes_downloaded, total_bytes, local_uri, error_reason, created_at, updated_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 'QUEUED', 0, NULL, NULL, NULL, ?8, ?8);",
        params![id, playlist_id, stream_id, series_id, title, subtitle, kind_str, now],
    )
    .map_err(map_sqlite_err)?;

    Ok(DownloadTaskItem {
        id,
        playlist_id: playlist_id.to_string(),
        stream_id: stream_id.to_string(),
        series_id,
        title,
        subtitle,
        kind,
        status: DownloadStatus::Queued,
        bytes_downloaded: 0,
        total_bytes: None,
        local_uri: None,
        error_reason: None,
        created_at: now,
        updated_at: now,
    })
}

#[allow(clippy::too_many_arguments)]
pub fn update_download_progress(
    conn: &mut Connection,
    task_id: &str,
    status: DownloadStatus,
    bytes_downloaded: i64,
    total_bytes: Option<i64>,
    local_uri: Option<&str>,
    error_reason: Option<&str>,
    now_ts: i64,
) -> Result<(), TiviError> {
    let clean_err = error_reason
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(sanitize_error_text);
    let clean_uri = local_uri
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);

    let changed = conn
        .execute(
            "UPDATE download_tasks
             SET status = ?1,
                 bytes_downloaded = ?2,
                 total_bytes = COALESCE(?3, total_bytes),
                 local_uri = COALESCE(?4, local_uri),
                 error_reason = ?5,
                 updated_at = ?6
             WHERE id = ?7;",
            params![
                status.as_db_str(),
                bytes_downloaded.max(0),
                total_bytes,
                clean_uri,
                clean_err,
                now_ts,
                task_id
            ],
        )
        .map_err(map_sqlite_err)?;

    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn delete_download(conn: &mut Connection, task_id: &str) -> Result<Option<String>, TiviError> {
    let local_uri: Option<String> = conn
        .query_row(
            "SELECT local_uri FROM download_tasks WHERE id = ?1;",
            [task_id],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    conn.execute("DELETE FROM download_tasks WHERE id = ?1;", [task_id])
        .map_err(map_sqlite_err)?;
    Ok(local_uri.filter(|s| !s.trim().is_empty()))
}

pub fn list_downloads(conn: &Connection) -> Result<Vec<DownloadTaskItem>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, playlist_id, stream_id, series_id, title, subtitle, kind, status,
                    bytes_downloaded, total_bytes, local_uri, error_reason, created_at, updated_at
             FROM download_tasks
             ORDER BY created_at DESC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], row_to_download_task)
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for item in rows {
        out.push(item.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn get_local_media_uri(
    conn: &Connection,
    stream_id: &str,
    kind: StreamKind,
) -> Result<Option<String>, TiviError> {
    if kind == StreamKind::Dvr {
        let uri: Option<String> = conn
            .query_row(
                "SELECT local_uri FROM dvr_jobs WHERE id = ?1 AND status = 'COMPLETED';",
                [stream_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(map_sqlite_err)?
            .flatten();
        return Ok(uri.filter(|s| !s.trim().is_empty()));
    }

    let dl_kind = match kind {
        StreamKind::Movie => "MOVIE",
        StreamKind::Episode => "EPISODE",
        _ => return Ok(None),
    };
    let uri: Option<String> = conn
        .query_row(
            "SELECT local_uri FROM download_tasks WHERE stream_id = ?1 AND kind = ?2 AND status = 'COMPLETED';",
            params![stream_id, dl_kind],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .flatten();
    Ok(uri.filter(|s| !s.trim().is_empty()))
}

// ============================================================================
// Series Auto-Download Sync Rules & Planner
// ============================================================================

pub fn upsert_download_sync_rule(
    conn: &mut Connection,
    rule: &DownloadSyncRule,
) -> Result<(), TiviError> {
    if rule.series_id.trim().is_empty() || rule.playlist_id.trim().is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "Series ID and playlist ID are required".to_string(),
        });
    }
    conn.execute(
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
    Ok(())
}

pub fn list_download_sync_rules(conn: &Connection) -> Result<Vec<DownloadSyncRule>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT series_id, playlist_id, series_title, enabled, keep_unwatched_count, delete_watched, wifi_only, updated_at
             FROM download_sync_rules
             ORDER BY updated_at DESC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([], |row| {
            Ok(DownloadSyncRule {
                series_id: row.get(0)?,
                playlist_id: row.get(1)?,
                series_title: row.get(2)?,
                enabled: row.get::<_, i64>(3)? != 0,
                keep_unwatched_count: row.get::<_, i64>(4)?.max(0) as u32,
                delete_watched: row.get::<_, i64>(5)? != 0,
                wifi_only: row.get::<_, i64>(6)? != 0,
                updated_at: row.get(7)?,
            })
        })
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for r in rows {
        out.push(r.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn compute_download_sync_plan(conn: &Connection) -> Result<Vec<DownloadPlanAction>, TiviError> {
    let rules = list_download_sync_rules(conn)?;
    let mut actions = Vec::new();

    let mut ep_stmt = conn
        .prepare(
            "SELECT e.id, e.title, COALESCE(wh.is_watched, 0), dt.id, dt.status
             FROM vod_episodes e
             JOIN vod_series s ON s.id = e.series_id
             JOIN playlists p ON p.id = e.playlist_id
             LEFT JOIN watch_history wh ON wh.stream_id = e.id AND wh.kind = 'EPISODE'
             LEFT JOIN download_tasks dt ON dt.stream_id = e.id AND dt.kind = 'EPISODE'
             WHERE e.series_id = ?1
               AND p.enabled = 1
               AND s.active_gen = p.vod_active_gen
               AND e.active_gen = p.vod_active_gen
             ORDER BY e.season_number ASC, e.episode_number ASC;",
        )
        .map_err(map_sqlite_err)?;

    for rule in rules {
        if !rule.enabled {
            continue;
        }

        let rows = ep_stmt
            .query_map([&rule.series_id], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, i64>(2)? != 0,
                    row.get::<_, Option<String>>(3)?,
                    row.get::<_, Option<String>>(4)?,
                ))
            })
            .map_err(map_sqlite_err)?;

        let mut unwatched_queued_or_kept: u32 = 0;

        for row_res in rows {
            let (ep_id, ep_title, is_watched, task_id, task_status) =
                row_res.map_err(map_sqlite_err)?;

            if is_watched {
                if rule.delete_watched
                    && let Some(tid) = task_id
                {
                    actions.push(DownloadPlanAction {
                        series_id: rule.series_id.clone(),
                        episode_id: ep_id,
                        playlist_id: rule.playlist_id.clone(),
                        episode_title: ep_title,
                        action_kind: "DELETE".to_string(),
                        download_task_id: Some(tid),
                    });
                }
                continue;
            }

            if unwatched_queued_or_kept < rule.keep_unwatched_count {
                unwatched_queued_or_kept += 1;
                let already_active = matches!(
                    task_status.as_deref(),
                    Some("QUEUED" | "DOWNLOADING" | "COMPLETED")
                );
                if !already_active {
                    actions.push(DownloadPlanAction {
                        series_id: rule.series_id.clone(),
                        episode_id: ep_id,
                        playlist_id: rule.playlist_id.clone(),
                        episode_title: ep_title,
                        action_kind: "QUEUE".to_string(),
                        download_task_id: task_id,
                    });
                }
            }
        }
    }

    Ok(actions)
}

// ============================================================================
// DVR Jobs & Startup Reconciliation
// ============================================================================

pub fn schedule_dvr_recording(
    conn: &mut Connection,
    channel_id: &str,
    program_id: Option<&str>,
    title: &str,
    start_ts: i64,
    end_ts: i64,
    now_ts: i64,
) -> Result<DvrScheduleResult, TiviError> {
    let trimmed_title = title.trim();
    if trimmed_title.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "DVR title cannot be empty".to_string(),
        });
    }
    if end_ts <= start_ts {
        return Err(TiviError::InvalidInput {
            reason: "DVR end time must be after start time".to_string(),
        });
    }

    let (playlist_id, channel_name): (String, String) = conn
        .query_row(
            "SELECT playlist_id, name FROM live_channels WHERE id = ?1;",
            [channel_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    let conflicts = find_dvr_conflicts(conn, start_ts, end_ts)?;
    let job = DvrJob {
        id: new_uuid_hex(),
        playlist_id,
        channel_id: channel_id.to_string(),
        channel_name,
        program_id: program_id
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string),
        title: trimmed_title.to_string(),
        start_ts,
        end_ts,
        status: DvrStatus::Scheduled,
        bytes_recorded: 0,
        local_uri: None,
        error_reason: None,
        created_at: now_ts,
    };

    insert_dvr_job(conn, &job)?;
    Ok(DvrScheduleResult { job, conflicts })
}

pub fn start_instant_dvr(
    conn: &mut Connection,
    channel_id: &str,
    title: &str,
    now_ts: i64,
    max_duration_secs: i64,
) -> Result<DvrScheduleResult, TiviError> {
    let trimmed_title = title.trim();
    if trimmed_title.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "DVR title cannot be empty".to_string(),
        });
    }
    if max_duration_secs <= 0 {
        return Err(TiviError::InvalidInput {
            reason: "DVR duration must be positive".to_string(),
        });
    }

    let (playlist_id, channel_name): (String, String) = conn
        .query_row(
            "SELECT playlist_id, name FROM live_channels WHERE id = ?1;",
            [channel_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    let end_ts = now_ts + max_duration_secs;
    let conflicts = find_dvr_conflicts(conn, now_ts, end_ts)?;
    let job = DvrJob {
        id: new_uuid_hex(),
        playlist_id,
        channel_id: channel_id.to_string(),
        channel_name,
        program_id: None,
        title: trimmed_title.to_string(),
        start_ts: now_ts,
        end_ts,
        status: DvrStatus::Recording,
        bytes_recorded: 0,
        local_uri: None,
        error_reason: None,
        created_at: now_ts,
    };

    insert_dvr_job(conn, &job)?;
    Ok(DvrScheduleResult { job, conflicts })
}

pub fn update_dvr_status(
    conn: &mut Connection,
    job_id: &str,
    status: DvrStatus,
    bytes_recorded: i64,
    local_uri: Option<&str>,
    error_reason: Option<&str>,
) -> Result<(), TiviError> {
    let clean_uri = local_uri
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string);
    let clean_err = error_reason
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(sanitize_error_text);

    let changed = conn
        .execute(
            "UPDATE dvr_jobs
             SET status = ?1,
                 bytes_recorded = ?2,
                 local_uri = COALESCE(?3, local_uri),
                 error_reason = ?4
             WHERE id = ?5;",
            params![
                status.as_db_str(),
                bytes_recorded.max(0),
                clean_uri,
                clean_err,
                job_id
            ],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn cancel_dvr_job(conn: &mut Connection, job_id: &str) -> Result<(), TiviError> {
    let changed = conn
        .execute(
            "UPDATE dvr_jobs SET status = 'CANCELLED' WHERE id = ?1;",
            [job_id],
        )
        .map_err(map_sqlite_err)?;
    if changed == 0 {
        return Err(TiviError::NotFound);
    }
    Ok(())
}

pub fn delete_dvr_job(conn: &mut Connection, job_id: &str) -> Result<Option<String>, TiviError> {
    let local_uri: Option<String> = conn
        .query_row(
            "SELECT local_uri FROM dvr_jobs WHERE id = ?1;",
            [job_id],
            |r| r.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?
        .ok_or(TiviError::NotFound)?;

    conn.execute("DELETE FROM dvr_jobs WHERE id = ?1;", [job_id])
        .map_err(map_sqlite_err)?;
    Ok(local_uri.filter(|s| !s.trim().is_empty()))
}

pub fn list_dvr_jobs(conn: &Connection) -> Result<Vec<DvrJob>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, playlist_id, channel_id, channel_name, program_id, title,
                    start_ts, end_ts, status, bytes_recorded, local_uri, error_reason, created_at
             FROM dvr_jobs
             ORDER BY start_ts DESC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt.query_map([], row_to_dvr_job).map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for item in rows {
        out.push(item.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn list_pending_dvr_alarms(conn: &Connection, now_ts: i64) -> Result<Vec<DvrJob>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, playlist_id, channel_id, channel_name, program_id, title,
                    start_ts, end_ts, status, bytes_recorded, local_uri, error_reason, created_at
             FROM dvr_jobs
             WHERE status = 'SCHEDULED' AND end_ts > ?1
             ORDER BY start_ts ASC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map([now_ts], row_to_dvr_job)
        .map_err(map_sqlite_err)?;
    let mut out = Vec::new();
    for item in rows {
        out.push(item.map_err(map_sqlite_err)?);
    }
    Ok(out)
}

pub fn reconcile_interrupted_jobs(conn: &mut Connection, now_ts: i64) -> Result<(), TiviError> {
    let tx = conn.transaction().map_err(map_sqlite_err)?;
    tx.execute(
        "UPDATE download_tasks
         SET status = 'PAUSED', updated_at = ?1
         WHERE status = 'DOWNLOADING';",
        [now_ts],
    )
    .map_err(map_sqlite_err)?;

    tx.execute(
        "UPDATE dvr_jobs
         SET status = 'COMPLETED'
         WHERE status = 'RECORDING'
           AND bytes_recorded > 0
           AND local_uri IS NOT NULL
           AND TRIM(local_uri) != '';",
        [],
    )
    .map_err(map_sqlite_err)?;

    tx.execute(
        "UPDATE dvr_jobs
         SET status = 'FAILED',
             error_reason = 'Recording interrupted by process termination'
         WHERE status = 'RECORDING';",
        [],
    )
    .map_err(map_sqlite_err)?;

    tx.commit().map_err(map_sqlite_err)?;
    Ok(())
}

fn find_dvr_conflicts(
    conn: &Connection,
    start_ts: i64,
    end_ts: i64,
) -> Result<Vec<DvrJob>, TiviError> {
    let mut stmt = conn
        .prepare(
            "SELECT id, playlist_id, channel_id, channel_name, program_id, title,
                    start_ts, end_ts, status, bytes_recorded, local_uri, error_reason, created_at
             FROM dvr_jobs
             WHERE status IN ('SCHEDULED', 'RECORDING')
               AND start_ts < ?1
               AND end_ts > ?2
             ORDER BY start_ts ASC;",
        )
        .map_err(map_sqlite_err)?;
    let rows = stmt
        .query_map(params![end_ts, start_ts], row_to_dvr_job)
        .map_err(map_sqlite_err)?;
    let mut conflicts = Vec::new();
    for r in rows {
        conflicts.push(r.map_err(map_sqlite_err)?);
    }
    Ok(conflicts)
}

fn insert_dvr_job(conn: &mut Connection, job: &DvrJob) -> Result<(), TiviError> {
    conn.execute(
        "INSERT INTO dvr_jobs
         (id, playlist_id, channel_id, channel_name, program_id, title, start_ts, end_ts, status, bytes_recorded, local_uri, error_reason, created_at)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13);",
        params![
            job.id,
            job.playlist_id,
            job.channel_id,
            job.channel_name,
            job.program_id,
            job.title,
            job.start_ts,
            job.end_ts,
            job.status.as_db_str(),
            job.bytes_recorded,
            job.local_uri,
            job.error_reason,
            job.created_at,
        ],
    )
    .map_err(map_sqlite_err)?;
    Ok(())
}

fn row_to_download_task(row: &Row<'_>) -> rusqlite::Result<DownloadTaskItem> {
    let kind_raw: String = row.get(6)?;
    let kind = match kind_raw.as_str() {
        "EPISODE" => DownloadMediaKind::Episode,
        _ => DownloadMediaKind::Movie,
    };
    let status_raw: String = row.get(7)?;
    let status = match status_raw.as_str() {
        "DOWNLOADING" => DownloadStatus::Downloading,
        "PAUSED" => DownloadStatus::Paused,
        "COMPLETED" => DownloadStatus::Completed,
        "FAILED" => DownloadStatus::Failed,
        _ => DownloadStatus::Queued,
    };
    Ok(DownloadTaskItem {
        id: row.get(0)?,
        playlist_id: row.get(1)?,
        stream_id: row.get(2)?,
        series_id: row.get(3)?,
        title: row.get(4)?,
        subtitle: row.get(5)?,
        kind,
        status,
        bytes_downloaded: row.get(8)?,
        total_bytes: row.get(9)?,
        local_uri: row.get(10)?,
        error_reason: row.get(11)?,
        created_at: row.get(12)?,
        updated_at: row.get(13)?,
    })
}

fn row_to_dvr_job(row: &Row<'_>) -> rusqlite::Result<DvrJob> {
    let status_raw: String = row.get(8)?;
    let status = match status_raw.as_str() {
        "RECORDING" => DvrStatus::Recording,
        "COMPLETED" => DvrStatus::Completed,
        "FAILED" => DvrStatus::Failed,
        "CANCELLED" => DvrStatus::Cancelled,
        _ => DvrStatus::Scheduled,
    };
    Ok(DvrJob {
        id: row.get(0)?,
        playlist_id: row.get(1)?,
        channel_id: row.get(2)?,
        channel_name: row.get(3)?,
        program_id: row.get(4)?,
        title: row.get(5)?,
        start_ts: row.get(6)?,
        end_ts: row.get(7)?,
        status,
        bytes_recorded: row.get(9)?,
        local_uri: row.get(10)?,
        error_reason: row.get(11)?,
        created_at: row.get(12)?,
    })
}
