# Tuneflow

A self-hosted household music player. Jellyfin manages your music collection;
Tuneflow indexes it and plays the audio in its own web and native Android players.
YouTube is a separate, supplemental discovery source.

## Applications

| Component | Implementation | Location |
| --- | --- | --- |
| Server | Rust, Axum, Tokio, SQLx, SQLite/FTS5 | `services/server` |
| Android | Native Kotlin, Android Views, Media3/ExoPlayer | `apps/android` |
| Web | Existing TypeScript/React interface, retained for now | `apps/web` |

The Python API and Expo app remain in `services/api` and `apps/mobile` as migration
references. Docker Compose now builds the Rust server. Neither legacy application
is part of the new server or native Android runtime. YouTube extraction uses the
external `yt-dlp` executable; its Python implementation is not reimplemented in Rust.

## Run with Docker

1. Copy `.env.example` to `.env` and set `JWT_SECRET` to a private value of at least
   32 bytes. Retain your existing secret when migrating an existing installation.
2. Set `JELLYFIN_URL` to your trusted Jellyfin server's base URL, including any
   subpath. This is both the allowed linking address and the default shown in
   Settings, not a shared Jellyfin administrator credential. Add other trusted
   addresses to `JELLYFIN_ALLOWED_URLS` if needed.
3. Run:

```bash
./compose.sh up -d --build tuneflow-api tuneflow-web
```

The API uses port **8010**, and the web app uses **3010** by default. The runtime
image includes yt-dlp, its challenge components, Deno, and FFmpeg. It does not
require Piped or rotate through public Piped instances.

Both host ports bind to `127.0.0.1` by default so plain HTTP is reachable only
from the server itself. If your TLS proxy runs on another host, set
`WEB_HOST_BIND` to the server's private network address and restrict that port
with a firewall. The API normally stays on loopback or the shared Docker network.

Use a TLS reverse proxy for remote access. For one public hostname, leave
`VITE_API_URL` and `CORS_ORIGINS` empty. Set `CORS_ORIGINS` to the web origin
only when the browser reaches the API at a separate origin. The web container
proxies `/api` to `tuneflow-api:8000`. Existing `compose.sh`/`compose.ps1` shared
network support and persistent-data volume settings remain available.
Release Android builds require HTTPS for the Tuneflow server. Debug builds allow
HTTP for local development.

### First use

1. Set up the initial administrator in the app or browser. Its household is `system`.
2. Create a household and its administrator from Settings. Sign in to that household
   to manage family members; the system account is for server administration.
3. In Settings, link each Tuneflow user to their own Jellyfin account and sync.
4. Browse or search the indexed library. Select **YouTube** explicitly when you
   want to discover tracks outside your collection.

**Your Library** has Artists, Albums, Songs, and Playlists tabs. Each has Large
tiles, List, and Details views; the choice is saved separately for each tab.
Open an artist to browse their albums and songs, or open an album for its tracklist.
Play all on an artist or album replaces the queue with that selection; selecting
a song plays only that song. Album playback uses disc and track order. If you
synced before this browsing update, run **Sync library** again to fill in album
artist and track numbers from Jellyfin.
The web and Android Artists, Albums and Songs browsers start with collapsed
initial groups, ordered **A–Z, then 0–9, then #** for other starting characters.
Artists group by name; albums and songs group by title. The web letter bar and
Android **Jump to letter** open a group directly. Search narrows the groups,
with counts shown before entries or artwork load. Web groups load 60 entries
at a time using **Load more**; Android loads 40 and pages as you scroll.
Tiles, List and Details remain available, and changing views reuses loaded pages.
Rebuild the Rust API and web app together for song counts and filtered pages.
Album playback continues to use disc and track order.
The Android artist and album screens page their results; playback loads the
complete queue only when requested. If Android says the server is too old for
artist search, rebuild and restart `tuneflow-api` from the current checkout.
Tracks with an album name but no Jellyfin album ID are grouped by name and
album artist. Android resolves individually selected YouTube recordings before starting playback.
Play All installs the entire selection immediately and buffers its first track in
place, keeping the remaining queue available if that recording fails.

