use axum::{
    Router,
    body::Body,
    http::{Request, StatusCode},
};
use http_body_util::BodyExt;
use serde_json::{Value, json};
use tempfile::TempDir;
use tower::ServiceExt;
use tuneflow_server::{App, Config, Shared, db, router};

async fn test_app() -> (TempDir, Shared, Router) {
    let dir = tempfile::tempdir().unwrap();
    let s = App::open(Config {
        data_dir: dir.path().to_owned(),
        jwt_secret: "test-secret-of-at-least-thirty-two-bytes".into(),
        youtube_bin: "/nonexistent/tuneflow-ytdlp".into(),
        jellyfin_url: None,
        jellyfin_allowed_urls: vec![],
    })
    .await
    .unwrap();
    let app = router(s.clone());
    (dir, s, app)
}
async fn request(
    app: &Router,
    method: &str,
    path: &str,
    token: &str,
    b: Value,
) -> (StatusCode, Value) {
    let mut req = Request::builder()
        .method(method)
        .uri(path)
        .header("content-type", "application/json");
    if !token.is_empty() {
        req = req.header("authorization", format!("Bearer {token}"));
    }
    let res = app
        .clone()
        .oneshot(req.body(Body::from(b.to_string())).unwrap())
        .await
        .unwrap();
    let status = res.status();
    let bytes = res.into_body().collect().await.unwrap().to_bytes();
    (
        status,
        serde_json::from_slice(&bytes).unwrap_or(Value::Null),
    )
}
async fn setup(app: &Router) -> String {
    let (status, b) = request(
        app,
        "POST",
        "/api/auth/setup",
        "",
        json!({"username":"root","password":"password123","display_name":"Root"}),
    )
    .await;
    assert_eq!(status, 201, "{b}");
    b["access_token"].as_str().unwrap().into()
}
async fn household(app: &Router, root: &str, slug: &str) -> String {
    let(status,b)=request(app,"POST","/api/households",root,json!({"name":slug,"slug":slug,"admin_username":"parent","admin_password":"password123","admin_display_name":"Parent"})).await;
    assert_eq!(status, 200, "{b}");
    let (status, b) = request(
        app,
        "POST",
        "/api/auth/login",
        "",
        json!({"household_slug":slug,"username":"parent","password":"password123"}),
    )
    .await;
    assert_eq!(status, 200, "{b}");
    b["access_token"].as_str().unwrap().into()
}
#[tokio::test]
async fn setup_login_and_legacy_bcrypt_work() {
    let (_d, _s, app) = test_app().await;
    let root = setup(&app).await;
    let (status, b) = request(&app, "GET", "/api/auth/me", &root, json!({})).await;
    assert_eq!(status, 200);
    assert_eq!(b["is_root_admin"], true);
    assert!(b.get("password_hash").is_none());
    assert!(b.get("parent_pin_hash").is_none());
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/auth/setup",
            "",
            json!({"username":"x","password":"password123","display_name":"X"})
        )
        .await
        .0,
        409
    );
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/auth/login",
            "",
            json!({"household_slug":"system","username":"root","password":"wrong"})
        )
        .await
        .0,
        401
    );
}

#[tokio::test]
async fn remembered_device_sessions_refresh_and_revoke_independently() {
    let (_dir, s, app) = test_app().await;
    let web = setup(&app).await;
    let sign_in = |remember| {
        request(
            &app,
            "POST",
            "/api/auth/login",
            "",
            json!({"household_slug":"system","username":"root","password":"password123","remember_device":remember}),
        )
    };
    let access = |body: &Value| body["access_token"].as_str().unwrap().to_owned();
    let refresh = |body: &Value| json!({"refresh_token":body["refresh_token"]});
    assert!(sign_in(false).await.1.get("refresh_token").is_none());
    let (status, phone) = sign_in(true).await;
    assert_eq!(status, 200);
    let (status, tablet) = sign_in(true).await;
    assert_eq!(status, 200);
    assert_ne!(phone["refresh_token"], tablet["refresh_token"]);
    assert_eq!(
        request(
            &app,
            "GET",
            "/api/auth/me",
            phone["refresh_token"].as_str().unwrap(),
            json!({})
        )
        .await
        .0,
        401
    );

    let (status, renewed) = request(
        &app,
        "POST",
        "/api/auth/device/refresh",
        "",
        refresh(&phone),
    )
    .await;
    assert_eq!(status, 200);
    assert_eq!(
        request(&app, "GET", "/api/auth/me", &access(&renewed), json!({}))
            .await
            .0,
        200
    );
    assert_eq!(
        request(&app, "POST", "/api/auth/device/revoke", "", refresh(&phone))
            .await
            .0,
        204
    );
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/auth/device/refresh",
            "",
            refresh(&phone)
        )
        .await
        .0,
        401
    );
    assert_eq!(
        request(&app, "GET", "/api/auth/me", &access(&renewed), json!({}))
            .await
            .0,
        401
    );
    assert_eq!(
        request(&app, "GET", "/api/auth/me", &access(&tablet), json!({}))
            .await
            .0,
        200
    );

    db::exec(
        &s.db,
        "UPDATE device_sessions SET expires_at=unixepoch()",
        vec![],
    )
    .await
    .unwrap();
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/auth/device/refresh",
            "",
            refresh(&tablet)
        )
        .await
        .0,
        401
    );
    let (status, phone) = sign_in(true).await;
    assert_eq!(status, 200);
    db::exec(
        &s.db,
        "UPDATE users SET password_hash='new-hash' WHERE id=1",
        vec![],
    )
    .await
    .unwrap();
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/auth/device/refresh",
            "",
            refresh(&phone)
        )
        .await
        .0,
        401
    );
    assert_eq!(
        request(&app, "GET", "/api/auth/me", &access(&phone), json!({}))
            .await
            .0,
        401
    );
    assert_eq!(
        request(&app, "GET", "/api/auth/me", &web, json!({}))
            .await
            .0,
        200
    );
}

