package dev.gladix.desktop.core

import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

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
     * Otherwise spools from network in the background into a local file so
     * pauses and brief CDN hiccups do not stall playback.
     */
    suspend fun openStream(track: Track): InputStream {
        val cached = getCached(track.id)
        if (cached != null) {
            return cached.inputStream().buffered(64 * 1024)
        }

        val originalStream = client.openStream(track)
        if (maxSizeBytes <= 0) {
            val tempFile = runCatching {
                File.createTempFile("gladix-spool-", ".part", dir)
            }.getOrNull() ?: return originalStream.buffered(64 * 1024)
            return spoolStream(
                key = null,
                partFile = tempFile,
                upstream = originalStream,
                persistOnComplete = false
            ).buffered(64 * 1024)
        }

        return wrapTeeStream(cacheKey(track.id), originalStream).buffered(64 * 1024)
    }

    internal fun wrapTeeStream(key: String, upstream: InputStream): InputStream {
        if (!inFlight.add(key)) {
            // Already caching this track in another stream
            return upstream
        }
        val partFile = File(dir, "$key.part")
        return spoolStream(
            key = key,
            partFile = partFile,
            upstream = upstream,
            persistOnComplete = true
        )
    }

    private fun spoolStream(
        key: String?,
        partFile: File,
        upstream: InputStream,
        persistOnComplete: Boolean
    ): InputStream {
        val outStream = runCatching { partFile.outputStream() }.getOrNull()
        if (outStream == null) {
            if (key != null) inFlight.remove(key)
            return upstream
        }
        val raf = runCatching { RandomAccessFile(partFile, "r") }.getOrNull()
        if (raf == null) {
            runCatching { outStream.close() }
            runCatching { partFile.delete() }
            if (key != null) inFlight.remove(key)
            return upstream
        }

        val lock = ReentrantLock()
        val dataAvailable = lock.newCondition()
        var writtenBytes = 0L
        var producerDone = false
        var producerError: Throwable? = null
        var readerClosed = false
        var cancelledByReader = false
        var finalized = false

        fun tryFinalize() {
            val shouldFinalize = lock.withLock {
                if (finalized || !producerDone || !readerClosed) {
                    false
                } else {
                    finalized = true
                    true
                }
            }
            if (!shouldFinalize) return
            try {
                if (persistOnComplete && !cancelledByReader && producerError == null && writtenBytes > 1024) {
                    val ext = detectExtension(partFile)
                    val targetFile = File(dir, "$key.$ext")
                    Files.move(
                        partFile.toPath(),
                        targetFile.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                    targetFile.setLastModified(System.currentTimeMillis())
                    evictIfNeeded()
                } else {
                    runCatching { partFile.delete() }
                }
            } catch (_: Exception) {
                runCatching { partFile.delete() }
            } finally {
                if (key != null) inFlight.remove(key)
            }
        }

        val producerJob = scope.launch(Dispatchers.IO) {
            try {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = upstream.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    outStream.write(buf, 0, read)
                    outStream.flush()
                    lock.withLock {
                        writtenBytes += read
                        dataAvailable.signalAll()
                    }
                }
            } catch (t: Throwable) {
                lock.withLock {
                    producerError = t
                    dataAvailable.signalAll()
                }
            } finally {
                runCatching { outStream.flush() }
                runCatching { outStream.close() }
                runCatching { upstream.close() }
                lock.withLock {
                    producerDone = true
                    dataAvailable.signalAll()
                }
                tryFinalize()
            }
        }

        return object : InputStream() {
            private var readPos = 0L
            private val oneByte = ByteArray(1)

            override fun read(): Int {
                val n = read(oneByte, 0, 1)
                return if (n < 0) -1 else oneByte[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val available: Int
                lock.withLock {
                    while (true) {
                        if (readerClosed) throw IOException("Stream closed")
                        val unread = writtenBytes - readPos
                        if (unread > 0) {
                            available = minOf(len.toLong(), unread).toInt()
                            break
                        }
                        val err = producerError
                        if (err != null) {
                            throw (err as? IOException ?: IOException("Audio stream interrupted", err))
                        }
                        if (producerDone) {
                            return -1
                        }
                        try {
                            dataAvailable.await()
                        } catch (ie: InterruptedException) {
                            Thread.currentThread().interrupt()
                            throw IOException("Interrupted while waiting for audio data", ie)
                        }
                    }
                }
                val n = raf.read(b, off, available)
                if (n > 0) {
                    readPos += n
                }
                return n
            }

            override fun close() {
                val alreadyClosed = lock.withLock {
                    if (readerClosed) {
                        true
                    } else {
                        readerClosed = true
                        if (!producerDone) cancelledByReader = true
                        dataAvailable.signalAll()
                        false
                    }
                }
                if (alreadyClosed) return
                runCatching { raf.close() }
                if (!lock.withLock { producerDone }) {
                    producerJob.cancel()
                    runCatching { upstream.close() }
                }
                tryFinalize()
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
