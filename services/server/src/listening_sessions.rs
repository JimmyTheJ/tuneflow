use crate::{
    Shared, auth,
    db::{self, id},
    error::{ApiError, Result},
    media::youtube_id,
};
use axum::http::{Method, StatusCode};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sqlx::SqliteConnection;
use uuid::Uuid;

const MAX_TRACKS: usize = 2000;
const LEASE_SECONDS: i64 = 90;
const ACTIVE_SESSION: &str =
    "SELECT s.id,s.host_id,u.display_name AS host_name,s.playback,s.updated_at_ms
    FROM family_listening_sessions s JOIN users u ON u.id=s.host_id
    WHERE s.household_id=? AND s.expires_at>unixepoch() AND u.household_id=s.household_id
    AND u.is_active=1 AND u.deleted_at IS NULL";

#[derive(Deserialize, Serialize)]
struct Track {
    video_id: String,
    title: String,
    artist: Option<String>,
    duration_sec: Option<f64>,
}

impl Track {
    fn validate(&self) -> Result<()> {
        let jellyfin = self
            .video_id
            .strip_prefix("jf_")
            .is_some_and(|id| id.len() == 32 && id.bytes().all(|b| b.is_ascii_hexdigit()));
        if !(jellyfin || youtube_id(&self.video_id))
            || self.title.len() > 1024
            || self
                .artist
                .as_ref()
                .is_some_and(|artist| artist.len() > 1024)
            || self.duration_sec.is_some_and(|duration| duration < 0.0)
        {
            return Err(ApiError::bad("Invalid session track"));
        }
        Ok(())
    }
}

fn validate_queue(queue: &[Track]) -> Result<()> {
    if queue.len() > MAX_TRACKS {
        return Err(ApiError::bad(
            "A session queue can contain up to 2,000 tracks",
        ));
    }
    queue.iter().try_for_each(Track::validate)
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
struct Playback {
    current: Option<Track>,
    upcoming: Vec<Track>,
    playing: bool,
    loading: bool,
    position_sec: f64,
    duration_sec: f64,
    error: Option<String>,
}

impl Playback {
    fn validate(&self) -> Result<()> {
        if let Some(track) = &self.current {
            track.validate()?;
        }
        if self.position_sec < 0.0
            || self.duration_sec < 0.0
            || self.error.as_ref().is_some_and(|error| error.len() > 1024)
        {
            return Err(ApiError::bad("Invalid session playback"));
        }
        validate_queue(&self.upcoming)
    }
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "action", rename_all = "snake_case")]
enum Command {
    Play { track: Track, queue: Vec<Track> },
    Add { track: Track, next: bool },
    PlayAt { index: usize, video_id: String },
    Seek { seconds: f64 },
    Toggle,
    Next,
    Previous,
    Shuffle,
    Repeat,
}

impl Command {
    fn validate(&self) -> Result<()> {
        match self {
            Self::Play { track, queue } => {
                track.validate()?;
                validate_queue(queue)
            }
            Self::Add { track, .. } => track.validate(),
            Self::PlayAt { index, video_id } if *index >= MAX_TRACKS || video_id.len() > 67 => {
                Err(ApiError::bad("Invalid session queue position"))
            }
            Self::Seek { seconds } if *seconds < 0.0 || *seconds > 604800.0 => {
                Err(ApiError::bad("Invalid session seek position"))
            }
            _ => Ok(()),
        }
    }
}

#[derive(Deserialize)]
struct Heartbeat {
    playback: Playback,
    after: i64,
}

fn decode<T: serde::de::DeserializeOwned>(body: Value) -> Result<T> {
    serde_json::from_value(body).map_err(|_| ApiError::bad("Invalid listening session request"))
}

