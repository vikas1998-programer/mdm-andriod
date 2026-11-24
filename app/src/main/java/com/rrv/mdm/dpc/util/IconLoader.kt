package com.rrv.mdm.dpc.util

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Minimal remote icon loader for launcher tiles (AND-004): http(s) only, memory-cached, loaded off the main
 * thread. The view is tagged with the requested URL so a recycled tile never shows another app's icon.
 */
object IconLoader {
    private const val CACHE_ENTRIES = 64
    private const val MAX_ICON_BYTES = 512 * 1024L

    private val cache = LruCache<String, Bitmap>(CACHE_ENTRIES)
    private val executor = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun load(url: String?, target: ImageView, fallbackRes: Int) {
        target.tag = url
        if (url.isNullOrBlank() || !(url.startsWith("http://") || url.startsWith("https://"))) {
            target.setImageResource(fallbackRes)
            return
        }
        cache.get(url)?.let { target.setImageBitmap(it); return }
        target.setImageResource(fallbackRes)
        executor.execute {
            val bitmap = fetch(url) ?: return@execute
            cache.put(url, bitmap)
            main.post { if (target.tag == url) target.setImageBitmap(bitmap) }
        }
    }

    private fun fetch(url: String): Bitmap? = try {
        client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            val body = resp.body
            if (!resp.isSuccessful || body == null || body.contentLength() > MAX_ICON_BYTES) null
            else BitmapFactory.decodeStream(body.byteStream())
        }
    } catch (_: Exception) {
        null
    }
}
