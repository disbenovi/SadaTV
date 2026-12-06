#![deny(clippy::unwrap_used)]
#![deny(clippy::expect_used)]

pub mod models;
pub mod parsers;
pub mod storage;
pub mod vault;

use std::path::Path;
use std::sync::Mutex;

use rusqlite::{Connection, OptionalExtension};
use zeroize::Zeroizing;

use crate::models::{
    AppSettings, BackupSummary, CategoryItem, ChannelNowNext, ContinueWatchingItem, CustomGroup,
    DownloadMediaKind, DownloadPlanAction, DownloadStatus, DownloadSyncRule, DownloadTaskItem,
    DvrJob, DvrScheduleResult, DvrStatus, EpgChannelWindow, LiveChannel, PlaylistInput,
    PlaylistSummary, RecentChannelItem, RefreshSummary, ResolvedPlaybackSource, SearchResults,
    SearchScope, StreamKind, VirtualChannel, VirtualChannelEntry, VirtualChannelItemInput,
    VirtualNowPlaying, VodMovie, VodSeries, VodSeriesDetail, VodSortOrder,
};
use crate::storage::schema::{
    map_sqlite_err, open_reader_connection, open_writer_connection, run_migrations,
};
use crate::storage::{backup, catalog_repo, epg_repo, groups_repo, planner};
use crate::vault::{MASTER_KEY_LEN, Vault};

uniffi::setup_scaffolding!();

const MAX_ERROR_LEN: usize = 200;

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum TiviError {
    #[error("Network request failed (HTTP {status_code})")]
    HttpStatus { status_code: u16 },
    #[error("Network connection error: {reason}")]
    Network { reason: String },
    #[error("Cleartext HTTP is disabled for this playlist")]
    CleartextBlocked,
    #[error("Invalid playlist or EPG format: {reason}")]
    Parse { reason: String },
    #[error("Payload exceeds safety limit")]
    PayloadTooLarge,
    #[error("Storage error: {reason}")]
    Storage { reason: String },
    #[error("Vault decryption failed")]
    Crypto,
    #[error("Authentication or PIN verification failed")]
    Unauthorized,
    #[error("Resource not found")]
    NotFound,
    #[error("Invalid input: {reason}")]
    InvalidInput { reason: String },
}

/// Sanitizes error strings so URLs, credentials, tokens, and MAC addresses never leak into UI,
/// notifications, or logs, and bounds output length to <= 200 characters.
pub fn sanitize_error_text(raw: &str) -> String {
    let mut step1 = redact_urls(raw);
    step1 = redact_userinfo_tokens(&step1);
    let step2 = redact_kv_secrets(&step1);
    let collapsed = collapse_whitespace(step2.trim());
    let final_text = if collapsed.is_empty() {
        "Unexpected error".to_string()
    } else {
        collapsed
    };
    truncate_chars(&final_text, MAX_ERROR_LEN)
}

fn redact_urls(input: &str) -> String {
    let lower = input.to_ascii_lowercase();
    let schemes = ["https://", "http://", "rtsps://", "rtsp://", "rtmp://"];
    let mut out = String::with_capacity(input.len());
    let mut idx = 0usize;

    while idx < input.len() {
        let mut matched_len = None;
        for scheme in schemes {
            if lower[idx..].starts_with(scheme) {
                matched_len = Some(scheme.len());
                break;
            }
        }

        if let Some(scheme_len) = matched_len {
            out.push_str("[redacted-url]");
            let mut end = idx + scheme_len;
            while end < input.len() {
                let Some(ch) = input[end..].chars().next() else {
                    break;
                };
                if ch.is_whitespace()
                    || matches!(ch, '\'' | '"' | ')' | ']' | '>' | ',' | '\r' | '\n')
                {
                    break;
                }
                end += ch.len_utf8();
            }
            idx = end;
        } else if let Some(ch) = input[idx..].chars().next() {
            out.push(ch);
            idx += ch.len_utf8();
        } else {
            break;
        }
    }

    out
}

