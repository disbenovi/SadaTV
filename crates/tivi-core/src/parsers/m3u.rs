use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read};

use sha2::{Digest, Sha256};

use crate::models::{
    CatchupMode, ParsedCatalog, ParsedCategory, ParsedLiveChannel, ParsedVodMovie, StreamKind,
};
use crate::parsers::{BoundedReader, MAX_PLAYLIST_PAYLOAD_BYTES, is_payload_too_large_io_err};
use crate::vault::deterministic_id;
use crate::{TiviError, sanitize_error_text};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct XtreamGetPhpInfo {
    pub server_url: String,
    pub username: String,
    pub password: String,
}

/// Detects an Xtream `get.php?username=...&password=...` URL and extracts base server + creds.
pub fn detect_xtream_get_php_url(url: &str) -> Option<XtreamGetPhpInfo> {
    let trimmed = url.trim();
    let scheme_pos = trimmed.find("://")?;
    let scheme = &trimmed[..scheme_pos];
    if !scheme.eq_ignore_ascii_case("http") && !scheme.eq_ignore_ascii_case("https") {
        return None;
    }

    let (before_query, query) = trimmed.split_once('?')?;
    let path_lower = before_query.to_ascii_lowercase();
    if !path_lower.ends_with("/get.php") && !path_lower.ends_with("get.php") {
        return None;
    }

    let mut username = None;
    let mut password = None;
    let query_no_frag = query.split('#').next().unwrap_or(query);
    for pair in query_no_frag.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k.eq_ignore_ascii_case("username") && !v.is_empty() {
                username = Some(v.to_string());
            } else if k.eq_ignore_ascii_case("password") && !v.is_empty() {
                password = Some(v.to_string());
            }
        }
    }

    let user = username?;
    let pass = password?;

    let after_scheme = &before_query[scheme_pos + 3..];
    let host_end = after_scheme
        .find('/')
        .map(|p| scheme_pos + 3 + p)
        .unwrap_or(before_query.len());
    let server_url = before_query[..host_end].to_string();

    Some(XtreamGetPhpInfo {
        server_url,
        username: user,
        password: pass,
    })
}

/// Parses an `#EXTM3U` text slice into a `ParsedCatalog`, enforcing the 64 MiB payload cap.
pub fn parse_m3u_str(playlist_id: &str, content: &str) -> Result<ParsedCatalog, TiviError> {
    if content.len() > MAX_PLAYLIST_PAYLOAD_BYTES {
        return Err(TiviError::PayloadTooLarge);
    }
    parse_m3u_reader(playlist_id, content.as_bytes())
}

