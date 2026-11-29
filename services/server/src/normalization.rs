use crate::{
    Shared, auth,
    db::{self, id, text},
    error::{ApiError, Result},
    media,
};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};
use std::{
    collections::HashSet,
    path::{Path, PathBuf},
    time::{Duration, UNIX_EPOCH},
};
use tokio::{
    process::Command,
    sync::{Mutex, Semaphore},
};

const JELLYFIN_REFERENCE_LUFS: f64 = -18.0;
const PEAK_CEILING_DBTP: f64 = -1.0;
const MAX_SCAN_BYTES: u64 = 128 * 1024 * 1024;
const MAX_SCHEDULED_SCANS: usize = 4;

#[derive(Deserialize, Serialize)]
pub(crate) struct Settings {
    enabled: bool,
    target_lufs: f64,
}

pub(crate) async fn settings(s: &Shared) -> Result<Settings> {
    let (enabled, target_lufs) = sqlx::query_as(
        "SELECT normalization_enabled, normalization_target_lufs FROM system_settings WHERE id=1",
    )
    .fetch_one(&s.db)
    .await?;
    Ok(Settings {
        enabled,
        target_lufs,
    })
}

pub(crate) async fn update_settings(s: &Shared, body: Value) -> Result<Value> {
    let next: Settings = serde_json::from_value(body)
        .map_err(|_| ApiError::bad("Provide enabled and target_lufs"))?;
    if !(-30.0..=-10.0).contains(&next.target_lufs) {
        return Err(ApiError::bad(
            "Target loudness must be between -30 and -10 LUFS",
        ));
    }
    sqlx::query(
        "UPDATE system_settings SET normalization_enabled=?, normalization_target_lufs=?,
         updated_at=CURRENT_TIMESTAMP WHERE id=1",
    )
    .bind(next.enabled)
    .bind(next.target_lufs)
    .execute(&s.db)
    .await?;
    Ok(json!(next))
}

pub(crate) struct Analyzer {
    slot: Semaphore,
    scheduled: Mutex<HashSet<String>>,
    failures: moka::future::Cache<String, ()>,
}

impl Analyzer {
    pub(crate) fn new() -> Self {
        Self {
            slot: Semaphore::new(1),
            scheduled: Mutex::default(),
            failures: moka::future::Cache::builder()
                .max_capacity(256)
                .time_to_live(Duration::from_secs(600))
                .build(),
        }
    }
}

fn gain_db(target: f64, integrated: f64, peak: Option<f64>) -> f64 {
    let headroom = peak.map_or(0.0, |peak| PEAK_CEILING_DBTP - peak);
    (target - integrated).min(headroom).min(0.0)
}

fn jellyfin_gain(settings: &Settings, track: &Value) -> Option<f64> {
    let replay_gain = track["normalization_gain_db"].as_f64()?;
    let integrated = JELLYFIN_REFERENCE_LUFS - replay_gain;
    (-100.0..=10.0)
        .contains(&integrated)
        .then(|| gain_db(settings.target_lufs, integrated, None))
}

pub(crate) async fn playback_gains(s: &Shared, u: &Value, b: &Value) -> Result<Value> {
    let ids = b["video_ids"]
        .as_array()
        .filter(|ids| (1..=3).contains(&ids.len()))
        .ok_or_else(|| ApiError::bad("Provide one to three video_ids"))?;
    let settings = settings(s).await?;
    let mut gains = Map::new();
    if !settings.enabled {
        return Ok(json!({"gain_db": gains}));
    }
    for vid in ids.iter().filter_map(Value::as_str) {
        if gains.contains_key(vid) {
            continue;
        }
        let track = if let Some(item) = vid.strip_prefix("jf_") {
            db::optional(
                &s.db,
                "SELECT *, ? AS video_id FROM library_tracks WHERE user_id=? AND item_id=?",
                vec![json!(vid), json!(id(u)), json!(item)],
            )
            .await?
        } else if media::youtube_id(vid) {
            db::optional(
                &s.db,
                "SELECT * FROM audio_cache_entries WHERE video_id=?",
                vec![json!(vid)],
            )
            .await?
        } else {
            None
        };
        if let Some(track) = track
            && auth::enforce(s, u, Some(&track), false).await.is_ok()
        {
            gains.insert(
                vid.to_owned(),
                json!(track_gain(s, &settings, vid, &track).await),
            );
        }
    }
    Ok(json!({"gain_db": gains}))
}

