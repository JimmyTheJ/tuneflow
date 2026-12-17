package dev.tuneflow

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal data class FamilyListeningState(
    val id: String = "",
    val hosting: Boolean = false,
    val listening: Boolean = false,
    val info: JSONObject = JSONObject(),
    val error: String = "",
    val busy: Boolean = false,
    val audioError: String = ""
) {
    val active get() = id.isNotEmpty()
    val guest get() = active && !hosting
    val playback get() = info.optJSONObject("playback") ?: JSONObject()
    val hostAgeMs get() = (info.optLong("server_time_ms") - info.optLong("updated_at_ms")).coerceAtLeast(0)
    val targetPositionMs get() = (playback.optDouble("position_sec", 0.0) * 1000).toLong() +
        if (hostAgeMs < 5000 && playback.optBoolean("playing")) hostAgeMs else 0
}

internal fun Track.sessionJson() = JSONObject()
    .put("video_id", id).put("title", title.take(250)).put("artist", artist.take(250))
    .put("duration_sec", duration.coerceAtLeast(0))

@UnstableApi
internal class FamilyListeningSession(
    private val api: Api,
    private val account: DeviceAccount,
    private val scope: CoroutineScope,
    private val player: Player,
    private val cancelSelection: () -> Unit
) {
    companion object {
        private val mutableState = MutableStateFlow(FamilyListeningState())
        val state = mutableState.asStateFlow()
    }

    private var pollJob: Job? = null
    private var operation: Job? = null
    private var followerJob: Job? = null
    private var followerTrack = ""
    private var after = 0L
    private var closed = false
    private val remoteCommands = kotlinx.coroutines.channels.Channel<Pair<String, JSONObject>>(32)
    private val commandJob = scope.launch {
        for ((id, command) in remoteCommands) {
            if (state.value.id != id || !state.value.guest) continue
            try {
                api.call("listening-sessions/$id/commands", "POST", command)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (state.value.id == id) mutableState.value = state.value.copy(error = e.message.orEmpty())
            }
        }
    }

    private fun track(item: MediaItem) = runCatching {
        Track.from(JSONObject(item.mediaMetadata.extras?.getString("track_json").orEmpty()))
    }.getOrElse { Track(item.mediaId, item.mediaMetadata.title?.toString().orEmpty(), item.mediaMetadata.artist?.toString().orEmpty()) }

    private fun item(track: Track): MediaItem = PlaybackQueue.tagged(
        MediaItem.Builder().setMediaId(track.id)
            .setUri("${account.server}/api/music/audio/${Api.encode(track.id)}")
            .setCustomCacheKey("${account.server}|${account.userId}|${track.id}")
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
                .setExtras(Bundle().apply { putString("track_json", track.json().toString()) }).build())
            .build(), PlaybackQueue.CONTEXT, "Listening session"
    )

    private fun snapshot(): JSONObject {
        val next = ((player.currentMediaItemIndex + 1).coerceAtLeast(0) until player.mediaItemCount)
            .take(2000).map { track(player.getMediaItemAt(it)).sessionJson() }
        return JSONObject().put("current", player.currentMediaItem?.let { track(it).sessionJson() } ?: JSONObject.NULL)
            .put("upcoming", JSONArray(next)).put("playing", player.isPlaying)
            .put("loading", player.playbackState == Player.STATE_BUFFERING)
            .put("position_sec", player.currentPosition.coerceAtLeast(0) / 1000.0)
            .put("duration_sec", player.duration.coerceAtLeast(0) / 1000.0)
            .put("error", player.playerError?.message?.take(250) ?: JSONObject.NULL)
    }

    fun start() = change {
        val playback = snapshot()
        val id = api.obj("listening-sessions", "POST", playback).getString("id")
        connect(FamilyListeningState(id, hosting = true,
            info = JSONObject().put("host_name", account.displayName).put("playback", playback)))
    }

    fun join(id: String) = change {
        val info = api.obj("listening-sessions/$id/join", "POST")
        cancelSelection()
        player.stop()
        player.clearMediaItems()
        connect(FamilyListeningState(id, info = info))
    }

    private fun change(block: suspend () -> Unit) {
        if (closed || state.value.active || state.value.busy) return
        mutableState.value = state.value.copy(busy = true, error = "")
        operation = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { mutableState.value = state.value.copy(error = e.message.orEmpty()) }
            finally { if (!closed) mutableState.value = state.value.copy(busy = false) }
        }
    }

    private fun connect(initial: FamilyListeningState) {
        after = 0
        mutableState.value = initial
        pollJob = scope.launch {
            while (isActive) {
                try {
                    val id = initial.id
                    val info = if (initial.hosting) api.obj("listening-sessions/$id/heartbeat", "POST",
                        JSONObject().put("playback", snapshot()).put("after", after))
                    else api.obj("listening-sessions/$id")
                    mutableState.value = state.value.copy(info = info,
                        error = if (!initial.hosting && info.optLong("server_time_ms") - info.optLong("updated_at_ms") >= 5000)
                            "Waiting for the host’s player…"
                        else state.value.error.takeUnless { it == "Reconnecting to the listening session…" || it == "Waiting for the host’s player…" }.orEmpty())
                    if (initial.hosting) {
                        val pending = info.optJSONArray("commands") ?: JSONArray()
                        for (i in 0 until pending.length()) {
                            val entry = pending.getJSONObject(i)
                            applyControl(entry.getJSONObject("command"))
                            after = entry.getLong("id")
                        }
                    } else if (state.value.listening) follow(info.getJSONObject("playback"))
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (e is ApiException && e.status in listOf(401, 403, 404)) {
                        clear("This listening session has ended or is unavailable.")
                        break
                    }
                    if (state.value.listening) player.pause()
                    mutableState.value = state.value.copy(error = "Reconnecting to the listening session…")
                }
                delay(1000)
            }
        }
    }

    fun leave() {
        val current = state.value
        if (closed || !current.active || current.busy) return
        mutableState.value = current.copy(busy = true)
        operation = scope.launch {
            try {
                api.call("listening-sessions/${current.id}", "DELETE")
                clear()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is ApiException && e.status == 404) clear()
                else mutableState.value = state.value.copy(error = e.message.orEmpty(), busy = false)
            }
        }
    }

    fun control(command: JSONObject) {
        val current = state.value
        if (current.hosting) applyControl(command)
        else if (current.guest && remoteCommands.trySend(current.id to command).isFailure) {
            mutableState.value = current.copy(error = "Several controls are pending. Try again shortly.")
        }
    }

    private fun applyControl(command: JSONObject) {
        cancelSelection()
        when (command.getString("action")) {
            "play" -> {
                val selected = Track.from(command.getJSONObject("track"))
                val queue = command.getJSONArray("queue")
                val tracks = (0 until queue.length()).map { Track.from(queue.getJSONObject(it)) }
                val index = tracks.indexOfFirst { it.id == selected.id }
                val remaining = if (index >= 0) tracks.drop(index + 1) + tracks.take(index) else tracks
                PlaybackQueue.start(player, item(selected), remaining.map(::item))
            }
            "add" -> PlaybackQueue.add(player, item(Track.from(command.getJSONObject("track"))), command.optBoolean("next"))
            "play_at" -> {
                val index = player.currentMediaItemIndex + 1 + command.getInt("index")
                if (index in 0 until player.mediaItemCount && player.getMediaItemAt(index).mediaId == command.getString("video_id")) {
                    player.seekTo(index, 0)
                    player.play()
                }
            }
            "toggle" -> if (player.playWhenReady) player.pause() else { if (player.playerError != null) player.prepare(); player.play() }
            "next" -> if (player.hasNextMediaItem()) player.seekToNextMediaItem() else { player.stop(); player.clearMediaItems() }
            "previous" -> player.seekToPrevious()
            "seek" -> player.seekTo((command.getDouble("seconds") * 1000).toLong())
            "shuffle" -> PlaybackQueue.shuffleUpcoming(player)
            "repeat" -> player.repeatMode = when (player.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }

    fun toggleListening() {
        val current = state.value
        if (!current.guest) return
        if (current.listening) {
            stopFollowing()
            mutableState.value = current.copy(listening = false, audioError = "")
        } else {
            mutableState.value = current.copy(listening = true, audioError = "")
            follow(current.playback)
        }
    }

    private fun follow(playback: JSONObject) {
        val current = playback.optJSONObject("current")
        if (current == null) {
            stopFollowing()
            return
        }
        val track = Track.from(current)
        if (followerTrack != track.id) {
            stopFollowing()
            followerTrack = track.id
            val id = state.value.id
            followerJob = scope.launch {
                try {
                    // Authorize through the listener's own account before reading its media cache.
                    api.obj("music/stream/${Api.encode(track.id)}")
                    if (state.value.id != id || !state.value.listening || followerTrack != track.id) return@launch
                    player.repeatMode = Player.REPEAT_MODE_OFF
                    val target = state.value.targetPositionMs
                    player.setMediaItem(item(track), target)
                    player.prepare()
                    mutableState.value = state.value.copy(audioError = "")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { mutableState.value = state.value.copy(audioError = e.message.orEmpty()) }
            }
            return
        }
        if (player.currentMediaItem?.mediaId != track.id) return
        val target = state.value.targetPositionMs
        if (kotlin.math.abs(player.currentPosition - target) > 1500) player.seekTo(target.coerceAtLeast(0))
        if (player.playerError != null) {
            mutableState.value = state.value.copy(audioError = player.playerError?.message ?: "Playback failed")
        }
        if (playback.optBoolean("playing") && state.value.hostAgeMs < 5000 && player.playerError == null) player.play() else player.pause()
    }

    private fun stopFollowing() {
        followerJob?.cancel()
        followerJob = null
        followerTrack = ""
        player.stop()
        player.clearMediaItems()
    }

    private fun clear(error: String = "") {
        pollJob?.cancel()
        if (state.value.guest) stopFollowing()
        mutableState.value = FamilyListeningState(error = error)
    }

    fun close() {
        closed = true
        operation?.cancel()
        pollJob?.cancel()
        commandJob.cancel()
        val id = state.value.id
        clear()
        if (id.isNotEmpty()) scope.launch {
            withContext(NonCancellable) { withTimeoutOrNull(3000) { runCatching { api.call("listening-sessions/$id", "DELETE") } } }
        }
    }
}
