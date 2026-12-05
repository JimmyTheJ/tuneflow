use crate::{
    Params, Shared, auth,
    db::{self, id, text},
    error::{ApiError, Result},
    media, number, playlist_matches,
};
use axum::http::StatusCode;
use serde_json::{Value, json};
use sqlx::{Sqlite, Transaction};
use std::{path::Path, time::Duration};
use tokio::process::Command;

const FORMATS: &str = "mov,matroska,webm,ogg,mp3,aac,flac,wav";

pub fn seconds(cs: i64) -> f64 {
    cs as f64 / 100.0
}

async fn saved(s: &Shared, vid: &str) -> Result<Option<Value>> {
    db::optional(
        &s.db,
        "SELECT * FROM audio_cache_trims WHERE video_id=?",
        vec![json!(vid)],
    )
    .await
}

async fn exists(row: &Value) -> bool {
    tokio::fs::try_exists(text(row, "file_path"))
        .await
        .unwrap_or(false)
}

pub async fn cached(s: &Shared, vid: &str) -> Result<Option<Value>> {
    if let Some(edit) = saved(s, vid).await?
        && exists(&edit).await
    {
        return Ok(Some(edit));
    }
    Ok(None)
}

fn conflict() -> ApiError {
    ApiError(
        StatusCode::CONFLICT,
        "The recording or saved trim changed. Reopen the trim editor.".into(),
    )
}

async fn duration(path: &Path) -> Result<i64> {
    let output = tokio::time::timeout(
        Duration::from_secs(6),
        Command::new("ffprobe")
            .kill_on_drop(true)
            .args([
                "-v",
                "error",
                "-protocol_whitelist",
                "file",
                "-format_whitelist",
                FORMATS,
                "-show_entries",
                "format=duration",
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                "-i",
            ])
            .arg(path)
            .output(),
    )
    .await
    .map_err(|_| ApiError::upstream("Measuring the original recording timed out"))??;
    if output.status.success()
        && let Ok(duration) = String::from_utf8_lossy(&output.stdout)
            .trim()
            .parse::<f64>()
        && duration.is_finite()
        && duration >= 0.01
    {
        return Ok((duration * 100.0 + 1e-7).floor() as i64);
    }
    Err(ApiError::bad("Could not measure the original recording"))
}

async fn render(input: &Path, start: i64, end: i64, output: &Path) -> Result<()> {
    // Cut decoded audio on the original timeline, then start the exported timestamps at zero.
    let filter = format!(
        "asetpts=PTS-STARTPTS,atrim=start={:.2}:end={:.2},asetpts=PTS-STARTPTS",
        seconds(start),
        seconds(end)
    );
    let result = tokio::time::timeout(
        Duration::from_secs(22),
        Command::new("ffmpeg")
            .kill_on_drop(true)
            .args([
                "-nostdin",
                "-loglevel",
                "error",
                "-xerror",
                "-y",
                "-threads",
                "1",
                "-protocol_whitelist",
                "file",
                "-format_whitelist",
                FORMATS,
                "-i",
            ])
            .arg(input)
            .args([
                "-map",
                "0:a:0",
                "-af",
                &filter,
                "-map_metadata",
                "-1",
                "-c:a",
                "aac",
                "-b:a",
                "192k",
                "-threads",
                "1",
                "-movflags",
                "+faststart",
                "-fs",
                "134217728",
                "-f",
                "mp4",
            ])
            .arg(output)
            .output(),
    )
    .await
    .map_err(|_| ApiError::upstream("Rendering the trim timed out"))??;
    if !result.status.success() {
        return Err(ApiError::upstream("Could not render the trimmed recording"));
    }
    Ok(())
}