pub(crate) async fn gain_for_stream(s: &Shared, vid: &str, track: &Value) -> Option<f64> {
    let settings = settings(s).await.ok()?;
    track_gain(s, &settings, vid, track).await
}

async fn track_gain(s: &Shared, settings: &Settings, vid: &str, track: &Value) -> Option<f64> {
    if !settings.enabled {
        return None;
    }
    if vid.starts_with("jf_") {
        return jellyfin_gain(settings, track);
    }
    let scan = CachedAudio::open(s, track).await?;
    if let Some((integrated, peak)) = scan.lookup(s).await.ok()? {
        return integrated.map(|lufs| gain_db(settings.target_lufs, lufs, peak));
    }
    scan.schedule(s).await;
    None
}

pub(crate) async fn cache_completed(s: &Shared, vid: &str) {
    if !settings(s).await.is_ok_and(|settings| settings.enabled) {
        return;
    }
    if let Ok(Some(entry)) = db::optional(
        &s.db,
        "SELECT * FROM audio_cache_entries WHERE video_id=?",
        vec![json!(vid)],
    )
    .await
        && let Some(scan) = CachedAudio::open(s, &entry).await
        && matches!(scan.lookup(s).await, Ok(None))
    {
        scan.schedule(s).await;
    }
}

struct CachedAudio {
    id: i64,
    path: PathBuf,
    revision: String,
}

type Measurement = (Option<f64>, Option<f64>);

impl CachedAudio {
    async fn open(s: &Shared, entry: &Value) -> Option<Self> {
        let id = entry["id"].as_i64()?;
        let path = tokio::fs::canonicalize(text(entry, "file_path"))
            .await
            .ok()?;
        let root = tokio::fs::canonicalize(s.config.data_dir.join("audio_cache"))
            .await
            .ok()?;
        if !path.starts_with(root) {
            return None;
        }
        let revision = Self::revision(&path).await?;
        Some(Self { id, path, revision })
    }

    async fn revision(path: &Path) -> Option<String> {
        let meta = tokio::fs::metadata(path).await.ok()?;
        if !meta.is_file() || !(1..=MAX_SCAN_BYTES).contains(&meta.len()) {
            return None;
        }
        let modified = meta.modified().ok()?.duration_since(UNIX_EPOCH).ok()?;
        // Include analyzer version so changes to the measurement can invalidate old results.
        Some(format!("r128-v1:{}:{}", meta.len(), modified.as_nanos()))
    }

    async fn lookup(&self, s: &Shared) -> Result<Option<Measurement>> {
        Ok(sqlx::query_as(
            "SELECT integrated_lufs, true_peak_dbtp FROM audio_cache_loudness
             WHERE cache_entry_id=? AND revision=?",
        )
        .bind(self.id)
        .bind(&self.revision)
        .fetch_optional(&s.db)
        .await?)
    }

    async fn schedule(self, s: &Shared) {
        let key = format!("{}:{}", self.id, self.revision);
        if s.normalization.failures.get(&key).await.is_some() {
            return;
        }
        {
            let mut scheduled = s.normalization.scheduled.lock().await;
            if scheduled.len() >= MAX_SCHEDULED_SCANS || !scheduled.insert(key.clone()) {
                return;
            }
        }
        let s = s.clone();
        tokio::spawn(async move {
            if let Ok(_permit) = s.normalization.slot.acquire().await {
                self.measure(&s, &key).await;
            }
            s.normalization.scheduled.lock().await.remove(&key);
        });
    }

    async fn measure(self, s: &Shared, key: &str) {
        if !settings(s).await.is_ok_and(|settings| settings.enabled)
            || Self::revision(&self.path).await.as_deref() != Some(&self.revision)
            || !matches!(self.lookup(s).await, Ok(None))
        {
            return;
        }
        let Some((integrated, peak)) = analyze(&self.path).await else {
            s.normalization.failures.insert(key.to_owned(), ()).await;
            tracing::debug!(cache_entry_id = self.id, "Loudness analysis unavailable");
            return;
        };
        if Self::revision(&self.path).await.as_deref() != Some(&self.revision) {
            return;
        }
        // The cache entry may have been deleted while FFmpeg was reading its file.
        if let Err(error) = sqlx::query(
            "INSERT INTO audio_cache_loudness(cache_entry_id,revision,integrated_lufs,true_peak_dbtp)
             SELECT id,?,?,? FROM audio_cache_entries WHERE id=?
             ON CONFLICT(cache_entry_id) DO UPDATE SET revision=excluded.revision,
             integrated_lufs=excluded.integrated_lufs,true_peak_dbtp=excluded.true_peak_dbtp",
        )
        .bind(self.revision)
        .bind(integrated)
        .bind(peak)
        .bind(self.id)
        .execute(&s.db)
        .await
        {
            tracing::warn!(%error, "Could not save loudness analysis");
        }
    }
}

