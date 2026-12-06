package dev.gladix.desktop.core

import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.models.User
import dev.gladix.desktop.core.platform.DiscordPresence
import dev.gladix.desktop.core.player.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path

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
    fun `DeezerClient strips plaintext password before storage`() {
        val prefs = PrefsSettings(tempDir.resolve("settings.properties").toFile())
        val client = DeezerClient(prefs)
        val user = User(
            id = "1",
            name = "Bob",
            extras = mapOf("arl" to "abc", "pass" to "hunter2", "email" to "b@example.com")
        )
        val sanitized = client.sanitizeForStorage(user)
        assertFalse("pass" in sanitized.extras)
        assertEquals("abc", sanitized.extras["arl"])
        assertEquals("b@example.com", sanitized.extras["email"])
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
    fun `AudioCacheManager isolates entries by quality and cleans truncated streams`() {
        val prefs = PrefsSettings(tempDir.resolve("cache.properties").toFile())
        prefs.putString(PrefsSettings.KEY_QUALITY, PrefsSettings.QUALITY_128)
        prefs.putInt(PrefsSettings.KEY_CACHE_SIZE_MB, 50)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cacheDir = tempDir.resolve("audio_cache").toFile()
        val cache = AudioCacheManager(DeezerClient(prefs), prefs, scope, cacheDir)

        try {
            // Write a valid FLAC cache entry for QUALITY_128 key via wrapTeeStream? Better: place file matching key.
            val payload = "ID3".toByteArray() + ByteArray(2048)
            val stream = cache.wrapTeeStream("t1_${PrefsSettings.QUALITY_128}", ByteArrayInputStream(payload))
            // Close early before EOF -> must discard .part file.
            stream.read()
            stream.close()
            assertFalse(File(cacheDir, "t1_${PrefsSettings.QUALITY_128}.part").exists())
            assertNull(cache.getCached("t1"))

            // Complete stream -> becomes cached under QUALITY_128, NOT visible under QUALITY_FLAC.
            val fullStream = cache.wrapTeeStream("t1_${PrefsSettings.QUALITY_128}", ByteArrayInputStream(payload))
            fullStream.readAllBytes()
            fullStream.close()

            val deadline = System.currentTimeMillis() + 3000
            while (cache.getCached("t1") == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertNotNull(cache.getCached("t1"))

            prefs.putString(PrefsSettings.KEY_QUALITY, PrefsSettings.QUALITY_FLAC)
            assertNull(cache.getCached("t1"))
        } finally {
            scope.cancel()
        }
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
