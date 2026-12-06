use crate::{
    Params, Shared, auth,
    db::{self, id, text},
    error::{ApiError, Result},
    jellyfin, normalization, trims,
};
use axum::{
    body::Body,
    http::{HeaderMap, Method, Request, StatusCode},
    response::{IntoResponse, Response},
};
use futures_util::StreamExt;
use serde_json::{Value, json};
use std::{
    path::Path,
    sync::atomic::Ordering,
    time::{Duration, Instant},
};
use tokio::{io::AsyncWriteExt, process::Command};

const MAX_CACHE_BYTES: u64 = 128 * 1024 * 1024;

pub fn youtube_id(v: &str) -> bool {
    v.len() == 11
        && v.bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}
pub fn track(e: &Value) -> Option<Value> {
    let vid = text(e, "id");
    if !youtube_id(vid) {
        return None;
    }
    Some(
        json!({"id":format!("youtube:{vid}"),"video_id":vid,"source":"youtube","title":e["track"].as_str().or(e["title"].as_str()).unwrap_or(vid),"artist":e["artist"].as_str().or(e["uploader"].as_str()).or(e["channel"].as_str()),"duration_sec":e["duration"].as_f64().map(|v|v as i64),"thumbnail_url":format!("https://i.ytimg.com/vi/{vid}/hqdefault.jpg"),"source_title":e["title"],"uploader":e["uploader"].as_str().or(e["channel"].as_str()),"channel_id":e["channel_id"]}),
    )
}
pub async fn extract(s: &Shared, args: Vec<String>, seconds: u64) -> Result<Value> {
    tokio::time::timeout(Duration::from_secs(seconds), async {
        let _permit = s
            .extractor_slots
            .clone()
            .acquire_owned()
            .await
            .map_err(|_| ApiError::upstream("Server shutting down"))?;
        let mut command = Command::new(&s.config.youtube_bin);
        command.args([
            "--ignore-config",
            "--no-warnings",
            "--no-progress",
            "--no-check-formats",
            "--socket-timeout",
            "5",
            "--retries",
            "0",
            "--extractor-retries",
            "0",
            "--js-runtimes",
            "deno",
            "--js-runtimes",
            "node",
        ]);
        if let Ok(url) = std::env::var("YTDLP_POT_URL")
            && url.starts_with("http://")
        {
            command.args([
                "--extractor-args",
                &format!("youtubepot-bgutilhttp:base_url={url}"),
            ]);
        }
        let out = command
            .args(args)
            .kill_on_drop(true)
            .output()
            .await
            .map_err(|_| {
                ApiError::upstream(
                    "YouTube extractor unavailable; install yt-dlp and its JavaScript runtime",
                )
            })?;
        if !out.status.success() {
            tracing::warn!(code=?out.status.code(),"YouTube extractor failed");
            return Err(ApiError::upstream("YouTube could not provide this track"));
        }
        serde_json::from_slice(&out.stdout)
            .map_err(|_| ApiError::upstream("Invalid YouTube extractor response"))
    })
    .await
    .map_err(|_| {
        ApiError(
            StatusCode::GATEWAY_TIMEOUT,
            "YouTube lookup timed out".into(),
        )
    })?
}
pub async fn search(s: &Shared, query: &str, limit: i64) -> Result<Vec<Value>> {
    let key = format!("youtube:{}:{limit}", query.trim().to_lowercase());
    let s2 = s.clone();
    let query = query.to_string();
    let p = s
        .searches
        .try_get_with(key, async move {
            let p = extract(
                &s2,
                vec![
                    "--flat-playlist".into(),
                    "--dump-single-json".into(),
                    "--".into(),
                    format!("ytsearch{limit}:{query}"),
                ],
                10,
            )
            .await?;
            Ok::<Value, ApiError>(p)
        })
        .await
        .map_err(|e| (*e).clone())?;
    Ok(p["entries"]
        .as_array()
        .map(|a| a.iter().filter_map(track).collect())
        .unwrap_or_default())
}
pub async fn resolve(s: &Shared, vid: &str, video: bool) -> Result<Value> {
    if !youtube_id(vid) {
        return Err(ApiError::bad("Invalid YouTube ID"));
    }
    let key = format!("{}:{vid}", if video { "video" } else { "audio" });
    if let Some(error) = s.failures.get(&key).await {
        return Err(error);
    }
    let failure_key = key.clone();
    let s2 = s.clone();
    let vid = vid.to_owned();
    let started = Instant::now();
    let result = s
        .streams
        .try_get_with(key, async move {
            let selector = if video {
                "best[ext=mp4][height<=720]/best[height<=720]"
            } else {
                "bestaudio[ext=m4a]/bestaudio[ext=webm]/bestaudio"
            };
            let p = extract(
                &s2,
                vec![
                    "--no-playlist".into(),
                    "--dump-single-json".into(),
                    "-f".into(),
                    selector.into(),
                    "--".into(),
                    format!("https://www.youtube.com/watch?v={vid}"),
                ],
                25,
            )
            .await?;
            let mut t = track(&p)
                .ok_or_else(|| ApiError::upstream("YouTube returned an invalid recording"))?;
            t["upstream_url"] = p["url"].clone();
            t["upstream_headers"] = p["http_headers"].clone();
            if !t["upstream_url"].is_string() {
                return Err(ApiError::upstream("No playable audio available"));
            }
            t["mime_type"] = json!(match text(&p, "ext") {
                "m4a" => "audio/mp4",
                "mp4" => "video/mp4",
                "webm" if video => "video/webm",
                "webm" => "audio/webm",
                "opus" => "audio/ogg",
                _ => "application/octet-stream",
            });
            Ok::<Value, ApiError>(t)
        })
        .await
        .map_err(|e| (*e).clone());
    if let Err(e) = &result {
        s.failures.insert(failure_key, e.clone()).await;
    }
    s.metrics.resolves.fetch_add(1, Ordering::Relaxed);
    s.metrics
        .resolve_ms
        .fetch_add(started.elapsed().as_millis() as u64, Ordering::Relaxed);
    result
}
pub async fn stream_info(s: &Shared, u: &Value, vid: &str) -> Result<Value> {
    let (mut t, normalization_source) = if let Some(item) = vid.strip_prefix("jf_") {
        let row = db::one(
            &s.db,
            "SELECT * FROM library_tracks WHERE user_id=? AND item_id=?",
            vec![json!(id(u)), json!(item)],
        )
        .await?;
        (crate::library::track_from_row(s, u, &row)?, Some(row))
    } else if let Some(entry) = cached_original(s, vid).await? {
        (
            json!({"video_id":vid,"title":entry["title"],"artist":entry["artist"],"duration_sec":entry["duration_sec"],"thumbnail_url":entry["thumbnail_url"],"mime_type":entry["mime_type"],"source":"youtube"}),
            Some(entry),
        )
    } else {
        (resolve(s, vid, false).await?, None)
    };
    auth::enforce(s, u, Some(&t), false).await?;
    if let Some(source) = normalization_source
        && let Some(gain) = normalization::gain_for_stream(s, vid, &source).await
    {
        t["normalization_gain_db"] = json!(gain);
    }
    let ticket = auth::token(s, id(u), Some(vid.into()))?;
    let edited = if youtube_id(vid) {
        trims::cached(s, vid).await?
    } else {
        None
    };
    let version = edited
        .as_ref()
        .map_or("original", |row| text(row, "revision"));
    t["audio_url"] = json!(format!(
        "/api/music/audio/{vid}?token={ticket}&version={version}"
    ));
    if youtube_id(vid) {
        t["original_audio_url"] = json!(format!(
            "/api/music/audio/{vid}?token={ticket}&version=original"
        ));
        t["audio_version"] = json!(version);
    }
    if let Some(edit) = &edited {
        t["mime_type"] = json!("audio/mp4");
        t["duration_sec"] = json!(trims::seconds(
            edit["end_cs"].as_i64().unwrap_or(0) - edit["start_cs"].as_i64().unwrap_or(0)
        ));
    }
    t["playable_video_id"] = json!(vid);
    t["has_video"] = json!(youtube_id(vid) && version == "original");
    if t["has_video"] == true {
        t["video_url"] = json!(format!("/api/music/video/{vid}?token={ticket}"));
    }
    t.as_object_mut().unwrap().remove("upstream_url");
    t.as_object_mut().unwrap().remove("upstream_headers");
    Ok(t)
}
pub async fn serve(
    s: &Shared,
    u: &Value,
    path: &str,
    q: &Params,
    h: &HeaderMap,
    method: Method,
) -> Result<Response> {
    let vid = path.rsplit('/').next().unwrap_or("");
    let image = path.starts_with("library/images/");
    let video = path.starts_with("music/video/");
    auth::enforce(s, u, None, false).await?;
    if let Some(item) = vid.strip_prefix("jf_") {
        let row = db::one(
            &s.db,
            "SELECT * FROM library_tracks WHERE user_id=? AND item_id=?",
            vec![json!(id(u)), json!(item)],
        )
        .await?;
        let track = crate::library::track_from_row(s, u, &row)?;
        auth::enforce(s, u, Some(&track), false).await?;
        // Re-check live authorization; cached metadata never grants access to removed items.
        jellyfin::item(s, u, item).await?;
        let c = jellyfin::connection(s, u).await?;
        let endpoint = if image {
            format!("/Items/{}/Images/Primary", text(&row, "image_id"))
        } else {
            format!("/Audio/{item}/stream")
        };
        let mut request = jellyfin::request(s, &c, &endpoint)?;
        if image {
            request = request.query(&[("MaxWidth", "512")]);
        } else {
            request = request.query(&[("Static", "true"), ("UserId", text(&c, "remote_user_id"))]);
        }
        if let Some(range) = h.get("range") {
            request = request.header("Range", range);
        }
        if method == Method::HEAD {
            request = s
                .http
                .head(format!("{}{}", text(&c, "server_url"), endpoint))
                .header("Authorization", jellyfin::authorization(s, &c)?)
                .query(&[("Static", "true"), ("UserId", text(&c, "remote_user_id"))]);
        }
        return proxy(s, request.send().await?, None, false).await;
    }
    if !youtube_id(vid) || image {
        return Err(ApiError::bad("Invalid media ID"));
    }
    let entry = db::optional(
        &s.db,
        "SELECT * FROM audio_cache_entries WHERE video_id=?",
        vec![json!(vid)],
    )
    .await?;
    let v = q.get("version").map(String::as_str);
    if !video && v != Some("original") {
        if let Some(edit) = trims::cached(s, vid).await?
            && v.is_none_or(|v| v == text(&edit, "revision"))
            && let Some(original) = &entry
        {
            auth::enforce(s, u, Some(original), false).await?;
            return serve_file(text(&edit, "file_path"), "audio/mp4", h, method).await;
        }
        if v.is_some() {
            return Err(ApiError(
                StatusCode::CONFLICT,
                "The saved trim changed. Reload the recording.".into(),
            ));
        }
    }
    if !video
        && let Some(e) = entry
        && tokio::fs::try_exists(text(&e, "file_path"))
            .await
            .unwrap_or(false)
    {
        auth::enforce(s, u, Some(&e), false).await?;
        return serve_file(text(&e, "file_path"), text(&e, "mime_type"), h, method).await;
    }
    let (t, response) = open_youtube(s, u, vid, video, h, &method).await?;
    let settings = db::one(&s.db, "SELECT * FROM system_settings WHERE id=1", vec![]).await?;
    let cache = !video
        && method != Method::HEAD
        && settings["cache_enabled"] == true
        && settings["cache_retention_days"] != 0;
    proxy(s, response, Some(t), cache).await
}

