package dev.tuneflow

import android.app.AlertDialog
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun showPlaylistOrder(
    context: Context,
    scope: CoroutineScope,
    tracks: List<Track>,
    save: suspend (List<Long>) -> Unit,
) {
    val ordered = tracks.toMutableList()
    fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    val feedback = TextView(context).apply {
        text = "Hold and drag a handle to reorder. Tap it to move a track one spot."
        setPadding(0, 0, 0, dp(8))
    }
    val list = RecyclerView(context).apply { layoutManager = LinearLayoutManager(context) }
    val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(12), dp(20), 0)
        addView(feedback)
        val listHeight = minOf(dp(400), context.resources.displayMetrics.heightPixels / 2)
        addView(list, LinearLayout.LayoutParams(-1, listHeight))
    }
    val dialog = AlertDialog.Builder(context).setTitle("Reorder tracks").setView(panel)
        .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
    var saving = false
    fun move(from: Int, to: Int): Boolean {
        if (saving || from !in ordered.indices || to !in ordered.indices || from == to) return false
        ordered.add(to, ordered.removeAt(from))
        list.adapter?.notifyItemMoved(from, to)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = ordered != tracks
        return true
    }
    val touch = ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
        override fun isLongPressDragEnabled() = false
        override fun onMove(recyclerView: RecyclerView, source: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) =
            move(source.bindingAdapterPosition, target.bindingAdapterPosition)
        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
    })
    class Holder(row: LinearLayout, val title: TextView, val handle: TextView) : RecyclerView.ViewHolder(row)
    list.adapter = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = ordered.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(-1, -2)
            }
            val title = TextView(context).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; textSize = 16f }
            val handle = TextView(context).apply { text = "≡"; gravity = Gravity.CENTER; textSize = 25f; isFocusable = true }
            row.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(handle, LinearLayout.LayoutParams(dp(48), dp(48)))
            return Holder(row, title, handle)
        }
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val track = ordered[position]
            holder.title.text = listOf(track.title, track.artist).filter(String::isNotBlank).joinToString(" · ")
            holder.handle.contentDescription = "Reorder ${track.title}"
            holder.handle.setOnLongClickListener {
                if (!saving) touch.startDrag(holder)
                true
            }
            holder.handle.setOnClickListener { anchor ->
                val from = holder.bindingAdapterPosition
                if (saving || from !in ordered.indices) return@setOnClickListener
                PopupMenu(context, anchor).apply {
                    menu.add("Move up").setEnabled(from > 0).setOnMenuItemClickListener { move(from, from - 1) }
                    menu.add("Move down").setEnabled(from < ordered.lastIndex).setOnMenuItemClickListener { move(from, from + 1) }
                    show()
                }
            }
        }
    }
    touch.attachToRecyclerView(list)
    dialog.show()
    val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    val cancelButton = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
    saveButton.isEnabled = false
    saveButton.setOnClickListener {
        saving = true
        saveButton.isEnabled = false; cancelButton.isEnabled = false
        dialog.setCancelable(false)
        feedback.text = "Saving order…"
        scope.launch {
            try {
                save(ordered.map(Track::playlistTrackId))
                dialog.dismiss()
            } catch (e: CancellationException) {
                dialog.dismiss()
                throw e
            } catch (e: Exception) {
                feedback.text = e.message ?: "Could not save playlist order"
                saving = false
                saveButton.isEnabled = true; cancelButton.isEnabled = true
                dialog.setCancelable(true)
            }
        }
    }
}