Playlist pages on Android and web provide direct Play All and Shuffle controls.
Shuffle plays every available recording once in a random order without changing
saved playlist order. Move between personal and family playlists, delete, and
other secondary actions are in **Playlist options** (⋯). The web library supports
Spotify import and family playlists; owners and family administrators can manage
shared playlists. Other family members can save a personal copy. On Android,
choose **Reorder tracks** from Playlist options, hold and drag a track's handle,
then tap **Save**. In Now Playing on Android and web, use **Add to playlist** to
save the current track to a playlist you manage.

Open **Listening sessions** from Home or Settings on Android, or the web navigation.
Start a session on the player or speaker you want to use, then family members signed
in to the same household can join it. Joined members can select songs, start a
playlist, add tracks to the queue, and control playback. Choose **Listen here** to
hear the session on an additional device, with playback following the host's position.
Each listening device uses its own media access, including its own Jellyfin account.
Network and buffering delays can affect synchronization between devices. The host
can end the session and other participants can leave independently. Update the Rust
API and web app together before using this feature with Android.

Partially matched Spotify imports keep their unmatched songs in the track list.
On Android, open the song's options and choose **Choose playable match**. To fix
a playing playlist entry, open the **Now playing track options** menu, choose
**Flag incorrect recording**, then **Find alternatives**. TuneFlow searches Jellyfin
and YouTube, shows the strongest matches first, and skips recordings previously
flagged for that entry. You can edit the search and choose which recording to save.
This also works for manually created playlists. When available, the original Spotify
title, artist, and duration guide the search. A replacement keeps its playlist
position and Spotify identity. On the web, use the link icon next to a song to
choose a playable match.

If Android playback fails with HTTP 502, 404, or 410 and another track is queued,
playback moves to the next track. The failed recording is flagged on playlists
you can edit.

Android's compact progress bar is read-only by default. Open Now Playing to seek,
or enable **Allow seeking in compact player** under **Settings → Library & playback**.
Jellyfin linking and sync controls are in the same submenu. The seeking preference
is saved on the device.

Android's expanded Now Playing panel scrolls into two upcoming queues. Explicit
requests (**Play next** or **Add to your queue**) play before the remaining
playlist, album, artist or search **Play all** selection. Completed tracks leave
the queue; hold and drag to reorder within either section, or tap × to remove.
Repeat playlist cycles the background selection; manual requests are consumed
once. Repeat track loops the current song. Shuffle playlist rearranges only
upcoming background tracks. Starting another context retains upcoming manual requests and starts the newly selected song. Tapping a queued song starts it without leaving another pending copy.

YouTube searches submit from the search icon or keyboard. Recent searches and
fuzzy history suggestions appear as you type; library searches still run after
300 ms. YouTube results persist across navigation by default; Settings can clear
them when leaving YouTube. The × next to Search clears the current search and
results; **Clear history** removes saved queries. State is local to each account
and server. A track's ⋮ → **Info** shows its full title, upload metadata when
available, and a YouTube link with open/copy actions. Home shows recent listening
and playlists rather than repeating the navigation menu.

Android Playlists can create personal or family playlists and move a playlist between
those scopes. Owners can remove any track, including unmatched imports. Family
administrators can manage any family playlist in their household; moving one to
personal playlists makes it personal to that administrator. Track Info shows who
added each playlist entry and when. Historical entries without attribution show
Unknown rather than inferring a contributor. Rebuild the Rust API with this update
for playlist permissions and contributor tracking.

Selecting library audio replaces the current song directly. YouTube selections are
prepared silently into the shared playback cache before switching, preserving the
current song's playing or paused state until the new audio is ready. A failed
preparation leaves the current song in place; a newer selection cancels it.