async fn serve_file(path: &str, mime: &str, h: &HeaderMap, method: Method) -> Result<Response> {
    let mut req = Request::builder()
        .method(method)
        .uri("/")
        .body(Body::empty())
        .unwrap();
    *req.headers_mut() = h.clone();
    let r = tower_http::services::ServeFile::new(path)
        .try_call(req)
        .await
        .map_err(|_| ApiError::upstream("Cannot read cached track"))?;
    let mut r = r.map(Body::new).into_response();
    if let Ok(mime) = mime.parse() {
        r.headers_mut().insert("content-type", mime);
    }
    r.headers_mut()
        .insert("cache-control", "private, no-store".parse().unwrap());
    Ok(r)
}

async fn open_youtube(
    s: &Shared,
    u: &Value,
    vid: &str,
    video: bool,
    h: &HeaderMap,
    method: &Method,
) -> Result<(Value, reqwest::Response)> {
    let mut t = resolve(s, vid, video).await?;
    auth::enforce(s, u, Some(&t), false).await?;
    let mut response = youtube_request(s, &t, h, method).send().await?;
    if matches!(response.status().as_u16(), 400 | 401 | 403 | 404 | 410) {
        s.streams
            .invalidate(&format!("{}:{vid}", if video { "video" } else { "audio" }))
            .await;
        // A signed CDN URL can expire while the player is waiting. Resolve once more.
        t = resolve(s, vid, video).await?;
        auth::enforce(s, u, Some(&t), false).await?;
        response = youtube_request(s, &t, h, method).send().await?;
    }
    if !response.status().is_success() && response.status().as_u16() != 416 {
        let status = response.status().as_u16();
        tracing::warn!(
            video_id = vid,
            upstream_status = status,
            "YouTube media request failed"
        );
        return Err(ApiError::upstream(match status {
            403 => {
                "YouTube rejected this stream (403). Check the PO token provider and yt-dlp version"
                    .into()
            }
            429 => "YouTube rate limited this server (429); try again later".into(),
            _ => format!("YouTube media server returned HTTP {status}"),
        }));
    }
    if let Some(mime) = response
        .headers()
        .get("content-type")
        .and_then(|h| h.to_str().ok())
    {
        t["mime_type"] = json!(mime);
    }
    Ok((t, response))
}

