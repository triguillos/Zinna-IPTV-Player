package com.triguisoft.iptvplayer

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Descarga de una en una, solo con WiFi, y retoma por donde iba si se corta. */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "descargas"
        private const val NOTE = 1
        private val lock = Object()
        /** El reproductor lo activa si el proveedor solo admite una conexión a la vez. */
        @Volatile var holdForPlayer = false
            set(v) { field = v; synchronized(lock) { lock.notifyAll() } }
        @Volatile var transferring = false
            private set

        fun start(c: Context) {
            try { ContextCompat.startForegroundService(c, Intent(c, DownloadService::class.java)) } catch (e: Exception) { }
        }
    }

    private class Paused : Exception()
    private class Removed : Exception()
    private class Fatal(msg: String) : Exception(msg)

    private lateinit var store: Store
    private var worker: Thread? = null
    private var lastStart = 0
    @Volatile private var destroyed = false
    private val net = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) { synchronized(lock) { lock.notifyAll() } }
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = Store.get(this)
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Descargas", NotificationManager.IMPORTANCE_LOW))
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(net)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try { startForeground(NOTE, note("Preparando descarga…", -1)) } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        synchronized(lock) {
            lastStart = startId
            if (worker == null) worker = thread(name = "descargas") { loop() }
            lock.notifyAll()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        synchronized(lock) { lock.notifyAll() }
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(net)
        super.onDestroy()
    }

    private fun note(text: String, percent: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_download)
            .setContentTitle(getString(R.string.app_name)).setContentText(text).setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true)
            .apply { if (percent >= 0) setProgress(100, percent, false) }.build()
    }
    private fun show(text: String, percent: Int = -1) =
        getSystemService(NotificationManager::class.java).notify(NOTE, note(text, percent))

    private fun pause(ms: Long) = synchronized(lock) { if (!destroyed) lock.wait(ms) }

    private fun loop() {
        val power = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iptv:descargas")
        @Suppress("DEPRECATION")
        val wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iptv:descargas")
        var failures = 0
        var failing: Long = -1
        while (!destroyed) {
            val job = synchronized(lock) {
                store.nextQueued().also {
                    if (it == null) {
                        worker = null
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(lastStart)
                    }
                }
            } ?: return
            if (job.id != failing) { failing = job.id; failures = 0 }
            if (holdForPlayer) { show("En pausa mientras ves un vídeo"); pause(8_000); continue }
            if (!Net.canDownload(this)) {
                show(if (Net.wifi(this)) "En pausa: este WiFi parece un móvil compartiendo datos" else "Esperando a tener WiFi")
                pause(8_000); continue
            }
            power.acquire(6 * 3600_000L); wifi.acquire()
            transferring = true
            val before = store.partFile(job).length()
            var wait = 0L
            try {
                store.setDl(job, Dl.RUNNING)
                download(job)
            } catch (e: Paused) {
                store.advance(job, store.partFile(job).length(), store.state(job).total, Dl.QUEUED)
            } catch (e: Removed) {
                store.partFile(job).delete()
            } catch (e: Exception) {
                val now = store.partFile(job).length()
                failures = if (now > before) 1 else failures + 1
                val total = store.state(job).total
                if (e is Fatal || failures >= 6) {
                    val msg = if (e is Fatal) e.message!! else "No se pudo descargar. Toca para reintentar."
                    store.advance(job, now, total, Dl.ERROR, msg)
                } else {
                    store.advance(job, now, total, Dl.QUEUED)
                    wait = 3000L * failures
                }
            } finally {
                transferring = false
                if (power.isHeld) power.release()
                if (wifi.isHeld) wifi.release()
            }
            if (wait > 0) { show("Conexión inestable, reintentando…"); pause(wait) }
        }
    }

    private fun connect(start: String, from: Long): HttpURLConnection {
        var url = URL(start)
        repeat(6) {
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "VLC/3.0.20 LibVLC/3.0.20")
            c.setRequestProperty("Accept-Encoding", "identity")
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
            if (c.responseCode !in 300..399) return c
            url = URL(url, c.getHeaderField("Location") ?: throw Exception("redirección vacía"))
            c.disconnect()
        }
        throw Exception("demasiadas redirecciones")
    }

    private fun download(m: Media) {
        val account = Xtream.load(this) ?: throw Fatal("Falta la cuenta")
        val part = store.partFile(m)
        // Tras un corte brusco los últimos bytes pueden haber llegado mal: se repite el final
        if (part.length() > 0) RandomAccessFile(part, "rw").use { it.setLength(maxOf(0L, it.length() - 256 * 1024)) }
        var have = part.length()
        var c = connect(Xtream.url(account, m), have)
        try {
            val known = store.state(m).total
            if (have > 0 && c.responseCode == 416) {
                if (known == have) { finish(m, have); return }
                c.disconnect(); part.delete(); have = 0
                c = connect(Xtream.url(account, m), 0)
            }
            val code = c.responseCode
            if (code == 404) throw Fatal("El proveedor ya no tiene este contenido")
            if (code != 200 && code != 206) throw Exception("código $code")
            if (c.contentType?.startsWith("text/") == true) throw Exception("respuesta no válida")
            val resuming = code == 206 && have > 0 &&
                c.getHeaderField("Content-Range")?.contains("bytes $have-") == true
            if (code == 206 && have > 0 && !resuming) { part.delete(); throw Exception("el servidor no retoma bien") }
            if (!resuming) have = 0
            val left = c.contentLengthLong
            val total = if (left >= 0) have + left else 0L
            if (resuming && known > 0 && total != known) { part.delete(); throw Exception("el archivo ha cambiado") }
            if (total > 0 && left + 300_000_000 > store.freeBytes())
                throw Fatal("No hay espacio: faltan ${size(left + 300_000_000 - store.freeBytes())}. Borra algo y toca para reintentar.")
            if (!store.advance(m, have, total)) throw Removed()

            var got = have
            var tick = 0L
            FileOutputStream(part, resuming).use { out ->
                c.inputStream.use { input ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        got += n
                        val now = System.currentTimeMillis()
                        if (now - tick > 700) {
                            tick = now
                            if (!store.advance(m, got, total)) throw Removed()
                            if (destroyed || holdForPlayer || !Net.canDownload(this)) throw Paused()
                            if (store.freeBytes() < 100_000_000) throw Fatal("La tablet se ha quedado sin espacio")
                            val p = if (total > 0) (got * 100 / total).toInt() else -1
                            show("${m.fullTitle}${if (p >= 0) " · $p %" else ""}", p)
                        }
                    }
                }
            }
            if (total > 0 && got != total) throw Exception("se cortó")
            if (got < 1000) { part.delete(); throw Exception("archivo vacío") }
            finish(m, got)
        } finally {
            c.disconnect()
        }
    }

    private fun finish(m: Media, bytes: Long) {
        val f = store.file(m)
        f.delete()
        if (!store.partFile(m).renameTo(f)) throw Fatal("No se pudo guardar el archivo")
        if (!store.advance(m, bytes, bytes, Dl.DONE)) { f.delete(); throw Removed() }
    }
}