/// Streams an `#EXTM3U` payload from any `Read`, enforcing the 64 MiB hard cap.
pub fn parse_m3u_reader<R: Read>(playlist_id: &str, reader: R) -> Result<ParsedCatalog, TiviError> {
    let bounded = BoundedReader::new(reader, MAX_PLAYLIST_PAYLOAD_BYTES);
    let mut buf_reader = BufReader::with_capacity(64 * 1024, bounded);
    let mut line_buf = Vec::with_capacity(1024);

    let mut catalog = ParsedCatalog::default();
    let mut saw_extm3u = false;
    let mut pending: Option<PendingExtInf> = None;
    let mut pending_group: Option<String> = None;

    let mut category_index: HashMap<(u8, String), String> = HashMap::new();
    let mut live_sort_order: i32 = 0;

    loop {
        line_buf.clear();
        let bytes_read = buf_reader.read_until(b'\n', &mut line_buf).map_err(|err| {
            if is_payload_too_large_io_err(&err) {
                TiviError::PayloadTooLarge
            } else {
                TiviError::Parse {
                    reason: sanitize_error_text(&err.to_string()),
                }
            }
        })?;
        if bytes_read == 0 {
            break;
        }

        let mut line = String::from_utf8_lossy(&line_buf);
        // Strip UTF-8 BOM on first line if present and trailing CR/LF/whitespace.
        let trimmed = line
            .trim_start_matches('\u{feff}')
            .trim_matches(|c: char| c == '\r' || c == '\n' || c == ' ' || c == '\t');

        if trimmed.is_empty() {
            continue;
        }

        if let Some(header_rest) = strip_prefix_ignore_ascii_case(trimmed, "#EXTM3U") {
            saw_extm3u = true;
            if catalog.discovered_epg_url.is_none() {
                catalog.discovered_epg_url = parse_header_epg_url(header_rest);
            }
            continue;
        }

        if let Some(extinf_rest) = strip_prefix_ignore_ascii_case(trimmed, "#EXTINF:") {
            pending = Some(parse_extinf(extinf_rest));
            continue;
        }

        if let Some(grp_rest) = strip_prefix_ignore_ascii_case(trimmed, "#EXTGRP:") {
            let grp = grp_rest.trim();
            if !grp.is_empty() {
                pending_group = Some(grp.to_string());
            }
            continue;
        }

        if trimmed.starts_with('#') {
            continue;
        }

        // Non-comment line is a media URL.
        if !has_supported_stream_scheme(trimmed) {
            // Skip stray malformed non-URL lines safely.
            pending = None;
            pending_group = None;
            continue;
        }

        let info = pending.take().unwrap_or_default();
        let extgrp = pending_group.take();

        let group_name = info
            .group_title
            .filter(|s| !s.is_empty())
            .or(extgrp)
            .unwrap_or_else(|| "Uncategorized".to_string());

        let is_vod = is_vod_url(trimmed);
        let provider_stream_id = short_url_hash(trimmed);

        if is_vod {
            let cat_id = ensure_category(
                playlist_id,
                StreamKind::Movie,
                &group_name,
                &mut category_index,
                &mut catalog.categories,
            );
            let title = if info.title.is_empty() {
                info.tvg_name
                    .unwrap_or_else(|| "Untitled Movie".to_string())
            } else {
                info.title
            };
            let ext = extract_extension(trimmed);
            let id = deterministic_id(playlist_id, "movie", &provider_stream_id);
            catalog.vod_movies.push(ParsedVodMovie {
                id,
                provider_stream_id,
                category_id: Some(cat_id),
                category_name: group_name,
                title,
                poster_url: info.tvg_logo,
                backdrop_url: None,
                plot: None,
                cast: None,
                genre: None,
                year: None,
                rating: None,
                duration_secs: info.duration_secs.filter(|&d| d > 0),
                container_extension: ext,
                stream_url: trimmed.to_string(),
                added_at: None,
            });
        } else {
            let cat_id = ensure_category(
                playlist_id,
                StreamKind::Live,
                &group_name,
                &mut category_index,
                &mut catalog.categories,
            );
            let name = if !info.title.is_empty() {
                info.title
            } else {
                info.tvg_name
                    .unwrap_or_else(|| "Unnamed Channel".to_string())
            };
            let id = deterministic_id(playlist_id, "live", &provider_stream_id);
            live_sort_order += 1;

            catalog.live_channels.push(ParsedLiveChannel {
                id,
                provider_stream_id,
                category_id: Some(cat_id),
                category_name: group_name,
                name,
                stream_number: info.tvg_chno,
                logo_url: info.tvg_logo,
                epg_channel_id: info.tvg_id,
                stream_url: trimmed.to_string(),
                catchup_mode: info.catchup_mode,
                catchup_source: info.catchup_source,
                catchup_days: info.catchup_days,
                sort_order: live_sort_order,
            });
        }

        // Release borrow on line_buf cleanly (Cow goes out of scope each iteration).
        let _ = &mut line;
    }

    if !saw_extm3u && catalog.live_channels.is_empty() && catalog.vod_movies.is_empty() {
        return Err(TiviError::Parse {
            reason: "Input is not a valid M3U playlist".to_string(),
        });
    }

    Ok(catalog)
}

