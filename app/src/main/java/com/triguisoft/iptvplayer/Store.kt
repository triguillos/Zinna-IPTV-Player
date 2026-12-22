package com.triguisoft.iptvplayer

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

enum class Dl { NONE, QUEUED, RUNNING, DONE, ERROR }

class State(
    val fav: Boolean, val pos: Long, val dur: Long, val watched: Boolean, val seenAt: Long,
    val dl: Dl, val bytes: Long, val total: Long, val error: String
) {
    /** Empezado y sin terminar. */
    val resumable get() = !watched && pos > 20_000
    val percent get() = if (dur > 0) (pos * 100 / dur).toInt().coerceIn(0, 100) else 0
    val dlPercent get() = if (total > 0) (bytes * 100 / total).toInt() else 0
    companion object { val EMPTY = State(false, 0, 0, false, 0, Dl.NONE, 0, 0, "") }
}

/** Lo que la app recuerda en la tablet: favoritos, vistos, minuto y descargas. */
class Store private constructor(private val ctx: Context) : SQLiteOpenHelper(ctx, "iptv.db", null, 1) {
    companion object {
        @Volatile private var inst: Store? = null
        fun get(c: Context) = inst ?: synchronized(this) { inst ?: Store(c.applicationContext).also { inst = it } }
        private const val COLS = "kind,id,name,image,ext,series_id,series_name,season,num,fav_at,pos,dur,watched,seen_at,dl,bytes,total,error"
    }

