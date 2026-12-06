use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

use tempfile::TempDir;
use tivi_core::models::{
    AppSettings, DownloadMediaKind, DownloadStatus, DownloadSyncRule, DvrStatus, PlaylistInput,
    PlaylistKind, SearchScope, StreamKind, VirtualChannelItemInput, VodSortOrder,
};
use tivi_core::{TiviEngine, TiviError};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

fn test_engine(dir: &TempDir, name: &str, key_byte: u8) -> TiviEngine {
    let db_path = dir.path().join(name);
    TiviEngine::new(db_path.to_string_lossy().to_string(), vec![key_byte; 32])
        .expect("TiviEngine::new should succeed")
}

#[test]
fn transactional_refresh_rollback_and_metadata_preserves_credentials() {
    let dir = TempDir::new().unwrap();
    let engine = test_engine(&dir, "rollback.db", 0x11);

    let rt = tokio::runtime::Runtime::new().unwrap();
    let return_500 = Arc::new(AtomicBool::new(false));
    let flag_clone = Arc::clone(&return_500);

    let (base_url, server_handle) = rt.block_on(async move {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let url = format!("http://127.0.0.1:{}", addr.port());
        let handle = tokio::spawn(async move {
            loop {
                let Ok((mut socket, _)) = listener.accept().await else {
                    break;
                };
                let fail = flag_clone.load(Ordering::SeqCst);
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 4096];
                    let _ = socket.read(&mut buf).await;
                    let (status, body) = if fail {
                        ("500 Internal Server Error", "server error".to_string())
                    } else {
                        (
                            "200 OK",
                            "#EXTM3U\n#EXTINF:-1 tvg-id=\"ch1\" group-title=\"News\" catchup=\"flussonic\" catchup-days=\"3\",Alpha News\nhttp://127.0.0.1/live/alpha/index.m3u8\n#EXTINF:-1 tvg-id=\"ch2\" group-title=\"News\",Beta News\nhttp://127.0.0.1/live/beta/index.m3u8\n".to_string(),
                        )
                    };
                    let resp = format!(
                        "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = socket.write_all(resp.as_bytes()).await;
                });
            }
        });
        (url, handle)
    });

    let pl = engine
        .upsert_playlist(PlaylistInput {
            id: None,
            name: "Local M3U".to_string(),
            kind: PlaylistKind::M3u,
            server_url: format!("{base_url}/playlist.m3u?token=secret123"),
            username: None,
            password: None,
            stalker_mac: None,
            custom_epg_url: None,
            user_agent: Some("MyUA/1.0".to_string()),
            epg_offset_minutes: 0,
            allow_cleartext_http: true,
        })
        .unwrap();

    let refresh1 = engine.refresh_playlist(pl.id.clone()).unwrap();
    assert_eq!(refresh1.live_count, 2);

    let channels = engine
        .query_live_channels(Some(pl.id.clone()), None, None, true, None, 50, 0)
        .unwrap();
    assert_eq!(channels.len(), 2);
    let ch1 = &channels[0];
    let ch2 = &channels[1];
    let cat_id = ch1.category_id.clone().unwrap();

    // Set favorite, custom order, and watch history.
    engine
        .set_favorite(pl.id.clone(), ch1.id.clone(), StreamKind::Live, true)
        .unwrap();
    engine
        .reorder_category_channels(cat_id.clone(), vec![ch2.id.clone(), ch1.id.clone()])
        .unwrap();
    engine
        .record_watch_progress(
            pl.id.clone(),
            ch1.id.clone(),
            StreamKind::Live,
            0,
            0,
            1_700_000_000,
        )
        .unwrap();

    // Import valid XMLTV.
    let valid_xmltv = br#"<?xml version="1.0"?>
<tv>
  <programme start="20250115100000 +0000" stop="20250115110000 +0000" channel="ch1">
    <title>Morning News</title>
  </programme>
