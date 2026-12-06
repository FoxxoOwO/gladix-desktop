package dev.brahmkshatriya.echo.extension

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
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
}
