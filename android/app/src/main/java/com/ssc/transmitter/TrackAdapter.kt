package com.ssc.transmitter

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** Playlist rows: art thumbnail, title, artist + duration. Tap = play. */
class TrackAdapter(
    private val tracks: List<Track>,
    private val onClick: (Int) -> Unit
) : RecyclerView.Adapter<TrackAdapter.VH>() {

    /** Called when a row without art is bound; the owner loads it lazily. */
    var artLoader: ((Track, Int) -> Unit)? = null

    var current = -1
        set(v) {
            val old = field
            field = v
            if (old >= 0) notifyItemChanged(old)
            if (v >= 0) notifyItemChanged(v)
        }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val art: ImageView = v.findViewById(R.id.trackArt)
        val title: TextView = v.findViewById(R.id.trackTitle)
        val sub: TextView = v.findViewById(R.id.trackSub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_track, parent, false)
        return VH(v)
    }

    override fun getItemCount() = tracks.size

    override fun onBindViewHolder(h: VH, position: Int) {
        val t = tracks[position]
        h.title.text = t.title
        h.sub.text = buildString {
            append(t.artist)
            if (t.durationMs > 0) append("  -  ")
            if (t.durationMs > 0) append(fmtDur(t.durationMs))
        }
        if (t.thumbnailArt != null) {
            h.art.setImageBitmap(t.thumbnailArt)
        } else {
            h.art.setImageResource(android.R.drawable.ic_menu_report_image)
            artLoader?.invoke(t, position)
        }
        h.art.scaleType = ImageView.ScaleType.CENTER_CROP
        h.itemView.setBackgroundColor(
            if (position == current) 0x334FC3F7 else Color.TRANSPARENT)
        h.itemView.setOnClickListener { onClick(position) }
    }

    companion object {
        fun fmtDur(ms: Long): String {
            val s = ms / 1000
            return "%d:%02d".format(s / 60, s % 60)
        }
    }
}