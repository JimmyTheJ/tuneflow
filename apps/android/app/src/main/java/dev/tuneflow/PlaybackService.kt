package dev.tuneflow

import android.os.Bundle
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionError
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import com.google.common.util.concurrent.ListenableFuture
import android.content.Intent
import android.app.PendingIntent
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import android.os.Handler
import android.os.Looper
import kotlin.math.pow

@UnstableApi
internal fun PlaybackException.httpResponseError() = generateSequence<Throwable>(this) { it.cause }
    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()

@UnstableApi
class PlaybackService : MediaSessionService() {
    companion object {
        const val FAMILY_SESSION = "dev.tuneflow.FAMILY_SESSION"
        const val SELECT = "dev.tuneflow.SELECT"
        const val CANCEL_SELECTION = "dev.tuneflow.CANCEL_SELECTION"
        const val SHUFFLE_UPCOMING = "dev.tuneflow.SHUFFLE_UPCOMING"
        const val REPLACE_PLAYLIST_RECORDING = "dev.tuneflow.REPLACE_PLAYLIST_RECORDING"
        const val RECORDING_SKIPPED = "dev.tuneflow.RECORDING_SKIPPED"
        const val PLAYLIST_RECORDING_FLAGGED = "dev.tuneflow.PLAYLIST_RECORDING_FLAGGED"
    }
    private var familyListening: FamilyListeningSession? = null
    private var stagingPlayer: ExoPlayer? = null
    private var pendingSelection: SettableFuture<SessionResult>? = null
    private var selectionTimeout: Runnable? = null
    private lateinit var sources: DefaultMediaSourceFactory
    private fun cancelSelection(code: @SessionError.Code Int = SessionError.INFO_CANCELLED) {
        selectionTimeout?.let(handler::removeCallbacks); selectionTimeout = null
        stagingPlayer?.release(); stagingPlayer = null
        pendingSelection?.set(SessionResult(code)); pendingSelection = null
    }
    private fun select(args: Bundle): ListenableFuture<SessionResult> {
        cancelSelection()
        val selected = args.getBundle("selected")?.let(MediaItem::fromBundle)
            ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
        val background = args.getBinder("background")?.let(BundleListRetriever::getList)?.map(MediaItem::fromBundle)
        // Play All owns a visible queue even while the first recording buffers or fails.
        if (background != null || selected.mediaId.startsWith("jf_")) {
            PlaybackQueue.start(player, selected, background)
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
        val result = SettableFuture.create<SessionResult>()
        pendingSelection = result
        // A silent player fills the shared disk cache before changing the audible timeline.
        val staging = ExoPlayer.Builder(this).setMediaSourceFactory(sources)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(5000, 10000, 1000, 1000).build()).build()
        stagingPlayer = staging
        staging.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY && stagingPlayer === staging) {
                    cancelSelection(SessionResult.RESULT_SUCCESS)
                    PlaybackQueue.start(player, selected, background)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (stagingPlayer === staging) cancelSelection(SessionError.ERROR_IO)
            }
        })
        selectionTimeout = Runnable { if (stagingPlayer === staging) cancelSelection(SessionError.ERROR_IO) }
            .also { handler.postDelayed(it, 35_000) }
        staging.setMediaItem(selected); staging.prepare()
        return result
    }

    private fun replacePlaylistRecording(args: Bundle): SessionResult {
        val replacement = args.getBundle("replacement")?.let(MediaItem::fromBundle)
            ?: return SessionResult(SessionError.ERROR_BAD_VALUE)
        val playlistId = args.getLong("playlist_id")
        val trackId = args.getLong("playlist_track_id")
        val previousId = args.getString("previous_id")
        for (index in (0 until player.mediaItemCount).reversed()) {
            val existing = player.getMediaItemAt(index)
            if (existing.mediaId != previousId) continue
            val trackJson = existing.mediaMetadata.extras?.getString("track_json") ?: continue
            val track = runCatching { JSONObject(trackJson) }.getOrNull() ?: continue
            if (track.optLong("playlist_id") == playlistId && track.optLong("playlist_track_id") == trackId) {
                player.replaceMediaItem(index, PlaybackQueue.tagged(replacement,
                    PlaybackQueue.lane(existing), PlaybackQueue.context(existing)))
            }
        }
        return SessionResult(SessionResult.RESULT_SUCCESS)
    }

    private fun handlePlaybackFailure(error: PlaybackException) {
        when (error.httpResponseError()?.responseCode) {
            404, 410, 502 -> Unit
            else -> return
        }
        val failedPlayer = player
        val failedItem = failedPlayer.currentMediaItem ?: return
        handler.post {
            if (player !== failedPlayer || player.playerError !== error ||
                player.currentMediaItem?.let(PlaybackQueue::entry) != PlaybackQueue.entry(failedItem)) return@post
            val index = player.currentMediaItemIndex
            if (index < 0 || index + 1 >= player.mediaItemCount) return@post

            // Select the next queue entry explicitly so Repeat track cannot replay the failure.
            player.seekTo(index + 1, 0)
            player.removeMediaItem(index)
            player.prepare()
            val activeSession = session ?: return@post
            notifyApp(activeSession, RECORDING_SKIPPED, Bundle().apply {
                putString("title", failedItem.mediaMetadata.title?.toString())
            })
            flagFailedRecording(activeSession, failedItem)
        }
    }

    private fun flagFailedRecording(activeSession: MediaSession, item: MediaItem) {
        val json = item.mediaMetadata.extras?.getString("track_json") ?: return
        val track = runCatching { Track.from(JSONObject(json)) }.getOrNull() ?: return
        if (!track.canFixMatch) return
        val playbackApi = api
        scope.launch {
            try {
                playbackApi.call("${track.matchPath}/incorrect-match", "POST",
                    JSONObject().put("expected_video_id", item.mediaId))
            } catch (_: IOException) {
                return@launch
            }
            if (session === activeSession) notifyApp(activeSession, PLAYLIST_RECORDING_FLAGGED, Bundle().apply {
                putLong("playlist_id", track.playlistId)
            })
        }
    }

    private fun notifyApp(activeSession: MediaSession, command: String, args: Bundle) {
        activeSession.connectedControllers.filter { it.packageName == packageName }.forEach { controller ->
            activeSession.sendCustomCommand(controller, SessionCommand(command, Bundle.EMPTY), args)
        }
    }

    private var session: MediaSession? = null
    private lateinit var player: ExoPlayer
    private lateinit var cache: SimpleCache
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var credentials: Session
    private var playbackAccount: DeviceAccount? = null
    private lateinit var stopObservingAccount: () -> Unit
    private lateinit var api: Api
    private var listenedMs = 0L
    private var lastTick = 0L
    private var recordedMs = 0L
    private var activeItem: MediaItem? = null
    private var playSession = java.util.UUID.randomUUID().toString()
    private var activeDuration = 0L
    private var lastNowPlayingMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private var preparedNext = emptyList<String>()
    private val prepareUpcomingTask = Runnable { prepareUpcoming() }
    private var normalizationJob: Job? = null
    private var normalizationIds = emptyList<String>()
    private var preparedVolumes = emptyMap<String, Float>()
    private var trackStarted = false

    private fun refreshNormalization(force: Boolean = false) {
        val current = player.currentMediaItem ?: return
        val start = player.currentMediaItemIndex.coerceAtLeast(0)
        val ids = (start until minOf(player.mediaItemCount, start + 3))
            .map { player.getMediaItemAt(it).mediaId }.distinct()
        if (ids.isEmpty() || (!force && ids == normalizationIds)) return
        normalizationIds = ids
        normalizationJob?.cancel()
        normalizationJob = scope.launch {
            val result = try {
                api.obj("music/normalization", "POST", JSONObject().put("video_ids", JSONArray(ids)))
                    .getJSONObject("gain_db")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            preparedVolumes = ids.associateWith { id ->
                val gain = result.optDouble(id)
                if (gain.isFinite() && gain < 0) 10.0.pow(gain / 20).toFloat() else 1f
            }
            if (!trackStarted && player.currentMediaItem?.let(PlaybackQueue::entry) == PlaybackQueue.entry(current)) {
                player.volume = preparedVolumes[current.mediaId] ?: 1f
            }
        }
    }

    private fun prepareUpcoming() {
        val next = ((player.currentMediaItemIndex + 1).coerceAtLeast(0) until minOf(player.mediaItemCount, player.currentMediaItemIndex + 3))
            .map { player.getMediaItemAt(it).mediaId }.filter { !it.startsWith("jf_") }
        if (next == preparedNext) return
        preparedNext = next
        if (next.isNotEmpty()) scope.launch {
            runCatching { api.call("music/prepare", "POST", JSONObject().put("video_ids", JSONArray(next))) }
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            if (player.isPlaying && lastTick != 0L) listenedMs += (now - lastTick).coerceIn(0, 2000)
            lastTick = now
            if (player.duration > 0) activeDuration = player.duration / 1000
            if (listenedMs - recordedMs >= 30_000) recordProgress()
            handler.postDelayed(this, 1000)
        }
    }
    override fun onCreate() {
        super.onCreate()
        credentials = Session(this)
        stopObservingAccount = credentials.observeSelection {
            if (playbackAccount?.androidAccount != credentials.active?.androidAccount) releasePlayback()
        }
    }

    private fun createPlayback(account: DeviceAccount) {
        playbackAccount = account
        val accountApi = Api(credentials, account)
        api = accountApi
        val identity = java.security.MessageDigest.getInstance("SHA-256").digest("${account.server}|${account.userId}".toByteArray()).joinToString("") { "%02x".format(it) }
        cache = SimpleCache(File(filesDir, "audio-cache/$identity"), LeastRecentlyUsedCacheEvictor(512L * 1024 * 1024), StandaloneDatabaseProvider(this))
        val http = DefaultHttpDataSource.Factory().setConnectTimeoutMs(8000).setReadTimeoutMs(30000)
        val origin = checkNotNull(account.server.toHttpUrlOrNull())
        val authenticatedSource = ResolvingDataSource.Factory(http) { request ->
            val url = request.uri.toString().toHttpUrlOrNull()
            if (url != null && url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port) {
                val token = runBlocking { accountApi.bearer() }
                request.withAdditionalHeaders(mapOf("Authorization" to "Bearer $token"))
            } else request
        }
        val source = CacheDataSource.Factory().setCache(cache)
            .setUpstreamDataSourceFactory(DefaultDataSource.Factory(this, authenticatedSource))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        val versionedSource = DataSource.Factory {
            // Each media source pins one revision so later byte ranges use the same file.
            val versions = mutableMapOf<String, String>()
            ResolvingDataSource.Factory(source) { request ->
                val url = request.uri.toString().toHttpUrlOrNull()
                val video = url?.pathSegments?.lastOrNull()
                if (url != null && url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port &&
                    url.pathSegments.take(3) == listOf("api", "music", "audio") && video?.matches(YOUTUBE_RECORDING_ID) == true) {
                    val version = url.queryParameter("version") ?: versions.getOrPut(video) {
                        try {
                            runBlocking { accountApi.obj("music/audio-version/${Api.encode(video)}").getString("version") }
                        } catch (e: ApiException) {
                            if (e.status != 404) throw e
                            "original"
                        }
                    }
                    val revised = url.newBuilder().setQueryParameter("version", version).build().toString()
                    val key = request.key ?: "$identity|$video"
                    request.buildUpon().setUri(revised)
                        .setKey(if (version == "original") key else "$key|$version").build()
                } else request
            }.createDataSource()
        }
        sources = DefaultMediaSourceFactory(versionedSource)
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(sources)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(15000, 60000, 1000, 2000).build())
            .setWakeMode(C.WAKE_MODE_NETWORK).build()
        familyListening = FamilyListeningSession(accountApi, account, scope, player) { cancelSelection() }
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        player.setHandleAudioBecomingNoisy(true)
        player.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(5_000_000))
        val pending = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, player).setSessionActivity(pending)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    if (controller.packageName != packageName && !controller.isTrusted) return MediaSession.ConnectionResult.reject()
                    val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    if (controller.packageName == packageName) {
                        commands.add(SessionCommand(FAMILY_SESSION, Bundle.EMPTY))
                        commands.add(SessionCommand(SELECT, Bundle.EMPTY))
                        commands.add(SessionCommand(CANCEL_SELECTION, Bundle.EMPTY))
                        commands.add(SessionCommand(SHUFFLE_UPCOMING, Bundle.EMPTY))
                        commands.add(SessionCommand(REPLACE_PLAYLIST_RECORDING, Bundle.EMPTY))
                    }
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                        .setAvailableSessionCommands(commands.build()).build()
                }
                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                    command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> = when (command.customAction) {
                    FAMILY_SESSION -> {
                        val listening = familyListening.takeIf { controller.packageName == packageName }
                        when (args.getString("action")) {
                            "start" -> listening?.start()
                            "join" -> listening?.join(args.getString("id").orEmpty())
                            "leave" -> listening?.leave()
                            "listen" -> listening?.toggleListening()
                            "control" -> args.getString("command")?.let { listening?.control(JSONObject(it)) }
                        }
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    SELECT -> select(args)
                    CANCEL_SELECTION -> { cancelSelection(); Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS)) }
                    SHUFFLE_UPCOMING -> {
                        cancelSelection()
                        PlaybackQueue.shuffleUpcoming(player)
                        Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    REPLACE_PLAYLIST_RECORDING -> Futures.immediateFuture(replacePlaylistRecording(args))
                    else -> super.onCustomCommand(session, controller, command, args)
                }
                override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, command: Int): Int {
                    if (FamilyListeningSession.state.value.guest && command in listOf(
                            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_NEXT,
                            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                            Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_SET_REPEAT_MODE,
                            Player.COMMAND_SET_SHUFFLE_MODE)) {
                        val action = when (command) {
                            Player.COMMAND_PLAY_PAUSE -> "toggle"
                            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> "next"
                            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> "previous"
                            else -> null
                        }
                        action?.let { familyListening?.control(JSONObject().put("action", it)) }
                        return SessionError.ERROR_PERMISSION_DENIED
                    }
                    if (command in listOf(Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                        Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_SET_MEDIA_ITEM)) cancelSelection()
                    return SessionResult.RESULT_SUCCESS
                }
            }).build()
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (!FamilyListeningSession.state.value.guest) handlePlaybackFailure(error)
            }

            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                recordProgress(activeItem)
                listenedMs = 0; recordedMs = 0; lastTick = 0; activeDuration = 0; lastNowPlayingMs = 0
                activeItem = item; playSession = java.util.UUID.randomUUID().toString()
                // A gapless transition can stay in the playing state throughout.
                trackStarted = player.isPlaying
                player.volume = item?.mediaId?.let(preparedVolumes::get) ?: 1f
                if (item == null) {
                    normalizationJob?.cancel()
                    normalizationIds = emptyList()
                    preparedVolumes = emptyMap()
                } else {
                    refreshNormalization(force = true)
                }
                handler.post {
                    if (item != null && player.currentMediaItem?.let(PlaybackQueue::entry) != PlaybackQueue.entry(item)) return@post
                    // Consume in the service so background playback has the same queue semantics.
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT && item != null &&
                        PlaybackQueue.lane(item) == PlaybackQueue.MANUAL && player.mediaItemCount == 1) {
                        if (player.repeatMode != Player.REPEAT_MODE_ONE) { player.stop(); player.clearMediaItems() }
                    } else PlaybackQueue.consumePlayed(player)
                }
            }
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                // Wait for rapid queue edits to settle before asking the server to prepare tracks.
                handler.removeCallbacks(prepareUpcomingTask)
                handler.postDelayed(prepareUpcomingTask, 350)
                handler.post { refreshNormalization() }
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) handler.post {
                    if (player.playbackState == Player.STATE_ENDED && !FamilyListeningSession.state.value.guest) { recordProgress(); player.clearMediaItems() }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) recordProgress(activeItem)
                else {
                    trackStarted = true
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (lastNowPlayingMs == 0L || now - lastNowPlayingMs >= 30_000) {
                        lastNowPlayingMs = now
                        val item = activeItem ?: return
                        if (player.duration > 0) activeDuration = player.duration / 1000
                        recordProgress(item, force = true)
                        val body = JSONObject().put("video_id", item.mediaId)
                            .put("title", item.mediaMetadata.title ?: "Unknown track")
                            .put("artist", item.mediaMetadata.artist ?: "")
                            .put("album", item.mediaMetadata.albumTitle ?: "")
                            .put("duration_sec", if (player.duration > 0) player.duration / 1000 else JSONObject.NULL)
                        scope.launch { runCatching { api.call("history/now-playing", "POST", body) } }
                    }
                }
            }
        })
        handler.post(ticker)
    }
    private fun recordProgress(item: MediaItem? = activeItem, force: Boolean = false) {
        if (item == null) return
        val delta = (listenedMs - recordedMs) / 1000
        if (delta <= 0 && !force) return
        recordedMs = listenedMs
        val b = JSONObject().put("video_id", item.mediaId).put("title", item.mediaMetadata.title ?: "Unknown track")
            .put("artist", item.mediaMetadata.artist ?: "").put("listened_sec", listenedMs / 1000)
            .put("session_id", playSession).put("duration_sec", activeDuration.takeIf { it > 0 } ?: JSONObject.NULL)
        val recordingApi = api
        scope.launch { withContext(NonCancellable) { withTimeoutOrNull(5000) { runCatching { recordingApi.call("history", "POST", b) } } } }
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        if (controllerInfo.packageName != packageName && !controllerInfo.isTrusted) return null
        val active = credentials.active ?: return null
        if (playbackAccount?.androidAccount != active.androidAccount) {
            releasePlayback()
            createPlayback(active)
        }
        return session
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (session == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    private fun releasePlayback() {
        val previous = session ?: return
        familyListening?.close()
        familyListening = null
        recordProgress()
        cancelSelection()
        normalizationJob?.cancel()
        normalizationIds = emptyList()
        preparedVolumes = emptyMap()
        trackStarted = false
        removeSession(previous)
        previous.release()
        player.release()
        cache.release()
        handler.removeCallbacksAndMessages(null)
        session = null
        playbackAccount = null
        activeItem = null
        listenedMs = 0
        recordedMs = 0
        lastTick = 0
        activeDuration = 0
        lastNowPlayingMs = 0
        preparedNext = emptyList()
    }

    override fun onDestroy() {
        stopObservingAccount()
        releasePlayback()
        scope.cancel()
        super.onDestroy()
    }
}
