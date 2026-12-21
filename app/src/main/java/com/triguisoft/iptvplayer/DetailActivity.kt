package com.triguisoft.iptvplayer

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.triguisoft.iptvplayer.databinding.ActivityDetailBinding
import com.triguisoft.iptvplayer.databinding.ItemEpisodeBinding
import kotlin.concurrent.thread

/** Ficha de una película o de una serie con sus episodios. */
class DetailActivity : AppCompatActivity() {
    private lateinit var b: ActivityDetailBinding
    private lateinit var m: Media
    private lateinit var store: Store
    private var episodes: List<Media> = emptyList()
    private var shown: List<Media> = emptyList()
    private var states: Map<Long, State> = emptyMap()
    private var season = -1
    private var loading = true
    private val adapter = EpisodeAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 1500) } }
    private val isSeries get() = m.kind == Kind.SERIES

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = Xtream.load(this) ?: run { finish(); return }
        m = intent.media()
        store = Store.get(this)
        season = savedInstanceState?.getInt("season") ?: -1
        b = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.title.text = m.name
        ImageLoader.load(m.image, b.image, dp(250))
        b.back.setOnClickListener { finish() }
        b.fav.setOnClickListener { store.setFav(m, !store.state(m).fav); refresh() }
        b.episodes.layoutManager = LinearLayoutManager(this)
        b.episodes.adapter = adapter
        if (isSeries) {
            b.download.visibility = View.GONE; b.watched.visibility = View.GONE; b.restart.visibility = View.GONE
            b.plot.maxLines = 3
            b.downloadSeason.setOnClickListener { downloadSeason() }
            b.play.setOnClickListener { target()?.let { play(it) } }
        } else {
            b.seasonBar.visibility = View.GONE
            b.play.setOnClickListener { play(m) }
            b.restart.setOnClickListener { play(m, restart = true) }
            b.download.setOnClickListener { Downloads.tap(this, m, store.state(m)) { refresh() } }
            b.watched.setOnClickListener { store.setWatched(m, !store.state(m).watched); refresh() }
        }
        fill(Xtream.cachedInfo(this, account, m))
        val app = applicationContext
        thread {
            val ok = try { Xtream.loadInfo(app, account, m); true } catch (e: Exception) { false }
            val info = if (ok) Xtream.cachedInfo(app, account, m) else null
            runOnUiThread {
                loading = false
                if (!isDestroyed) { if (info != null) fill(info); refresh() }
            }
        }
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putInt("season", season) }
    override fun onResume() { super.onResume(); if (::b.isInitialized) { refresh(); handler.postDelayed(poll, 1500) } }
    override fun onPause() { super.onPause(); handler.removeCallbacks(poll) }

    private fun fill(info: SeriesInfo?) {
        b.meta.text = info?.meta ?: ""
        b.meta.visibility = if (info?.meta.isNullOrEmpty()) View.GONE else View.VISIBLE
        b.plot.text = info?.plot ?: ""
        if (!isSeries) return
        val list = info?.episodes?.takeIf { it.isNotEmpty() } ?: store.downloadedEpisodes(m.id).map { it.first }
        if (list == episodes) return
        episodes = list
        states = store.episodeStates(m.id)
        val seasons = episodes.map { it.season }.distinct()
        if (season !in seasons) season = target()?.season ?: seasons.firstOrNull() ?: -1
        b.seasons.removeAllViews()
        seasons.forEach { n ->
            val chip = layoutInflater.inflate(R.layout.chip_season, b.seasons, false) as Chip
            chip.id = View.generateViewId()
            chip.text = if (n == 0) "Especiales" else "Temporada $n"
            chip.isChecked = n == season
            chip.setOnClickListener { season = n; refresh(); b.episodes.scrollToPosition(0) }
            b.seasons.addView(chip)
        }
        refresh()
        val i = shown.indexOfFirst { it.id == target()?.id }
        if (i > 1) b.episodes.scrollToPosition(i)
    }

    /** El episodio que toca: el que está a medias o el siguiente al último visto. */
    private fun target(): Media? {
        val last = store.lastEpisode(m.id) ?: return episodes.firstOrNull { states[it.id]?.watched != true } ?: episodes.firstOrNull()
        val i = episodes.indexOfFirst { it.id == last.first.id }
        if (i < 0) return episodes.firstOrNull()
        if (!last.second.watched) return episodes[i]
        return episodes.drop(i + 1).firstOrNull { states[it.id]?.watched != true } ?: episodes[i]
    }

    private fun refresh() {
        val s = store.state(m)
        (b.fav as MaterialButton).setIconResource(if (s.fav) R.drawable.ic_heart else R.drawable.ic_heart_outline)
        b.fav.text = if (s.fav) "En favoritos" else "Añadir a favoritos"
        if (!isSeries) {
            b.play.text = if (s.resumable) "Seguir en ${clock(s.pos)}" else "Reproducir"
            b.restart.visibility = if (s.resumable) View.VISIBLE else View.GONE
            b.watched.text = if (s.watched) "Vista ✓ (quitar)" else "Marcar como vista"
            (b.download as MaterialButton).setIconResource(dlIcon(s))
            b.download.text = when (s.dl) {
                Dl.NONE -> "Descargar"; Dl.DONE -> "Borrar descarga"; Dl.ERROR -> "Reintentar descarga"; else -> Downloads.label(this, s)
            }
            b.status.text = if (s.dl == Dl.NONE) "" else Downloads.label(this, s)
            return
        }
        states = store.episodeStates(m.id)
        val list = episodes.filter { it.season == season }
        shown = list
        adapter.notifyDataSetChanged()
        val t = target()
        b.play.isEnabled = t != null
        b.play.text = when {
            t == null -> "Reproducir"
            states[t.id]?.resumable == true -> "Seguir T${t.season} E${t.num}"
            else -> "Ver T${t.season} E${t.num}"
        }
        b.seasonBar.visibility = if (episodes.isEmpty()) View.GONE else View.VISIBLE
        val pending = list.count { (states[it.id]?.dl ?: Dl.NONE).let { d -> d == Dl.NONE || d == Dl.ERROR } }
        b.downloadSeason.isEnabled = pending > 0
        b.downloadSeason.text = if (pending > 0) "Descargar temporada" else "Temporada descargada o en cola"
        b.status.text = when {
            episodes.isNotEmpty() -> "${list.count { states[it.id]?.watched == true }} de ${list.size} vistos  ·  Mantén pulsado un episodio para marcarlo"
            loading -> "Cargando episodios…"
            else -> "No se pudieron cargar los episodios"
        }
    }

    private fun downloadSeason() {
        val list = shown.filter { (states[it.id]?.dl ?: Dl.NONE).let { d -> d == Dl.NONE || d == Dl.ERROR } }
        Downloads.confirm(this, "¿Descargar la temporada?", "Se descargarán ${list.size} episodios, de uno en uno.\nEspacio libre: ${size(store.freeBytes())}.",
            "Descargar", "Cancelar") { Downloads.add(this, list); refresh() }
    }

    private fun dlIcon(s: State) = when (s.dl) {
        Dl.NONE -> R.drawable.ic_download; Dl.DONE -> R.drawable.ic_delete; Dl.ERROR -> R.drawable.ic_refresh; else -> R.drawable.ic_close
    }

    private class EH(val b: ItemEpisodeBinding) : RecyclerView.ViewHolder(b.root)
    private inner class EpisodeAdapter : RecyclerView.Adapter<EH>() {
        init { setHasStableIds(true) }
        override fun getItemId(p: Int) = shown[p].id
        override fun getItemCount() = shown.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = EH(ItemEpisodeBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun onBindViewHolder(h: EH, pos: Int) {
            val e = shown[pos]
            val s = states[e.id] ?: State.EMPTY
            val v = h.b
            v.name.text = e.name
            v.name.alpha = if (s.watched) 0.55f else 1f
            v.state.setImageResource(if (s.watched) R.drawable.ic_check else R.drawable.ic_play)
            v.state.setColorFilter(getColor(if (s.watched) R.color.seen else R.color.accent))
            val sub = listOf(if (s.watched) "Visto" else if (s.resumable) "Por ${clock(s.pos)} de ${clock(s.dur)}" else "", Downloads.label(this@DetailActivity, s))
                .filter { it.isNotEmpty() }.joinToString("  ·  ")
            v.sub.text = sub
            v.sub.visibility = if (sub.isEmpty()) View.GONE else View.VISIBLE
            v.progress.visibility = if (s.resumable) View.VISIBLE else View.GONE
            v.progress.progress = s.percent
            v.download.setImageResource(dlIcon(s))
            v.download.setOnClickListener { Downloads.tap(this@DetailActivity, e, s) { refresh() } }
            v.root.setOnClickListener { play(e) }
            v.root.setOnLongClickListener {
                val until = episodes.takeWhile { it.id != e.id } + e
                dialog().setTitle(e.name).setItems(arrayOf(if (s.watched) "Marcar como no visto" else "Marcar como visto",
                    "Marcar como vistos todos hasta este")) { _, w ->
                    if (w == 0) store.setWatched(e, !s.watched) else until.forEach { store.setWatched(it, true) }
                    refresh()
                }.show()
                true
            }
        }
    }
}
