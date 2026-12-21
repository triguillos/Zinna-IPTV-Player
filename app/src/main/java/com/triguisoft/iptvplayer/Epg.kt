package com.triguisoft.iptvplayer

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Programación de los canales, si el proveedor la ofrece. */
object Epg {
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val cache = ConcurrentHashMap<Long, Pair<Long, List<Program>>>()
    private val hour get() = SimpleDateFormat("HH:mm", Locale("es", "ES"))

    private fun cached(id: Long) = cache[id]?.takeIf { System.currentTimeMillis() - it.first < 20 * 60_000 }
        ?.second?.filter { it.end > System.currentTimeMillis() }

    fun line(p: List<Program>): String {
        val now = System.currentTimeMillis()
        val cur = p.firstOrNull { it.start <= now }
        val next = p.firstOrNull { it.start > now }
        return listOfNotNull(cur?.let { "Ahora: ${it.title} (hasta ${hour.format(Date(it.end))})" },
            next?.let { "${hour.format(Date(it.start))} ${it.title}" }).joinToString("  ·  ")
    }

    /** Escribe "Ahora: …" en la fila; espera un poco para no pedir nada al desplazarse rápido. */
    fun bind(a: Account, channel: Long, view: TextView) {
        view.tag = channel
        cached(channel)?.let { view.text = line(it); return }
        view.text = ""
        main.postDelayed({
            if (view.tag != channel || !view.isAttachedToWindow) return@postDelayed
            pool.execute {
                if (view.tag != channel) return@execute
                val p = try { Xtream.guide(a, channel, 4) } catch (e: Exception) { return@execute }
                cache[channel] = System.currentTimeMillis() to p
                main.post { if (view.tag == channel) view.text = line(p) }
            }
        }, 400)
    }

    fun showGuide(act: Activity, a: Account, channel: Media) {
        val wait = act.dialog().setMessage("Cargando programación…").show()
        thread {
            val p = try { Xtream.guide(a, channel.id, 40) } catch (e: Exception) { null }
            act.runOnUiThread {
                if (act.isDestroyed || !wait.isShowing) return@runOnUiThread
                wait.dismiss()
                val day = SimpleDateFormat("EEE", Locale("es", "ES"))
                val today = day.format(Date())
                val b = act.dialog().setTitle(channel.name).setNegativeButton("Cerrar", null)
                    .setPositiveButton("Ver canal") { _, _ -> act.play(channel) }
                when {
                    p == null -> b.setMessage("No se pudo cargar la programación.")
                    p.isEmpty() -> b.setMessage("Tu proveedor no ofrece programación para este canal.")
                    else -> b.setItems(p.map {
                        val d = day.format(Date(it.start))
                        "${if (d != today) "$d " else ""}${hour.format(Date(it.start))} – ${hour.format(Date(it.end))}   ${it.title}"
                    }.toTypedArray(), null)
                }
                b.show()
            }
        }
    }
}
