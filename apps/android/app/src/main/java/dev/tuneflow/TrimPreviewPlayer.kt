package dev.tuneflow

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters

@UnstableApi
internal class TrimPreviewPlayer(context: Context, private val beforePlay: () -> Unit) : LinearLayout(context) {
    val player = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(AudioAttributes.DEFAULT, true)
        setSeekParameters(SeekParameters.EXACT)
    }
    private val handler = Handler(Looper.getMainLooper())
    private var selection: Pair<Long, Long>? = null
    private var dragging = false
    private val title = TextView(context).apply { setTextColor(Color.WHITE) }
    private val time = TextView(context).apply { setTextColor(Color.WHITE) }
    private val scrubber = SeekBar(context).apply { contentDescription = "Preview position" }
    private val transport = Button(context).apply { isAllCaps = false }
    private val refresh = Runnable { updateControls() }

    init {
        orientation = VERTICAL
        visibility = GONE
        val heading = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(transport)
        }
        addView(heading)
        addView(scrubber)
        addView(time)
        transport.setOnClickListener {
            when {
                player.playerError != null -> {
                    beforePlay()
                    player.prepare()
                    player.play()
                }
                player.playWhenReady && player.playbackState != Player.STATE_ENDED -> player.pause()
                else -> {
                    beforePlay()
                    if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
                    player.play()
                }
            }
        }
        scrubber.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }

            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (dragging) showTime(progress.toLong()) else seek(progress)
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                dragging = false
                seek(bar.progress)
            }
        })
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = updateControls()
        })
    }

    fun play(label: String, url: String, startMs: Long = 0, endMs: Long? = null) {
        beforePlay()
        title.text = label
        selection = endMs?.let { startMs to it }
        val item = MediaItem.Builder().setUri(url)
        if (endMs != null) {
            item.setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(startMs).setEndPositionMs(endMs).build())
        }
        dragging = false
        scrubber.progress = 0
        visibility = VISIBLE
        player.setMediaItem(item.build())
        player.prepare()
        player.play()
        updateControls()
        post { if (isShown) requestRectangleOnScreen(Rect(0, 0, width, height)) }
    }

    fun updateSelection(startMs: Long?, endMs: Long?) {
        selection?.let { (start, end) ->
            if (start != startMs || end != endMs) stop()
        }
    }

    fun stop() {
        visibility = GONE
        selection = null
        handler.removeCallbacks(refresh)
        player.stop()
        player.clearMediaItems()
    }

    fun release() {
        visibility = GONE
        handler.removeCallbacks(refresh)
        player.release()
    }

    private fun seek(progress: Int) {
        if (player.playbackState == Player.STATE_ENDED) player.pause()
        player.seekTo(progress.toLong())
        updateControls()
    }

    private fun updateControls() {
        handler.removeCallbacks(refresh)
        if (visibility != VISIBLE) return
        val failed = player.playerError != null
        val ended = player.playbackState == Player.STATE_ENDED
        transport.text = when {
            failed -> "Retry"
            ended -> "Replay"
            player.playWhenReady -> "Pause"
            else -> "Play"
        }
        scrubber.isEnabled = !failed && player.isCurrentMediaItemSeekable && player.duration > 0
        if (!dragging) {
            scrubber.max = player.duration.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            scrubber.progress = player.currentPosition.coerceIn(0L, scrubber.max.toLong()).toInt()
            when {
                failed -> time.text = "Could not play the preview"
                player.playbackState == Player.STATE_BUFFERING -> time.text = "Buffering…"
                else -> showTime(player.currentPosition)
            }
        }
        if (player.isPlaying) handler.postDelayed(refresh, 150)
    }

    private fun showTime(positionMs: Long) {
        time.text = "${formatTime(positionMs)} / ${formatTime(player.duration)}"
    }

    private fun formatTime(ms: Long): String {
        val centiseconds = ms.coerceAtLeast(0) / 10
        val seconds = (centiseconds / 100 % 60).toString().padStart(2, '0')
        val fraction = (centiseconds % 100).toString().padStart(2, '0')
        return "${centiseconds / 6000}:$seconds.$fraction"
    }
}