#[tokio::test]
async fn playlists_roles_and_households_are_isolated() {
    let (_d, s, app) = test_app().await;
    let root = setup(&app).await;
    let a = household(&app, &root, "family-a").await;
    let b = household(&app, &root, "family-b").await;
    let (_, p) = request(
        &app,
        "POST",
        "/api/playlists",
        &a,
        json!({"name":"Mix","visibility":"household"}),
    )
    .await;
    let pid = p["id"].as_i64().unwrap();
    assert_eq!(
        request(&app, "GET", &format!("/api/playlists/{pid}"), &b, json!({}))
            .await
            .0,
        404
    );
    assert_eq!(
        request(
            &app,
            "POST",
            "/api/role-profiles",
            &a,
            json!({"name":"Evil","permissions":["system_admin"]})
        )
        .await
        .0,
        403
    );
    let (_, track) = request(
        &app,
        "POST",
        &format!("/api/playlists/{pid}/tracks"),
        &a,
        json!({"video_id":"abcdefghijk","title":"Song","artist":"Artist"}),
    )
    .await;
    assert!(track["id"].is_i64(), "{track}");
    let (_, duplicate) = request(
        &app,
        "POST",
        &format!("/api/playlists/{pid}/tracks"),
        &a,
        json!({"video_id":"abcdefghijk","title":"Second entry"}),
    )
    .await;
    let reorder_path = format!("/api/playlists/{pid}/tracks/reorder");
    let (status, ordered) = request(
        &app,
        "POST",
        &reorder_path,
        &a,
        json!({"track_ids":[duplicate["id"],track["id"]]}),
    )
    .await;
    assert_eq!(status, 200, "{ordered}");
    assert_eq!(ordered[0]["id"], duplicate["id"]);
    assert_eq!(ordered[1]["id"], track["id"]);
    assert_eq!(
        request(
            &app,
            "POST",
            &reorder_path,
            &a,
            json!({"track_ids":[track["id"],duplicate["id"],"invalid"]})
        )
        .await
        .0,
        400
    );
    let (_, saved) = request(&app, "GET", &format!("/api/playlists/{pid}"), &a, json!({})).await;
    assert_eq!(saved["tracks"][0]["id"], duplicate["id"]);
    let users = db::all(&s.db, "SELECT id FROM users WHERE is_root_admin=0", vec![])
        .await
        .unwrap();
    assert_eq!(users.len(), 2);
}
#[tokio::test]
async fn library_search_never_calls_youtube_and_media_tokens_are_scoped() {
    let (_d, s, app) = test_app().await;
    let root = setup(&app).await;
    db::exec(&s.db,"INSERT INTO library_tracks(user_id,item_id,title,artist,album,album_id,generation) VALUES(1,'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','Song','Artist','Album','bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb','x')",vec![]).await.unwrap();
    let (status, b) = request(&app, "GET", "/api/music/search?q=Song", &root, json!({})).await;
    assert_eq!(status, 200, "{b}");
    assert_eq!(b["groups"][0]["primary"]["source"], "jellyfin");
    let (status, stream) = request(
        &app,
        "GET",
        "/api/music/stream/jf_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        &root,
        json!({}),
    )
    .await;
    assert_eq!(status, 200, "{stream}");
    assert!(!stream.to_string().contains("token_ciphertext"));
    let media_url = stream["audio_url"].as_str().unwrap();
    let token = media_url.split("token=").nth(1).unwrap();
    assert_eq!(
        request(
            &app,
            "GET",
            &format!("/api/users?token={token}"),
            "",
            json!({})
        )
        .await
        .0,
        401
    );
    assert_eq!(
        request(
            &app,
            "GET",
            &format!("/api/music/audio/zzzzzzzzzzz?token={token}"),
            "",
            json!({})
        )
        .await
        .0,
        403
    );
    let user = db::one(&s.db, "SELECT * FROM users WHERE id=1", vec![])
        .await
        .unwrap();
    let _ = user;
}
#[tokio::test]
async fn cached_audio_supports_ranges_and_does_not_require_extractor() {
    let (d, s, app) = test_app().await;
    let root = setup(&app).await;
    let audio = d.path().join("audio_cache");
    tokio::fs::create_dir_all(&audio).await.unwrap();
    let file = audio.join("abcdefghijk.media");
    tokio::fs::write(&file, b"0123456789").await.unwrap();
    db::exec(&s.db,"INSERT INTO audio_cache_entries(video_id,file_path,file_size_bytes,mime_type,title) VALUES('abcdefghijk',?,10,'audio/mp4','Song')",vec![json!(file.to_string_lossy())]).await.unwrap();
    let req = Request::builder()
        .uri("/api/music/audio/abcdefghijk")
        .header("authorization", format!("Bearer {root}"))
        .header("range", "bytes=2-5")
        .body(Body::empty())
        .unwrap();
    let res = app.oneshot(req).await.unwrap();
    assert_eq!(res.status(), 206);
    assert_eq!(res.headers()["content-range"], "bytes 2-5/10");
    assert_eq!(res.into_body().collect().await.unwrap().to_bytes(), "2345");
}
#[tokio::test]
async fn legacy_database_defaults_are_migrated_without_losing_accounts() {
    let dir = tempfile::tempdir().unwrap();
    let dbpath = dir.path().join("tuneflow.db");
    let pool = sqlx::SqlitePool::connect(&format!("sqlite://{}?mode=rwc", dbpath.display()))
        .await
        .unwrap();
    let schema = include_str!("../schema.sql")
        .lines()
        .map(|line| {
            if let Some((before, after)) = line.split_once(" DEFAULT ")
                && !after.starts_with("CURRENT_TIMESTAMP")
            {
                return format!("{before}{}", if line.ends_with(',') { "," } else { "" });
            }
            line.to_string()
        })
        .collect::<Vec<_>>()
        .join("\n");
    sqlx::raw_sql(&schema).execute(&pool).await.unwrap();
    sqlx::query("INSERT INTO households(id,name,slug,is_system,search_defaults_json) VALUES(1,'System','system',1,'{}')").execute(&pool).await.unwrap();
    let hash = bcrypt::hash("password123", 4).unwrap();
    sqlx::query("INSERT INTO users(id,username,display_name,password_hash,household_id,is_root_admin,is_active) VALUES(42,'legacy','Legacy',?,1,1,1)").bind(hash).execute(&pool).await.unwrap();
    pool.close().await;
    let s = App::open(Config {
        data_dir: dir.path().to_owned(),
        jwt_secret: "test-secret-of-at-least-thirty-two-bytes".into(),
        youtube_bin: "missing".into(),
        jellyfin_url: None,
        jellyfin_allowed_urls: vec![],
    })
    .await
    .unwrap();
    let app = router(s.clone());
    let (status, b) = request(
        &app,
        "POST",
        "/api/auth/login",
        "",
        json!({"household_slug":"system","username":"legacy","password":"password123"}),
    )
    .await;
    assert_eq!(status, 200, "{b}");
    assert_eq!(b["user"]["id"], 42);
    let token = b["access_token"].as_str().unwrap();
    let (status, b) = request(
        &app,
        "POST",
        "/api/playlists",
        token,
        json!({"name":"New playlist"}),
    )
    .await;
    assert_eq!(status, 200, "{b}");
    assert!(std::fs::read_dir(dir.path()).unwrap().any(|e| {
        e.unwrap()
            .file_name()
            .to_string_lossy()
            .starts_with("tuneflow-before-rust-")
    }));
    assert!(
        db::all(&s.db, "PRAGMA foreign_key_check", vec![])
            .await
            .unwrap()
            .is_empty()
    );
}

