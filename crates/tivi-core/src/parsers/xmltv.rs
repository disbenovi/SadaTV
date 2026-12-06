use std::io::{BufReader, Cursor, Read};

use flate2::read::MultiGzDecoder;
use quick_xml::Reader;
use quick_xml::events::Event;

use crate::models::ParsedEpgProgram;
use crate::parsers::{
    BoundedReader, MAX_XMLTV_COMPRESSED_BYTES, MAX_XMLTV_DECOMPRESSED_BYTES,
    is_payload_too_large_io_err, utc_ymdhms_to_epoch,
};
use crate::{TiviError, sanitize_error_text};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ActiveField {
    None,
    Title,
    Desc,
    Category,
}

/// Parses an XMLTV stream (plain `.xml` or gzipped `.xml.gz`) into a `Vec<ParsedEpgProgram>`.
pub fn parse_xmltv_reader<R: Read>(reader: R) -> Result<Vec<ParsedEpgProgram>, TiviError> {
    let mut all = Vec::new();
    stream_xmltv_reader(reader, 2_000, |batch| {
        all.extend(batch);
        Ok(())
    })?;
    Ok(all)
}

/// Streams an XMLTV payload (`.xml` or `.xml.gz`) in bounded batches, enforcing
/// 128 MiB compressed / 512 MiB decompressed caps.
pub fn stream_xmltv_reader<R: Read, F>(
    reader: R,
    batch_size: usize,
    on_batch: F,
) -> Result<u32, TiviError>
where
    F: FnMut(Vec<ParsedEpgProgram>) -> Result<(), TiviError>,
{
    stream_xmltv_reader_with_limits(
        reader,
        batch_size,
        MAX_XMLTV_COMPRESSED_BYTES,
        MAX_XMLTV_DECOMPRESSED_BYTES,
        on_batch,
    )
}

pub fn stream_xmltv_reader_with_limits<R: Read, F>(
    mut reader: R,
    batch_size: usize,
    max_compressed_bytes: usize,
    max_decompressed_bytes: usize,
    mut on_batch: F,
) -> Result<u32, TiviError>
where
    F: FnMut(Vec<ParsedEpgProgram>) -> Result<(), TiviError>,
{
    let mut magic = [0u8; 2];
    let mut magic_len = 0usize;
    while magic_len < 2 {
        let n = reader.read(&mut magic[magic_len..]).map_err(|err| {
            if is_payload_too_large_io_err(&err) {
                TiviError::PayloadTooLarge
            } else {
                TiviError::Parse {
                    reason: sanitize_error_text(&err.to_string()),
                }
            }
        })?;
        if n == 0 {
            break;
        }
        magic_len += n;
    }

    if magic_len == 0 {
        return Err(TiviError::Parse {
            reason: "Empty XMLTV payload".to_string(),
        });
    }

    let is_gzip = magic_len == 2 && magic[0] == 0x1f && magic[1] == 0x8b;
    let remaining_compressed = max_compressed_bytes.saturating_sub(magic_len);
    let bounded_raw = BoundedReader::new(reader, remaining_compressed);
    let chained = Cursor::new(magic[..magic_len].to_vec()).chain(bounded_raw);

    if is_gzip {
        let gz = MultiGzDecoder::new(BufReader::with_capacity(64 * 1024, chained));
        let bounded_decomp = BoundedReader::new(gz, max_decompressed_bytes);
        let buf_read = BufReader::with_capacity(64 * 1024, bounded_decomp);
        parse_xmltv_bufread(buf_read, batch_size, &mut on_batch)
    } else {
        let bounded_plain = BoundedReader::new(chained, max_decompressed_bytes);
        let buf_read = BufReader::with_capacity(64 * 1024, bounded_plain);
        parse_xmltv_bufread(buf_read, batch_size, &mut on_batch)
    }
}

