use std::collections::HashMap;
use std::fmt;

use reqwest::header::{AUTHORIZATION, COOKIE, HeaderMap, HeaderValue};
use serde::Deserialize;
use serde::de::{self, Deserializer, Visitor};
use serde_json::Value;

use crate::models::{
    CatchupMode, ParsedCatalog, ParsedCategory, ParsedLiveChannel, ParsedVodMovie, StreamKind,
};
use crate::parsers::{MAX_PLAYLIST_PAYLOAD_BYTES, build_http_client, map_reqwest_err};
use crate::vault::{deterministic_id, validate_url_transport};
use crate::{TiviError, sanitize_error_text};

#[derive(Debug, Clone)]
pub struct StalkerCredentials<'a> {
    pub portal_url: &'a str,
    pub mac: &'a str,
    pub user_agent: Option<&'a str>,
    pub allow_cleartext_http: bool,
}

#[derive(Debug, Clone, Deserialize)]
struct StalkerEnvelope<T> {
    pub js: Option<T>,
}

#[derive(Debug, Clone, Deserialize)]
struct StalkerHandshakeJs {
    #[serde(default)]
    pub token: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
struct StalkerProfileJs {
    #[serde(default, deserialize_with = "de_opt_str_or_num")]
    pub id: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub status: Option<i64>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StalkerGenreRaw {
    #[serde(default, deserialize_with = "de_str_or_num")]
    pub id: String,
    #[serde(default)]
    pub title: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StalkerChannelRaw {
    #[serde(default, deserialize_with = "de_str_or_num")]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub number: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_str_or_num")]
    pub tv_genre_id: Option<String>,
    #[serde(default)]
    pub logo: Option<String>,
    #[serde(default)]
    pub cmd: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub enable_tv_archive: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub tv_archive_duration: Option<i32>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StalkerVodItemRaw {
    #[serde(default, deserialize_with = "de_str_or_num")]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default, deserialize_with = "de_opt_str_or_num")]
    pub category_id: Option<String>,
    #[serde(default)]
    pub screenshot_uri: Option<String>,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub actors: Option<String>,
    #[serde(default)]
    pub genres_str: Option<String>,
    #[serde(default, deserialize_with = "de_opt_i32")]
    pub year: Option<i32>,
    #[serde(default, deserialize_with = "de_opt_f64")]
    pub rating_imdb: Option<f64>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub time: Option<i64>,
    #[serde(default)]
    pub cmd: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
struct StalkerOrderedListJs<T> {
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub total_items: Option<i64>,
    #[serde(default, deserialize_with = "de_opt_i64")]
    pub max_page_items: Option<i64>,
    #[serde(default = "Vec::new")]
    pub data: Vec<T>,
}

#[derive(Debug, Clone, Deserialize)]
struct StalkerCreateLinkJs {
    #[serde(default)]
    pub cmd: Option<String>,
    #[serde(default)]
    pub url: Option<String>,
}

pub fn normalize_stalker_endpoint(portal_url: &str) -> String {
    let trimmed = portal_url.trim().trim_end_matches('/');
    let lower = trimmed.to_ascii_lowercase();
    if lower.ends_with(".php") {
        trimmed.to_string()
    } else if let Some(stripped) = trimmed.strip_suffix("/c") {
        format!("{stripped}/portal.php")
    } else {
        format!("{trimmed}/portal.php")
    }
}

pub fn strip_stalker_cmd_prefix(raw_cmd: &str) -> String {
    let trimmed = raw_cmd.trim();
    for prefix in ["ffmpeg ", "ffrt ", "ffrt2 ", "ffrt3 ", "ffrt4 "] {
        if trimmed.len() > prefix.len() && trimmed[..prefix.len()].eq_ignore_ascii_case(prefix) {
            return trimmed[prefix.len()..].trim().to_string();
        }
    }
    trimmed.to_string()
}

pub async fn fetch_stalker_catalog(
    playlist_id: &str,
    creds: &StalkerCredentials<'_>,
) -> Result<ParsedCatalog, TiviError> {
    validate_url_transport(creds.portal_url, creds.allow_cleartext_http)?;
    let endpoint = normalize_stalker_endpoint(creds.portal_url);
    let client = build_http_client(
        creds.user_agent.or(Some(
            "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3",
        )),
        creds.allow_cleartext_http,
    )?;

    let token = stalker_handshake(&client, &endpoint, creds).await?;
    stalker_verify_profile(&client, &endpoint, creds, &token).await?;

    let itv_genres_bytes = stalker_get(
        &client,
        &endpoint,
        creds,
        Some(&token),
        &[("type", "itv"), ("action", "get_genres")],
    )
    .await?;
    let genres = parse_stalker_js_vec::<StalkerGenreRaw>(&itv_genres_bytes)?;

    let itv_channels_bytes = stalker_get(
        &client,
        &endpoint,
        creds,
        Some(&token),
        &[("type", "itv"), ("action", "get_all_channels")],
    )
    .await?;
    let channels = parse_stalker_channels_payload(&itv_channels_bytes)?;

    let vod_cats_bytes = stalker_get(
        &client,
        &endpoint,
        creds,
        Some(&token),
        &[("type", "vod"), ("action", "get_categories")],
    )
    .await?;
    let vod_cats = parse_stalker_js_vec::<StalkerGenreRaw>(&vod_cats_bytes)?;

    let mut vod_items: Vec<StalkerVodItemRaw> = Vec::new();
    for page in 1..=200 {
        let page_str = page.to_string();
        let vod_page_bytes = stalker_get(
            &client,
            &endpoint,
            creds,
            Some(&token),
            &[
                ("type", "vod"),
                ("action", "get_ordered_list"),
                ("p", &page_str),
            ],
        )
        .await?;
        let page_list = parse_stalker_ordered_list::<StalkerVodItemRaw>(&vod_page_bytes)?;
        let batch_len = page_list.data.len();
        vod_items.extend(page_list.data);

        if batch_len == 0 {
            break;
        }
        if let Some(total) = page_list.total_items
            && (vod_items.len() as i64) >= total
        {
            break;
        }
        if let Some(max_per_page) = page_list.max_page_items
            && (batch_len as i64) < max_per_page
        {
            break;
        }
    }

    Ok(assemble_stalker_catalog(
        playlist_id,
        genres,
        channels,
        vod_cats,
        vod_items,
    ))
}

pub async fn resolve_stalker_link(
    creds: &StalkerCredentials<'_>,
    stream_type: &str,
    cmd: &str,
) -> Result<String, TiviError> {
    validate_url_transport(creds.portal_url, creds.allow_cleartext_http)?;
    let endpoint = normalize_stalker_endpoint(creds.portal_url);
    let client = build_http_client(creds.user_agent, creds.allow_cleartext_http)?;
    let token = stalker_handshake(&client, &endpoint, creds).await?;

    let bytes = stalker_get(
        &client,
        &endpoint,
        creds,
        Some(&token),
        &[
            ("type", stream_type),
            ("action", "create_link"),
            ("cmd", cmd),
            ("series", ""),
            ("forced_storage", "0"),
            ("disable_ad", "0"),
        ],
    )
    .await?;

    let env: StalkerEnvelope<StalkerCreateLinkJs> =
        serde_json::from_slice(&bytes).map_err(|err| TiviError::Parse {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    let js = env.js.ok_or_else(|| TiviError::Parse {
        reason: "Stalker create_link returned empty js payload".to_string(),
    })?;
    let raw_link = js
        .url
        .or(js.cmd)
        .map(|s| strip_stalker_cmd_prefix(&s))
        .filter(|s| !s.is_empty())
        .ok_or(TiviError::NotFound)?;

    validate_url_transport(&raw_link, creds.allow_cleartext_http)?;
    Ok(raw_link)
}

async fn stalker_handshake(
    client: &reqwest::Client,
    endpoint: &str,
    creds: &StalkerCredentials<'_>,
) -> Result<String, TiviError> {
    let bytes = stalker_get(
        client,
        endpoint,
        creds,
        None,
        &[
            ("type", "stb"),
            ("action", "handshake"),
            ("token", ""),
            ("prehash", "0"),
        ],
    )
    .await?;

    let env: StalkerEnvelope<StalkerHandshakeJs> =
        serde_json::from_slice(&bytes).map_err(|err| TiviError::Parse {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    let token = env
        .js
        .and_then(|j| j.token)
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .ok_or(TiviError::Unauthorized)?;
    Ok(token)
}

async fn stalker_verify_profile(
    client: &reqwest::Client,
    endpoint: &str,
    creds: &StalkerCredentials<'_>,
    token: &str,
) -> Result<(), TiviError> {
    let bytes = stalker_get(
        client,
        endpoint,
        creds,
        Some(token),
        &[("type", "stb"), ("action", "get_profile"), ("hd", "1")],
    )
    .await?;

    let env: StalkerEnvelope<StalkerProfileJs> =
        serde_json::from_slice(&bytes).map_err(|err| TiviError::Parse {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    let Some(profile) = env.js else {
        return Err(TiviError::Unauthorized);
    };
    if profile.status == Some(0) || profile.id.is_none() {
        return Err(TiviError::Unauthorized);
    }
    Ok(())
}

async fn stalker_get(
    client: &reqwest::Client,
    endpoint: &str,
    creds: &StalkerCredentials<'_>,
    token: Option<&str>,
    params: &[(&str, &str)],
) -> Result<Vec<u8>, TiviError> {
    validate_url_transport(endpoint, creds.allow_cleartext_http)?;

    let mut headers = HeaderMap::new();
    let cookie_str = format!("mac={}; stb_lang=en; timezone=UTC", creds.mac.trim());
    let cookie_val = HeaderValue::from_str(&cookie_str).map_err(|_| TiviError::InvalidInput {
        reason: "Invalid Stalker MAC address header".to_string(),
    })?;
    headers.insert(COOKIE, cookie_val);
    headers.insert(
        "X-User-Agent",
        HeaderValue::from_static("Model: MAG250; Link: WiFi"),
    );
    if let Some(tok) = token {
        let bearer = format!("Bearer {tok}");
        let auth_val = HeaderValue::from_str(&bearer).map_err(|_| TiviError::Unauthorized)?;
        headers.insert(AUTHORIZATION, auth_val);
    }

    let mut query_pairs: Vec<(&str, &str)> = Vec::with_capacity(params.len() + 1);
    query_pairs.extend_from_slice(params);
    query_pairs.push(("JsHttpRequest", "1-xml"));

    let mut resp = client
        .get(endpoint)
        .headers(headers)
        .query(&query_pairs)
        .send()
        .await
        .map_err(map_reqwest_err)?;

    if !resp.status().is_success() {
        return Err(TiviError::HttpStatus {
            status_code: resp.status().as_u16(),
        });
    }

    if let Some(len) = resp.content_length()
        && len > MAX_PLAYLIST_PAYLOAD_BYTES as u64
    {
        return Err(TiviError::PayloadTooLarge);
    }

    let mut out = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(map_reqwest_err)? {
        if out.len().saturating_add(chunk.len()) > MAX_PLAYLIST_PAYLOAD_BYTES {
            return Err(TiviError::PayloadTooLarge);
        }
        out.extend_from_slice(&chunk);
    }
    Ok(out)
}

pub fn assemble_stalker_catalog(
    playlist_id: &str,
    genres: Vec<StalkerGenreRaw>,
    channels: Vec<StalkerChannelRaw>,
    vod_cats: Vec<StalkerGenreRaw>,
    vod_items: Vec<StalkerVodItemRaw>,
) -> ParsedCatalog {
    let mut catalog = ParsedCatalog::default();

    let mut live_cat_map: HashMap<String, (String, String)> = HashMap::new();
    for (idx, g) in genres.into_iter().enumerate() {
        if g.id.is_empty() || g.id == "*" {
            continue;
        }
        let cat_id = deterministic_id(playlist_id, "cat_live", &g.id);
        let name = non_empty_or(g.title, "Uncategorized");
        live_cat_map.insert(g.id.clone(), (cat_id.clone(), name.clone()));
        catalog.categories.push(ParsedCategory {
            id: cat_id,
            provider_category_id: g.id,
            kind: StreamKind::Live,
            name,
            sort_order: (idx as i32) + 1,
        });
    }

    let mut vod_cat_map: HashMap<String, (String, String)> = HashMap::new();
    for (idx, c) in vod_cats.into_iter().enumerate() {
        if c.id.is_empty() || c.id == "*" {
            continue;
        }
        let cat_id = deterministic_id(playlist_id, "cat_movie", &c.id);
        let name = non_empty_or(c.title, "Uncategorized");
        vod_cat_map.insert(c.id.clone(), (cat_id.clone(), name.clone()));
        catalog.categories.push(ParsedCategory {
            id: cat_id,
            provider_category_id: c.id,
            kind: StreamKind::Movie,
            name,
            sort_order: (idx as i32) + 1,
        });
    }

    for (idx, ch) in channels.into_iter().enumerate() {
        if ch.id.is_empty() {
            continue;
        }
        let (cat_id, cat_name) = match ch.tv_genre_id.as_deref() {
            Some(gid) if live_cat_map.contains_key(gid) => {
                let (id, name) = &live_cat_map[gid];
                (Some(id.clone()), name.clone())
            }
            _ => (None, "Uncategorized".to_string()),
        };

        let raw_cmd = ch.cmd.unwrap_or_default();
        let stream_url = strip_stalker_cmd_prefix(&raw_cmd);
        let archive_on = ch.enable_tv_archive.unwrap_or(0) > 0;
        let catchup_mode = if archive_on {
            CatchupMode::Default
        } else {
            CatchupMode::None
        };
        let catchup_days = if archive_on {
            ch.tv_archive_duration.filter(|&d| d > 0).unwrap_or(7)
        } else {
            0
        };

        catalog.live_channels.push(ParsedLiveChannel {
            id: deterministic_id(playlist_id, "live", &ch.id),
            provider_stream_id: ch.id,
            category_id: cat_id,
            category_name: cat_name,
            name: non_empty_or(ch.name, "Unnamed Channel"),
            stream_number: ch.number,
            logo_url: clean_opt_str(ch.logo),
            epg_channel_id: None,
            stream_url,
            catchup_mode,
            catchup_source: None,
            catchup_days,
            sort_order: ch.number.unwrap_or((idx as i32) + 1),
        });
    }

    for vod in vod_items {
        if vod.id.is_empty() {
            continue;
        }
        let (cat_id, cat_name) = match vod.category_id.as_deref() {
            Some(cid) if vod_cat_map.contains_key(cid) => {
                let (id, name) = &vod_cat_map[cid];
                (Some(id.clone()), name.clone())
            }
            _ => (None, "Uncategorized".to_string()),
        };
        let stream_url = strip_stalker_cmd_prefix(&vod.cmd.unwrap_or_default());

        catalog.vod_movies.push(ParsedVodMovie {
            id: deterministic_id(playlist_id, "movie", &vod.id),
            provider_stream_id: vod.id,
            category_id: cat_id,
            category_name: cat_name,
            title: non_empty_or(vod.name, "Untitled Movie"),
            poster_url: clean_opt_str(vod.screenshot_uri),
            backdrop_url: None,
            plot: clean_opt_str(vod.description),
            cast: clean_opt_str(vod.actors),
            genre: clean_opt_str(vod.genres_str),
            year: vod.year,
            rating: vod.rating_imdb,
            duration_secs: vod.time.filter(|&m| m > 0).map(|m| m * 60),
            container_extension: None,
            stream_url,
            added_at: None,
        });
    }

    catalog
}

fn parse_stalker_js_vec<T: for<'de> Deserialize<'de>>(bytes: &[u8]) -> Result<Vec<T>, TiviError> {
    let val: Value = serde_json::from_slice(bytes).map_err(|err| TiviError::Parse {
        reason: sanitize_error_text(&err.to_string()),
    })?;
    let Some(js) = val.get("js") else {
        return Ok(Vec::new());
    };
    match js {
        Value::Array(items) => {
            let mut out = Vec::with_capacity(items.len());
            for item in items {
                if let Ok(parsed) = serde_json::from_value::<T>(item.clone()) {
                    out.push(parsed);
                }
            }
            Ok(out)
        }
        Value::Object(map) => {
            if let Some(Value::Array(data)) = map.get("data") {
                let mut out = Vec::with_capacity(data.len());
                for item in data {
                    if let Ok(parsed) = serde_json::from_value::<T>(item.clone()) {
                        out.push(parsed);
                    }
                }
                return Ok(out);
            }
            Ok(Vec::new())
        }
        _ => Ok(Vec::new()),
    }
}

fn parse_stalker_channels_payload(bytes: &[u8]) -> Result<Vec<StalkerChannelRaw>, TiviError> {
    parse_stalker_js_vec::<StalkerChannelRaw>(bytes)
}

fn parse_stalker_ordered_list<T: for<'de> Deserialize<'de>>(
    bytes: &[u8],
) -> Result<StalkerOrderedListJs<T>, TiviError> {
    let env: StalkerEnvelope<StalkerOrderedListJs<T>> =
        serde_json::from_slice(bytes).map_err(|err| TiviError::Parse {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    Ok(env.js.unwrap_or(StalkerOrderedListJs {
        total_items: Some(0),
        max_page_items: None,
        data: Vec::new(),
    }))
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

fn de_str_or_num<'de, D>(deserializer: D) -> Result<String, D::Error>
where
    D: Deserializer<'de>,
{
    Ok(de_opt_str_or_num(deserializer)?.unwrap_or_default())
}

fn de_opt_str_or_num<'de, D>(deserializer: D) -> Result<Option<String>, D::Error>
where
    D: Deserializer<'de>,
{
    struct V;
    impl<'de> Visitor<'de> for V {
        type Value = Option<String>;
        fn expecting(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            f.write_str("string, integer, or null")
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
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v.to_string()))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(Some(v.to_string()))
        }
    }
    deserializer.deserialize_any(V)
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
    struct V;
    impl<'de> Visitor<'de> for V {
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
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(i64::try_from(v).ok())
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            Ok(v.trim().parse::<i64>().ok())
        }
    }
    deserializer.deserialize_any(V)
}

fn de_opt_f64<'de, D>(deserializer: D) -> Result<Option<f64>, D::Error>
where
    D: Deserializer<'de>,
{
    struct V;
    impl<'de> Visitor<'de> for V {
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
        fn visit_f64<E: de::Error>(self, v: f64) -> Result<Self::Value, E> {
            Ok(Some(v))
        }
        fn visit_i64<E: de::Error>(self, v: i64) -> Result<Self::Value, E> {
            Ok(Some(v as f64))
        }
        fn visit_u64<E: de::Error>(self, v: u64) -> Result<Self::Value, E> {
            Ok(Some(v as f64))
        }
        fn visit_str<E: de::Error>(self, v: &str) -> Result<Self::Value, E> {
            Ok(v.trim().parse::<f64>().ok().filter(|n| n.is_finite()))
        }
    }
    deserializer.deserialize_any(V)
}
