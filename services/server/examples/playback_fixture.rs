//! Local, synthetic audio fixture for native-device tests. Never uses a real library.
use axum::{
    Json, Router,
    body::Body,
    extract::Path,
    http::{Request, StatusCode},
    response::IntoResponse,
    routing::{get, post},
};
use serde_json::json;
use tuneflow_server::{App, Config, auth, db, jellyfin};
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let port: u16 = std::env::var("TUNEFLOW_FIXTURE_PORT")
        .unwrap_or_else(|_| "18010".into())
        .parse()?;
    let upstream_port = port
        .checked_add(1)
        .ok_or_else(|| anyhow::anyhow!("Invalid fixture port"))?;
    // Reuse this binary as a deterministic extractor; device tests never contact YouTube.
    let arguments = std::env::args().collect::<Vec<_>>();
    if arguments.iter().any(|arg| arg == "--dump-single-json") {
        let tracks = [("abc123def45", "First song"), ("xyz123def45", "Second song"), ("uvw123def45", "Third song")]
            .map(|(id, name)| json!({
                "id":id, "title":format!("{name} — a full length live performance with a deliberately long video title for information view testing"),
                "artist":"Fixture artist", "uploader":"Fixture uploader", "channel_id":"UCfixture",
                "duration":60, "url":format!("http://127.0.0.1:{upstream_port}/source"), "ext":"wav"
            }));
        let request = arguments.last().map(String::as_str).unwrap_or("");
        let output = if request.starts_with("ytsearch") {
            json!({"entries":tracks})
        } else {
            tracks
                .into_iter()
                .find(|track| request.ends_with(track["id"].as_str().unwrap()))
                .unwrap_or_default()
        };
        println!("{output}");
        return Ok(());
    }
    let dir = std::env::temp_dir().join(if port == 18010 {
        "tuneflow-playback-fixture".into()
    } else {
        format!("tuneflow-playback-fixture-{port}")
    });
    tokio::fs::create_dir_all(&dir).await?;
    let wav = dir.join("tone.wav");
    let samples = 8000_u32 * 45;
    let bytes = samples * 2;
    let mut audio = Vec::new();
    audio.extend_from_slice(b"RIFF");
    audio.extend_from_slice(&(36 + bytes).to_le_bytes());
    audio.extend_from_slice(b"WAVEfmt ");
    audio.extend_from_slice(&16_u32.to_le_bytes());
    audio.extend_from_slice(&1_u16.to_le_bytes());
    audio.extend_from_slice(&1_u16.to_le_bytes());
    audio.extend_from_slice(&8000_u32.to_le_bytes());
    audio.extend_from_slice(&16000_u32.to_le_bytes());
    audio.extend_from_slice(&2_u16.to_le_bytes());
    audio.extend_from_slice(&16_u16.to_le_bytes());
    audio.extend_from_slice(b"data");
    audio.extend_from_slice(&bytes.to_le_bytes());
    for i in 0..samples {
        let sample = ((i as f64 * 440. * std::f64::consts::TAU / 8000.).sin() * 1000.) as i16;
        audio.extend_from_slice(&sample.to_le_bytes());
    }
    tokio::fs::write(&wav, audio).await?;
    let file = wav.clone();
    let youtube_audio = wav.clone();
    let upstream=Router::new().route("/Users/AuthenticateByName",post(||async{Json(json!({"AccessToken":"fixture-only","User":{"Id":"cccccccccccccccccccccccccccccccc","Name":"Fixture"}}))}))
 .route("/Items",get(||async{Json(json!({"TotalRecordCount":2,"Items":[{"Id":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","Name":"Fixture One","NormalizationGain":-12.0,"Artists":["Tuneflow tests"],"Album":"Native playback tests","AlbumId":"dddddddddddddddddddddddddddddddd","Container":"wav","RunTimeTicks":450000000,"Type":"Audio"},{"Id":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","Name":"Fixture Two","NormalizationGain":2.0,"Artists":["Tuneflow tests"],"Album":"Native playback tests","AlbumId":"dddddddddddddddddddddddddddddddd","Container":"wav","RunTimeTicks":450000000,"Type":"Audio"}]}))}))
 .route("/Users/{uid}/Items/{id}",get(||async{Json(json!({"Type":"Audio"}))}))
 .route("/Audio/{id}/stream",get(move|Path(_):Path<String>,request:Request<Body>|{let file=file.clone();async move{tower_http::services::ServeFile::new(file).try_call(request).await.unwrap().into_response()}}));
    let upstream = upstream.route(
        "/source",
        get(move |request: Request<Body>| {
            let file = youtube_audio.clone();
            async move {
                tower_http::services::ServeFile::new(file)
                    .try_call(request)
                    .await
                    .unwrap()
                    .into_response()
            }
        }),
    );
    let listener = tokio::net::TcpListener::bind(("127.0.0.1", upstream_port)).await?;
    let base = format!("http://{}", listener.local_addr()?);
    tokio::spawn(async move {
        axum::serve(listener, upstream).await.unwrap();
    });
    let s = App::open(Config {
        data_dir: dir,
        jwt_secret: "fixture-only-not-for-production-secret".into(),
        youtube_bin: std::env::current_exe()?.to_string_lossy().into(),
        jellyfin_url: Some(base.clone()),
        jellyfin_allowed_urls: vec![],
    })
    .await?;
    let hash = bcrypt::hash("fixture-password", 4)?;
    db::exec(&s.db,"INSERT INTO users(id,username,display_name,password_hash,household_id,is_root_admin,is_active) VALUES(1,'fixture','Fixture',?,1,1,1) ON CONFLICT(id) DO UPDATE SET password_hash=excluded.password_hash",vec![json!(hash)]).await.map_err(|e|anyhow::anyhow!(e.1))?;
    let u = auth::user(&s, 1).await.map_err(|e| anyhow::anyhow!(e.1))?;
    jellyfin::link(
        &s,
        &u,
        &json!({"server_url":base,"username":"fixture","password":"unused"}),
    )
    .await
    .map_err(|e| anyhow::anyhow!(e.1))?;
    jellyfin::sync(&s, &u)
        .await
        .map_err(|e| anyhow::anyhow!(e.1))?;
    // Extra groups exercise letter paging without changing the two playback-test songs.
    for index in 0..88 {
        let (artist, album) = match index {
            85 => ("2Pac".into(), "2 Originals".into()),
            86 => ("3 Doors Down".into(), "3 Originals".into()),
            87 => ("!Special".into(), "!Special album".into()),
            _ => (format!("Alpha {index:03}"), format!("A record {index:03}")),
        };
        db::exec(&s.db, "INSERT INTO library_tracks(user_id,item_id,title,artist,album,album_artist,disc_number,track_number,container,generation) VALUES(1,?,'Letter fixture song',?,?,?,1,1,'wav','letter-fixture') ON CONFLICT(user_id,item_id) DO UPDATE SET artist=excluded.artist,album=excluded.album",
            vec![json!(format!("{:032x}", index + 1000)),json!(artist),json!(album),json!(artist)]).await.map_err(|e|anyhow::anyhow!(e.1))?;
    }
    let requests = std::sync::Arc::new(std::sync::Mutex::new(Vec::<String>::new()));
    let read_requests = requests.clone();
    let router = tuneflow_server::router(s)
        .route(
            "/api/fixture/library-requests",
            get(move || {
                let requests = read_requests.clone();
                async move { Json(json!({"requests": requests.lock().unwrap().clone()})) }
            }),
        )
        .layer(axum::middleware::from_fn(
            move |request: Request<Body>, next: axum::middleware::Next| {
                let requests = requests.clone();
                async move {
                    let path = request.uri().path();
                    let failure = match path {
                        "/api/music/audio/fail404test" => Some(StatusCode::NOT_FOUND),
                        "/api/music/audio/fail410test" => Some(StatusCode::GONE),
                        "/api/music/audio/fail502test" => Some(StatusCode::BAD_GATEWAY),
                        "/api/music/audio/fail503test" => Some(StatusCode::SERVICE_UNAVAILABLE),
                        "/api/music/audio/fail504test" => Some(StatusCode::GATEWAY_TIMEOUT),
                        _ => None,
                    };
                    if let Some(status) = failure {
                        return (
                            status,
                            Json(json!({"detail":"Fixture recording unavailable"})),
                        )
                            .into_response();
                    }
                    if matches!(
                        path,
                        "/api/library/artists"
                            | "/api/library/albums"
                            | "/api/library/tracks"
                            | "/api/history/now-playing"
                    ) || path.ends_with("/incorrect-match")
                    {
                        requests.lock().unwrap().push(request.uri().to_string());
                    }
                    next.run(request).await
                }
            },
        ));
    println!("Synthetic playback fixture listening on 127.0.0.1:{port}");
    axum::serve(
        tokio::net::TcpListener::bind(("127.0.0.1", port)).await?,
        router,
    )
    .await?;
    Ok(())
}