fn parse_xmltv_bufread<B: std::io::BufRead, F>(
    buf_read: B,
    batch_size: usize,
    on_batch: &mut F,
) -> Result<u32, TiviError>
where
    F: FnMut(Vec<ParsedEpgProgram>) -> Result<(), TiviError>,
{
    let batch_cap = batch_size.max(1);
    let mut xml = Reader::from_reader(buf_read);
    xml.config_mut().trim_text(false);

    let mut event_buf = Vec::with_capacity(4096);
    let mut batch: Vec<ParsedEpgProgram> = Vec::with_capacity(batch_cap);
    let mut total_count: u32 = 0;
    let mut saw_tv_tag = false;

    let mut in_programme = false;
    let mut cur_channel = String::new();
    let mut cur_start: Option<i64> = None;
    let mut cur_stop: Option<i64> = None;
    let mut active_field = ActiveField::None;
    let mut title_buf = String::new();
    let mut desc_buf = String::new();
    let mut cat_buf = String::new();

    loop {
        event_buf.clear();
        let event = xml.read_event_into(&mut event_buf).map_err(map_xml_err)?;
        match event {
            Event::Eof => break,
            Event::Start(ref e) => {
                let name = e.name();
                let tag = name.as_ref();
                if tag == b"tv" {
                    saw_tv_tag = true;
                } else if tag == b"programme" {
                    in_programme = true;
                    cur_channel.clear();
                    cur_start = None;
                    cur_stop = None;
                    title_buf.clear();
                    desc_buf.clear();
                    cat_buf.clear();
                    active_field = ActiveField::None;

                    for attr in e.attributes().flatten() {
                        match attr.key.as_ref() {
                            b"channel" => {
                                if attr.value.contains(&b'&') {
                                    if let Ok(v) = attr.unescape_value() {
                                        cur_channel.push_str(v.trim());
                                    }
                                } else if let Ok(v) = std::str::from_utf8(&attr.value) {
                                    cur_channel.push_str(v.trim());
                                }
                            }
                            b"start" => {
                                if let Ok(v) = std::str::from_utf8(&attr.value) {
                                    cur_start = parse_xmltv_timestamp(v);
                                }
                            }
                            b"stop" => {
                                if let Ok(v) = std::str::from_utf8(&attr.value) {
                                    cur_stop = parse_xmltv_timestamp(v);
                                }
                            }
                            _ => {}
                        }
                    }
                } else if in_programme {
                    active_field = if tag == b"title" {
                        if title_buf.is_empty() {
                            ActiveField::Title
                        } else {
                            ActiveField::None
                        }
                    } else if tag == b"desc" {
                        if desc_buf.is_empty() {
                            ActiveField::Desc
                        } else {
                            ActiveField::None
                        }
                    } else if tag == b"category" {
                        if cat_buf.is_empty() {
                            ActiveField::Category
                        } else {
                            ActiveField::None
                        }
                    } else {
                        ActiveField::None
                    };
                }
            }
            Event::Empty(ref e) => {
                if e.name().as_ref() == b"tv" {
                    saw_tv_tag = true;
                }
            }
            Event::Text(ref e) => {
                if in_programme && active_field != ActiveField::None {
                    if e.as_ref().contains(&b'&') {
                        if let Ok(unescaped) = e.unescape() {
                            append_active_field(
                                active_field,
                                &unescaped,
                                &mut title_buf,
                                &mut desc_buf,
                                &mut cat_buf,
                            );
                        }
                    } else if let Ok(text) = std::str::from_utf8(e.as_ref()) {
                        append_active_field(
                            active_field,
                            text,
                            &mut title_buf,
                            &mut desc_buf,
                            &mut cat_buf,
                        );
                    }
                }
            }
            Event::CData(ref e) => {
                if in_programme
                    && active_field != ActiveField::None
                    && let Ok(text) = std::str::from_utf8(e.as_ref())
                {
                    append_active_field(
                        active_field,
                        text,
                        &mut title_buf,
                        &mut desc_buf,
                        &mut cat_buf,
                    );
                }
            }
            Event::End(ref e) => {
                let name = e.name();
                let tag = name.as_ref();
                if tag == b"programme" && in_programme {
                    in_programme = false;
                    active_field = ActiveField::None;

                    let title_trimmed = title_buf.trim();
                    if !cur_channel.is_empty()
                        && !title_trimmed.is_empty()
                        && let (Some(start_ts), Some(end_ts)) = (cur_start, cur_stop)
                        && end_ts > start_ts
                    {
                        let desc_trimmed = desc_buf.trim();
                        let cat_trimmed = cat_buf.trim();
                        batch.push(ParsedEpgProgram {
                            epg_channel_id: cur_channel.clone(),
                            title: title_trimmed.to_string(),
                            description: (!desc_trimmed.is_empty())
                                .then(|| desc_trimmed.to_string()),
                            category: (!cat_trimmed.is_empty()).then(|| cat_trimmed.to_string()),
                            start_ts,
                            end_ts,
                        });
                        total_count = total_count.saturating_add(1);

                        if batch.len() >= batch_cap {
                            let to_flush =
                                std::mem::replace(&mut batch, Vec::with_capacity(batch_cap));
                            on_batch(to_flush)?;
                        }
                    }
                } else if tag == b"title" || tag == b"desc" || tag == b"category" {
                    active_field = ActiveField::None;
                }
            }
            _ => {}
        }
    }

    if !saw_tv_tag && total_count == 0 && batch.is_empty() {
        return Err(TiviError::Parse {
            reason: "Input is not a valid XMLTV document".to_string(),
        });
    }

    if !batch.is_empty() {
        on_batch(batch)?;
    }

    Ok(total_count)
}

