use std::io::Write;
use std::time::Instant;

use flate2::Compression;
use flate2::write::GzEncoder;
use tivi_core::TiviError;
use tivi_core::models::{CatchupMode, StreamKind};
use tivi_core::parsers::m3u::{detect_xtream_get_php_url, parse_m3u_reader, parse_m3u_str};
use tivi_core::parsers::stalker::{
    StalkerCredentials, fetch_stalker_catalog, resolve_stalker_link,
};
use tivi_core::parsers::xmltv::{
    parse_xmltv_reader, parse_xmltv_timestamp, stream_xmltv_reader, stream_xmltv_reader_with_limits,
};
use tivi_core::parsers::xtream::{
    XtreamCredentials, fetch_xtream_catalog, fetch_xtream_series_info, parse_xtream_payloads,
    parse_xtream_series_info,
};
use tivi_core::parsers::{
    MAX_PLAYLIST_PAYLOAD_BYTES, build_http_client, fetch_bounded_bytes, resolve_catchup_url,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

#[test]
fn m3u_parses_attributes_extgrp_vod_get_php_and_rejects_corrupt() {
    let fixture = r#"#EXTM3U url-tvg="https://epg.example.com/guide.xml.gz"
#EXTINF:-1 tvg-id="espn.us" tvg-name="ESPN HD" tvg-chno="101" tvg-logo="https://img.example.com/espn.png" group-title="Sports, Live" catchup="flussonic" catchup-days="5",ESPN HD (US)
https://cdn.example.com/espn/index.m3u8
#EXTINF:-1 tvg-id="bbc1.uk" catchup="append" catchup-source="?utc={utc}&dur=${duration}"
#EXTGRP:UK Entertainment
https://cdn.example.com/bbc1/live.ts
#EXTINF:5400 tvg-logo="https://img.example.com/inception.jpg" group-title="Sci-Fi Movies",Inception (2010)
https://cdn.example.com/vod/inception.mkv?token=abc123
#EXTINF:3600 group-title="Action",Speed.mp4
https://cdn.example.com/vod/speed.mp4
"#;

    let catalog = parse_m3u_str("pl-m3u-1", fixture).expect("M3U parse should succeed");
    assert_eq!(
        catalog.discovered_epg_url.as_deref(),
        Some("https://epg.example.com/guide.xml.gz")
    );
    assert_eq!(catalog.live_channels.len(), 2);
    assert_eq!(catalog.vod_movies.len(), 2);
    assert_eq!(catalog.categories.len(), 4);

    let espn = &catalog.live_channels[0];
    assert_eq!(espn.name, "ESPN HD (US)");
    assert_eq!(espn.category_name, "Sports, Live");
    assert_eq!(espn.stream_number, Some(101));
    assert_eq!(espn.epg_channel_id.as_deref(), Some("espn.us"));
    assert_eq!(espn.catchup_mode, CatchupMode::Flussonic);
    assert_eq!(espn.catchup_days, 5);

    let bbc = &catalog.live_channels[1];
    assert_eq!(bbc.category_name, "UK Entertainment");
    assert_eq!(bbc.catchup_mode, CatchupMode::Append);
    assert_eq!(
        bbc.catchup_source.as_deref(),
        Some("?utc={utc}&dur=${duration}")
    );

    let inception = &catalog.vod_movies[0];
    assert_eq!(inception.title, "Inception (2010)");
    assert_eq!(inception.container_extension.as_deref(), Some("mkv"));
    assert_eq!(inception.duration_secs, Some(5400));

    // Deterministic IDs across repeated parses.
    let catalog2 = parse_m3u_str("pl-m3u-1", fixture).expect("second parse should succeed");
    assert_eq!(catalog.live_channels[0].id, catalog2.live_channels[0].id);
    assert_eq!(catalog.vod_movies[0].id, catalog2.vod_movies[0].id);

    // Xtream get.php recognition.
    let xt = detect_xtream_get_php_url(
        "https://provider.example.com:8443/get.php?username=alice&password=secret&type=m3u_plus&output=ts",
    )
    .expect("should detect Xtream get.php URL");
    assert_eq!(xt.server_url, "https://provider.example.com:8443");
    assert_eq!(xt.username, "alice");
    assert_eq!(xt.password, "secret");

    // Corrupt HTML error page fails cleanly.
    let corrupt = parse_m3u_str("pl-1", "<html><body>502 Bad Gateway</body></html>");
    assert!(matches!(corrupt, Err(TiviError::Parse { .. })));
}

#[test]
fn m3u_enforces_64_mib_payload_cap() {
    struct OversizedZeroReader {
        remaining: usize,
    }
    impl std::io::Read for OversizedZeroReader {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            if self.remaining == 0 {
                return Ok(0);
            }
            let n = buf.len().min(self.remaining);
            buf[..n].fill(b' ');
            self.remaining -= n;
            Ok(n)
        }
    }

    let reader = OversizedZeroReader {
        remaining: MAX_PLAYLIST_PAYLOAD_BYTES + 1024,
    };
    let res = parse_m3u_reader("pl-big", reader);
    assert!(matches!(res, Err(TiviError::PayloadTooLarge)));
}