#[tokio::test]
async fn listening_progress_is_idempotent_and_does_not_duplicate_history() {
    let (_d, _s, app) = test_app().await;
    let root = setup(&app).await;
    let mut b = json!({"video_id":"abcdefghijk","title":"Song","artist":"Artist","duration_sec":180,"session_id":"native-playback-1","listened_sec":30});
    let (status, first) = request(&app, "POST", "/api/history", &root, b.clone()).await;
    assert_eq!(status, 200, "{first}");
    b["listened_sec"] = json!(60);
    let (_, second) = request(&app, "POST", "/api/history", &root, b.clone()).await;
    assert_eq!(first["id"], second["id"]);
    assert_eq!(second["listened_sec"], 60);
    b["listened_sec"] = json!(30);
    let (_, third) = request(&app, "POST", "/api/history", &root, b).await;
    assert_eq!(third["listened_sec"], 60);
    let (_, history) = request(&app, "GET", "/api/history", &root, json!({})).await;
    assert_eq!(history.as_array().unwrap().len(), 1);
}

#[tokio::test]
async fn cache_delete_returns_purge_result_for_web_client() {
    let (_d, _s, app) = test_app().await;
    let root = setup(&app).await;
    let (status, result) = request(&app, "DELETE", "/api/admin/cache", &root, json!({})).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(result["deleted_entries"], 0);
    assert_eq!(result["freed_bytes"], 0);
}