fn redact_userinfo_tokens(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for (i, token) in input.split(' ').enumerate() {
        if i > 0 {
            out.push(' ');
        }
        if let Some((before_at, after_at)) = token.split_once('@')
            && before_at.contains(':')
            && !before_at.is_empty()
            && !after_at.is_empty()
        {
            out.push_str("[redacted-auth]@");
            out.push_str(after_at);
        } else {
            out.push_str(token);
        }
    }
    out
}

fn redact_kv_secrets(input: &str) -> String {
    const SECRET_KEYS: &[&str] = &[
        "username",
        "password",
        "pass",
        "pwd",
        "access_token",
        "token",
        "auth",
        "api_key",
        "key",
        "mac",
        "sid",
    ];

    let lower = input.to_ascii_lowercase();
    let mut out = String::with_capacity(input.len());
    let mut idx = 0usize;

    while idx < input.len() {
        let at_boundary = idx == 0
            || !input[..idx]
                .chars()
                .next_back()
                .is_some_and(|c| c.is_ascii_alphanumeric() || c == '_');

        let mut matched_key: Option<&str> = None;
        if at_boundary {
            for &key in SECRET_KEYS {
                if lower[idx..].starts_with(key) {
                    let after = &lower[idx + key.len()..];
                    if after.starts_with('=') {
                        matched_key = Some(key);
                        break;
                    }
                }
            }
        }

        if let Some(key) = matched_key {
            out.push_str(key);
            out.push_str("=[redacted]");
            let mut end = idx + key.len() + 1;
            while end < input.len() {
                let Some(ch) = input[end..].chars().next() else {
                    break;
                };
                if ch.is_whitespace()
                    || matches!(
                        ch,
                        '&' | ';' | ',' | '\'' | '"' | ')' | ']' | '>' | '\r' | '\n'
                    )
                {
                    break;
                }
                end += ch.len_utf8();
            }
            idx = end;
        } else if let Some(ch) = input[idx..].chars().next() {
            out.push(ch);
            idx += ch.len_utf8();
        } else {
            break;
        }
    }

    out
}

fn collapse_whitespace(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut prev_ws = false;
    for ch in input.chars() {
        if ch.is_whitespace() {
            if !prev_ws {
                out.push(' ');
                prev_ws = true;
            }
        } else {
            out.push(ch);
            prev_ws = false;
        }
    }
    out
}

fn truncate_chars(input: &str, max_chars: usize) -> String {
    if input.chars().count() <= max_chars {
        return input.to_string();
    }
    let keep = max_chars.saturating_sub(3);
    let mut out: String = input.chars().take(keep).collect();
    out.push_str("...");
    out
}

/// Core local-first IPTV & VOD engine exported to Kotlin via UniFFI.
#[derive(uniffi::Object)]
pub struct TiviEngine {
    db_path: String,
    writer: Mutex<Connection>,
    vault: Vault,
    runtime: tokio::runtime::Runtime,
}

#[uniffi::export]
impl TiviEngine {
    /// Opens or initializes the SQLite WAL database and verifies the 32-byte vault master key.
    #[uniffi::constructor]
    pub fn new(db_path: String, master_key: Vec<u8>) -> Result<Self, TiviError> {
        let master_key = Zeroizing::new(master_key);
        if db_path.trim().is_empty() {
            return Err(TiviError::InvalidInput {
                reason: "Database path cannot be empty".to_string(),
            });
        }
        if master_key.len() != MASTER_KEY_LEN {
            return Err(TiviError::InvalidInput {
                reason: format!("Master key must be {MASTER_KEY_LEN} bytes"),
            });
        }

        let vault = Vault::from_slice(&master_key)?;

        if db_path != ":memory:"
            && let Some(parent) = Path::new(&db_path).parent()
            && !parent.as_os_str().is_empty()
        {
            std::fs::create_dir_all(parent).map_err(|err| TiviError::Storage {
                reason: sanitize_error_text(&err.to_string()),
            })?;
        }

        let conn = open_writer_connection(&db_path)?;
        run_migrations(&conn)?;
        verify_or_init_key_check(&conn, &vault)?;

        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|err| TiviError::Network {
                reason: sanitize_error_text(&err.to_string()),
            })?;