#[test]
fn m3u_parses_25000_entries_quickly() {
    let mut m3u = String::with_capacity(25_000 * 140);
    m3u.push_str("#EXTM3U\n");
    for i in 0..25_000 {
        m3u.push_str(&format!(
            "#EXTINF:-1 tvg-id=\"ch{i}.tv\" tvg-chno=\"{i}\" group-title=\"Group {}\",Channel {i}\nhttps://cdn.example.com/live/{i}/index.m3u8\n",
            i % 40
        ));
    }

    let start = Instant::now();
    let catalog = parse_m3u_reader("pl-perf", m3u.as_bytes()).expect("25k M3U parse must succeed");
    let elapsed = start.elapsed();

    assert_eq!(catalog.live_channels.len(), 25_000);
    assert_eq!(catalog.categories.len(), 40);
    eprintln!("25k M3U parsed in {:?}", elapsed);
    let max_ms = if cfg!(debug_assertions) { 1_500 } else { 150 };
    assert!(
        elapsed.as_millis() < max_ms,
        "25k M3U took too long: {elapsed:?} (limit {max_ms}ms)"
    );
}

#[test]
fn xmltv_parses_timezones_entities_malformed_skips_and_100k_gzipped_fixture() {
    assert_eq!(
        parse_xmltv_timestamp("20250115143000 +0200"),
        parse_xmltv_timestamp("20250115123000 +0000")
    );
    assert_eq!(
        parse_xmltv_timestamp("20250115073000 -0500"),
        parse_xmltv_timestamp("20250115123000 Z")
    );
    assert_eq!(
        parse_xmltv_timestamp("20250115180000 +05:30"),
        parse_xmltv_timestamp("20250115123000")
    );
    assert_eq!(parse_xmltv_timestamp("not-a-date"), None);

    let xml = r#"<?xml version="1.0" encoding="UTF-8"?>
<tv>
  <programme start="20250115140000 +0200" stop="20250115150000 +0200" channel="espn.us">
    <title>Tom &amp; Jerry &#39;Special&#39;</title>
    <desc><![CDATA[Animated classic <HD>]]></desc>
    <category>Kids</category>
  </programme>
  <programme start="bad-time" stop="20250115160000 +0000" channel="espn.us">
    <title>Skipped Bad Start</title>
  </programme>
  <programme start="20250115160000 +0000" stop="20250115150000 +0000" channel="espn.us">
    <title>Skipped End Before Start</title>
  </programme>
  <programme start="20250115160000 +0000" stop="20250115170000 +0000" channel="">
    <title>Skipped Empty Channel</title>
  </programme>
</tv>"#;

    let programs = parse_xmltv_reader(xml.as_bytes()).expect("XMLTV parse should succeed");
    assert_eq!(programs.len(), 1);
    assert_eq!(programs[0].title, "Tom & Jerry 'Special'");
    assert_eq!(
        programs[0].description.as_deref(),
        Some("Animated classic <HD>")
    );
    assert_eq!(programs[0].category.as_deref(), Some("Kids"));
    assert_eq!(
        programs[0].start_ts,
        parse_xmltv_timestamp("20250115120000 Z").unwrap()
    );
    assert_eq!(programs[0].end_ts - programs[0].start_ts, 3600);

    // Build 100,000-program .xml.gz fixture.
    let mut encoder = GzEncoder::new(Vec::with_capacity(4 * 1024 * 1024), Compression::fast());
    encoder.write_all(b"<?xml version=\"1.0\"?><tv>\n").unwrap();
    for i in 0..100_000u32 {
        let day = (i % 28) + 1;
        let hour = i % 23;
        let ch = i % 500;
        let line = format!(
            "<programme start=\"202501{day:02}{hour:02}0000 +0000\" stop=\"202501{day:02}{:02}0000 +0000\" channel=\"ch{ch}.tv\"><title>Show {i}</title><category>News</category></programme>\n",
            hour + 1
        );
        encoder.write_all(line.as_bytes()).unwrap();
    }
    encoder.write_all(b"</tv>\n").unwrap();
    let gz_bytes = encoder.finish().unwrap();

    // Enforce small decompressed limit test -> PayloadTooLarge.
    let cap_res = stream_xmltv_reader_with_limits(
        gz_bytes.as_slice(),
        1000,
        128 * 1024 * 1024,
        1024 * 1024,
        |_| Ok(()),
    );
    assert!(matches!(cap_res, Err(TiviError::PayloadTooLarge)));

    let start = Instant::now();
    let mut batch_count = 0usize;
    let total = stream_xmltv_reader(gz_bytes.as_slice(), 2_000, |batch| {
        batch_count += batch.len();
        Ok(())
    })
    .expect("100k .xml.gz parse should succeed");
    let elapsed = start.elapsed();

    assert_eq!(total, 100_000);
    assert_eq!(batch_count, 100_000);
    eprintln!("100k .xml.gz parsed in {:?}", elapsed);
    let max_ms = if cfg!(debug_assertions) { 4_000 } else { 600 };
    assert!(
        elapsed.as_millis() < max_ms,
        "100k .xml.gz took unexpectedly long: {elapsed:?} (limit {max_ms}ms)"
    );
}

