package dev.tuneflow

import android.content.ComponentName
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackFailureIntegrationTest {
    @Test fun skipsEligibleFailuresAndFlagsOnlyTheFailedPlaylistRecording() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val server = "http://127.0.0.1:18010"
        val session = Session(context).apply {
            this.server = server
            household = "system"
        }
        val api = Api(session)
        val credentials = api.obj("auth/login", "POST", JSONObject()
            .put("household_slug", "system").put("username", "fixture").put("password", "fixture-password"), false)
        session.userId = credentials.getJSONObject("user").getLong("id").toString()
        session.token = credentials.getString("access_token")
        val playlistId = api.obj("playlists", "POST", JSONObject().put("name", "Playback failure fixture")).getLong("id")
        val playlistPath = "playlists/$playlistId"
        val healthy = "jf_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val secondHealthy = "jf_bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        val skipped = ConcurrentLinkedQueue<String>()
        val flagged = ConcurrentLinkedQueue<Long>()
        lateinit var connection: ListenableFuture<MediaController>
        instrumentation.runOnMainSync {
            connection = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
                .setListener(object : MediaController.Listener {
                    override fun onCustomCommand(player: MediaController, command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                        when (command.customAction) {
                            PlaybackService.RECORDING_SKIPPED -> skipped.add(args.getString("title").orEmpty())
                            PlaybackService.PLAYLIST_RECORDING_FLAGGED -> flagged.add(args.getLong("playlist_id"))
                            else -> return super.onCustomCommand(player, command, args)
                        }
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                }).buildAsync()
        }
        val player = connection.get(20, TimeUnit.SECONDS)

        suspend fun waitFor(description: String, condition: suspend () -> Boolean) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15000
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (condition()) return
                delay(100)
            }
            var state = ""
            instrumentation.runOnMainSync {
                state = "${player.currentMediaItem?.mediaId}, state ${player.playbackState}, error ${player.playerError}"
            }
            error("$description ($state)")
        }
        suspend fun waitForPlayer(description: String, condition: () -> Boolean) =
            waitFor(description) {
                var ready = false
                instrumentation.runOnMainSync { ready = condition() }
                ready
            }
        suspend fun add(id: String, title: String): Track = Track.from(
            api.obj("$playlistPath/tracks", "POST", Track(id, title, "").json())
        ).copy(canManagePlaylist = true)
        fun item(track: Track, lane: String = PlaybackQueue.CONTEXT): MediaItem = PlaybackQueue.tagged(
            MediaItem.Builder().setMediaId(track.id).setUri("$server/api/music/audio/${track.id}")
                .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title)
                    .setExtras(Bundle().apply { putString("track_json", track.json().toString()) }).build())
                .build(), lane
        )
        fun load(items: List<MediaItem>, repeat: Int = Player.REPEAT_MODE_OFF, play: Boolean = true) {
            instrumentation.runOnMainSync {
                player.stop()
                player.playWhenReady = play
                player.repeatMode = repeat
                player.setMediaItems(items)
                player.prepare()
            }
        }
        fun queue() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        val next = item(Track(healthy, "Next", ""), PlaybackQueue.MANUAL)
        val later = item(Track(secondHealthy, "Later", ""))

        try {
            val broken = add("fail502test", "Playlist gateway error")
            val duplicate = add(broken.id, "Separate playlist entry")
            instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").close()
            load(listOf(item(broken), next, later), repeat = Player.REPEAT_MODE_ONE)
            waitForPlayer("Playback should continue in the background") {
                player.isPlaying && queue() == listOf(healthy, secondHealthy)
            }
            waitFor("Playlist should be flagged and the app notified") {
                playlistId in flagged && api.obj(broken.matchPath).getBoolean("incorrect_match")
            }
            assertFalse(api.obj(duplicate.matchPath).getBoolean("incorrect_match"))
            assertEquals(listOf(broken.title), skipped.toList())

            val missing = Track("fail404test", "Missing queue item", "")
            val removed = Track("fail410test", "Removed queue item", "")
            load(listOf(item(missing, PlaybackQueue.MANUAL), item(removed), next), repeat = Player.REPEAT_MODE_ALL, play = false)
            waitForPlayer("Consecutive failures must leave the remaining track queued and paused") {
                player.playbackState == Player.STATE_READY && !player.playWhenReady && queue() == listOf(healthy)
            }
            waitFor("Both failed entries should be reported") { skipped.toList() == listOf(broken.title, missing.title, removed.title) }
            assertEquals(listOf(playlistId), flagged.toList())

            val stale = add("fail404test", "Recently replaced recording")
            api.obj(stale.matchPath, "PATCH", Track(healthy, "Replacement", "").json().put("expected_video_id", stale.id))
            load(listOf(item(stale), next))
            waitForPlayer("A stale flag should not interrupt playback of the next entry") {
                player.isPlaying && queue() == listOf(healthy)
            }
            waitFor("The service should attempt a guarded flag") {
                val requests = api.obj("fixture/library-requests").getJSONArray("requests")
                (0 until requests.length()).any { requests.getString(it) == "/api/${stale.matchPath}/incorrect-match" }
            }
            val replacement = api.obj(stale.matchPath)
            assertEquals(healthy, replacement.getString("video_id"))
            assertFalse(replacement.getBoolean("incorrect_match"))
            assertEquals(listOf(playlistId), flagged.toList())

            val last = add("fail410test", "Final recording")
            load(listOf(item(last)))
            waitForPlayer("The final recording must stay available to retry") {
                player.playerError != null && queue() == listOf(last.id)
            }
            assertFalse(api.obj(last.matchPath).getBoolean("incorrect_match"))
            assertTrue(last.title !in skipped)

            for (status in listOf(503, 504)) {
                val temporary = add("fail${status}test", "Temporary error $status")
                load(listOf(item(temporary), next))
                waitForPlayer("HTTP $status must keep the recording and the next entry") {
                    player.playerError != null && queue() == listOf(temporary.id, healthy)
                }
                assertFalse(api.obj(temporary.matchPath).getBoolean("incorrect_match"))
                assertTrue(temporary.title !in skipped)
            }
        } finally {
            instrumentation.runOnMainSync {
                player.stop()
                player.clearMediaItems()
                MediaController.releaseFuture(connection)
            }
            api.call(playlistPath, "DELETE")
        }
    }
}