        Ok(Self {
            db_path,
            writer: Mutex::new(conn),
            vault,
            runtime,
        })
    }

    // ========================================================================
    // Playlists & Ingestion
    // ========================================================================

    pub fn upsert_playlist(&self, input: PlaylistInput) -> Result<PlaylistSummary, TiviError> {
        self.with_writer(|conn| catalog_repo::upsert_playlist(conn, &self.vault, input))
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_playlist_metadata(
        &self,
        playlist_id: String,
        name: String,
        custom_epg_url: Option<String>,
        user_agent: Option<String>,
        epg_offset_minutes: i32,
        allow_cleartext_http: bool,
        enabled: bool,
    ) -> Result<PlaylistSummary, TiviError> {
        self.with_writer(|conn| {
            catalog_repo::update_playlist_metadata(
                conn,
                &self.vault,
                &playlist_id,
                &name,
                custom_epg_url,
                user_agent,
                epg_offset_minutes,
                allow_cleartext_http,
                enabled,
            )
        })
    }

    pub fn list_playlists(&self) -> Result<Vec<PlaylistSummary>, TiviError> {
        self.with_reader(catalog_repo::list_playlists)
    }

    pub fn delete_playlist(&self, playlist_id: String) -> Result<Vec<String>, TiviError> {
        self.with_writer(|conn| catalog_repo::delete_playlist(conn, &playlist_id))
    }

    pub fn set_playlist_enabled(
        &self,
        playlist_id: String,
        enabled: bool,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| catalog_repo::set_playlist_enabled(conn, &playlist_id, enabled))
    }

    pub fn refresh_playlist(&self, playlist_id: String) -> Result<RefreshSummary, TiviError> {
        catalog_repo::refresh_playlist(self, &playlist_id)
    }

    pub fn refresh_epg(&self, playlist_id: String) -> Result<RefreshSummary, TiviError> {
        epg_repo::refresh_epg(self, &playlist_id)
    }

    pub fn import_m3u_text(
        &self,
        playlist_id: String,
        m3u_content: String,
    ) -> Result<RefreshSummary, TiviError> {
        catalog_repo::import_m3u_text(self, &playlist_id, &m3u_content)
    }

    pub fn import_m3u_file(
        &self,
        playlist_id: String,
        file_path: String,
    ) -> Result<RefreshSummary, TiviError> {
        catalog_repo::import_m3u_file(self, &playlist_id, &file_path)
    }

    pub fn import_xmltv_bytes(
        &self,
        playlist_id: String,
        xml_or_gz_bytes: Vec<u8>,
    ) -> Result<u32, TiviError> {
        epg_repo::import_xmltv_bytes(self, &playlist_id, &xml_or_gz_bytes)
    }

    pub fn import_xmltv_file(
        &self,
        playlist_id: String,
        file_path: String,
    ) -> Result<u32, TiviError> {
        epg_repo::import_xmltv_file(self, &playlist_id, &file_path)
    }

    // ========================================================================
    // Categories, Channels & Playback URL Resolution
    // ========================================================================

    pub fn list_categories(
        &self,
        playlist_id: Option<String>,
        kind: StreamKind,
        include_hidden: bool,
    ) -> Result<Vec<CategoryItem>, TiviError> {
        self.with_reader(|conn| {
            catalog_repo::list_categories(conn, playlist_id.as_deref(), kind, include_hidden)
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn query_live_channels(
        &self,
        playlist_id: Option<String>,
        category_id: Option<String>,
        custom_group_id: Option<String>,
        include_hidden: bool,
        query: Option<String>,
        limit: u32,
        offset: u32,
    ) -> Result<Vec<LiveChannel>, TiviError> {
        self.with_reader(|conn| {
            catalog_repo::query_live_channels(
                conn,
                playlist_id.as_deref(),
                category_id.as_deref(),
                custom_group_id.as_deref(),
                include_hidden,
                query.as_deref(),
                limit,
                offset,
            )
        })
    }

    pub fn resolve_playback_source(
        &self,
        stream_id: String,
        kind: StreamKind,
        include_hidden: bool,
    ) -> Result<ResolvedPlaybackSource, TiviError> {
        catalog_repo::resolve_playback_source(self, &stream_id, kind, include_hidden)
    }

    pub fn resolve_catchup_source(
        &self,
        channel_id: String,
        start_ts: i64,
        end_ts: i64,
        include_hidden: bool,
    ) -> Result<ResolvedPlaybackSource, TiviError> {
        catalog_repo::resolve_catchup_source(self, &channel_id, start_ts, end_ts, include_hidden)
    }

    // ========================================================================
    // EPG
    // ========================================================================

    pub fn query_epg_window(
        &self,
        channel_ids: Vec<String>,
        start_ts: i64,
        end_ts: i64,
    ) -> Result<Vec<EpgChannelWindow>, TiviError> {
        self.with_reader(|conn| epg_repo::query_epg_window(conn, &channel_ids, start_ts, end_ts))
    }

    pub fn get_now_next(
        &self,
        channel_ids: Vec<String>,
        now_ts: i64,
    ) -> Result<Vec<ChannelNowNext>, TiviError> {
        self.with_reader(|conn| epg_repo::get_now_next(conn, &channel_ids, now_ts))
    }

    // ========================================================================
    // VOD
    // ========================================================================

    pub fn query_vod_movies(
        &self,
        playlist_id: Option<String>,
        category_id: Option<String>,
        include_hidden: bool,
        sort: VodSortOrder,
        limit: u32,
        offset: u32,
    ) -> Result<Vec<VodMovie>, TiviError> {
        self.with_reader(|conn| {
            catalog_repo::query_vod_movies(
                conn,
                playlist_id.as_deref(),
                category_id.as_deref(),
                include_hidden,
                sort,
                limit,
                offset,
            )
        })
    }

    pub fn query_vod_series(
        &self,
        playlist_id: Option<String>,
        category_id: Option<String>,
        include_hidden: bool,
        sort: VodSortOrder,
        limit: u32,
        offset: u32,
    ) -> Result<Vec<VodSeries>, TiviError> {
        self.with_reader(|conn| {
            catalog_repo::query_vod_series(
                conn,
                playlist_id.as_deref(),
                category_id.as_deref(),
                include_hidden,
                sort,
                limit,
                offset,
            )
        })
    }

    pub fn get_vod_movie_detail(
        &self,
        movie_id: String,
        fetch_remote: bool,
    ) -> Result<VodMovie, TiviError> {
        catalog_repo::get_vod_movie_detail(self, &movie_id, fetch_remote)
    }

    pub fn get_vod_series_detail(
        &self,
        series_id: String,
        fetch_remote: bool,
    ) -> Result<VodSeriesDetail, TiviError> {
        catalog_repo::get_vod_series_detail(self, &series_id, fetch_remote)
    }

    // ========================================================================
    // Search (FTS5)
    // ========================================================================

    pub fn search(
        &self,
        query: String,
        scope: SearchScope,
        include_hidden: bool,
        now_ts: i64,
        limit_per_group: u32,
    ) -> Result<SearchResults, TiviError> {
        self.with_reader(|conn| {
            catalog_repo::search(conn, &query, scope, include_hidden, now_ts, limit_per_group)
        })
    }

    // ========================================================================
    // Favorites & History
    // ========================================================================

    pub fn set_favorite(
        &self,
        playlist_id: String,
        stream_id: String,
        kind: StreamKind,
        is_favorite: bool,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| {
            catalog_repo::set_favorite(conn, &playlist_id, &stream_id, kind, is_favorite)
        })
    }

    pub fn list_favorite_channels(
        &self,
        include_hidden: bool,
    ) -> Result<Vec<LiveChannel>, TiviError> {
        self.with_reader(|conn| catalog_repo::list_favorite_channels(conn, include_hidden))
    }

    pub fn record_watch_progress(
        &self,
        playlist_id: String,
        stream_id: String,
        kind: StreamKind,
        position_ms: i64,
        duration_ms: i64,
        now_ts: i64,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| {
            catalog_repo::record_watch_progress(
                conn,
                &playlist_id,
                &stream_id,
                kind,
                position_ms,
                duration_ms,
                now_ts,
            )
        })
    }

    pub fn list_continue_watching(
        &self,
        include_hidden: bool,
        limit: u32,
    ) -> Result<Vec<ContinueWatchingItem>, TiviError> {
        self.with_reader(|conn| catalog_repo::list_continue_watching(conn, include_hidden, limit))
    }

    pub fn list_recent_live_channels(
        &self,
        include_hidden: bool,
        now_ts: i64,
        limit: u32,
    ) -> Result<Vec<RecentChannelItem>, TiviError> {
        self.with_reader(|conn| {
            catalog_repo::list_recent_live_channels(conn, include_hidden, now_ts, limit)
        })
    }

    // ========================================================================
    // Custom Groups, Reorder, Visibility & PIN Lock
    // ========================================================================

    pub fn create_custom_group(&self, name: String) -> Result<CustomGroup, TiviError> {
        self.with_writer(|conn| groups_repo::create_custom_group(conn, &name))
    }

    pub fn rename_custom_group(&self, group_id: String, name: String) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::rename_custom_group(conn, &group_id, &name))
    }

    pub fn delete_custom_group(&self, group_id: String) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::delete_custom_group(conn, &group_id))
    }

    pub fn list_custom_groups(&self, include_hidden: bool) -> Result<Vec<CustomGroup>, TiviError> {
        self.with_reader(|conn| groups_repo::list_custom_groups(conn, include_hidden))
    }

    pub fn set_custom_group_channels(
        &self,
        group_id: String,
        channel_ids: Vec<String>,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| {
            groups_repo::set_custom_group_channels(conn, &group_id, &channel_ids)
        })
    }

    pub fn reorder_category_channels(
        &self,
        category_id: String,
        ordered_channel_ids: Vec<String>,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| {
            groups_repo::reorder_category_channels(conn, &category_id, &ordered_channel_ids)
        })
    }

    pub fn set_category_visibility(
        &self,
        category_id: String,
        is_hidden: bool,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::set_category_visibility(conn, &category_id, is_hidden))
    }

    pub fn set_category_lock(&self, category_id: String, is_locked: bool) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::set_category_lock(conn, &category_id, is_locked))
    }

    pub fn set_channel_hidden(&self, channel_id: String, is_hidden: bool) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::set_channel_hidden(conn, &channel_id, is_hidden))
    }

    pub fn has_pin_configured(&self) -> Result<bool, TiviError> {
        self.with_reader(groups_repo::has_pin_configured)
    }

    pub fn set_pin(&self, pin: String) -> Result<(), TiviError> {
        let pin = Zeroizing::new(pin);
        self.with_writer(|conn| groups_repo::set_pin(conn, &pin))
    }

    pub fn change_pin(
        &self,
        old_pin: Option<String>,
        new_pin: String,
        biometric_authorized: bool,
    ) -> Result<(), TiviError> {
        let old_pin = old_pin.map(Zeroizing::new);
        let new_pin = Zeroizing::new(new_pin);
        self.with_writer(|conn| {
            groups_repo::change_pin(
                conn,
                old_pin.as_deref().map(String::as_str),
                &new_pin,
                biometric_authorized,
            )
        })
    }

    pub fn clear_pin(
        &self,
        old_pin: Option<String>,
        biometric_authorized: bool,
    ) -> Result<(), TiviError> {
        let old_pin = old_pin.map(Zeroizing::new);
        self.with_writer(|conn| {
            groups_repo::clear_pin(
                conn,
                old_pin.as_deref().map(String::as_str),
                biometric_authorized,
            )
        })
    }

    pub fn verify_pin(&self, pin: String) -> Result<bool, TiviError> {
        let pin = Zeroizing::new(pin);
        self.with_reader(|conn| groups_repo::verify_pin(conn, &pin))
    }

    // ========================================================================
    // Virtual 24/7 Channels
    // ========================================================================

    pub fn create_virtual_channel(
        &self,
        name: String,
        logo_url: Option<String>,
        epoch_start_ts: i64,
        items: Vec<VirtualChannelItemInput>,
    ) -> Result<VirtualChannel, TiviError> {
        self.with_writer(|conn| {
            groups_repo::create_virtual_channel(
                conn,
                &name,
                logo_url.as_deref(),
                epoch_start_ts,
                &items,
            )
        })
    }

    pub fn list_virtual_channels(&self) -> Result<Vec<VirtualChannel>, TiviError> {
        self.with_reader(groups_repo::list_virtual_channels)
    }

    pub fn list_virtual_channel_entries(
        &self,
        virtual_channel_id: String,
    ) -> Result<Vec<VirtualChannelEntry>, TiviError> {
        self.with_reader(|conn| {
            groups_repo::list_virtual_channel_entries(conn, &virtual_channel_id)
        })
    }

    pub fn delete_virtual_channel(&self, virtual_channel_id: String) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::delete_virtual_channel(conn, &virtual_channel_id))
    }

    pub fn resolve_virtual_channel_now(
        &self,
        virtual_channel_id: String,
        now_ts: i64,
    ) -> Result<VirtualNowPlaying, TiviError> {
        self.with_reader(|conn| {
            groups_repo::resolve_virtual_channel_now(conn, &virtual_channel_id, now_ts)
        })
    }

    // ========================================================================
    // Downloads & Sync Planner
    // ========================================================================

    pub fn enqueue_download(
        &self,
        playlist_id: String,
        stream_id: String,
        kind: DownloadMediaKind,
    ) -> Result<DownloadTaskItem, TiviError> {
        self.with_writer(|conn| planner::enqueue_download(conn, &playlist_id, &stream_id, kind))
    }

    #[allow(clippy::too_many_arguments)]
    pub fn update_download_progress(
        &self,
        task_id: String,
        status: DownloadStatus,
        bytes_downloaded: i64,
        total_bytes: Option<i64>,
        local_uri: Option<String>,
        error_reason: Option<String>,
        now_ts: i64,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| {
            planner::update_download_progress(
                conn,
                &task_id,
                status,
                bytes_downloaded,
                total_bytes,
                local_uri.as_deref(),
                error_reason.as_deref(),
                now_ts,
            )
        })
    }

    pub fn delete_download(&self, task_id: String) -> Result<Option<String>, TiviError> {
        self.with_writer(|conn| planner::delete_download(conn, &task_id))
    }

    pub fn list_downloads(&self) -> Result<Vec<DownloadTaskItem>, TiviError> {
        self.with_reader(planner::list_downloads)
    }

    pub fn get_local_media_uri(
        &self,
        stream_id: String,
        kind: StreamKind,
    ) -> Result<Option<String>, TiviError> {
        self.with_reader(|conn| planner::get_local_media_uri(conn, &stream_id, kind))
    }

    pub fn upsert_download_sync_rule(&self, rule: DownloadSyncRule) -> Result<(), TiviError> {
        self.with_writer(|conn| planner::upsert_download_sync_rule(conn, &rule))
    }

    pub fn list_download_sync_rules(&self) -> Result<Vec<DownloadSyncRule>, TiviError> {
        self.with_reader(planner::list_download_sync_rules)
    }

    pub fn compute_download_sync_plan(&self) -> Result<Vec<DownloadPlanAction>, TiviError> {
        self.with_reader(planner::compute_download_sync_plan)
    }

    // ========================================================================
    // DVR Jobs & Startup Reconciliation
    // ========================================================================

    pub fn schedule_dvr_recording(
        &self,
        channel_id: String,
        program_id: Option<String>,
        title: String,
        start_ts: i64,
        end_ts: i64,
        now_ts: i64,
    ) -> Result<DvrScheduleResult, TiviError> {
        self.with_writer(|conn| {
            planner::schedule_dvr_recording(
                conn,
                &channel_id,
                program_id.as_deref(),
                &title,
                start_ts,
                end_ts,
                now_ts,
            )
        })
    }

    pub fn start_instant_dvr(
        &self,
        channel_id: String,
        title: String,
        now_ts: i64,
        max_duration_secs: i64,
    ) -> Result<DvrScheduleResult, TiviError> {
        self.with_writer(|conn| {
            planner::start_instant_dvr(conn, &channel_id, &title, now_ts, max_duration_secs)
        })
    }

    pub fn update_dvr_status(
        &self,
        job_id: String,
        status: DvrStatus,
        bytes_recorded: i64,
        local_uri: Option<String>,
        error_reason: Option<String>,
    ) -> Result<(), TiviError> {
        self.with_writer(|conn| {
            planner::update_dvr_status(
                conn,
                &job_id,
                status,
                bytes_recorded,
                local_uri.as_deref(),
                error_reason.as_deref(),
            )
        })
    }

    pub fn cancel_dvr_job(&self, job_id: String) -> Result<(), TiviError> {
        self.with_writer(|conn| planner::cancel_dvr_job(conn, &job_id))
    }

    pub fn delete_dvr_job(&self, job_id: String) -> Result<Option<String>, TiviError> {
        self.with_writer(|conn| planner::delete_dvr_job(conn, &job_id))
    }

    pub fn list_dvr_jobs(&self) -> Result<Vec<DvrJob>, TiviError> {
        self.with_reader(planner::list_dvr_jobs)
    }

    pub fn list_pending_dvr_alarms(&self, now_ts: i64) -> Result<Vec<DvrJob>, TiviError> {
        self.with_reader(|conn| planner::list_pending_dvr_alarms(conn, now_ts))
    }

    pub fn reconcile_interrupted_jobs(&self, now_ts: i64) -> Result<(), TiviError> {
        self.with_writer(|conn| planner::reconcile_interrupted_jobs(conn, now_ts))
    }

    // ========================================================================
    // App Settings & Encrypted Backup (.tivibackup)
    // ========================================================================

    pub fn get_app_settings(&self) -> Result<AppSettings, TiviError> {
        self.with_reader(groups_repo::get_app_settings)
    }

    pub fn update_app_settings(&self, settings: AppSettings) -> Result<(), TiviError> {
        self.with_writer(|conn| groups_repo::update_app_settings(conn, &settings))
    }

    pub fn export_backup(&self, passphrase: String, now_ts: i64) -> Result<Vec<u8>, TiviError> {
        let passphrase = Zeroizing::new(passphrase);
        self.with_reader(|conn| backup::export_backup(conn, &self.vault, &passphrase, now_ts))
    }

    pub fn import_backup(
        &self,
        passphrase: String,
        payload: Vec<u8>,
    ) -> Result<BackupSummary, TiviError> {
        let passphrase = Zeroizing::new(passphrase);
        self.with_writer(|conn| backup::import_backup(conn, &self.vault, &passphrase, &payload))
    }
}

