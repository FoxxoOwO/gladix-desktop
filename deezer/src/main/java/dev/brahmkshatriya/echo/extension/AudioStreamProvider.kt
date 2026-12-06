package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.helpers.ContinuationCallback.Companion.await
import dev.brahmkshatriya.echo.common.models.Streamable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.internal.closeQuietly
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean

object AudioStreamProvider {

    private val bufferPool = ConcurrentLinkedQueue<ByteArray>()

    internal fun getBuffer(size: Int): ByteArray {
        val pooled = bufferPool.poll()
        return if (pooled != null && pooled.size >= size) pooled else ByteArray(size)
    }

    internal fun returnBuffer(buffer: ByteArray) {
        if (bufferPool.size < 10) {
            bufferPool.offer(buffer)
        }
    }

    suspend fun openStream(
        streamable: Streamable,
        client: OkHttpClient,
        startByte: Long = 0,
        endByte: Long = -1
    ): InputStream = withContext(Dispatchers.IO) {
        val blockSize = 2048L
        val alignedStart = startByte - (startByte % blockSize)
        val dropBytes = (startByte % blockSize).toInt()

        val rangeHeader = if (endByte < 0) {
            "bytes=$alignedStart-"
        } else {
            "bytes=$alignedStart-$endByte"
        }

        val url = streamable.id
        val key = streamable.extras["key"] ?: ""

        val request = Request.Builder()
            .url(url)
            .header("Range", rangeHeader)
            .header("cache", "no-store")
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            response.closeQuietly()
            throw IllegalStateException("Failed to fetch audio: HTTP ${response.code}")
        }

        val rawStream = response.body.byteStream()

        BufferedInputStream(object : FilterInputStream(rawStream) {
            private var blockCounter = alignedStart / blockSize
            private var toDrop = dropBytes
            private val tempBuffer = getBuffer(blockSize.toInt())
            private val closed = AtomicBoolean(false)

            override fun read(buf: ByteArray, off: Int, len: Int): Int {
                while (true) {
                    val chunkSize = blockSize.toInt().coerceAtMost(len)
                    var totalRead = 0

                    while (totalRead < chunkSize) {
                        val r = `in`.read(tempBuffer, totalRead, chunkSize - totalRead)
                        if (r == -1) break
                        totalRead += r
                    }
                    if (totalRead == 0) return -1

                    val processed = if (totalRead == chunkSize && blockCounter % 3 == 0L) {
                        Utils.decryptBlowfish(tempBuffer, key)
                    } else {
                        tempBuffer
                    }
                    blockCounter++

                    val drop = minOf(toDrop, totalRead)
                    toDrop -= drop
                    val toCopy = totalRead - drop
                    if (toCopy == 0) continue
                    System.arraycopy(processed, drop, buf, off, toCopy)
                    return toCopy
                }
            }

            override fun close() {
                if (closed.compareAndSet(false, true)) {
                    try {
                        super.close()
                    } finally {
                        returnBuffer(tempBuffer)
                    }
                }
            }

        }, blockSize.toInt() * 4)
    }
}
