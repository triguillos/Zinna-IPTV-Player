package com.triguisoft.iptvplayer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.triguisoft.iptvplayer.databinding.ActivitySettingsBinding

/** Idiomas por defecto. "" = sin preferencia (audio) o desactivados (subtítulos). */
object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("ajustes", Context.MODE_PRIVATE)
    fun audio(c: Context) = p(c).getString("audio", "es")!!
    fun subs(c: Context) = p(c).getString("subs", "")!!
    /** Segundos de descanso entre descargas, de 10 en 10. */
    fun gap(c: Context) = p(c).getInt("descanso", 10)
    fun setGap(c: Context, s: Int) = p(c).edit().putInt("descanso", s.coerceIn(10, 300)).apply()
    fun parallel(c: Context) = p(c).getBoolean("simultaneas", false)
    fun setParallel(c: Context, on: Boolean) = p(c).edit().putBoolean("simultaneas", on).apply()
    fun set(c: Context, k: String, v: String) = p(c).edit().putString(k, v).apply()

    val names = mapOf("es" to "Español", "en" to "Inglés", "fr" to "Francés", "it" to "Italiano", "de" to "Alemán", "pt" to "Portugués")
    /** Códigos para VLC. */
    val codes = mapOf("es" to "spa,es", "en" to "eng,en", "fr" to "fre,fra,fr", "it" to "ita,it", "de" to "ger,deu,de", "pt" to "por,pt")
    private val words = mapOf(
        "es" to "spanish|español|espanol|castellano|castilian|spa|esp|es|cast",
        "en" to "english|inglés|ingles|eng|en", "fr" to "french|français|francés|fre|fra|fr",
        "it" to "italian|italiano|ita|it", "de" to "german|deutsch|alemán|ger|deu|de", "pt" to "portuguese|português|portugués|por|pt"
    ).mapValues { Regex("(?<![\\p{L}])(${it.value})(?![\\p{L}])", RegexOption.IGNORE_CASE) }

    /** Puntuación de una pista para un idioma; 0 = no es de ese idioma. */
    fun score(name: String, lang: String): Int {
        if (words[lang]?.containsMatchIn(name) != true) return 0
        var n = 10
        if (Regex("castellano|castilian|españa|spain", RegexOption.IGNORE_CASE).containsMatchIn(name)) n += 2
        if (Regex("latin", RegexOption.IGNORE_CASE).containsMatchIn(name)) n -= 2
        if (Regex("descri|comment|comentario|\\bAD\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)) n -= 5
        return n
    }
}

class SettingsActivity : AppCompatActivity() {
    private lateinit var b: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.back.setOnClickListener { finish() }
        b.audio.setOnClickListener { choose("Audio por defecto", "audio", Prefs.audio(this), "El que venga en el vídeo") }
        b.subs.setOnClickListener { choose("Subtítulos por defecto", "subs", Prefs.subs(this), "Desactivados") }
        b.gapLess.setOnClickListener { Prefs.setGap(this, Prefs.gap(this) - 10); applyDownloads() }
        b.gapMore.setOnClickListener { Prefs.setGap(this, Prefs.gap(this) + 10); applyDownloads() }
        b.parallel.setOnClickListener {
            if (Prefs.parallel(this)) { Prefs.setParallel(this, false); applyDownloads() }
            else dialog().setTitle("¿Activar las descargas simultáneas?")
                .setMessage("Muchos servicios de IPTV solo permiten una conexión a la vez. Descargar varias cosas al mismo tiempo puede suponer riesgo de baneo.\n\n¿Quieres activarlas?")
                .setPositiveButton("Sí") { _, _ -> Prefs.setParallel(this, true); applyDownloads() }
                .setNegativeButton("No", null).show()
        }
        b.space.setOnClickListener { deleteAll() }
        b.update.setOnClickListener { Updater.check(this) }
        b.account.setOnClickListener { startActivity(Intent(this, LoginActivity::class.java)) }
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun applyDownloads() { DownloadService.settingsChanged(this); refresh() }

    private fun refresh() {
        val parallel = Prefs.parallel(this)
        val gap = Prefs.gap(this)
        b.parallelSwitch.isChecked = parallel
        b.parallelValue.text = if (parallel) "Activadas, hasta 3 a la vez. Riesgo de baneo en muchos servicios." else "Desactivadas: se descarga de una en una, por orden"
        b.gap.alpha = if (parallel) 0.4f else 1f
        b.gapLess.isEnabled = !parallel && gap > 10
        b.gapMore.isEnabled = !parallel && gap < 300
        b.gapValue.text = when {
            parallel -> "No se aplica con las descargas simultáneas"
            gap < 60 -> "$gap segundos"
            else -> "${gap / 60} min" + if (gap % 60 > 0) " ${gap % 60} s" else ""
        }
        val store = Store.get(this)
        b.audioValue.text = Prefs.names[Prefs.audio(this)] ?: "El que venga en el vídeo"
        b.subsValue.text = Prefs.names[Prefs.subs(this)] ?: "Desactivados"
        b.spaceValue.text = "Ocupado: ${size(store.usedBytes())}  ·  Libre: ${size(store.freeBytes())}  ·  Toca para borrar todo"
        b.updateValue.text = "Versión instalada: ${BuildConfig.VERSION_NAME}"
        b.accountValue.text = Xtream.load(this)?.user ?: "Sin cuenta"
    }

    private fun choose(title: String, key: String, current: String, none: String) {
        val keys = if (key == "subs") listOf("") + Prefs.names.keys else Prefs.names.keys.toList() + ""
        dialog().setTitle(title).setSingleChoiceItems(keys.map { Prefs.names[it] ?: none }.toTypedArray(), keys.indexOf(current)) { d, w ->
            Prefs.set(this, key, keys[w]); d.dismiss(); refresh()
        }.setNegativeButton("Cancelar", null).show()
    }

    private fun deleteAll() {
        val store = Store.get(this)
        val all = store.allDownloads()
        if (all.isEmpty()) { toast("No hay nada descargado"); return }
        Downloads.confirm(this, "¿Borrar todas las descargas?", "${all.size} elementos, ${size(store.usedBytes())}.", "Borrar todo", "Conservar") {
            all.forEach { store.removeDownload(it.first) }; refresh()
        }
    }
}
