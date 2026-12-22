package com.triguisoft.iptvplayer

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.media.MediaMetadataRetriever
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.concurrent.thread

/**
 * Lista de espera de descargas, por orden de petición y solo con WiFi. Retoma por donde iba si se corta.
 * De una en una, con un descanso entre ellas, salvo que se activen las simultáneas en Configuración.
 */
class DownloadService : Service() {
    companion object {
        private const val CHANNEL = "descargas"
        private const val NOTE = 1
        private val lock = Object()
        /** Se está viendo algo por internet: ninguna descarga usa la conexión, ni siquiera con las simultáneas activadas. */
        @Volatile var holdForPlayer = false
            private set
        private val connections = java.util.Collections.synchronizedSet(HashSet<HttpURLConnection>())
        private var lastEnd = -60_000L // cuándo se cerró la última conexión de descarga

        /** El reproductor avisa al empezar y al dejar de ver algo por internet. */
        fun playerOnline(c: Context, on: Boolean) {
            if (holdForPlayer == on) return
            synchronized(lock) {
                holdForPlayer = on
                if (!on) nextAt = maxOf(nextAt, now() + maxOf(gapMs(c), 10_000)) // también se descansa después del vídeo
                lock.notifyAll()
            }
            // Cierra ya las conexiones abiertas, aunque estén atascadas esperando datos
            if (on) { val open = synchronized(connections) { connections.toList() }; thread { open.forEach { try { it.disconnect() } catch (e: Exception) { } } } }
        }

        /** Milisegundos que debe esperar un vídeo para no pisar una descarga recién cerrada; null si aún se está cerrando. */
        fun playerWait(): Long? = synchronized(lock) { if (active.isNotEmpty()) null else maxOf(0L, lastEnd + 10_000 - now()) }

        private const val MAX_PARALLEL = 3
        private val active = HashSet<String>() // descargas en marcha
        private val failures = HashMap<String, Int>()
        private val notices = HashMap<String, Int>()
        /** Hasta este momento (reloj del sistema) no se abre otra conexión. */
        @Volatile private var nextAt = 0L
        val transferring get() = synchronized(lock) { active.isNotEmpty() }

        private fun now() = SystemClock.elapsedRealtime()
        private fun gapMs(c: Context) = if (Prefs.parallel(c)) 0L else Prefs.gap(c) * 1000L

        /** Por qué espera lo que está en cola. */
        fun waitReason(c: Context): String {
            val left = nextAt - now()
            return when {
                !Net.canDownload(c) -> "esperando WiFi"
                holdForPlayer -> "en pausa mientras ves un vídeo"
                transferring -> "esperando su turno"
                left > 0 -> "siguiente en ${left / 1000 + 1} s"
                else -> ""
            }
        }

        fun settingsChanged(c: Context) {
            nextAt = minOf(nextAt, now() + gapMs(c))
            if (Store.get(c).hasPending()) start(c)
            synchronized(lock) { lock.notifyAll() }
        }

        fun start(c: Context) {
            try { ContextCompat.startForegroundService(c, Intent(c, DownloadService::class.java)) } catch (e: Exception) { }
        }
    }

    private class Paused : Exception()
    private class Removed : Exception()
    private class Fatal(msg: String) : Exception(msg)
    /** El proveedor ha mandado su vídeo de aviso (demasiadas conexiones) en lugar del contenido. */
    private class Notice : Exception()

