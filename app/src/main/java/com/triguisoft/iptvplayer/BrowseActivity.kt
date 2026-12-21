package com.triguisoft.iptvplayer

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.triguisoft.iptvplayer.databinding.ActivityBrowseBinding
import com.triguisoft.iptvplayer.databinding.ItemChannelBinding
import kotlin.concurrent.thread

/** Listas ya cargadas, para no volver a pedirlas al cambiar de pantalla. */
object Catalog {
    class Data(val categories: List<Category>, val items: List<Media>)
    val data = java.util.concurrent.ConcurrentHashMap<Section, Data>()
    fun clear() = data.clear()
}

class BrowseActivity : AppCompatActivity() {
    private lateinit var b: ActivityBrowseBinding
    private lateinit var account: Account
    private lateinit var section: Section
    private lateinit var store: Store
    private var error = ""
    private var loading = false
    private var states: Map<Long, State> = emptyMap()
    private var channels: List<Media> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    private val posters = PosterAdapter(onClick = { m, _ -> detail(m) }, onLong = { m, s -> options(m, s) })
    private val folder get() = b.folders.checkedChipId
    private val poll = object : Runnable {
        override fun run() {
            if (folder == R.id.folder_down) show(keepScroll = true)
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        account = Xtream.load(this) ?: run { finish(); return }
        section = Section.valueOf(intent.getStringExtra("section")!!)
        store = Store.get(this)
        b = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.title.text = section.label
        b.back.setOnClickListener { finish() }
        b.reload.setOnClickListener { load() }
        val live = section == Section.LIVE
        if (live) { b.folderRecent.visibility = View.GONE; b.folderDown.visibility = View.GONE }
        val width = resources.configuration.screenWidthDp
        b.list.layoutManager = GridLayoutManager(this, if (live) maxOf(1, width / 480) else maxOf(2, width / 160))
        b.list.adapter = if (live) ChannelAdapter() else posters
        // Sin red se empieza directamente en lo descargado
        val start = savedInstanceState?.getInt("folder")
            ?: if (!live && !Net.online(this) && Catalog.data[section] == null) R.id.folder_down else R.id.folder_all
        b.folders.check(start)
        b.folders.setOnCheckedStateChangeListener { _, _ -> show() }
        b.categories.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = show()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        b.search.addTextChangedListener { show() }
        if (Catalog.data[section] == null) load() else fillCategories()
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); if (::b.isInitialized) o.putInt("folder", folder) }
    override fun onResume() { super.onResume(); if (::b.isInitialized) { show(keepScroll = true); handler.postDelayed(poll, 1500) } }
    override fun onPause() { super.onPause(); handler.removeCallbacks(poll) }

    private fun load() {
        if (loading) return
        loading = true; error = ""
        show()
        thread {
            val r = try {
                Catalog.data[section] = Catalog.Data(listOf(Category("", "Todas las categorías")) +
                    Xtream.categories(account, section), Xtream.items(account, section))
                ""
            } catch (e: Exception) {
                if (Net.online(this)) "No se pudo cargar la lista. Comprueba los datos de la cuenta en Configuración o vuelve a intentarlo."
                else "No hay conexión. Lo que tengas en Descargas sí lo puedes ver."
            }
            runOnUiThread {
                loading = false; error = r
                if (!isDestroyed) { if (r.isEmpty()) fillCategories(); show() }
            }
        }
    }

