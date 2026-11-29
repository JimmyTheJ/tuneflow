package dev.tuneflow

import android.content.ComponentName
import android.content.Intent
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import kotlin.math.abs

@UnstableApi
@RunWith(AndroidJUnit4::class)
class NormalizationIntegrationTest {
    @Test fun attenuatesTheLoudTrackAndResetsVolumeOnQueueAdvance() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val server = InstrumentationRegistry.getArguments().getString("normalization_fixture")
            ?: "http://127.0.0.1:18010"
        val session = Session(context).apply { this.server = server; household = "system" }
        val api = Api(session)
        val signed = api.obj("auth/login", "POST", JSONObject()
            .put("household_slug", "system").put("username", "fixture").put("password", "fixture-password"), false)
        session.token = signed.getString("access_token")
        session.userId = signed.getJSONObject("user").getLong("id").toString()
        val settingsPath = "admin/normalization"
        val previousSettings = api.obj(settingsPath)
        val library = api.array("library/tracks?artist=Tuneflow%20tests")
        val items = (0 until library.length()).map { index ->
            val id = library.getJSONObject(index).getString("video_id")
            MediaItem.Builder().setMediaId(id).setUri("$server/api/music/audio/$id").build()
        }
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        lateinit var future: ListenableFuture<MediaController>
        instrumentation.runOnMainSync {
            future = MediaController.Builder(
                context, SessionToken(context, ComponentName(context, PlaybackService::class.java))
            ).buildAsync()
        }
        val player = future.get(20, TimeUnit.SECONDS)
        fun waitFor(message: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var detail = ""
            while (System.nanoTime() < deadline) {
                var passed = false
                instrumentation.runOnMainSync {
                    passed = condition()
                    detail = "item=${player.currentMediaItem?.mediaId}, volume=${player.volume}, state=${player.playbackState}"
                }
                if (passed) return
                Thread.sleep(100)
            }
            throw AssertionError("$message ($detail)")
        }
        try {
            api.obj(settingsPath, "PUT", JSONObject().put("enabled", true).put("target_lufs", -18))
            instrumentation.runOnMainSync {
                player.pause()
                player.setMediaItems(items)
                player.prepare()
            }
            waitFor("The first track should receive -12 dB before playback") {
                player.playbackState == Player.STATE_READY && abs(player.volume - 0.2512f) < 0.001f
            }
            instrumentation.runOnMainSync { player.play() }
            waitFor("The first track should play at its adjusted volume") {
                player.isPlaying && abs(player.volume - 0.2512f) < 0.001f
            }
            instrumentation.runOnMainSync { player.seekToNextMediaItem() }
            waitFor("The quiet track should receive unity volume") {
                player.isPlaying && player.currentMediaItem?.mediaId == items[1].mediaId && player.volume == 1f
            }
        } finally {
            instrumentation.runOnMainSync {
                player.stop()
                player.clearMediaItems()
                MediaController.releaseFuture(future)
            }
            api.obj(settingsPath, "PUT", previousSettings)
        }
    }
}