impl TiviEngine {
    pub fn db_path(&self) -> &str {
        &self.db_path
    }

    pub fn vault(&self) -> &Vault {
        &self.vault
    }

    pub fn runtime(&self) -> &tokio::runtime::Runtime {
        &self.runtime
    }

    pub fn with_writer<T>(
        &self,
        f: impl FnOnce(&mut Connection) -> Result<T, TiviError>,
    ) -> Result<T, TiviError> {
        let mut guard = self.writer.lock().map_err(|_| TiviError::Storage {
            reason: "Database writer lock poisoned".to_string(),
        })?;
        f(&mut guard)
    }

    pub fn with_reader<T>(
        &self,
        f: impl FnOnce(&Connection) -> Result<T, TiviError>,
    ) -> Result<T, TiviError> {
        if self.db_path == ":memory:" {
            let guard = self.writer.lock().map_err(|_| TiviError::Storage {
                reason: "Database reader lock poisoned".to_string(),
            })?;
            return f(&guard);
        }
        let conn = open_reader_connection(&self.db_path)?;
        f(&conn)
    }
}

fn verify_or_init_key_check(conn: &Connection, vault: &Vault) -> Result<(), TiviError> {
    let existing: Option<Vec<u8>> = conn
        .query_row(
            "SELECT value FROM vault_meta WHERE key = 'key_check';",
            [],
            |row| row.get(0),
        )
        .optional()
        .map_err(map_sqlite_err)?;

    match existing {
        Some(blob) => vault.verify_key_check(&blob),
        None => {
            let token = vault.create_key_check()?;
            conn.execute(
                "INSERT INTO vault_meta (key, value) VALUES ('key_check', ?1);",
                [token],
            )
            .map_err(map_sqlite_err)?;
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn sanitize_error_text_redacts_urls_and_credentials_and_bounds_length() {
        let raw = "Request failed for https://alice:s3cr3t@iptv.example.com:8443/get.php?username=alice&password=hunter2 with token=tok_abc mac=00:1A:79:11:22:33 pass=p1 pwd=p2 auth=a1 key=k1 sid=s1";
        let sanitized = sanitize_error_text(raw);

        assert!(!sanitized.contains("https://"));
        assert!(!sanitized.contains("iptv.example.com"));
        assert!(!sanitized.contains("alice"));
        assert!(!sanitized.contains("s3cr3t"));
        assert!(!sanitized.contains("hunter2"));
        assert!(!sanitized.contains("tok_abc"));
        assert!(!sanitized.contains("00:1A:79:11:22:33"));
        assert!(sanitized.contains("[redacted-url]"));
        assert!(sanitized.contains("token=[redacted]"));
        assert!(sanitized.contains("mac=[redacted]"));
        assert!(sanitized.contains("pass=[redacted]"));
        assert!(sanitized.contains("pwd=[redacted]"));
        assert!(sanitized.contains("auth=[redacted]"));
        assert!(sanitized.contains("key=[redacted]"));
        assert!(sanitized.contains("sid=[redacted]"));
        assert!(sanitized.chars().count() <= MAX_ERROR_LEN);

        let long_raw = "x".repeat(350);
        let truncated = sanitize_error_text(&long_raw);
        assert_eq!(truncated.chars().count(), MAX_ERROR_LEN);
        assert!(truncated.ends_with("..."));
    }

    #[test]
    fn tivi_error_display_never_exposes_raw_url_when_sanitized() {
        let err = TiviError::Network {
            reason: sanitize_error_text(
                "tcp connect to http://bob:pw@192.168.1.10:8080/live.ts?username=bob&password=pw failed",
            ),
        };
        let msg = err.to_string();
        assert!(!msg.contains("http://"));
        assert!(!msg.contains("192.168.1.10"));
        assert!(!msg.contains("bob"));
        assert!(msg.contains("[redacted-url]"));
    }

    #[test]
    fn engine_initializes_key_check_and_rejects_wrong_master_key() {
        let Ok(dir) = TempDir::new() else {
            panic!("tempdir should succeed");
        };
        let db_path = dir.path().join("nested/tivi.db");
        let db_str = db_path.to_string_lossy().to_string();

        let bad_len = TiviEngine::new(db_str.clone(), vec![1u8; 16]);
        assert!(matches!(bad_len, Err(TiviError::InvalidInput { .. })));

        let key1 = vec![0x55u8; 32];
        let Ok(engine1) = TiviEngine::new(db_str.clone(), key1.clone()) else {
            panic!("engine1 init should succeed");
        };
        assert_eq!(engine1.db_path(), db_str);
        drop(engine1);

        let key2 = vec![0x66u8; 32];
        assert!(matches!(
            TiviEngine::new(db_str.clone(), key2),
            Err(TiviError::Crypto)
        ));

        let Ok(engine_ok) = TiviEngine::new(db_str, key1) else {
            panic!("reopen with valid key should succeed");
        };
        let check_read = engine_ok.with_reader(|conn| {
            conn.query_row("SELECT COUNT(*) FROM vault_meta;", [], |r| {
                r.get::<_, i64>(0)
            })
            .map_err(map_sqlite_err)
        });
        assert_eq!(check_read.ok(), Some(1));
    }
}