Android retains five-second Media3 preloading and prepares the next two YouTube
stream URLs, including after queue edits. Playback starts from the streamed
response; it does not wait for a whole-track download.

### Volume normalization

System administrators can enable **Volume normalization** in Settings on web or
Android and set the server-wide target (default **−18 LUFS**). It starts disabled.
TuneFlow attenuates loud tracks with a fixed playback gain to preserve each
recording's dynamics. Streaming, downloads, and both audio caches keep their
original bytes.

For Jellyfin, run its **Audio Normalization** task for libraries with loudness
scanning enabled, then run **Sync library** in TuneFlow to import the available
measurements or ReplayGain. TuneFlow measures complete YouTube audio files that
enter the server cache or are requested from it. The first listen can start before
analysis finishes. Results are reused across playlists and users of that cache.
Tracks with no measurement play at their original level. YouTube video uses a
separate audio rendition and plays at its original level. Web normalization
depends on the browser's support for software volume control.

Jellyfin passwords are used only for authentication. The resulting access token
is encrypted at rest using a key derived from `JWT_SECRET` and never sent to clients.
Library indexing is scoped to the linked Jellyfin user. Playback remains in Tuneflow,
with Jellyfin serving the bytes upstream. The original library files stay in Jellyfin.

## Existing installations

Stop the old API before starting the Rust service against the same database.
Keep the same data volume and `JWT_SECRET`. Current accounts, bcrypt passwords,
households, roles, playlists, likes, listening history, and equalizer profiles are
read directly from the existing schema.

The ignored `.env` file is not updated by Git. Before starting Compose, merge
the tracked `.env.example` into your server's `.env`: preserve the real
`JWT_SECRET`, set `JELLYFIN_URL` (and any other allowed Jellyfin addresses),
clear the old localhost `VITE_API_URL`, and remove obsolete `PIPED_*`,
`POSTGRES_*`, bootstrap, and Python-only settings. Leave `CORS_ORIGINS` empty
when the browser uses the web container's `/api` proxy. The Rust server ignores
a wildcard CORS value; use explicit origins if the browser reaches the API
separately. Rebuild the web image after changing `VITE_API_URL`.

Some old column defaults existed only in Python. The Rust server migrates those
tables transactionally and retains a complete `tuneflow-before-rust-*.db` backup
in the data directory. Unknown columns cause startup to fail instead of silently
removing data. Keep the backup until you have verified your installation.
Do not run the Python and Rust APIs concurrently against the same database.

A linked Jellyfin library requires a new sync. Existing YouTube IDs and playlists
remain usable. Spotify playlist links import a snapshot from Spotify's public embed, without a
Spotify login or API credentials. On Android, use Library → Playlists and likes →
Import Spotify playlist, or Spotify → Share → Tuneflow. Standard, localized, and
Spotify short links are supported. Choose personal/family visibility and whether
to match missing songs on YouTube. Import history retains progress and results
when you leave the screen.

Matching prefers a unique Jellyfin recording with matching title, artist and duration.
Optional YouTube matching requires matching title, artist and duration and rejects
unrequested covers, live versions and remixes. Uncertain songs stay visible as
unmatched entries. A track's options → Choose playable match lets you search your
library or YouTube and select a recording, while preserving the original Spotify
metadata and contributor. Imported order and repeated entries are retained.

**Public Spotify imports are best effort:** Spotify may expose only part of a
playlist, especially long playlists. Both the import report and playlist page show
the imported count and ask you to compare it with Spotify. Private/unavailable or
changed public pages produce a clear error. Nothing silently reports an unreadable
playlist as an empty successful import. This imports track metadata and locates
recordings in Jellyfin/YouTube; it does not download Spotify audio. Re-importing
creates a separate snapshot; imports do not synchronize later Spotify edits.

## Local Rust development

Install a Rust toolchain supporting edition 2024, yt-dlp with its default extras,
and Deno. FFmpeg is useful for media tooling. Then, from the repository root:

```bash
# .env is loaded from the working directory.
cargo run --manifest-path services/server/Cargo.toml
```