#[derive(Default)]
struct PendingExtInf {
    duration_secs: Option<i64>,
    tvg_id: Option<String>,
    tvg_name: Option<String>,
    tvg_logo: Option<String>,
    tvg_chno: Option<i32>,
    group_title: Option<String>,
    catchup_mode: CatchupMode,
    catchup_source: Option<String>,
    catchup_days: i32,
    title: String,
}

fn ensure_category(
    playlist_id: &str,
    kind: StreamKind,
    name: &str,
    index: &mut HashMap<(u8, String), String>,
    categories: &mut Vec<ParsedCategory>,
) -> String {
    let kind_bucket = match kind {
        StreamKind::Movie => 1u8,
        StreamKind::Series => 2u8,
        _ => 0u8,
    };
    if let Some(existing) = index.get(&(kind_bucket, name.to_string())) {
        return existing.clone();
    }

    let kind_tag = match kind {
        StreamKind::Movie => "cat_movie",
        StreamKind::Series => "cat_series",
        _ => "cat_live",
    };
    let cat_id = deterministic_id(playlist_id, kind_tag, name);
    let sort_order = (categories.len() as i32) + 1;
    categories.push(ParsedCategory {
        id: cat_id.clone(),
        provider_category_id: name.to_string(),
        kind,
        name: name.to_string(),
        sort_order,
    });
    index.insert((kind_bucket, name.to_string()), cat_id.clone());
    cat_id
}

fn parse_header_epg_url(rest: &str) -> Option<String> {
    let mut epg_url = None;
    scan_attributes(rest, |key, val| {
        if epg_url.is_none()
            && (key.eq_ignore_ascii_case("url-tvg") || key.eq_ignore_ascii_case("x-tvg-url"))
        {
            let first = val.split(',').next().unwrap_or(val).trim();
            if !first.is_empty() {
                epg_url = Some(first.to_string());
            }
        }
    });
    epg_url
}

fn parse_extinf(rest: &str) -> PendingExtInf {
    let mut out = PendingExtInf::default();

    // Find the comma separating attributes from the channel title (ignoring commas inside quotes).
    let comma_pos = find_unquoted_comma(rest);
    let (meta_part, title_part) = match comma_pos {
        Some(pos) => (&rest[..pos], rest[pos + 1..].trim()),
        None => (rest, ""),
    };
    out.title = title_part.to_string();

    let meta_trimmed = meta_part.trim();
    // Parse leading numeric duration (e.g., "-1", "0", "123", "123.5").
    let dur_end = meta_trimmed
        .find(|c: char| c.is_whitespace())
        .unwrap_or(meta_trimmed.len());
    let dur_token = &meta_trimmed[..dur_end];
    if let Ok(d) = dur_token.parse::<f64>() {
        out.duration_secs = Some(d as i64);
    }

    let attrs_part = meta_trimmed[dur_end..].trim_start();
    let mut explicit_catchup_days: Option<i32> = None;
    let mut timeshift_days: Option<i32> = None;

    scan_attributes(attrs_part, |key, val| {
        let val = val.trim();
        if val.is_empty() {
            return;
        }
        if key.eq_ignore_ascii_case("tvg-id") {
            out.tvg_id = Some(val.to_string());
        } else if key.eq_ignore_ascii_case("tvg-name") {
            out.tvg_name = Some(val.to_string());
        } else if key.eq_ignore_ascii_case("tvg-logo") {
            out.tvg_logo = Some(val.to_string());
        } else if key.eq_ignore_ascii_case("tvg-chno") {
            if let Ok(n) = val.parse::<i32>() {
                out.tvg_chno = Some(n);
            }
        } else if key.eq_ignore_ascii_case("group-title") {
            out.group_title = Some(val.to_string());
        } else if key.eq_ignore_ascii_case("catchup") {
            out.catchup_mode = CatchupMode::from_db_str(val);
        } else if key.eq_ignore_ascii_case("catchup-source") {
            out.catchup_source = Some(val.to_string());
        } else if key.eq_ignore_ascii_case("catchup-days") {
            if let Ok(d) = val.parse::<i32>() {
                explicit_catchup_days = Some(d.max(0));
            }
        } else if key.eq_ignore_ascii_case("timeshift")
            && let Ok(d) = val.parse::<i32>()
        {
            timeshift_days = Some(d.max(0));
        }
    });

    if out.catchup_mode == CatchupMode::None {
        if out.catchup_source.is_some() {
            out.catchup_mode = CatchupMode::Default;
        } else if timeshift_days.is_some_and(|d| d > 0) {
            out.catchup_mode = CatchupMode::Shift;
        }
    }

    out.catchup_days = explicit_catchup_days.or(timeshift_days).unwrap_or(
        if out.catchup_mode != CatchupMode::None {
            7
        } else {
            0
        },
    );

    out
}

