use serde::{Deserialize, Serialize};
use zeroize::{Zeroize, ZeroizeOnDrop};

// ============================================================================
// UniFFI Shared Enums
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum PlaylistKind {
    M3u,
    Xtream,
    Stalker,
}

impl PlaylistKind {
    pub fn as_db_str(self) -> &'static str {
        match self {
            Self::M3u => "M3U",
            Self::Xtream => "XTREAM",
            Self::Stalker => "STALKER",
        }
    }

    pub fn from_db_str(raw: &str) -> Option<Self> {
        match raw {
            "M3U" => Some(Self::M3u),
            "XTREAM" => Some(Self::Xtream),
            "STALKER" => Some(Self::Stalker),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, uniffi::Enum)]
pub enum StreamKind {
    Live,
    Movie,
    Series,
    Episode,
    VirtualChannel,
    Catchup,
    Dvr,
}

impl StreamKind {
    pub fn as_db_str(self) -> &'static str {
        match self {
            Self::Live => "LIVE",
            Self::Movie => "MOVIE",
            Self::Series => "SERIES",
            Self::Episode => "EPISODE",
            Self::VirtualChannel => "VIRTUAL_CHANNEL",
            Self::Catchup => "CATCHUP",
            Self::Dvr => "DVR",
        }
    }

    pub fn from_db_str(raw: &str) -> Option<Self> {
        match raw {
            "LIVE" => Some(Self::Live),
            "MOVIE" => Some(Self::Movie),
            "SERIES" => Some(Self::Series),
            "EPISODE" => Some(Self::Episode),
            "VIRTUAL_CHANNEL" => Some(Self::VirtualChannel),
            "CATCHUP" => Some(Self::Catchup),
            "DVR" => Some(Self::Dvr),
            _ => None,
        }
    }
}

#[derive(
    Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize, uniffi::Enum,
)]
pub enum CatchupMode {
    #[default]
    None,
    Default,
    Append,
    Shift,
    Flussonic,
    Xtream,
}