    private fun fillCategories() {
        val d = Catalog.data[section] ?: return
        b.categories.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, d.categories)
    }

    private fun show(keepScroll: Boolean = false) {
        states = store.states(section.kind)
        val all = folder == R.id.folder_all
        val data = Catalog.data[section]
        val base = when (folder) {
            R.id.folder_fav -> store.favorites(section.kind)
            R.id.folder_recent -> store.recents(section.kind)
            R.id.folder_down -> store.downloads(section.kind)
            else -> data?.items ?: emptyList()
        }
        val cat = if (all) data?.categories?.getOrNull(b.categories.selectedItemPosition)?.id ?: "" else ""
        val q = b.search.text.toString().trim()
        val list = if (cat.isEmpty() && q.isEmpty()) base
            else base.filter { (cat.isEmpty() || it.categoryId == cat) && (q.isEmpty() || it.name.contains(q, true)) }

        if (section == Section.LIVE) { channels = list; b.list.adapter?.notifyDataSetChanged() }
        else posters.set(list, states) { m, s -> subtitle(m, s) }
        if (!keepScroll) b.list.scrollToPosition(0)

        b.categories.visibility = if (all && data != null) View.VISIBLE else View.INVISIBLE
        val free = store.freeBytes()
        val low = folder == R.id.folder_down && free < LOW_SPACE
        b.status.setTextColor(getColor(if (low) R.color.warn else R.color.muted))
        b.status.text = when {
            folder == R.id.folder_down -> (if (low) "⚠ Queda poco espacio · " else "") +
                "Ocupado: ${size(store.usedBytes())}  ·  Libre: ${size(free)}"
            all && loading -> ""
            else -> "${list.size} resultados"
        }
        b.empty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        b.empty.text = when {
            q.isNotEmpty() && base.isNotEmpty() -> "No hay resultados para «$q»"
            all && loading -> "Cargando ${section.label.lowercase()}…"
            all && error.isNotEmpty() -> error
            folder == R.id.folder_fav -> "Aún no tienes favoritos.\nPulsa el corazón para añadirlos."
            folder == R.id.folder_recent -> "Aquí aparecerá lo que vayas viendo."
            folder == R.id.folder_down -> "No hay nada descargado.\nAbre una película o un episodio y pulsa Descargar."
            else -> "No hay nada en esta categoría"
        }
    }

    private fun subtitle(m: Media, s: State): String {
        if (m.kind == Kind.MOVIE) return if (folder == R.id.folder_down) Downloads.label(this, s) else ""
        return when (folder) {
            R.id.folder_recent -> store.lastEpisode(m.id)?.first?.let { "Último: T${it.season} E${it.num}" } ?: ""
            R.id.folder_down -> {
                val eps = store.downloadedEpisodes(m.id)
                val done = eps.count { it.second.dl == Dl.DONE }
                val running = eps.firstOrNull { it.second.dl == Dl.RUNNING }
                "$done de ${eps.size} episodios" + (running?.let { " · ${it.second.dlPercent} %" } ?: "")
            }
            else -> ""
        }
    }

    /** Pulsación larga en una carátula. */
    private fun options(m: Media, s: State) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions += (if (s.fav) "Quitar de favoritos" else "Añadir a favoritos") to { store.setFav(m, !s.fav); show(true) }
        if (m.kind == Kind.MOVIE) {
            actions += (if (s.watched) "Marcar como no vista" else "Marcar como vista") to { store.setWatched(m, !s.watched); show(true) }
            actions += when (s.dl) { Dl.DONE -> "Borrar descarga"; Dl.QUEUED, Dl.RUNNING -> "Cancelar descarga"; else -> "Descargar" } to
                { Downloads.tap(this, m, s) { show(true) } }
        } else {
            val eps = store.downloadedEpisodes(m.id)
            if (eps.isNotEmpty()) actions += "Borrar todas las descargas de esta serie" to {
                Downloads.confirm(this, "¿Borrar las descargas?", "${m.name}: ${eps.size} episodios, ${size(eps.sumOf { it.second.bytes })}.", "Borrar", "Conservar") {
                    eps.forEach { store.removeDownload(it.first) }; show(true)
                }
            }
        }
        dialog().setTitle(m.name).setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }.show()
    }

    private class CH(val b: ItemChannelBinding) : RecyclerView.ViewHolder(b.root)
    private inner class ChannelAdapter : RecyclerView.Adapter<CH>() {
        override fun getItemCount() = channels.size
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = CH(ItemChannelBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun onBindViewHolder(h: CH, pos: Int) {
            val m = channels[pos]
            val fav = states[m.id]?.fav == true
            h.b.name.text = m.name
            ImageLoader.load(m.image, h.b.image, dp(68))
            Epg.bind(account, m.id, h.b.now)
            h.b.fav.setImageResource(if (fav) R.drawable.ic_heart else R.drawable.ic_heart_outline)
            h.b.fav.setColorFilter(getColor(if (fav) R.color.accent else R.color.muted))
            h.b.fav.setOnClickListener { store.setFav(m, !fav); show(true) }
            h.b.guide.setOnClickListener { Epg.showGuide(this@BrowseActivity, account, m) }
            h.b.root.setOnClickListener { play(m) }
        }
    }
}