    private val acct get() = Xtream.load(ctx)?.key ?: ""

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE media(acct TEXT, kind TEXT, id INTEGER, name TEXT, image TEXT, ext TEXT,
            series_id INTEGER, series_name TEXT, season INTEGER, num INTEGER,
            fav_at INTEGER DEFAULT 0, pos INTEGER DEFAULT 0, dur INTEGER DEFAULT 0, watched INTEGER DEFAULT 0,
            seen_at INTEGER DEFAULT 0, dl INTEGER DEFAULT 0, dl_at INTEGER DEFAULT 0, bytes INTEGER DEFAULT 0,
            total INTEGER DEFAULT 0, error TEXT DEFAULT '', PRIMARY KEY(acct, kind, id))""")
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

    private fun update(m: Media, v: ContentValues) {
        val db = writableDatabase
        val meta = ContentValues().apply {
            put("acct", acct); put("kind", m.kind.name); put("id", m.id); put("name", m.name); put("image", m.image)
            put("ext", m.ext); put("series_id", m.seriesId); put("series_name", m.seriesName)
            put("season", m.season); put("num", m.num)
        }
        db.insertWithOnConflict("media", null, meta, SQLiteDatabase.CONFLICT_IGNORE)
        db.update("media", v, "acct=? AND kind=? AND id=?", arrayOf(acct, m.kind.name, m.id.toString()))
    }

    private fun values(vararg p: Pair<String, Any>) = ContentValues().apply {
        p.forEach { (k, v) -> when (v) { is Long -> put(k, v); is Int -> put(k, v); else -> put(k, v.toString()) } }
    }

    private fun media(c: Cursor) = Media(Kind.valueOf(c.getString(0)), c.getLong(1), c.getString(2), c.getString(3),
        c.getString(4), "", c.getLong(5), c.getString(6), c.getInt(7), c.getInt(8))
    private fun state(c: Cursor) = State(c.getLong(9) > 0, c.getLong(10), c.getLong(11), c.getInt(12) == 1, c.getLong(13),
        Dl.values()[c.getInt(14)], c.getLong(15), c.getLong(16), c.getString(17))

    private fun query(where: String, args: List<Any> = emptyList(), tail: String = ""): List<Pair<Media, State>> =
        readableDatabase.rawQuery("SELECT $COLS FROM media WHERE acct=? AND $where $tail",
            (listOf(acct) + args.map { it.toString() }).toTypedArray()).use { c ->
            ArrayList<Pair<Media, State>>().apply { while (c.moveToNext()) add(media(c) to state(c)) }
        }

    fun state(m: Media) = query("kind=? AND id=?", listOf(m.kind.name, m.id)).firstOrNull()?.second ?: State.EMPTY
    fun states(kind: Kind): Map<Long, State> = query("kind=?", listOf(kind.name)).associate { it.first.id to it.second }
    fun episodeStates(seriesId: Long): Map<Long, State> =
        query("kind='EPISODE' AND series_id=?", listOf(seriesId)).associate { it.first.id to it.second }

    fun setFav(m: Media, on: Boolean) = update(m, values("fav_at" to if (on) System.currentTimeMillis() else 0L))
    fun favorites(kind: Kind) = query("kind=? AND fav_at>0", listOf(kind.name), "ORDER BY fav_at DESC").map { it.first }
    fun recents(kind: Kind) = query("kind=? AND seen_at>0", listOf(kind.name), "ORDER BY seen_at DESC LIMIT 100").map { it.first }

    fun progress(m: Media, pos: Long, dur: Long, finished: Boolean) {
        val now = System.currentTimeMillis()
        val v = values("seen_at" to now, "dur" to dur, "pos" to if (finished) 0L else pos)
        if (finished) v.put("watched", 1)
        // Al volver a ver algo ya visto se conserva la marca hasta que se avanza un poco
        else if (pos > 60_000) v.put("watched", 0)
        update(m, v)
        if (m.kind == Kind.EPISODE) update(Media(Kind.SERIES, m.seriesId, m.seriesName, m.image), values("seen_at" to now))
    }

    fun setWatched(m: Media, on: Boolean) = update(m, values("watched" to if (on) 1 else 0, "pos" to 0L))

    fun lastEpisode(seriesId: Long) =
        query("kind='EPISODE' AND series_id=? AND seen_at>0", listOf(seriesId), "ORDER BY seen_at DESC LIMIT 1").firstOrNull()

    /** Películas y episodios a medias, para la pantalla de inicio (uno por serie). */
    fun continueWatching(): List<Pair<Media, State>> =
        query("kind IN ('MOVIE','EPISODE') AND seen_at>0", emptyList(), "ORDER BY seen_at DESC LIMIT 200")
            .distinctBy { if (it.first.kind == Kind.EPISODE) "s${it.first.seriesId}" else "m${it.first.id}" }
            .filter { it.second.resumable }.take(20)

    // ---- Descargas

    /** Memoria interna de la app: no depende del servicio de archivos compartidos de Android. */
    val dir: File get() = File(ctx.filesDir, "descargas").apply { mkdirs() }
    fun file(m: Media) = File(dir, "${Integer.toHexString(acct.hashCode())}_${m.kind}_${m.id}.${m.ext.ifEmpty { "mp4" }.filter { it.isLetterOrDigit() }}")
    fun partFile(m: Media) = File(file(m).path + ".part")

    /** Archivo descargado y completo, si lo hay. */
    fun localFile(m: Media): File? = if (state(m).dl == Dl.DONE) file(m).takeIf { it.exists() } else null

    /** Pone en cola. No hace nada si ya está descargado o en marcha. */
    fun enqueue(m: Media): Boolean {
        val s = state(m).dl
        if (s == Dl.QUEUED || s == Dl.RUNNING || (s == Dl.DONE && file(m).exists())) return false
        update(m, values("dl" to Dl.QUEUED.ordinal, "dl_at" to System.currentTimeMillis(), "error" to ""))
        return true
    }

    fun removeDownload(m: Media) {
        update(m, values("dl" to 0, "bytes" to 0L, "total" to 0L, "error" to ""))
        file(m).delete(); partFile(m).delete()
    }

    /** En orden de petición: lo primero que se pide es lo primero que se descarga. */
    fun queued(): List<Media> = query("dl IN (1,2)", emptyList(), "ORDER BY dl_at, season, num").map { it.first }
    fun hasPending() = queued().isNotEmpty()
    fun find(kind: String, id: Long) = query("kind=? AND id=?", listOf(kind, id)).firstOrNull()?.first
    fun setDl(m: Media, s: Dl, error: String = "") = update(m, values("dl" to s.ordinal, "error" to error))

    /** Cambia el estado solo si la descarga sigue en marcha; false si se ha borrado mientras tanto. */
    fun advance(m: Media, bytes: Long, total: Long, to: Dl = Dl.RUNNING, error: String = ""): Boolean =
        writableDatabase.update("media", values("bytes" to bytes, "total" to total, "dl" to to.ordinal, "error" to error),
            "acct=? AND kind=? AND id=? AND dl=2", arrayOf(acct, m.kind.name, m.id.toString())) > 0

    /** Lo descargado o en cola. En series, una entrada por serie. */
    fun downloads(kind: Kind): List<Media> =
        if (kind == Kind.SERIES) query("kind='EPISODE' AND dl>0", emptyList(), "ORDER BY dl_at DESC").map { it.first }
            .distinctBy { it.seriesId }.map { Media(Kind.SERIES, it.seriesId, it.seriesName, it.image) }
        else query("kind=? AND dl>0", listOf(kind.name), "ORDER BY dl_at DESC").map { it.first }

    fun downloadedEpisodes(seriesId: Long): List<Pair<Media, State>> =
        query("kind='EPISODE' AND series_id=? AND dl>0", listOf(seriesId), "ORDER BY season, num")

    fun allDownloads() = query("dl>0")
    fun usedBytes() = dir.listFiles()?.sumOf { it.length() } ?: 0L
    fun freeBytes() = dir.usableSpace
}

const val LOW_SPACE = 3_000_000_000L

fun size(b: Long): String = when {
    b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
    b >= 1_000_000 -> "%d MB".format(b / 1_000_000)
    else -> "%d KB".format(b / 1000)
}
fun clock(ms: Long): String {
    if (ms <= 0) return "0:00"
    val s = ms / 1000
    val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}
