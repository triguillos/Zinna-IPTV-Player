package com.triguisoft.iptvplayer

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder

fun Context.toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
fun Context.dialog() = MaterialAlertDialogBuilder(this)
fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

fun Context.play(m: Media, restart: Boolean = false) =
    startActivity(Intent(this, PlayerActivity::class.java).putExtra("media", m).putExtra("restart", restart))
fun Context.detail(m: Media) = startActivity(Intent(this, DetailActivity::class.java).putExtra("media", m))

@Suppress("DEPRECATION")
fun Intent.media() = getSerializableExtra("media") as Media

/** Descarga vista casi hasta el final sin haber podido preguntar si se borra. */
object Pending {
    private fun p(c: Context) = c.getSharedPreferences("pendiente", Context.MODE_PRIVATE)
    fun set(c: Context, m: Media) = p(c).edit().putString("kind", m.kind.name).putLong("id", m.id).apply()
    fun clear(c: Context) = p(c).edit().clear().apply()

    fun ask(a: Activity) {
        val store = Store.get(a)
        val m = store.find(p(a).getString("kind", null) ?: return, p(a).getLong("id", 0))
        clear(a)
        val s = store.state(m ?: return)
        if (store.localFile(m) == null) return
        a.dialog().setTitle("¿Eliminar la descarga?")
            .setMessage("Dejaste «${m.fullTitle}» casi al final, a falta de ${clock(s.dur - s.pos)}.\nSi la eliminas, liberas ${size(s.bytes)}.")
            .setPositiveButton("Eliminar") { _, _ -> store.setWatched(m, true); store.removeDownload(m); (a as? MainActivity)?.refresh() }
            .setNegativeButton("Conservar") { _, _ -> store.setWatched(m, true); (a as? MainActivity)?.refresh() }
            .setNeutralButton("Aún no he terminado", null).setCancelable(false).show()
    }
}

object Downloads {
    fun add(a: Activity, items: List<Media>) {
        val store = Store.get(a)
        val n = items.count { store.enqueue(it) }
        if (n == 0) { a.toast("Ya está descargado o en cola"); return }
        if (Build.VERSION.SDK_INT >= 33 && a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 9)
        DownloadService.start(a)
        val what = if (n == 1) "Descarga añadida" else "$n descargas añadidas"
        val low = store.freeBytes() < LOW_SPACE
        if (askMetered(a)) return
        a.toast(when {
            !Net.wifi(a) -> "$what. Empezará cuando haya WiFi."
            low -> "$what. Queda poco espacio: ${size(store.freeBytes())} libres."
            else -> what
        })
    }

    /** Si el WiFi parece un móvil compartiendo datos, pregunta antes de gastar nada. */
    fun askMetered(a: Activity): Boolean {
        if (!Net.wifi(a) || Net.canDownload(a)) return false
        a.dialog().setTitle("¿Descargar con este WiFi?")
            .setMessage("Parece un móvil compartiendo sus datos. Si descargas ahora, puedes gastar los datos del móvil.")
            .setPositiveButton("Esperar a otro WiFi", null)
            .setNegativeButton("Descargar igualmente") { _, _ -> Net.allowMetered(a); DownloadService.start(a) }.show()
        return true
    }

    /** Lo que hace el botón según el estado: descargar, reintentar, cancelar o borrar. */
    fun tap(a: Activity, m: Media, s: State, done: () -> Unit) {
        when (s.dl) {
            Dl.NONE, Dl.ERROR -> { add(a, listOf(m)); done() }
            Dl.QUEUED, Dl.RUNNING -> confirm(a, "¿Cancelar la descarga?", m.fullTitle, "Cancelar descarga", "Seguir descargando") {
                Store.get(a).removeDownload(m); done()
            }
            Dl.DONE -> confirm(a, "¿Borrar la descarga?", "${m.fullTitle}\nSe liberarán ${size(s.bytes)}.", "Borrar", "Conservar") {
                Store.get(a).removeDownload(m); done()
            }
        }
    }

    fun confirm(a: Activity, title: String, msg: String, yes: String, no: String, action: () -> Unit) {
        a.dialog().setTitle(title).setMessage(msg).setPositiveButton(yes) { _, _ -> action() }.setNegativeButton(no, null).show()
    }

    fun label(c: Context, s: State) = when (s.dl) {
        Dl.NONE -> ""
        Dl.QUEUED -> (if (s.bytes > 0) "En pausa · ${s.dlPercent} %" else "En cola") +
            DownloadService.waitReason(c).let { if (it.isEmpty()) "" else " · $it" }
        Dl.RUNNING -> "Descargando ${s.dlPercent} %"
        Dl.DONE -> "Descargado · ${size(s.bytes)}"
        Dl.ERROR -> s.error
    }
}
