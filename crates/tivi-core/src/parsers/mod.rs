pub mod m3u;
pub mod stalker;
pub mod xmltv;
pub mod xtream;

use std::fmt;
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::time::Duration;

use flate2::read::MultiGzDecoder;
use reqwest::header::{ACCEPT, ACCEPT_ENCODING, CONNECTION};
use reqwest::redirect::Policy;

use crate::models::CatchupMode;
use crate::vault::validate_url_transport;
use crate::{TiviError, sanitize_error_text};

pub const MAX_PLAYLIST_PAYLOAD_BYTES: usize = 128 * 1024 * 1024;
pub const MAX_XMLTV_COMPRESSED_BYTES: usize = 128 * 1024 * 1024;
pub const MAX_XMLTV_DECOMPRESSED_BYTES: usize = 512 * 1024 * 1024;
pub const DEFAULT_USER_AGENT: &str = "SadaTV/0.1.2";

#[derive(Debug)]
struct PayloadTooLargeMarker;

impl fmt::Display for PayloadTooLargeMarker {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("payload exceeds safety limit")
    }
}

impl std::error::Error for PayloadTooLargeMarker {}

#[derive(Debug)]
struct CleartextRedirectMarker;

impl fmt::Display for CleartextRedirectMarker {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("cleartext redirect blocked")
    }
}

impl std::error::Error for CleartextRedirectMarker {}

/// `std::io::Read` wrapper enforcing a hard byte cap without buffering the entire stream.
pub struct BoundedReader<R> {
    inner: R,
    remaining: usize,
}

impl<R> BoundedReader<R> {
    pub fn new(inner: R, max_bytes: usize) -> Self {
        Self {
            inner,
            remaining: max_bytes,
        }
    }
}

impl<R: io::Read> io::Read for BoundedReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.remaining == 0 {
            let mut probe = [0u8; 1];
            let n = self.inner.read(&mut probe)?;
            if n == 0 {
                return Ok(0);
            }
            return Err(io::Error::other(PayloadTooLargeMarker));
        }

        let max_to_read = buf.len().min(self.remaining);
        let n = self.inner.read(&mut buf[..max_to_read])?;
        self.remaining = self.remaining.saturating_sub(n);
        Ok(n)
    }
}

pub(crate) fn is_payload_too_large_io_err(err: &io::Error) -> bool {
    err.get_ref()
        .and_then(|e| e.downcast_ref::<PayloadTooLargeMarker>())
        .is_some()
}

pub fn build_http_client(
    user_agent: Option<&str>,
    allow_cleartext_http: bool,
) -> Result<reqwest::Client, TiviError> {
    let ua = user_agent
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(DEFAULT_USER_AGENT);

    let redirect_policy = Policy::custom(move |attempt| {
        if attempt.previous().len() >= 8 {
            return attempt.error("Too many redirects");
        }
        match validate_url_transport(attempt.url().as_str(), allow_cleartext_http) {
            Ok(()) => attempt.follow(),
            Err(TiviError::CleartextBlocked) => attempt.error(CleartextRedirectMarker),
            Err(_) => attempt.error("Unsupported redirect scheme"),
        }
    });

    reqwest::Client::builder()
        .user_agent(ua)
        .no_gzip()
        .http1_only()
        .pool_max_idle_per_host(2)
        .connect_timeout(Duration::from_secs(20))
        .timeout(Duration::from_secs(120))
        .redirect(redirect_policy)
        .build()
        .map_err(|err| TiviError::Network {
            reason: sanitize_error_text(&err.to_string()),
        })
}

fn maybe_decompress_gzip(raw: Vec<u8>, max_bytes: usize) -> Result<Vec<u8>, TiviError> {
    if raw.len() >= 2 && raw[0] == 0x1f && raw[1] == 0x8b {
        let mut decoder = BoundedReader::new(MultiGzDecoder::new(raw.as_slice()), max_bytes);
        let mut out = Vec::new();
        match decoder.read_to_end(&mut out) {
            Ok(_) if !out.is_empty() => return Ok(out),
            Err(err) if is_payload_too_large_io_err(&err) => {
                return Err(TiviError::PayloadTooLarge);
            }
            _ => {
                // Fall back to raw bytes if the server sent a malformed gzip stream or fake magic.
                return Ok(raw);
            }
        }
    }
    Ok(raw)
}