impl CatchupMode {
    pub fn as_db_str(self) -> &'static str {
        match self {
            Self::None => "NONE",
            Self::Default => "DEFAULT",
            Self::Append => "APPEND",
            Self::Shift => "SHIFT",
            Self::Flussonic => "FLUSSONIC",
            Self::Xtream => "XTREAM",
        }
    }

    pub fn from_db_str(raw: &str) -> Self {
        match raw.to_ascii_uppercase().as_str() {
            "DEFAULT" => Self::Default,
            "APPEND" => Self::Append,
            "SHIFT" => Self::Shift,
            "FLUSSONIC" | "FLUSSONIC-HLS" | "FLUSSONIC-TS" | "FS" => Self::Flussonic,
            "XTREAM" | "XC" => Self::Xtream,
            _ => Self::None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum VodSortOrder {
    Default,
    TitleAsc,
    TitleDesc,
    AddedDesc,
    RatingDesc,
    YearDesc,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum SearchScope {
    All,
    Live,
    Epg,
    Movie,
    Series,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum DownloadMediaKind {
    Movie,
    Episode,
}

impl DownloadMediaKind {
    pub fn as_db_str(self) -> &'static str {
        match self {
            Self::Movie => "MOVIE",
            Self::Episode => "EPISODE",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum DownloadStatus {
    Queued,
    Downloading,
    Paused,
    Completed,
    Failed,
}

impl DownloadStatus {
    pub fn as_db_str(self) -> &'static str {
        match self {
            Self::Queued => "QUEUED",
            Self::Downloading => "DOWNLOADING",
            Self::Paused => "PAUSED",
            Self::Completed => "COMPLETED",
            Self::Failed => "FAILED",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, uniffi::Enum)]
pub enum DvrStatus {
    Scheduled,
    Recording,
    Completed,
    Failed,
    Cancelled,
}

impl DvrStatus {
    pub fn as_db_str(self) -> &'static str {
        match self {
            Self::Scheduled => "SCHEDULED",
            Self::Recording => "RECORDING",
            Self::Completed => "COMPLETED",
            Self::Failed => "FAILED",
            Self::Cancelled => "CANCELLED",
        }
    }
}

// ============================================================================
// UniFFI Shared Records
// ============================================================================

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct PlaylistInput {
    pub id: Option<String>,
    pub name: String,
    pub kind: PlaylistKind,
    pub server_url: String,
    pub username: Option<String>,
    pub password: Option<String>,
    pub stalker_mac: Option<String>,
    pub custom_epg_url: Option<String>,
    pub user_agent: Option<String>,
    pub epg_offset_minutes: i32,
    pub allow_cleartext_http: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct PlaylistSummary {
    pub id: String,
    pub name: String,
    pub kind: PlaylistKind,
    pub server_host: String,
    pub has_custom_epg: bool,
    pub user_agent: Option<String>,
    pub epg_offset_minutes: i32,
    pub allow_cleartext_http: bool,
    pub live_count: u32,
    pub movie_count: u32,
    pub series_count: u32,
    pub last_refreshed_at: Option<i64>,
    pub last_epg_refreshed_at: Option<i64>,
    pub enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct RefreshSummary {
    pub playlist_id: String,
    pub live_count: u32,
    pub movie_count: u32,
    pub series_count: u32,
    pub epg_program_count: u32,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct CategoryItem {
    pub id: String,
    pub playlist_id: String,
    pub kind: StreamKind,
    pub name: String,
    pub item_count: u32,
    pub sort_order: i32,
    pub is_hidden: bool,
    pub is_locked: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct LiveChannel {
    pub id: String,
    pub playlist_id: String,
    pub provider_stream_id: String,
    pub category_id: Option<String>,
    pub category_name: String,
    pub name: String,
    pub stream_number: Option<i32>,
    pub logo_url: Option<String>,
    pub epg_channel_id: Option<String>,
    pub catchup_mode: CatchupMode,
    pub catchup_days: i32,
    pub is_favorite: bool,
    pub is_hidden: bool,
    pub sort_order: i32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct ResolvedPlaybackSource {
    pub stream_id: String,
    pub playlist_id: String,
    pub kind: StreamKind,
    pub title: String,
    pub uri: String,
    pub is_local_offline: bool,
    pub offline_cache_key: Option<String>,
    pub user_agent: Option<String>,
    pub headers_json: Option<String>,
    pub allow_cleartext_http: bool,
    pub resume_position_ms: i64,
    pub duration_ms: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct EpgProgram {
    pub id: String,
    pub channel_id: String,
    pub epg_channel_id: String,
    pub title: String,
    pub description: Option<String>,
    pub category: Option<String>,
    pub start_ts: i64,
    pub end_ts: i64,
    pub has_catchup: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct ChannelNowNext {
    pub channel_id: String,
    pub now: Option<EpgProgram>,
    pub next: Option<EpgProgram>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct EpgChannelWindow {
    pub channel: LiveChannel,
    pub programs: Vec<EpgProgram>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VodMovie {
    pub id: String,
    pub playlist_id: String,
    pub provider_stream_id: String,
    pub category_id: Option<String>,
    pub category_name: String,
    pub title: String,
    pub poster_url: Option<String>,
    pub backdrop_url: Option<String>,
    pub plot: Option<String>,
    pub cast: Option<String>,
    pub genre: Option<String>,
    pub year: Option<i32>,
    pub rating: Option<f64>,
    pub duration_secs: Option<i64>,
    pub container_extension: Option<String>,
    pub is_favorite: bool,
    pub resume_position_ms: i64,
    pub duration_ms: i64,
    pub is_watched: bool,
    pub is_downloaded: bool,
    pub added_at: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VodSeries {
    pub id: String,
    pub playlist_id: String,
    pub provider_series_id: String,
    pub category_id: Option<String>,
    pub category_name: String,
    pub title: String,
    pub poster_url: Option<String>,
    pub backdrop_url: Option<String>,
    pub plot: Option<String>,
    pub cast: Option<String>,
    pub genre: Option<String>,
    pub year: Option<i32>,
    pub rating: Option<f64>,
    pub is_favorite: bool,
    pub added_at: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VodEpisode {
    pub id: String,
    pub series_id: String,
    pub playlist_id: String,
    pub provider_episode_id: String,
    pub season_number: i32,
    pub episode_number: i32,
    pub title: String,
    pub plot: Option<String>,
    pub still_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub container_extension: Option<String>,
    pub resume_position_ms: i64,
    pub duration_ms: i64,
    pub is_watched: bool,
    pub is_downloaded: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VodSeriesDetail {
    pub series: VodSeries,
    pub episodes: Vec<VodEpisode>,
    pub sync_rule: Option<DownloadSyncRule>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct SearchHit {
    pub id: String,
    pub playlist_id: String,
    pub kind: StreamKind,
    pub title: String,
    pub subtitle: Option<String>,
    pub artwork_url: Option<String>,
    pub channel_id: Option<String>,
    pub start_ts: Option<i64>,
    pub end_ts: Option<i64>,
    pub rank: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct SearchResults {
    pub live_hits: Vec<SearchHit>,
    pub epg_hits: Vec<SearchHit>,
    pub movie_hits: Vec<SearchHit>,
    pub series_hits: Vec<SearchHit>,
    pub elapsed_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct ContinueWatchingItem {
    pub stream_id: String,
    pub playlist_id: String,
    pub kind: StreamKind,
    pub title: String,
    pub subtitle: Option<String>,
    pub artwork_url: Option<String>,
    pub series_id: Option<String>,
    pub position_ms: i64,
    pub duration_ms: i64,
    pub last_watched_at: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct RecentChannelItem {
    pub channel: LiveChannel,
    pub last_watched_at: i64,
    pub now_program: Option<EpgProgram>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct CustomGroup {
    pub id: String,
    pub name: String,
    pub sort_order: i32,
    pub channel_count: u32,
    pub is_hidden: bool,
    pub is_locked: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VirtualChannelItemInput {
    pub stream_id: String,
    pub kind: StreamKind,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VirtualChannel {
    pub id: String,
    pub name: String,
    pub logo_url: Option<String>,
    pub epoch_start_ts: i64,
    pub total_duration_secs: i64,
    pub item_count: u32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VirtualChannelEntry {
    pub id: String,
    pub virtual_channel_id: String,
    pub stream_id: String,
    pub kind: StreamKind,
    pub title: String,
    pub duration_secs: i64,
    pub sort_order: i32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct VirtualNowPlaying {
    pub virtual_channel_id: String,
    pub entry: VirtualChannelEntry,
    pub seek_offset_ms: i64,
    pub ends_at_ts: i64,
    pub next_entry: Option<VirtualChannelEntry>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DownloadTaskItem {
    pub id: String,
    pub playlist_id: String,
    pub stream_id: String,
    pub series_id: Option<String>,
    pub title: String,
    pub subtitle: Option<String>,
    pub kind: DownloadMediaKind,
    pub status: DownloadStatus,
    pub bytes_downloaded: i64,
    pub total_bytes: Option<i64>,
    pub local_uri: Option<String>,
    pub error_reason: Option<String>,
    pub created_at: i64,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DownloadSyncRule {
    pub series_id: String,
    pub playlist_id: String,
    pub series_title: String,
    pub enabled: bool,
    pub keep_unwatched_count: u32,
    pub delete_watched: bool,
    pub wifi_only: bool,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DownloadPlanAction {
    pub series_id: String,
    pub episode_id: String,
    pub playlist_id: String,
    pub episode_title: String,
    pub action_kind: String,
    pub download_task_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DvrJob {
    pub id: String,
    pub playlist_id: String,
    pub channel_id: String,
    pub channel_name: String,
    pub program_id: Option<String>,
    pub title: String,
    pub start_ts: i64,
    pub end_ts: i64,
    pub status: DvrStatus,
    pub bytes_recorded: i64,
    pub local_uri: Option<String>,
    pub error_reason: Option<String>,
    pub created_at: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct DvrScheduleResult {
    pub job: DvrJob,
    pub conflicts: Vec<DvrJob>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct BackupSummary {
    pub version: u32,
    pub exported_at: i64,
    pub playlist_count: u32,
    pub custom_group_count: u32,
    pub virtual_channel_count: u32,
    pub favorite_count: u32,
    pub history_count: u32,
    pub sync_rule_count: u32,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize, uniffi::Record)]
pub struct AppSettings {
    pub amoled_black: bool,
    pub storage_reserve_bytes: i64,
    pub dvr_max_duration_secs: i64,
    pub buffer_min_ms: i32,
    pub buffer_max_ms: i32,
    pub biometric_lock_enabled: bool,
    pub eq_preset: String,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            amoled_black: false,
            storage_reserve_bytes: 2_147_483_648,
            dvr_max_duration_secs: 14_400,
            buffer_min_ms: 15_000,
            buffer_max_ms: 50_000,
            biometric_lock_enabled: false,
            eq_preset: "Flat".to_string(),
        }
    }
}

// ============================================================================
// Internal Vault & Parser DTOs (not exported over UniFFI)
// ============================================================================

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize, Zeroize, ZeroizeOnDrop)]
pub struct StoredCredentials {
    pub server_url: String,
    pub username: Option<String>,
    pub password: Option<String>,
    pub stalker_mac: Option<String>,
    pub custom_epg_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedCategory {
    pub id: String,
    pub provider_category_id: String,
    pub kind: StreamKind,
    pub name: String,
    pub sort_order: i32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedLiveChannel {
    pub id: String,
    pub provider_stream_id: String,
    pub category_id: Option<String>,
    pub category_name: String,
    pub name: String,
    pub stream_number: Option<i32>,
    pub logo_url: Option<String>,
    pub epg_channel_id: Option<String>,
    pub stream_url: String,
    pub catchup_mode: CatchupMode,
    pub catchup_source: Option<String>,
    pub catchup_days: i32,
    pub sort_order: i32,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedVodMovie {
    pub id: String,
    pub provider_stream_id: String,
    pub category_id: Option<String>,
    pub category_name: String,
    pub title: String,
    pub poster_url: Option<String>,
    pub backdrop_url: Option<String>,
    pub plot: Option<String>,
    pub cast: Option<String>,
    pub genre: Option<String>,
    pub year: Option<i32>,
    pub rating: Option<f64>,
    pub duration_secs: Option<i64>,
    pub container_extension: Option<String>,
    pub stream_url: String,
    pub added_at: Option<i64>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedVodSeries {
    pub id: String,
    pub provider_series_id: String,
    pub category_id: Option<String>,
    pub category_name: String,
    pub title: String,
    pub poster_url: Option<String>,
    pub backdrop_url: Option<String>,
    pub plot: Option<String>,
    pub cast: Option<String>,
    pub genre: Option<String>,
    pub year: Option<i32>,
    pub rating: Option<f64>,
    pub added_at: Option<i64>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedVodEpisode {
    pub id: String,
    pub series_id: String,
    pub provider_episode_id: String,
    pub season_number: i32,
    pub episode_number: i32,
    pub title: String,
    pub plot: Option<String>,
    pub still_url: Option<String>,
    pub duration_secs: Option<i64>,
    pub container_extension: Option<String>,
    pub stream_url: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedEpgProgram {
    pub epg_channel_id: String,
    pub title: String,
    pub description: Option<String>,
    pub category: Option<String>,
    pub start_ts: i64,
    pub end_ts: i64,
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct ParsedCatalog {
    pub categories: Vec<ParsedCategory>,
    pub live_channels: Vec<ParsedLiveChannel>,
    pub vod_movies: Vec<ParsedVodMovie>,
    pub vod_series: Vec<ParsedVodSeries>,
    pub discovered_epg_url: Option<String>,
}
