package com.triguisoft.iptvplayer

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Busca versiones nuevas publicadas en GitHub y las instala. */
object Updater {
    private class Release(val version: String, val notes: String, val url: String, val bytes: Long)

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10000; readTimeout = 30000
        setRequestProperty("User-Agent", "IPTVPlayer")
    }

    private fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(i) { 0 }) - (y.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }

    private fun latest(): Release? {
        val c = open("${BuildConfig.UPDATE_API}/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
        val o = try {
            if (c.responseCode == 404) return null // aún no hay versiones publicadas
            JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
        val assets = o.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name").endsWith(".apk"))
                return Release(o.getString("tag_name").removePrefix("v"), o.optString("body"), a.getString("browser_download_url"), a.getLong("size"))
        }
        return null
    }

    fun check(act: Activity, manual: Boolean) {
        thread {
            val r = try { Result.success(latest()) } catch (e: Exception) { Result.failure(e) }
            act.runOnUiThread {
                if (act.isDestroyed || act.isFinishing) return@runOnUiThread
                val rel = r.getOrNull()
                when {
                    r.isFailure -> if (manual) act.toast("No se pudo comprobar. Revisa la conexión.")
                    rel == null || !newer(rel.version, BuildConfig.VERSION_NAME) -> if (manual) act.toast("Ya tienes la última versión")
                    else -> act.dialog().setTitle("Hay una versión nueva: ${rel.version}")
                        .setMessage((rel.notes.trim() + "\n\nTamaño: ${size(rel.bytes)}" +
                            if (Net.metered(act)) "\n\nOjo: esta conexión parece gastar datos del móvil." else "").trim())
                        .setPositiveButton("Actualizar") { _, _ -> start(act, rel) }
                        .setNegativeButton("Más tarde", null).show()
                }
            }
        }
    }

    private fun start(act: Activity, rel: Release) {
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            act.dialog().setTitle("Falta un permiso")
                .setMessage("Para actualizarse, la app necesita que actives «Permitir de esta fuente». Solo hay que hacerlo una vez. Después vuelve y pulsa Actualizar.")
                .setPositiveButton("Abrir ajustes") { _, _ ->
                    try {
                        act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")))
                    } catch (e: Exception) { act.toast("Actívalo en Ajustes, dentro de Instalar aplicaciones desconocidas") }
                    ask(act, rel)
                }.setNegativeButton("Cancelar", null).show()
            return
        }
        val msg = act.dialog().setTitle("Actualizando").setMessage("Descargando…").setCancelable(false).show()
        val app = act.applicationContext
        thread {
            val f = File(app.cacheDir, "actualizacion.apk")
            try {
                val c = open(rel.url)
                try {
                    if (c.responseCode != 200) throw Exception()
                    var got = 0L; var shownP = -1
                    c.inputStream.use { i -> f.outputStream().use { o ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = i.read(buf); if (n < 0) break
                            o.write(buf, 0, n); got += n
                            val p = (got * 100 / rel.bytes.coerceAtLeast(1)).toInt()
                            if (p != shownP) { shownP = p; act.runOnUiThread { msg.setMessage("Descargando… $p %") } }
                        }
                    } }
                    if (got != rel.bytes) throw Exception()
                } finally { c.disconnect() }
                val info = app.packageManager.getPackageArchiveInfo(f.path, 0)
                if (info?.packageName != app.packageName) throw Exception()
                act.runOnUiThread { msg.setMessage("Instalando. La app se cerrará: vuelve a abrirla en unos segundos.") }
                Thread.sleep(1500)
                install(app, f)
                // Si Android pide confirmación, su ventana aparece encima
                Thread.sleep(6000)
                act.runOnUiThread { if (!act.isDestroyed) msg.dismiss() }
            } catch (e: Exception) {
                act.runOnUiThread { if (!act.isDestroyed) { msg.dismiss(); act.toast("No se pudo descargar la actualización. Inténtalo más tarde.") } }
            } finally { f.delete() }
        }
    }

    private fun ask(act: Activity, rel: Release) {
        act.dialog().setTitle("Actualizar a la versión ${rel.version}").setPositiveButton("Actualizar") { _, _ -> start(act, rel) }
            .setNegativeButton("Más tarde", null).show()
    }

    private fun install(c: Context, f: File) {
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(c.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app", 0, f.length()).use { out -> f.inputStream().use { it.copyTo(out, 1 shl 17) }; s.fsync(out) }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            s.commit(PendingIntent.getBroadcast(c, id, Intent(c, InstallReceiver::class.java), flags).intentSender)
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> c.toast("No se pudo instalar la actualización")
        }
    }
}