#[tokio::test]
async fn login_tokens_are_not_accepted_in_query_strings() {
    let (_d, _s, app) = test_app().await;
    let root = setup(&app).await;
    let (status, _) = request(
        &app,
        "GET",
        &format!("/api/auth/me?token={root}"),
        "",
        json!({}),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    let (status, _) = request(
        &app,
        "GET",
        &format!("/api/library/images/jf_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa?token={root}"),
        "",
        json!({}),
    )
    .await;
    assert_eq!(status, StatusCode::FORBIDDEN);
}

#[tokio::test]
async fn family_playlist_management_and_track_attribution() {
    let (_d, s, app) = test_app().await;
    let root = setup(&app).await;
    let admin = household(&app, &root, "family").await;
    let outsider = household(&app, &root, "outside").await;
    let (_, me) = request(&app, "GET", "/api/auth/me", &admin, json!({})).await;
    let member_id = db::exec(&s.db,
        "INSERT INTO users(username,password_hash,display_name,household_id) VALUES('member','unused','Member',?)",
        vec![me["household_id"].clone()]).await.unwrap();
    let member = tuneflow_server::auth::token(&s, member_id, None).unwrap();
    let (_, p) = request(
        &app,
        "POST",
        "/api/playlists",
        &member,
        json!({"name":"Member mix","visibility":"private"}),
    )
    .await;
    let path = format!("/api/playlists/{}", p["id"]);
    assert_eq!(
        request(
            &app,
            "PATCH",
            &path,
            &admin,
            json!({"visibility":"household"})
        )
        .await
        .0,
        403
    );
    assert_eq!(
        request(
            &app,
            "PATCH",
            &path,
            &member,
            json!({"visibility":"household"})
        )
        .await
        .0,
        200
    );
    let (_, track) = request(
        &app,
        "POST",
        &format!("{path}/tracks"),
        &member,
        json!({"video_id":"abcdefghijk","title":"Song","added_by_user_id":999}),
    )
    .await;
    assert_eq!(track["added_by_user_id"], member_id);
    let (_, detail) = request(&app, "GET", &path, &admin, json!({})).await;
    assert_eq!(detail["can_manage"], true);
    assert_eq!(detail["tracks"][0]["added_by_display_name"], "Member");
    let (_, listed) = request(
        &app,
        "GET",
        "/api/playlists?scope=household",
        &admin,
        json!({}),
    )
    .await;
    assert_eq!(listed[0]["can_manage"], true);
    let removal = format!("{path}/tracks/{}", track["id"]);
    assert_eq!(
        request(&app, "DELETE", &removal, &outsider, json!({}))
            .await
            .0,
        403
    );
    // An unrelated ordinary member may view, but cannot remove another member's tracks.
    let reader_id = db::exec(&s.db,
        "INSERT INTO users(username,password_hash,display_name,household_id) VALUES('reader','unused','Reader',?)",
        vec![me["household_id"].clone()]).await.unwrap();
    let reader = tuneflow_server::auth::token(&s, reader_id, None).unwrap();
    assert_eq!(
        request(&app, "DELETE", &removal, &reader, json!({}))
            .await
            .0,
        403
    );
    assert_eq!(
        request(&app, "DELETE", &removal, &admin, json!({})).await.0,
        204
    );
    let (_, added) = request(
        &app,
        "POST",
        &format!("{path}/tracks"),
        &admin,
        json!({"video_id":"abcdefghijk","title":"Added by admin"}),
    )
    .await;
    assert_eq!(added["added_by_user_id"], me["id"]);
    // The owner can remove a track added by an administrator.
    assert_eq!(
        request(
            &app,
            "DELETE",
            &format!("{path}/tracks/{}", added["id"]),
            &member,
            json!({})
        )
        .await
        .0,
        204
    );
    // Unmatched imports also remain removable by administrators.
    let unmatched = db::exec(&s.db, "INSERT INTO playlist_tracks(playlist_id,title,match_status) VALUES(?,'Unmatched','unmatched')", vec![p["id"].clone()]).await.unwrap();
    assert_eq!(
        request(
            &app,
            "DELETE",
            &format!("{path}/tracks/{unmatched}"),
            &admin,
            json!({})
        )
        .await
        .0,
        204
    );
    let (status, personal) = request(
        &app,
        "PATCH",
        &path,
        &admin,
        json!({"visibility":"private"}),
    )
    .await;
    assert_eq!(status, 200);
    assert_eq!(personal["owner_id"], me["id"]);
    assert_eq!(request(&app, "GET", &path, &member, json!({})).await.0, 404);
    assert_eq!(
        request(
            &app,
            "PATCH",
            &path,
            &admin,
            json!({"visibility":"household"})
        )
        .await
        .0,
        200
    );
    assert_eq!(
        request(&app, "DELETE", &path, &admin, json!({})).await.0,
        204
    );
}

#[tokio::test]
async fn playlist_recording_reviews_keep_original_metadata_and_exclude_rejected_sources() {
    let (_d, s, app) = test_app().await;
    let token = setup(&app).await;
    let (_, playlist) = request(
        &app,
        "POST",
        "/api/playlists",
        &token,
        json!({"name":"Mix"}),
    )
    .await;
    let pid = playlist["id"].as_i64().unwrap();
    let first = "jf_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    let mut ids = Vec::new();
    for item in ['a', 'b', 'c'] {
        let tid = db::exec(
            &s.db,
            "INSERT INTO playlist_tracks(playlist_id,video_id,title,artist,source_title,source_artist,source_duration_ms,source_spotify_id,duration_sec,position,added_by_user_id)
             VALUES(?,?,'Old title','Old artist','Canonical Song','Original Artist',180000,'abcdefghijkl0123456789',241,?,1)",
            vec![json!(pid), json!(first), json!(ids.len())],
        )
        .await
        .unwrap();
        ids.push(tid);
        db::exec(
            &s.db,
            "INSERT INTO library_tracks(user_id,item_id,title,artist,duration_sec,generation) VALUES(1,?,'Canonical Song','Original Artist',?,'test')",
            vec![json!(item.to_string().repeat(32)), json!(if item == 'b' { 241 } else { 180 })],
        )
        .await
        .unwrap();
    }
    s.searches.insert("youtube:original artist canonical song:25".into(), json!({"entries":[
        {"id":"wrongview01","title":"Original Artist – Canonical Song (Official Audio)","artist":"Original Artist","duration":180},
        {"id":"othertrack1","title":"Another artist – Different song","duration":241}
    ]})).await;
    let playlist_path = format!("/api/playlists/{pid}");
    let path = format!("{playlist_path}/tracks/{}", ids[0]);
    let flag_path = format!("{path}/incorrect-match");
    let scan_path = format!("{path}/alternatives");
    let foreign = household(&app, &token, "outside-review").await;
    let flag = json!({"expected_video_id":first});
    assert_eq!(
        request(&app, "POST", &flag_path, &foreign, flag.clone())
            .await
            .0,
        403
    );
    assert_eq!(
        request(&app, "GET", &scan_path, &foreign, json!({}))
            .await
            .0,
        403
    );
    for _ in 0..2 {
        let (status, flagged) = request(&app, "POST", &flag_path, &token, flag.clone()).await;
        assert_eq!(status, 200);
        assert_eq!(flagged["incorrect_match"], true);
        assert_eq!(flagged["video_id"], first);
    }
    let (_, detail) = request(&app, "GET", &playlist_path, &token, json!({})).await;
    assert_eq!(detail["match_summary"]["flagged"], 1);
    assert_eq!(detail["tracks"][1]["incorrect_match"], false);
    let (status, scan) = request(&app, "GET", &scan_path, &token, json!({})).await;
    assert_eq!(status, 200);
    assert!(scan["youtube_error"].is_null());
    let options = scan["tracks"].as_array().unwrap();
    assert_eq!(
        options[0]["video_id"],
        "jf_cccccccccccccccccccccccccccccccc"
    );
    assert!(options.iter().all(|option| option["video_id"] != first));
    let mut replacement = options
        .iter()
        .find(|option| option["video_id"] == "wrongview01")
        .unwrap()
        .clone();
    replacement["expected_video_id"] = json!(first);
    let (status, saved) = request(&app, "PATCH", &path, &token, replacement.clone()).await;
    assert_eq!(status, 200);
    assert_eq!(saved["video_id"], "wrongview01");
    assert_eq!(saved["incorrect_match"], false);
    assert_eq!(saved["source_title"], "Canonical Song");
    assert_eq!(saved["source_artist"], "Original Artist");
    assert_eq!(saved["source_duration_ms"], 180000);
    assert_eq!(saved["source_spotify_id"], "abcdefghijkl0123456789");
    assert_eq!(saved["position"], 0);
    assert_eq!(saved["added_by_user_id"], 1);
    assert_eq!(
        request(&app, "PATCH", &path, &token, replacement).await.0,
        409
    );
    assert_eq!(request(&app, "POST", &flag_path, &token, flag).await.0, 409);
    assert_eq!(
        request(
            &app,
            "POST",
            &flag_path,
            &token,
            json!({"expected_video_id":"wrongview01"})
        )
        .await
        .0,
        200
    );
    let (_, next) = request(&app, "GET", &scan_path, &token, json!({})).await;
    let options = next["tracks"].as_array().unwrap();
    assert!(
        options
            .iter()
            .all(|option| option["video_id"] != first && option["video_id"] != "wrongview01")
    );
    assert_eq!(
        request(
            &app,
            "PATCH",
            &path,
            &token,
            json!({"video_id":first,"title":"Rejected","expected_video_id":"wrongview01"})
        )
        .await
        .0,
        400
    );
}

#[tokio::test]
async fn spotify_import_matching_is_scoped_and_progress_and_manual_corrections_are_preserved() {
    let (_d, s, app) = test_app().await;
    let token = setup(&app).await;
    let u = tuneflow_server::auth::user(&s, 1).await.unwrap();
    let jid = db::exec(&s.db,"INSERT INTO import_jobs(user_id,provider,status,visibility) VALUES(1,'spotify','running','private')",vec![]).await.unwrap();
    db::exec(&s.db,"INSERT INTO library_tracks(user_id,item_id,title,artist,duration_sec,generation) VALUES(1,'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa','Local Song','Artist',180,'test')",vec![]).await.unwrap();
    let source = |title: &str| json!({"video_id":null,"title":title,"artist":"Artist","duration_sec":180,"source_spotify_id":"abcdefghijkl0123456789","source_title":title,"source_artist":"Artist","source_duration_ms":180000});
    s.searches.insert("youtube:artist missing song:5".into(),json!({"entries":[{"id":"abcdefghijk","title":"Artist - Missing Song (Official Audio)","artist":"Artist","duration":180}]})).await;
    s.searches.insert("youtube:artist uncertain song:5".into(),json!({"entries":[{"id":"abcdefghijk","title":"Other Artist - Uncertain Song cover","artist":"Other Artist","duration":180}]})).await;
    let tracks = tuneflow_server::spotify::match_tracks(
        &s,
        &u,
        jid,
        vec![
            source("Local Song"),
            source("Missing Song"),
            source("Uncertain Song"),
            source("Missing Song"),
        ],
        true,
    )
    .await
    .unwrap();
    assert_eq!(tracks.len(), 4);
    assert_eq!(tracks[0]["video_id"], "jf_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    assert_eq!(tracks[1]["video_id"], "abcdefghijk");
    assert_eq!(tracks[1], tracks[3]);
    assert!(tracks[2]["video_id"].is_null());
    assert_eq!(tracks[1]["source_spotify_id"], "abcdefghijkl0123456789");
    assert_eq!(tracks[1]["source_duration_ms"], 180000);
    let (_, job) = request(
        &app,
        "GET",
        &format!("/api/imports/{jid}"),
        &token,
        json!({}),
    )
    .await;
    assert_eq!(job["progress_done"], 4);
    assert_eq!(job["progress_total"], 4);
    let outside = household(&app, &token, "spotify-outside").await;
    assert_eq!(
        request(
            &app,
            "GET",
            &format!("/api/imports/{jid}"),
            &outside,
            json!({})
        )
        .await
        .0,
        404
    );
    let (_, playlist) = request(
        &app,
        "POST",
        "/api/playlists",
        &token,
        json!({"name":"Imported"}),
    )
    .await;
    let pid = playlist["id"].as_i64().unwrap();
    let tid = db::exec(&s.db,"INSERT INTO playlist_tracks(playlist_id,title,artist,source_spotify_id,match_status,added_by_user_id) VALUES(?,'Uncertain Song','Artist','abcdefghijkl0123456789','unmatched',1)",vec![json!(pid)]).await.unwrap();
    let path = format!("/api/playlists/{pid}/tracks/{tid}");
    assert_eq!(
        request(
            &app,
            "PATCH",
            &path,
            &outside,
            json!({"video_id":"abcdefghijk","title":"A match"})
        )
        .await
        .0,
        403
    );
    let (status, corrected) = request(
        &app,
        "PATCH",
        &path,
        &token,
        json!({"video_id":"abcdefghijk","title":"Chosen recording","duration_sec":181}),
    )
    .await;
    assert_eq!(status, 200);
    assert_eq!(corrected["video_id"], "abcdefghijk");
    assert_eq!(corrected["title"], "Uncertain Song");
    assert_eq!(corrected["source_spotify_id"], "abcdefghijkl0123456789");
    assert_eq!(corrected["added_by_user_id"], 1);
    assert_eq!(corrected["match_status"], "matched");
    let foreign_user = tuneflow_server::auth::user(&s, 2).await.unwrap();
    let foreign_tracks = tuneflow_server::spotify::match_tracks(
        &s,
        &foreign_user,
        jid,
        vec![source("Local Song")],
        false,
    )
    .await
    .unwrap();
    assert!(foreign_tracks[0]["video_id"].is_null());
    for url in [
        "https://open.spotify.com/track/abcdefghijkl0123456789",
        "https://evil.test/playlist/abcdefghijkl0123456789",
    ] {
        assert_eq!(
            request(
                &app,
                "POST",
                "/api/imports",
                &token,
                json!({"provider":"spotify","url":url})
            )
            .await
            .0,
            400
        );
    }
    let (_, providers) = request(&app, "GET", "/api/imports/providers", &token, json!({})).await;
    assert_eq!(providers["spotify"], true);
}

#[tokio::test]
async fn scrobble_queue_is_cumulative_scoped_and_once_per_play_and_provider() {
    let (_dir, s, app) = test_app().await;
    let root = setup(&app).await;
    // No real credentials or external submissions: unconfigured providers retain retryable work.
    db::exec(&s.db,"INSERT INTO scrobbler_connections(user_id,provider,username,session_key) VALUES(1,'lastfm','test','not-a-real-session')",vec![]).await.unwrap();
    let mut body = json!({"video_id":"abcdefghijk","title":"Song","artist":"Artist","session_id":"web-play-1","listened_sec":0,"duration_sec":200});
    let (status, first) = request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert_eq!(status, 200);
    body["listened_sec"] = json!(99);
    request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert!(
        db::all(&s.db, "SELECT * FROM scrobble_deliveries", vec![])
            .await
            .unwrap()
            .is_empty()
    );
    body["listened_sec"] = json!(100);
    request(&app, "POST", "/api/history", &root, body.clone()).await;
    body["listened_sec"] = json!(150);
    request(&app, "POST", "/api/history", &root, body.clone()).await;
    body["listened_sec"] = json!(30);
    let (_, older) = request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert_eq!(older["listened_sec"], 150);
    let rows = db::all(&s.db, "SELECT * FROM scrobble_deliveries", vec![])
        .await
        .unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0]["history_id"], first["id"]);
    let (_, status) = request(&app, "GET", "/api/scrobbler/lastfm", &root, json!({})).await;
    assert!(status.get("session_key").is_none());
    assert_eq!(status["delivery"]["pending_count"], 1);
    body["session_id"] = json!("web-repeat-2");
    body["listened_sec"] = json!(100);
    request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert_eq!(
        db::all(&s.db, "SELECT * FROM scrobble_deliveries", vec![])
            .await
            .unwrap()
            .len(),
        2
    );
    body["session_id"] = json!("short");
    body["duration_sec"] = json!(30);
    body["listened_sec"] = json!(30);
    request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert_eq!(
        db::all(&s.db, "SELECT * FROM scrobble_deliveries", vec![])
            .await
            .unwrap()
            .len(),
        2
    );
    body["session_id"] = json!("unknown");
    body["duration_sec"] = Value::Null;
    body["listened_sec"] = json!(40);
    let (_, unknown) = request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert_eq!(
        db::all(&s.db, "SELECT * FROM scrobble_deliveries", vec![])
            .await
            .unwrap()
            .len(),
        2
    );
    // Metadata arriving after playback starts can make this same play eligible.
    body["duration_sec"] = json!(70);
    let (_, known) = request(&app, "POST", "/api/history", &root, body.clone()).await;
    assert_eq!(known["id"], unknown["id"]);
    assert_eq!(known["duration_sec"], 70);
    assert_eq!(
        db::all(&s.db, "SELECT * FROM scrobble_deliveries", vec![])
            .await
            .unwrap()
            .len(),
        3
    );
    let (_, now) = request(
        &app,
        "POST",
        "/api/history/now-playing",
        &root,
        json!({"video_id":"abcdefghijk","title":"Song","artist":""}),
    )
    .await;
    assert_eq!(now["status"], "missing_artist");
}