Important environment settings:

| Variable | Default / purpose |
| --- | --- |
| `JWT_SECRET` | Required, at least 32 bytes; also protects linked Jellyfin tokens |
| `TUNEFLOW_DATA_DIR` | `data`; database, media cache, migration backups |
| `BIND_ADDRESS` | `0.0.0.0:8000` |
| `JELLYFIN_URL` | Trusted Jellyfin address and per-user linking default |
| `JELLYFIN_ALLOWED_URLS` | Additional trusted Jellyfin addresses, comma separated |
| `YTDLP_BIN` | `yt-dlp` |
| `CORS_ORIGINS` | Empty (same-origin); set explicit browser origins if needed |
| `RUST_LOG` | Request and provider diagnostics without credential-bearing URLs |

The native server uses port 8000 unless overridden; set `BIND_ADDRESS=0.0.0.0:8010`
when using the web app's local development proxy.

```bash
npm --prefix apps/web install
npm --prefix apps/web run dev
```

## Scrobbling

Link Last.fm or Libre.fm in web Settings for each listener's own profile. Both
players send Now Playing when audio starts and report cumulative listening time;
pauses, buffering and seeks do not count as listening. Tracks longer than 30
seconds qualify after half their duration or four minutes, whichever comes first.
Unknown durations wait four minutes. Artist and title are required.

Eligible plays enter a persistent, per-provider queue. Progress updates share a
play-session ID, preventing duplicate history rows and duplicate queued submissions.
The API checks provider acceptance, logs failures, and retries failed submissions
with backoff (up to ten attempts). After rebuilding and restarting the API and web
app, Settings shows the last accepted play, pending count and latest delivery
error; reopen Settings to refresh it. No credentials or reauthorization should be
needed for an existing valid link. Old web history rows containing zero listening
time cannot be safely reconstructed into scrobbles.

## Native Android

Open `apps/android` in Android Studio, or use JDK 21 and an Android SDK containing
platform 37 and build-tools 36.0.0:

```bash
cd apps/android
./gradlew assembleDebug testDebugUnitTest lintDebug
```

The application ID is `com.tuneflow.app`. Updating an existing installation requires
an APK signed by the same key. Tuneflow registers each signed-in profile as an
Android account and encrypts its tokens with Android Keystore. The profile icon
opens the account picker, where you can add accounts or switch between saved
profiles. Parents can set the household PIN under **Settings → Parent PIN**.
Android Autofill can save and fill sign-in credentials through your password
manager.

Automatic renewal requires a server with the device-session endpoints. Existing
native sign-ins are imported while their token is valid. Sign in again to enable
renewal once the server is updated. Renewable sessions expire after 90 days
without renewal. Expo sign-ins require signing in to the native app. Debug APKs
launch without Metro, Node, or an embedded browser.

`scripts/build-android.sh` builds, checks, and copies a descriptively named APK to
`/mnt/d/Users/jamus/Nextcloud/APKs`, verifying its SHA-256 checksum. The original
Gradle build output and a descriptive local copy are retained.

For a signed, optimized release, run:

```bash
cd apps/android
./gradlew assembleRelease lintRelease
```

Increment both `versionName` and `versionCode` in `apps/android/app/build.gradle.kts`
before distributing a build with code changes. Name the signed APK using its version
name, for example `tuneflow-native-0.4.12-release.apk`.

Release signing reads `~/.android/keystores/tuneflow-release.properties` by default.
Use `-PtuneflowSigningProperties=/absolute/path/to/signing.properties` to override
it. The properties file contains `storeFile` (an absolute PKCS12 keystore path),
`storePassword`, `keyAlias`, and `keyPassword`. Keep this file and the keystore
outside the repository with owner-only access. Without a properties file, Gradle
produces an unsigned release APK.

