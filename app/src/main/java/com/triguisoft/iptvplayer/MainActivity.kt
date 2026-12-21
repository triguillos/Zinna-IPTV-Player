package com.triguisoft.iptvplayer

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.triguisoft.iptvplayer.databinding.ActivityHomeBinding
import kotlin.concurrent.thread

/** Pantalla de inicio. */
class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityHomeBinding
    private val adapter = PosterAdapter(fixedWidth = 160, onClick = { m, _ -> play(m) }, onLong = { m, s ->
        dialog().setTitle(m.fullTitle).setItems(arrayOf("Ver ficha", "Quitar de Seguir viendo")) { _, w ->
            if (w == 0) detail(if (m.kind == Kind.EPISODE) Media(Kind.SERIES, m.seriesId, m.seriesName, m.image) else m)
            else { Store.get(this).setWatched(m, s.watched); refresh() }
        }.show()
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val account = Xtream.load(this)
        if (account == null) { startActivity(Intent(this, LoginActivity::class.java)); finish(); return }
        b = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.tileLive.setOnClickListener { open(Section.LIVE) }
        b.tileMovies.setOnClickListener { open(Section.MOVIES) }
        b.tileSeries.setOnClickListener { open(Section.SERIES) }
        b.settings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        b.continueList.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        b.continueList.adapter = adapter
        if (Store.get(this).hasPending()) {
            DownloadService.start(this)
            if (savedInstanceState == null) Downloads.askMetered(this)
        }
        if (savedInstanceState == null) {
            val app = applicationContext
            thread { try { Xtream.refreshMaxConnections(app, account) } catch (e: Exception) { } }
            Updater.check(this, manual = false)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::b.isInitialized) refresh()
    }

    private fun refresh() {
        val list = Store.get(this).continueWatching()
        adapter.set(list.map { it.first }, list.associate { it.first.id to it.second }) { m, s ->
            if (m.kind == Kind.EPISODE) m.name else "Quedan ${clock(s.dur - s.pos)}"
        }
        b.continueTitle.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        b.subtitle.text = if (Net.online(this)) "¿Qué te apetece ver?" else "Sin conexión: puedes ver lo que tengas en Descargas"
    }

    private fun open(s: Section) = startActivity(Intent(this, BrowseActivity::class.java).putExtra("section", s.name))
}
