use crate::{
    Params, Shared, auth,
    db::{self, id, required, text},
    error::{ApiError, Result},
    library, media, search,
};
use axum::http::StatusCode;
use serde_json::{Value, json};

pub const TRACK_ROWS: &str = "SELECT t.*, u.display_name AS added_by_display_name,
    r.video_id IS NOT NULL AS incorrect_match
    FROM playlist_tracks t
    LEFT JOIN users u ON u.id=t.added_by_user_id
    LEFT JOIN playlist_track_rejections r ON r.playlist_track_id=t.id AND r.video_id=t.video_id";

async fn row(db: &mut sqlx::SqliteConnection, playlist_id: i64, track_id: i64) -> Result<Value> {
    let row = sqlx::query(&format!("{TRACK_ROWS} WHERE t.playlist_id=? AND t.id=?"))
        .bind(playlist_id)
        .bind(track_id)
        .fetch_optional(db)
        .await?
        .ok_or_else(ApiError::missing)?;
    Ok(db::value(&row))
}

pub async fn read(s: &Shared, playlist_id: i64, track_id: i64) -> Result<Value> {
    row(&mut *s.db.acquire().await?, playlist_id, track_id).await
}

fn check_recording(track: &Value, expected: &Value) -> Result<()> {
    if track["video_id"] != *expected {
        return Err(ApiError(
            StatusCode::CONFLICT,
            "The playlist recording changed. Reopen track options to see the current match.".into(),
        ));
    }
    Ok(())
}

pub async fn flag(s: &Shared, playlist_id: i64, track_id: i64, body: &Value) -> Result<Value> {
    let video_id = required(body, "expected_video_id", 100)?;
    let mut tx = s.db.begin_with("BEGIN IMMEDIATE").await?;
    let track = row(&mut tx, playlist_id, track_id).await?;
    check_recording(&track, &json!(video_id))?;
    sqlx::query(
        "INSERT INTO playlist_track_rejections(playlist_track_id,video_id)
         VALUES(?,?) ON CONFLICT(playlist_track_id,video_id) DO NOTHING",
    )
    .bind(track_id)
    .bind(video_id)
    .execute(&mut *tx)
    .await?;
    let updated = row(&mut tx, playlist_id, track_id).await?;
    tx.commit().await?;
    Ok(updated)
}

pub async fn replace(
    s: &Shared,
    u: &Value,
    playlist_id: i64,
    track_id: i64,
    candidate: &Value,
) -> Result<Value> {
    let video_id = text(candidate, "video_id");
    let expected = candidate.get("expected_video_id");
    if expected.is_some() {
        auth::enforce(s, u, Some(candidate), true).await?;
    }
    let mut tx = s.db.begin_with("BEGIN IMMEDIATE").await?;
    let track = row(&mut tx, playlist_id, track_id).await?;
    if let Some(expected) = expected {
        check_recording(&track, expected)?;
    }
    let rejected = sqlx::query_scalar::<_, bool>(
        "SELECT EXISTS(SELECT 1 FROM playlist_track_rejections WHERE playlist_track_id=? AND video_id=?)",
    )
    .bind(track_id)
    .bind(video_id)
    .fetch_one(&mut *tx)
    .await?;
    if rejected {
        return Err(ApiError::bad(
            "This recording was flagged for this playlist entry",
        ));
    }
    let original_metadata = [
        "source_spotify_id",
        "source_title",
        "source_artist",
        "source_duration_ms",
    ]
    .iter()
    .any(|key| !track[*key].is_null());
    sqlx::query(
        "UPDATE playlist_tracks SET video_id=?,title=?,artist=?,thumbnail_url=?,duration_sec=?,
         match_status='matched',match_score=100 WHERE playlist_id=? AND id=?",
    )
    .bind(video_id)
    .bind(if original_metadata {
        text(&track, "title")
    } else {
        text(candidate, "title")
    })
    .bind(if original_metadata {
        track["artist"].as_str()
    } else {
        candidate["artist"].as_str()
    })
    .bind(candidate["thumbnail_url"].as_str())
    .bind(candidate["duration_sec"].as_i64())
    .bind(playlist_id)
    .bind(track_id)
    .execute(&mut *tx)
    .await?;
    sqlx::query("UPDATE playlists SET updated_at=CURRENT_TIMESTAMP WHERE id=?")
        .bind(playlist_id)
        .execute(&mut *tx)
        .await?;
    let updated = row(&mut tx, playlist_id, track_id).await?;
    tx.commit().await?;
    Ok(updated)
}