#[tokio::test]
#[ignore = "requires FFmpeg and ffprobe on PATH"]
async fn saved_trim_is_default_keeps_original_and_can_be_restored() {
    let (dir, s, app) = test_app().await;
    let root = setup(&app).await;
    let other = household(&app, &root, "trim-test").await;
    let audio = dir.path().join("audio_cache");
    tokio::fs::create_dir(&audio).await.unwrap();
    let file = audio.join("abcdefghijk.media");
    let generated = tokio::process::Command::new("ffmpeg")
        .args([
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=220:duration=0.25[a];sine=frequency=880:duration=1.87[b];sine=frequency=220:duration=1.02[c];[a][b][c]concat=n=3:v=0:a=1",
            "-f",
            "wav",
        ])
        .arg(&file)
        .status()
        .await
        .unwrap();
    assert!(generated.success());
    let original_bytes = tokio::fs::read(&file).await.unwrap();
    db::exec(&s.db, "INSERT INTO audio_cache_entries(video_id,file_path,file_size_bytes,mime_type,title,duration_sec) VALUES('abcdefghijk',?,?,'audio/wav','Tone',3)",
        vec![json!(file.to_string_lossy()), json!(original_bytes.len())]).await.unwrap();

    let (_, playlist) = request(
        &app,
        "POST",
        "/api/playlists",
        &root,
        json!({"name":"Trims"}),
    )
    .await;
    let tracks = format!("/api/playlists/{}/tracks", playlist["id"]);
    let (_, track) = request(
        &app,
        "POST",
        &tracks,
        &root,
        json!({"title":"Tone","video_id":"abcdefghijk"}),
    )
    .await;
    let route = format!("{tracks}/{}/trim", track["id"]);
    let prepare = format!("{route}/prepare");
    let recording = json!({"expected_video_id":"abcdefghijk"});
    assert_eq!(
        request(&app, "POST", &prepare, &other, recording.clone())
            .await
            .0,
        403
    );
    let (status, prepared) = request(&app, "POST", &prepare, &root, recording).await;
    assert_eq!(status, 200, "{prepared}");
    assert_eq!(prepared["duration_cs"], 314);
    assert!(prepared["trim"].is_null());

    let save = format!("{route}/save");
    let mut bounds = json!({"expected_video_id":"abcdefghijk","expected_revision":null,"start_cs":25,"end_cs":315});
    assert_eq!(
        request(&app, "POST", &save, &root, bounds.clone()).await.0,
        400
    );
    bounds["end_cs"] = json!(212);
    let (status, edited) = request(&app, "POST", &save, &root, bounds.clone()).await;
    assert_eq!(status, 200, "{edited}");
    let revision = &edited["trim"]["revision"];
    assert_eq!(request(&app, "POST", &save, &root, bounds).await.0, 409);
    let (status, admin) = request(&app, "GET", "/api/admin/cache/trims", &root, json!({})).await;
    assert_eq!(status, 200);
    assert_eq!(admin["entries"][0]["revision"], *revision);
    assert_eq!(admin["entries"][0]["updated_by_username"], "root");
    assert_eq!(
        request(&app, "GET", "/api/admin/cache/trims", &other, json!({}))
            .await
            .0,
        403
    );

    let (status, stream) = request(
        &app,
        "GET",
        "/api/music/stream/abcdefghijk",
        &other,
        json!({}),
    )
    .await;
    assert_eq!(status, 200);
    assert_eq!(stream["audio_version"], *revision);
    assert_eq!(stream["duration_sec"], 1.87);
    assert_eq!(stream["mime_type"], "audio/mp4");

    let audio_get = |uri: &str, bearer: bool, range: Option<&str>| {
        let mut req = Request::builder().uri(uri);
        if bearer {
            req = req.header("Authorization", format!("Bearer {root}"));
        }
        if let Some(range) = range {
            req = req.header("Range", range);
        }
        app.clone().oneshot(req.body(Body::empty()).unwrap())
    };
    let original = audio_get(stream["original_audio_url"].as_str().unwrap(), false, None)
        .await
        .unwrap();
    assert_eq!(
        original.into_body().collect().await.unwrap().to_bytes(),
        original_bytes
    );
    let trimmed = audio_get("/api/music/audio/abcdefghijk", true, None)
        .await
        .unwrap();
    assert_eq!(trimmed.headers()["content-type"], "audio/mp4");
    let trimmed = trimmed.into_body().collect().await.unwrap().to_bytes();
    assert_eq!(&trimmed[4..8], b"ftyp");
    let trim_file = audio.join(format!("abcdefghijk.{}.m4a", revision.as_str().unwrap()));
    let probe = tokio::process::Command::new("ffprobe")
        .args([
            "-v",
            "error",
            "-show_entries",
            "format=duration",
            "-of",
            "csv=p=0",
        ])
        .arg(&trim_file)
        .output()
        .await
        .unwrap();
    assert!(probe.status.success());
    let length: f64 = String::from_utf8(probe.stdout)
        .unwrap()
        .trim()
        .parse()
        .unwrap();
    assert!((length - 1.87).abs() < 0.03, "trim length was {length}");
    let decoded = tokio::process::Command::new("ffmpeg")
        .args(["-v", "error", "-i"])
        .arg(&trim_file)
        .args(["-ar", "8000", "-f", "s16le", "pipe:1"])
        .output()
        .await
        .unwrap();
    assert!(decoded.status.success());
    let samples: Vec<i16> = decoded
        .stdout
        .chunks_exact(2)
        .map(|pair| i16::from_le_bytes([pair[0], pair[1]]))
        .collect();
    // The original's 220 Hz intro and tail must be absent from the exported 880 Hz section.
    for (edge, range) in [("start", 0..160), ("end", 14_800..14_960)] {
        let window = samples.get(range).expect("trim should cover both edges");
        let crossings = window
            .windows(2)
            .filter(|pair| pair[0] <= 0 && pair[1] > 0)
            .count();
        assert!(
            (16..=19).contains(&crossings),
            "{edge} had {crossings} rising zero crossings"
        );
    }
    let range = audio_get(
        stream["audio_url"].as_str().unwrap(),
        false,
        Some("bytes=4-7"),
    )
    .await
    .unwrap();
    assert_eq!(range.status(), 206);
    assert_eq!(
        range.into_body().collect().await.unwrap().to_bytes(),
        "ftyp"
    );

    let (_, purge) = request(&app, "DELETE", "/api/admin/cache", &root, json!({})).await;
    assert_eq!(purge["deleted_entries"], 0);
    assert_eq!(tokio::fs::read(&file).await.unwrap(), original_bytes);
    let (status, reset) = request(
        &app,
        "POST",
        &format!("{route}/reset"),
        &root,
        json!({"expected_video_id":"abcdefghijk","expected_revision":revision}),
    )
    .await;
    assert_eq!(status, 200, "{reset}");
    assert!(reset["trim"].is_null());
    assert!(!trim_file.exists());
    assert_eq!(
        audio_get(stream["audio_url"].as_str().unwrap(), false, None)
            .await
            .unwrap()
            .status(),
        409
    );
    let original = audio_get("/api/music/audio/abcdefghijk", true, None)
        .await
        .unwrap();
    assert_eq!(
        original.into_body().collect().await.unwrap().to_bytes(),
        original_bytes
    );
    assert_eq!(
        tokio::fs::read_dir(&audio)
            .await
            .unwrap()
            .next_entry()
            .await
            .unwrap()
            .unwrap()
            .path(),
        file
    );
}

