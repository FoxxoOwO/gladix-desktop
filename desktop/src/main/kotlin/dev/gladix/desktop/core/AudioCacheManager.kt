package dev.gladix.desktop.core

import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages caching of decrypted audio streams on disk with LRU eviction
 * based on user-configured maximum cache size in MB.
 */
class AudioCacheManager(
    private val client: DeezerClient,
    private val settings: PrefsSettings,
    private val scope: CoroutineScope,
    /** Where the cached audio lives; overridable so tests stay off the real cache. */
    cacheDirectory: File = AppPaths.cache
) {
    private val dir = cacheDirectory.apply { mkdirs() }

    /** In-memory track of cached files: trackId -> File */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    val cacheDir: File get() = dir

    /** Configured max size in bytes. 0 means caching is disabled. */
    val maxSizeBytes: Long
        get() {
            val mb = settings.getInt(PrefsSettings.KEY_CACHE_SIZE_MB) ?: PrefsSettings.DEFAULT_CACHE_SIZE_MB
            return (mb.coerceAtLeast(0).toLong()) * 1024L * 1024L
        }

    /** Returns currently used cache size in bytes. */
    fun currentSizeBytes(): Long {
        return dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".part") }?.sumOf { it.length() } ?: 0L
    }

    private fun cacheKey(trackId: String): String {
        val quality = settings.getStringOrDefault(PrefsSettings.KEY_QUALITY, PrefsSettings.QUALITY_FLAC)
        return "${safeFileStem(trackId)}_$quality"
    }

    /** Clears all cached files, sparing active in-flight `.part` files. */
    fun clear() {
        dir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".part")) {
                val stem = file.name.removeSuffix(".part")
                if (inFlight.contains(stem)) return@forEach
            }
            runCatching { file.delete() }
        }
    }

    /** Total size of the files currently in the cache, in bytes. */
    fun currentSizeBytesUnfiltered(): Long =
        dir.listFiles()?.sumOf { it.length() } ?: 0L

    /**
     * Preloads track into disk cache in the background so future playback
     * or queue transitions are instantaneous.
     */
    fun preload(track: Track) {
        if (maxSizeBytes <= 0) return
        if (getCached(track.id) != null) return
        val key = cacheKey(track.id)
        if (!inFlight.add(key)) return

        scope.launch(Dispatchers.IO) {
            val partFile = File(dir, "$key.part")
            try {
                client.openStream(track).use { stream ->
                    partFile.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
                if (partFile.length() > 1024) {
                    val ext = detectExtension(partFile)
                    val targetFile = File(dir, "$key.$ext")
                    Files.move(partFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    targetFile.setLastModified(System.currentTimeMillis())
                    evictIfNeeded()
                } else {
                    partFile.delete()
                }
            } catch (e: Exception) {
                runCatching { partFile.delete() }
            } finally {
                inFlight.remove(key)
            }
        }
    }

    /**
     * Checks if track is cached and complete. If so, updates lastModified and returns the file.
     */
    fun getCached(trackId: String): File? {
        if (maxSizeBytes <= 0) return null
        val key = cacheKey(trackId)
        val candidates = dir.listFiles { _, name -> name.startsWith("$key.") && !name.endsWith(".part") }
        val file = candidates?.firstOrNull()?.takeIf { it.exists() && it.length() > 0 } ?: return null
        // Update access time for LRU
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    /**
     * Opens stream for track. If cached, opens local file.
     * Otherwise streams from network while spooling into cache (if enabled).
     */
    suspend fun openStream(track: Track): InputStream {
        val cached = getCached(track.id)
        if (cached != null) {
            return cached.inputStream().buffered(64 * 1024)
        }

        val originalStream = client.openStream(track)
        if (maxSizeBytes <= 0) {
            return originalStream.buffered(64 * 1024)
        }

        // Return a tee-ing stream that writes to cache file in background or during read
        return wrapTeeStream(cacheKey(track.id), originalStream).buffered(64 * 1024)
    }

    internal fun wrapTeeStream(key: String, upstream: InputStream): InputStream {
        if (!inFlight.add(key)) {
            // Already caching this track in another stream
            return upstream
        }

        val partFile = File(dir, "$key.part")
        val outStream = runCatching { partFile.outputStream() }.getOrNull()
        if (outStream == null) {
            inFlight.remove(key)
            return upstream
        }

        return object : InputStream() {
            private var bytesWritten = 0L
            private var writeFailed = false
            private var completed = false
            private var closed = false
            private var finalizing = false

            override fun read(): Int {
                val b = upstream.read()
                if (b >= 0) {
                    if (!writeFailed) {
                        try {
                            outStream.write(b)
                            bytesWritten++
                        } catch (e: Exception) {
                            writeFailed = true
                            closeOutQuietly()
                        }
                    }
                } else if (!completed) {
                    completed = true
                    finalizeCache()
                }
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = upstream.read(b, off, len)
                if (n > 0) {
                    if (!writeFailed) {
                        try {
                            outStream.write(b, off, n)
                            bytesWritten += n
                        } catch (e: Exception) {
                            writeFailed = true
                            closeOutQuietly()
                        }
                    }
                } else if (n < 0 && !completed) {
                    completed = true
                    finalizeCache()
                }
                return n
            }

            override fun close() {
                if (closed) return
                closed = true
                try {
                    upstream.close()
                } finally {
                    closeOutQuietly()
                    if (!finalizing) {
                        inFlight.remove(key)
                    }
                    if (!completed || writeFailed) {
                        // Incomplete or failed stream read, discard part file
                        runCatching { partFile.delete() }
                    }
                }
            }

            private fun closeOutQuietly() {
                runCatching { outStream.flush() }
                runCatching { outStream.close() }
            }

            private fun finalizeCache() {
                closeOutQuietly()
                if (!writeFailed && bytesWritten > 1024) { // Only keep if non-trivial audio was read
                    finalizing = true
                    scope.launch(Dispatchers.IO) {
                        try {
                            val ext = detectExtension(partFile)
                            val targetFile = File(dir, "$key.$ext")
                            Files.move(
                                partFile.toPath(),
                                targetFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            targetFile.setLastModified(System.currentTimeMillis())
                            evictIfNeeded()
                        } catch (e: Exception) {
                            runCatching { partFile.delete() }
                        } finally {
                            inFlight.remove(key)
                        }
                    }
                } else {
                    inFlight.remove(key)
                    runCatching { partFile.delete() }
                }
            }
        }
    }

    private fun detectExtension(file: File): String {
        val header = ByteArray(4)
        runCatching { file.inputStream().use { it.read(header) } }
        return when {
            header.size >= 4 && header[0] == 'f'.code.toByte() && header[1] == 'L'.code.toByte() &&
                    header[2] == 'a'.code.toByte() && header[3] == 'C'.code.toByte() -> "flac"

            header.size >= 3 && header[0] == 'I'.code.toByte() &&
                    header[1] == 'D'.code.toByte() && header[2] == '3'.code.toByte() -> "mp3"

            header.size >= 2 && header[0] == 'R'.code.toByte() && header[1] == 'I'.code.toByte() -> "wav"
            else -> "mp3"
        }
    }

    /**
     * Evicts oldest accessed files if cache exceeds [maxSizeBytes].
     */
    fun evictIfNeeded() {
        val limit = maxSizeBytes
        if (limit <= 0) {
            clear()
            return
        }

        val files = dir.listFiles { _, name -> !name.endsWith(".part") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= limit) return

        // Sort by last modified ascending (oldest first)
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= limit) break
            val length = f.length()
            if (f.delete()) {
                total -= length
            }
        }
    }
}
