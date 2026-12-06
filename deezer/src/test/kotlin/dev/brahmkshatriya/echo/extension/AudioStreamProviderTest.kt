package dev.brahmkshatriya.echo.extension

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class AudioStreamProviderTest {

    @Test
    fun `buffer pool handles concurrent borrow and return safely`() {
        val threads = 8
        val iterations = 200
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val failures = AtomicInteger(0)

        repeat(threads) {
            pool.submit {
                try {
                    repeat(iterations) {
                        val buf = AudioStreamProvider.getBuffer(2048)
                        assertEquals(2048, buf.size)
                        buf[0] = 42
                        AudioStreamProvider.returnBuffer(buf)
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals(0, failures.get())
    }

    @Test
    fun `returned buffer is reused when pool is non-empty`() {
        val unique = ByteArray(2048)
        // Drain existing buffers first so our buffer sits at head or gets reused.
        repeat(12) { AudioStreamProvider.getBuffer(2048) }
        AudioStreamProvider.returnBuffer(unique)
        val borrowed = AudioStreamProvider.getBuffer(2048)
        assertSame(unique, borrowed)
    }

    @Test
    fun `DecryptingInputStream produces identical bytes across small, unaligned and single-byte reads`() {
        val key = Utils.createBlowfishKey("3135556")
        val cipherData = ByteArray(AudioStreamProvider.BLOCK_SIZE * 4 + 321) { i ->
            ((i * 31 + 7) and 0xFF).toByte()
        }

        // Reference read using full 2048-byte chunks
        val reference = AudioStreamProvider.DecryptingInputStream(
            ByteArrayInputStream(cipherData),
            key,
            alignedStart = 0L,
            dropBytes = 0
        ).use { it.readBytes() }

        // Trickle upstream returning at most 17 bytes per read, consumed in 13-byte chunks
        val trickleUpstream = object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < cipherData.size) cipherData[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= cipherData.size) return -1
                val n = minOf(len, 17, cipherData.size - pos)
                System.arraycopy(cipherData, pos, b, off, n)
                pos += n
                return n
            }
        }
        val smallChunkOut = ByteArrayOutputStream()
        AudioStreamProvider.DecryptingInputStream(
            trickleUpstream,
            key,
            alignedStart = 0L,
            dropBytes = 0
        ).use { stream ->
            val buf = ByteArray(13)
            while (true) {
                val n = stream.read(buf, 0, buf.size)
                if (n < 0) break
                smallChunkOut.write(buf, 0, n)
            }
        }
        assertArrayEquals(reference, smallChunkOut.toByteArray())

        // Single-byte read()
        val singleByteOut = ByteArrayOutputStream()
        AudioStreamProvider.DecryptingInputStream(
            ByteArrayInputStream(cipherData),
            key,
            alignedStart = 0L,
            dropBytes = 0
        ).use { stream ->
            while (true) {
                val b = stream.read()
                if (b < 0) break
                singleByteOut.write(b)
            }
        }
        assertArrayEquals(reference, singleByteOut.toByteArray())
    }
}