fn original_field<'a>(track: &'a Value, source: &str, fallback: &str) -> &'a str {
    let value = text(track, source).trim();
    if value.is_empty() {
        text(track, fallback).trim()
    } else {
        value
    }
}

fn provider_query(query: &str) -> &str {
    let mut end = query.len().min(300);
    while !query.is_char_boundary(end) {
        end -= 1;
    }
    query[..end].trim_end()
}

pub async fn alternatives(s: &Shared, u: &Value, track: Value, params: &Params) -> Result<Value> {
    let child = auth::enforce(s, u, None, true).await?;
    let options = search::options(s, u, &Params::new(), child.as_ref()).await?;
    let title = original_field(&track, "source_title", "title");
    let artist = original_field(&track, "source_artist", "artist");
    let duration = track["source_duration_ms"]
        .as_i64()
        .filter(|&ms| ms > 0)
        .map(|ms| ms / 1000)
        .or_else(|| track["duration_sec"].as_i64());
    let default_query = format!("{artist} {title}");
    let edited_query = params
        .get("q")
        .map(|value| value.trim())
        .filter(|value| !value.is_empty());
    if edited_query.is_some_and(|query| query.len() > 300) {
        return Err(ApiError::bad("Enter a search of 1–300 bytes"));
    }
    let query = edited_query.unwrap_or_else(|| provider_query(default_query.trim()));
    // Search Jellyfin by title first. Its metadata can list fewer featured artists than Spotify.
    let library_params = Params::from([
        ("q".into(), edited_query.unwrap_or(title).into()),
        ("limit".into(), "200".into()),
    ]);
    let (local, youtube, rejected) = tokio::join!(
        library::tracks(s, u, &library_params),
        async {
            auth::budget(s, format!("youtube-search:{}", id(u)), 120).await?;
            media::search(s, query, 25).await
        },
        db::all(
            &s.db,
            "SELECT video_id FROM playlist_track_rejections WHERE playlist_track_id=?",
            vec![json!(id(&track))],
        ),
    );
    let rejected = rejected?;
    let youtube_error = youtube.as_ref().err().map(|error| error.1.clone());
    let mut seen = rejected
        .iter()
        .map(|row| text(row, "video_id").to_owned())
        .collect::<std::collections::HashSet<_>>();
    seen.insert(text(&track, "video_id").to_owned());
    let mut candidates = local?;
    candidates.extend(youtube.unwrap_or_default());
    candidates.retain(|candidate| {
        child
            .as_ref()
            .is_none_or(|settings| auth::blocked(settings, candidate).is_none())
            && seen.insert(text(candidate, "video_id").to_owned())
    });
    let mut candidates = search::rank(candidates, query, &options);
    if edited_query.is_none() {
        let source = json!({"title":title,"artist":artist,"duration_sec":duration});
        search::rank_playlist_matches(&mut candidates, &source);
    }
    let mut jellyfin_count = 0;
    let mut youtube_count = 0;
    candidates.retain(|candidate| {
        let count = if candidate["source"] == "jellyfin" {
            &mut jellyfin_count
        } else {
            &mut youtube_count
        };
        *count += 1;
        *count <= 12
    });
    Ok(json!({"tracks":candidates,"youtube_error":youtube_error}))
}