</tv>"#;
    let epg_cnt = engine
        .import_xmltv_bytes(pl.id.clone(), valid_xmltv.to_vec())
        .unwrap();
    assert_eq!(epg_cnt, 1);

    // Trigger HTTP 500 on playlist refresh -> must fail and preserve everything.
    return_500.store(true, Ordering::SeqCst);
    let err = engine.refresh_playlist(pl.id.clone());
    assert!(matches!(
        err,
        Err(TiviError::HttpStatus { status_code: 500 })
    ));

    // Trigger corrupt XMLTV -> must fail and preserve prior EPG.
    let bad_xml = engine.import_xmltv_bytes(pl.id.clone(), b"not valid xmltv".to_vec());
    assert!(matches!(bad_xml, Err(TiviError::Parse { .. })));

    // Verify channels, custom order, favorites, watch history, and EPG are 100% intact.
    let reordered = engine
        .query_live_channels(Some(pl.id.clone()), Some(cat_id), None, false, None, 50, 0)
        .unwrap();
    assert_eq!(reordered[0].id, ch2.id);
    assert_eq!(reordered[1].id, ch1.id);
    assert_eq!(engine.list_favorite_channels(false).unwrap().len(), 1);
    assert_eq!(
        engine
            .list_recent_live_channels(false, 1_736_936_000, 10)
            .unwrap()
            .len(),
        1
    );

    // Update metadata (+120 mins EPG offset) and ensure original credentials/URL still work when server recovers.
    let updated = engine
        .update_playlist_metadata(
            pl.id.clone(),
            "Renamed M3U".to_string(),
            Some("https://epg.example.com/custom.xml.gz".to_string()),
            Some("MyUA/2.0".to_string()),
            120,
            true,
            true,
        )
        .unwrap();
    assert_eq!(updated.name, "Renamed M3U");
    assert!(updated.has_custom_epg);
    assert_eq!(updated.epg_offset_minutes, 120);

    // Verify dynamic EPG offset (+7200s = 12:00..13:00 UTC instead of 10:00..11:00).
    let raw_start =
        tivi_core::parsers::xmltv::parse_xmltv_timestamp("20250115100000 +0000").unwrap();
    let shifted_start = raw_start + 7_200;
    let now_next = engine
        .get_now_next(vec![ch1.id.clone()], shifted_start + 600)
        .unwrap();
    assert_eq!(now_next[0].now.as_ref().unwrap().start_ts, shifted_start);

    // Catch-up source reverses the +120m offset back to raw provider UTC timestamp!
    let catchup = engine
        .resolve_catchup_source(ch1.id.clone(), shifted_start, shifted_start + 3600, false)
        .unwrap();
    assert!(catchup.uri.contains(&format!("archive-{raw_start}-3600")));

    // Server recovers -> preserved credentials still refresh!
    return_500.store(false, Ordering::SeqCst);
    let refresh2 = engine.refresh_playlist(pl.id.clone()).unwrap();
    assert_eq!(refresh2.live_count, 2);

    server_handle.abort();
}