pub(crate) async fn cached_original(s: &Shared, vid: &str) -> Result<Option<Value>> {
    let entry = db::optional(
        &s.db,
        "SELECT * FROM audio_cache_entries WHERE video_id=?",
        vec![json!(vid)],
    )
    .await?;
    if let Some(row) = &entry
        && tokio::fs::try_exists(text(row, "file_path"))
            .await
            .unwrap_or(false)
    {
        return Ok(entry);
    }
    Ok(None)
}

pub(crate) async fn cache_original(s: &Shared, u: &Value, vid: &str) -> Result<Value> {
    if let Some(row) = cached_original(s, vid).await? {
        auth::enforce(s, u, Some(&row), false).await?;
        return Ok(row);
    }
    let mut headers = HeaderMap::new();
    headers.insert("range", axum::http::HeaderValue::from_static("bytes=0-"));
    let (track, mut response) = open_youtube(s, u, vid, false, &headers, &Method::GET).await?;
    let dir = s.config.data_dir.join("audio_cache");
    tokio::fs::create_dir_all(&dir).await?;
    let temp = tempfile::NamedTempFile::new_in(&dir)?;
    let mut file = tokio::fs::File::create(temp.path()).await?;
    let mut bytes = 0;
    let mut total_bytes = None;
    let incomplete = || ApiError::upstream("Could not download the complete original recording");
    loop {
        let bounds =
            original_download_bounds(&response, bytes, total_bytes).ok_or_else(incomplete)?;
        total_bytes = bounds.total;
        if total_bytes.is_some_and(|total| total > MAX_CACHE_BYTES) {
            return Err(ApiError::bad(
                "The original exceeds the 128 MiB audio cache limit",
            ));
        }
        let mut stream = response.bytes_stream();
        while let Some(chunk) = stream.next().await {
            let chunk = chunk?;
            bytes += chunk.len() as u64;
            if bytes > MAX_CACHE_BYTES {
                return Err(ApiError::bad(
                    "The original exceeds the 128 MiB audio cache limit",
                ));
            }
            if bounds.end.is_some_and(|end| bytes > end) {
                return Err(incomplete());
            }
            file.write_all(&chunk).await?;
        }
        if bytes == 0 || bounds.end.is_some_and(|end| bytes != end) {
            return Err(incomplete());
        }
        if total_bytes.is_none_or(|total| bytes == total) {
            break;
        }

        // Continue against the same resolved source so pieces use the same audio format.
        response = youtube_request(s, &track, &HeaderMap::new(), &Method::GET)
            .header("range", format!("bytes={bytes}-"))
            .send()
            .await?;
    }
    file.flush().await?;
    drop(file);
    commit_original(s, &track, temp.path(), bytes, Some(id(u))).await?;
    cached_original(s, vid).await?.ok_or_else(ApiError::missing)
}

