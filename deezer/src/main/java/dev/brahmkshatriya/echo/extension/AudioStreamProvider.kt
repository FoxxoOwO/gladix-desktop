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

    internal const val BLOCK_SIZE = 2048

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

    internal class DecryptingInputStream(
        input: InputStream,
        private val key: String,
        alignedStart: Long,
        dropBytes: Int
    ) : FilterInputStream(input) {
        private var blockCounter = alignedStart / BLOCK_SIZE
        private var toDrop = dropBytes
        private val tempBuffer = getBuffer(BLOCK_SIZE)
        private var decodedBlock: ByteArray = tempBuffer
        private var decodedPos = 0
        private var decodedLen = 0
        private val singleByte = ByteArray(1)
        private val closed = AtomicBoolean(false)

        override fun read(): Int {
            val n = read(singleByte, 0, 1)
            return if (n < 0) -1 else singleByte[0].toInt() and 0xFF
        }

        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (decodedPos >= decodedLen) {
                var totalRead = 0
                while (totalRead < BLOCK_SIZE) {
                    val r = `in`.read(tempBuffer, totalRead, BLOCK_SIZE - totalRead)
                    if (r == -1) break
                    totalRead += r
                }
                if (totalRead == 0) return -1

                decodedBlock = if (totalRead == BLOCK_SIZE && blockCounter % 3 == 0L) {
                    Utils.decryptBlowfish(tempBuffer, key)
                } else {
                    tempBuffer
                }
                blockCounter++

                val drop = minOf(toDrop, totalRead)
                toDrop -= drop
                decodedPos = drop
                decodedLen = totalRead
            }

            val toCopy = minOf(len, decodedLen - decodedPos)
            System.arraycopy(decodedBlock, decodedPos, buf, off, toCopy)
            decodedPos += toCopy
            return toCopy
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
    }

    suspend fun openStream(
        streamable: Streamable,
        client: OkHttpClient,
        startByte: Long = 0,
        endByte: Long = -1
    ): InputStream = withContext(Dispatchers.IO) {
        val blockSize = BLOCK_SIZE.toLong()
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
        BufferedInputStream(
            DecryptingInputStream(rawStream, key, alignedStart, dropBytes),
            BLOCK_SIZE * 4
        )
    }
}