pub async fn handle(
    s: &Shared,
    user: &Value,
    path: &str,
    method: &Method,
    body: Value,
) -> Result<Value> {
    let household = user["household_id"]
        .as_i64()
        .ok_or_else(|| ApiError::forbidden("Join a household to use listening sessions"))?;
    let uid = id(user);
    let segments: Vec<_> = path.split('/').skip(1).collect();
    match (method, segments.as_slice()) {
        (&Method::GET, []) => {
            let sessions = db::all(
                &s.db,
                &format!("{ACTIVE_SESSION} ORDER BY s.rowid DESC"),
                vec![json!(household)],
            )
            .await?;
            return Ok(json!(
                sessions
                    .into_iter()
                    .map(|session| json!({
                        "id": session["id"],
                        "host_id": session["host_id"],
                        "host_name": session["host_name"],
                    }))
                    .collect::<Vec<_>>()
            ));
        }
        (&Method::POST, []) => {
            auth::enforce(s, user, None, false).await?;
            let playback: Playback = decode(body)?;
            playback.validate()?;
            let mut tx = s.db.begin_with("BEGIN IMMEDIATE").await?;
            sqlx::query("DELETE FROM family_listening_sessions WHERE expires_at<=unixepoch()
                OR NOT EXISTS (SELECT 1 FROM users u WHERE u.id=host_id AND u.household_id=family_listening_sessions.household_id AND u.is_active=1 AND u.deleted_at IS NULL)")
                .execute(&mut *tx).await?;
            let session = Uuid::new_v4().to_string();
            let updated = chrono::Utc::now().timestamp_millis();
            let inserted = sqlx::query(
                "INSERT INTO family_listening_sessions (id,household_id,host_id,playback,updated_at_ms,expires_at)
                VALUES (?,?,?,?,?,unixepoch()+?) ON CONFLICT(host_id) DO NOTHING",
            )
            .bind(&session)
            .bind(household)
            .bind(uid)
            .bind(json!(playback).to_string())
            .bind(updated)
            .bind(LEASE_SECONDS)
            .execute(&mut *tx)
            .await?
            .rows_affected();
            if inserted == 0 {
                return Err(ApiError(
                    StatusCode::CONFLICT,
                    "You already host a session".into(),
                ));
            }
            tx.commit().await?;
            return Ok(json!({"id": session}));
        }
        _ => {}
    }

    let Some(session) = segments.first().filter(|id| Uuid::parse_str(id).is_ok()) else {
        return Err(ApiError::missing());
    };
    let command = if method == Method::POST && segments.get(1) == Some(&"commands") {
        let command: Command = decode(body.clone())?;
        command.validate()?;
        let policy = auth::enforce(s, user, None, false).await?;
        if let Some(policy) = policy {
            let tracks = match &command {
                Command::Play { track, queue } => Some((track, queue.as_slice())),
                Command::Add { track, .. } => Some((track, &[][..])),
                _ => None,
            };
            if let Some((track, queue)) = tracks {
                for track in std::iter::once(track).chain(queue) {
                    if let Some(reason) = auth::blocked(&policy, &json!(track)) {
                        return Err(ApiError::forbidden(reason));
                    }
                }
            }
        }
        Some(command)
    } else {
        None
    };
    if method == Method::POST && segments.get(1) == Some(&"join") {
        auth::enforce(s, user, None, false).await?;
    }
    let mut tx = s.db.begin_with("BEGIN IMMEDIATE").await?;
    let row = sqlx::query_as::<_, (i64, String, String, i64)>(&format!(
        "SELECT host_id,host_name,playback,updated_at_ms FROM ({ACTIVE_SESSION} AND s.id=?)"
    ))
    .bind(household)
    .bind(session)
    .fetch_optional(&mut *tx)
    .await?
    .ok_or_else(ApiError::missing)?;
    let (host, host_name, mut playback, mut updated) = row;
    let mut commands = vec![];
    match (method, segments.as_slice()) {
        (&Method::POST, [_, "join"]) => {
            if host == uid {
                return Err(ApiError(
                    StatusCode::CONFLICT,
                    "You host this session on another player".into(),
                ));
            }
            renew_member(&mut tx, session, uid, true).await?;
        }
        (&Method::DELETE, [_]) => {
            if host == uid {
                sqlx::query("DELETE FROM family_listening_sessions WHERE id=?")
                    .bind(session)
                    .execute(&mut *tx)
                    .await?;
            } else {
                sqlx::query(
                    "DELETE FROM family_listening_session_members WHERE session_id=? AND user_id=?",
                )
                .bind(session)
                .bind(uid)
                .execute(&mut *tx)
                .await?;
                sqlx::query(
                    "DELETE FROM family_listening_session_commands WHERE session_id=? AND user_id=?",
                )
                .bind(session)
                .bind(uid)
                .execute(&mut *tx)
                .await?;
            }
            tx.commit().await?;
            return Ok(json!({}));
        }
        (&Method::GET, [_]) if host != uid => renew_member(&mut tx, session, uid, false).await?,
        (&Method::POST, [_, "heartbeat"]) if host == uid => {
            let heartbeat: Heartbeat = decode(body)?;
            heartbeat.playback.validate()?;
            playback = json!(heartbeat.playback).to_string();
            updated = chrono::Utc::now().timestamp_millis();
            sqlx::query(
                "UPDATE family_listening_sessions SET playback=?, updated_at_ms=?, expires_at=unixepoch()+? WHERE id=?",
            )
            .bind(&playback)
            .bind(updated)
            .bind(LEASE_SECONDS)
            .bind(session)
            .execute(&mut *tx)
            .await?;
            sqlx::query("DELETE FROM family_listening_session_commands WHERE session_id=? AND (id<=? OR expires_at<=unixepoch())")
                .bind(session).bind(heartbeat.after).execute(&mut *tx).await?;
            let pending: Vec<(i64, String)> = sqlx::query_as(
                "SELECT c.id,c.payload FROM family_listening_session_commands c
                 JOIN family_listening_session_members m ON m.session_id=c.session_id AND m.user_id=c.user_id
                 JOIN users u ON u.id=c.user_id
                 WHERE c.session_id=? AND m.expires_at>unixepoch() AND u.household_id=? AND u.is_active=1
                 AND u.deleted_at IS NULL ORDER BY c.id LIMIT 16",
            ).bind(session).bind(household).fetch_all(&mut *tx).await?;
            commands = pending.into_iter().map(|(id, payload)| json!({
                "id": id, "command": serde_json::from_str::<Value>(&payload).unwrap_or_default()
            })).collect();
        }
        (&Method::POST, [_, "commands"]) if host != uid => {
            renew_member(&mut tx, session, uid, false).await?;
            let inserted = sqlx::query("INSERT INTO family_listening_session_commands (session_id,user_id,payload,expires_at)
                SELECT ?,?,?,unixepoch()+30 WHERE (SELECT count(*) FROM family_listening_session_commands WHERE session_id=? AND expires_at>unixepoch())<32")
                .bind(session).bind(uid).bind(json!(command).to_string()).bind(session)
                .execute(&mut *tx).await?.rows_affected();
            if inserted == 0 {
                return Err(ApiError(
                    StatusCode::TOO_MANY_REQUESTS,
                    "The host has several pending controls. Try again shortly.".into(),
                ));
            }
            tx.commit().await?;
            return Ok(json!({}));
        }
        (&Method::POST, [_, "heartbeat" | "commands"]) => {
            return Err(ApiError::forbidden(
                "This control is unavailable for your session role",
            ));
        }
        _ => return Err(ApiError::missing()),
    }

    let members: Vec<String> = sqlx::query_scalar("SELECT u.display_name FROM family_listening_session_members m
        JOIN users u ON u.id=m.user_id WHERE m.session_id=? AND m.expires_at>unixepoch()
        AND u.household_id=? AND u.is_active=1 AND u.deleted_at IS NULL ORDER BY u.display_name,u.id")
        .bind(session).bind(household).fetch_all(&mut *tx).await?;
    tx.commit().await?;
    Ok(json!({
        "id": session, "host_id": host, "host_name": host_name, "members": members,
        "playback": serde_json::from_str::<Value>(&playback).unwrap_or_default(), "commands": commands,
        "updated_at_ms": updated, "server_time_ms": chrono::Utc::now().timestamp_millis()
    }))
}

async fn renew_member(
    db: &mut SqliteConnection,
    session: &str,
    uid: i64,
    join: bool,
) -> Result<()> {
    let sql = if join {
        "INSERT INTO family_listening_session_members (expires_at,session_id,user_id) VALUES(unixepoch()+?,?,?)
         ON CONFLICT(session_id,user_id) DO UPDATE SET expires_at=excluded.expires_at"
    } else {
        "UPDATE family_listening_session_members SET expires_at=unixepoch()+? WHERE session_id=? AND user_id=? AND expires_at>unixepoch()"
    };
    if sqlx::query(sql)
        .bind(LEASE_SECONDS)
        .bind(session)
        .bind(uid)
        .execute(db)
        .await?
        .rows_affected()
        == 0
    {
        return Err(ApiError::forbidden("Join this listening session first"));
    }
    Ok(())
}