#[tokio::test]
async fn family_listening_sessions_share_controls_only_with_joined_household_members() {
    let (_dir, state, app) = test_app().await;
    let root = setup(&app).await;
    let host = household(&app, &root, "family").await;
    let outsider = household(&app, &root, "other").await;
    let host_user = request(&app, "GET", "/api/auth/me", &host, json!({}))
        .await
        .1;
    let member_id = db::exec(&state.db, "INSERT INTO users(username,display_name,password_hash,household_id) VALUES('member','Member','unused',?)", vec![host_user["household_id"].clone()]).await.unwrap();
    let member = tuneflow_server::auth::token(&state, member_id, None).unwrap();
    let track = json!({"video_id":"abcdefghijk","title":"Track","duration_sec":120});
    let playback = json!({"current":track,"playing":true,"position_sec":12,"duration_sec":120});
    let (status, created) = request(
        &app,
        "POST",
        "/api/listening-sessions",
        &host,
        playback.clone(),
    )
    .await;
    assert_eq!(status, 200, "{created}");
    let path = format!(
        "/api/listening-sessions/{}",
        created["id"].as_str().unwrap()
    );
    let join = format!("{path}/join");
    let commands = format!("{path}/commands");
    let heartbeat = format!("{path}/heartbeat");
    let (_, list) = request(&app, "GET", "/api/listening-sessions", &member, json!({})).await;
    assert_eq!(list[0]["id"], created["id"]);
    assert_eq!(
        request(&app, "GET", "/api/listening-sessions", &outsider, json!({}))
            .await
            .1,
        json!([])
    );
    assert_eq!(
        request(&app, "POST", &join, &outsider, json!({})).await.0,
        404
    );
    assert_eq!(
        request(&app, "POST", &commands, &member, json!({"action":"next"}))
            .await
            .0,
        403
    );
    let (status, joined) = request(&app, "POST", &join, &member, json!({})).await;
    assert_eq!(status, 200, "{joined}");
    assert_eq!(joined["members"], json!(["Member"]));
    assert_eq!(joined["playback"]["position_sec"].as_f64(), Some(12.0));
    assert_eq!(
        request(
            &app,
            "POST",
            &heartbeat,
            &member,
            json!({"playback":playback,"after":0})
        )
        .await
        .0,
        403
    );
    assert_eq!(
        request(
            &app,
            "POST",
            &commands,
            &member,
            json!({"action":"play","track":track,"queue":[track]})
        )
        .await
        .0,
        200
    );
    let (status, update) = request(
        &app,
        "POST",
        &heartbeat,
        &host,
        json!({"playback":playback,"after":0}),
    )
    .await;
    assert_eq!(status, 200, "{update}");
    assert_eq!(update["commands"][0]["command"]["action"], "play");
    let ack = update["commands"][0]["id"].clone();
    let (_, update) = request(
        &app,
        "POST",
        &heartbeat,
        &host,
        json!({"playback":playback,"after":ack}),
    )
    .await;
    assert_eq!(update["commands"], json!([]));
    assert_eq!(
        request(&app, "DELETE", &path, &member, json!({})).await.0,
        200
    );
    assert_eq!(request(&app, "GET", &path, &member, json!({})).await.0, 403);
    assert_eq!(
        request(&app, "DELETE", &path, &host, json!({})).await.0,
        200
    );
    assert_eq!(request(&app, "GET", &path, &member, json!({})).await.0, 404);
}