#[test]
fn xtream_handles_mixed_json_quirks_and_episode_maps() {
    let creds = XtreamCredentials {
        server_url: "https://iptv.example.com:8443",
        username: "alice",
        password: "secret",
        user_agent: None,
        allow_cleartext_http: false,
    };

    let live_cats = br#"[{"category_id": 10, "category_name": "Sports"}]"#;
    let vod_cats = br#"[{"category_id": "20", "category_name": "Movies"}]"#;
    let series_cats = br#"[{"category_id": 30, "category_name": "Drama"}]"#;
    let live_streams = br#"[
        {"stream_id": 1001, "name": "Live One", "num": "1", "category_id": 10, "epg_channel_id": "one.tv", "tv_archive": "1", "tv_archive_duration": 3},
        {"stream_id": "1002", "name": "Live Direct", "num": 2, "category_id": null, "direct_source": "https://cdn.example.com/direct.m3u8", "tv_archive": 0}
    ]"#;
    let vod_streams = br#"[
        {"stream_id": "2001", "name": "Space Film", "rating": "8.5", "added": "1700000000", "category_id": 20, "container_extension": "mkv"},
        {"stream_id": 2002, "name": "Null Rating Film", "rating": "N/A", "rating_5based": 4.0, "added": 1700000100, "category_id": "20"}
    ]"#;
    let series = br#"[
        {"series_id": 3001, "name": "The Show", "backdrop_path": ["https://img.example.com/bg1.jpg"], "rating": 9.1, "year": "2023-04-01", "category_id": "30"}
    ]"#;

    let catalog = parse_xtream_payloads(
        "pl-xt",
        &creds,
        live_cats,
        vod_cats,
        series_cats,
        live_streams,
        vod_streams,
        series,
    )
    .expect("Xtream quirks parse must succeed");

    assert_eq!(catalog.live_channels.len(), 2);
    assert_eq!(
        catalog.live_channels[0].stream_url,
        "https://iptv.example.com:8443/live/alice/secret/1001.m3u8"
    );
    assert_eq!(catalog.live_channels[0].catchup_mode, CatchupMode::Xtream);
    assert_eq!(catalog.live_channels[0].catchup_days, 3);
    assert_eq!(
        catalog.live_channels[1].stream_url,
        "https://cdn.example.com/direct.m3u8"
    );
    assert_eq!(catalog.vod_movies[0].rating, Some(8.5));
    assert_eq!(catalog.vod_movies[1].rating, Some(8.0));
    assert_eq!(catalog.vod_movies[1].container_extension, None);
    assert_eq!(
        catalog.vod_series[0].backdrop_url.as_deref(),
        Some("https://img.example.com/bg1.jpg")
    );
    assert_eq!(catalog.vod_series[0].year, Some(2023));

    // Nested season-keyed episodes map.
    let series_info_json = br#"{
        "info": {"name": "The Show", "backdrop_path": "https://img.example.com/bg2.jpg", "rating": "8.9"},
        "episodes": {
            "2": [{"id": 902, "episode_num": "1", "title": "S2E1", "container_extension": "mkv", "season": 2, "info": {"duration_secs": "2700"}}],
            "1": [{"id": "901", "episode_num": 1, "title": "Pilot", "container_extension": "mp4", "season": "1"}]
        }
    }"#;
    let (meta, eps) =
        parse_xtream_series_info("pl-xt", &creds, "series-db-1", series_info_json).unwrap();
    assert_eq!(
        meta.unwrap().backdrop_path.as_deref(),
        Some("https://img.example.com/bg2.jpg")
    );
    assert_eq!(eps.len(), 2);
    assert_eq!(eps[0].season_number, 1);
    assert_eq!(eps[0].title, "Pilot");
    assert_eq!(
        eps[0].stream_url,
        "https://iptv.example.com:8443/series/alice/secret/901.mp4"
    );
    assert_eq!(eps[1].season_number, 2);
    assert_eq!(eps[1].duration_secs, Some(2700));
}

