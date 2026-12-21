package com.triguisoft.iptvplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Carátulas y logos, con copia en la tablet para que se vean también sin red. */
object ImageLoader {
    private val pool = Executors.newFixedThreadPool(6)
    private val main = Handler(Looper.getMainLooper())
    private val failed = ConcurrentHashMap<String, Long>()
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun load(url: String, view: ImageView, targetWidth: Int) {
        view.tag = url
        view.setImageDrawable(null)
        if (!url.startsWith("http")) return
        val key = "$targetWidth|$url"
        cache.get(key)?.let { view.setImageBitmap(it); return }
        if (System.currentTimeMillis() - (failed[url] ?: 0) < 60_000) return
        val ctx = view.context.applicationContext
        pool.execute {
            if (view.tag != url) return@execute // ya se ha pasado de largo al desplazarse
            val bmp = try { decode(bytes(ctx, url), targetWidth) } catch (e: Exception) { null }
            if (bmp == null) { failed[url] = System.currentTimeMillis(); return@execute }
            cache.put(key, bmp)
            main.post { if (view.tag == url) view.setImageBitmap(bmp) }
        }
    }

    private fun bytes(ctx: Context, url: String): ByteArray {
        val dir = File(ctx.cacheDir, "img").apply { mkdirs() }
        val f = File(dir, "${Integer.toHexString(url.hashCode())}_${url.length}")
        if (f.exists()) return f.readBytes()
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "IPTVPlayer/1.0")
        val b = try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() }
        val tmp = File.createTempFile("img", null, dir)
        tmp.writeBytes(b); tmp.renameTo(f)
        return b
    }

    private fun decode(bytes: ByteArray, targetWidth: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / (sample * 2) >= targetWidth) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}
