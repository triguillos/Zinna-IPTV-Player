package com.triguisoft.iptvplayer

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.*
import android.util.Rational
import android.view.View
import android.view.WindowManager
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import com.triguisoft.iptvplayer.databinding.ActivityPlayerBinding
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.io.File
import java.lang.ref.WeakReference
import org.videolan.libvlc.Media as VlcMedia

class PlayerActivity : AppCompatActivity() {
    companion object {
        private var current: WeakReference<PlayerActivity>? = null
        private const val TOGGLE = "com.triguisoft.iptvplayer.TOGGLE"
    }

    private lateinit var b: ActivityPlayerBinding
    private lateinit var libVlc: LibVLC
    private lateinit var player: MediaPlayer
    private lateinit var store: Store
    private lateinit var media: Media
    private var account: Account? = null
    private var local: File? = null
    private val vod get() = media.kind != Kind.LIVE

    private var seeking = false
    private var position = 0L
    private var length = 0L
    private var resumeAt = 0L
    private var lastSave = 0L
    private var ended = false       // ha llegado al final y se están haciendo las preguntas
    private var askWhenBack = false // terminó en la ventana flotante: se pregunta al volver
    private var audioPicked = false
    private var subsPicked = false
    private var started = false
    private var onlineOk = false
    private var openDialog: AlertDialog? = null

    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable { b.overlay.visibility = View.GONE; b.controls.visibility = View.GONE }
    private val tracks = Runnable { applyLanguages() }
    private val begin = Runnable { begin() }
    private val toggle = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) = togglePlay() }
    private val inPip get() = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode
    private val pipOk get() = Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current?.get()?.let { if (it !== this) it.finish() } // cierra la ventana flotante anterior
        current = WeakReference(this)
        b = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(b.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        store = Store.get(this)
        account = Xtream.load(this)

        b.back.setOnClickListener { leave() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) { override fun handleOnBackPressed() = leave() })
        b.audio.setOnClickListener { chooseAudio() }
        b.subs.setOnClickListener { chooseSubtitles() }
        b.pip.visibility = if (pipOk) View.VISIBLE else View.GONE
        b.pip.setOnClickListener { goPip() }
        b.touch.setOnClickListener { if (b.overlay.visibility == View.VISIBLE) hideOverlay.run() else showOverlay() }
        b.playpause.setOnClickListener { togglePlay(); showOverlay() }
        b.back10.setOnClickListener { jump(-10_000) }
        b.fwd30.setOnClickListener { jump(30_000) }
        b.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (fromUser) b.time.text = "${clock(p * 1000L)} / ${clock(length)}"
            }
            override fun onStartTrackingTouch(s: SeekBar) { seeking = true; handler.removeCallbacks(hideOverlay) }
            override fun onStopTrackingTouch(s: SeekBar) { seeking = false; player.time = s.progress * 1000L; showOverlay() }
        })
        ContextCompat.registerReceiver(this, toggle, IntentFilter(TOGGLE), ContextCompat.RECEIVER_NOT_EXPORTED)

        libVlc = LibVLC(this, arrayListOf("--network-caching=2000", "--http-reconnect"))
        player = MediaPlayer(libVlc)
        player.setEventListener { onEvent(it) }

        val m = savedInstanceState?.getSerializable("media") as? Media ?: intent.media()
        prepare(m, restart = savedInstanceState == null && intent.getBooleanExtra("restart", false))
    }

    override fun onSaveInstanceState(o: Bundle) { super.onSaveInstanceState(o); o.putSerializable("media", media) }

    /** Deja listo un contenido, sin arrancarlo todavía. */
    private fun prepare(m: Media, restart: Boolean) {
        media = m
        Pending.clear(this)
        local = if (vod) store.localFile(m) else null
        val s = store.state(m)
        resumeAt = if (vod && !restart && s.resumable) s.pos else 0L
        position = resumeAt; length = 0; lastSave = 0
        onlineOk = false; ended = false; askWhenBack = false; audioPicked = false; subsPicked = false
        b.title.text = m.fullTitle
        b.seek.progress = 0
        b.epg.visibility = View.GONE
        account?.let { a -> if (!vod) { b.epg.visibility = View.VISIBLE; b.epg.post { Epg.bind(a, m.id, b.epg) } } }
        if (resumeAt > 0) toast("Continuando desde ${clock(resumeAt)}")
    }

    override fun onStart() {
        super.onStart()
        started = true
        Pending.clear(this)
        player.attachViews(b.video, null, false, false)
        if (!ended) start()
    }

    private fun start() {
        val a = account
        if (local == null && a == null) { finish(); return }
        if (local == null && !onlineOk && store.state(media).dl == Dl.DONE) {
            // Consta como descargado pero el archivo no está: nunca se pasa a internet sin preguntar
            openDialog = dialog().setTitle("No encuentro la descarga").setMessage("El archivo ya no está en la tablet. ¿Quieres verlo por internet? Gastará datos.")
                .setPositiveButton("Ver por internet") { _, _ -> onlineOk = true; store.removeDownload(media); start() }
                .setNegativeButton("Cancelar") { _, _ -> finish() }.setCancelable(false).show()
            return
        }
        info("Conectando…")
        // Nunca dos conexiones a la vez: la descarga cede el sitio al vídeo
        DownloadService.playerOnline(this, local == null)
        handler.removeCallbacks(begin)
        handler.post(begin)
        showOverlay()
    }

    private fun begin() {
        if (!started) return
        if (local == null) {
            // Si había una descarga en marcha, se espera a que cierre y un poco más, para que el proveedor no vea dos dispositivos
            val wait = DownloadService.playerWait()
            if (wait == null || wait > 0) {
                info("Pausando la descarga para no usar dos conexiones" + if (wait != null) "\nEl vídeo empieza en ${wait / 1000 + 1} s" else "…")
                handler.postDelayed(begin, 500)
                return
            }
            info("Conectando…")
        }
        val f = local
        val v = if (f != null) VlcMedia(libVlc, f.path) else VlcMedia(libVlc, Uri.parse(Xtream.url(account!!, media)))
        v.setHWDecoderEnabled(true, false)
        v.addOption(":network-caching=2000")
        Prefs.codes[Prefs.audio(this)]?.let { v.addOption(":audio-language=$it") }
        v.addOption(":sub-language=${Prefs.codes[Prefs.subs(this)] ?: "none"}")
        if (vod && resumeAt > 0) v.addOption(":start-time=${resumeAt / 1000}")
        player.media = v
        v.release()
        player.play()
    }

    override fun onStop() {
        super.onStop()
        started = false
        handler.removeCallbacks(begin)
        save(force = true)
        // Se ha salido en los créditos sin pasar por la pregunta (botón de inicio, ventana flotante cerrada…): se hará al volver a la app
        if (vod && !ended && inCredits()) {
            if (local != null) Pending.set(this, media) else if (nearEnd()) store.progress(media, position, length, true)
        }
        resumeAt = position
        player.stop()
        player.detachViews()
        DownloadService.playerOnline(this, false)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (current?.get() === this) current = null
        openDialog?.dismiss()
        if (!::player.isInitialized) return
        unregisterReceiver(toggle)
        handler.removeCallbacksAndMessages(null)
        player.release()
        libVlc.release()
    }

    private fun onEvent(e: MediaPlayer.Event) {
        when (e.type) {
            MediaPlayer.Event.Playing -> { b.info.visibility = View.GONE; playIcon(true); postTracks() }
            MediaPlayer.Event.Paused -> playIcon(false)
            MediaPlayer.Event.Buffering -> if (e.buffering < 100f) info("Cargando… ${e.buffering.toInt()}%") else b.info.visibility = View.GONE
            MediaPlayer.Event.LengthChanged -> { length = e.lengthChanged; b.seek.max = (length / 1000).toInt() }
            MediaPlayer.Event.TimeChanged -> {
                position = e.timeChanged
                if (!seeking) {
                    b.seek.progress = (position / 1000).toInt()
                    b.time.text = "${clock(position)} / ${clock(length)}"
                }
                save(force = false)
            }
            MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESSelected ->
                if (e.esChangedType == IMedia.Track.Type.Audio || e.esChangedType == IMedia.Track.Type.Text) postTracks()
            MediaPlayer.Event.EncounteredError -> failed("No se pudo reproducir")
            MediaPlayer.Event.EndReached -> when {
                !vod -> failed("La emisión se ha cortado")
                nearEnd() -> finished()
                else -> { save(force = true); failed("La conexión se ha cortado") }
            }
        }
    }

    private fun info(t: String) { b.info.text = t; b.info.visibility = View.VISIBLE; b.info.setOnClickListener(null); b.info.isClickable = false }
    private fun failed(t: String) {
        info("$t\nToca aquí para reintentar")
        resumeAt = position
        b.info.setOnClickListener { start() }
    }

    /** Terminado de verdad, y no un corte de red a mitad: quedan los créditos o menos. */
    private fun nearEnd(): Boolean =
        if (length > 0) position >= length * 0.94 || length - position < 15_000 else position > 60_000

    /** Quedan los créditos, más o menos: últimos 2 minutos y medio de un episodio u 8 de una película. */
    private fun inCredits(): Boolean {
        if (length <= 0) return false
        val margin = if (media.kind == Kind.MOVIE) maxOf(8 * 60_000L, length * 7 / 100) else maxOf(150_000L, length * 6 / 100)
        return length - position <= minOf(margin, length / 5)
    }

    private fun save(force: Boolean) {
        if (!vod || ended || position < 5000) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSave < 5000) return
        lastSave = now
        store.progress(media, position, length, length > 0 && length - position < 15_000)
    }

    // ---- Al terminar

    private fun leave() {
        if (vod && !ended && inCredits()) { player.pause(); finished(early = length - position > 15_000) } else finish()
    }

    /** early: se ha cerrado durante los créditos, así que cabe la posibilidad de que no haya terminado. */
    private fun finished(early: Boolean = false) {
        if (ended) return
        store.progress(media, position, length, !early)
        ended = true
        b.info.visibility = View.GONE
        if (inPip) { askWhenBack = true; info("Fin") } else askDelete(early)
    }

    private fun askDelete(early: Boolean = false) {
        val f = local
        if (f == null || !f.exists()) { askNext(early); return }
        openDialog = dialog().setTitle("¿Eliminar la descarga?")
            .setMessage((if (early) "Quedaban ${clock(length - position)} de «${media.fullTitle}»." else "Ya has terminado de ver «${media.fullTitle}».") +
                "\nSi la eliminas, liberas ${size(f.length())}.")
            .setPositiveButton("Eliminar") { _, _ -> player.stop(); store.setWatched(media, true); store.removeDownload(media); askNext() }
            .setNegativeButton("Conservar") { _, _ -> store.setWatched(media, true); askNext() }
            .apply { if (early) setNeutralButton("Aún no he terminado") { _, _ -> finish() } }
            .setCancelable(false).show()
    }

    private fun askNext(early: Boolean = false) {
        val n = nextEpisode()
        val d = dialog().setCancelable(false)
        if (early) d.setNeutralButton("Aún no he terminado") { _, _ -> finish() }
        openDialog = when {
            n != null -> d.setTitle("¿Ver el siguiente episodio?")
                .setMessage(n.name + if (store.localFile(n) != null) "\n\nEstá descargado: no gasta datos." else "\n\nNo está descargado: se verá por internet.")
                .setPositiveButton("Ver siguiente") { _, _ -> store.setWatched(media, true); prepare(n, restart = true); start() }
                .setNegativeButton("Ahora no") { _, _ -> store.setWatched(media, true); finish() }.show()
            early -> d.setTitle("¿Has terminado de verlo?").setMessage("Quedaban ${clock(length - position)} de «${media.fullTitle}».")
                .setPositiveButton("Sí, marcar como visto") { _, _ -> store.setWatched(media, true); finish() }.show()
            else -> { finish(); return }
        }
    }

    private fun nextEpisode(): Media? {
        if (media.kind != Kind.EPISODE) return null
        val a = account ?: return null
        val series = Media(Kind.SERIES, media.seriesId, media.seriesName, media.image)
        val list = Xtream.cachedInfo(this, a, series)?.episodes?.takeIf { it.isNotEmpty() }
            ?: store.downloadedEpisodes(media.seriesId).map { it.first }
        val n = list.firstOrNull { it.season > media.season || (it.season == media.season && it.num > media.num) } ?: return null
        return if (store.localFile(n) != null || Net.online(this)) n else null
    }

    // ---- Controles

    private fun togglePlay() { if (player.isPlaying) player.pause() else if (!ended) player.play() }

    private fun playIcon(playing: Boolean) {
        b.playpause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        if (Build.VERSION.SDK_INT >= 26 && inPip) setPictureInPictureParams(pipParams(playing))
    }

    private fun jump(ms: Long) {
        var t = maxOf(0, position + ms)
        if (length > 0 && t > length - 1000) t = length - 1000
        player.time = t
        showOverlay()
    }

    private fun showOverlay() {
        if (inPip) return
        b.overlay.visibility = View.VISIBLE
        b.controls.visibility = if (vod) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideOverlay)
        handler.postDelayed(hideOverlay, 5000)
    }

    // ---- Ventana flotante

    @RequiresApi(26)
    private fun pipParams(playing: Boolean): PictureInPictureParams {
        val i = PendingIntent.getBroadcast(this, 0, Intent(TOGGLE).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val label = if (playing) "Pausa" else "Seguir"
        val icon = Icon.createWithResource(this, if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        return PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
            .setActions(listOf(RemoteAction(icon, label, label, i))).build()
    }

    private fun goPip() {
        if (Build.VERSION.SDK_INT < 26 || !pipOk) return
        try { enterPictureInPictureMode(pipParams(player.isPlaying)) } catch (e: Exception) { }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (player.isPlaying && !ended && !isFinishing) goPip()
    }

    override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) {
        super.onPictureInPictureModeChanged(pip, c)
        if (pip) { openDialog?.dismiss(); hideOverlay.run(); return }
        if (lifecycle.currentState == Lifecycle.State.CREATED) { finish(); return } // se cerró la ventana flotante
        if (askWhenBack) { askWhenBack = false; b.info.visibility = View.GONE; askDelete() } else showOverlay()
    }

    // ---- Audio y subtítulos

    private fun postTracks() { handler.removeCallbacks(tracks); handler.postDelayed(tracks, 200) }

    /** Aplica el idioma por defecto, salvo que se haya elegido otro a mano en este vídeo. */
    private fun applyLanguages() {
        fun best(list: Array<MediaPlayer.TrackDescription>?, lang: String) =
            list?.filter { it.id != -1 }?.map { it to Prefs.score(it.name ?: "", lang) }?.filter { it.second > 0 }?.maxByOrNull { it.second }?.first
        if (!audioPicked) best(player.audioTracks, Prefs.audio(this))?.let { if (it.id != player.audioTrack) player.audioTrack = it.id }
        if (!subsPicked) {
            val want = best(player.spuTracks, Prefs.subs(this))?.id ?: -1
            if (player.spuTrack != want) player.spuTrack = want
        }
    }

    private fun chooseSubtitles() {
        val list = player.spuTracks
        if (list.isNullOrEmpty()) { dialog().setMessage("Este contenido no trae subtítulos.").setPositiveButton("Vale", null).show(); return }
        // VLC incluye la opción "Disable" (id -1); la mostramos en español
        val names = list.map { if (it.id == -1) "Sin subtítulos" else it.name }.toTypedArray()
        openDialog = dialog().setTitle("Subtítulos").setSingleChoiceItems(names, list.indexOfFirst { it.id == player.spuTrack }) { d, w ->
            subsPicked = true; player.spuTrack = list[w].id; d.dismiss()
        }.show()
    }

    private fun chooseAudio() {
        val list = player.audioTracks
        if (list.isNullOrEmpty()) { dialog().setMessage("No hay pistas de audio.").setPositiveButton("Vale", null).show(); return }
        val names = list.map { if (it.id == -1) "Silenciar" else it.name }.toTypedArray()
        openDialog = dialog().setTitle("Pista de audio").setSingleChoiceItems(names, list.indexOfFirst { it.id == player.audioTrack }) { d, w ->
            audioPicked = true; player.audioTrack = list[w].id; d.dismiss()
        }.show()
    }
}