fn find_unquoted_comma(s: &str) -> Option<usize> {
    let bytes = s.as_bytes();
    let mut quote: Option<u8> = None;
    for (i, &b) in bytes.iter().enumerate() {
        match quote {
            Some(q) => {
                if b == q {
                    quote = None;
                }
            }
            None => {
                if b == b'"' || b == b'\'' {
                    quote = Some(b);
                } else if b == b',' {
                    return Some(i);
                }
            }
        }
    }
    None
}

fn scan_attributes(input: &str, mut on_attr: impl FnMut(&str, &str)) {
    let bytes = input.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;

    while i < len {
        while i < len && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= len {
            break;
        }

        let key_start = i;
        while i < len && bytes[i] != b'=' && !bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= len || bytes[i] != b'=' {
            // Skip token without '='
            while i < len && !bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            continue;
        }

        let key = &input[key_start..i];
        i += 1; // skip '='
        if i >= len {
            break;
        }

        let val = if bytes[i] == b'"' || bytes[i] == b'\'' {
            let quote = bytes[i];
            i += 1;
            let val_start = i;
            while i < len && bytes[i] != quote {
                i += 1;
            }
            let slice = &input[val_start..i];
            if i < len && bytes[i] == quote {
                i += 1;
            }
            slice
        } else {
            let val_start = i;
            while i < len && !bytes[i].is_ascii_whitespace() {
                i += 1;
            }
            &input[val_start..i]
        };

        on_attr(key, val);
    }
}

fn strip_prefix_ignore_ascii_case<'a>(input: &'a str, prefix: &str) -> Option<&'a str> {
    if input.len() < prefix.len() {
        return None;
    }
    let (head, tail) = input.split_at(prefix.len());
    if head.eq_ignore_ascii_case(prefix) {
        Some(tail)
    } else {
        None
    }
}

fn has_supported_stream_scheme(url: &str) -> bool {
    let lower_prefix_len = url.len().min(10);
    let prefix = url[..lower_prefix_len].to_ascii_lowercase();
    prefix.starts_with("http://")
        || prefix.starts_with("https://")
        || prefix.starts_with("rtsp://")
        || prefix.starts_with("rtsps://")
        || prefix.starts_with("rtmp://")
}

fn is_vod_url(url: &str) -> bool {
    let Some(ext) = extract_extension(url) else {
        return false;
    };
    matches!(ext.as_str(), "mp4" | "mkv" | "avi" | "mov" | "m4v" | "webm")
}

fn extract_extension(url: &str) -> Option<String> {
    let no_frag = url.split('#').next().unwrap_or(url);
    let no_query = no_frag.split('?').next().unwrap_or(no_frag);
    let last_seg = no_query.rsplit('/').next()?;
    let (_, ext) = last_seg.rsplit_once('.')?;
    if ext.is_empty() || ext.len() > 8 {
        return None;
    }
    Some(ext.to_ascii_lowercase())
}

fn short_url_hash(url: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let digest = Sha256::digest(url.as_bytes());
    let mut out = String::with_capacity(24);
    for &b in &digest[..12] {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}