#[test]
fn catchup_url_templates_resolve_all_modes() {
    let start = 1_700_000_000i64; // 2023-11-14T22:13:20Z
    let end = start + 3_600;
    let now = end + 1_200;

    let def_url = resolve_catchup_url(
        "https://cdn.example.com/live/10/index.m3u8",
        CatchupMode::Default,
        Some("https://archive.example.com/ch10?start=${start}&dur={duration}&d=${Y}-${m}-${d}"),
        start,
        end,
        now,
    )
    .unwrap();
    assert_eq!(
        def_url,
        "https://archive.example.com/ch10?start=1700000000&dur=3600&d=2023-11-14"
    );

    let app_url = resolve_catchup_url(
        "https://cdn.example.com/live/10.ts?token=xyz",
        CatchupMode::Append,
        Some("?utc={utc}&duration=${duration}"),
        start,
        end,
        now,
    )
    .unwrap();
    assert_eq!(
        app_url,
        "https://cdn.example.com/live/10.ts?token=xyz&utc=1700000000&duration=3600"
    );

    let flus_url = resolve_catchup_url(
        "https://cdn.example.com/ch1/index.m3u8",
        CatchupMode::Flussonic,
        None,
        start,
        end,
        now,
    )
    .unwrap();
    assert_eq!(
        flus_url,
        "https://cdn.example.com/ch1/archive-1700000000-3600.m3u8"
    );

    let xt_url = resolve_catchup_url(
        "https://panel.example.com/live/user1/pass1/555.m3u8",
        CatchupMode::Xtream,
        None,
        start,
        end,
        now,
    )
    .unwrap();
    assert_eq!(
        xt_url,
        "https://panel.example.com/timeshift/user1/pass1/60/2023-11-14:22-13/555.m3u8"
    );
}