This machine's Tuneflow key is `~/.android/keystores/tuneflow-release.p12`, alias
`tuneflow`; its password is saved in `tuneflow-release.password` in the same folder.
Back up the keystore and password securely: future direct-distribution releases
must preserve signing identity to update existing installations. A release signed
with this key cannot update the debug-signed app directly; uninstalling the debug
app removes its local app data. Do not uninstall it until you are ready to switch.
The signed build is `app/build/outputs/apk/release/app-release.apk`; copy only APKs
to the delivery folder and verify their SHA-256 checksums.

Signing keys also have [encrypted weekly backups to Nextcloud](docs/android-signing-backups.md),
with 12 archives retained. Save the separate backup recovery password in your
password manager or an offline copy; it is intentionally excluded from Nextcloud.

The player uses a MediaSessionService, audio focus, headphone-disconnect handling,
lock-screen/notification controls, a 512 MiB disk cache per Tuneflow account, and
next-item preloading. Playback begins after buffering instead of downloading a
whole song. The disk cache is opportunistic; it is not a user-managed offline
library or a guarantee that every queued track is available without the server.

## Playback and discovery design

- Local FTS5 search does not contact YouTube or MusicBrainz.
- Library scans run in the background and replace the index only after a complete
  successful scan. Failed scans retain the previous library. Connections are
  refreshed by the hourly maintenance worker, or by explicit sync.
- Jellyfin streams retain byte ranges, response status, lengths, and media types.
  Playback verifies current access to the linked Jellyfin item.
- YouTube uses one audio extraction, shared by concurrent requests and reused for
  three minutes. Search results are cached for two minutes. Repeated extraction
  failures cool down for ten seconds. At most three extractors run concurrently.
- Ordinary YouTube search has a ten-second deadline; audio resolution has a
  twenty-five-second deadline, including waiting for an extractor slot. Cancellation
  kills the extractor subprocess. Audio playback does not wait for video lookup.
- Compose runs a private PO token provider alongside the API. The Rust server
  gives its URL to yt-dlp, which uses the matching plugin in the API image.
  Media requests follow up to five CDN redirects, preserving seeking ranges.
  Expired CDN links are resolved once more before playback fails. Provider
  HTTP failures include the upstream status in the app and server log.
- The server forwards audio immediately and writes completed cache files atomically.
  Interrupted or oversized downloads do not become playable server cache entries.
- Catalog metadata and AI recommendations stay outside the playback path. Official
  uploads are preferred using inexpensive result metadata, without per-result probes.
- Recordings are not silently replaced with covers or alternate uploads after failure.
  YouTube extraction remains dependent on upstream availability and restrictions.

The web interface supports grouped library browsing, Jellyfin linking, explicit
Library/YouTube source selection, artwork, scrobbling and request cancellation.
A broader web redesign is deferred.

## Validation

```bash
cargo fmt --manifest-path services/server/Cargo.toml --check
cargo clippy --manifest-path services/server/Cargo.toml --all-targets -- -D warnings
cargo test --manifest-path services/server/Cargo.toml
npm --prefix apps/web run build
```

Rust integration tests cover database migration, account/household isolation,
scoped media tokens, idempotent listening progress, Jellyfin indexing and permissions,
range forwarding, progressive first-byte delivery, and shared YouTube extraction.
Provider tests use local mock servers and do not need a real Jellyfin account.

For the Android playback, queue and discovery UI tests, start the synthetic fixture in one terminal:

```bash
cargo run --manifest-path services/server/Cargo.toml --example playback_fixture
```

With a local emulator connected:

```bash
adb reverse tcp:18010 tcp:18010
cd apps/android
./gradlew connectedDebugAndroidTest
```

The fixture uses loopback ports 18010 and 18011 and a synthetic extractor; no real
YouTube or Jellyfin account is used. Tests check search persistence, fuzzy history,
full track information, long-press queue dragging, foreground priority and consumption,
startup, seeking, queue advancement, and
background playback. It uses temporary data under the system temp directory and
never accesses a real Jellyfin library. See [the architecture notes](docs/architecture.md)
for the API and operational details.
