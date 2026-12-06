package dev.gladix.desktop.core

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.brahmkshatriya.echo.common.models.ImageHolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.jetbrains.skia.Image
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Minimal image loader: okhttp download + skia decode + in-memory LRU cache.
 * Deliberately dependency free so the app stays portable.
 */
object Images {

    private val client by lazy {
        Http.client.newBuilder()
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private const val MAX_ENTRIES = 200
    private const val MAX_CACHE_BYTES = 128L * 1024L * 1024L
    private const val MISSING_TTL_MS = 5 * 60 * 1000L
    private const val MAX_MISSING_ENTRIES = 500

    private val cache = LinkedHashMap<String, ImageBitmap>(64, 0.75f, true)
    private var cacheBytes = 0L

    private val missing = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ImageBitmap?>>()

    fun urlOf(holder: ImageHolder?): String? = when (holder) {
        null -> null
        is ImageHolder.NetworkRequestImageHolder -> holder.request.url
        is ImageHolder.ResourceUriImageHolder -> holder.uri
        else -> null
    }

    fun headersOf(holder: ImageHolder?): Map<String, String> = when (holder) {
        is ImageHolder.NetworkRequestImageHolder -> holder.request.headers
        else -> emptyMap()
    }

    fun cached(holder: ImageHolder?): ImageBitmap? {
        val url = urlOf(holder) ?: return null
        synchronized(cache) { return cache[url] }
    }

    /**
     * Loads [holder] into memory. Returns the decoded bitmap, or null when unavailable.
     * Concurrent callers for the same url share one in-flight download.
     */
    suspend fun load(holder: ImageHolder?): ImageBitmap? {
        val url = urlOf(holder) ?: return null
        synchronized(cache) { cache[url] }?.let { return it }
        if (isMissing(url)) return null

        while (true) {
            val existing = inFlight[url]
            if (existing != null) {
                return existing.await()
            }
            val created = CompletableDeferred<ImageBitmap?>()
            if (inFlight.putIfAbsent(url, created) == null) {
                try {
                    val bytes = withContext(Dispatchers.IO) { fetch(url, headersOf(holder)) }
                    val bitmap = if (bytes == null) {
                        null
                    } else {
                        withContext(Dispatchers.Default) {
                            runCatching { Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()
                        }
                    }
                    if (bitmap == null) {
                        recordMissing(url)
                    } else {
                        putCached(url, bitmap)
                    }
                    created.complete(bitmap)
                    return bitmap
                } catch (t: Throwable) {
                    created.complete(null)
                    throw t
                } finally {
                    inFlight.remove(url, created)
                }
            }
        }
    }

    private fun estimatedBytes(bitmap: ImageBitmap): Long =
        bitmap.width.toLong() * bitmap.height.toLong() * 4L

    private fun putCached(url: String, bitmap: ImageBitmap) {
        synchronized(cache) {
            cache.remove(url)?.let { cacheBytes -= estimatedBytes(it) }
            cache[url] = bitmap
            cacheBytes += estimatedBytes(bitmap)
            val iter = cache.entries.iterator()
            while ((cache.size > MAX_ENTRIES || cacheBytes > MAX_CACHE_BYTES) && iter.hasNext()) {
                val eldest = iter.next()
                cacheBytes -= estimatedBytes(eldest.value)
                iter.remove()
            }
        }
    }

    private fun isMissing(url: String): Boolean {
        val expiresAt = missing[url] ?: return false
        if (System.currentTimeMillis() < expiresAt) return true
        missing.remove(url, expiresAt)
        return false
    }

    private fun recordMissing(url: String) {
        if (missing.size >= MAX_MISSING_ENTRIES) {
            val now = System.currentTimeMillis()
            missing.entries.removeIf { it.value <= now }
            if (missing.size >= MAX_MISSING_ENTRIES) {
                missing.clear()
            }
        }
        missing[url] = System.currentTimeMillis() + MISSING_TTL_MS
    }

    private fun fetch(url: String, headers: Map<String, String>): ByteArray? {
        if (url.startsWith("file:")) {
            return runCatching { java.io.File(java.net.URI(url)).readBytes() }.getOrNull()
        }
        if (!url.startsWith("http")) {
            return runCatching { java.io.File(url).readBytes() }.getOrNull()
        }
        return runCatching {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) null else response.body.bytes()
            }
        }.getOrNull()
    }
}