fn append_active_field(
    active: ActiveField,
    text: &str,
    title: &mut String,
    desc: &mut String,
    cat: &mut String,
) {
    match active {
        ActiveField::Title => title.push_str(text),
        ActiveField::Desc => desc.push_str(text),
        ActiveField::Category => cat.push_str(text),
        ActiveField::None => {}
    }
}

fn map_xml_err(err: quick_xml::Error) -> TiviError {
    if let quick_xml::Error::Io(ref io_err) = err
        && is_payload_too_large_io_err(io_err)
    {
        return TiviError::PayloadTooLarge;
    }
    TiviError::Parse {
        reason: sanitize_error_text(&err.to_string()),
    }
}

/// Parses an XMLTV timestamp (`YYYYMMDDHHMMSS +HHMM`, `YYYYMMDDHHMM +HHMM`, `Z`, or bare)
/// into raw UTC epoch seconds without heap allocation.
pub fn parse_xmltv_timestamp(raw: &str) -> Option<i64> {
    let trimmed = raw.trim().as_bytes();
    if trimmed.len() < 12 {
        return None;
    }

    let year = parse_digits(&trimmed[0..4])? as i64;
    let month = parse_digits(&trimmed[4..6])?;
    let day = parse_digits(&trimmed[6..8])?;
    let hour = parse_digits(&trimmed[8..10])?;
    let minute = parse_digits(&trimmed[10..12])?;

    let (second, rest_idx) =
        if trimmed.len() >= 14 && trimmed[12].is_ascii_digit() && trimmed[13].is_ascii_digit() {
            (parse_digits(&trimmed[12..14])?, 14)
        } else {
            (0u32, 12)
        };

    let local_epoch = utc_ymdhms_to_epoch(year, month, day, hour, minute, second)?;

    let tz_part = trimmed[rest_idx..].trim_ascii();
    let offset_secs = parse_tz_offset_secs(tz_part)?;
    Some(local_epoch - offset_secs)
}

fn parse_tz_offset_secs(tz: &[u8]) -> Option<i64> {
    if tz.is_empty() || tz.eq_ignore_ascii_case(b"Z") || tz.eq_ignore_ascii_case(b"UTC") {
        return Some(0);
    }
    let sign = match tz[0] {
        b'+' => 1i64,
        b'-' => -1i64,
        _ => return None,
    };
    let digits = &tz[1..];
    if digits.len() == 4 && digits.iter().all(u8::is_ascii_digit) {
        let hh = parse_digits(&digits[0..2])? as i64;
        let mm = parse_digits(&digits[2..4])? as i64;
        if hh > 23 || mm > 59 {
            return None;
        }
        return Some(sign * (hh * 3_600 + mm * 60));
    }
    if digits.len() == 5
        && digits[2] == b':'
        && digits[0].is_ascii_digit()
        && digits[1].is_ascii_digit()
        && digits[3].is_ascii_digit()
        && digits[4].is_ascii_digit()
    {
        let hh = parse_digits(&digits[0..2])? as i64;
        let mm = parse_digits(&digits[3..5])? as i64;
        if hh > 23 || mm > 59 {
            return None;
        }
        return Some(sign * (hh * 3_600 + mm * 60));
    }
    None
}

fn parse_digits(bytes: &[u8]) -> Option<u32> {
    let mut val = 0u32;
    for &b in bytes {
        if !b.is_ascii_digit() {
            return None;
        }
        val = val * 10 + u32::from(b - b'0');
    }
    Some(val)
}
