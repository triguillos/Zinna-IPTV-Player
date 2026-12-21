package com.triguisoft.iptvplayer

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.triguisoft.iptvplayer.databinding.ItemPosterBinding

class PosterAdapter(private val fixedWidth: Int = 0, private val onClick: (Media, State) -> Unit,
                    private val onLong: (Media, State) -> Unit) : RecyclerView.Adapter<PosterAdapter.VH>() {
    class VH(val b: ItemPosterBinding) : RecyclerView.ViewHolder(b.root)
    private var items: List<Media> = emptyList()
    private var states: Map<Long, State> = emptyMap()
    private var sub: (Media, State) -> String = { _, _ -> "" }

    fun set(list: List<Media>, st: Map<Long, State>, subtitle: (Media, State) -> String = { _, _ -> "" }) {
        items = list; states = st; sub = subtitle
        notifyDataSetChanged()
    }

    override fun getItemCount() = items.size
    override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
        val b = ItemPosterBinding.inflate(LayoutInflater.from(p.context), p, false)
        if (fixedWidth > 0) b.root.layoutParams.width = p.context.dp(fixedWidth)
        return VH(b)
    }

    override fun onBindViewHolder(h: VH, pos: Int) {
        val m = items[pos]
        val s = states[m.id] ?: State.EMPTY
        val b = h.b
        val title = if (m.kind == Kind.EPISODE) m.seriesName else m.name
        b.name.text = title
        b.placeholder.text = title
        val extra = sub(m, s)
        b.sub.text = extra
        b.sub.visibility = if (extra.isEmpty()) View.GONE else View.VISIBLE
        b.seen.visibility = if (s.watched) View.VISIBLE else View.GONE
        b.fav.visibility = if (s.fav) View.VISIBLE else View.GONE
        b.downloaded.visibility = if (s.dl == Dl.DONE) View.VISIBLE else View.GONE
        b.progress.visibility = if (s.resumable) View.VISIBLE else View.GONE
        b.progress.progress = s.percent
        ImageLoader.load(m.image, b.image, b.root.context.dp(160))
        b.root.setOnClickListener { onClick(m, s) }
        b.root.setOnLongClickListener { onLong(m, s); true }
    }
}
