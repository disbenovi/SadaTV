use std::collections::HashMap;
use std::fmt;

use serde::de::{self, Deserializer, MapAccess, SeqAccess, Visitor};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::models::{
    CatchupMode, ParsedCatalog, ParsedCategory, ParsedLiveChannel, ParsedVodEpisode,
    ParsedVodMovie, ParsedVodSeries, StreamKind,
};
use crate::parsers::{MAX_PLAYLIST_PAYLOAD_BYTES, build_http_client, fetch_bounded_bytes};
use crate::vault::{deterministic_id, validate_url_transport};
use crate::{TiviError, sanitize_error_text};

#[derive(Debug, Clone)]
pub struct XtreamCredentials<'a> {
    pub server_url: &'a str,
    pub username: &'a str,
    pub password: &'a str,
    pub user_agent: Option<&'a str>,
    pub allow_cleartext_http: bool,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct XtreamAuthResponse {
    pub user_info: Option<XtreamUserInfo>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct XtreamUserInfo {
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub auth: Option<i64>,
    #[serde(default)]
    pub status: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamCategoryRaw {
    #[serde(default, deserialize_with = "de_string_or_int")]
    pub category_id: String,
    #[serde(default)]
    pub category_name: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamLiveStreamRaw {
    #[serde(default, deserialize_with = "de_string_or_int")]
    pub stream_id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub num: Option<i32>,
    #[serde(default)]
    pub stream_icon: Option<String>,
    #[serde(default)]
    pub epg_channel_id: Option<String>,
    #[serde(default, deserialize_with = "de_opt_string")]
    pub category_id: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub tv_archive: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub tv_archive_duration: Option<i32>,
    #[serde(default)]
    pub direct_source: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamVodStreamRaw {
    #[serde(default, deserialize_with = "de_string_or_int")]
    pub stream_id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub stream_icon: Option<String>,
    #[serde(default, deserialize_with = "de_opt_f64")]
    pub rating: Option<f64>,
    #[serde(default, deserialize_with = "de_opt_f64")]
    pub rating_5based: Option<f64>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub added: Option<i64>,
    #[serde(default, deserialize_with = "de_opt_string")]
    pub category_id: Option<String>,
    #[serde(default)]
    pub container_extension: Option<String>,
    #[serde(default)]
    pub direct_source: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamVodInfoRaw {
    #[serde(default)]
    pub info: Option<XtreamVodDetailMeta>,
    #[serde(default)]
    pub movie_data: Option<XtreamVodMovieData>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct XtreamVodDetailMeta {
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub movie_image: Option<String>,
    #[serde(default, deserialize_with = "de_opt_backdrop")]
    pub backdrop_path: Option<String>,
    #[serde(default)]
    pub plot: Option<String>,
    #[serde(default)]
    pub cast: Option<String>,
    #[serde(default)]
    pub actors: Option<String>,
    #[serde(default)]
    pub genre: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub releasedate: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub year: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_f64")]
    pub rating: Option<f64>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub duration_secs: Option<i64>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct XtreamVodMovieData {
    #[serde(default, deserialize_with = "de_opt_string")]
    pub stream_id: Option<String>,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub container_extension: Option<String>,
    #[serde(default)]
    pub direct_source: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamSeriesRaw {
    #[serde(default, deserialize_with = "de_string_or_int")]
    pub series_id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub cover: Option<String>,
    #[serde(default, deserialize_with = "de_opt_backdrop")]
    pub backdrop_path: Option<String>,
    #[serde(default)]
    pub plot: Option<String>,
    #[serde(default)]
    pub cast: Option<String>,
    #[serde(default)]
    pub genre: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub release_date: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub year: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_f64")]
    pub rating: Option<f64>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub last_modified: Option<i64>,
    #[serde(default, deserialize_with = "de_opt_string")]
    pub category_id: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamSeriesInfoRaw {
    #[serde(default)]
    pub info: Option<XtreamSeriesDetailMeta>,
    #[serde(default, deserialize_with = "de_episodes_map")]
    pub episodes: HashMap<String, Vec<XtreamEpisodeRaw>>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct XtreamSeriesDetailMeta {
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub cover: Option<String>,
    #[serde(default, deserialize_with = "de_opt_backdrop")]
    pub backdrop_path: Option<String>,
    #[serde(default)]
    pub plot: Option<String>,
    #[serde(default)]
    pub cast: Option<String>,
    #[serde(default)]
    pub genre: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub year: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_f64")]
    pub rating: Option<f64>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct XtreamEpisodeRaw {
    #[serde(default, deserialize_with = "de_string_or_int")]
    pub id: String,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub episode_num: Option<i32>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub container_extension: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub season: Option<i32>,
    #[serde(default)]
    pub info: Option<XtreamEpisodeMetaRaw>,
    #[serde(default)]
    pub direct_source: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct XtreamEpisodeMetaRaw {
    #[serde(default)]
    pub movie_image: Option<String>,
    #[serde(default)]
    pub plot: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub duration_secs: Option<i64>,
}

pub fn normalize_xtream_base_url(server_url: &str) -> String {
    let trimmed = server_url.trim().trim_end_matches('/');
    if let Some(stripped) = trimmed.strip_suffix("/player_api.php") {
        stripped.to_string()
    } else if let Some(stripped) = trimmed.strip_suffix("/get.php") {
        stripped.to_string()
    } else {
        trimmed.to_string()
    }
}

pub fn build_player_api_url(
    server_url: &str,
    username: &str,
    password: &str,
    action: Option<&str>,
    extra: &[(&str, &str)],
) -> String {
    let base = normalize_xtream_base_url(server_url);
    let mut url = format!("{base}/player_api.php?username={username}&password={password}");
    if let Some(act) = action {
        url.push_str("&action=");
        url.push_str(act);
    }
    for (k, v) in extra {
        url.push('&');
        url.push_str(k);
        url.push('=');
        url.push_str(v);
    }
    url
}

pub fn assemble_xtream_live_url(
    base_url: &str,
    username: &str,
    password: &str,
    stream_id: &str,
    direct_source: Option<&str>,
    prefer_hls: bool,
) -> String {
    if let Some(ds) = direct_source.map(str::trim).filter(|s| !s.is_empty())
        && (ds.starts_with("http://") || ds.starts_with("https://"))
    {
        return ds.to_string();
    }
    let base = normalize_xtream_base_url(base_url);
    let ext = if prefer_hls { "m3u8" } else { "ts" };
    format!("{base}/live/{username}/{password}/{stream_id}.{ext}")
}

pub fn assemble_xtream_movie_url(
    base_url: &str,
    username: &str,
    password: &str,
    stream_id: &str,
    container_extension: Option<&str>,
    direct_source: Option<&str>,
) -> String {
    if let Some(ds) = direct_source.map(str::trim).filter(|s| !s.is_empty())
        && (ds.starts_with("http://") || ds.starts_with("https://"))
    {
        return ds.to_string();
    }
    let base = normalize_xtream_base_url(base_url);
    let ext = clean_ext(container_extension, "mp4");
    format!("{base}/movie/{username}/{password}/{stream_id}.{ext}")
}

pub fn assemble_xtream_episode_url(
    base_url: &str,
    username: &str,
    password: &str,
    episode_id: &str,
    container_extension: Option<&str>,
    direct_source: Option<&str>,
) -> String {
    if let Some(ds) = direct_source.map(str::trim).filter(|s| !s.is_empty())
        && (ds.starts_with("http://") || ds.starts_with("https://"))
    {
        return ds.to_string();
    }
    let base = normalize_xtream_base_url(base_url);
    let ext = clean_ext(container_extension, "mp4");
    format!("{base}/series/{username}/{password}/{episode_id}.{ext}")
}

pub fn assemble_xtream_xmltv_url(base_url: &str, username: &str, password: &str) -> String {
    let base = normalize_xtream_base_url(base_url);
    format!("{base}/xmltv.php?username={username}&password={password}")
}

pub async fn fetch_xtream_catalog(
    playlist_id: &str,
    creds: &XtreamCredentials<'_>,
) -> Result<ParsedCatalog, TiviError> {
    validate_url_transport(creds.server_url, creds.allow_cleartext_http)?;
    let client = build_http_client(creds.user_agent, creds.allow_cleartext_http)?;

    let auth_url =
        build_player_api_url(creds.server_url, creds.username, creds.password, None, &[]);
    let auth_bytes = fetch_bounded_bytes(
        &client,
        &auth_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await?;
    let auth_slice = strip_utf8_bom(&auth_bytes);
    let auth_resp: XtreamAuthResponse =
        serde_json::from_slice(auth_slice).map_err(|err| TiviError::Parse {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    if let Some(user_info) = auth_resp.user_info
        && user_info.auth == Some(0)
    {
        return Err(TiviError::Unauthorized);
    }

    let live_cats_url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_live_categories"),
        &[],
    );
    let vod_cats_url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_vod_categories"),
        &[],
    );
    let series_cats_url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_series_categories"),
        &[],
    );
    let live_streams_url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_live_streams"),
        &[],
    );
    let vod_streams_url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_vod_streams"),
        &[],
    );
    let series_url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_series"),
        &[],
    );

    // Fetch sequentially to avoid triggering per-account connection/rate limits on Xtream panels.
    let live_cats_bytes = fetch_bounded_bytes(
        &client,
        &live_cats_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await
    .unwrap_or_else(|_| b"[]".to_vec());

    let live_bytes = fetch_bounded_bytes(
        &client,
        &live_streams_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await?;

    let vod_cats_bytes = fetch_bounded_bytes(
        &client,
        &vod_cats_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await
    .unwrap_or_else(|_| b"[]".to_vec());

    let vod_bytes = fetch_bounded_bytes(
        &client,
        &vod_streams_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await
    .unwrap_or_else(|_| b"[]".to_vec());

    let series_cats_bytes = fetch_bounded_bytes(
        &client,
        &series_cats_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await
    .unwrap_or_else(|_| b"[]".to_vec());

    let series_bytes = fetch_bounded_bytes(
        &client,
        &series_url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await
    .unwrap_or_else(|_| b"[]".to_vec());

    parse_xtream_payloads(
        playlist_id,
        creds,
        strip_utf8_bom(&live_cats_bytes),
        strip_utf8_bom(&vod_cats_bytes),
        strip_utf8_bom(&series_cats_bytes),
        strip_utf8_bom(&live_bytes),
        strip_utf8_bom(&vod_bytes),
        strip_utf8_bom(&series_bytes),
    )
}

fn strip_utf8_bom(bytes: &[u8]) -> &[u8] {
    bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes)
}

#[allow(clippy::too_many_arguments)]
pub fn parse_xtream_payloads(
    playlist_id: &str,
    creds: &XtreamCredentials<'_>,
    live_cats_json: &[u8],
    vod_cats_json: &[u8],
    series_cats_json: &[u8],
    live_streams_json: &[u8],
    vod_streams_json: &[u8],
    series_json: &[u8],
) -> Result<ParsedCatalog, TiviError> {
    let live_cats = parse_json_array_tolerant::<XtreamCategoryRaw>(live_cats_json)?;
    let vod_cats = parse_json_array_tolerant::<XtreamCategoryRaw>(vod_cats_json)?;
    let series_cats = parse_json_array_tolerant::<XtreamCategoryRaw>(series_cats_json)?;
    let live_streams = parse_json_array_tolerant::<XtreamLiveStreamRaw>(live_streams_json)?;
    let vod_streams = parse_json_array_tolerant::<XtreamVodStreamRaw>(vod_streams_json)?;
    let series_list = parse_json_array_tolerant::<XtreamSeriesRaw>(series_json)?;

    let mut catalog = ParsedCatalog {
        discovered_epg_url: Some(assemble_xtream_xmltv_url(
            creds.server_url,
            creds.username,
            creds.password,
        )),
        ..ParsedCatalog::default()
    };

    let mut live_cat_map: HashMap<String, (String, String)> = HashMap::new();
    for (idx, cat) in live_cats.into_iter().enumerate() {
        if cat.category_id.is_empty() {
            continue;
        }
        let cat_id = deterministic_id(playlist_id, "cat_live", &cat.category_id);
        let name = non_empty_or(cat.category_name, "Uncategorized");
        live_cat_map.insert(cat.category_id.clone(), (cat_id.clone(), name.clone()));
        catalog.categories.push(ParsedCategory {
            id: cat_id,
            provider_category_id: cat.category_id,
            kind: StreamKind::Live,
            name,
            sort_order: (idx as i32) + 1,
        });
    }

    let mut vod_cat_map: HashMap<String, (String, String)> = HashMap::new();
    for (idx, cat) in vod_cats.into_iter().enumerate() {
        if cat.category_id.is_empty() {
            continue;
        }
        let cat_id = deterministic_id(playlist_id, "cat_movie", &cat.category_id);
        let name = non_empty_or(cat.category_name, "Uncategorized");
        vod_cat_map.insert(cat.category_id.clone(), (cat_id.clone(), name.clone()));
        catalog.categories.push(ParsedCategory {
            id: cat_id,
            provider_category_id: cat.category_id,
            kind: StreamKind::Movie,
            name,
            sort_order: (idx as i32) + 1,
        });
    }

    let mut series_cat_map: HashMap<String, (String, String)> = HashMap::new();
    for (idx, cat) in series_cats.into_iter().enumerate() {
        if cat.category_id.is_empty() {
            continue;
        }
        let cat_id = deterministic_id(playlist_id, "cat_series", &cat.category_id);
        let name = non_empty_or(cat.category_name, "Uncategorized");
        series_cat_map.insert(cat.category_id.clone(), (cat_id.clone(), name.clone()));
        catalog.categories.push(ParsedCategory {
            id: cat_id,
            provider_category_id: cat.category_id,
            kind: StreamKind::Series,
            name,
            sort_order: (idx as i32) + 1,
        });
    }

    for (idx, ch) in live_streams.into_iter().enumerate() {
        if ch.stream_id.is_empty() {
            continue;
        }
        let (cat_id, cat_name) = match ch.category_id.as_deref() {
            Some(cid) if live_cat_map.contains_key(cid) => {
                let (id, name) = &live_cat_map[cid];
                (Some(id.clone()), name.clone())
            }
            _ => (None, "Uncategorized".to_string()),
        };

        let archive_enabled = ch.tv_archive.unwrap_or(0) > 0;
        let catchup_mode = if archive_enabled {
            CatchupMode::Xtream
        } else {
            CatchupMode::None
        };
        let catchup_days = if archive_enabled {
            ch.tv_archive_duration.filter(|&d| d > 0).unwrap_or(7)
        } else {
            0
        };

        let stream_url = assemble_xtream_live_url(
            creds.server_url,
            creds.username,
            creds.password,
            &ch.stream_id,
            ch.direct_source.as_deref(),
            true,
        );

        catalog.live_channels.push(ParsedLiveChannel {
            id: deterministic_id(playlist_id, "live", &ch.stream_id),
            provider_stream_id: ch.stream_id,
            category_id: cat_id,
            category_name: cat_name,
            name: non_empty_or(ch.name, "Unnamed Channel"),
            stream_number: ch.num,
            logo_url: clean_opt_str(ch.stream_icon),
            epg_channel_id: clean_opt_str(ch.epg_channel_id),
            stream_url,
            catchup_mode,
            catchup_source: None,
            catchup_days,
            sort_order: ch.num.unwrap_or((idx as i32) + 1),
        });
    }

    for movie in vod_streams {
        if movie.stream_id.is_empty() {
            continue;
        }
        let (cat_id, cat_name) = match movie.category_id.as_deref() {
            Some(cid) if vod_cat_map.contains_key(cid) => {
                let (id, name) = &vod_cat_map[cid];
                (Some(id.clone()), name.clone())
            }
            _ => (None, "Uncategorized".to_string()),
        };
        let stream_url = assemble_xtream_movie_url(
            creds.server_url,
            creds.username,
            creds.password,
            &movie.stream_id,
            movie.container_extension.as_deref(),
            movie.direct_source.as_deref(),
        );
        let rating = movie
            .rating
            .or_else(|| movie.rating_5based.map(|r| r * 2.0));

        catalog.vod_movies.push(ParsedVodMovie {
            id: deterministic_id(playlist_id, "movie", &movie.stream_id),
            provider_stream_id: movie.stream_id,
            category_id: cat_id,
            category_name: cat_name,
            title: non_empty_or(movie.name, "Untitled Movie"),
            poster_url: clean_opt_str(movie.stream_icon),
            backdrop_url: None,
            plot: None,
            cast: None,
            genre: None,
            year: None,
            rating,
            duration_secs: None,
            container_extension: clean_opt_str(movie.container_extension),
            stream_url,
            added_at: movie.added,
        });
    }

    for series in series_list {
        if series.series_id.is_empty() {
            continue;
        }
        let (cat_id, cat_name) = match series.category_id.as_deref() {
            Some(cid) if series_cat_map.contains_key(cid) => {
                let (id, name) = &series_cat_map[cid];
                (Some(id.clone()), name.clone())
            }
            _ => (None, "Uncategorized".to_string()),
        };

        catalog.vod_series.push(ParsedVodSeries {
            id: deterministic_id(playlist_id, "series", &series.series_id),
            provider_series_id: series.series_id,
            category_id: cat_id,
            category_name: cat_name,
            title: non_empty_or(series.name, "Untitled Series"),
            poster_url: clean_opt_str(series.cover),
            backdrop_url: clean_opt_str(series.backdrop_path),
            plot: clean_opt_str(series.plot),
            cast: clean_opt_str(series.cast),
            genre: clean_opt_str(series.genre),
            year: series.year.or(series.release_date),
            rating: series.rating,
            added_at: series.last_modified,
        });
    }

    Ok(catalog)
}

pub async fn fetch_xtream_vod_info(
    creds: &XtreamCredentials<'_>,
    vod_id: &str,
) -> Result<XtreamVodInfoRaw, TiviError> {
    validate_url_transport(creds.server_url, creds.allow_cleartext_http)?;
    let client = build_http_client(creds.user_agent, creds.allow_cleartext_http)?;
    let url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_vod_info"),
        &[("vod_id", vod_id)],
    );
    let bytes = fetch_bounded_bytes(
        &client,
        &url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await?;
    serde_json::from_slice(&bytes).map_err(|err| TiviError::Parse {
        reason: sanitize_error_text(&err.to_string()),
    })
}

pub async fn fetch_xtream_series_info(
    playlist_id: &str,
    creds: &XtreamCredentials<'_>,
    series_provider_id: &str,
    series_db_id: &str,
) -> Result<(Option<XtreamSeriesDetailMeta>, Vec<ParsedVodEpisode>), TiviError> {
    validate_url_transport(creds.server_url, creds.allow_cleartext_http)?;
    let client = build_http_client(creds.user_agent, creds.allow_cleartext_http)?;
    let url = build_player_api_url(
        creds.server_url,
        creds.username,
        creds.password,
        Some("get_series_info"),
        &[("series_id", series_provider_id)],
    );
    let bytes = fetch_bounded_bytes(
        &client,
        &url,
        creds.allow_cleartext_http,
        MAX_PLAYLIST_PAYLOAD_BYTES,
    )
    .await?;
    parse_xtream_series_info(playlist_id, creds, series_db_id, &bytes)
}

pub fn parse_xtream_series_info(
    playlist_id: &str,
    creds: &XtreamCredentials<'_>,
    series_db_id: &str,
    json_bytes: &[u8],
) -> Result<(Option<XtreamSeriesDetailMeta>, Vec<ParsedVodEpisode>), TiviError> {
    let parsed: XtreamSeriesInfoRaw =
        serde_json::from_slice(json_bytes).map_err(|err| TiviError::Parse {
            reason: sanitize_error_text(&err.to_string()),
        })?;

    let mut episodes = Vec::new();
    for (season_key, ep_list) in parsed.episodes {
        let key_season = season_key.trim().parse::<i32>().ok().unwrap_or(1);
        for (idx, ep) in ep_list.into_iter().enumerate() {
            if ep.id.is_empty() {
                continue;
            }
            let season_number = ep.season.unwrap_or(key_season);
            let episode_number = ep.episode_num.unwrap_or((idx as i32) + 1);
            let stream_url = assemble_xtream_episode_url(
                creds.server_url,
                creds.username,
                creds.password,
                &ep.id,
                ep.container_extension.as_deref(),
                ep.direct_source.as_deref(),
            );
            let title = ep
                .title
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| format!("S{season_number:02}E{episode_number:02}"));

            let (plot, still_url, duration_secs) = match ep.info {
                Some(meta) => (
                    clean_opt_str(meta.plot),
                    clean_opt_str(meta.movie_image),
                    meta.duration_secs.filter(|&d| d > 0),
                ),
                None => (None, None, None),
            };

            episodes.push(ParsedVodEpisode {
                id: deterministic_id(playlist_id, "episode", &ep.id),
                series_id: series_db_id.to_string(),
                provider_episode_id: ep.id,
                season_number,
                episode_number,
                title,
                plot,
                still_url,
                duration_secs,
                container_extension: clean_opt_str(ep.container_extension),
                stream_url,
            });
        }
    }

    episodes.sort_by_key(|ep| (ep.season_number, ep.episode_number));
    Ok((parsed.info, episodes))
}

fn parse_json_array_tolerant<T: for<'de> Deserialize<'de>>(
    bytes: &[u8],
) -> Result<Vec<T>, TiviError> {
    let trimmed = bytes.trim_ascii();
    if trimmed.is_empty() || trimmed == b"null" {
        return Ok(Vec::new());
    }
    let val: Value = serde_json::from_slice(trimmed).map_err(|err| TiviError::Parse {
        reason: sanitize_error_text(&err.to_string()),
    })?;
    match val {
        Value::Null => Ok(Vec::new()),
        Value::Array(items) => {
            let mut out = Vec::with_capacity(items.len());
            for item in items {
                if let Ok(parsed) = serde_json::from_value::<T>(item) {
                    out.push(parsed);
                }
            }
            Ok(out)
        }
        Value::Object(map) => {
            // Some panels return an object keyed by index `{ "0": {...}, "1": {...} }`.
            let mut out = Vec::with_capacity(map.len());
            for (_, item) in map {
                if let Ok(parsed) = serde_json::from_value::<T>(item) {
                    out.push(parsed);
                }
            }
            Ok(out)
        }
        _ => Err(TiviError::Parse {
            reason: "Expected JSON array from Xtream API".to_string(),
        }),
    }
}

fn clean_ext(ext: Option<&str>, default: &str) -> String {
    ext.map(|s| s.trim().trim_start_matches('.'))
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase)
        .unwrap_or_else(|| default.to_string())
}

fn clean_opt_str(val: Option<String>) -> Option<String> {
    val.map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}

fn non_empty_or(val: String, fallback: &str) -> String {
    let trimmed = val.trim();
    if trimmed.is_empty() {
        fallback.to_string()
    } else {
        trimmed.to_string()
    }
}

// ============================================================================
// Tolerant Serde Deserializers
// ============================================================================

fn de_string_or_int<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_string(deserializer)?.unwrap_or_default())
}

fn de_opt_string<'de, D>(deserializer: D) -> Result<Option<String>, D::Error>
where
    D: Deserializer<'de>,
{
    struct OptStringVisitor;
    impl<'de> Visitor<'de> for OptStringVisitor {
        type Value = Option<String>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("string, integer, float, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            let trimmed = v.trim();
            if trimmed.is_empty() {
                Ok(None)
            } else {
                Ok(Some(trimmed.to_string()))
            }
        }
        fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
            self.visit_str(&v)
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v.to_string()))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(Some(v.to_string()))
        }
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            if v.fract() == 0.0 {
                Ok(Some(format!("{}", v as i64)))
            } else {
                Ok(Some(v.to_string()))
            }
        }
    }
    deserializer.deserialize_any(OptStringVisitor)
}

fn de_opt_i32<'de, D>(deserializer: D) -> Result<Option<i32>, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_i64(deserializer)?.and_then(|v| i32::try_from(v).ok()))
}

fn de_opt_i64<'de, D>(deserializer: D) -> Result<Option<i64>, D::Error>
where
    D: Deserializer<'de>,
{
    struct OptI64Visitor;
    impl<'de> Visitor<'de> for OptI64Visitor {
        type Value = Option<i64>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("integer, numeric string, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_bool<E: de::Error>(self, v: bool) -> Result<Self::Value, E> {
            Ok(Some(i64::from(v)))
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(i64::try_from(v).ok())
        }
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            Ok(Some(v as i64))
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            let t = v.trim();
            if t.is_empty() || t.eq_ignore_ascii_case("n/a") || t.eq_ignore_ascii_case("null") {
                return Ok(None);
            }
            if let Ok(n) = t.parse::<i64>() {
                return Ok(Some(n));
            }
            if let Ok(f) = t.parse::<f64>() {
                return Ok(Some(f as i64));
            }
            // Handle date string like "2024-05-12" -> extract leading 4-digit year if valid.
            if t.len() >= 4
                && t.as_bytes()[..4].iter().all(u8::is_ascii_digit)
                && let Ok(yr) = t[..4].parse::<i64>()
            {
                return Ok(Some(yr));
            }
            Ok(None)
        }
        fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
            self.visit_str(&v)
        }
    }
    deserializer.deserialize_any(OptI64Visitor)
}

fn de_opt_f64<'de, D>(deserializer: D) -> Result<Option<f64>, D::Error>
where
    D: Deserializer<'de>,
{
    struct OptF64Visitor;
    impl<'de> Visitor<'de> for OptF64Visitor {
        type Value = Option<f64>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("float, numeric string, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v as f64))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(Some(v as f64))
        }
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            Ok(Some(v))
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            let t = v.trim();
            if t.is_empty() || t.eq_ignore_ascii_case("n/a") || t.eq_ignore_ascii_case("null") {
                return Ok(None);
            }
            Ok(t.parse::<f64>().ok().filter(|n| n.is_finite()))
        }
        fn visit_string<E: de::Error>(self, v: String) -> Result<Self::Value, E> {
            self.visit_str(&v)
        }
    }
    deserializer.deserialize_any(OptF64Visitor)
}

fn de_opt_backdrop<'de, D>(deserializer: D) -> Result<Option<String>, D::Error>
where
    D: Deserializer<'de>,
{
    struct BackdropVisitor;
    impl<'de> Visitor<'de> for BackdropVisitor {
        type Value = Option<String>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("string, array of strings, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(None)
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            let t = v.trim();
            Ok((!t.is_empty()).then(|| t.to_string()))
        }
        fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
            let mut first = None;
            while let Some(item) = seq.next_element::<Value>()? {
                if first.is_none()
                    && let Value::String(s) = item
                {
                    let t = s.trim();
                    if !t.is_empty() {
                        first = Some(t.to_string());
                    }
                }
            }
            Ok(first)
        }
    }
    deserializer.deserialize_any(BackdropVisitor)
}

fn de_episodes_map<'de, D>(
    deserializer: D,
) -> Result<HashMap<String, Vec<XtreamEpisodeRaw>>, D::Error>
where
    D: Deserializer<'de>,
{
    struct EpisodesVisitor;
    impl<'de> Visitor<'de> for EpisodesVisitor {
        type Value = HashMap<String, Vec<XtreamEpisodeRaw>>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("map of season -> episode list, array of episodes, or null")
        }
        fn visit_none<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(HashMap::new())
        }
        fn visit_unit<E: de::Error>(self) -> Result<Self::Value, E> {
            Ok(HashMap::new())
        }
        fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Self::Value, M::Error> {
            let mut out = HashMap::new();
            while let Some((k, v)) = map.next_entry::<String, Value>()? {
                if let Ok(eps) = serde_json::from_value::<Vec<XtreamEpisodeRaw>>(v) {
                    out.insert(k, eps);
                }
            }
            Ok(out)
        }
        fn visit_seq<A: SeqAccess<'de>>(self, mut seq: A) -> Result<Self::Value, A::Error> {
            let mut out: HashMap<String, Vec<XtreamEpisodeRaw>> = HashMap::new();
            while let Some(item) = seq.next_element::<Value>()? {
                if let Ok(ep) = serde_json::from_value::<XtreamEpisodeRaw>(item.clone()) {
                    let key = ep.season.unwrap_or(1).to_string();
                    out.entry(key).or_default().push(ep);
                } else if let Ok(eps) = serde_json::from_value::<Vec<XtreamEpisodeRaw>>(item) {
                    for ep in eps {
                        let key = ep.season.unwrap_or(1).to_string();
                        out.entry(key).or_default().push(ep);
                    }
                }
            }
            Ok(out)
        }
    }
    deserializer.deserialize_any(EpisodesVisitor)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct XtreamSerializableDummy;
