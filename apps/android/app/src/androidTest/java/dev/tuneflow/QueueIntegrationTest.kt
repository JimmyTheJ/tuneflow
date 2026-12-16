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
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(AndroidJUnit4::class)
class QueueIntegrationTest {
    @Test fun manualRequestsPlayBeforeContextAndPlayedTracksAreConsumedByService() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Local WAV keeps this sequencing regression independent of provider/network availability.
        val audio = File(context.cacheDir, "queue-test.wav")
        val samples = ByteArray(44 + 22050 * 2 * 60)
        ByteBuffer.wrap(samples).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(samples.size - 8); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(22050); putInt(44100); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(samples.size - 44)
        }
        audio.writeBytes(samples)
        lateinit var future: com.google.common.util.concurrent.ListenableFuture<MediaController>
        instrumentation.runOnMainSync {
            future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync()
        }
        val player = future.get(20, TimeUnit.SECONDS)
        fun item(id: String, lane: String = PlaybackQueue.CONTEXT) = PlaybackQueue.tagged(
            MediaItem.Builder().setMediaId("jf_$id").setUri(android.net.Uri.fromFile(audio))
                .setMediaMetadata(MediaMetadata.Builder().setTitle(id).build()).build(), lane, "Test playlist")
        fun waitFor(message: String, condition: () -> Boolean) {
            val deadline = System.currentTimeMillis() + 10000
            while (System.currentTimeMillis() < deadline) {
                var done = false; instrumentation.runOnMainSync { done = condition() }
                if (done) return
                Thread.sleep(50)
            }
            var detail = ""
            instrumentation.runOnMainSync { detail = "count=${player.mediaItemCount}, current=${player.currentMediaItem?.mediaId}, state=${player.playbackState}, error=${player.playerError}" }
            fail("$message: $detail")
        }
        fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId.removePrefix("jf_") }
        fun entries() = (0 until player.mediaItemCount).map { PlaybackQueue.entry(player.getMediaItemAt(it)) }
        try {
            // An uncached first recording may fail, but Play All must still install its context.
            lateinit var selection: com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult>
            instrumentation.runOnMainSync {
                player.stop(); player.clearMediaItems(); player.repeatMode = Player.REPEAT_MODE_OFF
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val missing = MediaItem.Builder().setMediaId("uncached-first")
                    .setUri(android.net.Uri.fromFile(File(context.cacheDir, "missing-${System.nanoTime()}.wav"))).build()
                val args = android.os.Bundle().apply {
                    putBundle("selected", PlaybackQueue.tagged(missing, PlaybackQueue.CONTEXT, "Test playlist").toBundleIncludeLocalConfiguration())
                    putBinder("background", androidx.media3.common.BundleListRetriever(listOf(item("B"), item("C")).map { it.toBundleIncludeLocalConfiguration() }))
                }
                selection = player.sendCustomCommand(androidx.media3.session.SessionCommand(PlaybackService.SELECT, android.os.Bundle.EMPTY), args)
            }
            assertEquals(androidx.media3.session.SessionResult.RESULT_SUCCESS, selection.get(10, TimeUnit.SECONDS).resultCode)
            waitFor("Uncached first track must retain the whole playlist") { player.mediaItemCount == 3 }
            waitFor("Missing first recording should report a playback error") { player.playerError != null }
            instrumentation.runOnMainSync {
                assertEquals(listOf("uncached-first", "B", "C"), ids())
                player.seekToNextMediaItem(); player.prepare(); player.play()
            }
            waitFor("The remaining playlist should be playable after a failed first recording") { player.isPlaying && player.currentMediaItem?.mediaId == "jf_B" }

            val prefix = listOf(item("current"), item("first request", PlaybackQueue.MANUAL), item("second request", PlaybackQueue.MANUAL))
            val upcoming = List(30) { item("track ${it % 10}") }
            val originalOrder = upcoming.map(PlaybackQueue::entry)
            instrumentation.runOnMainSync {
                player.setMediaItems(prefix + upcoming, 0, 15_000)
                player.prepare()
                player.play()
            }
            waitFor("Shuffle fixture should be playing before the first tap") { player.isPlaying && player.currentPosition >= 15_000 }
            lateinit var shuffleResults: List<com.google.common.util.concurrent.ListenableFuture<SessionResult>>
            instrumentation.runOnMainSync {
                shuffleResults = List(8) {
                    player.sendCustomCommand(SessionCommand(PlaybackService.SHUFFLE_UPCOMING, Bundle.EMPTY), Bundle.EMPTY)
                }
            }
            shuffleResults.forEach { assertEquals(SessionResult.RESULT_SUCCESS, it.get(10, TimeUnit.SECONDS).resultCode) }
            waitFor("Repeated shuffle should reorder upcoming tracks while audio keeps advancing") {
                entries().drop(prefix.size) != originalOrder && player.isPlaying && player.currentPosition > 15_500
            }
            instrumentation.runOnMainSync {
                assertEquals(prefix.map(PlaybackQueue::entry), entries().take(prefix.size))
                assertEquals(originalOrder.sorted(), entries().drop(prefix.size).sorted())
                player.seekToNextMediaItem()
            }
            waitFor("The first manual request should still play next") { player.isPlaying && player.currentMediaItem?.mediaId == "jf_first request" }

            instrumentation.runOnMainSync {
                player.stop(); player.clearMediaItems(); player.repeatMode = Player.REPEAT_MODE_OFF
                player.setMediaItems(listOf(item("A"), item("B"), item("C")))
                player.prepare(); player.play()
            }
            waitFor("Local audio should play") { player.isPlaying }
            instrumentation.runOnMainSync {
                PlaybackQueue.add(player, item("X"))
                PlaybackQueue.add(player, item("Y"))
                assertEquals(listOf("A", "X", "Y", "B", "C"), ids())
                player.moveMediaItem(2, 1)
                assertEquals(listOf("A", "Y", "X", "B", "C"), ids())
                player.seekTo(59900)
            }
            waitFor("Consumed context track should disappear") { ids() == listOf("Y", "X", "B", "C") && player.currentMediaItemIndex == 0 }
            instrumentation.runOnMainSync { player.seekToNextMediaItem() }
            waitFor("First manual request should disappear") { ids() == listOf("X", "B", "C") }
            instrumentation.runOnMainSync { player.seekToNextMediaItem() }
            waitFor("Context should resume after manual queue") { ids() == listOf("B", "C") && player.currentMediaItem?.mediaId == "jf_B" }
            instrumentation.runOnMainSync {
                PlaybackQueue.add(player, item("Z"))
                assertEquals(listOf("B", "Z", "C"), ids())
                player.removeMediaItem(1)
                assertEquals(listOf("B", "C"), ids())
                player.repeatMode = Player.REPEAT_MODE_ALL
                PlaybackQueue.add(player, item("M"))
                player.seekToNextMediaItem()
            }
            waitFor("Repeat retains context without repeating manual requests") { ids() == listOf("M", "C", "B") }
            instrumentation.runOnMainSync { player.seekToNextMediaItem() }
            waitFor("Manual request should be consumed even with playlist repeat") { ids() == listOf("C", "B") }
            instrumentation.runOnMainSync {
                player.repeatMode = Player.REPEAT_MODE_OFF
                player.removeMediaItems(1, player.mediaItemCount)
                player.seekTo(59900)
            }
            waitFor("Last completed song should leave an empty queue") { player.mediaItemCount == 0 }
        } finally {
            instrumentation.runOnMainSync { player.stop(); player.clearMediaItems(); player.release(); MediaController.releaseFuture(future) }
            audio.delete()
        }
    }
}