async fn analyze(path: &Path) -> Option<Measurement> {
    // FFmpeg's output is discarded. Use only the input measurements and reject
    // incomplete decodes, playlist demuxers, and network subresources.
    let mut command = Command::new("ffmpeg");
    command
        .kill_on_drop(true)
        .args([
            "-nostdin",
            "-hide_banner",
            "-nostats",
            "-loglevel",
            "info",
            "-xerror",
            "-filter_threads",
            "1",
            "-threads",
            "1",
            "-protocol_whitelist",
            "file",
            "-format_whitelist",
            "mov,matroska,webm,ogg,mp3,aac,flac,wav",
            "-i",
        ])
        .arg(path)
        .args([
            "-map",
            "0:a:0",
            "-af",
            "loudnorm=dual_mono=true:print_format=json",
            "-f",
            "null",
            "-",
        ]);
    let output = tokio::time::timeout(Duration::from_secs(60), command.output())
        .await
        .ok()?
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let stderr = String::from_utf8_lossy(&output.stderr);
    let json = &stderr[stderr.rfind('{')?..=stderr.rfind('}')?];
    let stats: Value = serde_json::from_str(json).ok()?;
    let integrated = stats["input_i"].as_str()?.parse::<f64>().ok()?;
    let peak = stats["input_tp"].as_str()?.parse::<f64>().ok()?;
    Some((
        (-100.0..=10.0).contains(&integrated).then_some(integrated),
        (-150.0..=20.0).contains(&peak).then_some(peak),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{App, Config};
    use axum::{
        Router,
        body::Body,
        http::{Request, StatusCode},
    };
    use http_body_util::BodyExt;
    use tower::ServiceExt;

    async fn fixture() -> (tempfile::TempDir, Shared, Value) {
        let dir = tempfile::tempdir().unwrap();
        let state = App::open(Config {
            data_dir: dir.path().to_owned(),
            jwt_secret: "test-secret-of-at-least-thirty-two-bytes".into(),
            youtube_bin: "/missing/extractor".into(),
            jellyfin_url: None,
            jellyfin_allowed_urls: vec![],
        })
        .await
        .unwrap();
        sqlx::query(
            "INSERT INTO users(id,username,display_name,password_hash,household_id,is_root_admin)
             VALUES (1,'admin','Admin','unused',1,1), (2,'listener','Listener','unused',1,0)",
        )
        .execute(&state.db)
        .await
        .unwrap();
        let user = auth::user(&state, 1).await.unwrap();
        (dir, state, user)
    }

    async fn request(
        app: &Router,
        token: &str,
        method: &str,
        path: &str,
        body: Value,
    ) -> (StatusCode, Value) {
        let response = app
            .clone()
            .oneshot(
                Request::builder()
                    .method(method)
                    .uri(path)
                    .header("authorization", format!("Bearer {token}"))
                    .body(Body::from(body.to_string()))
                    .unwrap(),
            )
            .await
            .unwrap();
        let status = response.status();
        let bytes = response.into_body().collect().await.unwrap().to_bytes();
        (status, serde_json::from_slice(&bytes).unwrap())
    }

    #[test]
    fn attenuates_to_target_or_peak_ceiling_and_never_boosts() {
        assert_eq!(gain_db(-18.0, -8.0, Some(-0.2)), -10.0);
        assert_eq!(gain_db(-18.0, -23.0, Some(-3.0)), 0.0);
        assert_eq!(gain_db(-18.0, -20.0, Some(0.5)), -1.5);
        assert_eq!(gain_db(-18.0, -23.0, None), 0.0);
    }

    #[tokio::test]
    async fn server_policy_is_admin_only_and_uses_only_the_listeners_library() {
        let (_dir, state, user) = fixture().await;
        let app = crate::router(state.clone());
        let admin = auth::token(&state, 1, None).unwrap();
        let listener = auth::token(&state, 2, None).unwrap();
        let path = "/api/admin/normalization";
        assert_eq!(
            request(&app, &admin, "GET", path, json!({})).await.1,
            json!({"enabled":false,"target_lufs":-18.0})
        );
        let policy = json!({"enabled":true,"target_lufs":-20.0});
        assert_eq!(
            request(&app, &listener, "PUT", path, policy.clone())
                .await
                .0,
            StatusCode::FORBIDDEN
        );
        assert_eq!(
            request(
                &app,
                &admin,
                "PUT",
                path,
                json!({"enabled":true,"target_lufs":-1})
            )
            .await
            .0,
            StatusCode::BAD_REQUEST
        );
        assert_eq!(
            request(&app, &admin, "PUT", path, policy.clone()).await,
            (StatusCode::OK, policy)
        );

        let item = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        sqlx::query("INSERT INTO library_tracks(user_id,item_id,title,normalization_gain_db,generation) VALUES(1,?,'Song',-6,'test')")
            .bind(item)
            .execute(&state.db)
            .await
            .unwrap();
        let vid = format!("jf_{item}");
        let body = json!({"video_ids":[vid]});
        let batch_path = "/api/music/normalization";
        let (_, batch) = request(&app, &admin, "POST", batch_path, body.clone()).await;
        assert_eq!(batch["gain_db"][&vid], -8.0);
        assert_eq!(
            request(&app, &listener, "POST", batch_path, body.clone())
                .await
                .1,
            json!({"gain_db":{}})
        );
        let ticket = auth::token(&state, 1, Some(vid.clone())).unwrap();
        assert_eq!(
            request(&app, &ticket, "POST", batch_path, body).await.0,
            StatusCode::FORBIDDEN
        );
        let stream = media::stream_info(&state, &user, &vid).await.unwrap();
        assert_eq!(stream["normalization_gain_db"], -8.0);
    }

    #[tokio::test]
    #[ignore = "requires FFmpeg on PATH"]
    async fn cached_measurements_follow_file_revisions_without_changing_audio_bytes() {
        let (dir, state, user) = fixture().await;
        let cache = dir.path().join("audio_cache");
        tokio::fs::create_dir(&cache).await.unwrap();
        let vid = "abcdefghijk";
        let path = cache.join(format!("{vid}.media"));
        let encoded = Command::new("ffmpeg")
            .args([
                "-v",
                "error",
                "-f",
                "lavfi",
                "-i",
                "sine=frequency=440:duration=2",
                "-af",
                "volume=7",
                "-c:a",
                "pcm_s16le",
                "-f",
                "wav",
            ])
            .arg(&path)
            .status()
            .await
            .unwrap();
        assert!(encoded.success());
        let original = tokio::fs::read(&path).await.unwrap();
        sqlx::query("INSERT INTO audio_cache_entries(video_id,file_path,title) VALUES(?,?,'Synthetic tone')")
            .bind(vid)
            .bind(path.to_str().unwrap())
            .execute(&state.db)
            .await
            .unwrap();
        update_settings(&state, json!({"enabled":true,"target_lufs":-18.0}))
            .await
            .unwrap();
        let body = json!({"video_ids":[vid]});
        assert!(playback_gains(&state, &user, &body).await.unwrap()["gain_db"][vid].is_null());
        let initial_gain = tokio::time::timeout(Duration::from_secs(10), async {
            loop {
                let result = playback_gains(&state, &user, &body).await.unwrap();
                if let Some(gain) = result["gain_db"][vid].as_f64() {
                    break gain;
                }
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
        })
        .await
        .unwrap();
        assert!(initial_gain < -5.0);
        assert_eq!(tokio::fs::read(&path).await.unwrap(), original);
        update_settings(&state, json!({"enabled":true,"target_lufs":-22.0}))
            .await
            .unwrap();
        let result = playback_gains(&state, &user, &body).await.unwrap();
        assert!((result["gain_db"][vid].as_f64().unwrap() - initial_gain + 4.0).abs() < 0.001);
        tokio::fs::write(&path, b"replacement file").await.unwrap();
        assert!(playback_gains(&state, &user, &body).await.unwrap()["gain_db"][vid].is_null());
    }
}