pub async fn edit_playlist_track(
    s: &Shared,
    u: &Value,
    pid: i64,
    tid: i64,
    action: &str,
    body: &Value,
) -> Result<Value> {
    let track = playlist_matches::read(s, pid, tid).await?;
    let vid = text(&track, "video_id");
    if track["video_id"] != body["expected_video_id"] {
        return Err(conflict());
    }
    if !media::youtube_id(vid) || track["match_status"] != "matched" {
        return Err(ApiError::bad(
            "Trimming is available for matched YouTube recordings",
        ));
    }
    auth::enforce(s, u, Some(&track), false).await?;
    let _slot = s.trim_slot.try_acquire().map_err(|_| {
        ApiError(
            StatusCode::SERVICE_UNAVAILABLE,
            "Another trim is being prepared. Try again shortly.".into(),
        )
    })?;
    let original = tokio::time::timeout(Duration::from_secs(23), media::cache_original(s, u, vid))
        .await
        .map_err(|_| ApiError::upstream("Preparing the original recording timed out"))??;
    let _cache = s.audio_cache_gate.lock().await;
    let original_path = Path::new(text(&original, "file_path"));
    let existing = saved(s, vid).await?;
    let expected = existing
        .as_ref()
        .map_or(&Value::Null, |row| &row["revision"]);
    if action != "prepare" && body.get("expected_revision") != Some(expected) {
        return Err(conflict());
    }

    let duration_cs = match existing
        .as_ref()
        .and_then(|row| row["original_duration_cs"].as_i64())
    {
        Some(cs) => cs,
        None => duration(original_path).await?,
    };
    let token = auth::token(s, id(u), Some(vid.into()))?;
    let base = format!("/api/music/audio/{vid}?token={token}");
    let mut result = json!({
        "duration_cs": duration_cs,
        "original_audio_url": format!("{base}&version=original"),
        "trim": null,
    });

    if action == "prepare" {
        if let Some(row) = &existing {
            result["trim"] = json!({"revision":row["revision"],"start_cs":row["start_cs"],"end_cs":row["end_cs"]});
            if exists(row).await {
                result["trim_audio_url"] =
                    json!(format!("{base}&version={}", text(row, "revision")));
            }
        }
        return Ok(result);
    }
    if action == "reset" {
        let mut tx = current_recording(s, pid, tid, vid).await?;
        sqlx::query("DELETE FROM audio_cache_trims WHERE video_id=?")
            .bind(vid)
            .execute(&mut *tx)
            .await?;
        tx.commit().await?;
        remove_file(s, vid, expected.as_str()).await;
        return Ok(result);
    }

    let (start, end) = body["start_cs"]
        .as_i64()
        .zip(body["end_cs"].as_i64())
        .filter(|&(start, end)| start >= 0 && end > start && end <= duration_cs)
        .ok_or_else(|| ApiError::bad("Choose a start and end within the original recording"))?;
    let revision = uuid::Uuid::new_v4().to_string();
    let dir = s.config.data_dir.join("audio_cache");
    let temp = tempfile::NamedTempFile::new_in(&dir)?;
    render(original_path, start, end, temp.path()).await?;
    let size = tokio::fs::metadata(temp.path()).await?.len();
    if size == 0 || size >= 134_217_728 {
        return Err(ApiError::bad(
            "Could not render the trim within the audio cache limit",
        ));
    }
    let mut tx = current_recording(s, pid, tid, vid).await?;
    let new_path = dir.join(format!("{vid}.{revision}.m4a"));
    tokio::fs::rename(temp.path(), &new_path).await?;
    let saved = async {
        sqlx::query("INSERT INTO audio_cache_trims(video_id,revision,file_path,file_size_bytes,original_duration_cs,start_cs,end_cs,updated_by_user_id)
         VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(video_id) DO UPDATE SET revision=excluded.revision,file_path=excluded.file_path,
         file_size_bytes=excluded.file_size_bytes,original_duration_cs=excluded.original_duration_cs,start_cs=excluded.start_cs,
         end_cs=excluded.end_cs,updated_by_user_id=excluded.updated_by_user_id,updated_at=CURRENT_TIMESTAMP")
            .bind(vid)
            .bind(&revision)
            .bind(new_path.to_string_lossy().as_ref())
            .bind(size as i64)
            .bind(duration_cs)
            .bind(start)
            .bind(end)
            .bind(id(u))
            .execute(&mut *tx)
            .await?;
        tx.commit().await
    }.await;
    if let Err(error) = saved {
        let _ = tokio::fs::remove_file(new_path).await;
        return Err(error.into());
    }
    remove_file(s, vid, expected.as_str()).await;
    result["trim"] = json!({"revision": revision, "start_cs": start, "end_cs": end});
    result["trim_audio_url"] = json!(format!("{base}&version={revision}"));
    Ok(result)
}

async fn current_recording(
    s: &Shared,
    pid: i64,
    tid: i64,
    vid: &str,
) -> Result<Transaction<'static, Sqlite>> {
    let mut tx = s.db.begin_with("BEGIN IMMEDIATE").await?;
    let matches: bool = sqlx::query_scalar(
        "SELECT EXISTS(SELECT 1 FROM playlist_tracks t JOIN playlists p ON p.id=t.playlist_id
         WHERE t.id=? AND p.id=? AND p.deleted_at IS NULL AND t.video_id=? AND t.match_status='matched')"
    ).bind(tid).bind(pid).bind(vid).fetch_one(&mut *tx).await?;
    if !matches {
        return Err(conflict());
    }
    Ok(tx)
}

async fn remove_file(s: &Shared, vid: &str, revision: Option<&str>) {
    if let Some(revision) = revision.filter(|value| uuid::Uuid::parse_str(value).is_ok()) {
        let path = s
            .config
            .data_dir
            .join("audio_cache")
            .join(format!("{vid}.{revision}.m4a"));
        if let Err(error) = tokio::fs::remove_file(path).await
            && error.kind() != std::io::ErrorKind::NotFound
        {
            tracing::warn!(%error, video_id=vid, "Could not remove superseded audio trim");
        }
    }
}

pub async fn list(s: &Shared, q: &Params) -> Result<Value> {
    let limit = number(q, "limit", 25, 1, 100);
    let offset = number(q, "offset", 0, 0, i64::MAX - limit);
    let mut rows = db::all(&s.db,
        "SELECT t.video_id,t.revision,t.original_duration_cs,t.start_cs,t.end_cs,t.file_size_bytes,t.updated_at,
           a.title,a.artist,u.username AS updated_by_username
         FROM audio_cache_trims t JOIN audio_cache_entries a USING(video_id)
         LEFT JOIN users u ON u.id=t.updated_by_user_id ORDER BY t.updated_at DESC,t.video_id LIMIT ? OFFSET ?",
        vec![json!(limit+1),json!(offset)],
    ).await?;
    let has_more = rows.len() > limit as usize;
    rows.truncate(limit as usize);
    Ok(json!({"entries":rows,"has_more":has_more}))
}