    private lateinit var store: Store
    private var alive = 0 // hilos de descarga de este servicio
    private val progress = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Int>>()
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
            while (alive < limit()) { alive++; thread(name = "descargas") { loop() } }
            lock.notifyAll()
        }
        return START_STICKY
    }

    private fun limit() = if (Prefs.parallel(this)) MAX_PARALLEL else 1
    /** Si se han desactivado las simultáneas, los hilos que sobran se retiran. */
    private fun retire() = synchronized(lock) { if (alive > limit()) { alive--; true } else false }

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

    private fun showProgress() {
        val p = progress.values.toList()
        when {
            p.isEmpty() -> {}
            p.size == 1 -> show(p[0].first + if (p[0].second >= 0) " · ${p[0].second} %" else "", p[0].second)
            else -> show("${p.size} descargas en marcha", p.sumOf { maxOf(0, it.second) } / p.size)
        }
    }

    private fun loop() {
        val power = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iptv:descargas")
        @Suppress("DEPRECATION")
        val wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iptv:descargas")
        while (!destroyed) {
            if (retire()) return
            val job = synchronized(lock) {
                store.queued().firstOrNull { key(it) !in active }.also {
                    if (it == null && --alive == 0) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf(lastStart)
                    }
                }
            } ?: return
            val quiet = synchronized(lock) { active.isEmpty() } // con otra en marcha, el aviso muestra su progreso
            if (holdForPlayer) { if (quiet) show("En pausa mientras ves un vídeo"); pause(8_000); continue }
            if (!Net.canDownload(this)) {
                if (quiet) show(if (Net.wifi(this)) "En pausa: este WiFi parece un móvil compartiendo datos" else "Esperando a tener WiFi")
                pause(8_000); continue
            }
            val k = key(job)
            // El descanso y la reserva se miran juntos, para que nunca se cuele una segunda conexión
            val left = synchronized(lock) {
                val l = nextAt - now()
                when { holdForPlayer -> -1L; l > 0 -> l; active.size >= limit() -> 1000L; active.add(k) -> 0L; else -> -1L }
            }
            if (left < 0) continue
            if (left > 0) { if (quiet) show("Siguiente descarga en ${left / 1000 + 1} s"); power.acquire(5000); pause(minOf(left, 1000)); continue }

            power.acquire(6 * 3600_000L); wifi.acquire()
            val before = store.partFile(job).length()
            var wait = gapMs(this)
            var leaving = false
            try {
                store.setDl(job, Dl.RUNNING)
                download(job) { retire().also { leaving = it } }
                failures.remove(k); notices.remove(k)
            } catch (e: Paused) {
                store.advance(job, store.partFile(job).length(), store.state(job).total, Dl.QUEUED)
                wait = minOf(wait, 10_000)
            } catch (e: Removed) {
                store.partFile(job).delete()
            } catch (e: Exception) {
                if (holdForPlayer) { // la ha cerrado el reproductor, no es un fallo
                    store.advance(job, store.partFile(job).length(), store.state(job).total, Dl.QUEUED)
                    continue
                }
                android.util.Log.w("descargas", "fallo: ${e.javaClass.simpleName} en ${e.stackTrace.firstOrNull { "iptvplayer" in it.className }?.lineNumber}")
                val now = store.partFile(job).length()
                val total = store.state(job).total
                val (n, max) = synchronized(lock) {
                    if (e is Notice) (notices[k] ?: 0).plus(1).also { notices[k] = it } to 3
                    else (if (now > before) 1 else (failures[k] ?: 0) + 1).also { failures[k] = it } to 6
                }
                if (e is Fatal || n >= max) {
                    store.advance(job, now, total, Dl.ERROR, when (e) {
                        is Fatal -> e.message!!
                        is Notice -> "El proveedor ha enviado un aviso en vez del vídeo: cree que hay demasiadas conexiones. Espera un rato y toca para reintentar."
                        else -> "No se pudo descargar. Toca para reintentar."
                    })
                    synchronized(lock) { failures.remove(k); notices.remove(k) }
                    if (e is Notice) wait = maxOf(wait, 60_000)
                } else {
                    store.advance(job, now, total, Dl.QUEUED)
                    wait = if (e is Notice) maxOf(wait, 60_000L * n) else maxOf(3000L * n, minOf(wait, 10_000))
                }
            } finally {
                progress.remove(k)
                synchronized(lock) { nextAt = maxOf(nextAt, now() + wait); lastEnd = now(); active.remove(k); lock.notifyAll() }
                if (power.isHeld) power.release()
                if (wifi.isHeld) wifi.release()
            }
            if (leaving) return
        }
    }

    private fun key(m: Media) = "${m.kind}${m.id}"

    private fun request(url: URL, from: Long): HttpURLConnection {
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", "VLC/3.0.20 LibVLC/3.0.20")
        c.setRequestProperty("Accept-Encoding", "identity")
        // Sin esto, la conexión queda abierta unos minutos tras acabar y el proveedor la cuenta como otro dispositivo
        c.setRequestProperty("Connection", "close")
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        connections.add(c)
        try {
            if (holdForPlayer) throw Paused()
            c.responseCode
        } catch (e: Exception) { close(c); throw e }
        return c
    }

    private fun close(c: HttpURLConnection) { connections.remove(c); c.disconnect() }

    private fun connect(start: String, from: Long): HttpURLConnection {
        var url = URL(start)
        repeat(6) {
            // Android puede reutilizar una conexión que el servidor ya cerró: en ese caso se repite una vez
            val c = try { request(url, from) } catch (e: SocketTimeoutException) { throw e } catch (e: IOException) { request(url, from) }
            if (c.responseCode !in 300..399) return c
            url = URL(url, c.getHeaderField("Location") ?: throw Exception("redirección vacía"))
            close(c)
        }
        throw Exception("demasiadas redirecciones")
    }

    private fun download(m: Media, retire: () -> Boolean) {
        val account = Xtream.load(this) ?: throw Fatal("Falta la cuenta")
        val part = store.partFile(m)
        var have = part.length()
        var c = connect(Xtream.url(account, m), have)
        try {
            val known = store.state(m).total
            if (have > 0 && c.responseCode == 416) {
                if (known == have) { finish(m, have); return }
                close(c); part.delete(); have = 0
                c = connect(Xtream.url(account, m), 0)
            }
            val code = c.responseCode
            if (code == 404) throw Fatal("El proveedor ya no tiene este contenido")
            if (code != 200 && code != 206) throw Exception("código $code")
            if (c.contentType?.startsWith("text/") == true) throw Exception("respuesta no válida")
            val resuming = code == 206 && have > 0 &&
                c.getHeaderField("Content-Range")?.contains("bytes $have-") == true
            if (code == 206 && have > 0 && !resuming) { part.delete(); throw Exception("el servidor no retoma bien") }
            val left = c.contentLengthLong
            val total = if (left >= 0) (if (resuming) have else 0) + left else 0L
            if (have > 0 && known > 0 && total != known) {
                // Otro tamaño: uno de los dos es el vídeo de aviso. Si lo guardado es mucho, se conserva salvo que se repita.
                if (have < 30_000_000 || (notices[key(m)] ?: 0) >= 1) { part.delete(); store.advance(m, 0, 0) }
                throw Notice()
            }
            if (!resuming) have = 0
            if (total > 0 && left + 300_000_000 > store.freeBytes())
                throw Fatal("No hay espacio: faltan ${size(left + 300_000_000 - store.freeBytes())}. Borra algo y toca para reintentar.")
            if (!store.advance(m, have, total)) throw Removed()
            progress[key(m)] = m.fullTitle to -1
            showProgress()

            var got = have
            var tick = 0L
            try { FileOutputStream(part, resuming).use { out ->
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
                            if (destroyed || holdForPlayer || !Net.canDownload(this) || retire()) throw Paused()
                            if (store.freeBytes() < 100_000_000) throw Fatal("La tablet se ha quedado sin espacio")
                            progress[key(m)] = m.fullTitle to if (total > 0) (got * 100 / total).toInt() else -1
                            showProgress()
                        }
                    }
                }
            } } catch (e: IOException) {
                // Tras un corte brusco los últimos bytes pueden haber llegado mal: se repetirá el final
                RandomAccessFile(part, "rw").use { it.setLength(maxOf(0L, it.length() - 256 * 1024)) }
                throw e
            }
            if (total > 0 && got != total) throw Exception("se cortó")
            if (got < 1000) { part.delete(); throw Exception("archivo vacío") }
            if (isNotice(account, m, part)) { part.delete(); throw Notice() }
            finish(m, got)
        } finally {
            close(c)
        }
    }

    /** ¿Es el vídeo corto de aviso del proveedor? Solo se sospecha de archivos pequeños que duran mucho menos de lo debido. */
    private fun isNotice(a: Account, m: Media, f: File): Boolean {
        if (f.length() > 80_000_000) return false
        val expected = Xtream.expectedSeconds(this, a, m)
        val r = MediaMetadataRetriever()
        val real = try {
            r.setDataSource(f.path)
            (r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0) / 1000
        } catch (e: Exception) { 0L } finally { try { r.release() } catch (e: Exception) { } }
        return when {
            real > 0 && expected > 0 -> real < expected / 2
            real > 0 -> real < 60
            else -> expected >= 300 && f.length() < expected * 12_000
        }
    }

    private fun finish(m: Media, bytes: Long) {
        val f = store.file(m)
        f.delete()
        if (!store.partFile(m).renameTo(f)) throw Fatal("No se pudo guardar el archivo")
        if (!store.advance(m, bytes, bytes, Dl.DONE)) { f.delete(); throw Removed() }
    }
}