struct DownloadBounds {
    end: Option<u64>,
    total: Option<u64>,
}

fn original_download_bounds(
    response: &reqwest::Response,
    offset: u64,
    known_total: Option<u64>,
) -> Option<DownloadBounds> {
    match response.status() {
        StatusCode::OK if offset == 0 => {
            let length = response.content_length();
            Some(DownloadBounds {
                end: length,
                total: length,
            })
        }
        StatusCode::PARTIAL_CONTENT => {
            let (start, end, total) = content_range(response.headers())?;
            if start != offset || known_total.is_some_and(|known| known != total) {
                return None;
            }
            Some(DownloadBounds {
                end: Some(end),
                total: Some(total),
            })
        }
        _ => None,
    }
}

// Return the exclusive end so callers can compare it directly with bytes written.
fn content_range(headers: &HeaderMap) -> Option<(u64, u64, u64)> {
    let (range, total) = headers
        .get("content-range")?
        .to_str()
        .ok()?
        .strip_prefix("bytes ")?
        .split_once('/')?;
    let (start, last) = range.split_once('-')?;
    let start = start.parse().ok()?;
    let end = last.parse::<u64>().ok()?.checked_add(1)?;
    let total = total.parse().ok()?;
    (start < end && end <= total).then_some((start, end, total))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn original_download_requires_contiguous_ranges_of_the_same_size() {
        let partial = |range: &str| {
            reqwest::Response::from(
                axum::http::Response::builder()
                    .status(StatusCode::PARTIAL_CONTENT)
                    .header("content-range", range)
                    .body("")
                    .unwrap(),
            )
        };
        let first = original_download_bounds(&partial("bytes 0-3/10"), 0, None).unwrap();
        assert_eq!(first.end, Some(4));
        assert_eq!(first.total, Some(10));

        let last = original_download_bounds(&partial("bytes 4-9/10"), 4, first.total).unwrap();
        assert_eq!(last.end, last.total);

        let whole = original_download_bounds(&partial("bytes 0-9/10"), 0, None).unwrap();
        assert_eq!(whole.end, Some(10));
        assert_eq!(whole.end, whole.total);

        for invalid in [
            "bytes 5-9/10",
            "bytes 3-9/10",
            "bytes 4-8/9",
            "bytes 4-10/10",
            "bytes 4-9/*",
        ] {
            assert!(
                original_download_bounds(&partial(invalid), 4, first.total).is_none(),
                "{invalid}"
            );
        }
    }

    #[test]
    fn original_download_accepts_a_full_response_to_the_first_request() {
        let response = reqwest::Response::from(
            axum::http::Response::builder()
                .status(StatusCode::OK)
                .body("audio")
                .unwrap(),
        );
        let bounds = original_download_bounds(&response, 0, None).unwrap();
        assert_eq!(bounds.end, Some(5));
        assert_eq!(bounds.total, Some(5));
        assert!(original_download_bounds(&response, 4, Some(10)).is_none());
    }
}