pub(crate) fn map_reqwest_err(err: reqwest::Error) -> TiviError {
    let mut source: Option<&(dyn std::error::Error + 'static)> = Some(&err);
    while let Some(cur) = source {
        if cur.is::<CleartextRedirectMarker>() {
            return TiviError::CleartextBlocked;
        }
        source = cur.source();
    }
    TiviError::Network {
        reason: sanitize_error_text(&err.to_string()),
    }
}

async fn fetch_bounded_bytes_once(
    client: &reqwest::Client,
    url: &str,
    max_bytes: usize,
    force_close: bool,
) -> Result<Vec<u8>, TiviError> {
    let mut req = client
        .get(url)
        .header(ACCEPT, "*/*")
        .header(ACCEPT_ENCODING, "identity");
    if force_close {
        req = req.header(CONNECTION, "close");
    }

    let mut resp = req.send().await.map_err(map_reqwest_err)?;
    if !resp.status().is_success() {
        return Err(TiviError::HttpStatus {
            status_code: resp.status().as_u16(),
        });
    }

    if let Some(len) = resp.content_length()
        && len > max_bytes as u64
    {
        return Err(TiviError::PayloadTooLarge);
    }

    let initial_cap = resp
        .content_length()
        .and_then(|l| usize::try_from(l).ok())
        .map(|l| l.min(1024 * 1024))
        .unwrap_or(8192);
    let mut out = Vec::with_capacity(initial_cap);

    while let Some(chunk) = resp.chunk().await.map_err(map_reqwest_err)? {
        if out.len().saturating_add(chunk.len()) > max_bytes {
            return Err(TiviError::PayloadTooLarge);
        }
        out.extend_from_slice(&chunk);
    }

    maybe_decompress_gzip(out, max_bytes)
}

pub async fn fetch_bounded_bytes(
    client: &reqwest::Client,
    url: &str,
    allow_cleartext_http: bool,
    max_bytes: usize,
) -> Result<Vec<u8>, TiviError> {
    validate_url_transport(url, allow_cleartext_http)?;

    match fetch_bounded_bytes_once(client, url, max_bytes, false).await {
        Ok(bytes) => Ok(bytes),
        Err(TiviError::Network { .. }) => {
            tokio::time::sleep(Duration::from_millis(350)).await;
            fetch_bounded_bytes_once(client, url, max_bytes, true).await
        }
        Err(err) => Err(err),
    }
}

pub async fn fetch_bounded_to_temp_file(
    client: &reqwest::Client,
    url: &str,
    allow_cleartext_http: bool,
    max_bytes: usize,
) -> Result<std::fs::File, TiviError> {
    validate_url_transport(url, allow_cleartext_http)?;

    let mut resp = client.get(url).send().await.map_err(map_reqwest_err)?;
    if !resp.status().is_success() {
        return Err(TiviError::HttpStatus {
            status_code: resp.status().as_u16(),
        });
    }

    if let Some(len) = resp.content_length()
        && len > max_bytes as u64
    {
        return Err(TiviError::PayloadTooLarge);
    }

    let mut file = tempfile::tempfile().map_err(|err| TiviError::Storage {
        reason: sanitize_error_text(&err.to_string()),
    })?;
    let mut total = 0usize;

    while let Some(chunk) = resp.chunk().await.map_err(map_reqwest_err)? {
        total = total.saturating_add(chunk.len());
        if total > max_bytes {
            return Err(TiviError::PayloadTooLarge);
        }
        file.write_all(&chunk).map_err(|err| TiviError::Storage {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    }

    file.seek(SeekFrom::Start(0))
        .map_err(|err| TiviError::Storage {
            reason: sanitize_error_text(&err.to_string()),
        })?;
    Ok(file)
}

/// Resolves a catch-up playback URL from a channel's base URL, catch-up mode, and optional template.
pub fn resolve_catchup_url(
    base_stream_url: &str,
    mode: CatchupMode,
    catchup_source: Option<&str>,
    start_ts: i64,
    end_ts: i64,
    now_ts: i64,
) -> Result<String, TiviError> {
    if mode == CatchupMode::None {
        return Err(TiviError::InvalidInput {
            reason: "Catch-up is not supported for this channel".to_string(),
        });
    }
    if end_ts <= start_ts {
        return Err(TiviError::InvalidInput {
            reason: "Catch-up end time must be after start time".to_string(),
        });
    }

    let duration_secs = end_ts - start_ts;
    let duration_mins = ((duration_secs + 59) / 60).max(1);
    let offset_secs = (now_ts - start_ts).max(0);
    let template_opt = catchup_source.map(str::trim).filter(|s| !s.is_empty());

    match mode {
        CatchupMode::None => unreachable!(),
        CatchupMode::Default => {
            if let Some(tpl) = template_opt {
                let substituted = substitute_catchup_placeholders(
                    tpl,
                    start_ts,
                    end_ts,
                    duration_secs,
                    duration_mins,
                    offset_secs,
                );
                Ok(resolve_relative_or_absolute(base_stream_url, &substituted))
            } else {
                Ok(append_query_params(
                    base_stream_url,
                    &format!("utc={start_ts}&lutc={now_ts}"),
                ))
            }
        }
        CatchupMode::Append => {
            let suffix = if let Some(tpl) = template_opt {
                substitute_catchup_placeholders(
                    tpl,
                    start_ts,
                    end_ts,
                    duration_secs,
                    duration_mins,
                    offset_secs,
                )
            } else {
                format!("utc={start_ts}&lutc={now_ts}")
            };
            Ok(append_catchup_suffix(base_stream_url, &suffix))
        }
        CatchupMode::Shift => {
            if let Some(tpl) = template_opt {
                let substituted = substitute_catchup_placeholders(
                    tpl,
                    start_ts,
                    end_ts,
                    duration_secs,
                    duration_mins,
                    offset_secs,
                );
                if substituted.contains("://") {
                    Ok(substituted)
                } else {
                    Ok(append_catchup_suffix(base_stream_url, &substituted))
                }
            } else {
                Ok(append_query_params(
                    base_stream_url,
                    &format!("utc={start_ts}&lutc={now_ts}"),
                ))
            }
        }
        CatchupMode::Flussonic => {
            if let Some(tpl) = template_opt {
                let substituted = substitute_catchup_placeholders(
                    tpl,
                    start_ts,
                    end_ts,
                    duration_secs,
                    duration_mins,
                    offset_secs,
                );
                return Ok(resolve_relative_or_absolute(base_stream_url, &substituted));
            }
            Ok(build_flussonic_archive_url(
                base_stream_url,
                start_ts,
                duration_secs,
            ))
        }
        CatchupMode::Xtream => {
            if let Some(tpl) = template_opt {
                let substituted = substitute_catchup_placeholders(
                    tpl,
                    start_ts,
                    end_ts,
                    duration_secs,
                    duration_mins,
                    offset_secs,
                );
                if substituted.contains("://") {
                    return Ok(substituted);
                }
                return Ok(append_catchup_suffix(base_stream_url, &substituted));
            }
            if let Some(xtream_url) =
                build_xtream_timeshift_url(base_stream_url, start_ts, duration_mins)
            {
                Ok(xtream_url)
            } else {
                Ok(append_query_params(
                    base_stream_url,
                    &format!("utc={start_ts}&lutc={now_ts}"),
                ))
            }
        }
    }
}

fn substitute_catchup_placeholders(
    template: &str,
    start_ts: i64,
    end_ts: i64,
    duration_secs: i64,
    duration_mins: i64,
    offset_secs: i64,
) -> String {
    let (year, month, day, hour, minute, second) = epoch_to_utc_ymdhms(start_ts);
    let (ey, em, ed, eh, emin, esec) = epoch_to_utc_ymdhms(end_ts);

    let start_s = start_ts.to_string();
    let end_s = end_ts.to_string();
    let dur_s = duration_secs.to_string();
    let dur_m = duration_mins.to_string();
    let off_s = offset_secs.to_string();

    let y4 = format!("{year:04}");
    let m2 = format!("{month:02}");
    let d2 = format!("{day:02}");
    let h2 = format!("{hour:02}");
    let min2 = format!("{minute:02}");
    let s2 = format!("{second:02}");

    let ey4 = format!("{ey:04}");
    let em2 = format!("{em:02}");
    let ed2 = format!("{ed:02}");
    let eh2 = format!("{eh:02}");
    let emin2 = format!("{emin:02}");
    let es2 = format!("{esec:02}");

    let mut out = template.to_string();
    let replacements: &[(&str, &str)] = &[
        ("${start}", &start_s),
        ("{start}", &start_s),
        ("${utc}", &start_s),
        ("{utc}", &start_s),
        ("${timestamp}", &start_s),
        ("{timestamp}", &start_s),
        ("${end}", &end_s),
        ("{end}", &end_s),
        ("${utcend}", &end_s),
        ("{utcend}", &end_s),
        ("${duration}", &dur_s),
        ("{duration}", &dur_s),
        ("${duration_min}", &dur_m),
        ("{duration_min}", &dur_m),
        ("${offset}", &off_s),
        ("{offset}", &off_s),
        ("${Y}", &y4),
        ("{Y}", &y4),
        ("${m}", &m2),
        ("{m}", &m2),
        ("${d}", &d2),
        ("{d}", &d2),
        ("${H}", &h2),
        ("{H}", &h2),
        ("${M}", &min2),
        ("{M}", &min2),
        ("${S}", &s2),
        ("{S}", &s2),
        ("${eY}", &ey4),
        ("${em}", &em2),
        ("${ed}", &ed2),
        ("${eH}", &eh2),
        ("${eM}", &emin2),
        ("${eS}", &es2),
    ];

    for (needle, value) in replacements {
        if out.contains(needle) {
            out = out.replace(needle, value);
        }
    }
    out
}

fn resolve_relative_or_absolute(base_url: &str, candidate: &str) -> String {
    if candidate.contains("://") {
        return candidate.to_string();
    }
    if candidate.starts_with('?') || candidate.starts_with('&') {
        return append_catchup_suffix(base_url, candidate);
    }
    if candidate.starts_with('/')
        && let Some(scheme_pos) = base_url.find("://")
    {
        let after_scheme = &base_url[scheme_pos + 3..];
        let host_end = after_scheme
            .find(['/', '?', '#'])
            .map(|p| scheme_pos + 3 + p)
            .unwrap_or(base_url.len());
        return format!("{}{candidate}", &base_url[..host_end]);
    }
    append_catchup_suffix(base_url, candidate)
}

fn append_query_params(base_url: &str, query: &str) -> String {
    let clean_query = query.trim_start_matches(['?', '&']);
    if base_url.contains('?') {
        if base_url.ends_with('?') || base_url.ends_with('&') {
            format!("{base_url}{clean_query}")
        } else {
            format!("{base_url}&{clean_query}")
        }
    } else {
        format!("{base_url}?{clean_query}")
    }
}

fn append_catchup_suffix(base_url: &str, suffix: &str) -> String {
    if suffix.starts_with('?') || suffix.starts_with('&') {
        append_query_params(base_url, suffix)
    } else if base_url.contains('?') {
        format!("{base_url}&{suffix}")
    } else if suffix.contains('=') && !suffix.contains('/') {
        format!("{base_url}?{suffix}")
    } else {
        format!("{base_url}{suffix}")
    }
}

fn build_flussonic_archive_url(base_url: &str, start_ts: i64, duration_secs: i64) -> String {
    let (path_part, query_part) = match base_url.split_once('?') {
        Some((p, q)) => (p, Some(q)),
        None => (base_url, None),
    };
    let trimmed = path_part.trim_end_matches('/');
    let ext = if trimmed.ends_with(".ts") {
        "ts"
    } else {
        "m3u8"
    };
    let archive_base = match trimmed.rsplit_once('/') {
        Some((prefix, last))
            if last.ends_with(".m3u8") || last.ends_with(".ts") || last == "mpegts" =>
        {
            format!("{prefix}/archive-{start_ts}-{duration_secs}.{ext}")
        }
        _ => format!("{trimmed}/archive-{start_ts}-{duration_secs}.{ext}"),
    };
    match query_part {
        Some(q) if !q.is_empty() => format!("{archive_base}?{q}"),
        _ => archive_base,
    }
}

fn build_xtream_timeshift_url(base_url: &str, start_ts: i64, duration_mins: i64) -> Option<String> {
    let scheme_pos = base_url.find("://")?;
    let scheme_and_sep = &base_url[..scheme_pos + 3];
    let after_scheme = &base_url[scheme_pos + 3..];
    let (path_only, _) = after_scheme.split_once('?').unwrap_or((after_scheme, ""));
    let (host, path) = path_only.split_once('/')?;

    let segments: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
    // Typical Xtream live URL:
    //   http://host/live/user/pass/1234.m3u8  -> [live, user, pass, 1234.m3u8]
    //   http://host/user/pass/1234.ts         -> [user, pass, 1234.ts]
    let (user, pass, last_seg) = if segments.len() >= 4 && segments[0] == "live" {
        (segments[1], segments[2], segments[3])
    } else if segments.len() >= 3 {
        (segments[0], segments[1], segments[2])
    } else {
        return None;
    };

    let (stream_id, ext) = match last_seg.rsplit_once('.') {
        Some((id, e)) if !id.is_empty() && !e.is_empty() => (id, e),
        _ => (last_seg, "ts"),
    };

    let (year, month, day, hour, minute, _) = epoch_to_utc_ymdhms(start_ts);
    Some(format!(
        "{scheme_and_sep}{host}/timeshift/{user}/{pass}/{duration_mins}/{year:04}-{month:02}-{day:02}:{hour:02}-{minute:02}/{stream_id}.{ext}"
    ))
}

/// Converts a UTC civil date-time to Unix epoch seconds using Howard Hinnant's algorithm.
pub fn utc_ymdhms_to_epoch(
    year: i64,
    month: u32,
    day: u32,
    hour: u32,
    minute: u32,
    second: u32,
) -> Option<i64> {
    if !(1..=12).contains(&month)
        || !(1..=31).contains(&day)
        || hour > 23
        || minute > 59
        || second > 60
    {
        return None;
    }
    let y = year - i64::from(month <= 2);
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let m_adj = i64::from(month) + if month > 2 { -3 } else { 9 };
    let doy = (153 * m_adj + 2) / 5 + i64::from(day) - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;

    Some(days * 86_400 + i64::from(hour) * 3_600 + i64::from(minute) * 60 + i64::from(second))
}

/// Converts Unix epoch seconds into `(year, month, day, hour, minute, second)` in UTC.
pub fn epoch_to_utc_ymdhms(epoch_secs: i64) -> (i64, u32, u32, u32, u32, u32) {
    let days = epoch_secs.div_euclid(86_400);
    let secs_of_day = epoch_secs.rem_euclid(86_400) as u32;
    let hour = secs_of_day / 3_600;
    let minute = (secs_of_day % 3_600) / 60;
    let second = secs_of_day % 60;

    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let month = (mp + if mp < 10 { 3 } else { -9 }) as u32;
    let year = y + i64::from(month <= 2);

    (year, month, day, hour, minute, second)
}

#[cfg(test)]
mod http_decode_tests {
    use super::*;
    use flate2::Compression;
    use flate2::write::GzEncoder;

    #[test]
    fn maybe_decompress_gzip_handles_plain_valid_and_corrupt_gzip()
    -> Result<(), Box<dyn std::error::Error>> {
        let plain = br#"{"user_info":{"auth":1}}"#.to_vec();
        let out_plain = maybe_decompress_gzip(plain.clone(), 1024)?;
        assert_eq!(out_plain, plain);

        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(&plain)?;
        let gz = enc.finish()?;
        let out_gz = maybe_decompress_gzip(gz, 1024)?;
        assert_eq!(out_gz, plain);

        let corrupt = vec![0x1f, 0x8b, 0x08, 0x00, 0xff, 0xee];
        let out_corrupt = maybe_decompress_gzip(corrupt.clone(), 1024)?;
        assert_eq!(out_corrupt, corrupt);
        Ok(())
    }
}