#[tokio::test]
async fn mock_http_tests_xtream_stalker_cleartext_and_caps() {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let base_url = format!("http://127.0.0.1:{}", addr.port());

    let server_task = tokio::spawn(async move {
        loop {
            let Ok((mut socket, _)) = listener.accept().await else {
                break;
            };
            tokio::spawn(async move {
                let mut buf = vec![0u8; 8192];
                let Ok(n) = socket.read(&mut buf).await else {
                    return;
                };
                let req = String::from_utf8_lossy(&buf[..n]);
                let first_line = req.lines().next().unwrap_or("");
                let path = first_line.split_whitespace().nth(1).unwrap_or("/");

                let (status, body) = if path.contains("oversized") {
                    let headers = format!(
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        MAX_PLAYLIST_PAYLOAD_BYTES + 100
                    );
                    let _ = socket.write_all(headers.as_bytes()).await;
                    return;
                } else if path.contains("fail500") {
                    (
                        "500 Internal Server Error",
                        r#"{"error":"boom"}"#.to_string(),
                    )
                } else if path.contains("player_api.php") {
                    if path.contains("password=bad") {
                        ("200 OK", r#"{"user_info":{"auth":0}}"#.to_string())
                    } else if path.contains("action=get_live_categories") {
                        (
                            "200 OK",
                            r#"[{"category_id":"1","category_name":"News"}]"#.to_string(),
                        )
                    } else if path.contains("action=get_vod_categories")
                        || path.contains("action=get_series_categories")
                    {
                        ("200 OK", "[]".to_string())
                    } else if path.contains("action=get_live_streams") {
                        (
                            "200 OK",
                            r#"[{"stream_id":77,"name":"Mock News","num":1,"category_id":"1","tv_archive":1,"tv_archive_duration":2}]"#.to_string(),
                        )
                    } else if path.contains("action=get_series_info") {
                        (
                            "200 OK",
                            r#"{"info":{"name":"Mock Series"},"episodes":{"1":[{"id":501,"episode_num":1,"title":"Ep1","container_extension":"mp4"}]}}"#.to_string(),
                        )
                    } else if path.contains("action=get_vod_streams")
                        || path.contains("action=get_series")
                    {
                        ("200 OK", "[]".to_string())
                    } else {
                        ("200 OK", r#"{"user_info":{"auth":1}}"#.to_string())
                    }
                } else if path.contains("portal.php") {
                    if path.contains("action=handshake") {
                        ("200 OK", r#"{"js":{"token":"tok-mag-1"}}"#.to_string())
                    } else if path.contains("action=get_profile") {
                        ("200 OK", r#"{"js":{"id":"42","status":1}}"#.to_string())
                    } else if path.contains("action=get_genres") {
                        (
                            "200 OK",
                            r#"{"js":[{"id":"10","title":"General"}]}"#.to_string(),
                        )
                    } else if path.contains("action=get_all_channels") {
                        (
                            "200 OK",
                            r#"{"js":{"data":[{"id":101,"name":"MAG One","number":"1","tv_genre_id":10,"cmd":"ffmpeg http://127.0.0.1/live/101.ts","enable_tv_archive":1}]}}"#.to_string(),
                        )
                    } else if path.contains("action=get_categories") {
                        (
                            "200 OK",
                            r#"{"js":[{"id":"20","title":"Cinema"}]}"#.to_string(),
                        )
                    } else if path.contains("action=get_ordered_list") {
                        (
                            "200 OK",
                            r#"{"js":{"total_items":1,"max_page_items":14,"data":[{"id":888,"name":"Stalker Movie","category_id":"20","cmd":"/media/888.mkv","year":"2022","rating_imdb":"7.6"}]}}"#.to_string(),
                        )
                    } else if path.contains("action=create_link") {
                        (
                            "200 OK",
                            r#"{"js":{"cmd":"ffmpeg http://127.0.0.1/stream/resolved.m3u8"}}"#
                                .to_string(),
                        )
                    } else {
                        ("404 Not Found", "{}".to_string())
                    }
                } else {
                    ("404 Not Found", "{}".to_string())
                };

                let resp = format!(
                    "HTTP/1.1 {status}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
                let _ = socket.write_all(resp.as_bytes()).await;
            });
        }
    });

    // 1. Cleartext blocked when allow_cleartext_http == false.
    let blocked_creds = XtreamCredentials {
        server_url: &base_url,
        username: "u",
        password: "p",
        user_agent: None,
        allow_cleartext_http: false,
    };
    assert!(matches!(
        fetch_xtream_catalog("pl-x", &blocked_creds).await,
        Err(TiviError::CleartextBlocked)
    ));

    // 2. Bad auth returns Unauthorized.
    let bad_auth = XtreamCredentials {
        server_url: &base_url,
        username: "u",
        password: "bad",
        user_agent: None,
        allow_cleartext_http: true,
    };
    assert!(matches!(
        fetch_xtream_catalog("pl-x", &bad_auth).await,
        Err(TiviError::Unauthorized)
    ));

    // 3. Valid Xtream fetch succeeds.
    let ok_creds = XtreamCredentials {
        server_url: &base_url,
        username: "u",
        password: "good",
        user_agent: Some("TestAgent/1.0"),
        allow_cleartext_http: true,
    };
    let xt_cat = fetch_xtream_catalog("pl-x", &ok_creds).await.unwrap();
    assert_eq!(xt_cat.live_channels.len(), 1);
    assert_eq!(xt_cat.live_channels[0].name, "Mock News");

    let (_, eps) = fetch_xtream_series_info("pl-x", &ok_creds, "1", "s-1")
        .await
        .unwrap();
    assert_eq!(eps.len(), 1);

    // 4. Stalker cleartext blocked when disabled.
    let stalker_blocked = StalkerCredentials {
        portal_url: &base_url,
        mac: "00:1A:79:AA:BB:CC",
        user_agent: None,
        allow_cleartext_http: false,
    };
    assert!(matches!(
        fetch_stalker_catalog("pl-s", &stalker_blocked).await,
        Err(TiviError::CleartextBlocked)
    ));

    // 5. Stalker handshake, genres, channels, VOD, and create_link succeed.
    let stalker_ok = StalkerCredentials {
        portal_url: &base_url,
        mac: "00:1A:79:AA:BB:CC",
        user_agent: None,
        allow_cleartext_http: true,
    };
    let st_cat = fetch_stalker_catalog("pl-s", &stalker_ok).await.unwrap();
    assert_eq!(st_cat.categories.len(), 2);
    assert_eq!(st_cat.live_channels.len(), 1);
    assert_eq!(st_cat.live_channels[0].name, "MAG One");
    assert_eq!(
        st_cat.live_channels[0].stream_url,
        "http://127.0.0.1/live/101.ts"
    );
    assert_eq!(st_cat.vod_movies.len(), 1);
    assert_eq!(st_cat.vod_movies[0].title, "Stalker Movie");
    assert_eq!(st_cat.vod_movies[0].year, Some(2022));
    assert_eq!(st_cat.vod_movies[0].rating, Some(7.6));

    let resolved = resolve_stalker_link(&stalker_ok, "vod", "/media/888.mkv")
        .await
        .unwrap();
    assert_eq!(resolved, "http://127.0.0.1/stream/resolved.m3u8");

    // 6. HTTP 500 & 64 MiB Content-Length rejection.
    let client = build_http_client(None, true).unwrap();
    assert!(matches!(
        fetch_bounded_bytes(
            &client,
            &format!("{base_url}/fail500"),
            true,
            MAX_PLAYLIST_PAYLOAD_BYTES
        )
        .await,
        Err(TiviError::HttpStatus { status_code: 500 })
    ));
    assert!(matches!(
        fetch_bounded_bytes(
            &client,
            &format!("{base_url}/oversized"),
            true,
            MAX_PLAYLIST_PAYLOAD_BYTES
        )
        .await,
        Err(TiviError::PayloadTooLarge)
    ));

    // Ensure StreamKind enum is exercised cleanly.
    assert_eq!(StreamKind::Live.as_db_str(), "LIVE");

    server_task.abort();
}