async fn commit_original(
    s: &Shared,
    track: &Value,
    temp: &Path,
    bytes: u64,
    user: Option<i64>,
) -> Result<()> {
    let vid = text(track, "video_id");
    let _guard = s.audio_cache_gate.lock().await;
    if cached_original(s, vid).await?.is_some() {
        return Ok(());
    }
    let path = s
        .config
        .data_dir
        .join("audio_cache")
        .join(format!("{vid}.media"));
    tokio::fs::rename(temp, &path).await?;
    let result = db::exec(&s.db,
        "INSERT INTO audio_cache_entries(video_id,file_path,file_size_bytes,mime_type,title,artist,thumbnail_url,duration_sec,cached_by_user_id)
         VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(video_id) DO UPDATE SET file_path=excluded.file_path,
         file_size_bytes=excluded.file_size_bytes,mime_type=excluded.mime_type",
        vec![json!(vid),json!(path.to_string_lossy()),json!(bytes),track["mime_type"].clone(),track["title"].clone(),
             track["artist"].clone(),track["thumbnail_url"].clone(),track["duration_sec"].clone(),json!(user)]).await;
    if result.is_err() {
        let _ = tokio::fs::remove_file(path).await;
    }
    result?;
    Ok(())
}
fn youtube_request(
    s: &Shared,
    t: &Value,
    h: &HeaderMap,
    method: &Method,
) -> reqwest::RequestBuilder {
    let mut req = s.youtube_http.request(
        if *method == Method::HEAD {
            reqwest::Method::HEAD
        } else {
            reqwest::Method::GET
        },
        text(t, "upstream_url"),
    );
    if let Some(headers) = t["upstream_headers"].as_object() {
        for (k, v) in headers {
            if let Some(v) = v.as_str()
                && !matches!(
                    k.to_ascii_lowercase().as_str(),
                    "host" | "content-length" | "range"
                )
            {
                req = req.header(k, v);
            }
        }
    }
    if let Some(range) = h.get("range") {
        req = req.header("Range", range);
    }
    req
}
async fn proxy(
    s: &Shared,
    up: reqwest::Response,
    track: Option<Value>,
    cache: bool,
) -> Result<Response> {
    let status = up.status();
    if !status.is_success() && status.as_u16() != 416 {
        return Err(ApiError::upstream("Media provider rejected playback"));
    }
    let mut response = Response::builder()
        .status(status.as_u16())
        .header("Cache-Control", "private, no-store");
    for name in [
        "content-type",
        "content-length",
        "content-range",
        "accept-ranges",
        "etag",
        "last-modified",
    ] {
        if let Some(v) = up.headers().get(name) {
            response = response.header(name, v);
        }
    }
    let full_range =
        content_range(up.headers()).is_some_and(|(start, end, total)| start == 0 && end == total);
    if !cache || !(status.as_u16() == 200 || status.as_u16() == 206 && full_range) {
        return Ok(response.body(Body::from_stream(up.bytes_stream())).unwrap());
    }
    let t = track.unwrap();
    let s = s.clone();
    let (send, recv) =
        tokio::sync::mpsc::channel::<std::result::Result<axum::body::Bytes, std::io::Error>>(4);
    tokio::spawn(async move {
        let dir = s.config.data_dir.join("audio_cache");
        let _ = tokio::fs::create_dir_all(&dir).await;
        let tmp = dir.join(format!("{}.part", uuid::Uuid::new_v4()));
        let mut file = tokio::fs::File::create(&tmp).await.ok();
        let mut bytes = 0u64;
        let mut complete = true;
        let mut stream = up.bytes_stream();
        while let Some(chunk) = stream.next().await {
            match chunk {
                Ok(chunk) => {
                    bytes += chunk.len() as u64;
                    if bytes <= MAX_CACHE_BYTES {
                        if let Some(f) = file.as_mut()
                            && f.write_all(&chunk).await.is_err()
                        {
                            file = None;
                        }
                    } else {
                        file = None;
                    }
                    if send.send(Ok(chunk)).await.is_err() {
                        complete = false;
                        break;
                    }
                }
                Err(_) => {
                    complete = false;
                    let _ = send
                        .send(Err(std::io::Error::other("Media stream interrupted")))
                        .await;
                    break;
                }
            }
        }
        if let Some(mut f) = file
            && f.flush().await.is_ok()
            && complete
            && bytes > 0
        {
            drop(f);
            // End playback before waiting behind a trim edit or cache cleanup.
            drop(send);
            if commit_original(&s, &t, &tmp, bytes, None).await.is_ok() {
                normalization::cache_completed(&s, text(&t, "video_id")).await;
            }
        }
        let _ = tokio::fs::remove_file(tmp).await;
    });
    let body = futures_util::stream::unfold(recv, |mut rx| async move {
        rx.recv().await.map(|item| (item, rx))
    });
    Ok(response.body(Body::from_stream(body)).unwrap())
}