#[test]
fn fts5_search_50k_items_under_15ms_and_hidden_lock_filtering() {
    let dir = TempDir::new().unwrap();
    let engine = test_engine(&dir, "fts50k.db", 0x22);

    let pl = engine
        .upsert_playlist(PlaylistInput {
            id: None,
            name: "Big 50k".to_string(),
            kind: PlaylistKind::M3u,
            server_url: "https://example.com/big.m3u".to_string(),
            username: None,
            password: None,
            stalker_mac: None,
            custom_epg_url: None,
            user_agent: None,
            epg_offset_minutes: 0,
            allow_cleartext_http: false,
        })
        .unwrap();

    let mut m3u = String::with_capacity(50_000 * 110);
    m3u.push_str("#EXTM3U\n");
    for i in 0..25_000 {
        let group = if i == 42 {
            "Adults Locked"
        } else {
            "General Live"
        };
        m3u.push_str(&format!(
            "#EXTINF:-1 tvg-id=\"c{i}\" group-title=\"{group}\",AlphaStream Channel {i}\nhttps://cdn.example.com/live/{i}.m3u8\n"
        ));
    }
    for i in 0..25_000 {
        m3u.push_str(&format!(
            "#EXTINF:5400 group-title=\"Cinema\",Quantum Odyssey {i}\nhttps://cdn.example.com/vod/{i}.mp4\n"
        ));
    }
    let res = engine.import_m3u_text(pl.id.clone(), m3u).unwrap();
    assert_eq!(res.live_count, 25_000);
    assert_eq!(res.movie_count, 25_000);

    // Lock the "Adults Locked" category.
    let live_cats = engine
        .list_categories(Some(pl.id.clone()), StreamKind::Live, true)
        .unwrap();
    let locked_cat = live_cats
        .iter()
        .find(|c| c.name == "Adults Locked")
        .unwrap()
        .clone();
    engine
        .set_category_lock(locked_cat.id.clone(), true)
        .unwrap();

    // Playback on locked channel must return Unauthorized when include_hidden == false.
    let locked_channels = engine
        .query_live_channels(
            Some(pl.id.clone()),
            Some(locked_cat.id.clone()),
            None,
            true,
            None,
            10,
            0,
        )
        .unwrap();
    assert_eq!(locked_channels.len(), 1);
    let locked_ch_id = locked_channels[0].id.clone();

    assert!(matches!(
        engine.resolve_playback_source(locked_ch_id.clone(), StreamKind::Live, false),
        Err(TiviError::Unauthorized)
    ));
    assert!(
        engine
            .resolve_playback_source(locked_ch_id.clone(), StreamKind::Live, true)
            .is_ok()
    );

    // Search across 50k items for "AlphaStream" and "Quantum" in < 15ms.
    let start = Instant::now();
    let hits = engine
        .search(
            "Quantum".to_string(),
            SearchScope::All,
            false,
            1_700_000_000,
            20,
        )
        .unwrap();
    let elapsed = start.elapsed();
    assert_eq!(hits.movie_hits.len(), 20);
    eprintln!(
        "FTS5 50k search elapsed: {:?} (reported {}ms)",
        elapsed, hits.elapsed_ms
    );
    let max_ms = if cfg!(debug_assertions) { 50 } else { 15 };
    assert!(
        elapsed.as_millis() < max_ms,
        "50k FTS5 search too slow: {elapsed:?}"
    );

    // Locked channel excluded from search when include_hidden == false, included when true.
    let hidden_search = engine
        .search(
            "AlphaStream Channel 42".to_string(),
            SearchScope::Live,
            false,
            1_700_000_000,
            10,
        )
        .unwrap();
    assert!(hidden_search.live_hits.iter().all(|h| h.id != locked_ch_id));

    let unlocked_search = engine
        .search(
            "AlphaStream Channel 42".to_string(),
            SearchScope::Live,
            true,
            1_700_000_000,
            10,
        )
        .unwrap();
    assert!(
        unlocked_search
            .live_hits
            .iter()
            .any(|h| h.id == locked_ch_id)
    );
}

