package com.triguisoft.iptvplayer

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.Serializable
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class Account(val host: String, val user: String, val pass: String) {
    val key get() = "$host|$user"
}
data class Category(val id: String, val name: String) { override fun toString() = name }
data class Program(val title: String, val start: Long, val end: Long)

enum class Kind { LIVE, MOVIE, SERIES, EPISODE }

/** Un canal, una película, una serie o un episodio. */
data class Media(
    val kind: Kind, val id: Long, val name: String, val image: String = "", val ext: String = "",
    val categoryId: String = "", val seriesId: Long = 0, val seriesName: String = "",
    val season: Int = 0, val num: Int = 0
) : Serializable {
    val fullTitle get() = if (kind == Kind.EPISODE) "$seriesName · $name" else name
}

enum class Section(val label: String, val kind: Kind, val catAction: String, val listAction: String) {
    LIVE("TV en directo", Kind.LIVE, "get_live_categories", "get_live_streams"),
    MOVIES("Películas", Kind.MOVIE, "get_vod_categories", "get_vod_streams"),
    SERIES("Series", Kind.SERIES, "get_series_categories", "get_series")
}

class SeriesInfo(val meta: String, val plot: String, val episodes: List<Media>)

object Xtream {
    private const val PREFS = "iptv"

    fun load(ctx: Context): Account? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val host = p.getString("host", null) ?: return null
        return Account(host, p.getString("user", "")!!, p.getString("pass", "")!!)
    }

    fun save(ctx: Context, a: Account) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("host", a.host).putString("user", a.user).putString("pass", a.pass)
            .remove("max_connections").apply()
    }

    /** Conexiones simultáneas que permite el proveedor (1 si no se sabe). */
    fun maxConnections(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("max_connections", 1)

    fun refreshMaxConnections(ctx: Context, a: Account) {
        val info = JSONObject(get("${a.host}/player_api.php?username=${enc(a.user)}&password=${enc(a.pass)}"))
            .optJSONObject("user_info") ?: return
        val n = info.optString("max_connections").toIntOrNull() ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("max_connections", n).apply()
    }

    /** Acepta "servidor:puerto", "http://servidor:puerto/" o incluso un enlace get.php completo. */
    fun normalizeHost(raw: String): String {
        var h = raw.trim()
        if (!h.startsWith("http://") && !h.startsWith("https://")) h = "http://$h"
        val u = URL(h)
        require(u.host.isNotEmpty())
        val port = if (u.port != -1) ":${u.port}" else ""
        return "${u.protocol}://${u.host}$port"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 90000
        c.setRequestProperty("User-Agent", "IPTVPlayer/1.0")
        try {
            if (c.responseCode != 200) throw Exception("el servidor respondió ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun api(a: Account, action: String) =
        "${a.host}/player_api.php?username=${enc(a.user)}&password=${enc(a.pass)}&action=$action"

    private fun array(text: String): JSONArray =
        if (text.trim().startsWith("[")) JSONArray(text) else JSONArray()

    private fun JSONObject.str(k: String): String =
        if (isNull(k)) "" else optString(k, "").trim().let { if (it == "null") "" else it }

    fun categories(a: Account, s: Section): List<Category> {
        val arr = array(get(api(a, s.catAction)))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Category(o.str("category_id"), o.str("category_name"))
        }
    }

    fun items(a: Account, s: Section): List<Media> {
        val arr = array(get(api(a, s.listAction)))
        val series = s == Section.SERIES
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Media(s.kind, o.optLong(if (series) "series_id" else "stream_id"), o.str("name"),
                o.str(if (series) "cover" else "stream_icon"), o.str("container_extension"), o.str("category_id"))
        }
    }

    // ---- Fichas. Se guardan en la tablet para poder verlas también sin red.

    private fun infoFile(ctx: Context, a: Account, kind: Kind, id: Long) =
        File(File(ctx.filesDir, "fichas").apply { mkdirs() }, "${Integer.toHexString(a.key.hashCode())}_${kind}_$id.json")

    fun loadInfo(ctx: Context, a: Account, m: Media) {
        val text = get(if (m.kind == Kind.SERIES) api(a, "get_series_info") + "&series_id=${m.id}"
            else api(a, "get_vod_info") + "&vod_id=${m.id}")
        JSONObject(text) // si no es una respuesta válida, falla aquí y no pisa la ficha guardada
        infoFile(ctx, a, m.kind, m.id).writeText(text)
    }

    fun cachedInfo(ctx: Context, a: Account, m: Media): SeriesInfo? {
        val f = infoFile(ctx, a, m.kind, m.id)
        if (!f.exists()) return null
        return try {
            val root = JSONObject(f.readText())
            val i = root.optJSONObject("info") ?: JSONObject()
            val meta = listOf(
                i.str("releasedate").ifEmpty { i.str("releaseDate") }.take(4), i.str("genre"),
                i.str("duration").takeIf { it.contains(":") && !it.startsWith("00:00") } ?: "",
                i.str("rating").takeIf { (it.toDoubleOrNull() ?: 0.0) > 0 }?.let { "★ $it" } ?: ""
            ).filter { it.isNotEmpty() }.joinToString("  ·  ")
            SeriesInfo(meta, i.str("plot").ifEmpty { i.str("description") },
                if (m.kind == Kind.SERIES) episodes(root, m) else emptyList())
        } catch (e: Exception) { null }
    }

    /** Duración que anuncia el proveedor, en segundos; 0 si no la da. */
    fun expectedSeconds(ctx: Context, a: Account, m: Media): Long = try {
        val owner = if (m.kind == Kind.EPISODE) Media(Kind.SERIES, m.seriesId, m.seriesName) else m
        val f = infoFile(ctx, a, owner.kind, owner.id)
        if (!f.exists()) loadInfo(ctx, a, owner)
        val root = JSONObject(f.readText())
        fun secs(i: JSONObject?): Long {
            if (i == null) return 0
            i.str("duration_secs").toDoubleOrNull()?.toLong()?.takeIf { it > 0 }?.let { return it }
            val p = i.str("duration").split(":").map { it.toLongOrNull() ?: return 0 }
            return if (p.size == 3) p[0] * 3600 + p[1] * 60 + p[2] else 0
        }
        if (m.kind != Kind.EPISODE) secs(root.optJSONObject("info")) else {
            val eps = root.opt("episodes")
            val seasons = when (eps) {
                is JSONObject -> eps.keys().asSequence().map { eps.optJSONArray(it) }.toList()
                is JSONArray -> (0 until eps.length()).map { eps.optJSONArray(it) }
                else -> emptyList()
            }
            seasons.filterNotNull().flatMap { s -> (0 until s.length()).mapNotNull { s.optJSONObject(it) } }
                .firstOrNull { it.str("id") == m.id.toString() }.let { secs(it?.optJSONObject("info")) }
        }
    } catch (e: Exception) { 0 }

    private fun episodes(root: JSONObject, series: Media): List<Media> {
        val result = ArrayList<Media>()
        fun addSeason(eps: JSONArray, seasonKey: Int) {
            for (i in 0 until eps.length()) {
                val e = eps.optJSONObject(i) ?: continue
                val id = e.str("id").toLongOrNull() ?: continue
                val season = e.optInt("season", seasonKey)
                val num = e.optInt("episode_num", i + 1)
                val title = e.str("title")
                result.add(Media(Kind.EPISODE, id, "T$season E$num" + if (title.isNotEmpty()) " · $title" else "",
                    series.image, e.str("container_extension").ifEmpty { "mp4" }, "", series.id, series.name, season, num))
            }
        }
        when (val eps = root.opt("episodes")) {
            is JSONObject -> eps.keys().forEach { k -> eps.optJSONArray(k)?.let { addSeason(it, k.toIntOrNull() ?: 0) } }
            is JSONArray -> for (i in 0 until eps.length()) eps.optJSONArray(i)?.let { addSeason(it, i + 1) }
        }
        return result.sortedWith(compareBy({ it.season }, { it.num }))
    }

    /** Programación de un canal, desde ahora. */
    fun guide(a: Account, channelId: Long, limit: Int): List<Program> {
        val text = get(api(a, "get_short_epg") + "&stream_id=$channelId&limit=$limit")
        val arr = (if (text.trim().startsWith("{")) JSONObject(text).optJSONArray("epg_listings") else null) ?: return emptyList()
        val now = System.currentTimeMillis()
        return (0 until arr.length()).mapNotNull {
            val o = arr.getJSONObject(it)
            val start = (o.str("start_timestamp").toLongOrNull() ?: return@mapNotNull null) * 1000
            val end = (o.str("stop_timestamp").toLongOrNull() ?: return@mapNotNull null) * 1000
            val raw = o.str("title")
            val title = try { String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8) } catch (e: Exception) { raw }
            Program(title.trim(), start, end)
        }.filter { it.end > now && it.title.isNotEmpty() }.sortedBy { it.start }
    }

    fun url(a: Account, m: Media): String {
        val kind = when (m.kind) { Kind.LIVE -> "live"; Kind.MOVIE -> "movie"; else -> "series" }
        val ext = if (m.kind == Kind.LIVE) "ts" else m.ext.ifEmpty { "mp4" }
        return "${a.host}/$kind/${enc(a.user)}/${enc(a.pass)}/${m.id}.$ext"
    }
}
