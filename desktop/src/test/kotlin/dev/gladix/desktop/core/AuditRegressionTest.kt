package dev.gladix.desktop.core

import dev.brahmkshatriya.echo.common.helpers.ClientException
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.models.User
import dev.brahmkshatriya.echo.extension.DeezerSession
import dev.gladix.desktop.core.platform.DiscordPresence
import dev.gladix.desktop.core.player.PlayerController
import dev.gladix.desktop.core.player.isRecoverableStreamError
import dev.gladix.desktop.ui.upNextIndices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AuditRegressionTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `CredentialVault round-trips user JSON and accepts legacy plaintext`() {
        val plain = """{"id":"42","name":"Alice","extras":{"arl":"secret-arl"}}"""
        val encoded = CredentialVault.encodeUserJson(plain)
        if (CredentialVault.isWindows) {
            assertTrue(CredentialVault.isEncrypted(encoded))
            assertFalse(encoded.contains("secret-arl"))
        }
        assertEquals(plain, CredentialVault.decodeUserJson(encoded))
        assertEquals(plain, CredentialVault.decodeUserJson(plain))
    }

    @Test
    fun `CredentialVault encrypts User JSON with pass for silent ARL renewal and syncSessionToDisk persists refreshed tokens`() {
        val userFile = tempDir.resolve("user.json").toFile()
        val prefs = PrefsSettings(tempDir.resolve("settings.properties").toFile())
        val client = DeezerClient(prefs)
        val original = User(
            id = "1",
            name = "Bob",
            extras = mapOf(
                "arl" to "old-arl",
                "sid" to "old-sid",
                "token" to "old-token",
                "email" to "b@example.com",
                "pass" to "hunter2"
            )
        )
        // Write legacy plaintext first and verify start() loads pass & migrates to encrypted format on Windows.
        userFile.writeText(AppJson.encodeToString(User.serializer(), original))
        client.start(userFile)
        assertEquals("hunter2", client.user?.extras?.get("pass"))
        assertEquals("hunter2", DeezerSession.getInstance().credentials.pass)
        if (CredentialVault.isWindows) {
            val onDisk = userFile.readText()
            assertTrue(CredentialVault.isEncrypted(onDisk))
            assertFalse(onDisk.contains("hunter2"))
            assertFalse(onDisk.contains("old-arl"))
        }

        // Simulate DeezerExtension renewing ARL/SID/token in DeezerSession -> syncSessionToDisk persists them.
        DeezerSession.getInstance().updateCredentials(
            arl = "refreshed-arl",
            sid = "refreshed-sid",
            token = "refreshed-token"
        )
        client.syncSessionToDisk(userFile)
        assertEquals("refreshed-arl", client.user?.extras?.get("arl"))

        val reloaded = DeezerClient(prefs)
        reloaded.start(userFile)
        assertEquals("refreshed-arl", reloaded.user?.extras?.get("arl"))
        assertEquals("refreshed-sid", reloaded.user?.extras?.get("sid"))
        assertEquals("refreshed-token", reloaded.user?.extras?.get("token"))
        assertEquals("hunter2", reloaded.user?.extras?.get("pass"))
    }

    @Test
    fun `DeezerClient isLoginRequired detects LoginRequired directly and in cause chain`() {
        val prefs = PrefsSettings(tempDir.resolve("login-req.properties").toFile())
        val client = DeezerClient(prefs)
        assertTrue(client.isLoginRequired(ClientException.LoginRequired()))
        assertTrue(client.isLoginRequired(IllegalStateException("wrapped", ClientException.LoginRequired())))
        assertFalse(client.isLoginRequired(IOException("network error")))
    }

    @Test
    fun `atomic PrefsSettings and writeJsonFile preserve data without leftover tmp files`() {
        val dir = tempDir.toFile()
        val prefsFile = File(dir, "prefs.properties")
        val prefs = PrefsSettings(prefsFile)
        prefs.putString("k1", "v1")
        prefs.putInt("k2", 99)

        val reread = PrefsSettings(prefsFile)
        assertEquals("v1", reread.getString("k1"))
        assertEquals(99, reread.getInt("k2"))

        val jsonFile = File(dir, "data.json")
        writeJsonFile(jsonFile, listOf("a", "b", "c"))
        assertEquals(listOf("a", "b", "c"), readJsonFile(jsonFile, emptyList<String>()))

        val leftovers = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftovers.isEmpty(), "Unexpected tmp files: $leftovers")
    }

    @Test
    fun `UpdateChecker rejects missing SHA-256 and unsafe archive names`() {
        val archive = tempDir.resolve("Gladix-1.4.10-windows-x64.zip").toFile()
        archive.writeText("fake-zip-bytes")

        val missingError = verifyDownloadedArchive(archive, "Release notes without checksums")
        assertNotNull(missingError)
        assertTrue(missingError!!.contains("missing checksum"))

        val hash = sha256(archive)
        val validNotes = "## SHA-256\n$hash  Gladix-1.4.10-windows-x64.zip\n"
        assertNull(verifyDownloadedArchive(archive, validNotes))

        val badNotes = "## SHA-256\n${"0".repeat(64)}  Gladix-1.4.10-windows-x64.zip\n"
        val mismatchError = verifyDownloadedArchive(archive, badNotes)
        assertNotNull(mismatchError)
        assertTrue(mismatchError!!.contains("checksum mismatch"))

        assertNull(sanitizeArchiveName("https://example.com/.."))
        assertNull(sanitizeArchiveName("https://example.com/"))
        assertEquals(
            "Gladix-1.4.10-windows-x64.zip",
            sanitizeArchiveName("https://github.com/org/repo/releases/download/v1.4.10/Gladix-1.4.10-windows-x64.zip?raw=1")
        )
    }

    @Test
    fun `AudioCacheManager spools progressively, isolates by quality and discards incomplete or failed streams`() {
        val prefs = PrefsSettings(tempDir.resolve("cache.properties").toFile())
        prefs.putString(PrefsSettings.KEY_QUALITY, PrefsSettings.QUALITY_128)
        prefs.putInt(PrefsSettings.KEY_CACHE_SIZE_MB, 50)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cacheDir = tempDir.resolve("audio_cache").toFile()
        val cache = AudioCacheManager(DeezerClient(prefs), prefs, scope, cacheDir)

        try {
            val payload = "ID3".toByteArray() + ByteArray(4096) { (it % 199).toByte() }

            // 1. Blocked/cancelled stream -> must discard .part file and not cache.
            val gate = CountDownLatch(1)
            val blockedUpstream = object : InputStream() {
                private var sent = false
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!sent) {
                        sent = true
                        val n = minOf(len, 64)
                        System.arraycopy(payload, 0, b, off, n)
                        return n
                    }
                    gate.await(5, TimeUnit.SECONDS)
                    return -1
                }
                override fun close() {
                    gate.countDown()
                }
            }
            val cancelledStream = cache.wrapTeeStream("t1_${PrefsSettings.QUALITY_128}", blockedUpstream)
            assertEquals('I'.code, cancelledStream.read())
            cancelledStream.close()
            Thread.sleep(100)
            assertFalse(File(cacheDir, "t1_${PrefsSettings.QUALITY_128}.part").exists())
            assertNull(cache.getCached("t1"))

            // 2. Failing upstream -> reader receives IOException and .part file is discarded.
            val failingUpstream = object : InputStream() {
                private var sent = false
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!sent) {
                        sent = true
                        val n = minOf(len, 128)
                        System.arraycopy(payload, 0, b, off, n)
                        return n
                    }
                    throw IOException("CDN reset")
                }
            }
            val failingReader = cache.wrapTeeStream("t2_${PrefsSettings.QUALITY_128}", failingUpstream)
            assertThrows(IOException::class.java) {
                failingReader.readAllBytes()
            }
            failingReader.close()
            assertFalse(File(cacheDir, "t2_${PrefsSettings.QUALITY_128}.part").exists())
            assertNull(cache.getCached("t2"))

            // 3. Slow chunked upstream -> spools cleanly, promotes to cache on close(), isolated by quality.
            val chunkedUpstream = object : InputStream() {
                private var pos = 0
                override fun read(): Int = if (pos < payload.size) payload[pos++].toInt() and 0xFF else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos >= payload.size) return -1
                    Thread.sleep(5)
                    val n = minOf(len, 512, payload.size - pos)
                    System.arraycopy(payload, pos, b, off, n)
                    pos += n
                    return n
                }
            }
            val fullStream = cache.wrapTeeStream("t1_${PrefsSettings.QUALITY_128}", chunkedUpstream)
            val actual = fullStream.readAllBytes()
            fullStream.close()
            assertArrayEquals(payload, actual)

            val cached = cache.getCached("t1")
            assertNotNull(cached)
            assertArrayEquals(payload, cached!!.readBytes())

            prefs.putString(PrefsSettings.KEY_QUALITY, PrefsSettings.QUALITY_FLAC)
            assertNull(cache.getCached("t1"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `isRecoverableStreamError identifies network and stall failures`() {
        assertTrue(isRecoverableStreamError(SocketTimeoutException("timeout")))
        assertTrue(isRecoverableStreamError(RuntimeException("wrapped", IOException("reset"))))
        assertTrue(isRecoverableStreamError(IllegalStateException("Audio decoder stalled")))
        assertFalse(isRecoverableStreamError(IllegalArgumentException("Unsupported format")))
    }

    @Test
    fun `upNextIndices respects shuffle order and bounds`() {
        assertEquals(listOf(2, 3), upNextIndices(queueSize = 4, currentIndex = 1, shuffle = false, shuffleOrder = emptyList()))
        assertEquals(listOf(0, 3), upNextIndices(queueSize = 4, currentIndex = 2, shuffle = true, shuffleOrder = listOf(1, 2, 0, 3)))
        assertEquals(emptyList<Int>(), upNextIndices(queueSize = 0, currentIndex = -1, shuffle = false, shuffleOrder = emptyList()))
        assertEquals(emptyList<Int>(), upNextIndices(queueSize = 4, currentIndex = 3, shuffle = true, shuffleOrder = listOf(1, 2, 0, 3)))
    }

    @Test
    fun `PlayerController moveInQueue preserves active index even with duplicate track IDs`() {
        val prefs = PrefsSettings(tempDir.resolve("player.properties").toFile())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = DeezerClient(prefs)
        val controller = PlayerController(
            client = client,
            downloads = DownloadManager(client, scope, prefs),
            history = HistoryStore(),
            settings = prefs,
            scope = scope
        )
        try {
            val dup = Track(id = "same", title = "Duplicate")
            val other = Track(id = "other", title = "Other")
            // Queue: [dup(0), other(1), dup(2)]
            controller.addToQueue(listOf(dup, other, dup))
            // Select index 2 without starting audio hardware by moving via playAt?
            // playAt touches AudioEngine; instead simulate via queue + remove/move or direct restore.
            val queueFile = File(tempDir.toFile(), "queue.json")
            assertFalse(queueFile.exists())

            // Use playList? playList starts AudioEngine asynchronously; even simpler, test moveInQueue when index == -1
            // Actually playList with startIndex = 2 sets index = 2 immediately on caller thread before AudioEngine opens.
            controller.playList(listOf(dup, other, dup), startIndex = 2)
            assertEquals(2, controller.index)

            // Move item at 0 (the first dup) to index 1 -> active item was at 2, stays at 2.
            controller.moveInQueue(0, 1)
            assertEquals(2, controller.index)

            // Move active item from 2 to 0 -> active index must become 0.
            controller.moveInQueue(2, 0)
            assertEquals(0, controller.index)
            controller.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `DiscordPresence replies to PING opcode 4 with PONG opcode 5`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val presence = DiscordPresence(scope) { "123456" }
        val sentFrames = mutableListOf<Pair<Int, String>>()
        val fakeTransport = object : DiscordPresence.IpcTransport {
            override fun read(buf: ByteArray, off: Int, len: Int): Int = -1
            override fun write(bytes: ByteArray) {
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val opcode = bb.int
                val length = bb.int
                val payload = String(bytes, 8, length, Charsets.UTF_8)
                sentFrames += opcode to payload
            }
            override fun close() = Unit
        }

        try {
            presence.handleFrame(fakeTransport, 4, """{"nonce":"abc"}""")
            assertEquals(1, sentFrames.size)
            assertEquals(5, sentFrames[0].first)
            assertEquals("""{"nonce":"abc"}""", sentFrames[0].second)
        } finally {
            scope.cancel()
        }
    }
}