#[test]
fn offline_playback_series_sync_planner_dvr_virtual_pin_and_backup() {
    let dir = TempDir::new().unwrap();
    let engine = test_engine(&dir, "full.db", 0x33);

    // Mock Xtream server for series & episodes.
    let rt = tokio::runtime::Runtime::new().unwrap();
    let (base_url, server_handle) = rt.block_on(async move {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let url = format!("http://127.0.0.1:{}", addr.port());
        let handle = tokio::spawn(async move {
            loop {
                let Ok((mut socket, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 4096];
                    let Ok(n) = socket.read(&mut buf).await else {
                        return;
                    };
                    let req = String::from_utf8_lossy(&buf[..n]);
                    let path = req.lines().next().unwrap_or("").split_whitespace().nth(1).unwrap_or("/");
                    let body = if path.contains("action=get_live_categories") {
                        r#"[{"category_id":"1","category_name":"Live"}]"#.to_string()
                    } else if path.contains("action=get_vod_categories") {
                        r#"[{"category_id":"2","category_name":"Movies"}]"#.to_string()
                    } else if path.contains("action=get_series_categories") {
                        r#"[{"category_id":"3","category_name":"Sci-Fi"}]"#.to_string()
                    } else if path.contains("action=get_live_streams") {
                        r#"[{"stream_id":10,"name":"Channel X","num":1,"category_id":"1"}]"#.to_string()
                    } else if path.contains("action=get_vod_streams") {
                        r#"[{"stream_id":20,"name":"Movie A","category_id":"2","container_extension":"mp4","rating":"8.2"}]"#.to_string()
                    } else if path.contains("action=get_series_info") {
                        r#"{"info":{"name":"Orbit","plot":"Space drama"},"episodes":{"1":[
                            {"id":101,"episode_num":1,"title":"Ep 1","container_extension":"mp4","info":{"duration_secs":1800}},
                            {"id":102,"episode_num":2,"title":"Ep 2","container_extension":"mp4","info":{"duration_secs":1800}},
                            {"id":103,"episode_num":3,"title":"Ep 3","container_extension":"mp4","info":{"duration_secs":1800}},
                            {"id":104,"episode_num":4,"title":"Ep 4","container_extension":"mp4","info":{"duration_secs":1800}},
                            {"id":105,"episode_num":5,"title":"Ep 5","container_extension":"mp4","info":{"duration_secs":1800}}
                        ]}}"#.to_string()
                    } else if path.contains("action=get_series") {
                        r#"[{"series_id":30,"name":"Orbit","category_id":"3","year":2024,"rating":9.0}]"#.to_string()
                    } else {
                        r#"{"user_info":{"auth":1}}"#.to_string()
                    };
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                    let _ = socket.write_all(resp.as_bytes()).await;
                });
            }
        });
        (url, handle)
    });

    let pl = engine
        .upsert_playlist(PlaylistInput {
            id: None,
            name: "Xtream Mock".to_string(),
            kind: PlaylistKind::Xtream,
            server_url: base_url,
            username: Some("alice".to_string()),
            password: Some("pass".to_string()),
            stalker_mac: None,
            custom_epg_url: None,
            user_agent: None,
            epg_offset_minutes: 0,
            allow_cleartext_http: true,
        })
        .unwrap();
    engine.refresh_playlist(pl.id.clone()).unwrap();

    // 1. Offline playback & watch progress threshold.
    let movies = engine
        .query_vod_movies(
            Some(pl.id.clone()),
            None,
            false,
            VodSortOrder::RatingDesc,
            10,
            0,
        )
        .unwrap();
    assert_eq!(movies.len(), 1);
    let movie_id = movies[0].id.clone();

    let dl_task = engine
        .enqueue_download(pl.id.clone(), movie_id.clone(), DownloadMediaKind::Movie)
        .unwrap();
    engine
        .update_download_progress(
            dl_task.id.clone(),
            DownloadStatus::Completed,
            10_000,
            Some(10_000),
            Some("file:///storage/movie_a.mp4".to_string()),
            None,
            1_700_000_000,
        )
        .unwrap();

    engine
        .record_watch_progress(
            pl.id.clone(),
            movie_id.clone(),
            StreamKind::Movie,
            30_000,
            100_000,
            1_700_000_010,
        )
        .unwrap();
    assert_eq!(engine.list_continue_watching(false, 10).unwrap().len(), 1);

    let playback = engine
        .resolve_playback_source(movie_id.clone(), StreamKind::Movie, false)
        .unwrap();
    assert!(playback.is_local_offline);
    assert_eq!(playback.uri, "file:///storage/movie_a.mp4");
    assert_eq!(playback.resume_position_ms, 30_000);

    // 95% threshold marks watched and removes from Continue Watching.
    engine
        .record_watch_progress(
            pl.id.clone(),
            movie_id.clone(),
            StreamKind::Movie,
            95_000,
            100_000,
            1_700_000_020,
        )
        .unwrap();
    assert!(engine.list_continue_watching(false, 10).unwrap().is_empty());

    // 2. Series detail & auto-download sync planner (keep_unwatched_count = 3, delete_watched = true).
    let series_list = engine
        .query_vod_series(
            Some(pl.id.clone()),
            None,
            false,
            VodSortOrder::Default,
            10,
            0,
        )
        .unwrap();
    let series_id = series_list[0].id.clone();
    let detail = engine
        .get_vod_series_detail(series_id.clone(), true)
        .unwrap();
    assert_eq!(detail.episodes.len(), 5);

    // Ep 1: downloaded & watched -> DELETE
    let ep1_dl = engine
        .enqueue_download(
            pl.id.clone(),
            detail.episodes[0].id.clone(),
            DownloadMediaKind::Episode,
        )
        .unwrap();
    engine
        .update_download_progress(
            ep1_dl.id.clone(),
            DownloadStatus::Completed,
            5_000,
            Some(5_000),
            Some("file:///storage/ep1.mp4".to_string()),
            None,
            1_700_000_030,
        )
        .unwrap();
    engine
        .record_watch_progress(
            pl.id.clone(),
            detail.episodes[0].id.clone(),
            StreamKind::Episode,
            1_750_000,
            1_800_000,
            1_700_000_040,
        )
        .unwrap();

    // Ep 2: downloaded & unwatched (already satisfied, counts toward keep=3).
    let ep2_dl = engine
        .enqueue_download(
            pl.id.clone(),
            detail.episodes[1].id.clone(),
            DownloadMediaKind::Episode,
        )
        .unwrap();
    engine
        .update_download_progress(
            ep2_dl.id.clone(),
            DownloadStatus::Completed,
            5_000,
            Some(5_000),
            Some("cache://ep2_hls_key".to_string()),
            None,
            1_700_000_050,
        )
        .unwrap();
    let ep2_src = engine
        .resolve_playback_source(detail.episodes[1].id.clone(), StreamKind::Episode, false)
        .unwrap();
    assert!(ep2_src.is_local_offline);
    assert_eq!(ep2_src.offline_cache_key.as_deref(), Some("ep2_hls_key"));

    engine
        .upsert_download_sync_rule(DownloadSyncRule {
            series_id: series_id.clone(),
            playlist_id: pl.id.clone(),
            series_title: "Orbit".to_string(),
            enabled: true,
            keep_unwatched_count: 3,
            delete_watched: true,
            wifi_only: true,
            updated_at: 1_700_000_060,
        })
        .unwrap();

    let plan = engine.compute_download_sync_plan().unwrap();
    assert_eq!(plan.len(), 3);
    assert_eq!(plan[0].action_kind, "DELETE");
    assert_eq!(plan[0].episode_id, detail.episodes[0].id);
    assert_eq!(plan[1].action_kind, "QUEUE");
    assert_eq!(plan[1].episode_id, detail.episodes[2].id);
    assert_eq!(plan[2].action_kind, "QUEUE");
    assert_eq!(plan[2].episode_id, detail.episodes[3].id);

    // 3. Virtual 24/7 Channel modulo offset resolution.
    let vc = engine
        .create_virtual_channel(
            "Orbit Marathon".to_string(),
            None,
            1_700_000_000,
            vec![
                VirtualChannelItemInput {
                    stream_id: detail.episodes[0].id.clone(),
                    kind: StreamKind::Episode,
                },
                VirtualChannelItemInput {
                    stream_id: detail.episodes[1].id.clone(),
                    kind: StreamKind::Episode,
                },
                VirtualChannelItemInput {
                    stream_id: detail.episodes[2].id.clone(),
                    kind: StreamKind::Episode,
                },
            ],
        )
        .unwrap();
    assert_eq!(vc.total_duration_secs, 5_400);
    // At epoch + 5400 + 2100 = 300s into episode 2.
    let now_playing = engine
        .resolve_virtual_channel_now(vc.id.clone(), 1_700_000_000 + 5_400 + 2_100)
        .unwrap();
    assert_eq!(now_playing.entry.stream_id, detail.episodes[1].id);
    assert_eq!(now_playing.seek_offset_ms, 300_000);
    assert_eq!(now_playing.ends_at_ts, 1_700_000_000 + 5_400 + 3_600);
    assert_eq!(
        now_playing.next_entry.as_ref().unwrap().stream_id,
        detail.episodes[2].id
    );

    // 4. DVR conflict detection & interrupted job reconciliation.
    let live = engine
        .query_live_channels(Some(pl.id.clone()), None, None, true, None, 10, 0)
        .unwrap();
    let dvr1 = engine
        .schedule_dvr_recording(
            live[0].id.clone(),
            None,
            "Game 1".to_string(),
            1_700_010_000,
            1_700_013_600,
            1_700_000_000,
        )
        .unwrap();
    assert!(dvr1.conflicts.is_empty());

    let dvr2 = engine
        .schedule_dvr_recording(
            live[0].id.clone(),
            None,
            "Game 2".to_string(),
            1_700_011_800,
            1_700_015_400,
            1_700_000_000,
        )
        .unwrap();
    assert_eq!(dvr2.conflicts.len(), 1);
    assert_eq!(dvr2.conflicts[0].id, dvr1.job.id);
    assert_eq!(
        engine.list_pending_dvr_alarms(1_700_000_000).unwrap().len(),
        2
    );

    let dvr_live = engine
        .start_instant_dvr(
            live[0].id.clone(),
            "Instant".to_string(),
            1_700_000_100,
            3600,
        )
        .unwrap();
    let dl_active = engine
        .enqueue_download(
            pl.id.clone(),
            detail.episodes[3].id.clone(),
            DownloadMediaKind::Episode,
        )
        .unwrap();
    engine
        .update_download_progress(
            dl_active.id.clone(),
            DownloadStatus::Downloading,
            1024,
            Some(4096),
            None,
            None,
            1_700_000_100,
        )
        .unwrap();

    engine.reconcile_interrupted_jobs(1_700_000_200).unwrap();
    let all_dls = engine.list_downloads().unwrap();
    assert_eq!(
        all_dls
            .iter()
            .find(|d| d.id == dl_active.id)
            .unwrap()
            .status,
        DownloadStatus::Paused
    );
    let all_dvr = engine.list_dvr_jobs().unwrap();
    assert_eq!(
        all_dvr
            .iter()
            .find(|j| j.id == dvr_live.job.id)
            .unwrap()
            .status,
        DvrStatus::Failed
    );

    // 5. Salted PBKDF2 PIN lifecycle.
    assert!(!engine.has_pin_configured().unwrap());
    engine.set_pin("1234".to_string()).unwrap();
    assert!(engine.has_pin_configured().unwrap());
    assert!(matches!(
        engine.set_pin("9999".to_string()),
        Err(TiviError::Unauthorized)
    ));
    assert!(engine.verify_pin("1234".to_string()).unwrap());
    assert!(!engine.verify_pin("0000".to_string()).unwrap());
    assert!(matches!(
        engine.change_pin(Some("0000".to_string()), "5678".to_string(), false),
        Err(TiviError::Unauthorized)
    ));
    engine.change_pin(None, "5678".to_string(), true).unwrap();
    assert!(engine.verify_pin("5678".to_string()).unwrap());
    engine.clear_pin(Some("5678".to_string()), false).unwrap();
    assert!(!engine.has_pin_configured().unwrap());

    // 6. Custom groups, favorites, AppSettings & encrypted .tivibackup round-trip.
    let cg = engine
        .create_custom_group("Favorites Mix".to_string())
        .unwrap();
    engine
        .set_custom_group_channels(cg.id.clone(), vec![live[0].id.clone()])
        .unwrap();
    engine
        .set_favorite(pl.id.clone(), live[0].id.clone(), StreamKind::Live, true)
        .unwrap();
    engine
        .update_app_settings(AppSettings {
            amoled_black: true,
            eq_preset: "Cinema".to_string(),
            ..AppSettings::default()
        })
        .unwrap();

    let mut backup_bytes = engine
        .export_backup("passphrase-123".to_string(), 1_700_000_500)
        .unwrap();
    assert_eq!(&backup_bytes[..8], b"TIVIBKP1");

    // Wrong passphrase & tampered payload rejected with Crypto.
    let engine2 = test_engine(&dir, "restored.db", 0x99);
    assert!(matches!(
        engine2.import_backup("wrong-pass".to_string(), backup_bytes.clone()),
        Err(TiviError::Crypto)
    ));
    let last = backup_bytes.len() - 1;
    backup_bytes[last] ^= 0x44;
    assert!(matches!(
        engine2.import_backup("passphrase-123".to_string(), backup_bytes.clone()),
        Err(TiviError::Crypto)
    ));
    backup_bytes[last] ^= 0x44;

    let summary = engine2
        .import_backup("passphrase-123".to_string(), backup_bytes)
        .unwrap();
    assert_eq!(summary.playlist_count, 1);
    assert_eq!(summary.custom_group_count, 1);
    assert_eq!(summary.virtual_channel_count, 1);
    assert_eq!(summary.favorite_count, 1);
    assert_eq!(summary.sync_rule_count, 1);

    let restored_settings = engine2.get_app_settings().unwrap();
    assert!(restored_settings.amoled_black);
    assert_eq!(restored_settings.eq_preset, "Cinema");
    // Restored playlist refreshes cleanly under the new vault key!
    let restored_refresh = engine2.refresh_playlist(pl.id.clone()).unwrap();
    assert_eq!(restored_refresh.live_count, 1);

    // 7. delete_playlist cleans up local URIs, FTS, downloads, and DVR jobs.
    let unlinked = engine.delete_playlist(pl.id).unwrap();
    assert!(unlinked.contains(&"file:///storage/movie_a.mp4".to_string()));
    assert!(engine.list_playlists().unwrap().is_empty());
    assert!(engine.list_downloads().unwrap().is_empty());
    assert!(engine.list_dvr_jobs().unwrap().is_empty());

    server_handle.abort();
}
